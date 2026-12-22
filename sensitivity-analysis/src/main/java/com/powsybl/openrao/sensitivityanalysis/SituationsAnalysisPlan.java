/*
 * Copyright (c) 2020, RTE (http://www.rte-france.com)
 * This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at http://mozilla.org/MPL/2.0/.
 */

package com.powsybl.openrao.sensitivityanalysis;

import com.powsybl.action.Action;
import com.powsybl.contingency.Contingency;
import com.powsybl.contingency.ContingencyContextType;
import com.powsybl.contingency.strategy.OperatorStrategy;
import com.powsybl.iidm.network.Network;
import com.powsybl.openrao.data.crac.api.Instant;
import com.powsybl.openrao.data.crac.api.virtualnetwork.VirtualNetwork;
import com.powsybl.sensitivity.*;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * What is asked to the sensitivity provider in one analysis for several virtual networks with the same base network
 * (the situations): each one has its own operator strategies, so that the model of the sensitivity provider, the
 * factors and the contingencies are prepared only once.
 *
 * @param plan                      the analysis: the plans of the situations put together, the operator strategies
 *                                  of a situation being told apart by their ids
 * @param factorsOfSituations       the factors each situation asks for
 * @param instantOrdersOfSituations the instant of the results of the states of each situation, the states being named
 *                                  as in the plan of the situation alone
 *
 * @author Pengbo Wang {@literal <pengbo.wang at rte-international.com>}
 * @author Sebastien Murgey {@literal <sebastien.murgey at rte-france.com>}
 */
record SituationsAnalysisPlan(AnalysisPlan plan, List<Set<FactorKey>> factorsOfSituations, List<Map<SensitivityState, Integer>> instantOrdersOfSituations) {

    private static final String SITUATION_OPERATOR_STRATEGY_PREFIX = "situation-";

    record FactorKey(SensitivityFunctionType functionType, String functionId, SensitivityVariableType variableType, String variableId,
                             boolean variableSet, ContingencyContextType contingencyContextType, String contingencyId) {
        static FactorKey of(SensitivityFactor factor) {
            return new FactorKey(factor.getFunctionType(), factor.getFunctionId(), factor.getVariableType(), factor.getVariableId(), factor.isVariableSet(),
                factor.getContingencyContext().getContextType(), factor.getContingencyContext().getContingencyId());
        }
    }

    /**
     * @return null if the situations cannot be run together
     */
    static SituationsAnalysisPlan of(List<VirtualNetwork> networks, CnecSensitivityProvider cnecSensitivityProvider, Instant outageInstant) {
        Network baseNetwork = networks.get(0).getBaseNetwork();
        Map<FactorKey, SensitivityFactor> factors = new LinkedHashMap<>();
        Map<String, Contingency> contingencies = new LinkedHashMap<>();
        Map<String, SensitivityVariableSet> variableSets = new LinkedHashMap<>();
        Map<String, Action> actions = new LinkedHashMap<>();
        List<OperatorStrategy> operatorStrategies = new ArrayList<>();
        List<Set<FactorKey>> factorsOfSituations = new ArrayList<>();
        List<Map<SensitivityState, Integer>> instantOrdersOfSituations = new ArrayList<>();
        Set<Boolean> functionReferenceOnly = new HashSet<>();
        for (int i = 0; i < networks.size(); i++) {
            VirtualNetwork network = networks.get(i);
            AnalysisPlan situationPlan = AnalysisPlan.of(network, cnecSensitivityProvider, StatesWithRemedialActions.NONE, outageInstant);
            if (network.getBaseNetwork() != baseNetwork || situationPlan.calculationMode() != SensitivityOperatorStrategiesCalculationMode.ONLY_OPERATOR_STRATEGIES) {
                // every state of every network must be an operator strategy: they are told apart by their ids
                return null;
            }

            Set<FactorKey> situationFactorKeys = new HashSet<>();
            for (SensitivityFactor factor : situationPlan.factors()) {
                FactorKey key = FactorKey.of(factor);
                situationFactorKeys.add(key);
                factors.putIfAbsent(key, factor);
            }
            factorsOfSituations.add(situationFactorKeys);
            functionReferenceOnly.add(situationPlan.functionReferenceOnly());
            instantOrdersOfSituations.add(situationPlan.instantOrderByState());
            situationPlan.contingencies().forEach(contingency -> contingencies.putIfAbsent(contingency.getId(), contingency));
            situationPlan.variableSets().forEach(variableSet -> variableSets.putIfAbsent(variableSet.getId(), variableSet));
            for (Action action : situationPlan.actions()) {
                Action previousAction = actions.putIfAbsent(action.getId(), action);
                if (previousAction != null && !previousAction.equals(action)) {
                    // two situations use different actions with the same id
                    return null;
                }
            }
            for (OperatorStrategy operatorStrategy : situationPlan.operatorStrategies()) {
                operatorStrategies.add(new OperatorStrategy(getSituationOperatorStrategyId(i, operatorStrategy.getId()),
                    operatorStrategy.getContingencyContext(), operatorStrategy.getConditionalActions()));
            }
        }
        if (functionReferenceOnly.size() > 1) {
            // some situations need sensitivities and others do not
            return null;
        }
        AnalysisPlan plan = new AnalysisPlan(new ArrayList<>(factors.values()), new ArrayList<>(variableSets.values()), new ArrayList<>(contingencies.values()),
            new ArrayList<>(actions.values()), operatorStrategies, Map.of(), SensitivityOperatorStrategiesCalculationMode.ONLY_OPERATOR_STRATEGIES,
            functionReferenceOnly.contains(true));
        return new SituationsAnalysisPlan(plan, factorsOfSituations, instantOrdersOfSituations);
    }

    /**
     * The result of a situation, taken from the result of the analysis: it is the one of the situation run alone.
     */
    SystematicSensitivityResult getResult(int situationIndex, SensitivityAnalysisResult sensiResult) {
        Set<FactorKey> situationFactorKeys = factorsOfSituations.get(situationIndex);
        return new SystematicSensitivityResult()
            .completeData(sensiResult, instantOrdersOfSituations.get(situationIndex),
                state -> new SensitivityState(state.contingencyId(), getSituationOperatorStrategyId(situationIndex, state.operatorStrategyId())),
                factor -> situationFactorKeys.contains(FactorKey.of(factor)));
    }

    private static String getSituationOperatorStrategyId(int situationIndex, String operatorStrategyId) {
        return SITUATION_OPERATOR_STRATEGY_PREFIX + situationIndex + "-" + operatorStrategyId;
    }
}
