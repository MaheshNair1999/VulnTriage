package com.vulntriage.triage.ollama;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

/** Reads verdict probabilities out of Ollama token log-probabilities (no network). */
class OllamaLogprobsTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    /** One generated token with its alternatives: {@code alts} is "token:logprob" pairs. */
    private static String tok(String token, String... alts) {
        StringBuilder sb = new StringBuilder("{\"token\":").append(quote(token)).append(",\"logprob\":0,\"top_logprobs\":[");
        for (int i = 0; i < alts.length; i++) {
            int cut = alts[i].lastIndexOf(':');
            if (i > 0) sb.append(',');
            sb.append("{\"token\":").append(quote(alts[i].substring(0, cut)))
              .append(",\"logprob\":").append(alts[i].substring(cut + 1)).append('}');
        }
        return sb.append("]}").toString();
    }

    private static String quote(String s) {
        return "\"" + s.replace("\\", "\\\\").replace("\"", "\\\"").replace("\n", "\\n") + "\"";
    }

    private static JsonNode array(String... tokens) throws Exception {
        return MAPPER.readTree("[" + String.join(",", tokens) + "]");
    }

    private static double[] parse(String... tokens) throws Exception {
        return OllamaLogprobs.verdictProbabilities(array(tokens));
    }

    @Test
    void readsTheProbabilityOfEachVerdictAtTheVerdictToken() throws Exception {
        double[] p = parse(
            tok("{\""), tok("llm"), tok("_verdict"), tok("\":"), tok(" \""),
            tok("TP", "TP:" + Math.log(0.6), "FP:" + Math.log(0.3), "RE:" + Math.log(0.1)),
            tok("\","), tok(" \""), tok("llm"), tok("_confidence"));
        assertArrayEquals(new double[] {0.6, 0.3, 0.1}, p, 1e-9);
    }

    @Test
    void sumsAlternativesOfTheSameVerdictAndNormalises() throws Exception {
        // "R", "RE" and " REVIEW" are all REVIEW; the three masses 0.45 + 0.30 + 0.10 over a total of 0.9
        double[] p = parse(
            tok("{\n \"llm_verdict\": \""),    // the opening quote is part of the previous token
            tok("RE", "RE:" + Math.log(0.45), "R:" + Math.log(0.30), "TP:" + Math.log(0.05),
                "FP:" + Math.log(0.05), "\" REVIEW:" + Math.log(0.10), "Sure:" + Math.log(0.05)),
            tok("VIEW"), tok("\","));
        assertEquals(0.85 / 0.95 * 0.95 / 0.95, p[2], 1e-9);   // 0.85 of 0.95 = REVIEW share
        double sum = 0;
        for (double x : p) sum += x;
        assertEquals(1.0, sum, 1e-12);
        assertEquals(0.05 / 0.95, p[0], 1e-9);
        assertEquals(0.05 / 0.95, p[1], 1e-9);
    }

    @Test
    void handlesLowercaseAndQuotedCandidates() throws Exception {
        double[] p = parse(
            tok("{\"llm_verdict\":\""),
            tok("fp", "fp:" + Math.log(0.7), "\"TP:" + Math.log(0.2), " tp:" + Math.log(0.1)));
        assertArrayEquals(new double[] {0.3, 0.7, 0.0}, p, 1e-9);
    }

    @Test
    void returnsNullWhenTheVerdictCannotBeLocatedOrIsNotTheChoice() throws Exception {
        assertNull(OllamaLogprobs.verdictProbabilities(null));
        assertNull(OllamaLogprobs.verdictProbabilities(MAPPER.readTree("[]")));
        assertNull(OllamaLogprobs.verdictProbabilities(MAPPER.readTree("{}")));
        assertNull(parse(tok("Sure"), tok(", here")), "no llm_verdict key in the output");
        // the model was choosing among unrelated words here: under half the mass maps to a verdict
        assertNull(parse(tok("{\"llm_verdict\":\""),
            tok("Maybe", "Maybe:" + Math.log(0.8), "TP:" + Math.log(0.1), "FP:" + Math.log(0.1))));
        // key present but the verdict token is missing (truncated output)
        assertNull(parse(tok("{\"llm_verdict\":\"")));
    }

    @Test
    void ignoresTokensBeforeTheVerdictKey() throws Exception {
        double[] p = parse(
            tok("Here is", "TP:" + Math.log(0.99)),   // a decoy: probabilities of an earlier token
            tok(" the JSON: {\"llm_verdict\": \""),
            tok("FP", "FP:" + Math.log(0.9), "TP:" + Math.log(0.1)));
        assertArrayEquals(new double[] {0.1, 0.9, 0.0}, p, 1e-9);
    }
}
