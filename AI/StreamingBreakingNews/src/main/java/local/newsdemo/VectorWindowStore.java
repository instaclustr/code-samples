package local.newsdemo;

/**
 * Storage and similarity search for the breaking-news sliding window.
 *
 * <p>{@link BreakingNewsProcessor} only talks to this interface, so the backend can be swapped without touching
 * the detection logic (clustering, LLM verification, retroactive alerts, decision traces). Implementations:
 * <ul>
 *   <li>{@link RocksDbVectorWindowStore}: exact brute-force search over a RocksDB state store inside Kafka Streams.</li>
 *   <li>{@link QdrantVectorWindowStore}: external vector database over Qdrant's REST API.</li>
 * </ul>
 */
public interface VectorWindowStore extends AutoCloseable {

    /** Short label written into decision traces, for example {@code rocksdb-exact} or {@code qdrant}. */
    String backendName();

    /**
     * Finds window articles (eventTime at or after {@code sinceEpochMs}, excluding {@code excludeArticleId})
     * whose cosine similarity to {@code query} is at least {@code minSimilarity}. The result also reports the best
     * similarity seen overall, even when it falls below the threshold.
     */
    SearchResult search(float[] query, long sinceEpochMs, double minSimilarity, String excludeArticleId);

    /** Inserts or replaces an article. The article must be visible to the next {@link #search} call. */
    void upsert(WindowedArticle article);

    /** Marks an article as already promoted to the breaking topic, so it is not promoted twice. */
    void markEmitted(String articleId);

    /** Removes every article whose event time is before {@code cutoffEpochMs}. */
    void evictOlderThan(long cutoffEpochMs);

    @Override
    default void close() {}
}
