package local.newsdemo;

import java.util.Properties;
import java.util.concurrent.CountDownLatch;
import org.apache.kafka.clients.consumer.ConsumerConfig;
import org.apache.kafka.streams.KafkaStreams;
import org.apache.kafka.streams.StreamsConfig;
import org.apache.kafka.streams.Topology;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Main entry point for the Kafka Streams content-based router and embedded vector-search
 * breaking-news detector.
 */
public final class NewsStreamsApplication {

    private static final Logger LOG = LoggerFactory.getLogger(NewsStreamsApplication.class);

    public static void main(String[] args) throws InterruptedException {
        String bootstrap = env("KAFKA_BOOTSTRAP_SERVERS", "localhost:9092");
        String appId = env("STREAMS_APP_ID", "ai-news-breaking-detector");
        long windowMs = Long.parseLong(env("BREAKING_WINDOW_MS", "120000"));
        double threshold = Double.parseDouble(env("BREAKING_SIMILARITY_THRESHOLD", "0.75"));
        int minCluster = Integer.parseInt(env("BREAKING_MIN_CLUSTER_SIZE", "3"));
        String breakingTopic = env("BREAKING_TOPIC", NewsCategories.BREAKING_TOPIC);
        String traceTopic = env("DETECTOR_TRACE_TOPIC", NewsCategories.DETECTOR_TRACE_TOPIC);
        boolean enableRouting = Boolean.parseBoolean(env("ENABLE_CATEGORY_ROUTING", "true"));

        OllamaClient ollama = OllamaClient.fromEnv();
        VectorStoreFactory vectorStore = VectorStoreFactory.fromEnv(appId);
        Topology topology = NewsRoutingTopology.build(
            ollama, windowMs, threshold, minCluster, breakingTopic, traceTopic, enableRouting, vectorStore
        );

        Properties props = new Properties();
        props.put(StreamsConfig.APPLICATION_ID_CONFIG, appId);
        props.put(StreamsConfig.BOOTSTRAP_SERVERS_CONFIG, bootstrap);
        props.put(ConsumerConfig.AUTO_OFFSET_RESET_CONFIG, env("STREAMS_OFFSET_RESET", "latest"));

        LOG.info("Starting {} (bootstrap={}, windowMs={}, similarityThreshold={}, minCluster={}, vectorStore={})",
            appId, bootstrap, windowMs, threshold, minCluster, vectorStore.name());
        LOG.info("\n{}", topology.describe());

        KafkaStreams streams = new KafkaStreams(topology, props);
        CountDownLatch latch = new CountDownLatch(1);
        Runtime.getRuntime().addShutdownHook(new Thread(() -> {
            streams.close();
            latch.countDown();
        }));

        streams.start();
        latch.await();
    }

    private static String env(String key, String fallback) {
        String v = System.getenv(key);
        return (v == null || v.isBlank()) ? fallback : v.trim();
    }
}
