---
layout: post
title: "Teaching the Matcher to Hear"
date: 2026-12-13
entry_type: note
subtype: diary
projects: [casehubio/agency]
tags: [nlp, embeddings, similarity, variation-generation, intent-normaliser]
---

# Teaching the Matcher to Hear

The intent normaliser's template matcher is good at what it does — Jaccard shingling over word sets, fast and predictable. But "cancel my appointment" and "I need to reschedule" share zero words. Jaccard scores them at 0.0, which is correct by its own metric and useless for intent matching.

We added two beans to agency that give the normaliser a semantic ear: one that scores similarity through embeddings instead of string overlap, and one that generates phrasings so a promoted intent doesn't enter the mechanical pipeline with only the single sentence that triggered it.

## Cosine over Jaccard

`EmbeddingSimilarityFunction` implements the same `SimilarityFunction` SPI that `JaccardSimilarityFunction` does. The difference is what "similar" means. Jaccard counts shared shingles. The embedding version calls `EmbeddingModel` to get a vector for each string and computes cosine similarity between them.

```java
Embedding embA = cache.computeIfAbsent(a, this::embed);
Embedding embB = cache.computeIfAbsent(b, this::embed);
return cosineSimilarity(embA.vector(), embB.vector());
```

The `ConcurrentHashMap` cache is deliberate. Intent matching happens on the hot path — the same canonical phrasings get scored repeatedly against incoming text. Embedding each string once and caching the vector avoids redundant round-trips to the model backend.

The CDI wiring follows the established override pattern: platform provides `DefaultSimilarityFunction` as a `@DefaultBean` delegating to Jaccard, and agency's `@Alternative @Priority(200)` displaces it when agency is on the classpath. When no `EmbeddingModel` is available — a deployment without an LLM backend configured — it falls back to Jaccard silently. No exception, no degraded mode flag; the caller doesn't know.

![CDI override pattern for SimilarityFunction](images/similarity-override.svg)

## Generating Phrasings for Promoted Intents

When an intent gets promoted from LLM-resolved to mechanical (via the promotion pipeline in platform#1086), it arrives with exactly one confirmed phrasing — the sentence the user said that triggered the promotion. That's not enough for a template matcher to reliably recognise it.

`LlmVariationGenerator` takes the intent's name, namespace, parameters, and the confirmed phrasing, then asks `ChatModel` to generate 10–20 natural variations. The prompt is straightforward: produce a JSON array of strings, no markdown fences, no explanation. The generator normalises case and whitespace, deduplicates, and excludes any variations already in the `VariationCorpus`.

The confirmed phrasing always survives — it's added to the result set before and after deduplication. If the LLM fails entirely, the intent still gets promoted with its original phrasing. The variation generator is an enrichment step, not a gate.

## What This Changes

Before these two beans, the normaliser's mechanical path was limited to what it could match lexically. After: "reschedule my meeting" and "move the appointment to Tuesday" can score as semantically close even though they share one word. And a newly promoted intent enters the corpus with a dozen phrasings instead of one, so the template matcher has real coverage from the start.

The interesting constraint was keeping both beans safe as CDI alternatives. `EmbeddingModel` and `ChatModel` are `provided`-scope dependencies — agency doesn't ship them, the deployment does. The `Instance<>` wrapper and `isUnsatisfied()` checks mean both beans degrade to no-ops when their LLM dependency isn't available, which is the right behaviour for a library that shouldn't force its consumers into a specific model backend.
