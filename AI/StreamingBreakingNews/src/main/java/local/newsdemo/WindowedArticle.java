package local.newsdemo;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;

/**
 * Entry persisted in the Kafka Streams RocksDB state store for the sliding 60-second
 * embedded vector search window.
 */
@JsonIgnoreProperties(ignoreUnknown = true)
public record WindowedArticle(
    NewsItem item,
    float[] embedding,
    long eventTimeMs,
    boolean emittedAsBreaking
) {
    public WindowedArticle markEmitted() {
        return new WindowedArticle(item, embedding, eventTimeMs, true);
    }
}
