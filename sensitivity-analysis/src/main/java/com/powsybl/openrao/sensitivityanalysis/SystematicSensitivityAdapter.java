/*
 * Copyright (c) 2020, RTE (http://www.rte-france.com)
 * This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at http://mozilla.org/MPL/2.0/.
 */

package com.powsybl.openrao.sensitivityanalysis;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.powsybl.commons.PowsyblException;
import com.powsybl.computation.ComputationManager;
import com.powsybl.iidm.network.Network;
import com.powsybl.openrao.commons.OpenRaoException;
import com.powsybl.openrao.data.crac.api.Instant;
import com.powsybl.openrao.data.crac.api.virtualnetwork.VirtualNetwork;
import com.powsybl.sensitivity.*;
import com.powsybl.sensitivity.json.JsonSensitivityAnalysisParameters;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletionException;

import static com.powsybl.openrao.commons.logs.OpenRaoLoggerProvider.TECHNICAL_LOGS;

/**
 * @author Pengbo Wang {@literal <pengbo.wang at rte-international.com>}
 * @author Sebastien Murgey {@literal <sebastien.murgey at rte-france.com>}
 */
final class SystematicSensitivityAdapter {
    private SystematicSensitivityAdapter() {
    }

    static SystematicSensitivityResult runSensitivity(VirtualNetwork network,
                                                      CnecSensitivityProvider cnecSensitivityProvider,
                                                      SensitivityAnalysisParameters sensitivityComputationParameters,
                                                      String sensitivityProvider,
                                                      Instant outageInstant,
                                                      ComputationManager computationManager) {
        return runSensitivity(network, cnecSensitivityProvider, null, sensitivityComputationParameters, sensitivityProvider, outageInstant, computationManager);
    }

    /**
     * Runs ONE analysis of the sensitivity provider, whatever the remedial actions are: the base case, the
     * contingencies and the states on which remedial actions are applied are the scenarios of a single
     * {@link AnalysisPlan}.
     *
     * @param network                the situation on which the analysis is run: what differs from its base network is
     *                               simulated by the sensitivity provider, the base network is not modified
     * @param appliedRemedialActions remedial actions applied after some contingencies (may be null)
     */
    static SystematicSensitivityResult runSensitivity(VirtualNetwork network,
                                                      CnecSensitivityProvider cnecSensitivityProvider,
                                                      AppliedRemedialActions appliedRemedialActions,
                                                      SensitivityAnalysisParameters sensitivityComputationParameters,
                                                      String sensitivityProvider,
                                                      Instant outageInstant,
                                                      ComputationManager computationManager) {
        String loadFlowModel = sensitivityComputationParameters.getLoadFlowParameters().isDc() ? "DC" : "AC";
        StatesWithRemedialActions statesWithRemedialActions = StatesWithRemedialActions.of(network, cnecSensitivityProvider, appliedRemedialActions);

        TECHNICAL_LOGS.debug("Systematic sensitivity analysis ({}) [start]", loadFlowModel);
        AnalysisPlan plan;
        SensitivityAnalysisResult sensiResult;
        try {
            plan = AnalysisPlan.of(network, cnecSensitivityProvider, statesWithRemedialActions, outageInstant);
            TECHNICAL_LOGS.debug("{} contingencies, {} operator strategies", plan.contingencies().size(), plan.operatorStrategies().size());
            sensiResult = run(sensitivityProvider, network.getBaseNetwork(), plan.factors(), plan.toRunParameters(sensitivityComputationParameters, computationManager));
        } catch (PowsyblException | OpenRaoException | CompletionException e) {
            TECHNICAL_LOGS.error(String.format("Systematic sensitivity analysis failed: %s", e.getMessage()));
            return new SystematicSensitivityResult(SystematicSensitivityResult.SensitivityComputationStatus.FAILURE);
        }
        TECHNICAL_LOGS.debug("Systematic sensitivity analysis ({}) [end]", loadFlowModel);

        SystematicSensitivityResult result = new SystematicSensitivityResult().completeData(sensiResult, plan.instantOrderByState());
        return result.postTreatIntensities().postTreatHvdcs(network.getBaseNetwork(), cnecSensitivityProvider.getHvdcs());
    }

    /**
     * Runs one sensitivity analysis for several virtual networks with the same base network: each one has its own
     * operator strategies, so that the model of the sensitivity provider, the factors and the contingencies are
     * prepared only once. The result of each network is the one {@link #runSensitivity} gives for it alone.
     *
     * @return the result of each network, or null if they cannot be run together (they are then run one by one)
     */
    static List<SystematicSensitivityResult> runSensitivityOnNetworks(List<VirtualNetwork> networks,
                                                                      CnecSensitivityProvider cnecSensitivityProvider,
                                                                      SensitivityAnalysisParameters sensitivityComputationParameters,
                                                                      String sensitivityProvider,
                                                                      Instant outageInstant,
                                                                      ComputationManager computationManager) {
        Network baseNetwork = networks.get(0).getBaseNetwork();
        SituationsAnalysisPlan situationsPlan;
        SensitivityAnalysisResult sensiResult;
        try {
            situationsPlan = SituationsAnalysisPlan.of(networks, cnecSensitivityProvider, outageInstant);
            if (situationsPlan == null) {
                return null;
            }
            TECHNICAL_LOGS.debug("Systematic sensitivity analysis of {} situations with simulated remedial actions [start]", networks.size());
            sensiResult = run(sensitivityProvider, baseNetwork, situationsPlan.plan().factors(),
                situationsPlan.plan().toRunParameters(sensitivityComputationParameters, computationManager));
            TECHNICAL_LOGS.debug("Systematic sensitivity analysis of {} situations with simulated remedial actions [end]", networks.size());
        } catch (PowsyblException | OpenRaoException | CompletionException e) {
            TECHNICAL_LOGS.debug("Systematic sensitivity analysis of {} situations together failed, they are run one by one: {}", networks.size(), e.getMessage());
            return null;
        }

        List<SystematicSensitivityResult> results = new ArrayList<>();
        for (int i = 0; i < networks.size(); i++) {
            results.add(situationsPlan.getResult(i, sensiResult)
                .postTreatIntensities()
                .postTreatHvdcs(baseNetwork, cnecSensitivityProvider.getHvdcs()));
        }
        return results;
    }

    /**
     * Runs one analysis: its parameters must be its own (see {@link #copy}).
     */
    private static SensitivityAnalysisResult run(String sensitivityProvider, Network network, List<SensitivityFactor> factors,
                                                 SensitivityAnalysisRunParameters runParameters) {
        // if the thread has opened a session, the provider uses again what it has prepared for its previous analyses
        SensitivityAnalysisSession session = SensitivityAnalysisSession.current();
        if (session != null) {
            SensitivityAnalysisResult result = session.run(sensitivityProvider, network, factors, runParameters);
            if (result != null) {
                return result;
            }
        }
        return SensitivityAnalysis.find(sensitivityProvider).run(network, network.getVariantManager().getWorkingVariantId(), factors, runParameters);
    }

    /**
     * Deep copy (extensions included): the parameters are shared by concurrent analyses, each one setting its own
     * operator strategies calculation mode.
     */
    static SensitivityAnalysisParameters copy(SensitivityAnalysisParameters parameters) {
        ObjectMapper objectMapper = JsonSensitivityAnalysisParameters.createObjectMapper();
        try (ByteArrayOutputStream outputStream = new ByteArrayOutputStream()) {
            objectMapper.writeValue(outputStream, parameters);
            try (ByteArrayInputStream inputStream = new ByteArrayInputStream(outputStream.toByteArray())) {
                return JsonSensitivityAnalysisParameters.read(inputStream);
            }
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }
}
