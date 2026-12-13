package io.casehub.agency.nlp;

import dev.langchain4j.model.chat.ChatModel;
import io.casehub.platform.api.nlp.VariationCorpus;
import jakarta.enterprise.inject.Instance;
import org.junit.jupiter.api.Test;

import java.util.Collections;
import java.util.Iterator;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

import static org.junit.jupiter.api.Assertions.*;

class LlmVariationGeneratorTest {

    // --- Theme 1: Generation basics ---

    @Test
    void level1_generatesVariationsFromCanonicalIntent() {
        var gen = generator("""
                ["check my balance", "what is my balance", "show balance"]""");

        var result = gen.generate("check-balance", "banking",
                Set.of("accountId"), "check my balance", null);

        assertTrue(result.size() >= 3, "should return at least 3 variations, got " + result.size());
    }

    @Test
    void level2_variationsIncludeOriginalPhrasing() {
        var gen = generator("""
                ["view account balance", "show me the balance"]""");

        var result = gen.generate("check-balance", "banking",
                Set.of(), "check my balance", null);

        assertTrue(result.contains("check my balance"),
                "original confirmed phrasing must always be included");
    }

    @Test
    void level3_variationsPreserveParameterSlots() {
        var gen = generator("""
                ["transfer {amount} to {toAccountId}", "send {amount} to {toAccountId}", "move {amount}"]""");

        var result = gen.generate("transfer", "banking",
                Set.of("amount", "toAccountId"), "transfer {amount} to {toAccountId}", null);

        long withParams = result.stream()
                .filter(v -> v.contains("{amount}"))
                .count();
        assertTrue(withParams >= 2,
                "at least 2 variations should contain parameter slots, got " + withParams);
    }

    @Test
    void level4_emptyParametersGenerateSimpleVariations() {
        var gen = generator("""
                ["hello", "hi there", "hey"]""");

        var result = gen.generate("greet", "general",
                Set.of(), "hello", null);

        assertTrue(result.stream().noneMatch(v -> v.contains("{")),
                "no-param intent should produce phrasings without parameter slots");
    }

    // --- Theme 2: Quality and deduplication ---

    @Test
    void level1_duplicatesRemovedFromOutput() {
        var gen = generator("""
                ["check balance", "Check Balance", "check balance", "view balance"]""");

        var result = gen.generate("check-balance", "banking",
                Set.of(), "check balance", null);

        long checkBalanceCount = result.stream()
                .filter(v -> v.equals("check balance"))
                .count();
        assertEquals(1, checkBalanceCount, "duplicates should be removed");
    }

    @Test
    void level2_existingCorpusVariationsExcluded() {
        var corpus = new StubCorpus();
        corpus.register("check-balance", Set.of("view my balance", "show balance"));

        var gen = generator("""
                ["view my balance", "show balance", "what is my balance"]""");

        var result = gen.generate("check-balance", "banking",
                Set.of(), "check my balance", corpus);

        assertFalse(result.contains("view my balance"),
                "existing corpus variation should be excluded");
        assertFalse(result.contains("show balance"),
                "existing corpus variation should be excluded");
        assertTrue(result.contains("what is my balance"),
                "new variation should be included");
    }

    @Test
    void level3_variationsNormalisedBeforeDedup() {
        var gen = generator("""
                ["Check Balance", "  check   balance  ", "CHECK BALANCE"]""");

        var result = gen.generate("check-balance", "banking",
                Set.of(), "check balance", null);

        long checkBalanceCount = result.stream()
                .filter(v -> v.equals("check balance"))
                .count();
        assertEquals(1, checkBalanceCount,
                "case/whitespace normalisation should collapse duplicates");
    }

    // --- Theme 3: Integration with promotion pipeline ---

    @Test
    void level1_promotedIntentGetsVariationsRegistered() {
        var corpus = new StubCorpus();
        var gen = generator("""
                ["check my balance", "view balance", "show account balance"]""");

        var variations = gen.generate("check-balance", "banking",
                Set.of(), "check my balance", corpus);

        corpus.register("check-balance", Set.copyOf(variations));

        assertTrue(corpus.variationsOf("check-balance").size() >= 2,
                "corpus should have variations after registration");
        assertTrue(corpus.lookup("check my balance").isPresent(),
                "confirmed phrasing should be findable in corpus");
    }

    @Test
    void level2_failedGenerationDoesNotBlockPromotion() {
        ChatModel failing = new ChatModel() {
            @Override
            public String chat(String userMessage) {
                throw new RuntimeException("model unavailable");
            }
        };
        var gen = new LlmVariationGenerator(satisfiedInstance(failing));

        var result = gen.generate("check-balance", "banking",
                Set.of(), "check my balance", null);

        assertEquals(1, result.size(), "should return only the confirmed phrasing");
        assertTrue(result.contains("check my balance"),
                "confirmed phrasing must survive even when LLM fails");
    }

    // --- Helpers ---

    private static LlmVariationGenerator generator(String llmResponse) {
        ChatModel scripted = new ChatModel() {
            @Override
            public String chat(String userMessage) {
                return llmResponse;
            }
        };
        return new LlmVariationGenerator(satisfiedInstance(scripted));
    }

    static Instance<ChatModel> satisfiedInstance(ChatModel model) {
        return new StubInstance<>(model, false);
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

    private static class StubCorpus implements VariationCorpus {
        private final ConcurrentHashMap<String, Set<String>> data = new ConcurrentHashMap<>();

        @Override
        public Optional<String> lookup(String surfaceForm) {
            for (var entry : data.entrySet()) {
                if (entry.getKey().equals(surfaceForm) || entry.getValue().contains(surfaceForm)) {
                    return Optional.of(entry.getKey());
                }
            }
            return Optional.empty();
        }

        @Override
        public void register(String canonical, Set<String> variations) {
            data.merge(canonical, variations, (a, b) -> {
                var merged = new java.util.HashSet<>(a);
                merged.addAll(b);
                return merged;
            });
        }

        @Override
        public Set<String> variationsOf(String canonical) {
            return data.getOrDefault(canonical, Set.of());
        }

        @Override
        public int size() { return data.size(); }
    }
}
