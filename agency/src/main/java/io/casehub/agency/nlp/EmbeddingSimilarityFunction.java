package io.casehub.agency.nlp;

import dev.langchain4j.data.embedding.Embedding;
import dev.langchain4j.model.embedding.EmbeddingModel;
import io.casehub.platform.api.nlp.JaccardSimilarityFunction;
import io.casehub.platform.api.nlp.SimilarityFunction;
import jakarta.annotation.Priority;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.inject.Alternative;
import jakarta.enterprise.inject.Instance;
import jakarta.inject.Inject;

import java.util.concurrent.ConcurrentHashMap;
import java.util.logging.Level;
import java.util.logging.Logger;

@Alternative
@Priority(200)
@ApplicationScoped
public class EmbeddingSimilarityFunction implements SimilarityFunction {

    private static final Logger LOG = Logger.getLogger(EmbeddingSimilarityFunction.class.getName());

    private final Instance<EmbeddingModel> embeddingModelInstance;
    private final SimilarityFunction fallback = JaccardSimilarityFunction.wordLevel();
    private final ConcurrentHashMap<String, Embedding> cache = new ConcurrentHashMap<>();

    @Inject
    public EmbeddingSimilarityFunction(Instance<EmbeddingModel> embeddingModelInstance) {
        this.embeddingModelInstance = embeddingModelInstance;
    }

    @Override
    public double score(String a, String b) {
        if (embeddingModelInstance.isUnsatisfied()) {
            return fallback.score(a, b);
        }
        try {
            Embedding embA = cache.computeIfAbsent(a, this::embed);
            Embedding embB = cache.computeIfAbsent(b, this::embed);
            return cosineSimilarity(embA.vector(), embB.vector());
        } catch (Exception e) {
            LOG.log(Level.WARNING, "Embedding similarity failed, falling back to Jaccard", e);
            return fallback.score(a, b);
        }
    }

    public void invalidate(String text) {
        cache.remove(text);
    }

    private Embedding embed(String text) {
        return embeddingModelInstance.get().embed(text).content();
    }

    static double cosineSimilarity(float[] a, float[] b) {
        if (a.length != b.length) {
            throw new IllegalArgumentException(
                    "Vector dimensions must match: " + a.length + " vs " + b.length);
        }
        double dot = 0.0;
        double normA = 0.0;
        double normB = 0.0;
        for (int i = 0; i < a.length; i++) {
            dot += a[i] * b[i];
            normA += a[i] * a[i];
            normB += b[i] * b[i];
        }
        double denom = Math.sqrt(normA) * Math.sqrt(normB);
        if (denom < 1e-10) return 0.0;
        return Math.max(0.0, Math.min(1.0, dot / denom));
    }
}
