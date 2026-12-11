package com.vulntriage.ensemble;

import com.vulntriage.domain.enums.Verdict;

import java.util.ArrayList;
import java.util.List;

/** Small builders shared by the ensemble tests. */
final class TestData {

    private TestData() {}

    static EnsembleSample sample(long id, Verdict truth, Verdict... votes) {
        return new EnsembleSample(id, truth, votes, new int[votes.length], "SEMGREP", "repo");
    }

    /** A sample whose voters also report real token probabilities ({@code probs[voter][TP, FP, REVIEW]}). */
    static EnsembleSample probSample(long id, Verdict truth, double[][] probs, Verdict... votes) {
        return new EnsembleSample(id, truth, votes, new int[votes.length], "SEMGREP", "repo", probs);
    }

    /** Probabilities that put {@code p} on {@code v} and split the rest evenly. */
    static double[] confident(Verdict v, double p) {
        double[] out = new double[Verdict.values().length];
        java.util.Arrays.fill(out, (1 - p) / (out.length - 1));
        out[v.ordinal()] = p;
        return out;
    }

    /**
     * Synthetic data with token probabilities: voter 0 is informative (its probability tracks
     * the truth), voter 1 is confidently wrong about half the time, whatever the truth is.
     */
    static EnsembleDataset syntheticWithProbs(int n, long seed) {
        java.util.Random rnd = new java.util.Random(seed);
        List<EnsembleSample> samples = new ArrayList<>();
        for (int i = 0; i < n; i++) {
            Verdict truth = rnd.nextDouble() < 0.75 ? Verdict.FP : Verdict.TP;
            Verdict good = rnd.nextDouble() < 0.85 ? truth : (truth == Verdict.TP ? Verdict.FP : Verdict.TP);
            Verdict noisy = rnd.nextBoolean() ? Verdict.TP : Verdict.FP;
            double[][] probs = {confident(good, 0.8), confident(noisy, 0.999)};
            samples.add(probSample(i + 1, truth, probs, good, noisy));
        }
        return EnsembleDataset.of(voters(2), samples);
    }

    static List<Voter> voters(int n) {
        List<Voter> v = new ArrayList<>();
        for (int i = 0; i < n; i++) v.add(new Voter("m" + i + ":" + (i + 1) + "b", "v1.0"));
        return v;
    }

    /**
     * A reproducible synthetic dataset: voter 0 is usually right, voter 1 is right about half
     * the time, voter 2 always says FP. Class mix 70% FP, 20% TP, 10% REVIEW.
     */
    static EnsembleDataset synthetic(int n, long seed) {
        java.util.Random rnd = new java.util.Random(seed);
        List<EnsembleSample> samples = new ArrayList<>();
        Verdict[] all = Verdict.values();
        for (int i = 0; i < n; i++) {
            double r = rnd.nextDouble();
            Verdict truth = r < 0.7 ? Verdict.FP : r < 0.9 ? Verdict.TP : Verdict.REVIEW;
            Verdict good = rnd.nextDouble() < 0.85 ? truth : all[rnd.nextInt(3)];
            Verdict noisy = rnd.nextDouble() < 0.5 ? truth : all[rnd.nextInt(3)];
            samples.add(sample(i + 1, truth, good, noisy, Verdict.FP));
        }
        return EnsembleDataset.of(voters(3), samples);
    }
}
