package io.casehub.agency.nlp;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.casehub.agency.core.invoke.StructuredAgentInvoker;
import io.casehub.platform.agent.AgentProvider;
import io.casehub.platform.agent.AgentSessionConfig;
import io.casehub.platform.api.nlp.ParameterResolver;
import io.casehub.platform.api.nlp.ResolutionTrace;
import jakarta.annotation.Priority;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.inject.Alternative;
import jakarta.enterprise.inject.Instance;
import jakarta.inject.Inject;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.logging.Level;
import java.util.logging.Logger;

@Alternative
@Priority(200)
@ApplicationScoped
public class LlmParameterResolver implements ParameterResolver {

    private static final Logger LOG = Logger.getLogger(LlmParameterResolver.class.getName());
    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final TypeReference<Map<String, String>> MAP_TYPE = new TypeReference<>() {};

    private static final String SYSTEM_PROMPT = """
            You resolve relative references in extracted parameters using prior resolution context.

            Given prior resolution traces and current extracted fields, resolve:
            1. Arithmetic references: "half", "double", "a third" — compute from prior numeric values
            2. Pronoun references: "the same account", "that amount" — lookup from prior traces
            3. Implicit context: infer missing fields from prior traces when the action implies them

            Return a JSON object with ALL fields from the input. Replace relative references \
            with concrete values. Leave already-concrete fields unchanged.

            Respond with valid JSON only — no explanation, no markdown fences.""";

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

        try {
            String userPrompt = buildUserPrompt(extractedFields, context);
            String response = invokeLlm(userPrompt);
            if (response == null) return extractedFields;
            return parseResponse(response, extractedFields);
        } catch (Exception e) {
            LOG.log(Level.WARNING, "LLM parameter resolution failed", e);
            return extractedFields;
        }
    }

    private String buildUserPrompt(Map<String, String> fields,
                                    List<ResolutionTrace> context) throws JsonProcessingException {
        var prompt = Map.of(
                "traces", context.stream().map(t -> Map.of(
                        "action", t.action(),
                        "namespace", t.namespace(),
                        "fields", t.fields(),
                        "outcome", t.outcome() != null ? t.outcome() : ""
                )).toList(),
                "currentFields", fields
        );
        return MAPPER.writeValueAsString(prompt);
    }

    private String invokeLlm(String userPrompt) {
        var provider = agentProviderInstance.get();
        var result = StructuredAgentInvoker.invokeText(provider,
                AgentSessionConfig.of(SYSTEM_PROMPT, userPrompt));
        if (result instanceof StructuredAgentInvoker.InvocationResult.Success<String> s) {
            return s.value();
        }
        if (result instanceof StructuredAgentInvoker.InvocationResult.AgentError<String> e) {
            LOG.warning("LLM parameter resolution invocation failed: " + e.reason());
        }
        return null;
    }

    private Map<String, String> parseResponse(String response,
                                               Map<String, String> fallback) {
        try {
            var cleaned = StructuredAgentInvoker.stripFences(response);
            var json = StructuredAgentInvoker.extractJson(cleaned);
            Map<String, String> resolved = MAPPER.readValue(json, MAP_TYPE);
            var merged = new HashMap<>(fallback);
            merged.putAll(resolved);
            return Map.copyOf(merged);
        } catch (JsonProcessingException e) {
            LOG.warning("Malformed JSON from LLM parameter resolution: " + e.getMessage());
            return fallback;
        }
    }
}
