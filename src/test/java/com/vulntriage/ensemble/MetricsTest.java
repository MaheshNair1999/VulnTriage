package com.vulntriage.ensemble;

import com.vulntriage.domain.enums.Verdict;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;

import static com.vulntriage.domain.enums.Verdict.*;
import static org.junit.jupiter.api.Assertions.*;

class MetricsTest {

    private static final double EPS = 1e-9;

    @Test
    void perfectPrediction_allMetricsOne() {
        List<Verdict> t = List.of(TP, FP, FP, REVIEW);
        ClassificationMetrics m = ClassificationMetrics.of(t, t);
        assertEquals(1.0, m.accuracy(), EPS);
        assertEquals(1.0, m.balancedAccuracy(), EPS);
        assertEquals(1.0, m.macroF1(), EPS);
        assertEquals(1.0, m.mcc(), EPS);
    }

    @Test
    void alwaysFp_onImbalancedData_highAccuracyButZeroMcc() {
        List<Verdict> t = new ArrayList<>();
        for (int i = 0; i < 8; i++) t.add(FP);
        t.add(TP);
        t.add(TP);
        List<Verdict> p = new ArrayList<>();
        for (int i = 0; i < 10; i++) p.add(FP);
        ClassificationMetrics m = ClassificationMetrics.of(t, p);
        assertEquals(0.8, m.accuracy(), EPS);
        assertEquals(0.5, m.balancedAccuracy(), EPS); // FP recall 1, TP recall 0; REVIEW absent
        assertEquals(0.0, m.mcc(), EPS);
        // macro-F1 over present classes: FP F1 = 2*0.8*1/1.8, TP F1 = 0
        assertEquals((2 * 0.8 / 1.8) / 2, m.macroF1(), EPS);
        assertTrue(Double.isNaN(m.recall(REVIEW)));
    }

    @Test
    void handComputedConfusionMatrix() {
        // true:      TP TP TP FP FP FP FP REVIEW
        // predicted: TP FP TP FP TP FP FP FP
        List<Verdict> t = List.of(TP, TP, TP, FP, FP, FP, FP, REVIEW);
        List<Verdict> p = List.of(TP, FP, TP, FP, TP, FP, FP, FP);
        ClassificationMetrics m = ClassificationMetrics.of(t, p);
        assertEquals(2, m.count(TP, TP));
        assertEquals(1, m.count(TP, FP));
        assertEquals(1, m.count(FP, TP));
        assertEquals(1, m.count(REVIEW, FP));
        assertEquals(5.0 / 8, m.accuracy(), EPS);
        assertEquals(2.0 / 3, m.recall(TP), EPS);
        assertEquals(2.0 / 3, m.precision(TP), EPS);
        assertEquals(3.0 / 4, m.recall(FP), EPS);
        assertEquals(3.0 / 5, m.precision(FP), EPS);
        assertEquals(0.0, m.precision(REVIEW), EPS);
        assertEquals((2.0 / 3 + 3.0 / 4 + 0) / 3, m.balancedAccuracy(), EPS);
        // Gorodkin MCC: c=5, s=8, p=(3,5,0), t=(3,4,1)
        double expected = (5 * 8 - (3 * 3 + 5 * 4 + 0)) / Math.sqrt((64 - (9 + 25)) * (64.0 - (9 + 16 + 1)));
        assertEquals(expected, m.mcc(), EPS);
    }

    @Test
    void twoClassMcc_matchesBinaryFormula() {
        List<Verdict> t = List.of(TP, TP, TP, FP, FP, FP, FP, FP);
        List<Verdict> p = List.of(TP, TP, FP, FP, FP, FP, TP, FP);
        ClassificationMetrics m = ClassificationMetrics.of(t, p);
        double tp = 2, fn = 1, fp = 1, tn = 4;
        double expected = (tp * tn - fp * fn) / Math.sqrt((tp + fp) * (tp + fn) * (tn + fp) * (tn + fn));
        assertEquals(expected, m.mcc(), EPS);
    }

    @Test
    void mcNemar_exactBinomialValues() {
        // 0 discordant pairs → p = 1
        assertEquals(1.0, Statistics.mcNemarExact(new boolean[] {true, false}, new boolean[] {true, false}), EPS);
        // b=5, c=0 → p = 2 * 0.5^5 = 0.0625
        boolean[] a = {true, true, true, true, true};
        boolean[] b = {false, false, false, false, false};
        assertEquals(0.0625, Statistics.mcNemarExact(a, b), EPS);
        // b=3, c=1 → p = 2 * (1 + 4) / 16 = 0.625
        assertEquals(0.625, Statistics.mcNemarExact(
            new boolean[] {true, true, true, false}, new boolean[] {false, false, false, true}), EPS);
    }

    @Test
    void pairedBootstrapDiff_identicalPredictionsGiveZero_betterOneGivesPositive() {
        EnsembleDataset d = TestData.synthetic(300, 9);
        List<Verdict> t = new ArrayList<>(), good = new ArrayList<>(), allFp = new ArrayList<>();
        for (EnsembleSample s : d.samples()) { t.add(s.truth()); good.add(s.vote(0)); allFp.add(FP); }
        double[] same = Statistics.pairedBootstrapDiff(t, good, good, ClassificationMetrics::mcc, 200, 1);
        assertArrayEquals(new double[] {0, 0, 0}, same, 1e-12);
        double[] better = Statistics.pairedBootstrapDiff(t, good, allFp, ClassificationMetrics::mcc, 200, 1);
        assertEquals(ClassificationMetrics.of(t, good).mcc(), better[0], 1e-12);
        assertTrue(better[1] > 0, "a clearly better method has a CI above 0");
    }

    @Test
    void axisRange_includesZeroAndRoundsOut() {
        assertArrayEquals(new double[] {-0.1, 0.2}, EnsembleReportWriter.axisRange(List.of(-0.05, 0.13)), 1e-12);
        assertArrayEquals(new double[] {0.0, 0.7}, EnsembleReportWriter.axisRange(List.of(0.3, 0.61, Double.NaN)), 1e-12);
        assertArrayEquals(new double[] {0.0, 0.2}, EnsembleReportWriter.axisRange(List.of(0.0)), 1e-12);
        assertArrayEquals(new double[] {-1.0, 1.0}, EnsembleReportWriter.axisRange(List.of(-1.0, 1.0)), 1e-12);
    }

    @Test
    void bootstrap_isDeterministicAndBracketsPointEstimate() {
        EnsembleDataset d = TestData.synthetic(300, 7);
        List<Verdict> t = new ArrayList<>(), p = new ArrayList<>();
        for (EnsembleSample s : d.samples()) { t.add(s.truth()); p.add(s.vote(0)); }
        double[] a = Statistics.bootstrapCi(t, p, ClassificationMetrics::macroF1, 500, 1);
        double[] b = Statistics.bootstrapCi(t, p, ClassificationMetrics::macroF1, 500, 1);
        assertArrayEquals(a, b, 0.0);
        double point = ClassificationMetrics.of(t, p).macroF1();
        assertTrue(a[0] <= point && point <= a[1], "CI should contain the point estimate");
        assertTrue(a[0] < a[1]);
    }
}
