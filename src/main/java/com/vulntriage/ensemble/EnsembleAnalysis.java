package com.vulntriage.ensemble;

import com.vulntriage.domain.enums.Verdict;

import java.util.ArrayList;
import java.util.List;

/**
 * Runs every method through cross-validation and collects metrics for the report.
 *
 * <p>Methods are ranked by Matthews correlation (MCC): it is 0 for any constant answer
 * (e.g. "always FP") and only rises when the method separates the classes, so it cannot be
 * gamed by class imbalance. Macro-F1 averaged over the classes present can: when the data has
 * no REVIEW labels, "always FP" gets a respectable macro-F1 while finding no TP at all.
 */
public final class EnsembleAnalysis {

    private EnsembleAnalysis() {}

    /** {@code maxTpLoss} is the conformal risk target of safe auto-close (see {@link AutoClosePolicy}). */
    public record Options(int folds, long seed, double maxTpLoss, int bootstrapResamples) {
        public static Options defaults() { return new Options(5, 42L, 0.10, 1000); }
    }

    public record MethodResult(MethodSpec spec, Prediction[] predictions, boolean[] closed,
                               ClassificationMetrics metrics, double[] macroF1Ci, double[] mccCi,
                               int fpClosed, int tpClosed, int reviewClosed,
                               double pValueVsBestSingle, double[] mccDiffVsBestSingle,
                               int calibrationTps) {

        public int totalClosed() { return fpClosed + tpClosed + reviewClosed; }
    }

    public record Result(EnsembleDataset dataset, Options options, int effectiveFolds,
                         List<MethodResult> methods, String bestSingleName,
                         List<Double> voterBalancedAccuracy, double[][] voterAgreement,
                         double[][] voterErrorCorrelation, double[] softTrust) {

        public MethodResult method(String name) {
            for (MethodResult m : methods) if (m.spec().name().equals(name)) return m;
            throw new IllegalArgumentException("No method " + name);
        }

        public MethodResult bestEnsemble() {
            MethodResult best = null;
            for (MethodResult m : methods)
                if (m.spec().kind() == MethodSpec.Kind.ENSEMBLE
                        && (best == null || m.metrics().mcc() > best.metrics().mcc())) best = m;
            return best;
        }
    }

    public static Result run(EnsembleDataset data, Options opt) {
        List<EnsembleSample> samples = data.samples();
        if (data.voters().size() < 2) {
            throw new IllegalArgumentException("An ensemble needs at least 2 voters, found " + data.voters().size());
        }
        if (samples.size() < 10) {
            throw new IllegalArgumentException("Need at least 10 labelled findings that every voter triaged, found "
                + samples.size());
        }
        int presentClasses = Methods.presentClasses(samples);
        if (presentClasses < 2) {
            throw new IllegalArgumentException("Ground truth has only one class; metrics would be meaningless");
        }
        int folds = Math.max(2, Math.min(opt.folds(), samples.size()));
        int[] assignment = CrossValidation.stratifiedFolds(samples, folds, opt.seed());

        List<Verdict> truth = new ArrayList<>();
        for (EnsembleSample s : samples) truth.add(s.truth());

        List<MethodSpec> specs = Methods.all(data.voters(), data.hasProbabilities());
        List<CrossValidation.Outcome> outcomes = new ArrayList<>();
        List<ClassificationMetrics> metrics = new ArrayList<>();
        for (MethodSpec spec : specs) {
            CrossValidation.Outcome o = CrossValidation.run(spec, samples, assignment, folds, opt.maxTpLoss(),
                opt.seed());
            outcomes.add(o);
            metrics.add(ClassificationMetrics.of(truth, verdicts(o.predictions())));
        }

        // Best single model by MCC (reference for significance tests)
        int bestSingle = -1;
        for (int i = 0; i < specs.size(); i++) {
            if (specs.get(i).kind() != MethodSpec.Kind.SINGLE) continue;
            if (bestSingle < 0 || metrics.get(i).mcc() > metrics.get(bestSingle).mcc()) bestSingle = i;
        }
        boolean[] bestCorrect = correct(truth, outcomes.get(bestSingle).predictions());
        List<Verdict> bestPred = verdicts(outcomes.get(bestSingle).predictions());

        List<MethodResult> results = new ArrayList<>();
        for (int i = 0; i < specs.size(); i++) {
            CrossValidation.Outcome o = outcomes.get(i);
            List<Verdict> pred = verdicts(o.predictions());
            long ciSeed = opt.seed() + 1000L * (i + 1);
            double[] f1Ci = Statistics.bootstrapCi(truth, pred, ClassificationMetrics::macroF1,
                opt.bootstrapResamples(), ciSeed);
            double[] mccCi = Statistics.bootstrapCi(truth, pred, ClassificationMetrics::mcc,
                opt.bootstrapResamples(), ciSeed + 1);
            int fp = 0, tp = 0, rv = 0;
            for (int s = 0; s < samples.size(); s++) {
                if (!o.closed()[s]) continue;
                switch (samples.get(s).truth()) {
                    case FP -> fp++;
                    case TP -> tp++;
                    case REVIEW -> rv++;
                }
            }
            boolean ensemble = specs.get(i).kind() == MethodSpec.Kind.ENSEMBLE;
            double p = ensemble ? Statistics.mcNemarExact(correct(truth, o.predictions()), bestCorrect) : Double.NaN;
            double[] diff = ensemble
                ? Statistics.pairedBootstrapDiff(truth, pred, bestPred, ClassificationMetrics::mcc,
                    opt.bootstrapResamples(), ciSeed + 2)
                : new double[] {Double.NaN, Double.NaN, Double.NaN};
            results.add(new MethodResult(specs.get(i), o.predictions(), o.closed(), metrics.get(i),
                f1Ci, mccCi, fp, tp, rv, p, diff, o.calibrationTps()));
        }

        // Descriptive: each voter's balanced accuracy and the weights learned on ALL findings
        List<Double> balAcc = new ArrayList<>();
        for (int j = 0; j < data.voters().size(); j++) balAcc.add(Methods.balancedAccuracy(samples, j));
        int m = data.voters().size();
        double[][] agreement = new double[m][m];
        double[][] errorCorr = new double[m][m];
        for (int a = 0; a < m; a++)
            for (int b = 0; b < m; b++) {
                agreement[a][b] = Methods.agreement(samples, a, b);
                errorCorr[a][b] = Methods.errorCorrelation(samples, a, b);
            }
        double[] trust = null;
        if (data.hasProbabilities()) {
            Methods.SoftVote sv = new Methods.SoftVote();
            sv.fit(samples);
            trust = sv.trust();
        }

        return new Result(data, opt, folds, results, specs.get(bestSingle).name(), balAcc,
            agreement, errorCorr, trust);
    }

    static List<Verdict> verdicts(Prediction[] predictions) {
        List<Verdict> out = new ArrayList<>(predictions.length);
        for (Prediction p : predictions) out.add(p.verdict());
        return out;
    }

    static boolean[] correct(List<Verdict> truth, Prediction[] predictions) {
        boolean[] ok = new boolean[predictions.length];
        for (int i = 0; i < predictions.length; i++) ok[i] = predictions[i].verdict() == truth.get(i);
        return ok;
    }
}
