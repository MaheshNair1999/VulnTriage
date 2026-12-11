package com.vulntriage.triage.ollama;

import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

/** Request options that make Ollama triage reproducible and stop prompts being cut off. */
class OllamaClientTest {

    private final OllamaClient client = new OllamaClient("http://localhost:11434", "qwen3:8b");

    @Test
    void requestBody_contextWindowFitsContextEnrichedPrompts() {
        ObjectNode body = client.buildRequestBody("hello");
        assertTrue(body.path("options").path("num_ctx").asInt() >= 8192,
            "2048 truncated about a third of v2.0 prompts");
    }

    @Test
    void requestBody_isDeterministic() {
        ObjectNode opts = (ObjectNode) client.buildRequestBody("hello").path("options");
        assertEquals(0.0, opts.path("temperature").asDouble());
        assertTrue(opts.has("seed"));
    }

    @Test
    void requestBody_keepsModelLoadedAndDoesNotStream() {
        ObjectNode body = client.buildRequestBody("hello");
        assertNotEquals("0", body.path("keep_alive").asText());
        assertFalse(body.path("stream").asBoolean());
        assertEquals("qwen3:8b", body.path("model").asText());
        assertEquals("hello", body.path("prompt").asText());
    }

    @Test
    void requestBody_asksForTokenProbabilitiesUnlessDisabled() {
        ObjectNode on = client.buildRequestBody("hello", true);
        assertTrue(on.path("logprobs").asBoolean());
        assertTrue(on.path("top_logprobs").asInt() >= 3, "TP, FP and REVIEW candidates must fit");
        ObjectNode off = client.buildRequestBody("hello", false);
        assertFalse(off.has("logprobs"));
        assertFalse(off.has("top_logprobs"));
    }

    @Test
    void takeVerdictProbs_isEmptyWithoutACall() {
        assertNull(client.takeVerdictProbs());
    }

    @Test
    void estimateTokens_roughlyCharsOverThreePointFive() {
        assertEquals(0, OllamaClient.estimateTokens(null));
        assertEquals(1000, OllamaClient.estimateTokens("x".repeat(3500)));
    }
}
