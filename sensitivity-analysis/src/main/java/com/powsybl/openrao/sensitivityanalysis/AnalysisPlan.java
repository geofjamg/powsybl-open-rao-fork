/*
 * Copyright (c) 2020, RTE (http://www.rte-france.com)
 * This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at http://mozilla.org/MPL/2.0/.
 */

package com.powsybl.openrao.sensitivityanalysis;

import com.powsybl.action.Action;
import com.powsybl.action.SwitchAction;
import com.powsybl.action.TerminalsConnectionAction;
import com.powsybl.computation.ComputationManager;
import com.powsybl.contingency.Contingency;
import com.powsybl.contingency.ContingencyContext;
import com.powsybl.contingency.ContingencyContextType;
import com.powsybl.contingency.ContingencyElement;
import com.powsybl.contingency.strategy.OperatorStrategy;
import com.powsybl.contingency.strategy.condition.TrueCondition;
import com.powsybl.openrao.data.crac.api.Instant;
import com.powsybl.openrao.data.crac.api.State;
import com.powsybl.openrao.data.crac.api.virtualnetwork.VirtualNetwork;
import com.powsybl.sensitivity.*;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;

/**
 * What is asked to the sensitivity provider in one analysis, and the instant of the results of each state it
 * computes.
 * <ul>
 *     <li>The base case and each contingency are computed with the actions of the base case, which are applied
 *     before the contingency but simulated in an operator strategy.</li>
 *     <li>Each state on which remedial actions are applied is one more operator strategy of its contingency, with
 *     the actions of the base case and the ones of the states of the previous instants.</li>
 *     <li>Without any action to simulate, a state is the plain one of the provider, without operator strategy.</li>
 * </ul>
 *
 * @author Pengbo Wang {@literal <pengbo.wang at rte-international.com>}
 * @author Sebastien Murgey {@literal <sebastien.murgey at rte-france.com>}
 */
record AnalysisPlan(List<SensitivityFactor> factors,
                    List<SensitivityVariableSet> variableSets,
                    List<Contingency> contingencies,
                    List<Action> actions,
                    List<OperatorStrategy> operatorStrategies,
                    Map<SensitivityState, Integer> instantOrderByState,
                    SensitivityOperatorStrategiesCalculationMode calculationMode,
                    boolean functionReferenceOnly) {

    static AnalysisPlan of(VirtualNetwork network, CnecSensitivityProvider cnecSensitivityProvider, StatesWithRemedialActions statesWithRemedialActions,
                           Instant outageInstant) {
        // what differs from the base network: at most one action per target
        List<Action> baseCaseActions = network.toActions();
        Map<Contingency, List<State>> statesWithRaByContingency = statesWithRemedialActions.statesByContingency();
        List<Contingency> contingencies = cnecSensitivityProvider.getContingencies(network.getBaseNetwork()).stream()
            .filter(contingency -> statesWithRemedialActions.hasOutageResult(contingency) || statesWithRaByContingency.containsKey(contingency))
            .toList();
        // the factors must be got before the variable sets
        List<SensitivityFactor> factors = new ArrayList<>(cnecSensitivityProvider.getBasecaseFactors(network));
        factors.addAll(cnecSensitivityProvider.getContingencyFactors(network, contingencies));
        boolean functionReferenceOnly = LoadflowProvider.needOnlyFunctionReferences(factors);
        factors = LoadflowProvider.resolveUnusedVariables(factors);
        List<SensitivityVariableSet> variableSets = cnecSensitivityProvider.getVariableSets();
        boolean hasBaseCaseFactors = hasBaseCaseFactors(factors);

        Map<String, Action> baseCaseActionsById = new LinkedHashMap<>();
        baseCaseActions.forEach(action -> baseCaseActionsById.putIfAbsent(action.getId(), action));
        List<Action> distinctBaseCaseActions = new ArrayList<>(baseCaseActionsById.values());
        Set<Action> actions = new LinkedHashSet<>(distinctBaseCaseActions);
        List<OperatorStrategy> operatorStrategies = new ArrayList<>();
        Map<SensitivityState, Integer> instantOrderByState = new HashMap<>();
        boolean hasPlainState = false;

        if (distinctBaseCaseActions.isEmpty()) {
            instantOrderByState.put(SensitivityState.PRE_CONTINGENCY, outageInstant.getOrder());
            hasPlainState = hasBaseCaseFactors;
        } else if (hasBaseCaseFactors || contingencies.isEmpty()) {
            // the base case is only simulated if results are requested on it: nothing says that actions meant
            // for a post-contingency situation can be simulated without the contingency
            operatorStrategies.add(new OperatorStrategy(BASE_CASE_OPERATOR_STRATEGY_ID, ContingencyContext.none(), new TrueCondition(),
                new ArrayList<>(baseCaseActionsById.keySet())));
            instantOrderByState.put(new SensitivityState(null, BASE_CASE_OPERATOR_STRATEGY_ID), outageInstant.getOrder());
        }
        for (Contingency contingency : contingencies) {
            List<Action> contingencyActions = withoutReconnectionOfContingencyElements(distinctBaseCaseActions, contingency);
            if (statesWithRemedialActions.hasOutageResult(contingency)) {
                if (distinctBaseCaseActions.isEmpty()) {
                    instantOrderByState.put(SensitivityState.postContingency(contingency.getId()), outageInstant.getOrder());
                    hasPlainState = true;
                } else {
                    String operatorStrategyId = BASE_CASE_OPERATOR_STRATEGY_ID + "-" + contingency.getId();
                    operatorStrategies.add(new OperatorStrategy(operatorStrategyId, ContingencyContext.specificContingency(contingency.getId()), new TrueCondition(),
                        contingencyActions.stream().map(Action::getId).toList()));
                    instantOrderByState.put(new SensitivityState(contingency.getId(), operatorStrategyId), outageInstant.getOrder());
                }
            }
            // multi-curative: one operator strategy per state, which simulates what differs from the base network
            // once the remedial actions of the successive states of the contingency are applied
            List<Action> baseCaseActionsNotSimulated = new ArrayList<>(distinctBaseCaseActions);
            baseCaseActionsNotSimulated.removeAll(contingencyActions);
            for (State state : statesWithRaByContingency.getOrDefault(contingency, List.of())) {
                List<Action> stateActions = new ArrayList<>(statesWithRemedialActions.actionsByState().get(state));
                stateActions.removeAll(baseCaseActionsNotSimulated);
                actions.addAll(stateActions);
                String operatorStrategyId = "OS-" + contingency.getId() + "-" + state.getInstant().getOrder();
                operatorStrategies.add(new OperatorStrategy(operatorStrategyId, ContingencyContext.specificContingency(contingency.getId()), new TrueCondition(),
                    stateActions.stream().map(Action::getId).distinct().toList()));
                instantOrderByState.put(new SensitivityState(contingency.getId(), operatorStrategyId), state.getInstant().getOrder());
            }
        }

        SensitivityOperatorStrategiesCalculationMode calculationMode;
        if (operatorStrategies.isEmpty()) {
            calculationMode = SensitivityOperatorStrategiesCalculationMode.NONE;
        } else if (hasPlainState) {
            calculationMode = SensitivityOperatorStrategiesCalculationMode.CONTINGENCIES_AND_OPERATOR_STRATEGIES;
        } else {
            calculationMode = SensitivityOperatorStrategiesCalculationMode.ONLY_OPERATOR_STRATEGIES;
        }
        return new AnalysisPlan(factors, variableSets, contingencies, new ArrayList<>(actions), operatorStrategies, instantOrderByState, calculationMode, functionReferenceOnly);
    }

    /**
     * @param sensitivityComputationParameters they are copied: the analysis sets its own calculation mode, and whether
     *                                         it only needs the reference values of the functions
     */
    SensitivityAnalysisRunParameters toRunParameters(SensitivityAnalysisParameters sensitivityComputationParameters, ComputationManager computationManager) {
        return new SensitivityAnalysisRunParameters()
            .setParameters(SystematicSensitivityAdapter.copy(sensitivityComputationParameters)
                .setOperatorStrategiesCalculationMode(calculationMode)
                .setFunctionReferenceOnly(functionReferenceOnly))
            .setContingencies(contingencies)
            .setOperatorStrategies(operatorStrategies)
            .setActions(actions)
            .setVariableSets(variableSets)
            .setComputationManager(computationManager);
    }

    private static final String BASE_CASE_OPERATOR_STRATEGY_ID = "OS-base-case";

    /**
     * The actions of the base case are applied before the contingency, but they are simulated in an operator strategy,
     * which is applied after it: an action of the base case which reconnects an element tripped by the contingency
     * must not be simulated with this contingency, the element is out of service.
     */
    static List<Action> withoutReconnectionOfContingencyElements(List<Action> baseCaseActions, Contingency contingency) {
        Set<String> contingencyElementIds = contingency.getElements().stream().map(ContingencyElement::getId).collect(Collectors.toSet());
        return baseCaseActions.stream()
            .filter(action -> !(action instanceof TerminalsConnectionAction connection && !connection.isOpen() && contingencyElementIds.contains(connection.getElementId())
                || action instanceof SwitchAction switchAction && !switchAction.isOpen() && contingencyElementIds.contains(switchAction.getSwitchId())))
            .toList();
    }

    private static boolean hasBaseCaseFactors(List<SensitivityFactor> factors) {
        return factors.stream().anyMatch(factor -> factor.getContingencyContext().getContextType() != ContingencyContextType.SPECIFIC);
    }
}
