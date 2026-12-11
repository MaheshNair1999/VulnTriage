package com.vulntriage.ensemble;

import com.vulntriage.domain.enums.Verdict;

import java.util.List;

/**
 * Three-class metrics from a confusion matrix (rows = true class, columns = predicted,
 * both indexed by {@link Verdict#ordinal()}).
 *
 * <p>Averages (balanced accuracy, macro-F1) run over the classes that occur in the ground
 * truth, so a class absent from the data does not count as a 0 score. Precision with no
 * predictions of that class is 0. MCC uses Gorodkin's multi-class generalisation.
 */
public final class ClassificationMetrics {

    private static final int K = Prediction.K;

    private final int[][] cm = new int[K][K];
    private int n;

    public static ClassificationMetrics of(List<Verdict> truth, List<Verdict> predicted) {
        if (truth.size() != predicted.size()) throw new IllegalArgumentException("size mismatch");
        ClassificationMetrics m = new ClassificationMetrics();
        for (int i = 0; i < truth.size(); i++) m.add(truth.get(i), predicted.get(i));
        return m;
    }

    void add(Verdict truth, Verdict predicted) {
        cm[truth.ordinal()][predicted.ordinal()]++;
        n++;
    }

    public int n() { return n; }

    public int count(Verdict truth, Verdict predicted) { return cm[truth.ordinal()][predicted.ordinal()]; }

    public int[][] matrix() {
        int[][] copy = new int[K][];
        for (int i = 0; i < K; i++) copy[i] = cm[i].clone();
        return copy;
    }

    public int trueCount(Verdict c) {
        int s = 0;
        for (int p = 0; p < K; p++) s += cm[c.ordinal()][p];
        return s;
    }

    public int predictedCount(Verdict c) {
        int s = 0;
        for (int t = 0; t < K; t++) s += cm[t][c.ordinal()];
        return s;
    }

    public double accuracy() {
        if (n == 0) return 0;
        int ok = 0;
        for (int k = 0; k < K; k++) ok += cm[k][k];
        return (double) ok / n;
    }

    /** Recall of class c; NaN if c never occurs in the ground truth. */
    public double recall(Verdict c) {
        int t = trueCount(c);
        return t == 0 ? Double.NaN : (double) cm[c.ordinal()][c.ordinal()] / t;
    }

    /** Precision of class c; 0 if the method never predicts c. */
    public double precision(Verdict c) {
        int p = predictedCount(c);
        return p == 0 ? 0 : (double) cm[c.ordinal()][c.ordinal()] / p;
    }

    /** F1 of class c; NaN if c never occurs in the ground truth. */
    public double f1(Verdict c) {
        double r = recall(c);
        if (Double.isNaN(r)) return Double.NaN;
        double p = precision(c);
        return p + r == 0 ? 0 : 2 * p * r / (p + r);
    }

    public double balancedAccuracy() {
        double sum = 0;
        int present = 0;
        for (Verdict c : Verdict.values()) {
            double r = recall(c);
            if (!Double.isNaN(r)) { sum += r; present++; }
        }
        return present == 0 ? 0 : sum / present;
    }

    public double macroF1() {
        double sum = 0;
        int present = 0;
        for (Verdict c : Verdict.values()) {
            double f = f1(c);
            if (!Double.isNaN(f)) { sum += f; present++; }
        }
        return present == 0 ? 0 : sum / present;
    }

    /** Matthews correlation coefficient, multi-class (Gorodkin 2004). 0 when undefined. */
    public double mcc() {
        double correct = 0, sumPT = 0, sumP2 = 0, sumT2 = 0;
        for (int k = 0; k < K; k++) {
            correct += cm[k][k];
            double t = trueCount(Verdict.values()[k]);
            double p = predictedCount(Verdict.values()[k]);
            sumPT += p * t;
            sumP2 += p * p;
            sumT2 += t * t;
        }
        double s = n;
        double denom = Math.sqrt((s * s - sumP2) * (s * s - sumT2));
        return denom == 0 ? 0 : (correct * s - sumPT) / denom;
    }
}
