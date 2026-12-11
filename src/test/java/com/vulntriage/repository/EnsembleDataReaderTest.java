package com.vulntriage.repository;

import com.vulntriage.domain.Finding;
import com.vulntriage.domain.LlmResult;
import com.vulntriage.domain.enums.ScannerType;
import com.vulntriage.domain.enums.Severity;
import com.vulntriage.domain.enums.Verdict;
import com.vulntriage.repository.api.EnsembleDataReader;
import com.vulntriage.repository.sqlite.SQLiteConnection;
import com.vulntriage.repository.sqlite.SQLiteEnsembleDataReader;
import com.vulntriage.repository.sqlite.SQLiteFindingRepository;
import com.vulntriage.repository.sqlite.SQLiteLlmResultRepository;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.time.LocalDateTime;
import java.util.List;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;

/** The in-app ensemble reader works over the shared project connection and never closes it. */
class EnsembleDataReaderTest {

    static {
        System.setProperty("vulntriage.db.url", "jdbc:sqlite::memory:");
    }

    private long findingId;
    private final String modelA = "ens-a-" + UUID.randomUUID();
    private final String modelB = "ens-b-" + UUID.randomUUID();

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
        f.setRuleId("ensemble.test");
        f.setFilePath("app/views.py");
        f.setLineNumber(1);
        f.setSeverity(Severity.WARNING);
        f.setCategory("xss");
        f.setMessage("test");
        f.setFingerprint("ens-test-" + UUID.randomUUID());
        new SQLiteFindingRepository().save(f);
        findingId = f.getId();

        try (PreparedStatement ps = conn.prepareStatement(
                "INSERT INTO manual_reviews (finding_id, verdict, reviewed_at) VALUES (?, 'TP', ?)")) {
            ps.setLong(1, findingId);
            ps.setString(2, LocalDateTime.now().toString());
            ps.executeUpdate();
        }
        SQLiteLlmResultRepository llm = new SQLiteLlmResultRepository();
        llm.save(result(modelA, Verdict.TP));
        llm.save(result(modelB, Verdict.FP));
    }

    /** The in-memory DB is shared by all test classes: remove our rows so FK checks elsewhere are unaffected. */
    @AfterEach
    void cleanup() throws Exception {
        Connection conn = SQLiteConnection.getInstance().getConnection();
        for (String sql : List.of("DELETE FROM llm_results WHERE finding_id = ?",
                                  "DELETE FROM manual_reviews WHERE finding_id = ?",
                                  "DELETE FROM findings WHERE id = ?")) {
            try (PreparedStatement ps = conn.prepareStatement(sql)) {
                ps.setLong(1, findingId);
                ps.executeUpdate();
            }
        }
    }

    private LlmResult result(String model, Verdict v) {
        LlmResult r = new LlmResult();
        r.setFindingId(findingId);
        r.setEvaluationRunId(1L);
        r.setLlmVerdict(v);
        r.setConfidence(70);
        r.setModelUsed(model);
        r.setPromptVersion("v1.0");
        r.setCreatedAt(LocalDateTime.now());
        return r;
    }

    @Test
    void sharedReader_readsProjectData_andCloseLeavesConnectionOpen() throws Exception {
        List<EnsembleDataReader.VoteRow> votes;
        List<EnsembleDataReader.TruthRow> truths;
        try (EnsembleDataReader reader = new SQLiteEnsembleDataReader()) {
            votes = reader.readVotes();
            truths = reader.readGroundTruth();
            assertEquals("test-repo", reader.readFindingInfo().get(findingId).repository());
        }
        assertFalse(SQLiteConnection.getInstance().getConnection().isClosed(),
            "closing the in-app reader must not close the shared connection");

        assertTrue(votes.stream().anyMatch(v -> v.findingId() == findingId && v.model().equals(modelA)
            && v.verdict().equals("TP")));
        assertTrue(votes.stream().anyMatch(v -> v.findingId() == findingId && v.model().equals(modelB)
            && v.verdict().equals("FP")));
        assertTrue(truths.stream().anyMatch(t -> t.findingId() == findingId && t.verdict().equals("TP")));
    }
}
