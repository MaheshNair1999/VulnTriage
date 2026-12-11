package com.vulntriage.ensemble;

import com.vulntriage.domain.enums.Verdict;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Random;
import java.util.function.ToDoubleFunction;

/** Uncertainty estimates for the report. */
public final class Statistics {

    private Statistics() {}

    /** 95% percentile bootstrap interval {low, high} of a metric over resampled findings. */
    public static double[] bootstrapCi(List<Verdict> truth, List<Verdict> predicted,
                                       ToDoubleFunction<ClassificationMetrics> metric,
                                       int resamples, long seed) {
        int n = truth.size();
        if (n == 0) return new double[] {Double.NaN, Double.NaN};
        Random rnd = new Random(seed);
        double[] values = new double[resamples];
        List<Verdict> t = new ArrayList<>(n), p = new ArrayList<>(n);
        for (int b = 0; b < resamples; b++) {
            t.clear();
            p.clear();
            for (int i = 0; i < n; i++) {
                int idx = rnd.nextInt(n);
                t.add(truth.get(idx));
                p.add(predicted.get(idx));
            }
            values[b] = metric.applyAsDouble(ClassificationMetrics.of(t, p));
        }
        Arrays.sort(values);
        return new double[] {percentile(values, 0.025), percentile(values, 0.975)};
    }

    /**
     * Paired bootstrap of metric(A) - metric(B) on the same resampled findings.
     * Returns {observed difference, 2.5th percentile, 97.5th percentile}. If the interval
     * excludes 0, A and B differ beyond what resampling noise explains.
     */
    public static double[] pairedBootstrapDiff(List<Verdict> truth, List<Verdict> predA, List<Verdict> predB,
                                               ToDoubleFunction<ClassificationMetrics> metric,
                                               int resamples, long seed) {
        int n = truth.size();
        double observed = metric.applyAsDouble(ClassificationMetrics.of(truth, predA))
            - metric.applyAsDouble(ClassificationMetrics.of(truth, predB));
        if (n == 0) return new double[] {Double.NaN, Double.NaN, Double.NaN};
        Random rnd = new Random(seed);
        double[] values = new double[resamples];
        List<Verdict> t = new ArrayList<>(n), a = new ArrayList<>(n), b = new ArrayList<>(n);
        for (int r = 0; r < resamples; r++) {
            t.clear();
            a.clear();
            b.clear();
            for (int i = 0; i < n; i++) {
                int idx = rnd.nextInt(n);
                t.add(truth.get(idx));
                a.add(predA.get(idx));
                b.add(predB.get(idx));
            }
            values[r] = metric.applyAsDouble(ClassificationMetrics.of(t, a))
                - metric.applyAsDouble(ClassificationMetrics.of(t, b));
        }
        Arrays.sort(values);
        return new double[] {observed, percentile(values, 0.025), percentile(values, 0.975)};
    }

    static double percentile(double[] sorted, double q) {
        double pos = q * (sorted.length - 1);
        int lo = (int) Math.floor(pos), hi = (int) Math.ceil(pos);
        return sorted[lo] + (sorted[hi] - sorted[lo]) * (pos - lo);
    }

    /**
     * Exact two-sided McNemar test on paired correctness: is method A right on a different
     * number of findings than method B, beyond chance? Returns the p-value (1 if no discordant pairs).
     */
    public static double mcNemarExact(boolean[] aCorrect, boolean[] bCorrect) {
        int b = 0, c = 0;
        for (int i = 0; i < aCorrect.length; i++) {
            if (aCorrect[i] && !bCorrect[i]) b++;
            else if (!aCorrect[i] && bCorrect[i]) c++;
        }
        int n = b + c;
        if (n == 0) return 1.0;
        int k = Math.min(b, c);
        // P(X <= k), X ~ Binomial(n, 0.5), summed in log space to avoid underflow
        double logHalfPowN = n * Math.log(0.5);
        double logC = 0;
        double tail = 0;
        for (int i = 0; i <= k; i++) {
            if (i > 0) logC += Math.log(n - i + 1) - Math.log(i);
            tail += Math.exp(logC + logHalfPowN);
        }
        return Math.min(1.0, 2 * tail);
    }
}
