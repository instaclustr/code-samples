package local.newsdemo;

import java.util.Locale;
import org.apache.kafka.streams.processor.api.ProcessorContext;
import org.apache.kafka.streams.state.KeyValueStore;

/**
 * Chooses and creates the {@link VectorWindowStore} backend for each processor task.
 *
 * <p>Select the backend with {@code VECTOR_BACKEND}:
 * <ul>
 *   <li>{@code rocksdb} (default): exact search in a Kafka Streams RocksDB state store. No extra services.</li>
 *   <li>{@code qdrant}: external Qdrant server at {@code QDRANT_URL} (default {@code http://localhost:6333}).
 *       The collection is {@code QDRANT_COLLECTION}, or {@code news_window_<STREAMS_APP_ID>} by default, so two
 *       detectors never share a collection. {@code QDRANT_CANDIDATE_LIMIT} (default 200) caps the neighbours per search.</li>
 * </ul>
 */
public interface VectorStoreFactory {

    /** Creates the store for one processor task. Called from {@code Processor.init}. */
    VectorWindowStore create(ProcessorContext<?, ?> context);

    /** True when the topology must register the Kafka RocksDB state store that {@link #create} relies on. */
    boolean needsKafkaStateStore();

    /** Backend name for logs and configuration summaries. */
    String name();

    static VectorStoreFactory rocksDb() {
        return new VectorStoreFactory() {
            @Override
            public VectorWindowStore create(ProcessorContext<?, ?> context) {
                return new RocksDbVectorWindowStore(
                    context.<KeyValueStore<String, WindowedArticle>>getStateStore(BreakingNewsProcessor.STORE_NAME));
            }

            @Override
            public boolean needsKafkaStateStore() {
                return true;
            }

            @Override
            public String name() {
                return "rocksdb-exact";
            }
        };
    }

    static VectorStoreFactory qdrant(String baseUrl, String collection, int candidateLimit) {
        return new VectorStoreFactory() {
            @Override
            public VectorWindowStore create(ProcessorContext<?, ?> context) {
                return new QdrantVectorWindowStore(baseUrl, collection, candidateLimit);
            }

            @Override
            public boolean needsKafkaStateStore() {
                return false;
            }

            @Override
            public String name() {
                return "qdrant (" + baseUrl + ", collection " + collection + ")";
            }
        };
    }

    static VectorStoreFactory pgvector(
        String jdbcUrl, String user, String password, String table, int candidateLimit
    ) {
        return new VectorStoreFactory() {
            @Override
            public VectorWindowStore create(ProcessorContext<?, ?> context) {
                return new PgVectorWindowStore(jdbcUrl, user, password, table, candidateLimit);
            }

            @Override
            public boolean needsKafkaStateStore() {
                return false;
            }

            @Override
            public String name() {
                return "pgvector (" + jdbcUrl + ", table " + table + ")";
            }
        };
    }

    static VectorStoreFactory opensearch(
        String baseUrl, String username, String password, String index, int candidateLimit
    ) {
        return new VectorStoreFactory() {
            @Override
            public VectorWindowStore create(ProcessorContext<?, ?> context) {
                return new OpenSearchVectorWindowStore(baseUrl, username, password, index, candidateLimit);
            }

            @Override
            public boolean needsKafkaStateStore() {
                return false;
            }

            @Override
            public String name() {
                return "opensearch (" + baseUrl + ", index " + index + ")";
            }
        };
    }

    /** Id of the configured backend ({@code rocksdb}, {@code qdrant}, {@code pgvector} or {@code opensearch}). */
    static String backendId() {
        return env("VECTOR_BACKEND", "rocksdb").toLowerCase(Locale.ROOT);
    }

    /** Human-readable label for a backend id, shown in the Web GUI. */
    static String backendLabel(String id) {
        return switch (id) {
            case "rocksdb" -> "RocksDB (exact)";
            case "qdrant" -> "Qdrant";
            case "pgvector" -> "PostgreSQL + pgvector";
            case "opensearch" -> "OpenSearch";
            case "all" -> "All 4 (RocksDB + Qdrant + pgvector + OpenSearch)";
            default -> id;
        };
    }

    /** Reads {@code VECTOR_BACKEND} and its settings from the environment. */
    static VectorStoreFactory fromEnv(String appId) {
        String backend = env("VECTOR_BACKEND", "rocksdb").toLowerCase(Locale.ROOT);
        String safeAppId = appId.replaceAll("[^A-Za-z0-9_]", "_");
        String safeIndexSuffix = appId.toLowerCase(Locale.ROOT).replaceAll("[^a-z0-9-]", "-");
        return switch (backend) {
            case "rocksdb" -> rocksDb();
            case "qdrant" -> qdrant(
                env("QDRANT_URL", "http://localhost:6333"),
                env("QDRANT_COLLECTION", "news_window_" + safeAppId),
                Integer.parseInt(env("QDRANT_CANDIDATE_LIMIT", "200"))
            );
            case "pgvector" -> pgvector(
                env("PGVECTOR_JDBC_URL", "jdbc:postgresql://localhost:5432/newsdemo"),
                env("PGVECTOR_USER", System.getProperty("user.name")),
                env("PGVECTOR_PASSWORD", ""),
                env("PGVECTOR_TABLE", "news_window_" + safeAppId),
                Integer.parseInt(env("PGVECTOR_CANDIDATE_LIMIT", "200"))
            );
            case "opensearch" -> opensearch(
                env("OPENSEARCH_URL", "https://localhost:9200"),
                env("OPENSEARCH_USER", ""),
                env("OPENSEARCH_PASSWORD", ""),
                env("OPENSEARCH_INDEX", "news-window-" + safeIndexSuffix),
                Integer.parseInt(env("OPENSEARCH_CANDIDATE_LIMIT", "200"))
            );
            default -> throw new IllegalArgumentException("Unknown VECTOR_BACKEND '" + backend
                + "' (expected rocksdb, qdrant, pgvector, or opensearch)");
        };
    }

    private static String env(String key, String fallback) {
        String v = System.getenv(key);
        return (v == null || v.isBlank()) ? fallback : v.trim();
    }
}
