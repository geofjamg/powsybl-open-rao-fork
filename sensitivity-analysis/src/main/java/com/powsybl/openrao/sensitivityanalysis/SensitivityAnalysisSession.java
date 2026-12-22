/*
 * Copyright (c) 2026, RTE (http://www.rte-france.com)
 * This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at http://mozilla.org/MPL/2.0/.
 */
package com.powsybl.openrao.sensitivityanalysis;

import com.powsybl.action.Action;
import com.powsybl.iidm.network.Network;
import com.powsybl.sensitivity.SensitivityAnalysis;
import com.powsybl.sensitivity.SensitivityAnalysisContext;
import com.powsybl.sensitivity.SensitivityAnalysisResult;
import com.powsybl.sensitivity.SensitivityAnalysisRunParameters;
import com.powsybl.sensitivity.SensitivityFactor;
import com.powsybl.sensitivity.SensitivityOperatorStrategiesCalculationMode;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

import static com.powsybl.openrao.commons.logs.OpenRaoLoggerProvider.TECHNICAL_LOGS;

/**
 * A series of sensitivity analyses run by one thread on the same network: the sensitivity provider keeps in a
 * {@link SensitivityAnalysisContext} what it has prepared for an analysis, and uses it again for the next ones.
 *
 * <p>The session is opened by the thread which runs the analyses, and closed by it: the analyses this thread runs in
 * between on the network of the session are run on its context. The analyses of the other threads are not concerned,
 * each thread has to open its own session: a context is used by one analysis at a time.
 *
 * <p>What a provider has prepared can only be used again if the topological changes the analyses may simulate are the
 * same: all the actions the analyses of the session may simulate are declared when the session is opened, and given
 * to each analysis whether it simulates them or not. The fewer they are, the smaller what the provider prepares is.
 *
 * @author Geoffroy Jamgotchian {@literal <geoffroy.jamgotchian at rte-france.com>}
 */
public final class SensitivityAnalysisSession implements AutoCloseable {

    private static final ThreadLocal<SensitivityAnalysisSession> CURRENT = new ThreadLocal<>();

    private final Network network;

    private final List<Action> declaredActions;

    private final SensitivityAnalysisSession previousSession;

    private final Thread thread;

    private String sensitivityProvider;

    private SensitivityAnalysisContext context;

    private int analysisCount = 0;

    private boolean closed = false;

    private SensitivityAnalysisSession(Network network, List<Action> declaredActions, SensitivityAnalysisSession previousSession) {
        this.network = Objects.requireNonNull(network);
        this.declaredActions = List.copyOf(declaredActions);
        this.previousSession = previousSession;
        this.thread = Thread.currentThread();
    }

    /**
     * Opens a session for the analyses the current thread is going to run on the network, until the session is closed.
     *
     * @param declaredActions the actions which change the topology (switches, connections, phase tap changers) that
     *                        the analyses of the session may simulate
     */
    public static SensitivityAnalysisSession open(Network network, List<Action> declaredActions) {
        SensitivityAnalysisSession session = new SensitivityAnalysisSession(network, declaredActions, CURRENT.get());
        CURRENT.set(session);
        return session;
    }

    /**
     * The session of the current thread, null if it has not opened one.
     */
    static SensitivityAnalysisSession current() {
        return CURRENT.get();
    }

    public int getAnalysisCount() {
        return analysisCount;
    }

    /**
     * Runs an analysis on the context of the session.
     *
     * @return null if the analysis cannot be run on the context: it has to be run on the network
     */
    SensitivityAnalysisResult run(String sensitivityProvider, Network network, List<SensitivityFactor> factors, SensitivityAnalysisRunParameters runParameters) {
        if (network != this.network
            || this.sensitivityProvider != null && !this.sensitivityProvider.equals(sensitivityProvider)
            // without operator strategy the actions are not simulated, so not taken into account by the provider:
            // what it would prepare would not be what the other analyses of the session need
            || runParameters.getSensitivityAnalysisParameters().getOperatorStrategiesCalculationMode() == SensitivityOperatorStrategiesCalculationMode.NONE) {
            return null;
        }
        SensitivityAnalysis.Runner runner = SensitivityAnalysis.find(sensitivityProvider);
        if (context == null) {
            this.sensitivityProvider = sensitivityProvider;
            context = runner.createContext(network, network.getVariantManager().getWorkingVariantId(), runParameters.getSensitivityAnalysisParameters());
        }
        // the actions of the analysis, and the declared ones it does not simulate
        Map<String, Action> actions = new LinkedHashMap<>();
        runParameters.getActions().forEach(action -> actions.put(action.getId(), action));
        declaredActions.forEach(action -> actions.putIfAbsent(action.getId(), action));
        runParameters.setActions(new ArrayList<>(actions.values()));
        analysisCount++;
        return runner.run(context, factors, runParameters);
    }

    @Override
    public void close() {
        if (closed) {
            return;
        }
        if (Thread.currentThread() != thread) {
            throw new IllegalStateException("A sensitivity analysis session has to be closed by the thread which has opened it");
        }
        closed = true;
        CURRENT.set(previousSession);
        if (previousSession == null) {
            CURRENT.remove();
        }
        if (context != null) {
            context.close();
            context = null;
        }
        TECHNICAL_LOGS.debug("Sensitivity analysis session closed: {} analyses run on its context, {} actions declared", analysisCount, declaredActions.size());
    }
}
