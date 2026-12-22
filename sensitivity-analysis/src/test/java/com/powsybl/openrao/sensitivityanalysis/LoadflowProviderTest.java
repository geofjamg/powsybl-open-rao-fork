/*
 * Copyright (c) 2020, RTE (http://www.rte-france.com)
 * This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at http://mozilla.org/MPL/2.0/.
 */

package com.powsybl.openrao.sensitivityanalysis;

import com.powsybl.contingency.Contingency;
import com.powsybl.contingency.ContingencyContext;
import com.powsybl.iidm.network.Network;
import com.powsybl.iidm.network.TwoSides;
import com.powsybl.openrao.commons.Unit;
import com.powsybl.openrao.data.crac.api.Crac;
import com.powsybl.openrao.data.crac.api.virtualnetwork.VirtualNetwork;
import com.powsybl.openrao.data.crac.impl.utils.CommonCracCreation;
import com.powsybl.openrao.data.crac.impl.utils.NetworkImportsUtil;
import com.powsybl.sensitivity.SensitivityFactor;
import com.powsybl.sensitivity.SensitivityFunctionType;
import com.powsybl.sensitivity.SensitivityVariableType;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * @author Sebastien Murgey {@literal <sebastien.murgey at rte-france.com>}
 */
class LoadflowProviderTest {

    @Test
    void inAmpereAndMegawattOnOneSide() {
        Crac crac = CommonCracCreation.create(Set.of(TwoSides.ONE));
        Network network = NetworkImportsUtil.import12NodesNetwork();
        LoadflowProvider provider = new LoadflowProvider(crac.getFlowCnecs(), Set.of(Unit.MEGAWATT, Unit.AMPERE));

        // Common Crac contains 6 CNEC (2 network element) and 1 range action
        List<SensitivityFactor> factorList = provider.getBasecaseFactors(VirtualNetwork.of(network));
        assertEquals(4, factorList.size());
        assertEquals(2, factorList.stream().filter(factor ->
            factor.getFunctionType() == SensitivityFunctionType.BRANCH_ACTIVE_POWER_1
                && LoadflowProvider.UNUSED_VARIABLE_ID.equals(factor.getVariableId())).count());
        assertEquals(2, factorList.stream().filter(factor ->
            factor.getFunctionType() == SensitivityFunctionType.BRANCH_CURRENT_1
                && LoadflowProvider.UNUSED_VARIABLE_ID.equals(factor.getVariableId())).count());
    }

    @Test
    void inAmpereAndMegawattOnTwoSides() {
        Crac crac = CommonCracCreation.create(Set.of(TwoSides.ONE, TwoSides.TWO));
        Network network = NetworkImportsUtil.import12NodesNetwork();
        LoadflowProvider provider = new LoadflowProvider(crac.getFlowCnecs(), Set.of(Unit.MEGAWATT, Unit.AMPERE));

        // Common Crac contains 6 CNEC (2 network element) and 1 range action
        List<SensitivityFactor> factorList = provider.getBasecaseFactors(VirtualNetwork.of(network));
        assertEquals(8, factorList.size());
        assertEquals(2, factorList.stream().filter(factor ->
            factor.getFunctionType() == SensitivityFunctionType.BRANCH_ACTIVE_POWER_1
                && LoadflowProvider.UNUSED_VARIABLE_ID.equals(factor.getVariableId())).count());
        assertEquals(2, factorList.stream().filter(factor ->
            factor.getFunctionType() == SensitivityFunctionType.BRANCH_ACTIVE_POWER_2
                && LoadflowProvider.UNUSED_VARIABLE_ID.equals(factor.getVariableId())).count());
        assertEquals(2, factorList.stream().filter(factor ->
            factor.getFunctionType() == SensitivityFunctionType.BRANCH_CURRENT_1
                && LoadflowProvider.UNUSED_VARIABLE_ID.equals(factor.getVariableId())).count());
        assertEquals(2, factorList.stream().filter(factor ->
            factor.getFunctionType() == SensitivityFunctionType.BRANCH_CURRENT_2
                && LoadflowProvider.UNUSED_VARIABLE_ID.equals(factor.getVariableId())).count());
    }

    @Test
    void inAmpereOnTransformer() {
        Crac crac = CommonCracCreation.create();
        Network network = NetworkImportsUtil.import12NodesNetwork();
        network.getBranch("BBE2AA1  FFR3AA1  1").getTerminal2().getVoltageLevel().setNominalV(200);

        LoadflowProvider provider = new LoadflowProvider(Set.of(crac.getFlowCnec("cnec1basecase")), Set.of(Unit.AMPERE));

        // When nominalV on side 1 & side 2 are not the same, only use side 1 factor
        List<SensitivityFactor> factorList = provider.getBasecaseFactors(VirtualNetwork.of(network));
        assertEquals(1, factorList.size());
        assertEquals(SensitivityFunctionType.BRANCH_CURRENT_1, factorList.get(0).getFunctionType());
        assertEquals(LoadflowProvider.UNUSED_VARIABLE_ID, factorList.get(0).getVariableId());
    }

    @Test
    void inMegawattOnly() {
        Crac crac = CommonCracCreation.create();
        Network network = NetworkImportsUtil.import12NodesNetwork();
        LoadflowProvider provider = new LoadflowProvider(crac.getFlowCnecs(), Collections.singleton(Unit.MEGAWATT));

        // Common Crac contains 6 CNEC (2 network element) and 1 range action
        List<SensitivityFactor> factorList = provider.getBasecaseFactors(VirtualNetwork.of(network));
        assertEquals(2, factorList.size());
        assertEquals(2, factorList.stream().filter(factor ->
            factor.getFunctionType() == SensitivityFunctionType.BRANCH_ACTIVE_POWER_1
                && LoadflowProvider.UNUSED_VARIABLE_ID.equals(factor.getVariableId())).count());

        // Common Crac contains 6 CNEC (2 network element) and 1 range action
        String contingencyId = crac.getContingencies().iterator().next().getId();
        factorList = provider.getContingencyFactors(VirtualNetwork.of(network), List.of(new Contingency(contingencyId, new ArrayList<>())));
        assertEquals(2, factorList.size());
        assertEquals(2, factorList.stream().filter(factor ->
            factor.getFunctionType() == SensitivityFunctionType.BRANCH_ACTIVE_POWER_1
                && LoadflowProvider.UNUSED_VARIABLE_ID.equals(factor.getVariableId())).count());
    }

    private static SensitivityFactor factor(String functionId, String variableId) {
        return new SensitivityFactor(SensitivityFunctionType.BRANCH_ACTIVE_POWER_1, functionId, SensitivityVariableType.TRANSFORMER_PHASE, variableId,
            false, ContingencyContext.none());
    }

    @Test
    void factorsWhichOnlyNeedFunctionReferences() {
        List<SensitivityFactor> factors = List.of(factor("line1", LoadflowProvider.UNUSED_VARIABLE_ID), factor("line2", LoadflowProvider.UNUSED_VARIABLE_ID));
        assertTrue(LoadflowProvider.needOnlyFunctionReferences(factors));
        // nothing to resolve: the analysis only computes the function references
        assertSame(factors, LoadflowProvider.resolveUnusedVariables(factors));
    }

    @Test
    void factorsWithoutVariableTakeTheVariableOfAnotherFactor() {
        List<SensitivityFactor> factors = List.of(factor("line1", LoadflowProvider.UNUSED_VARIABLE_ID), factor("line2", "pst"));
        assertFalse(LoadflowProvider.needOnlyFunctionReferences(factors));
        List<SensitivityFactor> resolvedFactors = LoadflowProvider.resolveUnusedVariables(factors);
        assertEquals(List.of("line1", "line2"), resolvedFactors.stream().map(SensitivityFactor::getFunctionId).toList());
        assertEquals(List.of("pst", "pst"), resolvedFactors.stream().map(SensitivityFactor::getVariableId).toList());
    }
}
