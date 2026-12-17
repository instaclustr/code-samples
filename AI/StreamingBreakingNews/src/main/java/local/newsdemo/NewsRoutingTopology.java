package local.newsdemo;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import org.apache.kafka.common.serialization.Serdes;
import org.apache.kafka.streams.KeyValue;
import org.apache.kafka.streams.StreamsBuilder;
import org.apache.kafka.streams.Topology;
import org.apache.kafka.streams.kstream.Consumed;
import org.apache.kafka.streams.kstream.KStream;
import org.apache.kafka.streams.kstream.Produced;
import org.apache.kafka.streams.state.Stores;

/**
 * Kafka Streams topology:
 * <ol>
 *   <li>Consumes clean {@link NewsItem} records from {@code news-unsorted}.</li>
 *   <li><b>Content-based routing:</b> fans out each article to its matching {@code news.<category>}
 *       topics (from the 20 canonical categories) using dynamic topic extraction.</li>
 *   <li><b>Breaking-news detection:</b> runs embedded sliding-window vector search in a RocksDB
 *       state store, forwards detected breaking articles to {@code news-breaking}, and emits
 *       per-article decision traces to {@code news-detector-trace}.</li>
 * </ol>
 */
public final class NewsRoutingTopology {

    private NewsRoutingTopology() {}

    public static Topology build(
        EmbeddingService embeddingService,
        long windowMs,
        double similarityThreshold,
        int minClusterSize
    ) {
        return build(
            embeddingService,
            windowMs,
            similarityThreshold,
            minClusterSize,
            NewsCategories.BREAKING_TOPIC,
            NewsCategories.DETECTOR_TRACE_TOPIC,
            true
        );
    }

    public static Topology build(
        EmbeddingService embeddingService,
        long windowMs,
        double similarityThreshold,
        int minClusterSize,
        String breakingTopic,
        String traceTopic,
        boolean enableCategoryRouting
    ) {
        return build(
            embeddingService, windowMs, similarityThreshold, minClusterSize,
            breakingTopic, traceTopic, enableCategoryRouting, VectorStoreFactory.rocksDb()
        );
    }

    /** Full form: the vector-window backend is supplied by {@code vectorStore} (RocksDB or Qdrant, etc.). */
    public static Topology build(
        EmbeddingService embeddingService,
        long windowMs,
        double similarityThreshold,
        int minClusterSize,
        String breakingTopic,
        String traceTopic,
        boolean enableCategoryRouting,
        VectorStoreFactory vectorStore
    ) {
        StreamsBuilder builder = new StreamsBuilder();

        JsonSerde<NewsItem> newsSerde = new JsonSerde<>(NewsItem.class);
        JsonSerde<WindowedArticle> windowSerde = new JsonSerde<>(WindowedArticle.class);
        JsonSerde<BreakingNewsAlert> alertSerde = new JsonSerde<>(BreakingNewsAlert.class);
        JsonSerde<DetectorDecision> decisionSerde = new JsonSerde<>(DetectorDecision.class);

        if (vectorStore.needsKafkaStateStore()) {
            builder.addStateStore(
                Stores.keyValueStoreBuilder(
                    Stores.persistentKeyValueStore(BreakingNewsProcessor.STORE_NAME),
                    Serdes.String(),
                    windowSerde
                )
            );
        }

        KStream<String, NewsItem> unsorted = builder.stream(
            NewsCategories.UNSORTED_TOPIC,
            Consumed.with(Serdes.String(), newsSerde)
        );

        // Branch 1: Content-based routing to the 20 category topics
        if (enableCategoryRouting) {
            unsorted
                .flatMap((key, item) -> {
                    List<KeyValue<String, NewsItem>> routed = new ArrayList<>();
                    if (item == null || item.categories() == null) {
                        return routed;
                    }
                    Set<String> deduped = new LinkedHashSet<>();
                    for (String rawCat : item.categories()) {
                        String norm = NewsCategories.normalize(rawCat);
                        if (NewsCategories.isValid(norm) && deduped.add(norm)) {
                            routed.add(KeyValue.pair(norm, item));
                        }
                    }
                    return routed;
                })
                .to(
                    (categoryKey, item, recordContext) -> NewsCategories.topicFor(categoryKey),
                    Produced.with(Serdes.String(), newsSerde)
                );
        }

        // Branch 2: Embedded vector-search breaking-news detector -> breakingTopic + traceTopic
        String[] storeNames = vectorStore.needsKafkaStateStore()
            ? new String[] {BreakingNewsProcessor.STORE_NAME}
            : new String[0];
        KStream<String, DetectorOutput> detectorStream = unsorted.process(
            () -> new BreakingNewsProcessor(
                embeddingService, vectorStore, windowMs, similarityThreshold, minClusterSize),
            storeNames
        );

        detectorStream
            .filter((k, v) -> v != null && v.alert() != null)
            .mapValues(DetectorOutput::alert)
            .to(
                breakingTopic,
                Produced.with(Serdes.String(), alertSerde)
            );

        detectorStream
            .filter((k, v) -> v != null && v.decision() != null)
            .mapValues(DetectorOutput::decision)
            .to(
                traceTopic,
                Produced.with(Serdes.String(), decisionSerde)
            );

        return builder.build();
    }
}
