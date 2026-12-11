package com.vulntriage.ensemble;

import com.vulntriage.domain.enums.Verdict;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/**
 * "Safe auto-close": dismiss a finding as a false positive without a human only when the
 * method is more confident it is FP than it ever was for a real TP in the training findings.
 *
 * <p>The cut-off is learned on the training fold and applied to the held-out fold, so the
 * reported numbers are what you would get on findings the method has not seen. With
 * {@code maxTpLoss = 0} the cut-off is the highest FP score any training TP received.
 * If the training fold has no TP at all, nothing is closed (safety cannot be checked).
 */
public final class AutoClosePolicy {

    private AutoClosePolicy() {}

    /**
     * @param trainTpFpScores FP scores the fitted method gave to the training TPs
     * @param maxTpLoss       fraction of training TPs allowed above the cut-off (0 = none)
     * @return close a finding when its FP score is strictly greater than this value
     */
    public static double cutoff(List<Double> trainTpFpScores, double maxTpLoss) {
        if (trainTpFpScores.isEmpty()) return Double.POSITIVE_INFINITY;
        List<Double> sorted = new ArrayList<>(trainTpFpScores);
        sorted.sort(Collections.reverseOrder());
        int allowed = (int) Math.floor(maxTpLoss * sorted.size() + 1e-9);
        if (allowed >= sorted.size()) return Double.NEGATIVE_INFINITY;
        return sorted.get(allowed);
    }

    /** Close only findings the method also classifies as FP. */
    public static boolean shouldClose(Prediction p, double cutoff) {
        return p.verdict() == Verdict.FP && p.fpScore() > cutoff;
    }
}
