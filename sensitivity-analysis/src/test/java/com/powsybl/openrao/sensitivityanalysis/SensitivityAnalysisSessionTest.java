/*
 * Copyright (c) 2026, RTE (http://www.rte-france.com)
 * This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at http://mozilla.org/MPL/2.0/.
 */
package com.powsybl.openrao.sensitivityanalysis;

import com.powsybl.action.Action;
import com.powsybl.action.TerminalsConnectionActionBuilder;
import com.powsybl.computation.local.LocalComputationManager;
import com.powsybl.iidm.network.Network;
import com.powsybl.openrao.commons.Unit;
import com.powsybl.openrao.data.crac.api.Crac;
import com.powsybl.openrao.data.crac.api.virtualnetwork.VirtualNetwork;
import com.powsybl.openrao.data.crac.impl.utils.CommonCracCreation;
import com.powsybl.openrao.data.crac.impl.utils.NetworkImportsUtil;
import com.powsybl.sensitivity.SensitivityAnalysisParameters;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Set;
import java.util.concurrent.atomic.AtomicReference;

import static com.powsybl.iidm.network.TwoSides.ONE;
import static com.powsybl.iidm.network.TwoSides.TWO;
import static org.junit.jupiter.api.Assertions.*;

/**
 * @author Geoffroy Jamgotchian {@literal <geoffroy.jamgotchian at rte-france.com>}
 */
class SensitivityAnalysisSessionTest {

    private static final double DOUBLE_TOLERANCE = 1e-6;

    private Network network;
    private Crac crac;
    private RangeActionSensitivityProvider factorProvider;
    private AppliedRemedialActions appliedRemedialActions;
    private List<Action> declaredActions;

    @BeforeEach
    void setUp() {
        network = NetworkImportsUtil.import12NodesNetwork();
        crac = CommonCracCreation.createWithPreventivePstRange(Set.of(ONE, TWO));
        factorProvider = new RangeActionSensitivityProvider(crac.getRangeActions(), crac.getFlowCnecs(), Set.of(Unit.MEGAWATT, Unit.AMPERE));
        appliedRemedialActions = new AppliedRemedialActions();
        appliedRemedialActions.addAppliedRangeAction(crac.getState("Contingency FR1 FR3", crac.getInstant("curative")), crac.getPstRangeAction("pst"), -3.1);
        declaredActions = List.of(new TerminalsConnectionActionBuilder().withId("FFR2AA1  DDE3AA1  1_open").withNetworkElementId("FFR2AA1  DDE3AA1  1").withOpen(true).build());
    }

    private SystematicSensitivityResult run(Network network, AppliedRemedialActions appliedRemedialActions) {
        return SystematicSensitivityAdapter.runSensitivity(VirtualNetwork.of(network), factorProvider, appliedRemedialActions,
            new SensitivityAnalysisParameters(), "MockSensi", crac.getOutageInstant(), LocalComputationManager.getDefault());
    }

    private void assertSameResults(SystematicSensitivityResult expected, SystematicSensitivityResult actual) {
        assertEquals(expected.getStatus(), actual.getStatus());
        crac.getFlowCnecs().forEach(cnec -> {
            assertEquals(expected.getReferenceFlow(cnec, ONE), actual.getReferenceFlow(cnec, ONE), DOUBLE_TOLERANCE);
            assertEquals(expected.getReferenceFlow(cnec, TWO), actual.getReferenceFlow(cnec, TWO), DOUBLE_TOLERANCE);
            assertEquals(expected.getSensitivityOnFlow(crac.getPstRangeAction("pst"), cnec, ONE), actual.getSensitivityOnFlow(crac.getPstRangeAction("pst"), cnec, ONE), DOUBLE_TOLERANCE);
        });
    }

    @Test
    void testAnalysesOfTheSession() {
        SystematicSensitivityResult expected = run(network, appliedRemedialActions);
        assertNull(SensitivityAnalysisSession.current());
        SensitivityAnalysisSession session = SensitivityAnalysisSession.open(network, declaredActions);
        try (session) {
            assertSame(session, SensitivityAnalysisSession.current());
            // analyses with simulated remedial actions are run on the context of the session, with the same results
            assertSameResults(expected, run(network, appliedRemedialActions));
            assertEquals(1, session.getAnalysisCount());
            assertSameResults(expected, run(network, appliedRemedialActions));
            assertEquals(2, session.getAnalysisCount());
        }
        assertNull(SensitivityAnalysisSession.current());
        session.close();
        // once the session is closed, the analyses are run on the network
        assertSameResults(expected, run(network, appliedRemedialActions));
        assertEquals(2, session.getAnalysisCount());
    }

    @Test
    void testAnalysesWhichAreNotRunOnTheContext() {
        SystematicSensitivityResult expectedWithoutRa = run(network, null);
        Network otherNetwork = NetworkImportsUtil.import12NodesNetwork();
        SystematicSensitivityResult expectedOnOtherNetwork = run(otherNetwork, appliedRemedialActions);
        try (SensitivityAnalysisSession session = SensitivityAnalysisSession.open(network, declaredActions)) {
            // nothing to simulate: the declared actions would not be taken into account
            assertSameResults(expectedWithoutRa, run(network, null));
            // not the network of the session
            assertSameResults(expectedOnOtherNetwork, run(otherNetwork, appliedRemedialActions));
            assertEquals(0, session.getAnalysisCount());
        }
    }

    @Test
    void testNestedSessions() {
        try (SensitivityAnalysisSession session = SensitivityAnalysisSession.open(network, declaredActions)) {
            try (SensitivityAnalysisSession nestedSession = SensitivityAnalysisSession.open(network, List.of())) {
                assertSame(nestedSession, SensitivityAnalysisSession.current());
                run(network, appliedRemedialActions);
                assertEquals(1, nestedSession.getAnalysisCount());
            }
            assertSame(session, SensitivityAnalysisSession.current());
            assertEquals(0, session.getAnalysisCount());
        }
        assertNull(SensitivityAnalysisSession.current());
    }

    @Test
    void testSessionIsTheOneOfItsThread() throws InterruptedException {
        try (SensitivityAnalysisSession session = SensitivityAnalysisSession.open(network, declaredActions)) {
            AtomicReference<SensitivityAnalysisSession> sessionOfOtherThread = new AtomicReference<>(session);
            AtomicReference<Exception> exception = new AtomicReference<>();
            Thread thread = new Thread(() -> {
                sessionOfOtherThread.set(SensitivityAnalysisSession.current());
                try {
                    session.close();
                } catch (IllegalStateException e) {
                    exception.set(e);
                }
            });
            thread.start();
            thread.join();
            assertNull(sessionOfOtherThread.get());
            assertNotNull(exception.get());
            assertSame(session, SensitivityAnalysisSession.current());
        }
    }
}
