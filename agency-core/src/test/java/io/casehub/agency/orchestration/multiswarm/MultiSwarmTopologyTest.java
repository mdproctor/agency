package io.casehub.agency.orchestration.multiswarm;

import io.casehub.agency.orchestration.topology.TopologyContext;
import io.casehub.api.model.coordination.SwarmCoordinationEvent;
import io.casehub.api.model.coordination.SwarmDescriptor;
import io.casehub.api.model.coordination.TopologyDescriptor;
import io.casehub.api.model.coordination.TopologyType;
import io.casehub.api.model.stigmergy.SwarmProgress;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;
import static org.assertj.core.api.Assertions.assertThatNullPointerException;
import static org.awaitility.Awaitility.await;

class MultiSwarmTopologyTest {

    TestMultiSwarmRegistry               registry;
    MultiSwarmTopology                   topology;
    UUID                                 caseId;
    MultiSwarmTopology.MultiSwarmRuntime runtime;

    @BeforeEach
    void setUp() {
        registry = new TestMultiSwarmRegistry();
        caseId   = UUID.randomUUID();
        topology = MultiSwarmTopology.builder()
                                     .registry(registry)
                                     .weightedScoring(0.3, 0.6)
                                     .consistencyChecker(new DomainConsistencyChecker())
                                     .build();
        runtime  = (MultiSwarmTopology.MultiSwarmRuntime) topology.configure(
                new TopologyContext(caseId,
                                    new TopologyDescriptor(TopologyType.MULTI_SWARM, Map.of()),
                                    io.casehub.agency.orchestration.topology.TestAgentProviders.noOp(),
                                    new io.casehub.agency.orchestration.loop.DecisionLoopFactory(
                                            name -> ctx -> "", new io.casehub.agency.summarisation.EventStreamBus<>()),
                                    io.casehub.platform.agent.budget.AutonomyBudgetPolicy.defaults(),
                                    io.casehub.agency.orchestration.degradation.DegradationPolicy.defaults()));
    }

    @Test
    void describeTopology_returns_multi_swarm() {
        var descriptor = topology.describeTopology(caseId);
        assertThat(descriptor.topologyType()).isEqualTo(TopologyType.MULTI_SWARM);
    }

    @Test
    void builder_rejects_null_registry() {
        assertThatNullPointerException().isThrownBy(() ->
                                                            MultiSwarmTopology.builder()
                                                                              .weightedScoring(0.5, 0.6)
                                                                              .consistencyChecker(new DomainConsistencyChecker())
                                                                              .build());
    }

    @Test
    void registry_listener_creates_scorer_on_registration() {
        var swarmId = UUID.randomUUID();
        registry.register(new SwarmDescriptor(swarmId, caseId, TopologyType.CENTRALISED,
                                              Set.of("analysis"), Set.of("a1"), null));
        assertThat(runtime.hasScorer(swarmId)).isTrue();
    }

    @Test
    void registry_listener_removes_scorer_on_deregistration() {
        var swarmId = UUID.randomUUID();
        registry.register(new SwarmDescriptor(swarmId, caseId, TopologyType.CENTRALISED,
                                              Set.of("analysis"), Set.of("a1"), null));
        registry.deregister(swarmId);
        assertThat(runtime.hasScorer(swarmId)).isFalse();
    }

    @Test
    void onSwarmEvent_publishes_to_bus() {
        var swarmId = UUID.randomUUID();
        registry.register(new SwarmDescriptor(swarmId, caseId, TopologyType.CENTRALISED,
                                              Set.of("analysis"), Set.of("a1"), null));
        runtime.onSwarmEvent(new SwarmCoordinationEvent.ProgressUpdated(
                swarmId, new SwarmProgress(0.5, 0.5, 0.5, Instant.now())));
        assertThat(topology.signalBus().replayBuffer()).isNotEmpty();
    }

    @Test
    void onSwarmEvent_ignores_unknown_swarm() {
        runtime.onSwarmEvent(new SwarmCoordinationEvent.ProgressUpdated(
                UUID.randomUUID(), new SwarmProgress(0.5, 0.5, 0.5, Instant.now())));
        assertThat(topology.signalBus().replayBuffer()).isEmpty();
    }

    @Test
    void getScorer_returns_scorer_for_registered_swarm() {
        var swarmId = UUID.randomUUID();
        registry.register(new SwarmDescriptor(swarmId, caseId, TopologyType.CENTRALISED,
                                              Set.of("analysis"), Set.of("a1"), null));
        assertThat(runtime.getScorer(swarmId)).isNotNull();
    }

    @Test
    void finding_signal_expands_belief_set() {
        var swarmA = UUID.randomUUID();
        var swarmB = UUID.randomUUID();
        registry.register(new SwarmDescriptor(swarmA, caseId, TopologyType.CENTRALISED,
                                              Set.of("analysis"), Set.of("a1"), null));
        registry.register(new SwarmDescriptor(swarmB, caseId, TopologyType.CENTRALISED,
                                              Set.of("analysis"), Set.of("b1"), null));

        topology.signalBus().publish(new MultiSwarmSignal.Finding(swarmA,
                                                                  Set.of("analysis"), System.currentTimeMillis(),
                                                                  "system-health", "node-7:degraded", 0.9, Map.of()));

        await().atMost(2, TimeUnit.SECONDS).untilAsserted(() ->
                assertThat(runtime.currentBeliefs().isEmpty()).isFalse());
    }

    @Test
    void deregistration_cleans_up_beliefs() {
        var swarmA = UUID.randomUUID();
        var swarmB = UUID.randomUUID();
        registry.register(new SwarmDescriptor(swarmA, caseId, TopologyType.CENTRALISED,
                                              Set.of("analysis"), Set.of("a1"), null));
        registry.register(new SwarmDescriptor(swarmB, caseId, TopologyType.CENTRALISED,
                                              Set.of("analysis"), Set.of("b1"), null));

        topology.signalBus().publish(new MultiSwarmSignal.Finding(swarmA,
                                                                  Set.of("analysis"), System.currentTimeMillis(),
                                                                  "system-health", "node-7:degraded", 0.9, Map.of()));

        await().atMost(2, TimeUnit.SECONDS).untilAsserted(() ->
                assertThat(runtime.currentBeliefs().isEmpty()).isFalse());

        registry.deregister(swarmA);
        assertThat(runtime.currentBeliefs().all().stream()
                          .noneMatch(b -> b.value().swarmId().equals(swarmA))).isTrue();
    }


    @Test
    void isAllComplete_false_until_all_members_completed() {
        var swarmId = UUID.randomUUID();
        registry.register(new SwarmDescriptor(swarmId, caseId, TopologyType.CENTRALISED,
                                              Set.of("analysis"), Set.of("agent-1", "agent-2", "agent-3"), null));

        runtime.onSwarmEvent(new SwarmCoordinationEvent.MemberCompleted(swarmId, "agent-1", "done"));
        assertThat(runtime.isAllComplete()).isFalse();

        runtime.onSwarmEvent(new SwarmCoordinationEvent.MemberCompleted(swarmId, "agent-2", "done"));
        assertThat(runtime.isAllComplete()).isFalse();

        runtime.onSwarmEvent(new SwarmCoordinationEvent.MemberCompleted(swarmId, "agent-3", "done"));
        assertThat(runtime.isAllComplete()).isTrue();
    }

    @Test
    void drainNotifications_does_not_lose_concurrent_adds() {
        var swarmA = UUID.randomUUID();
        var swarmB = UUID.randomUUID();
        registry.register(new SwarmDescriptor(swarmA, caseId, TopologyType.CENTRALISED,
                                              Set.of("analysis"), Set.of("a1"), null));
        registry.register(new SwarmDescriptor(swarmB, caseId, TopologyType.CENTRALISED,
                                              Set.of("analysis"), Set.of("b1"), null));

        topology.signalBus().publish(new MultiSwarmSignal.Finding(swarmA,
                                                                  Set.of("analysis"), System.currentTimeMillis(),
                                                                  "domain", "node-1:healthy", 0.9, Map.of()));
        topology.signalBus().publish(new MultiSwarmSignal.Finding(swarmB,
                                                                  Set.of("analysis"), System.currentTimeMillis(),
                                                                  "domain", "node-1:degraded", 0.9, Map.of()));

        await().atMost(2, TimeUnit.SECONDS).untilAsserted(() ->
                assertThat(runtime.drainNotifications()).isNotEmpty());

        var secondDrain = runtime.drainNotifications();
        assertThat(secondDrain).isEmpty();
    }

    @Test
    void escalation_uses_per_swarm_conflict_level_not_global() {
        var recordedLevels    = new java.util.concurrent.CopyOnWriteArrayList<Double>();
        var recordingRegistry = new TestMultiSwarmRegistry();
        var recordingTopology = MultiSwarmTopology.builder()
                                                  .registry(recordingRegistry)
                                                  .scorerFactory(() -> new WeightedRelevanceScorer(0.1))
                                                  .gateFactory(() -> new EscalationGate() {
                                                      @Override
                                                      public double escalationProbability(double conflictLevel, double resourceContention, double dependencyStrength) {
                                                          recordedLevels.add(conflictLevel);
                                                          return 0.0;
                                                      }

                                                      @Override
                                                      public double threshold() {return 1.0;}

                                                      @Override
                                                      public void learnEscalated(double c, double r, double d) {}

                                                      @Override
                                                      public void learnNotEscalated(double c, double r, double d) {}
                                                  })
                                                  .consistencyChecker(new DomainConsistencyChecker())
                                                  .build();
        var recordingRuntime = (MultiSwarmTopology.MultiSwarmRuntime) recordingTopology.configure(
                new TopologyContext(caseId,
                                    new TopologyDescriptor(TopologyType.MULTI_SWARM, Map.of()),
                                    io.casehub.agency.orchestration.topology.TestAgentProviders.noOp(),
                                    new io.casehub.agency.orchestration.loop.DecisionLoopFactory(
                                            name -> ctx -> "", new io.casehub.agency.summarisation.EventStreamBus<>()),
                                    io.casehub.platform.agent.budget.AutonomyBudgetPolicy.defaults(),
                                    io.casehub.agency.orchestration.degradation.DegradationPolicy.defaults()));

        var sA = UUID.randomUUID();
        var sB = UUID.randomUUID();
        var sC = UUID.randomUUID();
        recordingRegistry.register(new SwarmDescriptor(sA, caseId, TopologyType.CENTRALISED,
                                                       Set.of("analysis"), Set.of("a1"), null));
        recordingRegistry.register(new SwarmDescriptor(sB, caseId, TopologyType.CENTRALISED,
                                                       Set.of("monitoring"), Set.of("b1"), null));
        recordingRegistry.register(new SwarmDescriptor(sC, caseId, TopologyType.CENTRALISED,
                                                       Set.of("analysis"), Set.of("c1"), null));

        recordingTopology.signalBus().publish(new MultiSwarmSignal.Finding(sA,
                                                                           Set.of("analysis"), System.currentTimeMillis(),
                                                                           "domain", "node-7:healthy", 0.9, Map.of()));
        recordingTopology.signalBus().publish(new MultiSwarmSignal.Finding(sC,
                                                                           Set.of("analysis"), System.currentTimeMillis(),
                                                                           "domain", "node-7:degraded", 0.9, Map.of()));

        await().atMost(10, TimeUnit.SECONDS).untilAsserted(() ->
                assertThat(recordingRuntime.currentBeliefs().isEmpty()).isFalse());

        recordedLevels.clear();
        recordingRuntime.onSwarmEvent(new SwarmCoordinationEvent.ProgressUpdated(
                sB, new SwarmProgress(0.5, 0.5, 0.5, Instant.now())));

        await().atMost(10, TimeUnit.SECONDS).untilAsserted(() ->
                assertThat(recordedLevels).hasSize(2));

        assertThat(recordedLevels)
                .as("B has no conflicts with either A or C — per-pair escalation is zero for both")
                .containsExactlyInAnyOrder(0.0, 0.0);

        recordingTopology.close();
    }

    @Test
    void conflict_notification_targets_belief_owning_swarm() {
        var conflictTopology = MultiSwarmTopology.builder()
                                                 .registry(registry)
                                                 .weightedScoring(0.1, 1.0)
                                                 .consistencyChecker(new DomainConsistencyChecker())
                                                 .build();
        var conflictRuntime = (MultiSwarmTopology.MultiSwarmRuntime) conflictTopology.configure(
                new TopologyContext(caseId,
                                    new TopologyDescriptor(TopologyType.MULTI_SWARM, Map.of()),
                                    io.casehub.agency.orchestration.topology.TestAgentProviders.noOp(),
                                    new io.casehub.agency.orchestration.loop.DecisionLoopFactory(
                                            name -> ctx -> "", new io.casehub.agency.summarisation.EventStreamBus<>()),
                                    io.casehub.platform.agent.budget.AutonomyBudgetPolicy.defaults(),
                                    io.casehub.agency.orchestration.degradation.DegradationPolicy.defaults()));

        var swarmA = UUID.randomUUID();
        var swarmB = UUID.randomUUID();
        var swarmC = UUID.randomUUID();
        registry.register(new SwarmDescriptor(swarmA, caseId, TopologyType.CENTRALISED,
                                              Set.of("analysis"), Set.of("a1"), null));
        registry.register(new SwarmDescriptor(swarmB, caseId, TopologyType.CENTRALISED,
                                              Set.of("analysis"), Set.of("b1"), null));
        registry.register(new SwarmDescriptor(swarmC, caseId, TopologyType.CENTRALISED,
                                              Set.of("analysis"), Set.of("c1"), null));

        conflictTopology.signalBus().publish(new MultiSwarmSignal.Finding(swarmB,
                                                                          Set.of("analysis"), System.currentTimeMillis(),
                                                                          "domain", "node-7:healthy", 0.8, Map.of()));
        await().atMost(2, TimeUnit.SECONDS).untilAsserted(() ->
                assertThat(conflictRuntime.currentBeliefs().isEmpty()).isFalse());

        conflictTopology.signalBus().publish(new MultiSwarmSignal.Finding(swarmA,
                                                                          Set.of("analysis"), System.currentTimeMillis(),
                                                                          "domain", "node-7:degraded", 0.9, Map.of()));

        var notifications = await().atMost(2, TimeUnit.SECONDS)
                .until(() -> conflictRuntime.drainNotifications(), n -> !n.isEmpty());
        var conflictNotifications = notifications.stream()
                                                 .filter(n -> n.type() == NotificationType.CONFLICT)
                                                 .toList();

        assertThat(conflictNotifications)
                .as("Conflict notification should target the belief-owning swarm (B)")
                .anyMatch(n -> n.sourceSwarmId().equals(swarmA) && n.targetSwarmId().equals(swarmB));

        assertThat(conflictNotifications)
                .as("C had no belief — should not receive conflict notification")
                .noneMatch(n -> n.targetSwarmId().equals(swarmC)
                                && n.sourceSwarmId().equals(swarmA)
                                && n.type() == NotificationType.CONFLICT);

        conflictTopology.close();
    }

    @Test
    void twoCasesOnOneTopologyKeepSeparateState() {
        var caseA          = UUID.randomUUID();
        var caseB          = UUID.randomUUID();
        var sharedRegistry = new TestMultiSwarmRegistry();
        var sharedTopology = MultiSwarmTopology.builder()
                                               .registry(sharedRegistry)
                                               .weightedScoring(0.3, 0.6)
                                               .consistencyChecker(new DomainConsistencyChecker())
                                               .build();

        var runtimeA = (MultiSwarmTopology.MultiSwarmRuntime) sharedTopology.configure(
                new TopologyContext(caseA,
                                    new TopologyDescriptor(TopologyType.MULTI_SWARM, Map.of()),
                                    io.casehub.agency.orchestration.topology.TestAgentProviders.noOp(),
                                    new io.casehub.agency.orchestration.loop.DecisionLoopFactory(
                                            name -> ctx -> "", new io.casehub.agency.summarisation.EventStreamBus<>()),
                                    io.casehub.platform.agent.budget.AutonomyBudgetPolicy.defaults(),
                                    io.casehub.agency.orchestration.degradation.DegradationPolicy.defaults()));
        var runtimeB = (MultiSwarmTopology.MultiSwarmRuntime) sharedTopology.configure(
                new TopologyContext(caseB,
                                    new TopologyDescriptor(TopologyType.MULTI_SWARM, Map.of()),
                                    io.casehub.agency.orchestration.topology.TestAgentProviders.noOp(),
                                    new io.casehub.agency.orchestration.loop.DecisionLoopFactory(
                                            name -> ctx -> "", new io.casehub.agency.summarisation.EventStreamBus<>()),
                                    io.casehub.platform.agent.budget.AutonomyBudgetPolicy.defaults(),
                                    io.casehub.agency.orchestration.degradation.DegradationPolicy.defaults()));

        var swarmA = UUID.randomUUID();
        var swarmB = UUID.randomUUID();
        sharedRegistry.register(new SwarmDescriptor(swarmA, caseA, TopologyType.CENTRALISED,
                                                    Set.of("analysis"), Set.of("agent-1"), null));
        sharedRegistry.register(new SwarmDescriptor(swarmB, caseB, TopologyType.CENTRALISED,
                                                    Set.of("analysis"), Set.of("agent-2"), null));

        runtimeA.onSwarmEvent(new SwarmCoordinationEvent.MemberCompleted(swarmA, "agent-1", "done"));

        assertThat(runtimeA.isAllComplete())
                .as("Runtime A's swarm has all members completed")
                .isTrue();
        assertThat(runtimeB.isAllComplete())
                .as("Runtime B's swarm has NOT been completed")
                .isFalse();

        sharedTopology.close();
    }

    @Test
    void twoCasesHaveIndependentScorers() {
        var caseA          = UUID.randomUUID();
        var caseB          = UUID.randomUUID();
        var sharedRegistry = new TestMultiSwarmRegistry();
        var sharedTopology = MultiSwarmTopology.builder()
                                               .registry(sharedRegistry)
                                               .weightedScoring(0.3, 0.6)
                                               .consistencyChecker(new DomainConsistencyChecker())
                                               .build();

        var runtimeA = (MultiSwarmTopology.MultiSwarmRuntime) sharedTopology.configure(
                new TopologyContext(caseA,
                                    new TopologyDescriptor(TopologyType.MULTI_SWARM, Map.of()),
                                    io.casehub.agency.orchestration.topology.TestAgentProviders.noOp(),
                                    new io.casehub.agency.orchestration.loop.DecisionLoopFactory(
                                            name -> ctx -> "", new io.casehub.agency.summarisation.EventStreamBus<>()),
                                    io.casehub.platform.agent.budget.AutonomyBudgetPolicy.defaults(),
                                    io.casehub.agency.orchestration.degradation.DegradationPolicy.defaults()));
        var runtimeB = (MultiSwarmTopology.MultiSwarmRuntime) sharedTopology.configure(
                new TopologyContext(caseB,
                                    new TopologyDescriptor(TopologyType.MULTI_SWARM, Map.of()),
                                    io.casehub.agency.orchestration.topology.TestAgentProviders.noOp(),
                                    new io.casehub.agency.orchestration.loop.DecisionLoopFactory(
                                            name -> ctx -> "", new io.casehub.agency.summarisation.EventStreamBus<>()),
                                    io.casehub.platform.agent.budget.AutonomyBudgetPolicy.defaults(),
                                    io.casehub.agency.orchestration.degradation.DegradationPolicy.defaults()));

        var swarmA = UUID.randomUUID();
        sharedRegistry.register(new SwarmDescriptor(swarmA, caseA, TopologyType.CENTRALISED,
                                                    Set.of("analysis"), Set.of("agent-1"), null));

        assertThat(runtimeA.hasScorer(swarmA))
                .as("Runtime A should have scorer for its own swarm")
                .isTrue();
        assertThat(runtimeB.hasScorer(swarmA))
                .as("Runtime B should NOT have scorer for case A's swarm")
                .isFalse();

        sharedTopology.close();
    }

    @Test
    void runtimeCloseStopsProcessing() {
        var swarmId = UUID.randomUUID();
        registry.register(new SwarmDescriptor(swarmId, caseId, TopologyType.CENTRALISED,
                Set.of("analysis"), Set.of("a1"), null));

        runtime.close();

        topology.signalBus().publish(new MultiSwarmSignal.Finding(swarmId,
                Set.of("analysis"), System.currentTimeMillis(),
                "domain", "test", 0.9, Map.of()));
        await().during(100, TimeUnit.MILLISECONDS)
               .atMost(1, TimeUnit.SECONDS)
               .untilAsserted(() -> assertThat(runtime.currentBeliefs().isEmpty())
                .as("Closed runtime should not process signals")
                .isTrue());
    }

    @Test
    void close_does_not_throw() {
        topology.close();
    }

    @Test
    void configure_backfills_scorers_for_swarms_registered_before_configure() {
        var earlyRegistry = new TestMultiSwarmRegistry();
        var earlyTopology = MultiSwarmTopology.builder()
                                              .registry(earlyRegistry)
                                              .weightedScoring(0.3, 0.6)
                                              .consistencyChecker(new DomainConsistencyChecker())
                                              .build();

        var earlyCaseId = UUID.randomUUID();
        var swarmId     = UUID.randomUUID();
        earlyRegistry.register(new SwarmDescriptor(swarmId, earlyCaseId, TopologyType.CENTRALISED,
                                                   Set.of("analysis"), Set.of("a1"), null));

        var earlyRuntime = (MultiSwarmTopology.MultiSwarmRuntime) earlyTopology.configure(
                new TopologyContext(earlyCaseId,
                                    new TopologyDescriptor(TopologyType.MULTI_SWARM, Map.of()),
                                    io.casehub.agency.orchestration.topology.TestAgentProviders.noOp(),
                                    new io.casehub.agency.orchestration.loop.DecisionLoopFactory(
                                            name -> ctx -> "", new io.casehub.agency.summarisation.EventStreamBus<>()),
                                    io.casehub.platform.agent.budget.AutonomyBudgetPolicy.defaults(),
                                    io.casehub.agency.orchestration.degradation.DegradationPolicy.defaults()));

        assertThat(earlyRuntime.hasScorer(swarmId))
                .as("Swarm registered before configure() should still get a scorer")
                .isTrue();

        earlyTopology.close();
    }

}
