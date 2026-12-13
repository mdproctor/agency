package io.casehub.agency.nlp;

import io.casehub.platform.agent.AgentEvent;
import io.casehub.platform.agent.AgentProvider;
import io.casehub.platform.agent.AgentSession;
import io.casehub.platform.agent.AgentSessionConfig;
import io.casehub.platform.agent.AgentSessionInit;
import io.casehub.platform.api.nlp.ResolutionTrace;
import io.smallrye.mutiny.Multi;
import jakarta.enterprise.inject.Instance;
import org.junit.jupiter.api.Test;

import java.util.Collections;
import java.util.Iterator;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

class LlmParameterResolverTest {

    // --- Theme 4: Degradation ---

    @Test
    void level1_emptyContextReturnsFieldsUnchanged() {
        var resolver = new LlmParameterResolver(unsatisfiedInstance());
        var fields = Map.of("amount", "500", "toAccountId", "savings");

        var result = resolver.resolve(fields, List.of());

        assertEquals(fields, result);
    }

    @Test
    void level2_agentProviderUnsatisfiedReturnsUnchanged() {
        var resolver = new LlmParameterResolver(unsatisfiedInstance());
        var fields = Map.of("amount", "half");
        var context = List.of(trace("check-balance", "banking",
                Map.of("balance", "4230"), "Balance: $4,230"));

        var result = resolver.resolve(fields, context);

        assertEquals(fields, result);
    }

    @Test
    void level3_llmErrorReturnsUnchanged() {
        var provider = errorProvider("Service unavailable");
        var resolver = new LlmParameterResolver(satisfiedInstance(provider));
        var fields = Map.of("amount", "half");
        var context = List.of(trace("check-balance", "banking",
                Map.of("balance", "4230"), "ok"));

        var result = resolver.resolve(fields, context);

        assertEquals(fields, result);
    }

    @Test
    void level4_malformedJsonReturnsUnchanged() {
        var provider = scriptedProvider("not valid json at all");
        var resolver = new LlmParameterResolver(satisfiedInstance(provider));
        var fields = Map.of("amount", "half");
        var context = List.of(trace("check-balance", "banking",
                Map.of("balance", "4230"), "ok"));

        var result = resolver.resolve(fields, context);

        assertEquals(fields, result);
    }

    // --- Helpers ---

    private static ResolutionTrace trace(String action, String namespace,
                                          Map<String, String> fields, String outcome) {
        return new ResolutionTrace(action, namespace, fields, outcome);
    }

    static Instance<AgentProvider> unsatisfiedInstance() {
        return new StubInstance<>(null, true);
    }

    static Instance<AgentProvider> satisfiedInstance(AgentProvider provider) {
        return new StubInstance<>(provider, false);
    }

    static AgentProvider scriptedProvider(String response) {
        return new AgentProvider() {
            @Override
            public Multi<AgentEvent> invoke(AgentSessionConfig config) {
                return Multi.createFrom().items(
                        new AgentEvent.TextDelta(response),
                        new AgentEvent.InvocationComplete(
                                0, 0, 0, 0, 0, 0.0, 0, 0, null, 1, false, "mock", "default"));
            }

            @Override
            public AgentSession openSession(AgentSessionInit init) {
                throw new UnsupportedOperationException("not used in tests");
            }
        };
    }

    static AgentProvider errorProvider(String message) {
        return new AgentProvider() {
            @Override
            public Multi<AgentEvent> invoke(AgentSessionConfig config) {
                return Multi.createFrom().items(
                        new AgentEvent.TextDelta(message),
                        new AgentEvent.InvocationComplete(
                                0, 0, 0, 0, 0, 0.0, 0, 0, null, 1, true, "mock", "default"));
            }

            @Override
            public AgentSession openSession(AgentSessionInit init) {
                throw new UnsupportedOperationException("not used in tests");
            }
        };
    }

    private record StubInstance<T>(T value, boolean unsatisfied)
            implements Instance<T> {
        @Override public T get() { return value; }
        @Override public boolean isUnsatisfied() { return unsatisfied; }
        @Override public boolean isResolvable() { return !unsatisfied; }
        @Override public boolean isAmbiguous() { return false; }
        @Override public void destroy(T instance) {}
        @Override public Handle<T> getHandle() { return null; }
        @Override public Iterable<Handle<T>> handles() { return List.of(); }
        @Override public Instance<T> select(java.lang.annotation.Annotation... qualifiers) { return this; }
        @Override public <U extends T> Instance<U> select(Class<U> subtype, java.lang.annotation.Annotation... qualifiers) { return null; }
        @Override public <U extends T> Instance<U> select(jakarta.enterprise.util.TypeLiteral<U> subtype, java.lang.annotation.Annotation... qualifiers) { return null; }
        @Override public Iterator<T> iterator() { return Collections.emptyIterator(); }
    }
}
