# LLM-Backed ParameterResolver — Resolve Relative References via AgentProvider

Parent: casehubio/platform#1122 (Phase 2 — Context-Aware Evaluation)
Issue: casehubio/agency#613

## 1. Problem

Platform provides a `ParameterResolver` SPI (platform-api) with a mechanical default (`TraceParameterResolver` in intent-normaliser) that handles fractions, pronouns, and field carryover via heuristics. These heuristics are limited — they can't resolve implicit context ("transfer to savings" after a balance check → infer source account) or handle novel phrasing patterns.

An LLM-backed implementation can resolve all three categories (arithmetic, pronoun, implicit) through natural language understanding rather than keyword matching.

## 2. Design

### 2.1 LlmParameterResolver

**Location:** `agency/src/main/java/io/casehub/agency/nlp/LlmParameterResolver.java`

**CDI wiring:** `@Alternative @Priority(200) @ApplicationScoped implements ParameterResolver` — displaces `TraceParameterResolver` (@Priority 100) and `NoOpParameterResolver` (@DefaultBean) when agency is on classpath.

```java
@Alternative
@Priority(200)
@ApplicationScoped
public class LlmParameterResolver implements ParameterResolver {

    private final Instance<AgentProvider> agentProviderInstance;

    @Inject
    public LlmParameterResolver(Instance<AgentProvider> agentProviderInstance) {
        this.agentProviderInstance = agentProviderInstance;
    }

    @Override
    public Map<String, String> resolve(Map<String, String> extractedFields,
                                       List<ResolutionTrace> context) {
        if (context.isEmpty()) return extractedFields;
        if (agentProviderInstance.isUnsatisfied()) return extractedFields;
        // ... LLM invocation
    }
}
```

### 2.2 LLM Invocation

Uses `StructuredAgentInvoker.invokeText()` with `AgentSessionConfig.of(systemPrompt, userPrompt)` — the standard agency LLM invocation pattern (same as `LlmReflectionSynthesizer`).

**System prompt:**
```
You resolve relative references in extracted parameters using prior resolution context.

Given:
- Prior resolution traces (what was resolved in earlier turns)
- Current extracted fields (what was extracted from the current utterance)

Resolve:
1. Arithmetic references: "half", "double", "a third" → compute from prior numeric values
2. Pronoun references: "the same account", "that amount" → lookup from prior traces
3. Implicit context: infer missing fields from prior traces when the current action implies them

Return a JSON object with ONLY the resolved fields. Include every field from the input,
with relative references replaced by concrete values. Fields that are already concrete
should be returned unchanged.

Respond with valid JSON only — no explanation, no markdown fences.
```

**User prompt:** Serialised as JSON:
```json
{
  "traces": [
    {"action": "check-balance", "namespace": "banking", "fields": {"balance": "4230"}, "outcome": "Balance: $4,230"}
  ],
  "currentFields": {"amount": "half", "toAccountId": "savings"}
}
```

### 2.3 Response Parsing

Parse the LLM response as a `Map<String, String>` using `StructuredAgentInvoker.invokeText()` + Jackson. Strip markdown fences via `StructuredAgentInvoker.stripFences()` and extract JSON via `extractJson()`.

Merge strategy: LLM output replaces current fields entirely (the LLM receives all fields and returns all fields). If a field is missing from the LLM output, retain the original value.

### 2.4 Graceful Degradation

| Condition | Behaviour |
|-----------|-----------|
| Empty context | Return `extractedFields` unchanged (no LLM call) |
| `AgentProvider` not resolvable | Return unchanged |
| LLM invocation error | Log warning, return unchanged |
| Response parse error | Log warning, return unchanged |

On transient LLM failure, the evaluator's `Fallthrough` path handles incomplete parameters — the utterance falls through to the LLM chat path instead. This is acceptable graceful degradation.

### 2.5 CDI Priority Chain

| Implementation | Priority | Active when |
|---------------|----------|-------------|
| `NoOpParameterResolver` | @DefaultBean | No alternatives on classpath |
| `TraceParameterResolver` | @Alternative(100) | intent-normaliser on classpath, agency absent |
| `LlmParameterResolver` | @Alternative(200) | agency on classpath |

Apps without agency (e.g., standalone platform) get the mechanical resolver. Apps with agency get the LLM resolver.

## 3. Testing Strategy

Levelled tutorial-style tests in `agency/src/test/java/io/casehub/agency/nlp/LlmParameterResolverTest.java`. Mock `AgentProvider` returns scripted JSON responses.

**Theme 1: Arithmetic references**
1. `level1_literalValuesPassThrough` — no context, fields returned unchanged
2. `level2_halfResolvesFromPriorBalance` — "half" → 2115 from prior balance 4230
3. `level3_doubleAndThirdResolve` — "double", "a third" from prior trace
4. `level4_arithmeticWithNoContextFallsThrough` — "half" with no context → unchanged

**Theme 2: Pronoun references**
1. `level1_sameAccountResolvesFromPriorTrace` — "the same account" → accountId
2. `level2_thatAmountResolvesFromPriorTrace` — "that amount" → amount
3. `level3_multiplePriorTracesUseMostRecent` — two traces, latest wins
4. `level4_ambiguousPronounReturnsUnchanged` — no matching field → unchanged

**Theme 3: Implicit context**
1. `level1_transferAfterBalanceCheckInfersSourceAccount` — infer source account
2. `level2_noImplicitContextWhenNamespacesDiffer` — different namespace → no inference

**Theme 4: Degradation**
1. `level1_agentProviderUnsatisfiedReturnsUnchanged`
2. `level2_llmErrorReturnsUnchanged`
3. `level3_malformedJsonReturnsUnchanged`

The mock `AgentProvider` returns pre-scripted responses per test — no actual LLM calls. Each test configures the mock to return a specific JSON response that matches what the LLM would return for that scenario.

## 4. Scope Boundaries

### In scope (#613)

- `LlmParameterResolver` in agency module
- System + user prompt templates
- JSON response parsing with fence-stripping
- Graceful degradation on all failure modes
- Levelled tutorial tests with mock AgentProvider

### Out of scope

- Embedding-based `SimilarityFunction` → agency#614
- LLM-backed `VariationGenerator` → agency#615
- Prompt optimisation or few-shot examples (future tuning)
- Parameter resolution pattern promotion (learning flywheel — future work)

## References

- `ParameterResolver.java` (platform-api) — SPI interface
- `TraceParameterResolver.java` (intent-normaliser) — mechanical implementation
- `LlmReflectionSynthesizer.java` (agency) — CDI pattern for LLM-backed alternatives
- `StructuredAgentInvoker.java` (agency-core) — LLM invocation + JSON parsing utility
- `AgentSessionConfig.java` (agent-api) — `of(systemPrompt, userPrompt)` factory
- casehubio/platform#1122 — parent epic
- casehubio/platform#1125 — ParameterResolver SPI design
- casehubio/platform#1126 — TraceParameterResolver (mechanical companion)
