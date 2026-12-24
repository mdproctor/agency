/*
 * Copyright 2026-Present The Case Hub Authors
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 * http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package io.casehub.engine.agentic;

import io.casehub.agency.deliberation.judgment.JudgmentPhase;
import io.casehub.agency.orchestration.execution.ExecutionModel;
import io.casehub.agency.orchestration.execution.ExecutionResult;
import io.casehub.agency.orchestration.execution.OrchestratedDriver;
import io.casehub.agency.orchestration.routing.RoutingDecision;
import io.casehub.agency.orchestration.routing.RoutingStrategy;
import io.casehub.api.engine.WorkerRuntime;
import io.casehub.api.model.WorkerContext;
import io.casehub.api.spi.judgment.CallerConfig;
import io.casehub.engine.agentic.judgment.LlmJudgmentPhase;
import io.casehub.engine.agentic.judgment.PatternJudgmentConfig;
import io.casehub.engine.common.internal.executor.ExecutionMetadata;
import io.casehub.engine.common.internal.executor.HandlerResult;
import io.casehub.engine.common.internal.executor.WorkerFunctionHandler;
import io.casehub.engine.plan.PlanningConstraints;
import io.casehub.engine.runtime.executor.WorkerRuntimeFactory;
import io.casehub.platform.agent.AgentProvider;
import io.casehub.worker.api.Capability;
import io.casehub.worker.api.Worker;
import io.casehub.worker.api.WorkerFunction;
import io.casehub.worker.api.WorkerResult;

import java.util.List;
import java.util.Map;
import java.util.Optional;

public class PatternWorkerFunctionHandler implements WorkerFunctionHandler {

  private static final System.Logger LOG = System.getLogger(PatternWorkerFunctionHandler.class.getName());

  private final WorkerRuntimeFactory workerRuntimeFactory;
  private final PatternCheckpointStore checkpointStore;
  private final Optional<AgentProvider> agentProvider;
  private final List<io.casehub.api.spi.judgment.JudgmentVerifier> judgmentVerifiers;

  public PatternWorkerFunctionHandler(
      WorkerRuntimeFactory workerRuntimeFactory,
      PatternCheckpointStore checkpointStore,
      Optional<AgentProvider> agentProvider,
      List<io.casehub.api.spi.judgment.JudgmentVerifier> judgmentVerifiers) {
    this.workerRuntimeFactory = workerRuntimeFactory;
    this.checkpointStore = checkpointStore;
    this.agentProvider = agentProvider;
    this.judgmentVerifiers = judgmentVerifiers;
  }

  @Override
  public boolean supports(WorkerFunction<?, ?> function) {
    return function instanceof PatternWorkerFunction;
  }

  @Override
  @SuppressWarnings("unchecked")
  public HandlerResult execute(
          Worker worker,
          Capability capability,
          Object inputData,
          WorkerContext context,
          ExecutionMetadata metadata) {
    var patternFn = (PatternWorkerFunction) worker.function();
    int timeoutMs = worker.executionPolicy().timeoutMs() != null
                    ? worker.executionPolicy().timeoutMs() : 30_000;
    WorkerRuntime runtime =
            workerRuntimeFactory.create(context.caseId(), metadata.workerName(), context);

    int effectiveTimeoutMs = resolveTimeout(patternFn, timeoutMs);

    var invoker = new EngineAgentInvoker<>(runtime);

    io.casehub.engine.planning.execution.PatternExecutionCheckpoint checkpoint = null;
    if (patternFn.checkpointingEnabled() && metadata.tenancyId() != null) {
      checkpoint =
              checkpointStore
                      .findLatest(context.caseId(), metadata.workerName(), metadata.tenancyId())
                      .orElse(null);
    }

    ExecutionModel<?> baseModel;
    if (patternFn.checkpointingEnabled() && metadata.tenancyId() != null) {
      CheckpointingListener listener;
      if (checkpoint != null) {
        listener = new CheckpointingListener(
            context.caseId(), metadata.workerName(), metadata.tenancyId(),
            checkpointStore::save, checkpoint.completedIterations(), checkpoint.results(),
            checkpoint.driverState());
      } else {
        listener = new CheckpointingListener(
            context.caseId(), metadata.workerName(), metadata.tenancyId(),
            checkpointStore::save, checkpointStore::delete);
      }
      baseModel = addListener(patternFn.model(), listener);
    } else {
      baseModel = patternFn.model();
    }

    final ExecutionModel<?> effectiveModel;
    if (patternFn.judgmentConfig() != null) {
      effectiveModel = injectJudgmentPhase(baseModel, patternFn.judgmentConfig());
    } else {
      effectiveModel = baseModel;
    }

    var useResumableDriver = checkpoint != null && patternFn.rootTask() == null;
    var driver =
            useResumableDriver
            ? new ResumableDriver<>(invoker, checkpoint)
            : new OrchestratedDriver<>(invoker);

    var             exec = java.util.concurrent.Executors.newVirtualThreadPerTaskExecutor();
    ExecutionResult result;
    try {
      var future =
              exec.submit(
                      () -> {
                        if (patternFn.rootTask() != null) {
                          return executeHtn(patternFn, effectiveModel, invoker, inputData);
                        }
                        return executeStandard(patternFn, effectiveModel, driver, inputData);
                      });
      result = future.get(effectiveTimeoutMs, java.util.concurrent.TimeUnit.MILLISECONDS);
    } catch (java.util.concurrent.TimeoutException e) {
      driver.cancel();
      exec.shutdownNow();
      return new HandlerResult(
              WorkerResult.expired("Pattern execution exceeded time budget"),
              patternMetadata(patternFn));
    } catch (Exception e) {
      driver.cancel();
      exec.shutdownNow();
      var cause = e instanceof java.util.concurrent.ExecutionException ? e.getCause() : e;
      return new HandlerResult(
              WorkerResult.failed("Pattern execution failed: " + cause.getMessage()),
              patternMetadata(patternFn));
    } finally {
      exec.shutdown();
    }

    return new HandlerResult(toWorkerResult(result), patternMetadata(patternFn));
  }

  @SuppressWarnings("unchecked")
  private ExecutionResult executeHtn(
      PatternWorkerFunction patternFn,
      ExecutionModel<?> model,
      EngineAgentInvoker<?> invoker,
      Object inputData) {
    var htnExecutor =
        new io.casehub.agency.orchestration.pattern.HtnExecutor<>(
            (io.casehub.agency.orchestration.execution.AgentInvoker<Object>) invoker);
    var constrainedModel =
        applyResourceLimit(
            (ExecutionModel<Object>) (ExecutionModel<?>) model, patternFn.planningConstraints());
    return htnExecutor.execute(
        (io.casehub.engine.plan.TaskNode<Object>) patternFn.rootTask(),
        constrainedModel,
        inputData);
  }

  @SuppressWarnings("unchecked")
  private ExecutionResult executeStandard(
      PatternWorkerFunction patternFn,
      ExecutionModel<?> model,
      OrchestratedDriver<?> driver,
      Object inputData) {
    var constrainedModel =
        applyResourceLimit(
            (ExecutionModel<Object>) (ExecutionModel<?>) model, patternFn.planningConstraints());
    return ((OrchestratedDriver<Object>) driver)
        .execute(constrainedModel, inputData)
        .await()
        .indefinitely();
  }

    private WorkerResult<?> toWorkerResult(ExecutionResult result) {
        return switch (result) {
            case ExecutionResult.Completed c -> WorkerResult.of(c.result() == null ? Map.of()
                                                                                   : c.result() instanceof Map m ? m : Map.of("result", c.result()));
            case ExecutionResult.Failed f -> WorkerResult.failed(f.reason());
            case ExecutionResult.Escalated e -> WorkerResult.failed("Escalated: " + e.reason());
            case ExecutionResult.Cancelled ignored -> WorkerResult.failed("Pattern cancelled");
        };
    }

  private int resolveTimeout(PatternWorkerFunction fn, int defaultTimeoutMs) {
    if (fn.planningConstraints() == null || fn.planningConstraints().timeBudget() == null) {
      return defaultTimeoutMs;
    }
    long budgetMs = fn.planningConstraints().timeBudget().toMillis();
    return (int) Math.min(budgetMs, defaultTimeoutMs);
  }

  @SuppressWarnings("unchecked")
  private <T> ExecutionModel<T> applyResourceLimit(
      ExecutionModel<T> model, PlanningConstraints constraints) {
    if (constraints == null || constraints.resourceLimit() == null) {
      return model;
    }
    int limit = constraints.resourceLimit();
    var original = model.routing();
    RoutingStrategy<T> capped =
        ctx -> {
          var decision = original.route(ctx);
          if (decision
                  instanceof
                  RoutingDecision.Selected selected
              && selected.agents().size() > limit) {
            return new RoutingDecision.Selected(
                selected.agents().subList(0, limit));
          }
          return decision;
        };
    return new ExecutionModel<>(
        capped,
        model.decomposition(),
        model.activation(),
        model.aggregation(),
        model.termination(),
        model.candidateSupplier(),
        model.failurePolicy(),
        model.listeners(),
        model.task(),
        model.patternType(),
        model.backend(),
        model.judgment());
  }

  @SuppressWarnings("unchecked")
  private <T> ExecutionModel<T> injectJudgmentPhase(
      ExecutionModel<T> model, PatternJudgmentConfig config) {
    JudgmentPhase<T> phase = resolveJudgmentPhase(config);
    if (phase == null) return model;
    return new ExecutionModel<>(
        model.routing(),
        model.decomposition(),
        model.activation(),
        model.aggregation(),
        model.termination(),
        model.candidateSupplier(),
        model.failurePolicy(),
        model.listeners(),
        model.task(),
        model.patternType(),
        model.backend(),
        phase);
  }

  @SuppressWarnings("unchecked")
  private <T> JudgmentPhase<T> resolveJudgmentPhase(PatternJudgmentConfig config) {
    if (config.callerConfig() instanceof CallerConfig.Llm) {
      if (agentProvider.isEmpty()) {
        LOG.log(System.Logger.Level.WARNING, "No AgentProvider — skipping pattern judgment phase");
        return null;
      }
      var verifier = resolveVerifier(config.verifierStrategy());
      return (JudgmentPhase<T>)
          new LlmJudgmentPhase<>(agentProvider.get(), config, verifier);
    }
    LOG.log(System.Logger.Level.WARNING,
        "Unsupported caller type for pattern judgment: " + config.callerConfig().getClass().getSimpleName());
    return null;
  }

  private io.casehub.api.spi.judgment.JudgmentVerifier resolveVerifier(String strategyId) {
    if (strategyId == null) return null;
    for (var verifier : judgmentVerifiers) {
      if (strategyId.equals(verifier.id())) {
        return verifier;
      }
    }
    LOG.log(System.Logger.Level.WARNING,
        "JudgmentVerifier '" + strategyId + "' not found — proceeding without verification");
    return null;
  }

  private Map<String, Object> patternMetadata(PatternWorkerFunction fn) {
    return Map.of(
        "patternType", fn.patternType().name(),
        "checkpointingEnabled", fn.checkpointingEnabled());
  }

  @SuppressWarnings("unchecked")
  private static <T> ExecutionModel<T> addListener(
      ExecutionModel<T> model, io.casehub.agency.orchestration.execution.ExecutionEventListener listener) {
    var listeners =
        new java.util.ArrayList<io.casehub.agency.orchestration.execution.ExecutionEventListener>(
            model.listeners());
    listeners.add(listener);
    return new ExecutionModel<>(
        model.routing(),
        model.decomposition(),
        model.activation(),
        model.aggregation(),
        model.termination(),
        model.candidateSupplier(),
        model.failurePolicy(),
        listeners,
        model.task(),
        model.patternType(),
        model.backend(),
        model.judgment());
  }
}
