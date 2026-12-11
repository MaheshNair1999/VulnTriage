package com.vulntriage.repository;

import com.vulntriage.domain.Finding;
import com.vulntriage.domain.LlmResult;
import com.vulntriage.domain.enums.ScannerType;
import com.vulntriage.domain.enums.Severity;
import com.vulntriage.domain.enums.Verdict;
import com.vulntriage.repository.sqlite.SQLiteConnection;
import com.vulntriage.repository.sqlite.SQLiteFindingRepository;
import com.vulntriage.repository.sqlite.SQLiteLlmResultRepository;
import org.junit.jupiter.api.*;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.time.LocalDateTime;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Model-aware lookup/delete — several models must be able to triage the same finding
 * with the same prompt version without one model's results hiding or deleting another's.
 */
class LlmResultRepositoryTest {

    static {
        System.setProperty("vulntriage.db.url", "jdbc:sqlite::memory:");
    }

    private SQLiteLlmResultRepository llmRepo;
    private long findingId;

    @BeforeEach
    void setup() throws Exception {
        Connection conn = SQLiteConnection.getInstance().getConnection();
        try (PreparedStatement ps = conn.prepareStatement(
                "INSERT OR IGNORE INTO repositories (id, name, local_path, created_at) VALUES (1, 'test-repo', '/tmp/test', ?)")) {
            ps.setString(1, LocalDateTime.now().toString());
            ps.executeUpdate();
        }
        try (PreparedStatement ps = conn.prepareStatement(
                "INSERT OR IGNORE INTO scan_runs (id, repository_id, scanner_type, started_at, status, findings_count) "
                + "VALUES (1, 1, 'SEMGREP', ?, 'COMPLETE', 0)")) {
            ps.setString(1, LocalDateTime.now().toString());
            ps.executeUpdate();
        }
        try (PreparedStatement ps = conn.prepareStatement(
                "INSERT OR IGNORE INTO evaluation_runs (id, name, description, created_at) VALUES (1, 'test-run', 'test', ?)")) {
            ps.setString(1, LocalDateTime.now().toString());
            ps.executeUpdate();
        }
        Finding f = new Finding();
        f.setScanRunId(1L);
        f.setRepositoryId(1L);
        f.setSource(ScannerType.SEMGREP);
        f.setRuleId("python.django.xss.test-rule");
        f.setFilePath("app/views.py");
        f.setLineNumber(42);
        f.setSeverity(Severity.WARNING);
        f.setCategory("xss");
        f.setMessage("test");
        f.setFingerprint("llm-test-" + UUID.randomUUID());
        new SQLiteFindingRepository().save(f);
        findingId = f.getId();

        llmRepo = new SQLiteLlmResultRepository();
    }

    /** The in-memory DB is shared by all test classes: remove our rows so FK checks elsewhere are unaffected. */
    @AfterEach
    void cleanup() throws Exception {
        Connection conn = SQLiteConnection.getInstance().getConnection();
        for (String sql : new String[] {"DELETE FROM llm_results WHERE finding_id = ?",
                                        "DELETE FROM findings WHERE id = ?"}) {
            try (PreparedStatement ps = conn.prepareStatement(sql)) {
                ps.setLong(1, findingId);
                ps.executeUpdate();
            }
        }
    }

    private LlmResult result(String model, String version, Verdict verdict) {
        LlmResult r = new LlmResult();
        r.setFindingId(findingId);
        r.setEvaluationRunId(1L);
        r.setLlmVerdict(verdict);
        r.setConfidence(80);
        r.setModelUsed(model);
        r.setPromptVersion(version);
        r.setCreatedAt(LocalDateTime.now());
        return r;
    }

    @Test
    void findByModel_returnsOnlyThatModelsResult() {
        llmRepo.save(result("qwen3:8b",    "v2.0", Verdict.TP));
        llmRepo.save(result("llama3.1:8b", "v2.0", Verdict.FP));

        assertEquals(Verdict.TP, llmRepo.findByFindingIdPromptVersionAndModel(findingId, "v2.0", "qwen3:8b")
            .orElseThrow().getLlmVerdict());
        assertEquals(Verdict.FP, llmRepo.findByFindingIdPromptVersionAndModel(findingId, "v2.0", "llama3.1:8b")
            .orElseThrow().getLlmVerdict());
    }

    @Test
    void findByModel_otherModelOnly_returnsEmpty() {
        llmRepo.save(result("qwen3:8b", "v2.0", Verdict.TP));
        assertTrue(llmRepo.findByFindingIdPromptVersionAndModel(findingId, "v2.0", "gemma3:12b").isEmpty(),
            "A second model must not be skipped because another model already triaged the finding");
    }

    @Test
    void findByModel_differentPromptVersion_returnsEmpty() {
        llmRepo.save(result("qwen3:8b", "v1.0", Verdict.TP));
        assertTrue(llmRepo.findByFindingIdPromptVersionAndModel(findingId, "v2.0", "qwen3:8b").isEmpty());
    }

    @Test
    void verdictProbabilities_areStoredAndReadBack() {
        LlmResult with = result("qwen3:8b", "v1.0", Verdict.TP);
        with.setVerdictProbs(new double[] {0.9, 0.08, 0.02});
        llmRepo.save(with);
        llmRepo.save(result("llama3.1:8b", "v1.0", Verdict.FP));   // recorded without probabilities

        double[] back = llmRepo.findByFindingIdPromptVersionAndModel(findingId, "v1.0", "qwen3:8b")
            .orElseThrow().getVerdictProbs();
        assertArrayEquals(new double[] {0.9, 0.08, 0.02}, back, 1e-9);
        assertNull(llmRepo.findByFindingIdPromptVersionAndModel(findingId, "v1.0", "llama3.1:8b")
            .orElseThrow().getVerdictProbs(), "older / cloud results simply have no probabilities");
    }

    @Test
    void encodeDecodeProbs_roundTripAndRejectGarbage() {
        assertEquals("0.912000,0.080000,0.008000", LlmResult.encodeProbs(new double[] {0.912, 0.08, 0.008}));
        assertArrayEquals(new double[] {0.5, 0.25, 0.25}, LlmResult.decodeProbs("0.5, 0.25,0.25"), 0);
        assertNull(LlmResult.encodeProbs(null));
        assertNull(LlmResult.encodeProbs(new double[] {0.5, 0.5}), "needs one value per verdict");
        assertNull(LlmResult.encodeProbs(new double[] {Double.NaN, 0.5, 0.5}));
        assertNull(LlmResult.decodeProbs(null));
        assertNull(LlmResult.decodeProbs(""));
        assertNull(LlmResult.decodeProbs("a,b,c"));
        assertNull(LlmResult.decodeProbs("0.5,0.5"));
        assertNull(LlmResult.decodeProbs("-1,1,1"));
    }

    @Test
    void deleteByModel_leavesOtherModelsAndVersions() {
        llmRepo.save(result("qwen3:8b",    "v2.0", Verdict.TP));
        llmRepo.save(result("llama3.1:8b", "v2.0", Verdict.FP));
        llmRepo.save(result("qwen3:8b",    "v1.0", Verdict.REVIEW));

        llmRepo.deleteByFindingIdPromptVersionAndModel(findingId, "v2.0", "qwen3:8b");

        assertTrue(llmRepo.findByFindingIdPromptVersionAndModel(findingId, "v2.0", "qwen3:8b").isEmpty());
        assertTrue(llmRepo.findByFindingIdPromptVersionAndModel(findingId, "v2.0", "llama3.1:8b").isPresent());
        assertTrue(llmRepo.findByFindingIdPromptVersionAndModel(findingId, "v1.0", "qwen3:8b").isPresent());
    }
}
