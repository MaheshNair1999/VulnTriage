package com.vulntriage.ensemble;

import com.vulntriage.domain.enums.Verdict;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Random;

/** Stratified k-fold cross-validation producing out-of-fold predictions. */
public final class CrossValidation {

    private CrossValidation() {}

    /** Output of one method over all folds, aligned with the dataset's samples. */
    public record Outcome(Prediction[] predictions, boolean[] closed) {}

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

    /**
     * For each fold: create a fresh method, fit it on the other folds, learn the auto-close
     * cut-off on those same training findings, then predict the held-out fold.
     */
    public static Outcome run(MethodSpec spec, List<EnsembleSample> samples, int[] folds, int foldCount,
                              double maxTpLoss) {
        Prediction[] predictions = new Prediction[samples.size()];
        boolean[] closed = new boolean[samples.size()];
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

            List<Double> trainTpScores = new ArrayList<>();
            for (EnsembleSample s : train) {
                if (s.truth() == Verdict.TP) trainTpScores.add(method.predict(s).fpScore());
            }
            double cutoff = AutoClosePolicy.cutoff(trainTpScores, maxTpLoss);

            for (int i : testIdx) {
                Prediction p = method.predict(samples.get(i));
                predictions[i] = p;
                closed[i] = AutoClosePolicy.shouldClose(p, cutoff);
            }
        }
        return new Outcome(predictions, closed);
    }
}
