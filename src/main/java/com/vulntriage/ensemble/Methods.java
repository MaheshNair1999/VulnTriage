package com.vulntriage.ensemble;

import com.vulntriage.domain.enums.Verdict;

import java.util.ArrayList;
import java.util.List;

/** The baseline, single-model and ensemble methods compared in the report. */
public final class Methods {

    private Methods() {}

    static final int K = Prediction.K;
    private static final Verdict[] V = Verdict.values();

    /** Every method for the given voters: baseline, one per voter, then the ensembles. */
    public static List<MethodSpec> all(List<Voter> voters) {
        List<MethodSpec> specs = new ArrayList<>();
        specs.add(new MethodSpec("Always FP (baseline)", MethodSpec.Kind.BASELINE,
            "Answers FP for everything. Shows what accuracy is worth on data that is mostly false positives.",
            AlwaysFp::new));
        for (int i = 0; i < voters.size(); i++) {
            final int idx = i;
            specs.add(new MethodSpec(voters.get(i).id(), MethodSpec.Kind.SINGLE,
                "This model on its own.", () -> new SingleVoter(idx)));
        }
        specs.add(new MethodSpec("Majority vote", MethodSpec.Kind.ENSEMBLE,
            "Each model has one vote; the most common verdict wins. A tie means the models disagree, so REVIEW.",
            MajorityVote::new));
        specs.add(new MethodSpec("Weighted vote", MethodSpec.Kind.ENSEMBLE,
            "Each model's vote counts log((K-1)·b/(1-b)), where b is its balanced accuracy on the training "
                + "findings and K the number of classes. Models no better than chance get weight 0.",
            WeightedVote::new));
        specs.add(new MethodSpec("Bayes vote", MethodSpec.Kind.ENSEMBLE,
            "Learns each model's confusion matrix (how often it says TP/FP/REVIEW for each true class) and "
                + "combines the votes with Bayes' rule. Also known as supervised Dawid-Skene / naive Bayes.",
            BayesVote::new));
        specs.add(new MethodSpec("Stacking (logistic regression)", MethodSpec.Kind.ENSEMBLE,
            "A class-balanced multinomial logistic regression learns how to weigh every model's TP/FP/REVIEW "
                + "vote. The learned coefficients are the weights.",
            StackingVote::new));
        return specs;
    }

    // ── Baseline and single model ─────────────────────────────────────────

    static final class AlwaysFp implements EnsembleMethod {
        @Override public void fit(List<EnsembleSample> train) {}
        @Override public Prediction predict(EnsembleSample s) { return Prediction.oneHot(Verdict.FP); }
    }

    static final class SingleVoter implements EnsembleMethod {
        private final int index;
        SingleVoter(int index) { this.index = index; }
        @Override public void fit(List<EnsembleSample> train) {}
        @Override public Prediction predict(EnsembleSample s) { return Prediction.oneHot(s.vote(index)); }
    }

    // ── Majority vote ─────────────────────────────────────────────────────

    static final class MajorityVote implements EnsembleMethod {
        @Override public void fit(List<EnsembleSample> train) {}
        @Override public Prediction predict(EnsembleSample s) {
            double[] counts = new double[K];
            for (Verdict v : s.votes()) counts[v.ordinal()]++;
            return Prediction.fromScores(counts);
        }
    }

    // ── Weighted vote ─────────────────────────────────────────────────────

    /**
     * Weighted majority vote with the classic log-odds reliability weight
     * w = ln((K-1)·b/(1-b)) (Nitzan &amp; Paroush; Ben-Yashar &amp; Nitzan for K classes), using
     * balanced accuracy b so a model that answers FP for everything is not rewarded for the
     * class imbalance. If every model is at or below chance, all weights are 0 and the method
     * falls back to equal weights (plain majority vote).
     */
    static final class WeightedVote implements EnsembleMethod {
        private double[] weights;
        private boolean fellBack;

        @Override public void fit(List<EnsembleSample> train) {
            int m = train.isEmpty() ? 0 : train.get(0).votes().length;
            weights = new double[m];
            int presentClasses = presentClasses(train);
            for (int j = 0; j < m; j++) {
                double b = balancedAccuracy(train, j);
                double kMinus1 = Math.max(1, presentClasses - 1);
                double clipped = Math.min(1 - 1e-3, Math.max(1e-3, b));
                weights[j] = Math.max(0.0, Math.log(kMinus1 * clipped / (1 - clipped)));
            }
            double sum = 0;
            for (double w : weights) sum += w;
            fellBack = sum <= 0;
            if (fellBack) java.util.Arrays.fill(weights, 1.0);
        }

        @Override public Prediction predict(EnsembleSample s) {
            double[] score = new double[K];
            for (int j = 0; j < weights.length; j++) score[s.vote(j).ordinal()] += weights[j];
            return Prediction.fromScores(score);
        }

        double[] weights() { return weights.clone(); }
        boolean fellBack() { return fellBack; }
    }

    // ── Bayes vote (supervised Dawid–Skene / naive Bayes) ─────────────────

    static final class BayesVote implements EnsembleMethod {
        private double[] logPrior;          // [class]
        private double[][][] logConfusion;  // [voter][true class][vote]

        @Override public void fit(List<EnsembleSample> train) {
            int m = train.isEmpty() ? 0 : train.get(0).votes().length;
            double[] classCount = new double[K];
            double[][][] counts = new double[m][K][K];
            for (EnsembleSample s : train) {
                int t = s.truth().ordinal();
                classCount[t]++;
                for (int j = 0; j < m; j++) counts[j][t][s.vote(j).ordinal()]++;
            }
            logPrior = new double[K];
            for (int c = 0; c < K; c++) logPrior[c] = Math.log((classCount[c] + 1) / (train.size() + K));
            logConfusion = new double[m][K][K];
            for (int j = 0; j < m; j++)
                for (int c = 0; c < K; c++)
                    for (int v = 0; v < K; v++)
                        logConfusion[j][c][v] = Math.log((counts[j][c][v] + 1) / (classCount[c] + K));
        }

        @Override public Prediction predict(EnsembleSample s) {
            double[] log = logPrior.clone();
            for (int j = 0; j < logConfusion.length; j++)
                for (int c = 0; c < K; c++) log[c] += logConfusion[j][c][s.vote(j).ordinal()];
            return Prediction.fromScores(softmax(log));
        }
    }

    // ── Stacking: class-balanced multinomial logistic regression ──────────

    static final class StackingVote implements EnsembleMethod {
        static final int ITERATIONS = 3000;
        static final double LEARNING_RATE = 0.5;
        static final double L2 = 0.01;

        private double[][] w;   // [class][feature]; feature 0 = bias, then voter j, vote v → 1 + j*K + v

        @Override public void fit(List<EnsembleSample> train) {
            int m = train.isEmpty() ? 0 : train.get(0).votes().length;
            int d = 1 + m * K;
            w = new double[K][d];
            if (train.isEmpty()) return;

            // Balanced class weights over the classes present in training
            double[] classCount = new double[K];
            for (EnsembleSample s : train) classCount[s.truth().ordinal()]++;
            int present = 0;
            for (double c : classCount) if (c > 0) present++;
            double[] classWeight = new double[K];
            for (int c = 0; c < K; c++)
                classWeight[c] = classCount[c] > 0 ? train.size() / (present * classCount[c]) : 0;
            double totalWeight = 0;
            for (EnsembleSample s : train) totalWeight += classWeight[s.truth().ordinal()];

            int[][] active = new int[train.size()][];
            for (int i = 0; i < train.size(); i++) active[i] = features(train.get(i));

            double[][] grad = new double[K][d];
            double[] logits = new double[K];
            for (int it = 0; it < ITERATIONS; it++) {
                for (double[] g : grad) java.util.Arrays.fill(g, 0);
                for (int i = 0; i < train.size(); i++) {
                    int y = train.get(i).truth().ordinal();
                    double sw = classWeight[y];
                    for (int c = 0; c < K; c++) {
                        double z = 0;
                        for (int f : active[i]) z += w[c][f];
                        logits[c] = z;
                    }
                    double[] p = softmax(logits);
                    for (int c = 0; c < K; c++) {
                        double g = sw * (p[c] - (c == y ? 1 : 0));
                        for (int f : active[i]) grad[c][f] += g;
                    }
                }
                for (int c = 0; c < K; c++) {
                    for (int f = 0; f < d; f++) {
                        double g = grad[c][f] / totalWeight + (f == 0 ? 0 : L2 * w[c][f]);
                        w[c][f] -= LEARNING_RATE * g;
                    }
                }
            }
        }

        @Override public Prediction predict(EnsembleSample s) {
            int[] act = features(s);
            double[] logits = new double[K];
            for (int c = 0; c < K; c++) {
                double z = 0;
                for (int f : act) z += w[c][f];
                logits[c] = z;
            }
            return Prediction.fromScores(softmax(logits));
        }

        private static int[] features(EnsembleSample s) {
            int m = s.votes().length;
            int[] act = new int[m + 1];
            act[0] = 0;
            for (int j = 0; j < m; j++) act[j + 1] = 1 + j * K + s.vote(j).ordinal();
            return act;
        }
    }

    // ── Shared helpers ────────────────────────────────────────────────────

    static double[] softmax(double[] z) {
        double max = Double.NEGATIVE_INFINITY;
        for (double v : z) max = Math.max(max, v);
        double[] p = new double[z.length];
        double sum = 0;
        for (int i = 0; i < z.length; i++) { p[i] = Math.exp(z[i] - max); sum += p[i]; }
        for (int i = 0; i < z.length; i++) p[i] /= sum;
        return p;
    }

    static int presentClasses(List<EnsembleSample> samples) {
        boolean[] seen = new boolean[K];
        for (EnsembleSample s : samples) seen[s.truth().ordinal()] = true;
        int n = 0;
        for (boolean b : seen) if (b) n++;
        return n;
    }

    /** Mean recall over the true classes present in {@code samples}, for voter {@code j}. */
    static double balancedAccuracy(List<EnsembleSample> samples, int j) {
        double[] total = new double[K], correct = new double[K];
        for (EnsembleSample s : samples) {
            int t = s.truth().ordinal();
            total[t]++;
            if (s.vote(j) == s.truth()) correct[t]++;
        }
        double sum = 0;
        int present = 0;
        for (int c = 0; c < K; c++) if (total[c] > 0) { sum += correct[c] / total[c]; present++; }
        return present == 0 ? 0 : sum / present;
    }

    static Verdict verdict(int ordinal) { return V[ordinal]; }
}
