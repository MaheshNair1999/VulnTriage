package com.vulntriage.ensemble;

import com.vulntriage.domain.enums.Verdict;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Random;

/** Stratified k-fold cross-validation producing out-of-fold predictions. */
public final class CrossValidation {

    private CrossValidation() {}

    /**
     * Output of one method over all folds, aligned with the dataset's samples.
     * {@code calibrationTps} is the smallest number of known TPs any fold had to calibrate the
     * auto-close cut-off with (0 = a fold could not calibrate, so it closed nothing).
     */
    public record Outcome(Prediction[] predictions, boolean[] closed, int calibrationTps) {}

    /** Folds used inside each training set to get out-of-sample scores for the known TPs. */
    static final int INNER_FOLDS = 5;

    /**
     * Assigns each sample to a fold so every fold gets a similar share of each true class.
     * Deterministic for a given seed and sample order.
     */
    public static int[] stratifiedFolds(List<EnsembleSample> samples, int folds, long seed) {
        int[] assignment = new int[samples.size()];
        Random rnd = new Random(seed);
        int position = 0;
        for (Verdict c : Verdict.values()) {
            List<Integer> idx = new ArrayList<>();
            for (int i = 0; i < samples.size(); i++) if (samples.get(i).truth() == c) idx.add(i);
            Collections.shuffle(idx, rnd);
            for (int i : idx) assignment[i] = position++ % folds;
        }
        return assignment;
    }

    public static Outcome run(MethodSpec spec, List<EnsembleSample> samples, int[] folds, int foldCount,
                              double maxTpLoss) {
        return run(spec, samples, folds, foldCount, maxTpLoss, 42L);
    }

    /**
     * For each fold: create a fresh method and fit it on the other folds; calibrate the
     * auto-close cut-off conformally on out-of-sample scores of the training TPs (an inner
     * cross-validation, so the cut-off never sees a TP the scoring model was fitted on); then
     * predict the held-out fold.
     */
    public static Outcome run(MethodSpec spec, List<EnsembleSample> samples, int[] folds, int foldCount,
                              double maxTpLoss, long seed) {
        Prediction[] predictions = new Prediction[samples.size()];
        boolean[] closed = new boolean[samples.size()];
        int minCalibration = Integer.MAX_VALUE;
        for (int f = 0; f < foldCount; f++) {
            List<EnsembleSample> train = new ArrayList<>();
            List<Integer> testIdx = new ArrayList<>();
            for (int i = 0; i < samples.size(); i++) {
                if (folds[i] == f) testIdx.add(i);
                else train.add(samples.get(i));
            }
            if (testIdx.isEmpty()) continue;

            EnsembleMethod method = spec.factory().get();
            method.fit(train);

            List<Double> calibration = calibrationScores(spec, train, seed + f);
            minCalibration = Math.min(minCalibration, calibration.size());
            double cutoff = AutoClosePolicy.cutoff(calibration, maxTpLoss);

            for (int i : testIdx) {
                Prediction p = method.predict(samples.get(i));
                predictions[i] = p;
                closed[i] = AutoClosePolicy.shouldClose(p, cutoff);
            }
        }
        return new Outcome(predictions, closed, minCalibration == Integer.MAX_VALUE ? 0 : minCalibration);
    }

    /**
     * Out-of-sample FP scores of the TPs in {@code train}: each TP is scored by a method fitted
     * without it (inner stratified folds). Empty if there are fewer than 2 TPs.
     */
    static List<Double> calibrationScores(MethodSpec spec, List<EnsembleSample> train, long seed) {
        int tpCount = 0;
        for (EnsembleSample s : train) if (s.truth() == Verdict.TP) tpCount++;
        List<Double> scores = new ArrayList<>();
        if (tpCount < 2) return scores;
        int k = Math.min(INNER_FOLDS, tpCount);
        int[] inner = stratifiedFolds(train, k, seed);
        for (int g = 0; g < k; g++) {
            List<EnsembleSample> fit = new ArrayList<>();
            List<EnsembleSample> held = new ArrayList<>();
            for (int i = 0; i < train.size(); i++) {
                if (inner[i] == g) held.add(train.get(i));
                else fit.add(train.get(i));
            }
            EnsembleMethod m = spec.factory().get();
            m.fit(fit);
            for (EnsembleSample s : held) if (s.truth() == Verdict.TP) scores.add(m.predict(s).fpScore());
        }
        return scores;
    }
}
