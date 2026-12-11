package com.vulntriage.domain;

import com.vulntriage.domain.enums.Verdict;
import java.time.LocalDateTime;

/**
 * Records the output of one LLM triage call on a specific finding.
 *
 * Note on confidence: the value (0-100) is self-reported by the model and is
 * NOT a calibrated probability. It is stored for ranking purposes only.
 */
public class LlmResult {

    private long          id;
    private long          findingId;
    private long          evaluationRunId;
    private Verdict       llmVerdict;
    private int           confidence;     // 0-100, self-reported, not calibrated
    private String        reasoning;
    private String        remediation;
    private String        modelUsed;      // e.g. "qwen3:8b"
    private String        promptVersion;  // e.g. "v1.0" — track prompt changes
    private LocalDateTime createdAt;
    private double[]      verdictProbs;   // model's own P(TP), P(FP), P(REVIEW) from token log-probs; may be null

    public LlmResult() {}

    /** The model's probability per verdict ({@code Verdict.ordinal()} order), or null if not recorded. */
    public double[] getVerdictProbs()               { return verdictProbs; }
    public void     setVerdictProbs(double[] probs) { this.verdictProbs = probs; }

    /** Stored form: {@code "0.912000,0.080000,0.008000"} (TP, FP, REVIEW), locale independent. */
    public static String encodeProbs(double[] probs) {
        if (probs == null || probs.length != Verdict.values().length) return null;
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < probs.length; i++) {
            if (Double.isNaN(probs[i]) || probs[i] < 0) return null;
            if (i > 0) sb.append(',');
            sb.append(String.format(java.util.Locale.ROOT, "%.6f", probs[i]));
        }
        return sb.toString();
    }

    /** Inverse of {@link #encodeProbs}; null for missing or malformed text. */
    public static double[] decodeProbs(String text) {
        if (text == null || text.isBlank()) return null;
        String[] parts = text.split(",");
        if (parts.length != Verdict.values().length) return null;
        double[] out = new double[parts.length];
        try {
            for (int i = 0; i < parts.length; i++) {
                out[i] = Double.parseDouble(parts[i].trim());
                if (Double.isNaN(out[i]) || out[i] < 0) return null;
            }
        } catch (NumberFormatException e) {
            return null;
        }
        return out;
    }

    // ── Getters & Setters ──────────────────────────────────────────────────

    public long getId()                              { return id; }
    public void setId(long id)                       { this.id = id; }

    public long getFindingId()                       { return findingId; }
    public void setFindingId(long findingId)         { this.findingId = findingId; }

    public long getEvaluationRunId()                 { return evaluationRunId; }
    public void setEvaluationRunId(long id)          { this.evaluationRunId = id; }

    public Verdict getLlmVerdict()                   { return llmVerdict; }
    public void setLlmVerdict(Verdict v)             { this.llmVerdict = v; }

    public int getConfidence()                       { return confidence; }
    public void setConfidence(int confidence)        { this.confidence = confidence; }

    public String getReasoning()                     { return reasoning; }
    public void setReasoning(String reasoning)       { this.reasoning = reasoning; }

    public String getRemediation()                   { return remediation; }
    public void setRemediation(String remediation)   { this.remediation = remediation; }

    public String getModelUsed()                     { return modelUsed; }
    public void setModelUsed(String modelUsed)       { this.modelUsed = modelUsed; }

    public String getPromptVersion()                 { return promptVersion; }
    public void setPromptVersion(String v)           { this.promptVersion = v; }

    public LocalDateTime getCreatedAt()                    { return createdAt; }
    public void setCreatedAt(LocalDateTime createdAt)      { this.createdAt = createdAt; }
}
