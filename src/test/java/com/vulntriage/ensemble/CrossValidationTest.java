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
        CrossValidation.Outcome o = CrossValidation.run(spy, d.samples(), folds, 5, 0);
        assertEquals(5, fits.get());
        for (Prediction p : o.predictions()) assertEquals(TP, p.verdict(), "test finding was in training");
    }

    @Test
    void autoCloseCutoff_zeroLossIsHighestTrainTpScore() {
        assertEquals(0.9, AutoClosePolicy.cutoff(List.of(0.1, 0.9, 0.5), 0), 1e-12);
        // allow 1 of 3 TPs → next highest
        assertEquals(0.5, AutoClosePolicy.cutoff(List.of(0.1, 0.9, 0.5), 0.34), 1e-12);
        assertEquals(Double.POSITIVE_INFINITY, AutoClosePolicy.cutoff(List.of(), 0), 0);
        assertEquals(Double.NEGATIVE_INFINITY, AutoClosePolicy.cutoff(List.of(0.3), 1.0), 0);
        Prediction fp = Prediction.fromScores(new double[] {0.05, 0.95, 0});
        assertTrue(AutoClosePolicy.shouldClose(fp, 0.9));
        assertFalse(AutoClosePolicy.shouldClose(fp, 0.95), "strictly greater than cut-off");
        assertFalse(AutoClosePolicy.shouldClose(Prediction.fromScores(new double[] {0.6, 0.4, 0}), 0.1),
            "only FP verdicts are closed");
    }

    @Test
    void analysis_onSyntheticData_ensembleBeatsBaselineAndIsReproducible() {
        EnsembleDataset d = TestData.synthetic(400, 21);
        EnsembleAnalysis.Options opt = new EnsembleAnalysis.Options(5, 42, 0, 200);
        EnsembleAnalysis.Result r1 = EnsembleAnalysis.run(d, opt);
        EnsembleAnalysis.Result r2 = EnsembleAnalysis.run(d, opt);
        assertEquals(1 + 3 + 4, r1.methods().size());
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
            new EnsembleAnalysis.Options(5, 42, 0, 100));
        for (EnsembleAnalysis.MethodResult m : r.methods()) assertEquals(0, m.totalClosed(), m.spec().name());
    }
}
