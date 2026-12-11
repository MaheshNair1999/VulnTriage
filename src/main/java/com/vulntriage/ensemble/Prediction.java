package com.vulntriage.ensemble;

import com.vulntriage.domain.enums.Verdict;

/**
 * A method's output for one finding: the decided verdict and a score per class
 * (indexed by {@link Verdict#ordinal()}, non-negative, summing to 1).
 */
public record Prediction(Verdict verdict, double[] scores) {

    public static final int K = Verdict.values().length;
    private static final double TIE_EPS = 1e-9;

    public double score(Verdict v) {
        return scores[v.ordinal()];
    }

    /** How strongly the method believes the finding is a false positive (0..1). */
    public double fpScore() {
        return score(Verdict.FP);
    }

    public static Prediction oneHot(Verdict v) {
        double[] s = new double[K];
        s[v.ordinal()] = 1.0;
        return new Prediction(v, s);
    }

    /**
     * Normalises {@code raw} (non-negative) and decides by highest score. A tie for the top
     * score means the voters do not agree, so the decision is REVIEW (send to a human).
     * All-zero input gives uniform scores and REVIEW.
     */
    public static Prediction fromScores(double[] raw) {
        double total = 0;
        for (double r : raw) total += r;
        double[] s = new double[K];
        if (total <= 0) {
            java.util.Arrays.fill(s, 1.0 / K);
            return new Prediction(Verdict.REVIEW, s);
        }
        for (int k = 0; k < K; k++) s[k] = raw[k] / total;
        return new Prediction(argmaxOrReview(s), s);
    }

    static Verdict argmaxOrReview(double[] s) {
        int best = 0;
        for (int k = 1; k < K; k++) if (s[k] > s[best]) best = k;
        int atMax = 0;
        for (int k = 0; k < K; k++) if (Math.abs(s[k] - s[best]) <= TIE_EPS) atMax++;
        return atMax > 1 ? Verdict.REVIEW : Verdict.values()[best];
    }
}
