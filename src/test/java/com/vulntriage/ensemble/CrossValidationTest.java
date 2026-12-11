package com.vulntriage.ensemble;

import com.vulntriage.domain.enums.Verdict;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

import static com.vulntriage.domain.enums.Verdict.*;
import static com.vulntriage.ensemble.TestData.sample;
import static org.junit.jupiter.api.Assertions.*;

class CrossValidationTest {

    @Test
    void stratifiedFolds_balanceEachClassAndAreReproducible() {
        EnsembleDataset d = TestData.synthetic(503, 11);
        int[] a = CrossValidation.stratifiedFolds(d.samples(), 5, 42);
        int[] b = CrossValidation.stratifiedFolds(d.samples(), 5, 42);
        assertArrayEquals(a, b);
        for (Verdict c : Verdict.values()) {
            int[] perFold = new int[5];
            for (int i = 0; i < a.length; i++) if (d.samples().get(i).truth() == c) perFold[a[i]]++;
            int min = Integer.MAX_VALUE, max = 0;
            for (int n : perFold) { min = Math.min(min, n); max = Math.max(max, n); }
            assertTrue(max - min <= 1, c + " unbalanced across folds");
        }
    }

    @Test
    void run_neverTrainsOnTheFindingItPredicts() {
        EnsembleDataset d = TestData.synthetic(60, 5);
        int[] folds = CrossValidation.stratifiedFolds(d.samples(), 5, 42);
        AtomicInteger fits = new AtomicInteger();
        MethodSpec spy = new MethodSpec("spy", MethodSpec.Kind.ENSEMBLE, "", () -> new EnsembleMethod() {
            private final java.util.Set<Long> seen = new java.util.HashSet<>();
            @Override public void fit(List<EnsembleSample> train) {
                fits.incrementAndGet();
                for (EnsembleSample s : train) seen.add(s.findingId());
            }
            @Override public Prediction predict(EnsembleSample s) {
                // Prediction for training items is fine (auto-close cut-off); flag test items only
                return Prediction.oneHot(seen.contains(s.findingId()) ? FP : TP);
            }
        });
        CrossValidation.Outcome o = CrossValidation.run(spy, d.samples(), folds, 5, 0.1);
        assertTrue(fits.get() >= 5, "one fit per fold, plus the inner calibration fits");
        for (Prediction p : o.predictions()) assertEquals(TP, p.verdict(), "test finding was in training");
    }

    @Test
    void autoCloseCutoff_isTheConformalQuantileOfKnownTpScores() {
        // n = 9 TP scores 0.1 .. 0.9. alpha 0.1 -> k = ceil(10 * 0.9) = 9 -> the largest score
        List<Double> nine = List.of(0.3, 0.1, 0.9, 0.5, 0.2, 0.4, 0.8, 0.6, 0.7);
        assertEquals(0.9, AutoClosePolicy.cutoff(nine, 0.1), 1e-12);
        // alpha 0.2 -> k = ceil(10 * 0.8) = 8 -> the 8th smallest
        assertEquals(0.8, AutoClosePolicy.cutoff(nine, 0.2), 1e-12);
        // alpha 0.05 -> k = ceil(9.5) = 10 > n: the risk cannot be promised, close nothing
        assertEquals(Double.POSITIVE_INFINITY, AutoClosePolicy.cutoff(nine, 0.05), 0);
        assertEquals(Double.POSITIVE_INFINITY, AutoClosePolicy.cutoff(nine, 0), 0, "alpha 0 can never be promised");
        assertEquals(Double.POSITIVE_INFINITY, AutoClosePolicy.cutoff(List.of(), 0.1), 0);
        assertEquals(Double.NEGATIVE_INFINITY, AutoClosePolicy.cutoff(List.of(0.3), 1.0), 0);
        assertEquals(0.1, AutoClosePolicy.minimumAlpha(9), 1e-12);
        assertEquals(1.0, AutoClosePolicy.minimumAlpha(0), 0);
        Prediction fp = Prediction.fromScores(new double[] {0.05, 0.95, 0});
        assertTrue(AutoClosePolicy.shouldClose(fp, 0.9));
        assertFalse(AutoClosePolicy.shouldClose(fp, 0.95), "strictly greater than cut-off");
        assertFalse(AutoClosePolicy.shouldClose(Prediction.fromScores(new double[] {0.6, 0.4, 0}), 0.1),
            "only FP verdicts are closed");
    }

    @Test
    void analysis_onSyntheticData_ensembleBeatsBaselineAndIsReproducible() {
        EnsembleDataset d = TestData.synthetic(400, 21);
        EnsembleAnalysis.Options opt = new EnsembleAnalysis.Options(5, 42, 0.1, 200);
        EnsembleAnalysis.Result r1 = EnsembleAnalysis.run(d, opt);
        EnsembleAnalysis.Result r2 = EnsembleAnalysis.run(d, opt);
        assertEquals(1 + 3 + 1, r1.methods().size());
        for (int i = 0; i < r1.methods().size(); i++) {
            assertEquals(r1.methods().get(i).metrics().macroF1(), r2.methods().get(i).metrics().macroF1(), 0.0);
            assertArrayEquals(r1.methods().get(i).macroF1Ci(), r2.methods().get(i).macroF1Ci(), 0.0);
            assertEquals(400, r1.methods().get(i).metrics().n());
        }
        assertEquals(0.0, r1.method("Always FP (baseline)").metrics().mcc(), 1e-12);
        assertTrue(r1.bestEnsemble().metrics().mcc() > 0);
        double[] diff = r1.bestEnsemble().mccDiffVsBestSingle();
        assertTrue(diff[1] <= diff[0] && diff[0] <= diff[2], "observed difference inside its CI");
        assertTrue(Double.isNaN(r1.method(r1.bestSingleName()).mccDiffVsBestSingle()[0]), "only ensembles get a diff");
        assertEquals(r1.dataset().voters().get(0).id(), r1.bestSingleName());
    }

    @Test
    void analysis_rejectsTooFewVotersOrFindings() {
        List<EnsembleSample> few = new ArrayList<>();
        for (int i = 0; i < 5; i++) few.add(sample(i, i % 2 == 0 ? TP : FP, TP, FP));
        assertThrows(IllegalArgumentException.class,
            () -> EnsembleAnalysis.run(EnsembleDataset.of(TestData.voters(2), few), EnsembleAnalysis.Options.defaults()));
        List<EnsembleSample> oneVoter = new ArrayList<>();
        for (int i = 0; i < 20; i++) oneVoter.add(sample(i, i % 2 == 0 ? TP : FP, TP));
        assertThrows(IllegalArgumentException.class,
            () -> EnsembleAnalysis.run(EnsembleDataset.of(TestData.voters(1), oneVoter), EnsembleAnalysis.Options.defaults()));
    }

    @Test
    void autoClose_neverClosesWhenTrainingHasNoTp() {
        List<EnsembleSample> s = new ArrayList<>();
        for (int i = 0; i < 30; i++) s.add(sample(i, i % 3 == 0 ? REVIEW : FP, FP, FP));
        EnsembleAnalysis.Result r = EnsembleAnalysis.run(EnsembleDataset.of(TestData.voters(2), s),
            new EnsembleAnalysis.Options(5, 42, 0.1, 100));
        for (EnsembleAnalysis.MethodResult m : r.methods()) assertEquals(0, m.totalClosed(), m.spec().name());
    }

    @Test
    void calibrationScores_areOutOfSample() {
        // A method that memorises its training findings gives its own TPs a perfect score;
        // calibration must use findings the method was NOT fitted on, so it sees the honest score.
        List<EnsembleSample> train = new ArrayList<>();
        for (int i = 0; i < 20; i++) train.add(sample(i, i % 2 == 0 ? TP : FP, FP, FP));
        MethodSpec memoriser = new MethodSpec("memoriser", MethodSpec.Kind.ENSEMBLE, "", () -> new EnsembleMethod() {
            private final java.util.Set<Long> seen = new java.util.HashSet<>();
            @Override public void fit(List<EnsembleSample> t) { for (EnsembleSample s : t) seen.add(s.findingId()); }
            @Override public Prediction predict(EnsembleSample s) {
                // in-sample: "this is a TP" (FP score 0); out-of-sample: "FP" (FP score 1)
                return seen.contains(s.findingId()) ? Prediction.oneHot(TP) : Prediction.oneHot(FP);
            }
        });
        List<Double> scores = CrossValidation.calibrationScores(memoriser, train, 1L);
        assertEquals(10, scores.size(), "one score per training TP");
        for (double sc : scores) assertEquals(1.0, sc, 0.0, "scored by a method that never saw it");
    }

    @Test
    void calibrationScores_needAtLeastTwoTps() {
        List<EnsembleSample> train = new ArrayList<>();
        train.add(sample(1, TP, TP, TP));
        for (int i = 0; i < 10; i++) train.add(sample(10 + i, FP, FP, FP));
        MethodSpec m = Methods.all(TestData.voters(2)).get(3);
        assertTrue(CrossValidation.calibrationScores(m, train, 1L).isEmpty());
    }

    @Test
    void analysis_withTokenProbabilities_addsTheSoftVote() {
        EnsembleDataset d = TestData.syntheticWithProbs(300, 31);
        assertTrue(d.hasProbabilities());
        assertEquals(300, d.samplesWithProbs());
        EnsembleAnalysis.Result r = EnsembleAnalysis.run(d, new EnsembleAnalysis.Options(5, 42, 0.1, 100));
        assertEquals(1 + 2 + 2, r.methods().size());
        EnsembleAnalysis.MethodResult soft = r.method(Methods.SOFT_VOTE);
        assertTrue(soft.metrics().mcc() > 0.3, "informative model + noise: " + soft.metrics().mcc());
        assertNotNull(r.softTrust());
        assertTrue(r.softTrust()[0] > r.softTrust()[1]);
        // without probabilities the soft vote is simply absent and no trust weights exist
        EnsembleAnalysis.Result hard = EnsembleAnalysis.run(TestData.synthetic(200, 3),
            new EnsembleAnalysis.Options(5, 42, 0.1, 100));
        assertNull(hard.softTrust());
        assertThrows(IllegalArgumentException.class, () -> hard.method(Methods.SOFT_VOTE));
    }
}
