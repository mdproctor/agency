package io.casehub.agency.optimisation.prompt.optimiser;

import io.casehub.agency.optimisation.prompt.DiversityStrategy;
import io.casehub.agency.optimisation.prompt.ExampleCandidate;
import io.casehub.platform.api.nlp.JaccardSimilarityFunction;
import io.casehub.platform.api.nlp.SimilarityFunction;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;

public class OutcomeAwareDiversityStrategy implements DiversityStrategy {

    private final double diversityWeight;
    private final SimilarityFunction similarityFunction;


    public OutcomeAwareDiversityStrategy(double diversityWeight) {
        this(diversityWeight, JaccardSimilarityFunction.wordLevel());
    }

    public OutcomeAwareDiversityStrategy(double diversityWeight, SimilarityFunction similarityFunction) {
        if (diversityWeight < 0 || diversityWeight > 1) {
            throw new IllegalArgumentException("diversityWeight must be in [0, 1]");
        }
        this.diversityWeight    = diversityWeight;
        this.similarityFunction = similarityFunction;
    }


    @Override
    public List<ExampleCandidate> select(List<ExampleCandidate> shortlist, int maxExamples) {
        if (shortlist.isEmpty() || maxExamples <= 0) return List.of();
        if (shortlist.size() <= maxExamples) return shortlist;

        var selected = new ArrayList<ExampleCandidate>();

        if (diversityWeight > 0) {
            var byOutcome = new LinkedHashMap<String, List<ExampleCandidate>>();
            for (var c : shortlist) {
                byOutcome.computeIfAbsent(c.outcome().toLowerCase(), k -> new ArrayList<>()).add(c);
            }
            for (var group : byOutcome.values()) {
                if (selected.size() >= maxExamples) break;
                group.stream()
                        .max(Comparator.comparingDouble(c -> c.qualityScore() * c.similarityScore()))
                        .ifPresent(selected::add);
            }
        }

        var remaining = new ArrayList<>(shortlist);
        remaining.removeAll(selected);

        while (selected.size() < maxExamples && !remaining.isEmpty()) {
            ExampleCandidate best = null;
            double bestScore = Double.NEGATIVE_INFINITY;
            for (var candidate : remaining) {
                double relevance = candidate.qualityScore() * candidate.similarityScore();
                double maxSim = selected.stream()
                        .mapToDouble(s -> jaccard(candidate, s))
                        .max().orElse(0.0);
                double score = (1 - diversityWeight) * relevance - diversityWeight * maxSim;
                if (score > bestScore) {
                    bestScore = score;
                    best = candidate;
                }
            }
            selected.add(best);
            remaining.remove(best);
        }

        selected.sort(Comparator.comparingDouble(
                (ExampleCandidate c) -> c.qualityScore() * c.similarityScore()).reversed());
        return List.copyOf(selected);
    }

    private double jaccard(ExampleCandidate a, ExampleCandidate b) {
        String textA = (a.input() + " " + a.output()).trim();
        String textB = (b.input() + " " + b.output()).trim();
        if (textA.isEmpty() || textB.isEmpty()) {return 0.0;}
        return similarityFunction.score(textA, textB);
    }

}
