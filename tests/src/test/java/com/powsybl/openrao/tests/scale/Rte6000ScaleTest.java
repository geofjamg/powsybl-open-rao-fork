/*
 * Copyright (c) 2026, RTE (http://www.rte-france.com)
 * This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at http://mozilla.org/MPL/2.0/.
 */

package com.powsybl.openrao.tests.scale;

import com.powsybl.commons.report.ReportNode;
import com.powsybl.openrao.commons.PhysicalParameter;
import com.powsybl.openrao.commons.Unit;
import com.powsybl.openrao.data.crac.api.Crac;
import com.powsybl.openrao.data.crac.api.Identifiable;
import com.powsybl.openrao.data.crac.api.State;
import com.powsybl.openrao.data.crac.api.cnec.FlowCnec;
import com.powsybl.openrao.data.raoresult.api.RaoResult;
import com.powsybl.openrao.raoapi.Rao;
import com.powsybl.openrao.raoapi.RaoInput;
import com.powsybl.openrao.raoapi.json.JsonRaoParameters;
import com.powsybl.openrao.raoapi.parameters.RaoParameters;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.Objects;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * RAO at the scale of a national grid, on the case built by {@link Rte6000ScaleCase}. It takes minutes: it is only
 * run with {@code -DscaleTests=true}.
 * <p>
 * With {@code -DscaleCaseOutputDir=<directory>}, the network (XIIDM), the CRAC (JSON) and the RAO parameters of the
 * case are also written in this directory.
 *
 * @author Geoffroy Jamgotchian {@literal <geoffroy.jamgotchian at rte-france.com>}
 */
@EnabledIfSystemProperty(named = "scaleTests", matches = "true")
class Rte6000ScaleTest {

    private static final Logger LOGGER = LoggerFactory.getLogger(Rte6000ScaleTest.class);
    private static final String RAO_PARAMETERS_RESOURCE = "/files/scale/rao-parameters.json";

    private static Rte6000ScaleCase scaleCase;

    @BeforeAll
    static void buildCase() throws IOException {
        scaleCase = Rte6000ScaleCase.build();
        String outputDir = System.getProperty("scaleCaseOutputDir");
        if (outputDir != null) {
            Path dir = Files.createDirectories(Path.of(outputDir));
            scaleCase.getNetwork().write("XIIDM", null, dir.resolve("rte6000-network.xiidm"));
            try (OutputStream os = Files.newOutputStream(dir.resolve("rte6000-crac.json"))) {
                scaleCase.getCrac().write("JSON", os);
            }
            try (InputStream is = Objects.requireNonNull(Rte6000ScaleTest.class.getResourceAsStream(RAO_PARAMETERS_RESOURCE))) {
                Files.copy(is, dir.resolve("rte6000-rao-parameters.json"), StandardCopyOption.REPLACE_EXISTING);
            }
        }
    }

    @Test
    void caseHasTheExpectedShape() {
        Crac crac = scaleCase.getCrac();
        // every branch above 200 kV which is in service is a contingency
        assertTrue(crac.getContingencies().size() > 2500);
        assertEquals(crac.getContingencies().size(), crac.getStates(crac.getInstant(Rte6000ScaleCase.CURATIVE_INSTANT_ID)).size());
        assertEquals(crac.getContingencies().size(), crac.getFlowCnecs(crac.getPreventiveState()).size());
        assertEquals(4, scaleCase.getLinesConstrainedInN().size());
        assertEquals(20, scaleCase.getRedispatchedGeneratorIds().size());
        assertEquals(20, crac.getInjectionRangeActions().size());
        // curative topological actions for every contingency which creates a constraint, ten on average
        assertFalse(scaleCase.getConstrainedLinesByContingencyBranch().isEmpty());
        assertEquals(scaleCase.getConstrainedLinesByContingencyBranch().size(), scaleCase.getCurativeActionsByContingency().size());
        double averageActionCount = scaleCase.getCurativeActionsByContingency().values().stream().mapToInt(Set::size).average().orElseThrow();
        assertEquals(10, averageActionCount, 1);
    }

    @Test
    void rao() throws IOException {
        Crac crac = scaleCase.getCrac();
        RaoParameters raoParameters;
        try (InputStream is = Objects.requireNonNull(getClass().getResourceAsStream(RAO_PARAMETERS_RESOURCE))) {
            raoParameters = JsonRaoParameters.read(is, ReportNode.NO_OP);
        }
        long start = System.currentTimeMillis();
        RaoResult raoResult = Rao.find("OpenRAO").run(RaoInput.build(scaleCase.getNetwork(), crac).build(), raoParameters, ReportNode.NO_OP);
        LOGGER.info("RAO run in {} s", (System.currentTimeMillis() - start) / 1000);

        State preventiveState = crac.getPreventiveState();
        LOGGER.info("Preventive range actions: {}", raoResult.getActivatedRangeActionsDuringState(preventiveState).stream().map(Identifiable::getId).sorted().toList());
        long constrainedInN = 0;
        for (FlowCnec cnec : crac.getFlowCnecs(preventiveState)) {
            if (raoResult.getMargin(null, cnec, Unit.MEGAWATT) < 0) {
                constrainedInN++;
            }
        }
        long constrainedAfterPreventive = crac.getFlowCnecs(preventiveState).stream()
            .filter(cnec -> raoResult.getMargin(crac.getPreventiveInstant(), cnec, Unit.MEGAWATT) < -1e-3).count();
        int curativeStatesWithActions = 0;
        int activatedCurativeActions = 0;
        for (State state : crac.getStates(crac.getInstant(Rte6000ScaleCase.CURATIVE_INSTANT_ID))) {
            int count = raoResult.getActivatedNetworkActionsDuringState(state).size();
            if (count > 0) {
                curativeStatesWithActions++;
                activatedCurativeActions += count;
            }
        }
        LOGGER.info("{} CNECs constrained in N before the RAO, {} after the preventive remedial actions", constrainedInN, constrainedAfterPreventive);
        LOGGER.info("{} curative topological actions activated after {} contingencies", activatedCurativeActions, curativeStatesWithActions);
        LOGGER.info("Secure: {}", raoResult.isSecure(PhysicalParameter.FLOW));

        double costBefore = raoResult.getCost(null);
        double costAfter = raoResult.getCost(crac.getInstant(Rte6000ScaleCase.CURATIVE_INSTANT_ID));
        LOGGER.info("Cost before the RAO: {}, after: {}", costBefore, costAfter);

        assertEquals(4, constrainedInN);
        assertTrue(constrainedAfterPreventive <= constrainedInN);
        assertFalse(raoResult.getActivatedRangeActionsDuringState(preventiveState).isEmpty());
        assertTrue(activatedCurativeActions > 0);
        assertTrue(costAfter < costBefore);
    }
}
