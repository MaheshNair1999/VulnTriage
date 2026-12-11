package com.vulntriage.ensemble;

import com.vulntriage.repository.api.EnsembleDataReader.FindingInfo;
import com.vulntriage.repository.api.EnsembleDataReader.TruthRow;
import com.vulntriage.repository.api.EnsembleDataReader.VoteRow;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;
import java.util.OptionalDouble;

import static com.vulntriage.domain.enums.Verdict.*;
import static org.junit.jupiter.api.Assertions.*;

class EnsembleDatasetTest {

    private static VoteRow vote(long id, long finding, String model, String prompt, String verdict) {
        return new VoteRow(id, finding, model, prompt, verdict, 80);
    }

    @Test
    void build_keepsLatestVoteAndLatestReview_andOnlyCompleteCases() {
        List<VoteRow> votes = List.of(
            vote(1, 10, "a:7b", "v1.0", "FP"),
            vote(5, 10, "a:7b", "v1.0", "TP"),      // newer → wins
            vote(2, 10, "b:8b", "v1.0", "fp"),      // lower case accepted
            vote(3, 11, "a:7b", "v1.0", "TP"),      // b has no vote for 11 → excluded
            vote(4, 12, "a:7b", "v1.0", "BOGUS"),   // invalid → skipped
            vote(6, 12, "b:8b", "v1.0", "FP"),
            vote(7, 10, "mock", "v1.0", "FP"));     // mock ignored by default
        List<TruthRow> truth = List.of(
            new TruthRow(1, 10, "FP"), new TruthRow(2, 10, "TP"),  // latest review wins
            new TruthRow(3, 11, "FP"), new TruthRow(4, 12, "REVIEW"),
            new TruthRow(5, 99, "TP"));                            // nobody voted
        EnsembleDataset d = EnsembleDataset.build(votes, truth,
            Map.of(10L, new FindingInfo(10, "SEMGREP", "netbox")), v -> true, false);

        assertEquals(2, d.voters().size());
        assertEquals(1, d.samples().size());
        EnsembleSample s = d.samples().get(0);
        assertEquals(10, s.findingId());
        assertEquals(TP, s.truth());
        assertArrayEquals(new Object[] {TP, FP}, s.votes());
        assertEquals("netbox", s.repository());
        assertEquals(4, d.labelledFindings());
        assertEquals(3, d.excludedIncomplete());
        assertEquals(1, d.skippedInvalidRows());
        assertEquals(2, d.labelledCoverage().get(new Voter("a:7b", "v1.0")));
        assertFalse(d.availableVoters().contains(new Voter("mock", "v1.0")));
    }

    @Test
    void build_filterAndIncludeMock() {
        List<VoteRow> votes = List.of(vote(1, 1, "a:7b", "v1.0", "FP"), vote(2, 1, "a:7b", "v2.0", "TP"),
            vote(3, 1, "mock", "v1.0", "FP"));
        List<TruthRow> truth = List.of(new TruthRow(1, 1, "FP"));
        EnsembleDataset onlyV1 = EnsembleDataset.build(votes, truth, Map.of(),
            v -> v.promptVersion().equals("v1.0"), true);
        assertEquals(List.of(new Voter("a:7b", "v1.0"), new Voter("mock", "v1.0")), onlyV1.voters());
        assertEquals(3, onlyV1.availableVoters().size());
    }

    @Test
    void voter_parseAndSize() {
        assertEquals(new Voter("qwen3:8b", "v1.0"), Voter.parse("qwen3:8b@v1.0"));
        assertThrows(IllegalArgumentException.class, () -> Voter.parse("qwen3:8b"));
        assertEquals(OptionalDouble.of(14), new Voter("qwen3:14b", "v1.0").sizeBillions());
        assertEquals(OptionalDouble.of(8), new Voter("llama3.1:8b-instruct-q4_K_M", "v1.0").sizeBillions());
        assertEquals(OptionalDouble.of(2.5), new Voter("x:2.5b", "v1.0").sizeBillions());
        assertTrue(new Voter("gpt-4o", "v1.0").sizeBillions().isEmpty());
        assertTrue(new Voter("mistral:latest", "v1.0").sizeBillions().isEmpty());
        assertEquals("qwen3:8b @ v1.0", new Voter("qwen3:8b", "v1.0").id());
    }
}
