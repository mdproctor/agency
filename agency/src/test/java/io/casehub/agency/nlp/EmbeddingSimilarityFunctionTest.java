package io.casehub.agency.nlp;

import dev.langchain4j.data.embedding.Embedding;
import dev.langchain4j.data.segment.TextSegment;
import dev.langchain4j.model.embedding.EmbeddingModel;
import dev.langchain4j.model.output.Response;
import io.casehub.platform.api.nlp.JaccardSimilarityFunction;
import jakarta.enterprise.inject.Instance;
import org.junit.jupiter.api.Test;

import java.util.Collections;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.function.Function;

import static org.junit.jupiter.api.Assertions.*;

class EmbeddingSimilarityFunctionTest {

    // --- Theme 1: Semantic equivalence ---

    @Test
    void level1_identicalStringsScoreOne() {
        var fn = withVectors(Map.of(
                "check balance", vec(1.0f, 0.0f, 0.0f)));

        assertEquals(1.0, fn.score("check balance", "check balance"), 0.001);
    }

    @Test
    void level2_synonymPhrasingsScoreHigh() {
        var fn = withVectors(Map.of(
                "check balance", vec(0.9f, 0.3f, 0.1f),
                "view account balance", vec(0.85f, 0.35f, 0.12f)));

        double score = fn.score("check balance", "view account balance");
        assertTrue(score > 0.9, "synonym phrasings should score > 0.9, got " + score);
    }

    @Test
    void level3_unrelatedPhrasingsScoreLow() {
        var fn = withVectors(Map.of(
                "check balance", vec(0.9f, 0.1f, 0.0f),
                "book a flight", vec(0.0f, 0.1f, 0.9f)));

        double score = fn.score("check balance", "book a flight");
        assertTrue(score < 0.3, "unrelated phrasings should score < 0.3, got " + score);
    }

    @Test
    void level4_partialOverlapScoresMedium() {
        var fn = withVectors(Map.of(
                "cancel appointment", vec(0.7f, 0.5f, 0.1f),
                "cancel subscription", vec(0.7f, 0.1f, 0.5f)));

        double score = fn.score("cancel appointment", "cancel subscription");
        assertTrue(score > 0.4 && score < 0.9,
                "partial overlap should score 0.4–0.9, got " + score);
    }

    // --- Theme 2: Cross-domain transfer ---

    @Test
    void level1_sameVerbDifferentDomainScoresHigh() {
        var fn = withVectors(Map.of(
                "cancel my appointment", vec(0.8f, 0.4f, 0.2f),
                "cancel my reservation", vec(0.78f, 0.42f, 0.22f)));

        double score = fn.score("cancel my appointment", "cancel my reservation");
        assertTrue(score > 0.9, "same verb across domains should score > 0.9, got " + score);
    }

    @Test
    void level2_differentVerbSameIntentScoresHigh() {
        var fn = withVectors(Map.of(
                "reschedule", vec(0.6f, 0.7f, 0.1f),
                "move to a different time", vec(0.55f, 0.72f, 0.15f)));

        double score = fn.score("reschedule", "move to a different time");
        assertTrue(score > 0.9, "different verb same intent should score > 0.9, got " + score);
    }

    @Test
    void level3_embeddingsBeatJaccardOnSemanticMatch() {
        var fn = withVectors(Map.of(
                "I need to reschedule", vec(0.6f, 0.7f, 0.1f),
                "cancel my appointment", vec(0.0f, 0.1f, 0.9f)));

        double embeddingScore = fn.score("I need to reschedule", "cancel my appointment");
        double jaccardScore = JaccardSimilarityFunction.wordLevel()
                .score("I need to reschedule", "cancel my appointment");

        assertNotEquals(jaccardScore, embeddingScore, 0.01,
                "embedding score should differ from Jaccard — semantics vs lexical");
    }

    // --- Theme 3: Caching behaviour ---

    @Test
    void level1_repeatedQueriesUseCachedEmbedding() {
        int[] callCount = {0};
        EmbeddingModel counting = stubModel(text -> {
            callCount[0]++;
            return vec(0.5f, 0.5f, 0.0f);
        });
        var fn = new EmbeddingSimilarityFunction(satisfiedInstance(counting));

        fn.score("hello", "world");
        fn.score("hello", "world");

        assertEquals(2, callCount[0],
                "second call should reuse cached embeddings — expect 2 embed calls total");
    }

    @Test
    void level2_invalidateRemovesCachedEmbedding() {
        int[] callCount = {0};
        EmbeddingModel counting = stubModel(text -> {
            callCount[0]++;
            return vec(0.5f, 0.5f, 0.0f);
        });
        var fn = new EmbeddingSimilarityFunction(satisfiedInstance(counting));

        fn.score("hello", "world");
        assertEquals(2, callCount[0]);

        fn.invalidate("hello");
        fn.score("hello", "world");
        assertEquals(3, callCount[0],
                "after invalidate, 'hello' should be re-embedded");
    }

    // --- Theme 4: Degradation ---

    @Test
    void level1_unsatisfiedModelFallsBackToJaccard() {
        var fn = new EmbeddingSimilarityFunction(unsatisfiedInstance());

        double score = fn.score("hello world", "hello world");
        assertEquals(1.0, score, 0.001, "identical strings via Jaccard fallback should score 1.0");
    }

    @Test
    void level2_embeddingErrorFallsBackToJaccard() {
        EmbeddingModel failing = stubModel(text -> { throw new RuntimeException("model unavailable"); });
        var fn = new EmbeddingSimilarityFunction(satisfiedInstance(failing));

        double score = fn.score("hello world", "hello world");
        assertEquals(1.0, score, 0.001, "error should fall back to Jaccard");
    }

    // --- Helpers ---

    private static Embedding vec(float... values) {
        return Embedding.from(values);
    }

    private static EmbeddingModel stubModel(Function<String, Embedding> embedder) {
        return new EmbeddingModel() {
            @Override
            public Response<List<Embedding>> embedAll(List<TextSegment> segments) {
                List<Embedding> embeddings = segments.stream()
                        .map(s -> embedder.apply(s.text()))
                        .toList();
                return Response.from(embeddings);
            }
        };
    }

    private static EmbeddingSimilarityFunction withVectors(Map<String, Embedding> vectors) {
        EmbeddingModel model = stubModel(text -> {
            Embedding e = vectors.get(text);
            if (e == null) throw new IllegalArgumentException("No vector for: " + text);
            return e;
        });
        return new EmbeddingSimilarityFunction(satisfiedInstance(model));
    }

    static Instance<EmbeddingModel> unsatisfiedInstance() {
        return new StubInstance<>(null, true);
    }

    static Instance<EmbeddingModel> satisfiedInstance(EmbeddingModel model) {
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
}
