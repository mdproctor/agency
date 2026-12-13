package io.casehub.agency.nlp;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import dev.langchain4j.model.chat.ChatModel;
import io.casehub.platform.api.nlp.VariationCorpus;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.inject.Instance;
import jakarta.inject.Inject;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.logging.Level;
import java.util.logging.Logger;

@ApplicationScoped
public class LlmVariationGenerator {

    private static final Logger LOG = Logger.getLogger(LlmVariationGenerator.class.getName());
    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final TypeReference<List<String>> LIST_TYPE = new TypeReference<>() {};

    private static final String PROMPT_TEMPLATE = """
            Generate %d natural language phrasings that a user might say to trigger the intent '%s' \
            in the '%s' namespace.%s

            The confirmed phrasing is: "%s"

            Return a JSON array of strings only — no explanation, no markdown fences.""";

    private final Instance<ChatModel> chatModelInstance;

    @Inject
    public LlmVariationGenerator(Instance<ChatModel> chatModelInstance) {
        this.chatModelInstance = chatModelInstance;
    }

    public List<String> generate(String intentName, String namespace,
                                  Set<String> parameters, String confirmedPhrasing,
                                  VariationCorpus existingCorpus) {
        var results = new LinkedHashSet<String>();
        results.add(normalise(confirmedPhrasing));

        if (chatModelInstance.isUnsatisfied()) {
            return List.copyOf(results);
        }

        try {
            String prompt = buildPrompt(intentName, namespace, parameters, confirmedPhrasing);
            String response = chatModelInstance.get().chat(prompt);
            List<String> generated = parseResponse(response);

            for (String variation : generated) {
                String normalised = normalise(variation);
                if (!normalised.isEmpty()) {
                    results.add(normalised);
                }
            }
        } catch (Exception e) {
            LOG.log(Level.WARNING, "LLM variation generation failed", e);
        }

        if (existingCorpus != null) {
            Set<String> existing = existingCorpus.variationsOf(intentName);
            String canonical = existingCorpus.lookup(intentName).isPresent()
                    ? intentName : null;
            results.removeIf(v -> existing.contains(v)
                    || (canonical != null && existingCorpus.lookup(v).isPresent()));
        }

        results.add(normalise(confirmedPhrasing));

        return List.copyOf(results);
    }

    private static String buildPrompt(String intentName, String namespace,
                                       Set<String> parameters, String confirmedPhrasing) {
        String paramSection = parameters.isEmpty() ? ""
                : "\nThe intent has these parameter slots: " + parameters + ". "
                  + "Include these parameter references naturally in the phrasings.";
        return String.format(PROMPT_TEMPLATE, 15, intentName, namespace,
                paramSection, confirmedPhrasing);
    }

    static List<String> parseResponse(String json) {
        if (json == null || json.isBlank()) return List.of();
        json = json.strip();
        if (json.startsWith("```")) {
            json = json.replaceAll("(?i)```json\\s*", "").replaceAll("```\\s*$", "").strip();
        }
        try {
            return MAPPER.readValue(json, LIST_TYPE);
        } catch (Exception e) {
            LOG.log(Level.WARNING, "Failed to parse LLM variations: " + json, e);
            return List.of();
        }
    }

    static String normalise(String text) {
        return text.strip().replaceAll("\\s+", " ").toLowerCase();
    }
}
