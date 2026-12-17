package io.casehub.agency.orchestration.multiswarm;

import io.casehub.agency.deliberation.belief.Belief;
import io.casehub.agency.deliberation.belief.BeliefSet;
import io.casehub.agency.deliberation.belief.ConsistencyChecker;
import io.casehub.agency.orchestration.degradation.DegradedEvent;
import io.casehub.agency.orchestration.loop.DecisionLoopDescriptor;
import io.casehub.agency.orchestration.loop.DecisionOutcome;
import io.casehub.agency.orchestration.multiswarm.MultiSwarmSignal.Finding;
import io.casehub.agency.orchestration.topology.CoordinationFeedback;
import io.casehub.agency.orchestration.topology.CoordinationPlan;
import io.casehub.agency.orchestration.topology.FeedbackSignal;
import io.casehub.agency.orchestration.topology.SwarmAwareRuntime;
import io.casehub.agency.orchestration.topology.SwarmAwareTopology;
import io.casehub.agency.orchestration.topology.TopologyContext;
import io.casehub.api.model.coordination.CommunicationMode;
import io.casehub.api.model.coordination.DecisionScope;
import io.casehub.api.model.coordination.ObservationStrategy;
import io.casehub.api.model.coordination.SwarmCoordinationEvent;
import io.casehub.api.model.coordination.SwarmDescriptor;
import io.casehub.api.model.coordination.TopologyDescriptor;
import io.casehub.api.model.coordination.TopologyType;
import io.casehub.api.model.stigmergy.SwarmProgress;
import io.casehub.api.spi.coordination.CrossSwarmConvergenceEvaluator;
import io.casehub.api.spi.coordination.MultiSwarmRegistry;
import io.casehub.api.spi.coordination.RegistryListener;
import io.casehub.platform.agent.AgentProvider;
import io.casehub.platform.agent.budget.AutonomyBudgetPool;
import io.casehub.platform.agent.budget.BudgetPriority;
import org.jspecify.annotations.Nullable;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Supplier;

public class MultiSwarmTopology implements SwarmAwareTopology, RegistryListener, AutoCloseable {

    private final           MultiSwarmRegistry                  registry;
    private final           CoordinationBus<MultiSwarmSignal>   bus;
    private final           Supplier<RelevanceScorer>           scorerFactory;
    private final           Supplier<EscalationGate>            gateFactory;
    private final           ConsistencyChecker<SwarmConclusion> consistencyChecker;
    private final @Nullable CrossSwarmConvergenceEvaluator      convergenceEvaluator;
    private final @Nullable AgentProvider                       agentProvider;
    private final           boolean                             evictBeliefsOnCompletion;
    private final @Nullable ConflictMediator                    conflictMediator;

    private final ConcurrentHashMap<UUID, MultiSwarmRuntime> activeRuntimes = new ConcurrentHashMap<>();

    MultiSwarmTopology(MultiSwarmRegistry registry,
                       Supplier<RelevanceScorer> scorerFactory,
                       Supplier<EscalationGate> gateFactory,
                       ConsistencyChecker<SwarmConclusion> consistencyChecker,
                       @Nullable CrossSwarmConvergenceEvaluator convergenceEvaluator,
                       int replayBufferSize,
                       @Nullable AgentProvider agentProvider,
                       boolean evictBeliefsOnCompletion,
                       @Nullable ConflictMediator conflictMediator) {
        this.registry                 = registry;
        this.bus                      = new CoordinationBus<>(replayBufferSize);
        this.scorerFactory            = scorerFactory;
        this.gateFactory              = gateFactory;
        this.consistencyChecker       = consistencyChecker;
        this.convergenceEvaluator     = convergenceEvaluator;
        this.agentProvider            = agentProvider;
        this.evictBeliefsOnCompletion = evictBeliefsOnCompletion;
        this.conflictMediator         = conflictMediator;
    }

    public static MultiSwarmTopologyBuilder builder() {
        return new MultiSwarmTopologyBuilder();
    }

    @Override
    public TopologyDescriptor describeTopology(UUID caseId) {
        return new TopologyDescriptor(TopologyType.MULTI_SWARM, Map.of());
    }

    @Override
    public SwarmAwareRuntime configure(TopologyContext context) {
        var runtime = new MultiSwarmRuntime(this, context);
        activeRuntimes.put(context.caseId(), runtime);
        for (SwarmDescriptor existing : registry.activeSwarms(context.caseId())) {
            runtime.onSwarmRegistered(existing.swarmId());
        }
        return runtime;
    }

    @Override
    public void onRegistered(SwarmDescriptor descriptor) {
        var runtime = activeRuntimes.get(descriptor.caseId());
        if (runtime != null) {
            runtime.onSwarmRegistered(descriptor.swarmId());
        }
    }

    @Override
    public void onDeregistered(UUID swarmId) {
        for (var runtime : activeRuntimes.values()) {
            runtime.onSwarmDeregistered(swarmId);
        }
    }

    @Override
    public void onInterestsUpdated(UUID swarmId, Set<String> capabilities) {
        var descriptor = registry.get(swarmId);
        if (descriptor != null) {
            var runtime = activeRuntimes.get(descriptor.caseId());
            if (runtime != null) {
                runtime.onInterestsUpdated(swarmId);
            }
        }
    }

    MultiSwarmRegistry registry()                                   {return registry;}

    public CoordinationBus<MultiSwarmSignal> signalBus()            {return bus;}

    Supplier<RelevanceScorer> scorerFactory()                       {return scorerFactory;}

    Supplier<EscalationGate> gateFactory()                          {return gateFactory;}

    ConsistencyChecker<SwarmConclusion> consistencyChecker()        {return consistencyChecker;}

    @Nullable CrossSwarmConvergenceEvaluator convergenceEvaluator() {return convergenceEvaluator;}

    boolean evictBeliefsOnCompletion()                              {return evictBeliefsOnCompletion;}

    @Nullable ConflictMediator conflictMediator()                   {return conflictMediator;}

    @Override
    public void close() {
        for (var runtime : activeRuntimes.values()) {
            runtime.close();
        }
        activeRuntimes.clear();
        bus.close();
    }

    public static class MultiSwarmRuntime implements SwarmAwareRuntime {

        private final    MultiSwarmTopology                 topology;
        private final    UUID                               caseId;
        private final    CoordinationPlan                   plan;
        private final    CoordinationBus.Subscription       busSubscription;
        private final @Nullable ConflictMediator            runtimeMediator;
        private volatile boolean                            closed;

        private final ConcurrentHashMap<UUID, RelevanceScorer>     relevanceScorers     = new ConcurrentHashMap<>();
        private final ConcurrentHashMap<UUID, EscalationGate>      escalationGates      = new ConcurrentHashMap<>();
        private final AtomicReference<BeliefSet<SwarmConclusion>>   beliefSet            = new AtomicReference<>(new BeliefSet<>());
        private final ConcurrentHashMap<UUID, SwarmProgress>        latestProgress       = new ConcurrentHashMap<>();
        private final ConcurrentHashMap<UUID, Set<String>>          resourceClaims       = new ConcurrentHashMap<>();
        private final ConcurrentLinkedQueue<CrossSwarmNotification> pendingNotifications = new ConcurrentLinkedQueue<>();
        private final ConcurrentHashMap<UUID, Set<String>>          completedDomains     = new ConcurrentHashMap<>();
        private final ConcurrentHashMap<UUID, Set<String>>          completedMembers     = new ConcurrentHashMap<>();
        private final ConcurrentLinkedQueue<ConflictContext>        pendingConflicts     = new ConcurrentLinkedQueue<>();

        MultiSwarmRuntime(MultiSwarmTopology topology, TopologyContext context) {
            this.topology = topology;
            this.caseId   = context.caseId();

            var pool = new AutonomyBudgetPool(context.budgetPolicy(), context.caseId() + "-MULTI_SWARM");
            var coordinator = new DecisionLoopDescriptor(
                    "multi-swarm-coordinator",
                    ObservationStrategy.EVENT_DRIVEN,
                    DecisionScope.FULL_AUTONOMY,
                    CommunicationMode.BROADCAST,
                    BudgetPriority.RESERVED,
                    List.of("cross-swarm-signals", "conflict-state", "convergence-progress"));
            if (topology.conflictMediator() instanceof BudgetGatedConflictMediator bgm) {
                var perCaseMediator = new BudgetGatedConflictMediator(bgm.primary(), bgm.fallback());
                perCaseMediator.bindPool(pool);
                this.runtimeMediator = perCaseMediator;
            } else {
                this.runtimeMediator = topology.conflictMediator();
            }
            this.plan = new CoordinationPlan(List.of(coordinator), this::executeCoordination, pool);
            this.busSubscription = topology.signalBus().subscribe(s -> true, this::processSignal);
        }

        public UUID caseId() {return caseId;}

        public boolean hasScorer(UUID swarmId)                   {return relevanceScorers.containsKey(swarmId);}

        public @Nullable RelevanceScorer getScorer(UUID swarmId) {return relevanceScorers.get(swarmId);}

        void onSwarmRegistered(UUID swarmId) {
            relevanceScorers.put(swarmId, topology.scorerFactory().get());
            escalationGates.put(swarmId, topology.gateFactory().get());
        }

        void onInterestsUpdated(UUID swarmId) {
            relevanceScorers.computeIfPresent(swarmId, (k, old) -> topology.scorerFactory().get());
            escalationGates.computeIfPresent(swarmId, (k, old) -> topology.gateFactory().get());
        }

        @Override
        public CoordinationPlan plan() {return plan;}

        @Override
        public void onSwarmEvent(SwarmCoordinationEvent event) {
            handleSwarmEvent(event);
        }

        @Override
        public void onFeedback(CoordinationFeedback feedback) {}

        @Override
        public void onDegradation(DegradedEvent event) {}

        @Override
        public void close() {
            closed = true;
            busSubscription.cancel();
            topology.activeRuntimes.remove(caseId);
        }

        void handleSwarmEvent(SwarmCoordinationEvent event) {
            var descriptor = topology.registry().get(event.swarmId());
            if (descriptor == null) {return;}
            if (!descriptor.caseId().equals(caseId)) {return;}

            if (event instanceof SwarmCoordinationEvent.MemberCompleted mc) {
                completedMembers.computeIfAbsent(mc.swarmId(), k -> ConcurrentHashMap.newKeySet())
                                .add(mc.agentId());
                if (completedMembers.get(mc.swarmId()).containsAll(descriptor.agentIds())) {
                    topology.signalBus().publish(new MultiSwarmSignal.Completion(mc.swarmId(), descriptor.capabilities(),
                                                                                 System.currentTimeMillis(), "swarm", "all-members-completed"));
                }
                return;
            }

            var signal = toSignal(event, descriptor);
            if (signal != null) {topology.signalBus().publish(signal);}
        }

        private void processSignal(MultiSwarmSignal signal) {
            if (closed) {return;}
            var descriptor = topology.registry().get(signal.sourceSwarmId());
            if (descriptor == null || !descriptor.caseId().equals(caseId)) {return;}

            switch (signal) {
                case MultiSwarmSignal.Finding finding -> processL1Finding(finding);
                case MultiSwarmSignal.Progress progress -> processL1Progress(progress);
                case MultiSwarmSignal.Completion completion -> processCompletion(completion);
                case MultiSwarmSignal.ResourceClaim claim -> processResourceClaim(claim);
                case MultiSwarmSignal.Handoff handoff -> processHandoff(handoff);
            }
        }

        private void processResourceClaim(MultiSwarmSignal.ResourceClaim claim) {
            resourceClaims.put(claim.sourceSwarmId(), Set.copyOf(claim.agentIds()));

            if (runtimeMediator != null) {
                for (var entry : resourceClaims.entrySet()) {
                    if (entry.getKey().equals(claim.sourceSwarmId())) {continue;}
                    if (!Collections.disjoint(entry.getValue(), claim.agentIds())) {
                        var toExisting = new CrossSwarmNotification(
                                claim.sourceSwarmId(), entry.getKey(),
                                NotificationType.RESOURCE_CONTENTION, claim, 0.8);
                        var toNewClaimer = new CrossSwarmNotification(
                                entry.getKey(), claim.sourceSwarmId(),
                                NotificationType.RESOURCE_CONTENTION, claim, 0.8);
                        pendingNotifications.add(toExisting);
                        pendingNotifications.add(toNewClaimer);
                        pendingConflicts.add(buildConflictContext(toExisting, List.of()));
                    }
                }
            }
        }

        private void processCompletion(MultiSwarmSignal.Completion completion) {
            completedDomains.computeIfAbsent(completion.sourceSwarmId(),
                                             k -> ConcurrentHashMap.newKeySet()).add(completion.domain());

            if (topology.evictBeliefsOnCompletion()) {
                String beliefKeyPrefix = completion.sourceSwarmId() + ":" + completion.domain();
                beliefSet.updateAndGet(current -> {
                    var updated = current;
                    for (var belief : current.all()) {
                        if (belief.key().equals(beliefKeyPrefix)) {
                            updated = updated.contract(belief.key());
                        }
                    }
                    return updated;
                });
            }
        }

        private void processHandoff(MultiSwarmSignal.Handoff handoff) {
            UUID   bestTarget  = null;
            double bestOverlap = 0.0;

            for (UUID swarmId : relevanceScorers.keySet()) {
                if (swarmId.equals(handoff.sourceSwarmId())) {continue;}

                var descriptor = topology.registry().get(swarmId);
                if (descriptor == null || !descriptor.caseId().equals(caseId)) {continue;}

                double overlap = computeCapabilityOverlap(
                        handoff.requiredCapabilities(), descriptor.capabilities());
                if (overlap > bestOverlap) {
                    bestOverlap = overlap;
                    bestTarget  = swarmId;
                }
            }

            if (bestTarget != null) {
                pendingNotifications.add(new CrossSwarmNotification(
                        handoff.sourceSwarmId(), bestTarget,
                        NotificationType.HANDOFF, handoff, bestOverlap));
            }
        }

        private void processL1Finding(MultiSwarmSignal.Finding finding) {
            for (var entry : relevanceScorers.entrySet()) {
                UUID targetSwarmId = entry.getKey();
                if (targetSwarmId.equals(finding.sourceSwarmId())) {continue;}

                var scorer           = entry.getValue();
                var targetDescriptor = topology.registry().get(targetSwarmId);
                if (targetDescriptor == null || !targetDescriptor.caseId().equals(caseId)) {continue;}

                double capabilityOverlap = computeCapabilityOverlap(finding.domainTags(), targetDescriptor.capabilities());
                double domainMatch       = finding.domainTags().stream().anyMatch(targetDescriptor.capabilities()::contains) ? 0.8 : 0.2;

                if (scorer.isRelevant(capabilityOverlap, domainMatch, finding.confidence(), 0.0)) {
                    processL2Finding(finding);
                }
            }
        }

        private void processL2Finding(Finding finding) {
            var conclusion = new SwarmConclusion(
                    finding.sourceSwarmId(), finding.domain(), finding.conclusion(), finding.confidence());
            var beliefKey = finding.sourceSwarmId() + ":" + finding.domain();
            var newBelief = Belief.of(beliefKey, conclusion, (int) (finding.confidence() * 100));

            BeliefSet<SwarmConclusion>    before, after;
            List<Belief<SwarmConclusion>> contracted;
            do {
                before = beliefSet.get();
                after  = before.revise(newBelief, topology.consistencyChecker());
                var revised = after;
                contracted = before.all().stream()
                                   .filter(b -> !revised.contains(b.key()))
                                   .toList();
            } while (!beliefSet.compareAndSet(before, after));

            if (!contracted.isEmpty()) {
                for (var contractedBelief : contracted) {
                    UUID beliefOwnerSwarmId = contractedBelief.value().swarmId();
                    var notification = new CrossSwarmNotification(
                            finding.sourceSwarmId(), beliefOwnerSwarmId,
                            NotificationType.CONFLICT, finding, finding.confidence());
                    pendingNotifications.add(notification);

                    if (runtimeMediator != null) {
                        pendingConflicts.add(buildConflictContext(notification, List.of(contractedBelief)));
                    }
                }
            }
        }

        private void processL1Progress(MultiSwarmSignal.Progress progress) {
            latestProgress.put(progress.sourceSwarmId(), progress.progress());

            if (topology.convergenceEvaluator() != null && latestProgress.size() > 1) {
                topology.convergenceEvaluator().evaluate(Map.copyOf(latestProgress));
            }

            if (completedDomains.containsKey(progress.sourceSwarmId())) {
                return;
            }

            UUID progressSwarmId = progress.sourceSwarmId();
            for (var entry : escalationGates.entrySet()) {
                UUID swarmId = entry.getKey();
                if (swarmId.equals(progressSwarmId)) {continue;}
                var gateDescriptor = topology.registry().get(swarmId);
                if (gateDescriptor == null || !gateDescriptor.caseId().equals(caseId)) {continue;}

                var gate = entry.getValue();
                long pairCount = pendingNotifications.stream()
                                                     .filter(n -> (n.targetSwarmId().equals(swarmId) && n.sourceSwarmId().equals(progressSwarmId))
                                                                   || (n.targetSwarmId().equals(progressSwarmId) && n.sourceSwarmId().equals(swarmId)))
                                                     .count();
                double conflictLevel = pairCount == 0 ? 0.0 :
                                       (double) pairCount / Math.max(relevanceScorers.size(), 1);
                double resourceContention = computeResourceContention(progressSwarmId, swarmId);
                double dependencyStrength = computeDependencyStrength(progressSwarmId, swarmId);

                if (gate.shouldEscalate(conflictLevel, resourceContention, dependencyStrength)) {
                    var notification = new CrossSwarmNotification(
                            progressSwarmId, swarmId,
                            NotificationType.DEPENDENCY, progress, 0.5);
                    pendingNotifications.add(notification);
                }
            }
        }

        public BeliefSet<SwarmConclusion> currentBeliefs() {
            return beliefSet.get();
        }

        public Set<String> completedDomains(UUID swarmId) {
            var domains = completedDomains.get(swarmId);
            return domains == null ? Set.of() : Set.copyOf(domains);
        }

        public boolean isAllComplete() {
            boolean hasSwarms = false;
            for (UUID swarmId : relevanceScorers.keySet()) {
                var descriptor = topology.registry().get(swarmId);
                if (descriptor == null || !descriptor.caseId().equals(caseId)) {continue;}
                hasSwarms = true;
                var members = completedMembers.get(swarmId);
                if (members == null || !members.containsAll(descriptor.agentIds())) {return false;}
            }
            return hasSwarms;
        }

        public List<MediationResult> resolveConflicts() {
            if (runtimeMediator == null) {return List.of();}

            var             results = new ArrayList<MediationResult>();
            ConflictContext ctx;
            while ((ctx = pendingConflicts.poll()) != null) {
                var result = runtimeMediator.mediate(ctx);
                applyResult(result);
                results.add(result);
            }
            return List.copyOf(results);
        }

        private void applyResult(MediationResult result) {
            if (result instanceof MediationResult.Resolved resolved && resolved.updatedBelief() != null) {
                beliefSet.updateAndGet(current -> current.expand(resolved.updatedBelief()));
            }
        }

        public List<CrossSwarmNotification> drainNotifications() {
            var                    drained = new ArrayList<CrossSwarmNotification>();
            CrossSwarmNotification notification;
            while ((notification = pendingNotifications.poll()) != null) {
                drained.add(notification);
            }
            return List.copyOf(drained);
        }

        void onSwarmDeregistered(UUID swarmId) {
            relevanceScorers.remove(swarmId);
            escalationGates.remove(swarmId);
            latestProgress.remove(swarmId);
            resourceClaims.remove(swarmId);
            completedDomains.remove(swarmId);
            completedMembers.remove(swarmId);
            beliefSet.updateAndGet(current -> {
                var updated = current;
                for (var belief : current.all()) {
                    if (belief.value().swarmId().equals(swarmId)) {
                        updated = updated.contract(belief.key());
                    }
                }
                return updated;
            });
        }

        private CompletionStage<CoordinationFeedback> executeCoordination(
                String agentId, DecisionOutcome outcome, TopologyContext context) {
            return CompletableFuture.completedFuture(
                    new CoordinationFeedback(agentId, outcome, FeedbackSignal.SUCCESS));
        }

        private ConflictContext buildConflictContext(CrossSwarmNotification notification,
                                                     List<Belief<SwarmConclusion>> contracted) {
            var descriptors = new HashMap<UUID, SwarmDescriptor>();
            var sourceDesc  = topology.registry().get(notification.sourceSwarmId());
            var targetDesc  = topology.registry().get(notification.targetSwarmId());
            if (sourceDesc != null) {descriptors.put(notification.sourceSwarmId(), sourceDesc);}
            if (targetDesc != null) {descriptors.put(notification.targetSwarmId(), targetDesc);}

            return new ConflictContext(
                    notification, beliefSet.get(), contracted,
                    Map.copyOf(latestProgress), Map.copyOf(resourceClaims),
                    Map.copyOf(descriptors));
        }

        private double computeDependencyStrength(UUID sourceSwarmId, UUID targetSwarmId) {
            var sourceDesc = topology.registry().get(sourceSwarmId);
            var targetDesc = topology.registry().get(targetSwarmId);
            if (sourceDesc == null || targetDesc == null) {return 0.0;}
            return computeCapabilityOverlap(sourceDesc.capabilities(), targetDesc.capabilities());
        }

        private double computeResourceContention(UUID sourceSwarmId, UUID targetSwarmId) {
            var sourceClaims = resourceClaims.get(sourceSwarmId);
            var targetClaims = resourceClaims.get(targetSwarmId);
            if (sourceClaims == null || targetClaims == null) {return 0.0;}
            if (sourceClaims.isEmpty() || targetClaims.isEmpty()) {return 0.0;}
            long intersection = sourceClaims.stream().filter(targetClaims::contains).count();
            long union        = sourceClaims.size() + targetClaims.size() - intersection;
            return union == 0 ? 0.0 : (double) intersection / union;
        }

        private static double computeCapabilityOverlap(Set<String> a, Set<String> b) {
            if (a.isEmpty() || b.isEmpty()) {return 0.0;}
            long intersection = a.stream().filter(b::contains).count();
            long union        = a.size() + b.size() - intersection;
            return union == 0 ? 0.0 : (double) intersection / union;
        }

        private static @Nullable MultiSwarmSignal toSignal(SwarmCoordinationEvent event, SwarmDescriptor descriptor) {
            return switch (event) {
                case SwarmCoordinationEvent.ProgressUpdated e -> new MultiSwarmSignal.Progress(e.swarmId(), descriptor.capabilities(),
                                                                                               System.currentTimeMillis(), e.progress());
                case SwarmCoordinationEvent.SwarmInitialised e -> new MultiSwarmSignal.Progress(e.swarmId(), descriptor.capabilities(),
                                                                                                System.currentTimeMillis(), e.progress());
                case SwarmCoordinationEvent.RoleChanged e -> new MultiSwarmSignal.Progress(e.swarmId(), descriptor.capabilities(),
                                                                                           System.currentTimeMillis(), e.progress());
                case SwarmCoordinationEvent.TeamChanged e -> new MultiSwarmSignal.Progress(e.swarmId(), descriptor.capabilities(),
                                                                                           System.currentTimeMillis(), e.progress());
                case SwarmCoordinationEvent.MemberCompleted e -> null;
                case SwarmCoordinationEvent.ProvisioningChanged e -> null;
            };
        }
    }
}
