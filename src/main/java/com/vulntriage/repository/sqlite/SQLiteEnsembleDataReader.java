package com.vulntriage.repository.sqlite;

import com.vulntriage.repository.api.EnsembleDataReader;
import org.sqlite.SQLiteConfig;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * Reads ensemble data from a VulnTriage project database. Only SELECT statements are run.
 *
 * <p>Two modes:
 * <ul>
 *   <li>{@link #SQLiteEnsembleDataReader()} — inside the app: uses the shared
 *       {@link SQLiteConnection} of the open project ({@code synchronized(conn)}, never closed here).</li>
 *   <li>{@link #SQLiteEnsembleDataReader(Path)} — for a database file that is not the open
 *       project (command line, tests): opens its own <b>read-only</b> connection, so it can
 *       never modify the file; {@link #close()} closes it.</li>
 * </ul>
 */
public class SQLiteEnsembleDataReader implements EnsembleDataReader {

    private final Connection conn;
    private final boolean ownsConnection;

    /** Uses the open project's shared connection. */
    public SQLiteEnsembleDataReader() {
        this.conn = SQLiteConnection.getInstance().getConnection();
        this.ownsConnection = false;
        requireTables("llm_results", "manual_reviews", "findings");
    }

    /** Opens {@code dbFile} through a separate read-only connection. */
    public SQLiteEnsembleDataReader(Path dbFile) {
        this.ownsConnection = true;
        if (!Files.isRegularFile(dbFile)) {
            throw new IllegalArgumentException("Database file not found: " + dbFile.toAbsolutePath());
        }
        try {
            SQLiteConfig config = new SQLiteConfig();
            config.setReadOnly(true);
            this.conn = config.createConnection("jdbc:sqlite:" + dbFile.toAbsolutePath());
        } catch (SQLException e) {
            throw new IllegalStateException("Cannot open database read-only: " + dbFile.toAbsolutePath()
                + " (" + e.getMessage() + ")", e);
        }
        requireTables("llm_results", "manual_reviews", "findings");
    }

    @Override
    public List<VoteRow> readVotes() {
        // Databases created before token probabilities were recorded have no verdict_probs column
        String probsColumn = columnExists("llm_results", "verdict_probs") ? "l.verdict_probs" : "NULL";
        String sql = """
            SELECT l.id, l.finding_id, l.model_used, l.prompt_version, l.llm_verdict, l.confidence,
                   %s
            FROM llm_results l
            JOIN findings f ON f.id = l.finding_id
            ORDER BY l.id
            """.formatted(probsColumn);
        List<VoteRow> rows = new ArrayList<>();
        synchronized (conn) {
            try (PreparedStatement ps = conn.prepareStatement(sql);
                 ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    rows.add(new VoteRow(rs.getLong(1), rs.getLong(2), rs.getString(3), rs.getString(4),
                        rs.getString(5), rs.getInt(6), rs.getString(7)));
                }
            } catch (SQLException e) {
                throw new IllegalStateException("Failed to read LLM results: " + e.getMessage(), e);
            }
        }
        return rows;
    }

    @Override
    public List<TruthRow> readGroundTruth() {
        String sql = """
            SELECT m.id, m.finding_id, m.verdict
            FROM manual_reviews m
            JOIN findings f ON f.id = m.finding_id
            ORDER BY m.id
            """;
        List<TruthRow> rows = new ArrayList<>();
        synchronized (conn) {
            try (PreparedStatement ps = conn.prepareStatement(sql);
                 ResultSet rs = ps.executeQuery()) {
                while (rs.next()) rows.add(new TruthRow(rs.getLong(1), rs.getLong(2), rs.getString(3)));
            } catch (SQLException e) {
                throw new IllegalStateException("Failed to read manual reviews: " + e.getMessage(), e);
            }
        }
        return rows;
    }

    @Override
    public Map<Long, FindingInfo> readFindingInfo() {
        boolean hasRepos = tableExists("repositories");
        String sql = hasRepos
            ? "SELECT f.id, f.source, r.name FROM findings f LEFT JOIN repositories r ON r.id = f.repository_id"
            : "SELECT f.id, f.source, NULL FROM findings f";
        Map<Long, FindingInfo> map = new HashMap<>();
        synchronized (conn) {
            try (PreparedStatement ps = conn.prepareStatement(sql);
                 ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    long id = rs.getLong(1);
                    map.put(id, new FindingInfo(id, rs.getString(2), rs.getString(3)));
                }
            } catch (SQLException e) {
                throw new IllegalStateException("Failed to read findings: " + e.getMessage(), e);
            }
        }
        return map;
    }

    @Override
    public void close() {
        if (!ownsConnection) return;   // the shared app connection is not ours to close
        try {
            conn.close();
        } catch (SQLException ignored) {
            // read-only connection: nothing to flush
        }
    }

    private void requireTables(String... names) {
        for (String t : names) {
            if (!tableExists(t)) {
                close();
                throw new IllegalArgumentException("Not a VulnTriage project database (missing table '" + t + "')");
            }
        }
    }

    private boolean columnExists(String table, String column) {
        synchronized (conn) {
            try (PreparedStatement ps = conn.prepareStatement("PRAGMA table_info(" + table + ")");
                 ResultSet rs = ps.executeQuery()) {
                while (rs.next()) if (column.equalsIgnoreCase(rs.getString("name"))) return true;
                return false;
            } catch (SQLException e) {
                throw new IllegalStateException("Cannot read database schema: " + e.getMessage(), e);
            }
        }
    }

    private boolean tableExists(String name) {
        synchronized (conn) {
            try (PreparedStatement ps = conn.prepareStatement(
                    "SELECT 1 FROM sqlite_master WHERE type='table' AND name=?")) {
                ps.setString(1, name);
                try (ResultSet rs = ps.executeQuery()) {
                    return rs.next();
                }
            } catch (SQLException e) {
                throw new IllegalStateException("Cannot read database schema: " + e.getMessage(), e);
            }
        }
    }
}
