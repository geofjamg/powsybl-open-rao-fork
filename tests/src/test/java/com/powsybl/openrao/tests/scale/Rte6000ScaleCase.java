/*
 * Copyright (c) 2026, RTE (http://www.rte-france.com)
 * This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at http://mozilla.org/MPL/2.0/.
 */

package com.powsybl.openrao.tests.scale;

import com.powsybl.commons.datasource.ReadOnlyMemDataSource;
import com.powsybl.contingency.BranchContingency;
import com.powsybl.contingency.Contingency;
import com.powsybl.contingency.ContingencyContext;
import com.powsybl.iidm.network.Branch;
import com.powsybl.iidm.network.Bus;
import com.powsybl.iidm.network.Generator;
import com.powsybl.iidm.network.IdentifiableType;
import com.powsybl.iidm.network.Importer;
import com.powsybl.iidm.network.Line;
import com.powsybl.iidm.network.Network;
import com.powsybl.iidm.network.NetworkFactory;
import com.powsybl.iidm.network.OperationalLimitsGroup;
import com.powsybl.iidm.network.Terminal;
import com.powsybl.iidm.network.TwoSides;
import com.powsybl.iidm.network.VoltageLevel;
import com.powsybl.loadflow.LoadFlowParameters;
import com.powsybl.openrao.data.crac.api.Crac;
import com.powsybl.openrao.data.crac.api.networkaction.ActionType;
import com.powsybl.openrao.data.crac.api.networkaction.NetworkActionAdder;
import com.powsybl.openrao.data.crac.api.parameters.CracCreationParameters;
import com.powsybl.openrao.data.crac.io.network.NetworkCracCreationContext;
import com.powsybl.openrao.data.crac.io.network.NetworkCracCreator;
import com.powsybl.openrao.data.crac.io.network.parameters.CriticalElements;
import com.powsybl.openrao.data.crac.io.network.parameters.MinAndMax;
import com.powsybl.openrao.data.crac.io.network.parameters.NetworkCracCreationParameters;
import com.powsybl.openrao.data.crac.io.network.parameters.RangeActionCosts;
import com.powsybl.security.SecurityAnalysis;
import com.powsybl.security.SecurityAnalysisParameters;
import com.powsybl.security.SecurityAnalysisResult;
import com.powsybl.security.SecurityAnalysisRunParameters;
import com.powsybl.security.monitor.StateMonitor;
import com.powsybl.security.results.BranchResult;
import com.powsybl.security.results.PostContingencyResult;
import com.powsybl.sensitivity.SensitivityAnalysis;
import com.powsybl.sensitivity.SensitivityAnalysisParameters;
import com.powsybl.sensitivity.SensitivityAnalysisResult;
import com.powsybl.sensitivity.SensitivityFactor;
import com.powsybl.sensitivity.SensitivityFunctionType;
import com.powsybl.sensitivity.SensitivityVariableType;
import org.jgrapht.alg.connectivity.BiconnectivityInspector;
import org.jgrapht.graph.Pseudograph;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.Deque;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Properties;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;

/**
 * A RAO test case at the scale of a national grid, built from the MATPOWER case {@code case6468rte} (a snapshot of
 * the French very high and high voltage grid, 6468 buses and 9000 branches).
 * <ul>
 *     <li>Contingencies: the loss of every branch whose two ends are above 200 kV.</li>
 *     <li>Flow limits: the case has no usable limit, so the permanent limit of every branch above 200 kV is set
 *     above its flows in N and after every contingency. Then the limits of a few lines are lowered: some below their
 *     flow in N (constraints in N), some below their highest flow after a contingency (constraints in N-1 only).</li>
 *     <li>CNECs: every branch above 200 kV in N; after a contingency, the branches loaded enough to be worth
 *     monitoring, at the outage and curative instants.</li>
 *     <li>Preventive remedial actions: redispatching on the generators which are the most sensitive to the
 *     constraints.</li>
 *     <li>Curative remedial actions: for every contingency which creates a constraint, topological actions close to
 *     the contingency and to the constrained lines: opening of a line, opening of the coupler of a substation (its
 *     bus is then split in two busbar sections), and closing of a line which is open in the initial
 *     situation.</li>
 * </ul>
 * The MATPOWER case has no switch: a coupler is created on the buses where it is opened by a remedial action, by
 * moving half of the branches on a second busbar section. Some lines are opened in
 * the initial situation to have lines to close.
 * <p>
 * All the flows used to build the case are DC flows. Everything is deterministic.
 *
 * @author Geoffroy Jamgotchian {@literal <geoffroy.jamgotchian at rte-france.com>}
 */
public final class Rte6000ScaleCase {

    private static final Logger LOGGER = LoggerFactory.getLogger(Rte6000ScaleCase.class);

    public static final String NETWORK_RESOURCE = "/files/scale/case6468rte.mat";
    public static final String PREVENTIVE_INSTANT_ID = "preventive";
    public static final String OUTAGE_INSTANT_ID = "outage";
    public static final String CURATIVE_INSTANT_ID = "curative";
    private static final String PROVIDER = "OpenLoadFlow";
    private static final double SQRT3 = Math.sqrt(3);

    /**
     * What can be tuned in the case. The default values give the case described in {@link Rte6000ScaleCase}.
     */
    public static final class Config {
        /** Branches whose two ends are above this nominal voltage (kV) are contingencies and critical branches. */
        private double minNominalV = 200;
        /** Limit of a line which is not constrained, as a ratio of its highest flow, in N or after a contingency. */
        private double limitHeadroom = 1.3;
        /** Number of lines whose limit is lowered below their flow in N. */
        private int constraintsInN = 4;
        /** Limit of these lines, as a ratio of their flow in N. */
        private double constraintInNLimitRatio = 0.98;
        /** Number of lines whose limit is lowered below their highest flow after a contingency, but not in N. */
        private int constraintsAfterContingencyOnly = 20;
        /** Limit of these lines, as a ratio of their highest flow after a contingency. */
        private double constraintAfterContingencyLimitRatio = 0.85;
        /** A contingency creates a constraint on a line constrained in N when it increases its flow by this ratio. */
        private double flowIncreaseCreatingConstraint = 1.02;
        /** Number of generators which can be redispatched in N. */
        private int redispatchedGenerators = 20;
        /** Average number of curative topological actions of a contingency which creates a constraint. */
        private int curativeActionsPerContingency = 10;
        /** Number of lines opened in the initial situation next to each lowered line, to have lines to close. */
        private int openedLinesPerConstraint = 2;
        /** After a contingency, a branch is a CNEC when the contingency changes its flow by more than this (MW)... */
        private double minFlowChange = 50;
        /** ... and when its flow is then above this ratio of its limit (0 to keep them all). */
        private double monitoredLoadingRatio = 0.5;
        /** Limit of the outage instant, as a ratio of the permanent limit. */
        private double outageLimitRatio = 1.4;
        /** Number of contingencies of a security analysis. */
        private int contingencyChunkSize = 400;

        public Config setMinNominalV(double minNominalV) {
            this.minNominalV = minNominalV;
            return this;
        }

        public Config setConstraintsInN(int constraintsInN) {
            this.constraintsInN = constraintsInN;
            return this;
        }

        public Config setConstraintsAfterContingencyOnly(int constraintsAfterContingencyOnly) {
            this.constraintsAfterContingencyOnly = constraintsAfterContingencyOnly;
            return this;
        }

        public Config setRedispatchedGenerators(int redispatchedGenerators) {
            this.redispatchedGenerators = redispatchedGenerators;
            return this;
        }

        public Config setCurativeActionsPerContingency(int curativeActionsPerContingency) {
            this.curativeActionsPerContingency = curativeActionsPerContingency;
            return this;
        }

        public Config setMinFlowChange(double minFlowChange) {
            this.minFlowChange = minFlowChange;
            return this;
        }

        public Config setMonitoredLoadingRatio(double monitoredLoadingRatio) {
            this.monitoredLoadingRatio = monitoredLoadingRatio;
            return this;
        }

        public Config setOutageLimitRatio(double outageLimitRatio) {
            this.outageLimitRatio = outageLimitRatio;
            return this;
        }
    }

    /**
     * The DC flows (MW, side one) of the critical branches in N and after every contingency.
     *
     * @param inN              flow of each critical branch, in the order of the critical branches
     * @param afterContingency for each contingency, in the order of the critical branches (NaN when the branch is
     *                         lost)
     */
    private record Flows(double[] inN, Map<String, float[]> afterContingency) {
    }

    private final Config config;
    private final Network network;
    private Crac crac;

    // the branches above the voltage threshold which are in service: contingencies and critical branches
    private final List<String> criticalBranchIds = new ArrayList<>();
    private final Map<String, Integer> criticalBranchIndex = new HashMap<>();
    // permanent limit (MW) of each critical branch
    private double[] limits;

    private final Set<String> linesConstrainedInN = new LinkedHashSet<>();
    private final Set<String> linesConstrainedAfterContingencyOnly = new LinkedHashSet<>();
    private final Set<String> linesOpenedInInitialSituation = new LinkedHashSet<>();
    private final Map<String, Set<String>> constrainedLinesByContingencyBranch = new TreeMap<>();
    private final Map<String, Set<String>> monitoredBranchesByContingencyBranch = new HashMap<>();
    private final Set<String> redispatchedGeneratorIds = new LinkedHashSet<>();
    private final Map<String, String> couplerByBus = new LinkedHashMap<>();
    private final Map<String, Set<String>> curativeActionsByContingency = new TreeMap<>();

    private Rte6000ScaleCase(Config config) {
        this.config = config;
        try (InputStream is = Objects.requireNonNull(Rte6000ScaleCase.class.getResourceAsStream(NETWORK_RESOURCE))) {
            ReadOnlyMemDataSource dataSource = new ReadOnlyMemDataSource("case6468rte");
            dataSource.putData("case6468rte.mat", is);
            // the nominal voltages are the ones of the case, not 1 kV
            Properties properties = new Properties();
            properties.put("matpower.import.ignore-base-voltage", "false");
            this.network = Importer.find("MATPOWER").importData(dataSource, NetworkFactory.findDefault(), properties);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    public static Rte6000ScaleCase build() {
        return build(new Config());
    }

    public static Rte6000ScaleCase build(Config config) {
        Rte6000ScaleCase scaleCase = new Rte6000ScaleCase(config);
        scaleCase.build0();
        return scaleCase;
    }

    public Network getNetwork() {
        return network;
    }

    public Crac getCrac() {
        return crac;
    }

    public Set<String> getLinesConstrainedInN() {
        return linesConstrainedInN;
    }

    public Set<String> getLinesConstrainedAfterContingencyOnly() {
        return linesConstrainedAfterContingencyOnly;
    }

    public Set<String> getLinesOpenedInInitialSituation() {
        return linesOpenedInInitialSituation;
    }

    /**
     * The contingencies which create a constraint (by the id of their branch), with the lines they constrain.
     */
    public Map<String, Set<String>> getConstrainedLinesByContingencyBranch() {
        return constrainedLinesByContingencyBranch;
    }

    public Set<String> getRedispatchedGeneratorIds() {
        return redispatchedGeneratorIds;
    }

    /**
     * The curative topological actions (by id) of each contingency (by CRAC id) which creates a constraint.
     */
    public Map<String, Set<String>> getCurativeActionsByContingency() {
        return curativeActionsByContingency;
    }

    public Set<String> getCouplerIds() {
        return new LinkedHashSet<>(couplerByBus.values());
    }

    public static String getContingencyId(String branchId) {
        return "CO_" + branchId;
    }

    private void build0() {
        // 1. lines with a lowered limit, chosen on the flows of the case as it is
        updateCriticalBranches();
        Flows flows = computeFlows();
        chooseLoweredLines(flows);

        // 2. lines opened in the initial situation next to them, which changes the flows
        openLinesInInitialSituation(flows);
        updateCriticalBranches();
        flows = computeFlows();

        // 3. limits, constraints and monitored branches
        setLimits(flows);
        findContingenciesCreatingConstraints(flows);
        findMonitoredBranches(flows);
        chooseRedispatchedGenerators(flows);

        // 4. CRAC
        createCrac();
        addCurativeTopologicalActions();
        logSummary();
    }

    // ------------------------------------------------------------------------------------------------------------
    // Network description

    private boolean isAboveVoltageThreshold(Branch<?> branch) {
        return branch.getTerminal1().getVoltageLevel().getNominalV() > config.minNominalV
            && branch.getTerminal2().getVoltageLevel().getNominalV() > config.minNominalV;
    }

    private static boolean isInService(Branch<?> branch) {
        return branch.getTerminal1().isConnected() && branch.getTerminal2().isConnected();
    }

    private static boolean isLine(Branch<?> branch) {
        return branch instanceof Line;
    }

    private void updateCriticalBranches() {
        criticalBranchIds.clear();
        criticalBranchIndex.clear();
        network.getBranchStream()
            .filter(this::isAboveVoltageThreshold)
            .filter(Rte6000ScaleCase::isInService)
            .map(Branch::getId)
            .sorted()
            .forEach(id -> {
                criticalBranchIndex.put(id, criticalBranchIds.size());
                criticalBranchIds.add(id);
            });
    }

    /**
     * A voltage level of the case may have several buses, which are not linked to each other: the topology is
     * described by bus.
     */
    private static String getBusId(Branch<?> branch, TwoSides side) {
        return branch.getTerminal(side).getBusBreakerView().getConnectableBus().getId();
    }

    /**
     * The graph of the buses linked by the branches in service, whatever their voltage.
     */
    private Pseudograph<String, String> createGraph() {
        Pseudograph<String, String> graph = new Pseudograph<>(String.class);
        network.getBusBreakerView().getBusStream().map(Bus::getId).forEach(graph::addVertex);
        network.getBranchStream().filter(Rte6000ScaleCase::isInService)
            .forEach(branch -> graph.addEdge(getBusId(branch, TwoSides.ONE), getBusId(branch, TwoSides.TWO), branch.getId()));
        return graph;
    }

    /**
     * The branches whose loss splits the network.
     */
    private Set<String> findBridges() {
        return new BiconnectivityInspector<>(createGraph()).getBridges();
    }

    /**
     * The critical branches by bus.
     */
    private Map<String, List<String>> getCriticalBranchesByBus() {
        Map<String, List<String>> branchesByBus = new HashMap<>();
        for (String branchId : criticalBranchIds) {
            Branch<?> branch = network.getBranch(branchId);
            branchesByBus.computeIfAbsent(getBusId(branch, TwoSides.ONE), k -> new ArrayList<>()).add(branchId);
            branchesByBus.computeIfAbsent(getBusId(branch, TwoSides.TWO), k -> new ArrayList<>()).add(branchId);
        }
        return branchesByBus;
    }

    /**
     * The buses reached from the ends of some branches through critical branches, with their distance
     * (number of branches), in the order they are reached.
     */
    private Map<String, Integer> getNeighbourhood(Set<String> branchIds, int maxDistance, Map<String, List<String>> branchesByBus) {
        Map<String, Integer> distances = new LinkedHashMap<>();
        Deque<String> queue = new ArrayDeque<>();
        for (String branchId : new TreeSet<>(branchIds)) {
            Branch<?> branch = network.getBranch(branchId);
            for (TwoSides side : TwoSides.values()) {
                String busId = getBusId(branch, side);
                if (distances.putIfAbsent(busId, 0) == null) {
                    queue.add(busId);
                }
            }
        }
        while (!queue.isEmpty()) {
            String busId = queue.poll();
            int distance = distances.get(busId);
            if (distance == maxDistance) {
                continue;
            }
            for (String branchId : branchesByBus.getOrDefault(busId, List.of())) {
                Branch<?> branch = network.getBranch(branchId);
                for (TwoSides side : TwoSides.values()) {
                    String otherBusId = getBusId(branch, side);
                    if (distances.putIfAbsent(otherBusId, distance + 1) == null) {
                        queue.add(otherBusId);
                    }
                }
            }
        }
        return distances;
    }

    // ------------------------------------------------------------------------------------------------------------
    // Flows

    private static LoadFlowParameters createLoadFlowParameters() {
        return new LoadFlowParameters()
            .setDc(true)
            .setDistributedSlack(true)
            .setBalanceType(LoadFlowParameters.BalanceType.PROPORTIONAL_TO_GENERATION_P);
    }

    /**
     * DC flows of the critical branches in N and after the loss of each of them.
     */
    private Flows computeFlows() {
        long start = System.currentTimeMillis();
        SecurityAnalysisParameters parameters = new SecurityAnalysisParameters().setLoadFlowParameters(createLoadFlowParameters());
        StateMonitor monitor = new StateMonitor(ContingencyContext.all(), new HashSet<>(criticalBranchIds), Set.of(), Set.of());
        double[] inN = new double[criticalBranchIds.size()];
        Map<String, float[]> afterContingency = new HashMap<>();
        for (int from = 0; from < criticalBranchIds.size(); from += config.contingencyChunkSize) {
            List<String> chunk = criticalBranchIds.subList(from, Math.min(from + config.contingencyChunkSize, criticalBranchIds.size()));
            List<Contingency> contingencies = chunk.stream().map(id -> new Contingency(id, new BranchContingency(id))).toList();
            SecurityAnalysisRunParameters runParameters = new SecurityAnalysisRunParameters()
                .setSecurityAnalysisParameters(parameters)
                .addMonitor(monitor);
            SecurityAnalysisResult result = SecurityAnalysis.find(PROVIDER).run(network, contingencies, runParameters).getResult();
            if (from == 0) {
                Arrays.fill(inN, Double.NaN);
                for (BranchResult branchResult : result.getPreContingencyResult().getNetworkResult().getBranchResults()) {
                    inN[criticalBranchIndex.get(branchResult.getBranchId())] = branchResult.getP1();
                }
            }
            for (PostContingencyResult postContingencyResult : result.getPostContingencyResults()) {
                float[] values = new float[criticalBranchIds.size()];
                Arrays.fill(values, Float.NaN);
                for (BranchResult branchResult : postContingencyResult.getNetworkResult().getBranchResults()) {
                    values[criticalBranchIndex.get(branchResult.getBranchId())] = (float) branchResult.getP1();
                }
                String contingencyBranchId = postContingencyResult.getContingency().getId();
                values[criticalBranchIndex.get(contingencyBranchId)] = Float.NaN;
                afterContingency.put(contingencyBranchId, values);
            }
        }
        LOGGER.info("DC flows of {} branches after {} contingencies computed in {} ms", criticalBranchIds.size(), afterContingency.size(), System.currentTimeMillis() - start);
        return new Flows(inN, afterContingency);
    }

    /**
     * Highest flow (absolute value) of each critical branch after a contingency.
     */
    private double[] getHighestFlowsAfterContingency(Flows flows) {
        double[] highest = new double[criticalBranchIds.size()];
        for (float[] values : flows.afterContingency().values()) {
            for (int i = 0; i < values.length; i++) {
                if (!Float.isNaN(values[i])) {
                    highest[i] = Math.max(highest[i], Math.abs(values[i]));
                }
            }
        }
        return highest;
    }

    // ------------------------------------------------------------------------------------------------------------
    // Constraints

    private void chooseLoweredLines(Flows flows) {
        Set<String> bridges = findBridges();
        Map<String, List<String>> branchesByBus = getCriticalBranchesByBus();
        double[] highest = getHighestFlowsAfterContingency(flows);
        List<String> candidates = criticalBranchIds.stream()
            .filter(id -> isLine(network.getBranch(id)))
            .filter(id -> !bridges.contains(id))
            .filter(id -> !Double.isNaN(flows.inN()[criticalBranchIndex.get(id)]))
            .toList();
        Set<String> chosen = new LinkedHashSet<>();

        // in N: the most loaded lines, far from each other. No contingency increases their flow too much, otherwise
        // they would be constrained at the outage instant, before any curative action, whatever is done in N
        candidates.stream()
            .filter(id -> {
                int i = criticalBranchIndex.get(id);
                double flowInN = Math.abs(flows.inN()[i]);
                return highest[i] >= config.flowIncreaseCreatingConstraint * flowInN && highest[i] <= 1.25 * flowInN;
            })
            .sorted(Comparator.comparingDouble((String id) -> -Math.abs(flows.inN()[criticalBranchIndex.get(id)])).thenComparing(Comparator.naturalOrder()))
            .forEach(id -> {
                if (linesConstrainedInN.size() < config.constraintsInN && isFarFrom(id, chosen, 8, branchesByBus)) {
                    linesConstrainedInN.add(id);
                    chosen.add(id);
                }
            });

        // after a contingency only: loaded lines whose flow is much higher after some contingency than in N
        candidates.stream()
            .filter(id -> {
                int i = criticalBranchIndex.get(id);
                double flowInN = Math.abs(flows.inN()[i]);
                return flowInN >= 100 && highest[i] >= 1.3 * flowInN;
            })
            .sorted(Comparator.comparingDouble((String id) -> -highest[criticalBranchIndex.get(id)]).thenComparing(Comparator.naturalOrder()))
            .forEach(id -> {
                if (linesConstrainedAfterContingencyOnly.size() < config.constraintsAfterContingencyOnly && isFarFrom(id, chosen, 5, branchesByBus)) {
                    linesConstrainedAfterContingencyOnly.add(id);
                    chosen.add(id);
                }
            });
    }

    private boolean isFarFrom(String branchId, Set<String> otherBranchIds, int minDistance, Map<String, List<String>> branchesByBus) {
        if (otherBranchIds.isEmpty()) {
            return true;
        }
        Map<String, Integer> neighbourhood = getNeighbourhood(Set.of(branchId), minDistance, branchesByBus);
        return otherBranchIds.stream().map(network::getBranch)
            .noneMatch(other -> neighbourhood.containsKey(getBusId(other, TwoSides.ONE)) || neighbourhood.containsKey(getBusId(other, TwoSides.TWO)));
    }

    /**
     * Opens lightly loaded lines next to the lowered lines, without splitting the network.
     */
    private void openLinesInInitialSituation(Flows flows) {
        Map<String, List<String>> branchesByBus = getCriticalBranchesByBus();
        Set<String> loweredLines = new LinkedHashSet<>(linesConstrainedInN);
        loweredLines.addAll(linesConstrainedAfterContingencyOnly);
        for (String loweredLine : loweredLines) {
            Map<String, Integer> neighbourhood = getNeighbourhood(Set.of(loweredLine), 2, branchesByBus);
            List<String> candidates = neighbourhood.keySet().stream()
                .flatMap(busId -> branchesByBus.getOrDefault(busId, List.of()).stream())
                .distinct()
                .filter(id -> !loweredLines.contains(id) && !linesOpenedInInitialSituation.contains(id))
                .filter(id -> isLine(network.getBranch(id)))
                .filter(id -> Math.abs(flows.inN()[criticalBranchIndex.get(id)]) >= 10)
                .sorted(Comparator.comparingDouble((String id) -> Math.abs(flows.inN()[criticalBranchIndex.get(id)])).thenComparing(Comparator.naturalOrder()))
                .toList();
            int opened = 0;
            for (String candidate : candidates) {
                if (opened == config.openedLinesPerConstraint) {
                    break;
                }
                // the bridges change each time a line is opened
                if (!findBridges().contains(candidate)) {
                    Branch<?> branch = network.getBranch(candidate);
                    branch.getTerminal1().disconnect();
                    branch.getTerminal2().disconnect();
                    linesOpenedInInitialSituation.add(candidate);
                    opened++;
                }
            }
        }
    }

    /**
     * Sets the permanent limit of every critical branch above all its flows, except the ones of the lowered lines.
     */
    private void setLimits(Flows flows) {
        double[] highest = getHighestFlowsAfterContingency(flows);
        limits = new double[criticalBranchIds.size()];
        for (int i = 0; i < limits.length; i++) {
            String branchId = criticalBranchIds.get(i);
            double flowInN = Double.isNaN(flows.inN()[i]) ? 0 : Math.abs(flows.inN()[i]);
            if (linesConstrainedInN.contains(branchId)) {
                limits[i] = config.constraintInNLimitRatio * flowInN;
            } else if (linesConstrainedAfterContingencyOnly.contains(branchId)) {
                limits[i] = Math.max(1.1 * flowInN, config.constraintAfterContingencyLimitRatio * highest[i]);
            } else {
                limits[i] = Math.max(20, config.limitHeadroom * Math.max(flowInN, highest[i]));
            }
        }
        // only the critical branches have limits
        for (Branch<?> branch : network.getBranches()) {
            branch.getOperationalLimitsGroups1().stream().map(OperationalLimitsGroup::getId).toList().forEach(branch::removeOperationalLimitsGroup1);
            branch.getOperationalLimitsGroups2().stream().map(OperationalLimitsGroup::getId).toList().forEach(branch::removeOperationalLimitsGroup2);
        }
        for (int i = 0; i < limits.length; i++) {
            Branch<?> branch = network.getBranch(criticalBranchIds.get(i));
            branch.getOrCreateSelectedOperationalLimitsGroup1().newCurrentLimits()
                .setPermanentLimit(toAmperes(limits[i], branch.getTerminal1()))
                .add();
            branch.getOrCreateSelectedOperationalLimitsGroup2().newCurrentLimits()
                .setPermanentLimit(toAmperes(limits[i], branch.getTerminal2()))
                .add();
        }
    }

    private static double toAmperes(double megawatts, Terminal terminal) {
        return megawatts * 1000 / (SQRT3 * terminal.getVoltageLevel().getNominalV());
    }

    private void findContingenciesCreatingConstraints(Flows flows) {
        flows.afterContingency().forEach((contingencyBranchId, values) -> {
            for (String line : linesConstrainedInN) {
                int i = criticalBranchIndex.get(line);
                if (!Float.isNaN(values[i]) && Math.abs(values[i]) >= config.flowIncreaseCreatingConstraint * Math.abs(flows.inN()[i])) {
                    constrainedLinesByContingencyBranch.computeIfAbsent(contingencyBranchId, k -> new TreeSet<>()).add(line);
                }
            }
            for (String line : linesConstrainedAfterContingencyOnly) {
                int i = criticalBranchIndex.get(line);
                if (!Float.isNaN(values[i]) && Math.abs(values[i]) > limits[i]) {
                    constrainedLinesByContingencyBranch.computeIfAbsent(contingencyBranchId, k -> new TreeSet<>()).add(line);
                }
            }
        });
    }

    /**
     * After a contingency, the branches which are loaded enough, and at least the most loaded one so that every
     * contingency is simulated.
     */
    private void findMonitoredBranches(Flows flows) {
        for (Map.Entry<String, float[]> e : flows.afterContingency().entrySet()) {
            String contingencyBranchId = e.getKey();
            float[] values = e.getValue();
            Set<String> monitored = new HashSet<>();
            int mostLoaded = -1;
            double highestLoading = -1;
            for (int i = 0; i < values.length; i++) {
                if (Float.isNaN(values[i])) {
                    continue;
                }
                double loading = Math.abs(values[i]) / limits[i];
                // a branch whose flow is not changed by the contingency is already monitored in N
                boolean influenced = Math.abs(values[i] - flows.inN()[i]) >= config.minFlowChange;
                if (loading >= config.monitoredLoadingRatio && influenced) {
                    monitored.add(criticalBranchIds.get(i));
                }
                if (loading > highestLoading) {
                    highestLoading = loading;
                    mostLoaded = i;
                }
            }
            if (mostLoaded >= 0) {
                monitored.add(criticalBranchIds.get(mostLoaded));
            }
            monitored.addAll(constrainedLinesByContingencyBranch.getOrDefault(contingencyBranchId, Set.of()));
            monitoredBranchesByContingencyBranch.put(contingencyBranchId, monitored);
        }
    }

    // ------------------------------------------------------------------------------------------------------------
    // Redispatching

    /**
     * The generators which can relieve the most the lines constrained in N: for each line in turn, the generator
     * which relieves it the most by decreasing its production, then the one which does by increasing it. What a
     * generator can do is its sensitivity on the flow of the line times the power it can still lose or gain.
     */
    private void chooseRedispatchedGenerators(Flows flows) {
        List<String> lines = new ArrayList<>(linesConstrainedInN);
        List<String> generatorIds = network.getGeneratorStream()
            .filter(generator -> generator.getTerminal().isConnected())
            .filter(generator -> generator.getMaxP() - generator.getMinP() >= 100)
            .map(Generator::getId)
            .sorted()
            .toList();
        List<SensitivityFactor> factors = new ArrayList<>();
        for (String line : lines) {
            for (String generatorId : generatorIds) {
                factors.add(new SensitivityFactor(SensitivityFunctionType.BRANCH_ACTIVE_POWER_1, line,
                    SensitivityVariableType.INJECTION_ACTIVE_POWER, generatorId, false, ContingencyContext.none()));
            }
        }
        SensitivityAnalysisParameters parameters = new SensitivityAnalysisParameters().setLoadFlowParameters(createLoadFlowParameters());
        SensitivityAnalysisResult result = SensitivityAnalysis.find(PROVIDER).run(network, factors, List.of(), List.of(), parameters);

        // for each line, the generators sorted by the relief they give when decreasing, and when increasing
        List<List<String>> rankings = new ArrayList<>();
        for (String line : lines) {
            double flowSign = Math.signum(flows.inN()[criticalBranchIndex.get(line)]);
            for (boolean decrease : List.of(true, false)) {
                Map<String, Double> reliefs = new HashMap<>();
                for (String generatorId : generatorIds) {
                    Generator generator = network.getGenerator(generatorId);
                    // increase of the absolute value of the flow for one more MW produced
                    double sensitivity = flowSign * result.getBranchFlow1SensitivityValue(generatorId, line, SensitivityVariableType.INJECTION_ACTIVE_POWER);
                    double availablePower = decrease ? generator.getTargetP() - generator.getMinP() : generator.getMaxP() - generator.getTargetP();
                    double relief = (decrease ? sensitivity : -sensitivity) * Math.max(0, availablePower);
                    if (relief > 0) {
                        reliefs.put(generatorId, relief);
                    }
                }
                rankings.add(reliefs.keySet().stream()
                    .sorted(Comparator.comparingDouble((String id) -> -reliefs.get(id)).thenComparing(Comparator.naturalOrder()))
                    .toList());
            }
        }
        for (int rank = 0; rank < generatorIds.size() && redispatchedGeneratorIds.size() < config.redispatchedGenerators; rank++) {
            for (List<String> ranking : rankings) {
                if (rank < ranking.size() && redispatchedGeneratorIds.size() < config.redispatchedGenerators) {
                    redispatchedGeneratorIds.add(ranking.get(rank));
                }
            }
        }
    }

    // ------------------------------------------------------------------------------------------------------------
    // CRAC

    private void createCrac() {
        CracCreationParameters cracCreationParameters = new CracCreationParameters();
        cracCreationParameters.setDefaultMonitoredLineSide(CracCreationParameters.MonitoredLineSide.MONITOR_LINES_ON_SIDE_ONE);
        NetworkCracCreationParameters parameters = new NetworkCracCreationParameters(null, List.of(CURATIVE_INSTANT_ID));
        cracCreationParameters.addExtension(NetworkCracCreationParameters.class, parameters);

        Set<String> criticalBranches = new HashSet<>(criticalBranchIds);
        parameters.getContingencies().setBranchFilter(branch -> criticalBranches.contains(branch.getId()));

        CriticalElements criticalElements = parameters.getCriticalElements();
        criticalElements.setThresholdDefinition(CriticalElements.ThresholdDefinition.PERM_LIMIT_MULTIPLIER);
        criticalElements.setLimitMultiplierPerInstant(Map.of(
            PREVENTIVE_INSTANT_ID, 1.,
            OUTAGE_INSTANT_ID, config.outageLimitRatio,
            CURATIVE_INSTANT_ID, 1.));
        criticalElements.setOptimizedMonitoredProvider((branch, contingency, context) -> {
            boolean optimized;
            if (!criticalBranches.contains(branch.getId())) {
                optimized = false;
            } else if (contingency == null) {
                optimized = true;
            } else {
                String contingencyBranchId = contingency.getElements().get(0).getId();
                optimized = monitoredBranchesByContingencyBranch.getOrDefault(contingencyBranchId, Set.of()).contains(branch.getId());
            }
            return new CriticalElements.OptimizedMonitored(optimized, false);
        });

        parameters.getPstRangeActions().setCountryFilter(Set.of());
        parameters.getCountertradingRangeActions().setCountryFilter(Set.of());
        parameters.getRedispatchingRangeActions().setRdRaPredicate((injection, instant, context) ->
            instant.isPreventive() && injection.getType() == IdentifiableType.GENERATOR && redispatchedGeneratorIds.contains(injection.getId()));
        parameters.getRedispatchingRangeActions().setRaCostsProvider((injection, instant) -> new RangeActionCosts(0, 50, 50));
        parameters.getRedispatchingRangeActions().setRaRangeProvider((injection, instant) -> new MinAndMax<>(null, null));

        NetworkCracCreationContext context = NetworkCracCreator.createCrac(network, cracCreationParameters);
        crac = context.getCrac();
    }

    /**
     * For each contingency which creates a constraint, topological actions on the elements which are the closest to
     * the contingency and to the lines it constrains.
     */
    private void addCurativeTopologicalActions() {
        Set<String> bridges = findBridges();
        Map<String, List<String>> branchesByBus = getCriticalBranchesByBus();
        Map<String, List<String>> openedLinesByBus = new HashMap<>();
        for (String openedLine : linesOpenedInInitialSituation) {
            Branch<?> branch = network.getBranch(openedLine);
            openedLinesByBus.computeIfAbsent(getBusId(branch, TwoSides.ONE), k -> new ArrayList<>()).add(openedLine);
            openedLinesByBus.computeIfAbsent(getBusId(branch, TwoSides.TWO), k -> new ArrayList<>()).add(openedLine);
        }
        // action id -> contingencies after which it is available
        Map<String, Set<String>> contingenciesByAction = new LinkedHashMap<>();
        Map<String, Runnable> actionCreators = new HashMap<>();

        int index = 0;
        for (Map.Entry<String, Set<String>> e : constrainedLinesByContingencyBranch.entrySet()) {
            String contingencyBranchId = e.getKey();
            Set<String> constrainedLines = e.getValue();
            Set<String> anchors = new TreeSet<>(constrainedLines);
            anchors.add(contingencyBranchId);
            // the number of actions varies around its average
            int actionCount = Math.max(1, config.curativeActionsPerContingency - 2 + index++ % 5);
            int maxClosings = Math.max(1, actionCount / 5);
            int maxCouplers = Math.max(1, 2 * actionCount / 5);

            Map<String, Integer> neighbourhood = getNeighbourhood(anchors, 4, branchesByBus);
            Set<String> closings = new LinkedHashSet<>();
            Set<String> couplers = new LinkedHashSet<>();
            Set<String> openings = new LinkedHashSet<>();
            for (String busId : neighbourhood.keySet()) {
                for (String openedLine : openedLinesByBus.getOrDefault(busId, List.of())) {
                    if (closings.size() < maxClosings) {
                        closings.add(openedLine);
                    }
                }
                List<String> branches = branchesByBus.getOrDefault(busId, List.of());
                if (couplers.size() < maxCouplers && branches.size() >= 4) {
                    couplers.add(busId);
                }
                for (String branchId : branches) {
                    if (openings.size() < actionCount && !anchors.contains(branchId) && !bridges.contains(branchId)
                        && !linesConstrainedInN.contains(branchId) && !linesConstrainedAfterContingencyOnly.contains(branchId)) {
                        openings.add(branchId);
                    }
                }
            }
            String contingencyId = getContingencyId(contingencyBranchId);
            Set<String> actionIds = new LinkedHashSet<>();
            for (String line : closings) {
                String actionId = "CLOSE_" + line;
                actionCreators.putIfAbsent(actionId, () -> newTerminalsConnectionAction(actionId, line, ActionType.CLOSE, contingenciesByAction.get(actionId)));
                actionIds.add(actionId);
            }
            for (String busId : couplers) {
                String actionId = "OPEN_COUPLER_" + busId;
                actionCreators.putIfAbsent(actionId, () -> newOpenCouplerAction(actionId, busId, branchesByBus.get(busId), contingenciesByAction.get(actionId)));
                actionIds.add(actionId);
            }
            for (String branchId : openings) {
                if (actionIds.size() >= actionCount) {
                    break;
                }
                String actionId = "OPEN_" + branchId;
                actionCreators.putIfAbsent(actionId, () -> newTerminalsConnectionAction(actionId, branchId, ActionType.OPEN, contingenciesByAction.get(actionId)));
                actionIds.add(actionId);
            }
            actionIds.forEach(actionId -> contingenciesByAction.computeIfAbsent(actionId, k -> new TreeSet<>()).add(contingencyId));
            curativeActionsByContingency.put(contingencyId, actionIds);
        }
        contingenciesByAction.keySet().forEach(actionId -> actionCreators.get(actionId).run());
    }

    private void newTerminalsConnectionAction(String actionId, String branchId, ActionType actionType, Set<String> contingencyIds) {
        NetworkActionAdder adder = crac.newNetworkAction()
            .withId(actionId)
            .withOperator("RTE")
            .newTerminalsConnectionAction()
                .withNetworkElement(branchId)
                .withActionType(actionType)
                .add();
        addUsageRulesAndAdd(adder, contingencyIds);
    }

    private void newOpenCouplerAction(String actionId, String busId, List<String> branchIds, Set<String> contingencyIds) {
        NetworkActionAdder adder = crac.newNetworkAction()
            .withId(actionId)
            .withOperator("RTE")
            .newSwitchAction()
                .withNetworkElement(createCoupler(busId, branchIds))
                .withActionType(ActionType.OPEN)
                .add();
        addUsageRulesAndAdd(adder, contingencyIds);
    }

    private void addUsageRulesAndAdd(NetworkActionAdder adder, Set<String> contingencyIds) {
        for (String contingencyId : contingencyIds) {
            adder.newOnContingencyStateUsageRule()
                .withContingency(contingencyId)
                .withInstant(CURATIVE_INSTANT_ID)
                .add();
        }
        adder.add();
    }

    /**
     * Splits a bus in two busbar sections linked by a closed coupler: one critical branch out of two moves to the
     * second section, which changes nothing as long as the coupler is closed.
     *
     * @return the id of the coupler
     */
    private String createCoupler(String busId, List<String> branchIds) {
        String couplerId = couplerByBus.get(busId);
        if (couplerId != null) {
            return couplerId;
        }
        couplerId = "COUPLER_" + busId;
        VoltageLevel voltageLevel = network.getBusBreakerView().getBus(busId).getVoltageLevel();
        String secondBusId = busId + "_B2";
        voltageLevel.getBusBreakerView().newBus().setId(secondBusId).add();
        voltageLevel.getBusBreakerView().newSwitch()
            .setId(couplerId)
            .setBus1(busId)
            .setBus2(secondBusId)
            .setOpen(false)
            .add();
        List<String> sortedBranchIds = branchIds.stream().sorted().toList();
        for (int i = 1; i < sortedBranchIds.size(); i += 2) {
            Branch<?> branch = network.getBranch(sortedBranchIds.get(i));
            for (TwoSides side : TwoSides.values()) {
                if (getBusId(branch, side).equals(busId)) {
                    branch.getTerminal(side).getBusBreakerView().moveConnectable(secondBusId, true);
                }
            }
        }
        couplerByBus.put(busId, couplerId);
        return couplerId;
    }

    private void logSummary() {
        LOGGER.info("Lines constrained in N: {}", linesConstrainedInN);
        LOGGER.info("Lines constrained after a contingency only: {}", linesConstrainedAfterContingencyOnly);
        LOGGER.info("Lines opened in the initial situation: {}", linesOpenedInInitialSituation);
        LOGGER.info("Redispatched generators: {}", redispatchedGeneratorIds);
        Map<String, Long> contingenciesByConstrainedLine = new TreeMap<>();
        constrainedLinesByContingencyBranch.values().forEach(lines -> lines.forEach(line -> contingenciesByConstrainedLine.merge(line, 1L, Long::sum)));
        LOGGER.info("Number of contingencies constraining each line: {}", contingenciesByConstrainedLine);
        LOGGER.info("Branches monitored after a contingency: {} (flow changed by more than {} MW and above {} % of the limit)",
            monitoredBranchesByContingencyBranch.values().stream().mapToInt(Set::size).sum(), config.minFlowChange, 100 * config.monitoredLoadingRatio);
        LOGGER.info("{} contingencies, {} of them create a constraint", crac.getContingencies().size(), constrainedLinesByContingencyBranch.size());
        LOGGER.info("{} flow CNECs ({} in N)", crac.getFlowCnecs().size(), crac.getFlowCnecs(crac.getPreventiveState()).size());
        LOGGER.info("{} injection range actions, {} network actions ({} couplers), {} curative actions per constraining contingency on average",
            crac.getInjectionRangeActions().size(), crac.getNetworkActions().size(), couplerByBus.size(),
            curativeActionsByContingency.values().stream().mapToInt(Set::size).average().orElse(0));
    }
}
