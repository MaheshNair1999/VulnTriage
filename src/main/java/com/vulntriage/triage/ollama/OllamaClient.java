package com.vulntriage.triage.ollama;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.vulntriage.triage.api.TriageException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;

/**
 * Thin HTTP client for the Ollama REST API.
 *
 * Ollama exposes a local server (default: http://localhost:11434).
 * We call the /api/generate endpoint with a prompt and get a response.
 *
 * Kept separate from OllamaTriageStrategy so it can be tested independently
 * and swapped with a mock in tests.
 *
 * Ollama API reference: https://github.com/ollama/ollama/blob/main/docs/api.md
 */
public class OllamaClient {

    private static final Logger log = LoggerFactory.getLogger(OllamaClient.class);

    /** Context window in tokens. Override with -Dvulntriage.ollama.numCtx=16384 on larger GPUs. */
    static final int    NUM_CTX                = Integer.getInteger("vulntriage.ollama.numCtx", 8192);
    /** Tokens kept free for the model's JSON answer when checking prompt size. */
    static final int    RESPONSE_TOKEN_RESERVE = 512;
    static final int    SEED                   = 42;
    static final String KEEP_ALIVE             = "5m";
    /**
     * Ask Ollama for token log-probabilities so the real probability of each verdict can be stored
     * (used by the ensemble's soft voting). Turn off with -Dvulntriage.ollama.logprobs=false.
     */
    static final boolean LOGPROBS              = Boolean.parseBoolean(
        System.getProperty("vulntriage.ollama.logprobs", "true"));
    /** Alternatives requested per token; the verdict token needs the TP / FP / REVIEW candidates. */
    static final int    TOP_LOGPROBS           = 10;

    private final String     baseUrl;
    private final String     model;
    private final HttpClient http;
    private final ObjectMapper mapper;

    /** Verdict probabilities of the last generate() call on this thread (see takeVerdictProbs). */
    private final ThreadLocal<double[]> lastVerdictProbs = new ThreadLocal<>();
    /** Set once a server rejects logprobs, so later calls skip them instead of failing twice. */
    private volatile boolean logprobsUnsupported = false;

    public OllamaClient(String baseUrl, String model) {
        this.baseUrl = baseUrl;
        this.model   = model;
        this.mapper  = new ObjectMapper();
        this.http    = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(10))
            .build();
    }

    /**
     * Send a prompt to Ollama and return the raw response text.
     *
     * @param prompt the full prompt string
     * @param timeoutSeconds max time to wait for response
     * @return the model's response text
     * @throws TriageException if the HTTP call fails or times out
     */
    public String generate(String prompt, int timeoutSeconds) {
        try {
            int estTokens = estimateTokens(prompt);
            if (estTokens > NUM_CTX - RESPONSE_TOKEN_RESERVE) {
                log.warn("Prompt for model {} is ~{} tokens; context window is {}. Ollama will drop part "
                    + "of the prompt. Raise -Dvulntriage.ollama.numCtx if VRAM allows.",
                    model, estTokens, NUM_CTX);
            }

            lastVerdictProbs.remove();
            boolean withLogprobs = LOGPROBS && !logprobsUnsupported;

            log.debug("Sending prompt to Ollama (model={}), length={} chars",
                model, prompt.length());

            HttpResponse<String> response = send(prompt, withLogprobs, timeoutSeconds);

            if (withLogprobs && response.statusCode() != 200
                    && (response.statusCode() == 400 || response.body().toLowerCase().contains("logprob"))) {
                // Older servers or models may refuse logprobs: remember it and retry without them,
                // so triage itself never depends on this optional extra.
                log.warn("Ollama rejected logprobs for model {} (HTTP {}); continuing without token "
                    + "probabilities: {}", model, response.statusCode(), response.body());
                logprobsUnsupported = true;
                response = send(prompt, false, timeoutSeconds);
            }

            if (response.statusCode() != 200) {
                throw new TriageException(
                    "Ollama returned HTTP " + response.statusCode()
                    + ": " + response.body());
            }

            // Ollama wraps the response in { "response": "...", "done": true, ... }
            JsonNode root = mapper.readTree(response.body());
            String text = root.path("response").asText("");
            try {
                lastVerdictProbs.set(OllamaLogprobs.verdictProbabilities(root.path("logprobs")));
            } catch (RuntimeException e) {
                log.debug("Could not read token probabilities: {}", e.getMessage());
            }

            if (text.isBlank()) {
                throw new TriageException(
                    "Ollama returned an empty response for model " + model);
            }

            log.debug("Ollama response received: {} chars", text.length());
            return text;

        } catch (TriageException e) {
            throw e;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new TriageException("Triage interrupted", e);
        } catch (java.net.http.HttpTimeoutException e) {
            throw new TriageException(
                "Ollama request timed out after " + timeoutSeconds + "s. "
                + "Try increasing the timeout or using a smaller model.", e);
        } catch (Exception e) {
            throw new TriageException(
                "Failed to communicate with Ollama at " + baseUrl + ": " + e.getMessage(), e);
        }
    }

    private HttpResponse<String> send(String prompt, boolean withLogprobs, int timeoutSeconds)
            throws java.io.IOException, InterruptedException {
        String requestBody = mapper.writeValueAsString(buildRequestBody(prompt, withLogprobs));
        HttpRequest request = HttpRequest.newBuilder()
            .uri(URI.create(baseUrl + "/api/generate"))
            .header("Content-Type", "application/json")
            .POST(HttpRequest.BodyPublishers.ofString(requestBody))
            .timeout(Duration.ofSeconds(timeoutSeconds))
            .build();
        return http.send(request, HttpResponse.BodyHandlers.ofString());
    }

    /**
     * The model's own probability for each verdict (TP, FP, REVIEW) for the last
     * {@link #generate} call on this thread, then cleared; null if Ollama did not return usable
     * token probabilities. Kept separate from generate() so existing callers and test stubs that
     * only return text keep working.
     */
    public double[] takeVerdictProbs() {
        double[] p = lastVerdictProbs.get();
        lastVerdictProbs.remove();
        return p;
    }

    /**
     * Builds the /api/generate request body. Package-private for tests.
     *
     * <ul>
     *   <li>num_ctx — context window. Context-enriched prompts (v2.0) carry up to ~190 source
     *       lines; at the old 2048 cap about a third of them overflowed and Ollama silently
     *       dropped part of the prompt.</li>
     *   <li>temperature 0 + fixed seed — deterministic output, so runs are reproducible and
     *       differences between models are not sampling noise.</li>
     *   <li>keep_alive — keep the model loaded between findings instead of reloading it for
     *       every request (KV cache is sized once per load, so VRAM does not grow).</li>
     * </ul>
     */
    ObjectNode buildRequestBody(String prompt) {
        return buildRequestBody(prompt, LOGPROBS);
    }

    ObjectNode buildRequestBody(String prompt, boolean withLogprobs) {
        ObjectNode body = mapper.createObjectNode();
        body.put("model",      model);
        body.put("prompt",     prompt);
        body.put("stream",     false);   // get full response at once, not streamed tokens
        body.put("keep_alive", KEEP_ALIVE);
        if (withLogprobs) {
            body.put("logprobs",     true);
            body.put("top_logprobs", TOP_LOGPROBS);
        }

        ObjectNode options = mapper.createObjectNode();
        options.put("num_ctx",     NUM_CTX);
        options.put("temperature", 0);
        options.put("seed",        SEED);
        body.set("options", options);
        return body;
    }

    /** Rough token estimate (~3.5 chars per token for code-heavy prompts). */
    static int estimateTokens(String prompt) {
        return prompt == null ? 0 : (int) Math.ceil(prompt.length() / 3.5);
    }

    /**
     * Check whether Ollama is running and reachable.
     * Calls GET /api/tags (lists available models) — lightweight health check.
     */
    public boolean isReachable() {
        try {
            HttpRequest request = HttpRequest.newBuilder()
                .uri(URI.create(baseUrl + "/api/tags"))
                .GET()
                .timeout(Duration.ofSeconds(5))
                .build();

            HttpResponse<String> response = http.send(
                request, HttpResponse.BodyHandlers.ofString());

            return response.statusCode() == 200;

        } catch (Exception e) {
            log.debug("Ollama not reachable at {}: {}", baseUrl, e.getMessage());
            return false;
        }
    }

    /**
     * Check whether the configured model is available in Ollama.
     * If it's not pulled yet, isAvailable() will return false.
     */
    public boolean isModelAvailable() {
        try {
            HttpRequest request = HttpRequest.newBuilder()
                .uri(URI.create(baseUrl + "/api/tags"))
                .GET()
                .timeout(Duration.ofSeconds(5))
                .build();

            HttpResponse<String> response = http.send(
                request, HttpResponse.BodyHandlers.ofString());

            if (response.statusCode() != 200) return false;

            JsonNode root   = mapper.readTree(response.body());
            JsonNode models = root.path("models");

            if (!models.isArray()) return false;

            for (JsonNode m : models) {
                String name = m.path("name").asText("");
                // Ollama model names can be "qwen3:8b" or "qwen3:8b-instruct" etc.
                if (name.startsWith(model) || model.startsWith(name.split(":")[0])) {
                    return true;
                }
            }
            return false;

        } catch (Exception e) {
            return false;
        }
    }

    public String getBaseUrl() { return baseUrl; }
    public String getModel()   { return model; }
}
