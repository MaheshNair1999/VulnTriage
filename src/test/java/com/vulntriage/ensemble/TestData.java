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
