/*
 * Copyright (c) 2026, RTE (http://www.rte-france.com)
 * This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at http://mozilla.org/MPL/2.0/.
 */

package com.powsybl.openrao.tests.scale;

import com.powsybl.commons.report.ReportNode;
import com.powsybl.iidm.network.Network;
import com.powsybl.openrao.commons.Unit;
import com.powsybl.openrao.data.crac.api.Crac;
import com.powsybl.openrao.data.crac.api.State;
import com.powsybl.openrao.data.raoresult.api.RaoResult;
import com.powsybl.openrao.raoapi.Rao;
import com.powsybl.openrao.raoapi.RaoInput;
import com.powsybl.openrao.raoapi.json.JsonRaoParameters;
import com.powsybl.openrao.raoapi.parameters.RaoParameters;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;

import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.assertNotNull;

/**
 * Runs the RAO on the files of the case written by {@code Rte6000ScaleTest} with {@code -DscaleCaseOutputDir}: the
 * same files can be given to another version of the RAO, to compare the results and the computation times.
 * Only run with {@code -DscaleCaseDir=<directory>}.
 *
 * @author Geoffroy Jamgotchian {@literal <geoffroy.jamgotchian at rte-france.com>}
 */
@EnabledIfSystemProperty(named = "scaleCaseDir", matches = ".+")
class Rte6000FilesRaoTest {

    @Test
    void rao() throws IOException {
        Path dir = Path.of(System.getProperty("scaleCaseDir"));
        int runs = Integer.getInteger("scaleCaseRuns", 1);
        RaoParameters raoParameters = JsonRaoParameters.read(dir.resolve("rte6000-rao-parameters.json"), ReportNode.NO_OP);
        for (int run = 1; run <= runs; run++) {
            Network network = Network.read(dir.resolve("rte6000-network.xiidm"));
            Crac crac;
            try (InputStream is = Files.newInputStream(dir.resolve("rte6000-crac.json"))) {
                crac = Crac.read("rte6000-crac.json", is, network);
            }
            long start = System.nanoTime();
            RaoResult raoResult = Rao.find("OpenRAO").run(RaoInput.build(network, crac).build(), raoParameters, ReportNode.NO_OP);
            double seconds = (System.nanoTime() - start) / 1e9;
            assertNotNull(raoResult);

            State preventiveState = crac.getPreventiveState();
            int preventiveRangeActions = raoResult.getActivatedRangeActionsDuringState(preventiveState).size();
            int curativeNetworkActions = 0;
            int curativeStatesWithActions = 0;
            for (State state : crac.getStates(crac.getLastInstant())) {
                int count = raoResult.getActivatedNetworkActionsDuringState(state).size();
                curativeNetworkActions += count;
                curativeStatesWithActions += count > 0 ? 1 : 0;
            }
            long constrainedInNAfterPreventive = crac.getFlowCnecs(preventiveState).stream()
                .filter(cnec -> raoResult.getMargin(crac.getPreventiveInstant(), cnec, Unit.MEGAWATT) < -1e-3).count();
            System.out.printf("SCALE_BENCH run=%d time=%.1fs costBefore=%.2f costAfter=%.2f preventiveRangeActions=%d constrainedInNAfterPreventive=%d"
                    + " curativeNetworkActions=%d curativeStatesWithActions=%d%n",
                run, seconds, raoResult.getCost(null), raoResult.getCost(crac.getLastInstant()),
                preventiveRangeActions, constrainedInNAfterPreventive, curativeNetworkActions, curativeStatesWithActions);
        }
    }
}
