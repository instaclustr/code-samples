package local.newsdemo;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.IOException;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;

/**
 * External vector-search backend backed by PostgreSQL + {@code pgvector} over standard JDBC.
 *
 * <p>Stores each window article as a row with a {@code vector(dim)} column and uses pgvector's cosine
 * distance operator ({@code <=>}) so {@code 1 - (embedding <=> query)} gives exact cosine similarity.
 * Table creation is deferred until the first {@link #upsert} so the embedding dimension is discovered
 * automatically from the model.
 */
public final class PgVectorWindowStore implements VectorWindowStore {

    private static final ObjectMapper MAPPER = JsonSerde.MAPPER;

    private final String jdbcUrl;
    private final String user;
    private final String password;
    private final String table;
    private final int candidateLimit;

    private Connection conn;
    private boolean tableReady;

    public PgVectorWindowStore(String jdbcUrl, String user, String password, String table, int candidateLimit) {
        this.jdbcUrl = jdbcUrl;
        this.user = user;
        this.password = password;
        this.table = sanitizeIdentifier(table);
        this.candidateLimit = candidateLimit;
    }

    @Override
    public String backendName() {
        return "pgvector";
    }

    @Override
    public SearchResult search(float[] query, long sinceEpochMs, double minSimilarity, String excludeArticleId) {
        if (!tableReady) {
            return new SearchResult(List.of(), 0.0, null, 0);
        }
        String vecLiteral = toVectorLiteral(query);
        String sql = "SELECT article_id, event_time_ms, emitted_as_breaking, item_json, "
            + "1 - (embedding <=> ?::vector) AS similarity "
            + "FROM " + table + " "
            + "WHERE event_time_ms >= ? AND article_id <> ? "
            + "ORDER BY embedding <=> ?::vector "
            + "LIMIT ?";
        List<SearchResult.Neighbor> matches = new ArrayList<>();
        double bestSim = 0.0;
        String bestMatchId = null;
        int candidates = 0;

        try (PreparedStatement ps = connection().prepareStatement(sql)) {
            ps.setString(1, vecLiteral);
            ps.setLong(2, sinceEpochMs);
            ps.setString(3, excludeArticleId);
            ps.setString(4, vecLiteral);
            ps.setInt(5, candidateLimit);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    candidates++;
                    String articleId = rs.getString(1);
                    long eventTimeMs = rs.getLong(2);
                    boolean emitted = rs.getBoolean(3);
                    String itemJson = rs.getString(4);
                    double sim = rs.getDouble(5);
                    if (sim > bestSim) {
                        bestSim = sim;
                        bestMatchId = articleId;
                    }
                    if (sim >= minSimilarity) {
                        NewsItem item = MAPPER.readValue(itemJson, NewsItem.class);
                        WindowedArticle wa = new WindowedArticle(item, new float[0], eventTimeMs, emitted);
                        matches.add(new SearchResult.Neighbor(wa, sim));
                    }
                }
            }
            return new SearchResult(matches, bestSim, bestMatchId, candidates);
        } catch (SQLException | IOException e) {
            throw new IllegalStateException("pgvector search failed: " + e.getMessage(), e);
        }
    }

    @Override
    public void upsert(WindowedArticle article) {
        ensureTable(article.embedding().length);
        String sql = "INSERT INTO " + table
            + " (article_id, event_time_ms, emitted_as_breaking, item_json, embedding) "
            + "VALUES (?, ?, ?, ?, ?::vector) "
            + "ON CONFLICT (article_id) DO UPDATE SET "
            + "event_time_ms = EXCLUDED.event_time_ms, "
            + "emitted_as_breaking = EXCLUDED.emitted_as_breaking, "
            + "item_json = EXCLUDED.item_json, "
            + "embedding = EXCLUDED.embedding";
        try (PreparedStatement ps = connection().prepareStatement(sql)) {
            ps.setString(1, article.item().articleId());
            ps.setLong(2, article.eventTimeMs());
            ps.setBoolean(3, article.emittedAsBreaking());
            ps.setString(4, MAPPER.writeValueAsString(article.item()));
            ps.setString(5, toVectorLiteral(article.embedding()));
            ps.executeUpdate();
        } catch (SQLException | IOException e) {
            throw new IllegalStateException("pgvector upsert failed: " + e.getMessage(), e);
        }
    }

    @Override
    public void markEmitted(String articleId) {
        if (!tableReady) {
            return;
        }
        String sql = "UPDATE " + table + " SET emitted_as_breaking = TRUE WHERE article_id = ?";
        try (PreparedStatement ps = connection().prepareStatement(sql)) {
            ps.setString(1, articleId);
            ps.executeUpdate();
        } catch (SQLException e) {
            throw new IllegalStateException("pgvector markEmitted failed: " + e.getMessage(), e);
        }
    }

    @Override
    public void evictOlderThan(long cutoffEpochMs) {
        if (!tableReady) {
            return;
        }
        String sql = "DELETE FROM " + table + " WHERE event_time_ms < ?";
        try (PreparedStatement ps = connection().prepareStatement(sql)) {
            ps.setLong(1, cutoffEpochMs);
            ps.executeUpdate();
        } catch (SQLException e) {
            throw new IllegalStateException("pgvector evict failed: " + e.getMessage(), e);
        }
    }

    /** Drops the backing table. Used by tests and cleanup; the next upsert recreates it. */
    public void dropTable() {
        try (Statement st = connection().createStatement()) {
            st.execute("DROP TABLE IF EXISTS " + table);
            tableReady = false;
        } catch (SQLException e) {
            throw new IllegalStateException("pgvector dropTable failed: " + e.getMessage(), e);
        }
    }

    @Override
    public void close() {
        if (conn != null) {
            try {
                conn.close();
            } catch (SQLException ignored) {
                // best effort
            }
            conn = null;
        }
    }

    // ----- internals -----

    private Connection connection() throws SQLException {
        if (conn == null || conn.isClosed()) {
            conn = DriverManager.getConnection(jdbcUrl, user, password);
        }
        return conn;
    }

    private void ensureTable(int dimension) {
        if (tableReady) {
            return;
        }
        try (Statement st = connection().createStatement()) {
            st.execute("CREATE EXTENSION IF NOT EXISTS vector");
            st.execute("CREATE TABLE IF NOT EXISTS " + table + " ("
                + "article_id TEXT PRIMARY KEY, "
                + "event_time_ms BIGINT NOT NULL, "
                + "emitted_as_breaking BOOLEAN NOT NULL DEFAULT FALSE, "
                + "item_json TEXT NOT NULL, "
                + "embedding vector(" + dimension + ") NOT NULL"
                + ")");
            st.execute("CREATE INDEX IF NOT EXISTS " + table + "_time_idx ON " + table + " (event_time_ms)");
            tableReady = true;
        } catch (SQLException e) {
            throw new IllegalStateException("pgvector ensureTable failed: " + e.getMessage(), e);
        }
    }

    private static String toVectorLiteral(float[] v) {
        StringBuilder sb = new StringBuilder(v.length * 10 + 2);
        sb.append('[');
        for (int i = 0; i < v.length; i++) {
            if (i > 0) {
                sb.append(',');
            }
            sb.append(v[i]);
        }
        sb.append(']');
        return sb.toString();
    }

    private static String sanitizeIdentifier(String raw) {
        String cleaned = raw.replaceAll("[^A-Za-z0-9_]", "_").toLowerCase();
        if (cleaned.isEmpty() || Character.isDigit(cleaned.charAt(0))) {
            cleaned = "t_" + cleaned;
        }
        // PostgreSQL caps identifiers at 63 bytes; leave room for the _time_idx suffix.
        return cleaned.length() > 54 ? cleaned.substring(0, 54) : cleaned;
    }
}
