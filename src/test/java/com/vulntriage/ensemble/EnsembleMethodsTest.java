package com.vulntriage.ensemble;

import com.vulntriage.domain.enums.Verdict;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;

import static com.vulntriage.domain.enums.Verdict.*;
import static com.vulntriage.ensemble.TestData.sample;
import static org.junit.jupiter.api.Assertions.*;

class EnsembleMethodsTest {

    @Test
    void majority_picksMostCommonVote() {
        Methods.MajorityVote m = new Methods.MajorityVote();
        m.fit(List.of());
        assertEquals(TP, m.predict(sample(1, TP, TP, TP, FP)).verdict());
        assertEquals(FP, m.predict(sample(1, FP, FP, TP, FP)).verdict());
    }

    @Test
    void majority_tieGoesToReview() {
        // sample(id, truth, votes...)
        Methods.MajorityVote m = new Methods.MajorityVote();
        assertEquals(REVIEW, m.predict(sample(1, TP, TP, FP)).verdict());
        assertEquals(TP, m.predict(sample(1, TP, TP, TP, FP, REVIEW)).verdict(), "2-1-1 is not a tie");
    }

    @Test
    void prediction_scoresSumToOne() {
        Prediction p = Prediction.fromScores(new double[] {2, 1, 1});
        double sum = 0;
        for (double s : p.scores()) sum += s;
        assertEquals(1.0, sum, 1e-12);
        assertEquals(0.25, p.fpScore(), 1e-12);
        assertEquals(REVIEW, Prediction.fromScores(new double[] {0, 0, 0}).verdict());
    }

    @Test
    void weightedVote_goodVoterOutweighsTwoChanceVoters() {
        // voter 0 always right; voters 1 and 2 always answer the opposite of TP/FP
        List<EnsembleSample> train = new ArrayList<>();
        for (int i = 0; i < 20; i++) train.add(sample(i, TP, TP, FP, FP));
        for (int i = 0; i < 20; i++) train.add(sample(100 + i, FP, FP, TP, TP));
        Methods.WeightedVote w = new Methods.WeightedVote();
        w.fit(train);
        double[] weights = w.weights();
        assertTrue(weights[0] > 0);
        assertEquals(0.0, weights[1], 1e-12);
        assertEquals(0.0, weights[2], 1e-12);
        assertEquals(TP, w.predict(sample(999, TP, TP, FP, FP)).verdict());
        assertFalse(w.fellBack());
    }

    @Test
    void weightedVote_allAtChance_fallsBackToEqualWeights() {
        List<EnsembleSample> train = new ArrayList<>();
        for (int i = 0; i < 10; i++) train.add(sample(i, TP, FP, FP));
        for (int i = 0; i < 10; i++) train.add(sample(50 + i, FP, FP, FP));
        Methods.WeightedVote w = new Methods.WeightedVote();
        w.fit(train);
        assertTrue(w.fellBack());
        assertArrayEquals(new double[] {1, 1}, w.weights(), 0);
    }

    @Test
    void weightedVote_alwaysFpVoterGetsNoWeight() {
        // An always-FP voter has balanced accuracy 1/present classes = chance → weight 0
        EnsembleDataset d = TestData.synthetic(400, 3);
        assertEquals(1.0 / 3, Methods.balancedAccuracy(d.samples(), 2), 1e-12);
        Methods.WeightedVote w = new Methods.WeightedVote();
        w.fit(d.samples());
        assertEquals(0.0, w.weights()[2], 1e-9);
        assertTrue(w.weights()[0] > w.weights()[1]);
    }

    @Test
    void bayes_learnsThatAVoterIsSystematicallyWrong() {
        // voter 0 says TP exactly when the truth is FP (and vice versa) — informative but inverted
        List<EnsembleSample> train = new ArrayList<>();
        for (int i = 0; i < 30; i++) train.add(sample(i, TP, FP, TP));
        for (int i = 0; i < 30; i++) train.add(sample(100 + i, FP, TP, FP));
        Methods.BayesVote b = new Methods.BayesVote();
        b.fit(train);
        assertEquals(TP, b.predict(sample(999, TP, FP, TP)).verdict());
        assertEquals(FP, b.predict(sample(998, FP, TP, FP)).verdict());
    }

    @Test
    void stacking_learnsInvertedVoterAndIsDeterministic() {
        List<EnsembleSample> train = new ArrayList<>();
        for (int i = 0; i < 30; i++) train.add(sample(i, TP, FP, FP));
        for (int i = 0; i < 30; i++) train.add(sample(100 + i, FP, TP, FP));
        Methods.StackingVote s1 = new Methods.StackingVote();
        s1.fit(train);
        Methods.StackingVote s2 = new Methods.StackingVote();
        s2.fit(train);
        EnsembleSample probe = sample(999, TP, FP, FP);
        assertEquals(TP, s1.predict(probe).verdict());
        assertArrayEquals(s1.predict(probe).scores(), s2.predict(probe).scores(), 0.0);
    }

    @Test
    void all_listsBaselineSinglesAndFourEnsembles() {
        List<MethodSpec> specs = Methods.all(TestData.voters(3));
        assertEquals(1 + 3 + 4, specs.size());
        assertEquals(MethodSpec.Kind.BASELINE, specs.get(0).kind());
        assertEquals(4, specs.stream().filter(s -> s.kind() == MethodSpec.Kind.ENSEMBLE).count());
        assertNotSame(specs.get(5).factory().get(), specs.get(5).factory().get(), "fresh instance per fold");
    }

    @Test
    void verdictOrdinalsMatchScoreLayout() {
        // Prediction scores are indexed by ordinal; guard against someone reordering the enum
        assertEquals(3, Verdict.values().length);
        assertEquals(Prediction.K, Verdict.values().length);
    }
}
