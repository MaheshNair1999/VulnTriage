package com.vulntriage.ensemble;

import com.vulntriage.domain.enums.Verdict;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.Random;

import static com.vulntriage.domain.enums.Verdict.*;
import static com.vulntriage.ensemble.TestData.confident;
import static com.vulntriage.ensemble.TestData.probSample;
import static com.vulntriage.ensemble.TestData.sample;
import static org.junit.jupiter.api.Assertions.*;

class EnsembleMethodsTest {

    // ── Prediction basics ─────────────────────────────────────────────────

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
    void verdictOrdinalsMatchScoreLayout() {
        // Prediction scores are indexed by ordinal; guard against someone reordering the enum
        assertEquals(3, Verdict.values().length);
        assertEquals(Prediction.K, Verdict.values().length);
    }

    // ── Correlation-aware vote ────────────────────────────────────────────

    @Test
    void correlationAware_learnsThatAVoterIsSystematicallyWrong() {
        // voter 0 says TP exactly when the truth is FP (and vice versa): informative but inverted
        List<EnsembleSample> train = new ArrayList<>();
        for (int i = 0; i < 30; i++) train.add(sample(i, TP, FP, TP));
        for (int i = 0; i < 30; i++) train.add(sample(100 + i, FP, TP, FP));
        Methods.CorrelationAwareVote c = new Methods.CorrelationAwareVote();
        c.fit(train);
        assertEquals(TP, c.predict(sample(999, TP, FP, TP)).verdict());
        assertEquals(FP, c.predict(sample(998, FP, TP, FP)).verdict());
    }

    @Test
    void correlationAware_doesNotCountAnEchoTwice() {
        // voter 0 is right 85% of the time; voters 1 and 2 are exact copies of one 80%-accurate
        // model. When voter 0 disagrees with the pair, counting the copies as two independent votes
        // (plain majority / naive Bayes) sides with the pair; modelling their correlation sides
        // with the more reliable voter 0.
        Random rnd = new Random(7);
        List<EnsembleSample> train = new ArrayList<>();
        for (int i = 0; i < 2000; i++) {
            Verdict truth = i % 2 == 0 ? TP : FP;
            Verdict other = truth == TP ? FP : TP;
            Verdict v0 = rnd.nextDouble() < 0.85 ? truth : other;
            Verdict echo = rnd.nextDouble() < 0.80 ? truth : other;
            train.add(sample(i, truth, v0, echo, echo));
        }
        Methods.CorrelationAwareVote c = new Methods.CorrelationAwareVote();
        c.fit(train);
        assertEquals(TP, c.predict(sample(-1, TP, TP, FP, FP)).verdict(), "follows the reliable voter");
        assertEquals(FP, c.predict(sample(-2, FP, FP, TP, TP)).verdict());
        // a naive count would say FP for the first probe: the two copies outvote voter 0
        Prediction naive = Prediction.fromScores(new double[] {1, 2, 0});
        assertEquals(FP, naive.verdict());
    }

    @Test
    void correlationAware_neverAnswersAClassItWasNotTrainedOn() {
        List<EnsembleSample> train = new ArrayList<>();
        for (int i = 0; i < 20; i++) train.add(sample(i, TP, TP, TP));
        for (int i = 0; i < 20; i++) train.add(sample(100 + i, FP, FP, FP));
        Methods.CorrelationAwareVote c = new Methods.CorrelationAwareVote();
        c.fit(train);
        Prediction p = c.predict(sample(999, FP, REVIEW, REVIEW));   // votes REVIEW, which never occurred
        assertEquals(0.0, p.score(REVIEW), 0.0, "a class absent from training gets no probability");
        assertEquals(p.score(TP), p.score(FP), 1e-9, "votes for an unseen class carry no information");
        // and a vote the model has seen still decides
        assertEquals(TP, c.predict(sample(997, TP, TP, TP)).verdict());
        double sum = 0;
        for (double s : p.scores()) sum += s;
        assertEquals(1.0, sum, 1e-12);
    }

    @Test
    void correlationAware_isDeterministicAndFreshPerFold() {
        EnsembleDataset d = TestData.synthetic(300, 4);
        Methods.CorrelationAwareVote a = new Methods.CorrelationAwareVote();
        Methods.CorrelationAwareVote b = new Methods.CorrelationAwareVote();
        a.fit(d.samples());
        b.fit(d.samples());
        for (EnsembleSample s : d.samples())
            assertArrayEquals(a.predict(s).scores(), b.predict(s).scores(), 0.0);
    }

    // ── Calibrated soft vote ──────────────────────────────────────────────

    @Test
    void softVote_needsTokenProbabilities() {
        Methods.SoftVote s = new Methods.SoftVote();
        EnsembleDataset d = TestData.syntheticWithProbs(100, 2);
        s.fit(d.samples());
        assertThrows(IllegalStateException.class, () -> s.predict(sample(1, TP, TP, FP)));
    }

    @Test
    void softVote_learnsToTrustTheInformativeModel() {
        EnsembleDataset d = TestData.syntheticWithProbs(600, 9);
        Methods.SoftVote s = new Methods.SoftVote();
        s.fit(d.samples());
        double[] trust = s.trust();
        assertTrue(trust[0] > trust[1] + 0.2, "voter 0 is informative, voter 1 is noise: " + trust[0] + " vs " + trust[1]);
        assertTrue(trust[0] >= 0 && trust[1] >= 0, "trust is never negative");
        // voter 1 is 99.9% sure of TP, voter 0 is 80% sure of FP: the informative voter wins
        double[][] probs = {confident(FP, 0.8), confident(TP, 0.999)};
        assertEquals(FP, s.predict(probSample(1, FP, probs, FP, TP)).verdict());
    }

    @Test
    void softVote_floorStopsAConfidentWrongModelFromVetoing() {
        List<EnsembleSample> train = new ArrayList<>();
        for (int i = 0; i < 40; i++) {
            Verdict t = i % 2 == 0 ? TP : FP;
            double[] sure = confident(t, 0.9);
            double[] zero = {0, 0, 0};
            zero[(t == TP ? FP : TP).ordinal()] = 1.0;     // probability 0 on the right answer
            train.add(probSample(i, t, new double[][] {sure, zero}, t, t == TP ? FP : TP));
        }
        Methods.SoftVote s = new Methods.SoftVote();
        s.fit(train);
        Prediction p = s.predict(train.get(0));
        for (double sc : p.scores()) assertTrue(Double.isFinite(sc) && sc >= 0, "scores must be finite");
        assertEquals(TP, p.verdict());
    }

    @Test
    void softVote_isDeterministic() {
        EnsembleDataset d = TestData.syntheticWithProbs(200, 5);
        Methods.SoftVote a = new Methods.SoftVote(), b = new Methods.SoftVote();
        a.fit(d.samples());
        b.fit(d.samples());
        assertArrayEquals(a.trust(), b.trust(), 0.0);
        for (EnsembleSample s : d.samples())
            assertArrayEquals(a.predict(s).scores(), b.predict(s).scores(), 0.0);
    }

    // ── Method list, helpers ──────────────────────────────────────────────

    @Test
    void all_listsBaselineSinglesAndTheEnsembles() {
        List<MethodSpec> hard = Methods.all(TestData.voters(3));
        assertEquals(1 + 3 + 1, hard.size(), "no token probabilities: only the correlation-aware vote");
        assertEquals(MethodSpec.Kind.BASELINE, hard.get(0).kind());
        assertEquals(Methods.CORRELATION_AWARE, hard.get(4).name());
        assertFalse(hard.get(4).needsProbabilities());
        assertNotSame(hard.get(4).factory().get(), hard.get(4).factory().get(), "fresh instance per fold");

        List<MethodSpec> soft = Methods.all(TestData.voters(3), true);
        assertEquals(1 + 3 + 2, soft.size());
        assertEquals(Methods.SOFT_VOTE, soft.get(5).name());
        assertTrue(soft.get(5).needsProbabilities());
        assertEquals(2, soft.stream().filter(m -> m.kind() == MethodSpec.Kind.ENSEMBLE).count());
    }

    @Test
    void solveSpd_solvesAKnownSystem() {
        double[][] a = {{4, 1, 0}, {1, 3, 1}, {0, 1, 2}};
        double[] x = {1, -2, 3};
        double[] b = new double[3];
        for (int i = 0; i < 3; i++) for (int j = 0; j < 3; j++) b[i] += a[i][j] * x[j];
        assertArrayEquals(x, Methods.solveSpd(a, b), 1e-9);
    }

    @Test
    void agreementAndErrorCorrelation() {
        List<EnsembleSample> s = new ArrayList<>();
        for (int i = 0; i < 10; i++) s.add(sample(i, TP, TP, TP, FP));      // voter 0,1 right, voter 2 wrong
        for (int i = 0; i < 10; i++) s.add(sample(100 + i, FP, TP, TP, FP)); // voter 0,1 wrong, voter 2 right
        assertEquals(1.0, Methods.agreement(s, 0, 1), 1e-12);
        assertEquals(0.0, Methods.agreement(s, 0, 2), 1e-12);
        assertEquals(0.5, Methods.agreement(s.subList(0, 10), 0, 1) / 2, 1e-12);
        assertEquals(1.0, Methods.errorCorrelation(s, 0, 1), 1e-12, "identical voters repeat each error");
        assertEquals(-1.0, Methods.errorCorrelation(s, 0, 2), 1e-12, "mistakes never coincide");
        assertEquals(0.0, Methods.errorCorrelation(List.of(), 0, 1), 0);
    }
}
