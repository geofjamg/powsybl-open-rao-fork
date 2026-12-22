/*
 * Copyright (c) 2020, RTE (http://www.rte-france.com)
 * This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at http://mozilla.org/MPL/2.0/.
 */

package com.powsybl.openrao.sensitivityanalysis;

import com.powsybl.action.Action;
import com.powsybl.contingency.Contingency;
import com.powsybl.openrao.commons.OpenRaoException;
import com.powsybl.openrao.data.crac.api.State;
import com.powsybl.openrao.data.crac.api.cnec.Cnec;
import com.powsybl.openrao.data.crac.api.virtualnetwork.VirtualNetwork;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;

import static com.powsybl.openrao.commons.logs.OpenRaoLoggerProvider.TECHNICAL_LOGS;

/**
 * The states on which remedial actions change the situation.
 *
 * @param statesByContingency       these states, by contingency and in the order of their instants
 * @param actionsByState            what differs from the base network once the remedial actions of the state and
 *                                  the ones of the previous states of its contingency are applied
 * @param outageResultContingencies the contingencies after which a result without the remedial actions applied
 *                                  after them is expected, null if it is all of them
 *
 * @author Pengbo Wang {@literal <pengbo.wang at rte-international.com>}
 * @author Sebastien Murgey {@literal <sebastien.murgey at rte-france.com>}
 */
record StatesWithRemedialActions(Map<Contingency, List<State>> statesByContingency, Map<State, List<Action>> actionsByState,
                                 Set<Contingency> outageResultContingencies) {

    static final StatesWithRemedialActions NONE = new StatesWithRemedialActions(Map.of(), Map.of(), null);

    /**
     * The remedial actions of the successive states of a contingency are applied on a virtual network. A state
     * whose remedial actions change nothing (a range action left at the set-point it already has, a network action
     * without impact) is not a state with remedial actions: its results are the ones of the previous instant.
     */
    static StatesWithRemedialActions of(VirtualNetwork network, CnecSensitivityProvider cnecSensitivityProvider, AppliedRemedialActions appliedRemedialActions) {
        if (appliedRemedialActions == null || appliedRemedialActions.isEmpty()) {
            return NONE;
        }
        Map<Contingency, List<State>> candidateStatesByContingency = new HashMap<>();
        appliedRemedialActions.getStatesWithRa().forEach(state -> candidateStatesByContingency.computeIfAbsent(getContingency(state), contingency -> new ArrayList<>()).add(state));

        List<Action> baseCaseActions = network.toActions();
        Map<Contingency, List<State>> statesByContingency = new HashMap<>();
        Map<State, List<Action>> actionsByState = new HashMap<>();
        candidateStatesByContingency.forEach((contingency, states) -> {
            states.sort(Comparator.comparingInt(state -> state.getInstant().getOrder()));
            VirtualNetwork stateNetwork = network;
            List<Action> previousActions = baseCaseActions;
            for (State state : states) {
                stateNetwork = appliedRemedialActions.applyOn(stateNetwork, state);
                List<Action> stateActions = stateNetwork.toActions();
                if (!stateActions.equals(previousActions)) {
                    statesByContingency.computeIfAbsent(contingency, c -> new ArrayList<>()).add(state);
                    actionsByState.put(state, stateActions);
                    previousActions = stateActions;
                }
            }
        });
        if (actionsByState.isEmpty()) {
            return NONE;
        }

        // Information : for contingencies with auto RA but no curative RA, SystematicSensitivityResult::getCnecStateResult will
        // retrieve sensi information for curative state from auto state to take into account auto RAs.
        // (When auto AND curative RAs are applied, they will both be included in statesWithRa and both sensis
        // are computed.)
        Set<State> statesWithoutRa = cnecSensitivityProvider.getFlowCnecs().stream().map(Cnec::getState).collect(Collectors.toSet());
        statesWithoutRa.removeAll(actionsByState.keySet());
        TECHNICAL_LOGS.debug("{} state(s) without RA, {} state(s) with RA", statesWithoutRa.size(), actionsByState.size());
        return new StatesWithRemedialActions(statesByContingency, actionsByState,
            statesWithoutRa.stream().flatMap(state -> state.getContingency().stream()).collect(Collectors.toSet()));
    }

    private static Contingency getContingency(State state) {
        return state.getContingency().orElseThrow(() -> new OpenRaoException("Sensitivity analysis with applied RA does not handle preventive RA."));
    }

    boolean hasOutageResult(Contingency contingency) {
        return outageResultContingencies == null || outageResultContingencies.contains(contingency);
    }
}
