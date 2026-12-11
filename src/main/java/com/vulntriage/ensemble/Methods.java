package com.vulntriage.ensemble;

import com.vulntriage.domain.enums.Verdict;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

/**
 * The baseline, single-model and ensemble methods compared in the report.
 *
 * <p>The ensembles are two learned combiners chosen for how LLM voters actually behave:
 * <ul>
 *   <li><b>Correlation-aware vote</b> (hard verdicts): models from the same family make the same
 *       mistakes, so counting them as independent voters double-counts. It learns the votes'
 *       covariance from your labelled findings and discounts models that echo each other.</li>
 *   <li><b>Calibrated soft vote</b> (real token probabilities): combines how sure each model
 *       really was, after learning how far to trust each model's probabilities.</li>
 * </ul>
 */
public final class Methods {

    private Methods() {}

    static final int K = Prediction.K;
    private static final Verdict[] V = Verdict.values();

    public static final String CORRELATION_AWARE = "Correlation-aware vote";
    public static final String SOFT_VOTE = "Calibrated soft vote";

    /** Every method for the given voters without soft voting (no token probabilities available). */
    public static List<MethodSpec> all(List<Voter> voters) {
        return all(voters, false);
    }

    /**
     * Baseline, one per voter, then the ensembles.
     *
     * @param softAvailable true when every finding has every voter's token probabilities
     */
    public static List<MethodSpec> all(List<Voter> voters, boolean softAvailable) {
        List<MethodSpec> specs = new ArrayList<>();
        specs.add(new MethodSpec("Always FP (baseline)", MethodSpec.Kind.BASELINE,
            "Answers FP for everything. Shows what accuracy is worth on data that is mostly false positives.",
            AlwaysFp::new));
        for (int i = 0; i < voters.size(); i++) {
            final int idx = i;
            specs.add(new MethodSpec(voters.get(i).id(), MethodSpec.Kind.SINGLE,
                "This model on its own.", () -> new SingleVoter(idx)));
        }
        specs.add(new MethodSpec(CORRELATION_AWARE, MethodSpec.Kind.ENSEMBLE,
            "Hard verdicts, with the dependence between models modelled. It learns each verdict's class means "
                + "and the covariance of all models' votes (shrunk towards a diagonal so it stays stable on "
                + "small data) and scores a finding with the resulting linear discriminant. Models that "
                + "repeat each other's mistakes are discounted instead of counted twice. Classes are "
                + "weighted equally so the rare TP class is not drowned out.",
            CorrelationAwareVote::new));
        if (softAvailable) {
            specs.add(new MethodSpec(SOFT_VOTE, MethodSpec.Kind.ENSEMBLE,
                "Soft voting on the models' real token probabilities for TP / FP / REVIEW. It learns how much "
                    + "to trust each model (a weight on its log-probabilities, which also corrects over- "
                    + "or under-confidence) plus a bias per verdict, and combines them as a weighted "
                    + "geometric mean of the models' probabilities.",
                SoftVote::new, true));
        }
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

    // ── Correlation-aware vote (shrinkage linear discriminant on the votes) ──

    /**
     * Each finding becomes a vector x of one-hot votes (K entries per voter). Class c has mean
     * mu_c and all classes share one within-class covariance Sigma, so the score is
     * {@code delta_c(x) = x'Sigma^-1 mu_c - mu_c'Sigma^-1 mu_c / 2 + ln pi_c}. Sigma^-1 is what makes it
     * correlation-aware: two models that always agree add little beyond one of them, while a
     * model that disagrees with the others exactly when they are wrong gets real weight.
     *
     * <p>Sigma is shrunk towards a scaled identity (lambda = max(0.1, d/(d+n))), which keeps the
     * estimate invertible and stable with few labels. The priors pi_c are equal over the classes
     * present in training, because the rare TP class is the one that matters; empirical priors
     * would simply answer FP for nearly everything.
     */
    static final class CorrelationAwareVote implements EnsembleMethod {
        private boolean[] present;
        private double[][] weights;     // [class][feature] = Sigma^-1 mu_c
        private double[] bias;          // [class]

        @Override public void fit(List<EnsembleSample> train) {
            int m = train.isEmpty() ? 0 : train.get(0).votes().length;
            int d = m * K;
            present = new boolean[K];
            double[] count = new double[K];
            double[][] mean = new double[K][d];
            for (EnsembleSample s : train) {
                int c = s.truth().ordinal();
                count[c]++;
                for (int j = 0; j < m; j++) mean[c][j * K + s.vote(j).ordinal()]++;
            }
            int classes = 0;
            for (int c = 0; c < K; c++) {
                present[c] = count[c] > 0;
                if (present[c]) { classes++; for (int f = 0; f < d; f++) mean[c][f] /= count[c]; }
            }

            // Pooled within-class covariance
            double[][] cov = new double[d][d];
            for (EnsembleSample s : train) {
                int c = s.truth().ordinal();
                double[] x = oneHot(s, m);
                for (int a = 0; a < d; a++) {
                    double da = x[a] - mean[c][a];
                    if (da == 0) continue;
                    for (int b = 0; b < d; b++) cov[a][b] += da * (x[b] - mean[c][b]);
                }
            }
            double dof = Math.max(1, train.size() - classes);
            double trace = 0;
            for (int a = 0; a < d; a++) {
                for (int b = 0; b < d; b++) cov[a][b] /= dof;
                trace += cov[a][a];
            }
            double lambda = Math.max(0.1, d / (double) (d + Math.max(1, train.size())));
            double target = Math.max(trace / Math.max(1, d), 1e-6);
            for (int a = 0; a < d; a++)
                for (int b = 0; b < d; b++)
                    cov[a][b] = (1 - lambda) * cov[a][b] + (a == b ? lambda * target : 0);

            weights = new double[K][];
            bias = new double[K];
            for (int c = 0; c < K; c++) {
                if (!present[c]) continue;
                weights[c] = solveSpd(cov, mean[c]);
                double dot = 0;
                for (int f = 0; f < d; f++) dot += weights[c][f] * mean[c][f];
                bias[c] = -0.5 * dot + Math.log(1.0 / classes);
            }
        }

        @Override public Prediction predict(EnsembleSample s) {
            int m = s.votes().length;
            double[] x = oneHot(s, m);
            double[] z = new double[K];
            for (int c = 0; c < K; c++) {
                if (!present[c]) { z[c] = Double.NEGATIVE_INFINITY; continue; }
                double v = bias[c];
                for (int f = 0; f < x.length; f++) if (x[f] != 0) v += weights[c][f];
                z[c] = v;
            }
            return Prediction.fromScores(softmax(z));
        }

        private static double[] oneHot(EnsembleSample s, int m) {
            double[] x = new double[m * K];
            for (int j = 0; j < m; j++) x[j * K + s.vote(j).ordinal()] = 1;
            return x;
        }
    }

    // ── Calibrated soft vote (learned log-linear pool of token probabilities) ──

    /**
     * Log-linear opinion pool: {@code z_c = b_c + sum_j a_j ln p_jc}, scores {@code softmax(z)}. With all
     * a_j = 1/m it is the plain geometric mean of the models' probabilities. The weights a_j &gt;= 0 are
     * learned on the training findings (class-balanced cross-entropy, pulled gently towards 1/m):
     * a model whose probabilities are over-confident or uninformative gets a small a_j, which is
     * the calibration; b_c shifts the verdict thresholds towards the rare TP class. Probabilities
     * are floored at 1e-3 so a model that is 99.99% sure and wrong cannot veto everything.
     */
    static final class SoftVote implements EnsembleMethod {
        static final double FLOOR = 1e-3;
        static final int ITERATIONS = 4000;
        static final double LEARNING_RATE = 0.05;
        static final double L2 = 0.05;

        private boolean[] present;
        private double[] a;     // [voter]
        private double[] b;     // [class]

        @Override public void fit(List<EnsembleSample> train) {
            int m = train.isEmpty() ? 0 : train.get(0).votes().length;
            present = new boolean[K];
            a = new double[m];
            b = new double[K];
            Arrays.fill(a, m == 0 ? 0 : 1.0 / m);
            if (train.isEmpty()) return;

            double[] classCount = new double[K];
            for (EnsembleSample s : train) classCount[s.truth().ordinal()]++;
            int classes = 0;
            for (int c = 0; c < K; c++) { present[c] = classCount[c] > 0; if (present[c]) classes++; }
            double[] classWeight = new double[K];
            for (int c = 0; c < K; c++)
                classWeight[c] = present[c] ? train.size() / (classes * classCount[c]) : 0;
            double totalWeight = 0;
            for (EnsembleSample s : train) totalWeight += classWeight[s.truth().ordinal()];

            int n = train.size();
            double[][][] f = new double[n][m][K];
            for (int i = 0; i < n; i++) f[i] = logProbs(train.get(i));

            double a0 = 1.0 / m;
            double[] gradA = new double[m];
            double[] gradB = new double[K];
            double[] z = new double[K];
            for (int it = 0; it < ITERATIONS; it++) {
                Arrays.fill(gradA, 0);
                Arrays.fill(gradB, 0);
                for (int i = 0; i < n; i++) {
                    int y = train.get(i).truth().ordinal();
                    double w = classWeight[y];
                    logits(f[i], z);
                    double[] p = softmax(z);
                    for (int c = 0; c < K; c++) {
                        if (!present[c]) continue;
                        double r = w * (p[c] - (c == y ? 1 : 0));
                        gradB[c] += r;
                        for (int j = 0; j < m; j++) gradA[j] += r * f[i][j][c];
                    }
                }
                for (int c = 0; c < K; c++) if (present[c]) b[c] -= LEARNING_RATE * gradB[c] / totalWeight;
                for (int j = 0; j < m; j++) {
                    double g = gradA[j] / totalWeight + L2 * (a[j] - a0);
                    a[j] = Math.max(0.0, a[j] - LEARNING_RATE * g);
                }
            }
        }

        @Override public Prediction predict(EnsembleSample s) {
            double[] z = new double[K];
            logits(logProbs(s), z);
            return Prediction.fromScores(softmax(z));
        }

        /** Per-voter trust weights a_j (0 = ignore this model's probabilities). */
        double[] trust() { return a.clone(); }

        private void logits(double[][] f, double[] z) {
            for (int c = 0; c < K; c++) {
                if (!present[c]) { z[c] = Double.NEGATIVE_INFINITY; continue; }
                double v = b[c];
                for (int j = 0; j < a.length; j++) v += a[j] * f[j][c];
                z[c] = v;
            }
        }

        private static double[][] logProbs(EnsembleSample s) {
            if (!s.hasProbs()) {
                throw new IllegalStateException("Finding " + s.findingId() + " has no token probabilities");
            }
            int m = s.votes().length;
            double[][] f = new double[m][K];
            for (int j = 0; j < m; j++)
                for (int c = 0; c < K; c++) f[j][c] = Math.log(Math.max(FLOOR, s.probs()[j][c]));
            return f;
        }
    }

    // ── Linear algebra ────────────────────────────────────────────────────

    /** Solves A x = rhs for symmetric positive-definite A by Cholesky decomposition. */
    static double[] solveSpd(double[][] a, double[] rhs) {
        int n = rhs.length;
        double[][] l = new double[n][n];
        for (int i = 0; i < n; i++) {
            for (int j = 0; j <= i; j++) {
                double sum = a[i][j];
                for (int k = 0; k < j; k++) sum -= l[i][k] * l[j][k];
                if (i == j) {
                    if (sum <= 1e-12) sum = 1e-12;   // numerical guard; shrinkage keeps A well conditioned
                    l[i][j] = Math.sqrt(sum);
                } else {
                    l[i][j] = sum / l[j][j];
                }
            }
        }
        double[] y = new double[n];
        for (int i = 0; i < n; i++) {
            double sum = rhs[i];
            for (int k = 0; k < i; k++) sum -= l[i][k] * y[k];
            y[i] = sum / l[i][i];
        }
        double[] x = new double[n];
        for (int i = n - 1; i >= 0; i--) {
            double sum = y[i];
            for (int k = i + 1; k < n; k++) sum -= l[k][i] * x[k];
            x[i] = sum / l[i][i];
        }
        return x;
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

    /** Share of findings on which voters a and b gave the same verdict. */
    static double agreement(List<EnsembleSample> samples, int a, int b) {
        if (samples.isEmpty()) return 0;
        int same = 0;
        for (EnsembleSample s : samples) if (s.vote(a) == s.vote(b)) same++;
        return same / (double) samples.size();
    }

    /**
     * Correlation (phi) between "voter a is wrong" and "voter b is wrong". Near 1 means the two
     * make the same mistakes (little to gain from combining them); near 0 means independent
     * mistakes. 0 when either voter is always right or always wrong (undefined).
     */
    static double errorCorrelation(List<EnsembleSample> samples, int a, int b) {
        double n = samples.size();
        if (n == 0) return 0;
        double both = 0, onlyA = 0, onlyB = 0, none = 0;
        for (EnsembleSample s : samples) {
            boolean wa = s.vote(a) != s.truth(), wb = s.vote(b) != s.truth();
            if (wa && wb) both++; else if (wa) onlyA++; else if (wb) onlyB++; else none++;
        }
        double denom = Math.sqrt((both + onlyA) * (onlyB + none) * (both + onlyB) * (onlyA + none));
        if (denom == 0) return 0;
        return (both * none - onlyA * onlyB) / denom;
    }

    static Verdict verdict(int ordinal) { return V[ordinal]; }
}
