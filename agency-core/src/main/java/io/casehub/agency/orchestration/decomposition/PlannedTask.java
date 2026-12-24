package io.casehub.agency.orchestration.decomposition;

import io.casehub.api.model.coordination.ExecutorRef;
import io.casehub.api.model.coordination.TaskStatus;
import io.casehub.agency.core.AgentRef;
import io.casehub.engine.plan.TaskNode;
import org.jspecify.annotations.Nullable;

import java.time.Instant;
import java.util.Objects;

public record PlannedTask<T>(
        String id,
        Instant createdAt,
        String description,
        AgentRef agent,
        @Nullable String rationale,
        @Nullable OutputContract outputContract)
        implements TaskNode.LeafTask<T> {
    public PlannedTask {
        Objects.requireNonNull(id, "id");
        Objects.requireNonNull(createdAt, "createdAt");
        Objects.requireNonNull(description, "description");
        Objects.requireNonNull(agent, "agent");
    }

    public PlannedTask(String id, Instant createdAt, String description,
                       AgentRef agent, @Nullable String rationale) {
        this(id, createdAt, description, agent, rationale, null);
    }

    @Override
    public ExecutorRef executor() {
        return agent;
    }

    @Override
    public TaskStatus status() {
        return TaskStatus.PENDING;
    }
}
