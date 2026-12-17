package local.newsdemo;

import java.util.ArrayList;
import java.util.List;
import org.apache.kafka.streams.KeyValue;
import org.apache.kafka.streams.state.KeyValueIterator;
import org.apache.kafka.streams.state.KeyValueStore;

/**
 * Exact brute-force search over the window, stored in a RocksDB {@link KeyValueStore} inside Kafka Streams.
 *
 * <p>Every search scans all window entries and computes exact cosine similarity. That is simple and correct, but
 * the cost grows linearly with the window size. The store is changelogged to Kafka, so it survives restarts.
 */
public final class RocksDbVectorWindowStore implements VectorWindowStore {

    private final KeyValueStore<String, WindowedArticle> store;

    public RocksDbVectorWindowStore(KeyValueStore<String, WindowedArticle> store) {
        this.store = store;
    }

    @Override
    public String backendName() {
        return "rocksdb-exact";
    }

    @Override
    public SearchResult search(float[] query, long sinceEpochMs, double minSimilarity, String excludeArticleId) {
        List<SearchResult.Neighbor> matches = new ArrayList<>();
        double bestSim = 0.0;
        String bestMatchId = null;
        int candidates = 0;

        try (KeyValueIterator<String, WindowedArticle> it = store.all()) {
            while (it.hasNext()) {
                KeyValue<String, WindowedArticle> kv = it.next();
                WindowedArticle existing = kv.value;
                if (existing == null || existing.item().articleId().equals(excludeArticleId)) {
                    continue;
                }
                if (existing.eventTimeMs() < sinceEpochMs) {
                    continue;
                }
                candidates++;
                double sim = VectorMath.cosineSimilarity(query, existing.embedding());
                if (sim > bestSim) {
                    bestSim = sim;
                    bestMatchId = existing.item().articleId();
                }
                if (sim >= minSimilarity) {
                    matches.add(new SearchResult.Neighbor(existing, sim));
                }
            }
        }
        return new SearchResult(matches, bestSim, bestMatchId, candidates);
    }

    @Override
    public void upsert(WindowedArticle article) {
        store.put(article.item().articleId(), article);
    }

    @Override
    public void markEmitted(String articleId) {
        WindowedArticle existing = store.get(articleId);
        if (existing != null) {
            store.put(articleId, existing.markEmitted());
        }
    }

    @Override
    public void evictOlderThan(long cutoffEpochMs) {
        List<String> expired = new ArrayList<>();
        try (KeyValueIterator<String, WindowedArticle> it = store.all()) {
            while (it.hasNext()) {
                KeyValue<String, WindowedArticle> kv = it.next();
                if (kv.value != null && kv.value.eventTimeMs() < cutoffEpochMs) {
                    expired.add(kv.key);
                }
            }
        }
        for (String key : expired) {
            store.delete(key);
        }
    }
}
