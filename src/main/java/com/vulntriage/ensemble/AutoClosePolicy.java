package com.vulntriage.ensemble;

import com.vulntriage.domain.enums.Verdict;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/**
 * "Safe auto-close" by conformal calibration: dismiss a finding as a false positive without a
 * human only when the method's FP score for it is higher than the FP score it gave to almost every
 * known real TP.
 *
 * <p>Split-conformal rule: with {@code n} calibration TPs and a target {@code alpha}, the cut-off is
 * the {@code ceil((n+1)(1-alpha))}-th smallest TP FP-score. If a new real TP is exchangeable with
 * the calibration TPs (it looks like the ones already reviewed), the chance its FP score lands above
 * the cut-off, i.e. that it would be auto-closed, is at most {@code alpha}. The calibration scores
 * must be <i>out-of-sample</i> (see {@link CrossValidation}), otherwise a method that has memorised
 * its training TPs looks safer than it is.
 *
 * <p>The guarantee cannot be better than {@code 1/(n+1)}: with few known TPs it is not possible to
 * promise a small risk, and then nothing is closed. That is deliberate.
 */
public final class AutoClosePolicy {

    private AutoClosePolicy() {}

    /**
     * @param calibrationTpFpScores out-of-sample FP scores the method gave to known TPs
     * @param alpha                 target maximum chance of closing a real TP, in [0, 1]
     * @return close a finding when its FP score is strictly greater than this value; +infinity
     *         (close nothing) when the guarantee cannot be met, -infinity when alpha is 1
     */
    public static double cutoff(List<Double> calibrationTpFpScores, double alpha) {
        int n = calibrationTpFpScores.size();
        if (n == 0) return Double.POSITIVE_INFINITY;
        if (alpha >= 1.0) return Double.NEGATIVE_INFINITY;
        int k = (int) Math.ceil((n + 1) * (1.0 - Math.max(0.0, alpha)) - 1e-9);
        if (k > n) return Double.POSITIVE_INFINITY;
        List<Double> sorted = new ArrayList<>(calibrationTpFpScores);
        Collections.sort(sorted);
        return sorted.get(Math.max(1, k) - 1);
    }

    /** Smallest alpha the rule can promise with {@code n} calibration TPs. */
    public static double minimumAlpha(int n) {
        return n <= 0 ? 1.0 : 1.0 / (n + 1);
    }

    /** Close only findings the method also classifies as FP. */
    public static boolean shouldClose(Prediction p, double cutoff) {
        return p.verdict() == Verdict.FP && p.fpScore() > cutoff;
    }
}
