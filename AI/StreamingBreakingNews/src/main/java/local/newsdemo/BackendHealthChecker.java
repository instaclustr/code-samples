package local.newsdemo;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.Statement;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Lightweight preflight health checks for each vector search backend.
 *
 * <p>Used by {@link DemoRunController#start} to refuse starting a run when a required backend is
 * unreachable or misconfigured, and by {@link DemoDashboardServerMain} ({@code /api/backends/health}
 * and {@code /api/state}) to display live backend status in the Web GUI.
 */
public final class BackendHealthChecker {

    public static final List<String> ALL_BACKENDS = List.of("rocksdb", "qdrant", "pgvector", "opensearch");

    private static final HttpClient HTTP = HttpClient.newBuilder()
        .connectTimeout(Duration.ofSeconds(2))
        .build();

    private BackendHealthChecker() {}

    public record BackendHealth(String id, String label, boolean ok, String detail) {}

    public static Map<String, BackendHealth> checkAll() {
        Map<String, BackendHealth> results = new LinkedHashMap<>();
        for (String id : ALL_BACKENDS) {
            results.put(id, check(id));
        }
        return results;
    }

    /** Returns any required backends that are currently unhealthy for {@code selectedBackend}. */
    public static List<BackendHealth> checkRequiredFailures(String selectedBackend) {
        List<String> required = "all".equals(selectedBackend) ? ALL_BACKENDS : List.of(selectedBackend);
        List<BackendHealth> failures = new ArrayList<>();
        for (String id : required) {
            BackendHealth h = check(id);
            if (!h.ok()) {
                failures.add(h);
            }
        }
        return failures;
    }

    public static BackendHealth check(String backendId) {
        return switch (backendId) {
            case "rocksdb" -> new BackendHealth(
                "rocksdb", VectorStoreFactory.backendLabel("rocksdb"), true, "Embedded in Kafka Streams");
            case "qdrant" -> checkQdrant();
            case "pgvector" -> checkPgVector();
            case "opensearch" -> checkOpenSearch();
            default -> new BackendHealth(backendId, backendId, false, "Unknown backend");
        };
    }

    private static BackendHealth checkQdrant() {
        String url = trimSlash(env("QDRANT_URL", "http://localhost:6333"));
        try {
            HttpRequest req = HttpRequest.newBuilder(URI.create(url + "/collections"))
                .timeout(Duration.ofSeconds(2))
                .GET()
                .build();
            HttpResponse<String> res = HTTP.send(req, HttpResponse.BodyHandlers.ofString());
            if (res.statusCode() / 100 == 2) {
                return new BackendHealth("qdrant", "Qdrant", true, "Reachable at " + url);
            }
            return new BackendHealth("qdrant", "Qdrant", false, "HTTP " + res.statusCode() + " from " + url);
        } catch (Exception e) {
            return new BackendHealth("qdrant", "Qdrant", false, "Unreachable at " + url + " (" + shortErr(e) + ")");
        }
    }

    private static BackendHealth checkPgVector() {
        String url = env("PGVECTOR_JDBC_URL", "jdbc:postgresql://localhost:5432/newsdemo");
        String user = env("PGVECTOR_USER", System.getProperty("user.name"));
        String password = env("PGVECTOR_PASSWORD", "");
        DriverManager.setLoginTimeout(2);
        try (Connection conn = DriverManager.getConnection(url, user, password);
             Statement st = conn.createStatement();
             ResultSet rs = st.executeQuery("SELECT 1 FROM pg_extension WHERE extname = 'vector'")) {
            if (rs.next()) {
                return new BackendHealth("pgvector", "PostgreSQL + pgvector", true, "Connected (" + url + ")");
            }
            return new BackendHealth("pgvector", "PostgreSQL + pgvector", false,
                "Connected, but 'vector' extension is not enabled (run CREATE EXTENSION vector)");
        } catch (Exception e) {
            return new BackendHealth("pgvector", "PostgreSQL + pgvector", false,
                "Unreachable at " + url + " (" + shortErr(e) + ")");
        }
    }

    private static BackendHealth checkOpenSearch() {
        String url = trimSlash(env("OPENSEARCH_URL", "https://localhost:9200"));
        String user = env("OPENSEARCH_USER", "");
        String password = env("OPENSEARCH_PASSWORD", "");
        try {
            HttpRequest.Builder req = HttpRequest.newBuilder(URI.create(url + "/_cat/plugins"))
                .timeout(Duration.ofSeconds(3))
                .GET();
            if (!user.isBlank()) {
                String creds = user + ":" + password;
                req.header("Authorization", "Basic " + Base64.getEncoder().encodeToString(creds.getBytes(StandardCharsets.UTF_8)));
            }
            HttpResponse<String> res = HTTP.send(req.build(), HttpResponse.BodyHandlers.ofString());
            if (res.statusCode() == 401 || res.statusCode() == 403) {
                return new BackendHealth("opensearch", "OpenSearch", false,
                    "Auth failed (HTTP " + res.statusCode() + ") at " + url);
            }
            if (res.statusCode() / 100 != 2) {
                return new BackendHealth("opensearch", "OpenSearch", false,
                    "HTTP " + res.statusCode() + " from " + url);
            }
            if (!res.body().contains("opensearch-knn")) {
                return new BackendHealth("opensearch", "OpenSearch", false,
                    "Connected to " + url + ", but opensearch-knn plugin is not installed");
            }
            return new BackendHealth("opensearch", "OpenSearch", true, "Reachable with opensearch-knn at " + url);
        } catch (Exception e) {
            return new BackendHealth("opensearch", "OpenSearch", false,
                "Unreachable at " + url + " (" + shortErr(e) + ")");
        }
    }

    private static String env(String key, String fallback) {
        String v = System.getenv(key);
        return (v == null || v.isBlank()) ? fallback : v.trim();
    }

    private static String trimSlash(String s) {
        return s.endsWith("/") ? s.substring(0, s.length() - 1) : s;
    }

    private static String shortErr(Exception e) {
        String msg = e.getMessage();
        if (msg == null || msg.isBlank()) {
            return e.getClass().getSimpleName();
        }
        int nl = msg.indexOf('\n');
        String first = nl >= 0 ? msg.substring(0, nl) : msg;
        return first.length() > 80 ? first.substring(0, 80) + "..." : first;
    }
}
