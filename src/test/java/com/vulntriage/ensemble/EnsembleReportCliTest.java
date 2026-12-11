package com.vulntriage.ensemble;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.vulntriage.repository.sqlite.SQLiteEnsembleDataReader;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.Statement;
import java.util.HexFormat;
import java.util.Random;

import static org.junit.jupiter.api.Assertions.*;

/** End to end: a real SQLite file → CLI → report files, with the database left untouched. */
class EnsembleReportCliTest {

    @TempDir
    Path tmp;

    private Path createDb(int findings) throws Exception {
        Path db = tmp.resolve("project.db");
        try (Connection c = DriverManager.getConnection("jdbc:sqlite:" + db);
             Statement st = c.createStatement()) {
            st.execute("CREATE TABLE repositories (id INTEGER PRIMARY KEY, name TEXT)");
            st.execute("CREATE TABLE findings (id INTEGER PRIMARY KEY, repository_id INTEGER, source TEXT)");
            st.execute("CREATE TABLE manual_reviews (id INTEGER PRIMARY KEY, finding_id INTEGER, verdict TEXT)");
            st.execute("CREATE TABLE llm_results (id INTEGER PRIMARY KEY, finding_id INTEGER, llm_verdict TEXT, "
                + "confidence INTEGER, model_used TEXT, prompt_version TEXT)");
            st.execute("INSERT INTO repositories VALUES (1, 'repo, with comma')");
            Random rnd = new Random(1);
            String[] v = {"TP", "FP", "REVIEW"};
            try (PreparedStatement f = c.prepareStatement("INSERT INTO findings VALUES (?, 1, 'SEMGREP')");
                 PreparedStatement m = c.prepareStatement("INSERT INTO manual_reviews (finding_id, verdict) VALUES (?, ?)");
                 PreparedStatement l = c.prepareStatement("INSERT INTO llm_results (finding_id, llm_verdict, confidence, "
                     + "model_used, prompt_version) VALUES (?, ?, 80, ?, 'v1.0')")) {
                for (int i = 1; i <= findings; i++) {
                    String truth = rnd.nextDouble() < 0.75 ? "FP" : rnd.nextDouble() < 0.7 ? "TP" : "REVIEW";
                    f.setInt(1, i); f.executeUpdate();
                    m.setInt(1, i); m.setString(2, truth); m.executeUpdate();
                    String[] models = {"good:14b", "ok:8b", "weak:3b"};
                    double[] skill = {0.85, 0.6, 0.4};
                    for (int k = 0; k < models.length; k++) {
                        l.setInt(1, i);
                        l.setString(2, rnd.nextDouble() < skill[k] ? truth : v[rnd.nextInt(3)]);
                        l.setString(3, models[k]);
                        l.executeUpdate();
                    }
                }
            }
        }
        return db;
    }

    private static String sha256(Path p) throws Exception {
        return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(Files.readAllBytes(p)));
    }

    private int run(ByteArrayOutputStream out, ByteArrayOutputStream err, String... args) {
        return EnsembleReportCli.run(args, new PrintStream(out, true, StandardCharsets.UTF_8),
            new PrintStream(err, true, StandardCharsets.UTF_8));
    }

    @Test
    void cli_writesReportCsvJson_andLeavesDatabaseUnchanged() throws Exception {
        Path db = createDb(240);
        String before = sha256(db);
        Path outDir = tmp.resolve("out dir");   // space in the path on purpose
        ByteArrayOutputStream out = new ByteArrayOutputStream(), err = new ByteArrayOutputStream();

        int code = run(out, err, "--db", db.toString(), "--out", outDir.toString(), "--bootstrap", "200");

        assertEquals(0, code, err.toString(StandardCharsets.UTF_8));
        assertEquals(before, sha256(db), "database file must not be modified");
        assertFalse(Files.exists(tmp.resolve("project.db-wal")) && Files.size(tmp.resolve("project.db-wal")) > 0,
            "no WAL writes");

        String html = Files.readString(outDir.resolve(EnsembleReportWriter.HTML));
        assertTrue(html.startsWith("<!doctype html>"));
        assertTrue(html.contains("good:14b @ v1.0"));
        assertTrue(html.contains("Correlation-aware vote"));
        assertTrue(html.contains("Do the models make the same mistakes?"));
        assertTrue(html.contains("Safe auto-close"));
        assertTrue(html.contains("<svg"));
        assertFalse(html.contains("http://") || html.contains("https://"), "report must be self-contained");
        assertTrue(html.contains("Model size"), "3 sizes → size chart");

        String csv = Files.readString(outDir.resolve(EnsembleReportWriter.CSV));
        String[] lines = csv.split("\r\n");
        assertEquals(241, lines.length);
        assertTrue(lines[1].contains("\"repo, with comma\""), "CSV quoting");

        JsonNode json = new ObjectMapper().readTree(outDir.resolve(EnsembleReportWriter.JSON).toFile());
        assertEquals(240, json.path("data").path("findingsUsed").asInt());
        assertEquals(1 + 3 + 1, json.path("methods").size());
        assertFalse(json.path("softVoteAvailable").asBoolean(), "this database has no token probabilities");
        assertEquals(3, json.path("voterAgreement").size());
        assertEquals("good:14b @ v1.0", json.path("bestSingleModel").asText());

        String console = out.toString(StandardCharsets.UTF_8);
        for (char ch : console.toCharArray()) assertTrue(ch < 128, "console output must be ASCII: " + ch);
        assertTrue(console.contains("Best ensemble:"));
    }

    @Test
    void cli_databaseWithTokenProbabilities_addsTheSoftVote() throws Exception {
        Path db = tmp.resolve("probs.db");
        try (Connection c = DriverManager.getConnection("jdbc:sqlite:" + db); Statement st = c.createStatement()) {
            st.execute("CREATE TABLE findings (id INTEGER PRIMARY KEY, repository_id INTEGER, source TEXT)");
            st.execute("CREATE TABLE manual_reviews (id INTEGER PRIMARY KEY, finding_id INTEGER, verdict TEXT)");
            st.execute("CREATE TABLE llm_results (id INTEGER PRIMARY KEY, finding_id INTEGER, llm_verdict TEXT, "
                + "confidence INTEGER, model_used TEXT, prompt_version TEXT, verdict_probs TEXT)");
            Random rnd = new Random(2);
            try (PreparedStatement f = c.prepareStatement("INSERT INTO findings VALUES (?, 1, 'SEMGREP')");
                 PreparedStatement m = c.prepareStatement("INSERT INTO manual_reviews (finding_id, verdict) VALUES (?, ?)");
                 PreparedStatement l = c.prepareStatement("INSERT INTO llm_results (finding_id, llm_verdict, confidence, "
                     + "model_used, prompt_version, verdict_probs) VALUES (?, ?, 80, ?, 'v1.0', ?)")) {
                for (int i = 1; i <= 150; i++) {
                    boolean tp = rnd.nextDouble() < 0.3;
                    f.setInt(1, i); f.executeUpdate();
                    m.setInt(1, i); m.setString(2, tp ? "TP" : "FP"); m.executeUpdate();
                    for (String model : new String[] {"good:14b", "noisy:3b"}) {
                        boolean good = model.startsWith("good");
                        boolean says = good ? (rnd.nextDouble() < 0.85 ? tp : !tp) : rnd.nextBoolean();
                        double p = good ? 0.8 : 0.99;
                        l.setInt(1, i); l.setString(2, says ? "TP" : "FP"); l.setString(3, model);
                        l.setString(4, says ? String.format(java.util.Locale.ROOT, "%.3f,%.3f,0.010", p, 0.99 - p)
                                            : String.format(java.util.Locale.ROOT, "%.3f,%.3f,0.010", 0.99 - p, p));
                        l.executeUpdate();
                    }
                }
            }
        }
        ByteArrayOutputStream out = new ByteArrayOutputStream(), err = new ByteArrayOutputStream();
        int code = run(out, err, "--db", db.toString(), "--out", tmp.resolve("o2").toString(), "--bootstrap", "100");
        assertEquals(0, code, err.toString(StandardCharsets.UTF_8));
        JsonNode json = new ObjectMapper().readTree(tmp.resolve("o2").resolve(EnsembleReportWriter.JSON).toFile());
        assertTrue(json.path("softVoteAvailable").asBoolean());
        assertEquals(150, json.path("findingsWithTokenProbabilities").asInt());
        assertEquals(1 + 2 + 2, json.path("methods").size());
        assertTrue(out.toString(StandardCharsets.UTF_8).contains("Calibrated soft vote"));
        assertTrue(json.path("voters").get(0).has("softVoteTrust"));
        String html = Files.readString(tmp.resolve("o2").resolve(EnsembleReportWriter.HTML));
        assertTrue(html.contains("Soft-vote trust"));
    }

    @Test
    void cli_modelFilterAndList() throws Exception {
        Path db = createDb(60);
        ByteArrayOutputStream out = new ByteArrayOutputStream(), err = new ByteArrayOutputStream();
        assertEquals(0, run(out, err, "--db", db.toString(), "--list"));
        assertTrue(out.toString(StandardCharsets.UTF_8).contains("ok:8b@v1.0"));

        out.reset();
        int code = run(out, err, "--db=" + db, "--models", "good:14b,ok:8b", "--out", tmp.resolve("o").toString(),
            "--bootstrap", "100");
        assertEquals(0, code, err.toString(StandardCharsets.UTF_8));
        assertFalse(out.toString(StandardCharsets.UTF_8).contains("weak:3b"));
    }

    @Test
    void cli_errorsAreReportedNotThrown() throws Exception {
        ByteArrayOutputStream out = new ByteArrayOutputStream(), err = new ByteArrayOutputStream();
        assertEquals(2, run(out, err));                                         // missing --db
        assertEquals(2, run(out, err, "--db", tmp.resolve("missing.db").toString()));
        assertEquals(2, run(out, err, "--db", "x", "--folds", "abc"));
        assertEquals(2, run(out, err, "--bogus"));
        assertEquals(0, run(out, err, "--help"));

        Path db = createDb(30);
        err.reset();
        assertEquals(1, run(out, err, "--db", db.toString(), "--models", "good:14b"));
        assertTrue(err.toString(StandardCharsets.UTF_8).contains("at least 2 models"));

        Path notVt = tmp.resolve("other.db");
        try (Connection c = DriverManager.getConnection("jdbc:sqlite:" + notVt); Statement st = c.createStatement()) {
            st.execute("CREATE TABLE t (x)");
        }
        err.reset();
        assertEquals(1, run(out, err, "--db", notVt.toString()));
        assertTrue(err.toString(StandardCharsets.UTF_8).contains("Not a VulnTriage project database"));
    }

    @Test
    void reader_cannotWrite() throws Exception {
        Path db = createDb(5);
        try (SQLiteEnsembleDataReader r = new SQLiteEnsembleDataReader(db)) {
            assertEquals(15, r.readVotes().size());
            assertEquals(5, r.readGroundTruth().size());
            assertEquals("repo, with comma", r.readFindingInfo().get(1L).repository());
        }
        // A connection opened the same way rejects writes
        org.sqlite.SQLiteConfig cfg = new org.sqlite.SQLiteConfig();
        cfg.setReadOnly(true);
        try (Connection c = cfg.createConnection("jdbc:sqlite:" + db); Statement st = c.createStatement()) {
            assertThrows(java.sql.SQLException.class, () -> st.execute("DELETE FROM findings"));
        }
    }
}
