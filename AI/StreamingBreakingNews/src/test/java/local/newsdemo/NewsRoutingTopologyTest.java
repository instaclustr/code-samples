package local.newsdemo;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.time.Instant;
import java.util.List;
import java.util.Properties;
import java.util.UUID;
import org.apache.kafka.common.serialization.Serdes;
import org.apache.kafka.streams.StreamsConfig;
import org.apache.kafka.streams.TestInputTopic;
import org.apache.kafka.streams.TestOutputTopic;
import org.apache.kafka.streams.Topology;
import org.apache.kafka.streams.TopologyTestDriver;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;

class NewsRoutingTopologyTest {

    // Deterministic test embedder: articles mentioning "volcano" share a high-similarity vector;
    // unrelated articles get orthogonal vectors.
    private static final EmbeddingService FAKE_EMBEDDER = text -> {
        String low = text.toLowerCase();
        if (low.contains("volcano") || low.contains("ash plume")) {
            return new float[]{1.0f, 0.05f, 0.0f, 0.0f};
        }
        if (low.contains("football")) {
            return new float[]{0.0f, 1.0f, 0.0f, 0.0f};
        }
        if (low.contains("bakery")) {
            return new float[]{0.0f, 0.0f, 1.0f, 0.0f};
        }
        return new float[]{0.0f, 0.0f, 0.0f, 1.0f};
    };

    @Test
    void routesToCategoryTopicsAndDetectsBreakingClusterWithinTwoMinuteWindow() {
        runVolcanoScenario(VectorStoreFactory.rocksDb());
    }

    /** Same scenario, same assertions, against a live Qdrant server. Runs only when QDRANT_URL is set. */
    @Test
    @EnabledIfEnvironmentVariable(named = "QDRANT_URL", matches = ".+")
    void sameScenarioPassesOnQdrantBackend() {
        String url = System.getenv("QDRANT_URL");
        String collection = "test_" + UUID.randomUUID().toString().replace("-", "");
        QdrantVectorWindowStore cleanup = new QdrantVectorWindowStore(url, collection, 1);
        try {
            runVolcanoScenario(VectorStoreFactory.qdrant(url, collection, 50));
        } finally {
            cleanup.dropCollection();
        }
    }

    /** Same scenario, same assertions, against PostgreSQL + pgvector. Runs only when PGVECTOR_JDBC_URL is set. */
    @Test
    @EnabledIfEnvironmentVariable(named = "PGVECTOR_JDBC_URL", matches = ".+")
    void sameScenarioPassesOnPgVectorBackend() {
        String url = System.getenv("PGVECTOR_JDBC_URL");
        String user = System.getenv().getOrDefault("PGVECTOR_USER", System.getProperty("user.name"));
        String password = System.getenv().getOrDefault("PGVECTOR_PASSWORD", "");
        String table = "test_" + UUID.randomUUID().toString().replace("-", "").substring(0, 16);
        try (PgVectorWindowStore cleanup = new PgVectorWindowStore(url, user, password, table, 1)) {
            try {
                runVolcanoScenario(VectorStoreFactory.pgvector(url, user, password, table, 50));
            } finally {
                cleanup.dropTable();
            }
        }
    }

    /** Same scenario, same assertions, against OpenSearch (e.g. Instaclustr managed OpenSearch). Runs only when OPENSEARCH_URL is set. */
    @Test
    @EnabledIfEnvironmentVariable(named = "OPENSEARCH_URL", matches = ".+")
    void sameScenarioPassesOnOpenSearchBackend() {
        String url = System.getenv("OPENSEARCH_URL");
        String user = System.getenv().getOrDefault("OPENSEARCH_USER", "");
        String password = System.getenv().getOrDefault("OPENSEARCH_PASSWORD", "");
        String index = "test-" + UUID.randomUUID().toString().replace("-", "").substring(0, 16);
        OpenSearchVectorWindowStore cleanup = new OpenSearchVectorWindowStore(url, user, password, index, 1);
        try {
            runVolcanoScenario(VectorStoreFactory.opensearch(url, user, password, index, 50));
        } finally {
            cleanup.dropIndex();
        }
    }

    private static void runVolcanoScenario(VectorStoreFactory vectorStore) {
        Topology topology = NewsRoutingTopology.build(
            FAKE_EMBEDDER, 120_000L, 0.80, 3,
            NewsCategories.BREAKING_TOPIC, NewsCategories.DETECTOR_TRACE_TOPIC, true, vectorStore);
        Properties props = new Properties();
        props.put(StreamsConfig.APPLICATION_ID_CONFIG, "test-news-breaking");
        props.put(StreamsConfig.BOOTSTRAP_SERVERS_CONFIG, "dummy:9092");

        JsonSerde<NewsItem> newsSerde = new JsonSerde<>(NewsItem.class);
        JsonSerde<BreakingNewsAlert> alertSerde = new JsonSerde<>(BreakingNewsAlert.class);
        JsonSerde<DetectorDecision> decisionSerde = new JsonSerde<>(DetectorDecision.class);

        try (TopologyTestDriver driver = new TopologyTestDriver(topology, props)) {
            TestInputTopic<String, NewsItem> in = driver.createInputTopic(
                NewsCategories.UNSORTED_TOPIC,
                Serdes.String().serializer(),
                newsSerde.serializer()
            );
            TestOutputTopic<String, NewsItem> weatherOut = driver.createOutputTopic(
                "news.weather", Serdes.String().deserializer(), newsSerde.deserializer());
            TestOutputTopic<String, NewsItem> travelOut = driver.createOutputTopic(
                "news.travel", Serdes.String().deserializer(), newsSerde.deserializer());
            TestOutputTopic<String, NewsItem> sportsOut = driver.createOutputTopic(
                "news.sports", Serdes.String().deserializer(), newsSerde.deserializer());
            TestOutputTopic<String, BreakingNewsAlert> breakingOut = driver.createOutputTopic(
                NewsCategories.BREAKING_TOPIC, Serdes.String().deserializer(), alertSerde.deserializer());
            TestOutputTopic<String, DetectorDecision> traceOut = driver.createOutputTopic(
                NewsCategories.DETECTOR_TRACE_TOPIC, Serdes.String().deserializer(), decisionSerde.deserializer());

            Instant t0 = Instant.parse("2026-12-17T00:00:00Z");

            // Unrelated background articles
            in.pipeInput("bg-1", new NewsItem("bg-1", t0.toEpochMilli(),
                "Local football match ends in draw", List.of("sports"), "Quiet weekend football game."), t0);
            in.pipeInput("bg-2", new NewsItem("bg-2", t0.plusSeconds(10).toEpochMilli(),
                "Artisan bakery opens downtown", List.of("food"), "New sourdough bakery."), t0.plusSeconds(10));

            // 3 related breaking articles across different categories within 2 minutes
            in.pipeInput("brk-1", new NewsItem("brk-1", t0.plusSeconds(20).toEpochMilli(),
                "Iceland volcano erupts", List.of("weather", "science"), "Volcano sends ash plume skyward."), t0.plusSeconds(20));
            in.pipeInput("brk-2", new NewsItem("brk-2", t0.plusSeconds(45).toEpochMilli(),
                "Ash plume disrupts flights", List.of("travel"), "Airlines cancel routes due to volcano ash plume."), t0.plusSeconds(45));
            in.pipeInput("brk-3", new NewsItem("brk-3", t0.plusSeconds(70).toEpochMilli(),
                "Regulators issue volcano travel advisory", List.of("travel", "weather"), "Ash plume closes airspace."), t0.plusSeconds(70));

            // Verify content-based routing
            assertEquals(1, sportsOut.readValuesToList().size());
            assertEquals(2, weatherOut.readValuesToList().size());
            assertEquals(2, travelOut.readValuesToList().size());

            // Verify breaking news detection (all 3 breaking articles emitted, 0 background false positives)
            List<BreakingNewsAlert> alerts = breakingOut.readValuesToList();
            assertEquals(3, alerts.size());
            assertTrue(alerts.stream().allMatch(a -> a.articleId().startsWith("brk-")));

            // Verify decision trace emitted for every article
            List<DetectorDecision> decisions = traceOut.readValuesToList();
            assertEquals(5, decisions.size());
            assertEquals("BREAKING_DETECTED", decisions.get(4).outcome());
            assertEquals(2, decisions.get(4).retroactiveAlertIds().size());
        }
    }
}
