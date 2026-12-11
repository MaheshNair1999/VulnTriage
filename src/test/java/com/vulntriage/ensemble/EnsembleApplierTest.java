package com.vulntriage.ensemble;

import com.vulntriage.domain.enums.Verdict;
import com.vulntriage.repository.api.EnsembleDataReader.FindingInfo;
import com.vulntriage.repository.api.EnsembleDataReader.TruthRow;
import com.vulntriage.repository.api.EnsembleDataReader.VoteRow;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Random;

import static com.vulntriage.domain.enums.Verdict.*;
import static org.junit.jupiter.api.Assertions.*;

class EnsembleApplierTest {

    /** 200 findings, two models; the first 120 are manually labelled, the rest are not. */
    private static List<VoteRow> votes = new ArrayList<>();
    private static List<TruthRow> truths = new ArrayList<>();

    static {
        Random rnd = new Random(3);
        Verdict[] all = Verdict.values();
        long rid = 1;
        for (long id = 1; id <= 200; id++) {
            Verdict t = rnd.nextDouble() < 0.75 ? FP : TP;
            if (id <= 120) truths.add(new TruthRow(id, id, t.name()));
            votes.add(new VoteRow(rid++, id, "a:8b", "v1.0", (rnd.nextDouble() < 0.8 ? t : all[rnd.nextInt(3)]).name(), 80));
            votes.add(new VoteRow(rid++, id, "b:14b", "v1.0", (rnd.nextDouble() < 0.65 ? t : all[rnd.nextInt(3)]).name(), 80));
        }
    }

    private static EnsembleAnalysis.Result analyse(List<VoteRow> v) {
        EnsembleDataset d = EnsembleDataset.build(v, truths, Map.of(), x -> true, false);
        return EnsembleAnalysis.run(d, new EnsembleAnalysis.Options(5, 42, 0.1, 100));
    }

    @Test
    void completeVoteSamples_includesUnlabelledAndSkipsIncomplete() {
        List<VoteRow> v = new ArrayList<>(votes);
        v.add(new VoteRow(9999, 500, "a:8b", "v1.0", "TP", 80));          // only one model → skipped
        List<Voter> voters = List.of(new Voter("a:8b", "v1.0"), new Voter("b:14b", "v1.0"));
        List<EnsembleSample> c = EnsembleDataset.completeVoteSamples(v, voters,
            Map.of(1L, new FindingInfo(1, "SEMGREP", "netbox")));
        assertEquals(200, c.size());
        assertNull(c.get(0).truth());
        assertEquals("netbox", c.get(0).repository());
        assertEquals(1, c.get(0).findingId());
        assertEquals(200, c.get(c.size() - 1).findingId());
    }

    @Test
    void apply_labelledGetOutOfFoldPrediction_unlabelledGetFittedPrediction() {
        EnsembleAnalysis.Result r = analyse(votes);
        String method = Methods.CORRELATION_AWARE;
        List<EnsembleSample> candidates = EnsembleDataset.completeVoteSamples(votes, r.dataset().voters(), Map.of());
        List<EnsembleApplier.Applied> applied = EnsembleApplier.apply(r, method, candidates);
        assertEquals(200, applied.size());

        EnsembleAnalysis.MethodResult mr = r.method(method);
        for (int i = 0; i < r.dataset().samples().size(); i++) {
            long id = r.dataset().samples().get(i).findingId();
            EnsembleApplier.Applied a = applied.stream().filter(x -> x.findingId() == id).findFirst().orElseThrow();
            assertTrue(a.labelled());
            assertEquals(mr.predictions()[i].verdict(), a.verdict(), "labelled finding keeps its held-out verdict");
            assertArrayEquals(mr.predictions()[i].scores(), a.scores(), 0.0);
        }
        // Saved verdicts on labelled findings reproduce the cross-validated metrics exactly
        List<Verdict> t = new ArrayList<>(), p = new ArrayList<>();
        for (EnsembleSample s : r.dataset().samples()) {
            t.add(s.truth());
            p.add(applied.stream().filter(x -> x.findingId() == s.findingId()).findFirst().orElseThrow().verdict());
        }
        assertEquals(mr.metrics().mcc(), ClassificationMetrics.of(t, p).mcc(), 1e-12);

        // Unlabelled: prediction of the method fitted on all labelled findings
        Methods.CorrelationAwareVote fitted = new Methods.CorrelationAwareVote();
        fitted.fit(r.dataset().samples());
        for (EnsembleApplier.Applied a : applied) {
            if (a.labelled()) continue;
            EnsembleSample s = candidates.stream().filter(c -> c.findingId() == a.findingId()).findFirst().orElseThrow();
            assertArrayEquals(fitted.predict(s).scores(), a.scores(), 1e-12);
        }
        assertEquals(80, applied.stream().filter(a -> !a.labelled()).count());
    }

    @Test
    void apply_softVote_scoresOnlyFindingsThatHaveTokenProbabilities() {
        // 100 labelled findings with probabilities, plus 30 unreviewed ones: 20 with, 10 without
        Random rnd = new Random(5);
        List<VoteRow> v = new ArrayList<>();
        List<TruthRow> t = new ArrayList<>();
        long rid = 1;
        for (long id = 1; id <= 130; id++) {
            boolean tp = rnd.nextDouble() < 0.3;
            if (id <= 100) t.add(new TruthRow(id, id, tp ? "TP" : "FP"));
            boolean noProbs = id > 120;
            String good = tp ? "0.80,0.15,0.05" : "0.15,0.80,0.05";
            String noisy = rnd.nextBoolean() ? "0.99,0.005,0.005" : "0.005,0.99,0.005";
            v.add(new VoteRow(rid++, id, "a:8b", "v1.0", tp ? "TP" : "FP", 80, noProbs ? null : good));
            v.add(new VoteRow(rid++, id, "b:14b", "v1.0", rnd.nextBoolean() ? "TP" : "FP", 80, noProbs ? null : noisy));
        }
        EnsembleDataset d = EnsembleDataset.build(v, t, Map.of(), x -> true, false);
        assertTrue(d.hasProbabilities(), "every labelled finding has probabilities");
        EnsembleAnalysis.Result r = EnsembleAnalysis.run(d, new EnsembleAnalysis.Options(5, 42, 0.1, 100));
        List<EnsembleSample> candidates = EnsembleDataset.completeVoteSamples(v, d.voters(), Map.of());
        assertEquals(130, candidates.size());

        List<EnsembleApplier.Applied> applied = EnsembleApplier.apply(r, Methods.SOFT_VOTE, candidates);
        assertEquals(120, applied.size(), "the 10 findings without token probabilities are skipped");
        assertTrue(applied.stream().noneMatch(a -> a.findingId() > 120));
        assertEquals(100, applied.stream().filter(EnsembleApplier.Applied::labelled).count());

        // the hard-vote method needs no probabilities and covers all 130
        assertEquals(130, EnsembleApplier.apply(r, Methods.CORRELATION_AWARE, candidates).size());
    }

    @Test
    void apply_rejectsNonEnsembleMethod() {
        EnsembleAnalysis.Result r = analyse(votes);
        List<EnsembleSample> c = EnsembleDataset.completeVoteSamples(votes, r.dataset().voters(), Map.of());
        assertThrows(IllegalArgumentException.class, () -> EnsembleApplier.apply(r, "Always FP (baseline)", c));
        assertThrows(IllegalArgumentException.class, () -> EnsembleApplier.apply(r, r.bestSingleName(), c));
    }

    @Test
    void savedEnsembleResults_areNeverVoters() {
        List<VoteRow> v = new ArrayList<>(votes);
        long rid = 100_000;
        for (long id = 1; id <= 200; id++)
            v.add(new VoteRow(rid++, id, "ensemble/correlation(a:8b@v1.0 + b:14b@v1.0)", EnsembleApplier.PROMPT_VERSION, "TP", 90));
        EnsembleDataset d = EnsembleDataset.build(v, truths, Map.of(), x -> true, false);
        assertEquals(List.of(new Voter("a:8b", "v1.0"), new Voter("b:14b", "v1.0")), d.voters());
        assertTrue(d.availableVoters().stream().noneMatch(x -> x.promptVersion().equals("ensemble")));
    }

    @Test
    void modelName_reasoningAndConfidence() {
        List<Voter> voters = List.of(new Voter("qwen3:4b", "v1.0"), new Voter("qwen3:14b", "v1.0"));
        assertEquals("ensemble/correlation(qwen3:4b@v1.0 + qwen3:14b@v1.0)",
            EnsembleApplier.modelName(Methods.CORRELATION_AWARE, voters));
        assertEquals("ensemble/soft(qwen3:4b@v1.0 + qwen3:14b@v1.0)",
            EnsembleApplier.modelName(Methods.SOFT_VOTE, voters));

        EnsembleApplier.Applied a = new EnsembleApplier.Applied(7, TP, new double[] {0.62, 0.30, 0.08},
            new Verdict[] {TP, FP}, false, "netbox", "SEMGREP");
        assertEquals(62, a.confidence());
        assertEquals(0.62, a.tpScore(), 1e-12);
        String text = EnsembleApplier.reasoning(a, voters, Methods.CORRELATION_AWARE, 682);
        assertTrue(text.startsWith("TP score 0.62 (for ranking, not a probability)."), text);
        assertTrue(text.contains("qwen3:4b@v1.0 = TP, qwen3:14b@v1.0 = FP"), text);
        assertTrue(text.contains("682 manually labelled"), text);
        assertFalse(text.contains("held out"));
    }
}
