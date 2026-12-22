/*
 * Copyright (c) 2020, RTE (http://www.rte-france.com)
 * This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at http://mozilla.org/MPL/2.0/.
 */

package com.powsybl.openrao.sensitivityanalysis;

import com.powsybl.contingency.Contingency;
import com.powsybl.contingency.ContingencyContext;
import com.powsybl.contingency.ContingencyContextType;
import com.powsybl.iidm.network.BoundaryLine;
import com.powsybl.iidm.network.Branch;
import com.powsybl.iidm.network.Identifiable;
import com.powsybl.iidm.network.Network;
import com.powsybl.iidm.network.TwoSides;
import com.powsybl.openrao.commons.OpenRaoException;
import com.powsybl.openrao.commons.Unit;
import com.powsybl.openrao.data.crac.api.cnec.FlowCnec;
import com.powsybl.openrao.data.crac.api.rangeaction.HvdcRangeAction;
import com.powsybl.openrao.data.crac.api.virtualnetwork.VirtualNetwork;
import com.powsybl.sensitivity.SensitivityFactor;
import com.powsybl.sensitivity.SensitivityFunctionType;
import com.powsybl.sensitivity.SensitivityVariableSet;
import com.powsybl.sensitivity.SensitivityVariableType;
import org.apache.commons.lang3.tuple.Pair;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.stream.Collectors;

/**
 * To run a systematic sensitivity analysis and evaluate the flows in all states at once: only the reference values
 * of the functions are needed. A sensitivity factor must have a variable all the same: these factors are given
 * {@link #UNUSED_VARIABLE_ID}, which is not an element of the network, and
 * {@link #resolveUnusedVariables(List)} tells what to do with them.
 *
 * @author Philippe Edwards {@literal <philippe.edwards at rte-france.com>}
 */
public class LoadflowProvider extends AbstractSimpleSensitivityProvider {

    static final String UNUSED_VARIABLE_ID = "unused-variable";

    LoadflowProvider(Set<FlowCnec> cnecs, Set<Unit> units) {
        super(cnecs, units);
    }

    @Override
    public List<SensitivityFactor> getBasecaseFactors(VirtualNetwork network) {
        List<SensitivityFactor> factors = new ArrayList<>();
        Map<String, SensitivityVariableType> sensitivityVariables = new LinkedHashMap<>();
        addUnusedSensitivityVariable(sensitivityVariables);

        List<Pair<String, SensitivityFunctionType>> sensitivityFunctions = getSensitivityFunctions(network, null);

        //According to ContingencyContext doc, contingencyId should be null for preContingency context
        ContingencyContext preContingencyContext = new ContingencyContext(null, ContingencyContextType.NONE);
        sensitivityFunctions.forEach(function ->
            sensitivityVariables.forEach((key, value) -> factors.add(new SensitivityFactor(function.getValue(), function.getKey(), value, key, false, preContingencyContext)))
        );
        return factors;
    }

    @Override
    public List<SensitivityFactor> getContingencyFactors(VirtualNetwork network, List<Contingency> contingencies) {
        List<SensitivityFactor> factors = new ArrayList<>();
        for (Contingency contingency : contingencies) {
            String contingencyId = contingency.getId();
            Map<String, SensitivityVariableType> sensitivityVariables = new LinkedHashMap<>();
            addUnusedSensitivityVariable(sensitivityVariables);

            List<Pair<String, SensitivityFunctionType>> sensitivityFunctions = getSensitivityFunctions(network, contingencyId);

            ContingencyContext contingencyContext = new ContingencyContext(contingencyId, ContingencyContextType.SPECIFIC);
            sensitivityFunctions.forEach(function ->
                sensitivityVariables.forEach((key, value) -> factors.add(new SensitivityFactor(function.getValue(), function.getKey(), value, key, false, contingencyContext)))
            );
        }
        return factors;
    }

    @Override
    public List<SensitivityVariableSet> getVariableSets() {
        return new ArrayList<>();
    }

    @Override
    public Map<String, HvdcRangeAction> getHvdcs() {
        return new HashMap<>();
    }

    /**
     * The variable of the factors which are only meant to get the reference value of their function
     */
    void addUnusedSensitivityVariable(Map<String, SensitivityVariableType> sensitivityVariables) {
        sensitivityVariables.put(UNUSED_VARIABLE_ID, SensitivityVariableType.INJECTION_ACTIVE_POWER);
    }

    private static boolean hasUnusedVariable(SensitivityFactor factor) {
        return UNUSED_VARIABLE_ID.equals(factor.getVariableId());
    }

    /**
     * True if none of the factors needs a sensitivity: the analysis may then only compute the reference values of the
     * functions.
     */
    static boolean needOnlyFunctionReferences(List<SensitivityFactor> factors) {
        return factors.stream().allMatch(LoadflowProvider::hasUnusedVariable);
    }

    /**
     * When sensitivities are computed for other factors, the factors which do not need one are given the variable of
     * one of these other factors: its sensitivities are computed anyway.
     */
    static List<SensitivityFactor> resolveUnusedVariables(List<SensitivityFactor> factors) {
        Optional<SensitivityFactor> factorWithVariable = factors.stream().filter(factor -> !hasUnusedVariable(factor)).findFirst();
        if (factorWithVariable.isEmpty() || factors.stream().noneMatch(LoadflowProvider::hasUnusedVariable)) {
            return factors;
        }
        SensitivityFactor variable = factorWithVariable.get();
        return factors.stream()
            .map(factor -> hasUnusedVariable(factor)
                ? new SensitivityFactor(factor.getFunctionType(), factor.getFunctionId(), variable.getVariableType(), variable.getVariableId(),
                    variable.isVariableSet(), factor.getContingencyContext())
                : factor)
            .toList();
    }

    List<Pair<String, SensitivityFunctionType>> getSensitivityFunctions(VirtualNetwork network, String contingencyId) {
        Set<FlowCnec> flowCnecs;
        //function reference is NaN in OLF for disconnected lines, so we remove them
        if (Objects.isNull(contingencyId)) {
            flowCnecs = cnecsPerContingencyId.getOrDefault(null, new ArrayList<>()).stream()
                .filter(cnec -> network.isConnected(cnec.getNetworkElementId()))
                .collect(Collectors.toSet());
        } else {
            flowCnecs = cnecsPerContingencyId.getOrDefault(contingencyId, new ArrayList<>()).stream()
                .filter(cnec -> network.isConnected(cnec.getNetworkElementId()))
                .collect(Collectors.toSet());
        }

        Map<String, Set<TwoSides>> networkElementsAndSides = new HashMap<>();
        flowCnecs.forEach(flowCnec ->
            networkElementsAndSides.computeIfAbsent(flowCnec.getNetworkElementId(), k -> new HashSet<>()).addAll(flowCnec.getMonitoredSides())
        );

        List<Pair<String, SensitivityFunctionType>> sensitivityFunctions = new ArrayList<>();
        networkElementsAndSides.forEach((neId, sides) -> sensitivityFunctions.addAll(cnecToSensitivityFunctions(network.getBaseNetwork(), neId, sides)));
        return sensitivityFunctions;
    }

    private List<Pair<String, SensitivityFunctionType>> cnecToSensitivityFunctions(Network network, String networkElementId, Set<TwoSides> sides) {
        Identifiable<?> networkIdentifiable = network.getIdentifiable(networkElementId);
        if (networkIdentifiable instanceof Branch || networkIdentifiable instanceof BoundaryLine) {
            return getSensitivityFunctionTypes(sides).stream().map(functionType -> Pair.of(networkElementId, functionType)).toList();
        } else {
            throw new OpenRaoException("Unable to create sensitivity function for " + networkElementId);
        }
    }

}
