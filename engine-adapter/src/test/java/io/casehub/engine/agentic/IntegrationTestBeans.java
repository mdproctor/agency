package io.casehub.engine.agentic;

import io.casehub.engine.actorstate.ActorStateAggregator;
import io.casehub.api.engine.LoopControl;
import io.casehub.api.spi.ActionRiskClassifier;
import io.casehub.api.spi.CaseChannelProvider;
import io.casehub.api.spi.DispatchBudget;
import io.casehub.api.spi.FailureClassifier;
import io.casehub.api.spi.RiskDecision;
import io.casehub.api.spi.WorkerContextProvider;
import io.casehub.api.spi.WorkerProvisioner;
import io.casehub.api.spi.WorkerStatusListener;
import io.casehub.api.spi.recovery.ErrorClassifier;
import io.casehub.api.spi.routing.AgentRoutingStrategy;
import io.casehub.api.spi.routing.RoutingResult;
import io.casehub.api.engine.routing.WorkloadDataProvider;
import io.casehub.eidos.api.AgentRegistry;
import io.casehub.eidos.api.CapabilityHealth;
import io.casehub.eidos.api.VocabularyRegistry;
import io.casehub.engine.common.spi.CaseInstanceRepository;
import io.casehub.engine.common.spi.CaseMetaModelRepository;
import io.casehub.engine.common.spi.CrossTenantCaseInstanceRepository;
import io.casehub.engine.common.spi.CrossTenantEventLogRepository;
import io.casehub.engine.common.spi.EventLogRepository;
import io.casehub.engine.common.spi.GoalDecomposer;
import io.casehub.engine.common.spi.PlanAdaptationEvaluator;
import io.casehub.engine.common.spi.PlanModelStore;
import io.casehub.engine.common.spi.scheduler.WorkerExecutionRoutingStrategy;
import io.casehub.engine.runtime.routing.NoOpWorkloadDataProvider;
import io.casehub.engine.runtime.worker.DefaultErrorClassifier;
import io.casehub.engine.runtime.worker.DefaultFailureClassifier;
import io.casehub.engine.runtime.worker.EmptyWorkerContextProvider;
import io.casehub.engine.runtime.worker.NoOpAgentRegistry;
import io.casehub.engine.runtime.worker.NoOpCapabilityHealth;
import io.casehub.engine.runtime.worker.NoOpCaseChannelProvider;
import io.casehub.engine.runtime.worker.NoOpDispatchBudget;
import io.casehub.engine.runtime.worker.NoOpGoalDecomposer;
import io.casehub.engine.runtime.worker.NoOpPlanAdaptationEvaluator;
import io.casehub.engine.runtime.worker.NoOpPlanModelStore;
import io.casehub.engine.runtime.worker.NoOpVocabularyRegistry;
import io.casehub.api.spi.ProvisionResult;
import io.casehub.engine.runtime.worker.NoOpWorkerStatusListener;
import io.casehub.engine.runtime.context.InMemoryCaseContextStoreFactory;
import io.casehub.engine.persistence.memory.InMemoryCaseInstanceRepository;
import io.casehub.engine.persistence.memory.InMemoryCaseMetaModelRepository;
import io.casehub.engine.persistence.memory.InMemoryEventLogRepository;
import jakarta.annotation.Priority;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.inject.Alternative;
import jakarta.enterprise.inject.Produces;
import jakarta.inject.Singleton;
import java.util.Collections;
import java.util.List;
import java.util.Optional;

@Alternative
@Priority(1)
@ApplicationScoped
public class IntegrationTestBeans {

  @Produces
  @Singleton
  RecordingEventLogRepository eventLogRepository() {
    return new RecordingEventLogRepository();
  }

  @Produces
  @Singleton
  @io.casehub.engine.common.qualifier.CrossTenant
  CrossTenantEventLogRepository crossTenantEventLogRepository(InMemoryEventLogRepository shared) {
    return shared;
  }

  @Produces
  @Singleton
  InMemoryCaseInstanceRepository caseInstanceRepository(InMemoryEventLogRepository eventLogRepository) {
    return new InMemoryCaseInstanceRepository(eventLogRepository);
  }

  @Produces
  @Singleton
  @io.casehub.engine.common.qualifier.CrossTenant
  CrossTenantCaseInstanceRepository crossTenantCaseInstanceRepository(InMemoryCaseInstanceRepository shared) {
    return shared;
  }

  @Produces
  @Singleton
  CaseMetaModelRepository caseMetaModelRepository() {
    return new InMemoryCaseMetaModelRepository();
  }

  @Produces
  @Singleton
  PlanModelStore planItemStore() {
    return new NoOpPlanModelStore();
  }

  @Produces
  CaseChannelProvider caseChannelProvider() {
    return new NoOpCaseChannelProvider();
  }

  @Produces
  DispatchBudget dispatchBudget() {
    return new NoOpDispatchBudget();
  }

  @Produces
  FailureClassifier failureClassifier() {
    return new DefaultFailureClassifier();
  }

  @Produces
  ErrorClassifier errorClassifier() {
    return new DefaultErrorClassifier();
  }

  @Produces
  WorkloadDataProvider workloadDataProvider() {
    return new NoOpWorkloadDataProvider();
  }

  @Produces
  WorkerContextProvider workerContextProvider(
      CaseChannelProvider caseChannelProvider,
      io.casehub.platform.api.identity.CurrentPrincipal currentPrincipal) {
    return new EmptyWorkerContextProvider(caseChannelProvider, currentPrincipal);
  }

  @Produces
  WorkerProvisioner workerProvisioner() {
    return new WorkerProvisioner() {
      @Override
      public ProvisionResult provision(java.util.Set<String> capabilities,
          io.casehub.api.model.ProvisionContext context) {
        return ProvisionResult.empty();
      }

      @Override
      public void terminate(String workerId, String tenancyId) {}

      @Override
      public java.util.Set<String> getCapabilities() {
        return java.util.Set.of();
      }
    };
  }

  @Produces
  WorkerStatusListener workerStatusListener() {
    return new NoOpWorkerStatusListener();
  }

  @Produces
  AgentRegistry agentRegistry() {
    return new NoOpAgentRegistry();
  }

  @Produces
  CapabilityHealth capabilityHealth() {
    return new NoOpCapabilityHealth();
  }

  @Produces
  VocabularyRegistry vocabularyRegistry() {
    return new NoOpVocabularyRegistry();
  }

  @Produces
  GoalDecomposer goalDecomposer() {
    return new NoOpGoalDecomposer();
  }

  @Produces
  PlanAdaptationEvaluator planAdaptationEvaluator() {
    return new NoOpPlanAdaptationEvaluator();
  }

  @Produces
  ActorStateAggregator actorStateAggregator() {
    return new ActorStateAggregator(List.of(), java.util.concurrent.Executors.newVirtualThreadPerTaskExecutor());
  }

  @Produces
  LoopControl loopControl() {
    return (context, eligible) -> eligible;
  }

  @Produces
  ActionRiskClassifier actionRiskClassifier() {
    return (action, context) -> new RiskDecision.Autonomous();
  }

  @Produces
  AgentRoutingStrategy agentRoutingStrategy() {
    return new AgentRoutingStrategy() {
      @Override
      public String id() {
        return "first-candidate";
      }

      @Override
      public RoutingResult select(
          io.casehub.api.spi.routing.AgentRoutingContext context,
          List<io.casehub.api.spi.routing.AgentCandidate> candidates) {
        if (candidates.isEmpty()) {
          return RoutingResult.unresolvable("no candidates");
        }
        return RoutingResult.assigned(candidates.get(0).workerId(), "test: first candidate");
      }
    };
  }

  @Produces
  WorkerExecutionRoutingStrategy workerExecutionRoutingStrategy() {
    return new WorkerExecutionRoutingStrategy() {
      @Override
      public String id() {
        return "noop";
      }

      @Override
      public Optional<io.casehub.engine.common.spi.scheduler.WorkerExecutionManager> select(
          List<io.casehub.engine.common.spi.scheduler.WorkerExecutionManager> candidates,
          io.casehub.worker.api.Worker worker,
          io.casehub.worker.api.Capability capability,
          String tenancyId) {
        return candidates.isEmpty() ? Optional.empty() : Optional.of(candidates.get(0));
      }
    };
  }

  @Produces
  io.casehub.api.context.CaseContextStoreFactory caseContextStoreFactory() {
    return InMemoryCaseContextStoreFactory.INSTANCE;
  }

}
