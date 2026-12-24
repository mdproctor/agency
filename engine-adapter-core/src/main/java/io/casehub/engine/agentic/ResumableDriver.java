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

import io.casehub.agency.core.AgentRef;
import io.casehub.agency.core.AgentResult;
import io.casehub.agency.orchestration.execution.ExecutionModel;
import io.casehub.agency.orchestration.execution.ExecutionResult;
import io.casehub.agency.orchestration.execution.ExecutionState;
import io.casehub.agency.orchestration.execution.OrchestratedDriver;
import io.casehub.engine.planning.execution.PatternExecutionCheckpoint;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.Map;

public class ResumableDriver<T> extends OrchestratedDriver<T> {

  private final PatternExecutionCheckpoint checkpoint;

  public ResumableDriver(
      io.casehub.agency.orchestration.execution.AgentInvoker<T> invoker,
      PatternExecutionCheckpoint checkpoint) {
    super(invoker);
    this.checkpoint = checkpoint;
  }

    @Override
    protected ExecutionResult runLoop(ExecutionModel<T> model, T context, io.casehub.agency.orchestration.execution.RunContext run) {
        var start      = Instant.now();
        var allResults = restoreResults(model);
        int iteration  = checkpoint.completedIterations();

        restoreDriverState(model, run);

        while (!isCancelled(run)) {
            transition(model, new ExecutionState.Running(iteration), run);
            var result = executeIteration(model, context, iteration, start, allResults, run);
            if (result != null) {
                return result;
            }
            iteration++;
        }

        transition(model, new ExecutionState.Cancelled(), run);
        return new ExecutionResult.Cancelled();
    }

  private ArrayList<AgentResult> restoreResults(ExecutionModel<T> model) {
    var candidates = model.candidateSupplier().get();
    var nameToRef = new HashMap<String, AgentRef>();
    for (var c : candidates) {
      nameToRef.put(c.ref().name(), c.ref());
    }
    var restored = new ArrayList<AgentResult>();
    for (var record : checkpoint.results()) {
      var ref = nameToRef.getOrDefault(record.agentId(), placeholderRef(record.agentId()));
      var status = AgentResult.AgentResultStatus.valueOf(record.status());
      restored.add(
          new AgentResult(ref, record.output(), Duration.ofMillis(record.durationMs()), status));
    }
    return restored;
  }

    @SuppressWarnings("unchecked")
    private void restoreDriverState(ExecutionModel<T> model, io.casehub.agency.orchestration.execution.RunContext run) {
        var candidates = model.candidateSupplier().get();
        var nameToRef  = new HashMap<String, AgentRef>();
        for (var c : candidates) {
            nameToRef.put(c.ref().name(), c.ref());
        }

        var restoredActivations = new HashMap<AgentRef, Integer>();
        var restoredIdle        = new HashMap<AgentRef, Integer>();

        var driverState = checkpoint.driverState();
        if (driverState.containsKey("activationCounts")) {
            var counts = (Map<String, Integer>) driverState.get("activationCounts");
            counts.forEach((name, count) -> {
                var ref = nameToRef.get(name);
                if (ref != null) {
                    restoredActivations.put(ref, count);
                }
            });
        }
        if (driverState.containsKey("consecutiveIdleCounts")) {
            var counts = (Map<String, Integer>) driverState.get("consecutiveIdleCounts");
            counts.forEach((name, count) -> {
                var ref = nameToRef.get(name);
                if (ref != null) {
                    restoredIdle.put(ref, count);
                }
            });
        }

        run.restoreState(checkpoint.completedIterations(), restoredActivations, restoredIdle);
    }

  private static AgentRef placeholderRef(String agentId) {
    return AgentRef.external(
        agentId, ctx -> java.util.concurrent.CompletableFuture.completedFuture(null));
  }
}
