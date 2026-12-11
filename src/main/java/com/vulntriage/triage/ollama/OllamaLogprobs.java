package com.vulntriage.triage.ollama;

import com.fasterxml.jackson.databind.JsonNode;
import com.vulntriage.domain.enums.Verdict;

import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Reads the model's real probability for each verdict out of Ollama's token log-probabilities.
 *
 * <p>The answer is JSON such as {@code {"llm_verdict": "TP", ...}}. At the position where the
 * verdict word starts, the model scores every candidate token. "TP" and "FP" are single tokens;
 * "REVIEW" starts with "RE". The candidates' probabilities are summed per verdict (by the first
 * letters, which are unique to each verdict) and normalised over the three verdicts. This is the
 * model's actual preference between the options, unlike the "confidence" number it writes itself.
 *
 * <p>Pure parsing, no network: unit-testable.
 */
public final class OllamaLogprobs {

    private OllamaLogprobs() {}

    private static final Pattern VERDICT_KEY = Pattern.compile("\"llm_verdict\"\\s*:\\s*\"");

    /** Verdict probability mass below this means the model was not choosing among the verdicts. */
    static final double MIN_COVERAGE = 0.5;

    /**
     * @param logprobs the {@code logprobs} array of an Ollama /api/generate response: one entry per
     *                 generated token with {@code token}, {@code logprob} and {@code top_logprobs}
     * @return probabilities indexed by {@link Verdict#ordinal()} (TP, FP, REVIEW) summing to 1, or
     *         {@code null} if they cannot be read reliably
     */
    public static double[] verdictProbabilities(JsonNode logprobs) {
        if (logprobs == null || !logprobs.isArray() || logprobs.isEmpty()) return null;

        // Rebuild the generated text and remember where each token starts
        StringBuilder text = new StringBuilder();
        int n = logprobs.size();
        int[] start = new int[n];
        int[] end = new int[n];
        for (int i = 0; i < n; i++) {
            start[i] = text.length();
            text.append(logprobs.get(i).path("token").asText(""));
            end[i] = text.length();
        }

        Matcher m = VERDICT_KEY.matcher(text);
        if (!m.find()) return null;
        int valueStart = m.end();   // first character of the verdict word

        int tokenIndex = -1;
        for (int i = 0; i < n; i++) {
            if (start[i] <= valueStart && valueStart < end[i]) { tokenIndex = i; break; }
        }
        if (tokenIndex < 0) return null;

        JsonNode alternatives = logprobs.get(tokenIndex).path("top_logprobs");
        if (!alternatives.isArray() || alternatives.isEmpty()) return null;

        double[] mass = new double[Verdict.values().length];
        for (JsonNode alt : alternatives) {
            String candidate = alt.path("token").asText("")
                .replaceAll("[\"'\\s]", "").toUpperCase(Locale.ROOT);
            if (candidate.isEmpty() || !alt.path("logprob").isNumber()) continue;
            double p = Math.exp(alt.path("logprob").asDouble());
            for (Verdict v : Verdict.values()) {
                if (v.name().startsWith(candidate)) { mass[v.ordinal()] += p; break; }
            }
        }

        double total = 0;
        for (double x : mass) total += x;
        if (total < MIN_COVERAGE) return null;
        for (int i = 0; i < mass.length; i++) mass[i] /= total;
        return mass;
    }
}
