package local.newsdemo;

import java.time.Duration;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import org.apache.kafka.streams.KeyValue;
import org.apache.kafka.streams.processor.PunctuationType;
import org.apache.kafka.streams.processor.api.Processor;
import org.apache.kafka.streams.processor.api.ProcessorContext;
import org.apache.kafka.streams.processor.api.Record;
import org.apache.kafka.streams.state.KeyValueIterator;
import org.apache.kafka.streams.state.KeyValueStore;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Option A: Embedded vector search inside Kafka Streams.
 *
 * <p>Persists recent articles and their embedding vectors in a RocksDB {@link KeyValueStore},
 * computes exact cosine similarity against all articles within the sliding window (default 120s),
 * emits {@link BreakingNewsAlert} records when a cluster of semantically similar articles
 * reaches {@code minClusterSize}, and emits a {@link DetectorDecision} trace for every article.
 */
public class BreakingNewsProcessor implements Processor<String, NewsItem, String, DetectorOutput> {

    private static final Logger LOG = LoggerFactory.getLogger(BreakingNewsProcessor.class);
    public static final String STORE_NAME = "breaking-window-store";

    private final EmbeddingService embeddingService;
    private final long windowMs;
    private final double similarityThreshold;
    private final int minClusterSize;

    private ProcessorContext<String, DetectorOutput> context;
    private KeyValueStore<String, WindowedArticle> store;

    public BreakingNewsProcessor(
        EmbeddingService embeddingService,
        long windowMs,
        double similarityThreshold,
        int minClusterSize
    ) {
        this.embeddingService = embeddingService;
        this.windowMs = windowMs;
        this.similarityThreshold = similarityThreshold;
        this.minClusterSize = minClusterSize;
    }

    @Override
    public void init(ProcessorContext<String, DetectorOutput> context) {
        this.context = context;
        this.store = context.getStateStore(STORE_NAME);
        context.schedule(
            Duration.ofSeconds(10),
            PunctuationType.WALL_CLOCK_TIME,
            this::evictExpired
        );
    }

    @Override
    public void process(Record<String, NewsItem> record) {
        NewsItem item = record.value();
        if (item == null || item.articleId() == null) {
            return;
        }
        long now = record.timestamp() > 0 ? record.timestamp() : item.publishedAtEpochMs();
        float[] vec = embeddingService.embed(item.embeddingText());

        List<WindowedArticle> matches = new ArrayList<>();
        List<DetectorDecision.MatchedNeighbor> matchedNeighbors = new ArrayList<>();
        int scannedCount = 0;
        double bestSim = 0.0;
        String bestMatchId = null;
        double maxMatchSim = 0.0;

        try (KeyValueIterator<String, WindowedArticle> it = store.all()) {
            while (it.hasNext()) {
                KeyValue<String, WindowedArticle> kv = it.next();
                WindowedArticle existing = kv.value;
                if (existing == null || existing.item().articleId().equals(item.articleId())) {
                    continue;
                }
                if (now - existing.eventTimeMs() > windowMs) {
                    continue;
                }
                scannedCount++;
                double sim = VectorMath.cosineSimilarity(vec, existing.embedding());
                if (sim > bestSim) {
                    bestSim = sim;
                    bestMatchId = existing.item().articleId();
                }
                if (sim >= similarityThreshold) {
                    matches.add(existing);
                    matchedNeighbors.add(new DetectorDecision.MatchedNeighbor(
                        existing.item().articleId(),
                        existing.item().headline(),
                        sim
                    ));
                    if (sim > maxMatchSim) {
                        maxMatchSim = sim;
                    }
                }
            }
        }

        matchedNeighbors.sort(Comparator.comparingDouble(DetectorDecision.MatchedNeighbor::similarity).reversed());

        WindowedArticle current = new WindowedArticle(item, vec, now, false);
        int clusterSize = matches.size() + 1;
        List<String> steps = new ArrayList<>();
        steps.add(String.format("1. Embedded headline + body into %d-dim vector", vec.length));
        steps.add(String.format(
            "2. Scanned %d articles in %ds RocksDB window; best cosine similarity = %.3f (threshold %.2f)",
            scannedCount, windowMs / 1000L, bestSim, similarityThreshold
        ));
        steps.add(String.format(
            "3. Matched %d neighbor(s) >= %.2f -> cluster size = %d (min required = %d)",
            matches.size(), similarityThreshold, clusterSize, minClusterSize
        ));

        String outcome = "STORED_NOT_BREAKING";
        boolean llmVerified = false;
        String llmReason = "Not evaluated (below cluster threshold)";
        List<String> retroIds = new ArrayList<>();

        if (clusterSize >= minClusterSize) {
            List<NewsItem> matchItems = matches.stream().map(WindowedArticle::item).toList();
            EmbeddingService.VerificationResult verification = embeddingService.verifyCluster(item, matchItems);
            llmVerified = verification.confirmed();
            llmReason = verification.reason();
            steps.add("4. Verification: " + verification.reason());

            if (verification.confirmed()) {
                outcome = "BREAKING_DETECTED";
                List<String> matchedIds = matches.stream().map(w -> w.item().articleId()).toList();
                long detectedAt = System.currentTimeMillis();

                // Retroactively emit earlier articles in this breaking cluster that weren't emitted yet
                for (WindowedArticle prev : matches) {
                    if (!prev.emittedAsBreaking()) {
                        BreakingNewsAlert retroAlert = new BreakingNewsAlert(
                            prev.item().articleId(),
                            detectedAt,
                            clusterSize,
                            maxMatchSim,
                            matchedIds,
                            true,
                            verification.reason(),
                            prev.item()
                        );
                        context.forward(new Record<>(
                            prev.item().articleId(),
                            DetectorOutput.ofAlert(retroAlert),
                            now
                        ));
                        store.put(prev.item().articleId(), prev.markEmitted());
                        retroIds.add(prev.item().articleId());
                    }
                }

                BreakingNewsAlert alert = new BreakingNewsAlert(
                    item.articleId(),
                    detectedAt,
                    clusterSize,
                    maxMatchSim,
                    matchedIds,
                    true,
                    verification.reason(),
                    item
                );
                context.forward(new Record<>(
                    item.articleId(),
                    DetectorOutput.ofAlert(alert),
                    now
                ));
                current = current.markEmitted();
                if (retroIds.isEmpty()) {
                    steps.add("5. DECISION: BREAKING -> emitted to news-breaking");
                } else {
                    steps.add("5. DECISION: BREAKING -> emitted to news-breaking + retroactively promoted "
                        + retroIds.size() + " earlier article(s): " + String.join(", ", retroIds));
                }
                LOG.info("BREAKING DETECTED: articleId={} clusterSize={} maxSim={} headline=\"{}\"",
                    item.articleId(), clusterSize, String.format("%.3f", maxMatchSim), item.headline());
            } else {
                outcome = "REJECTED_BY_LLM";
                steps.add("5. DECISION: REJECTED by LLM verification -> stored in window only");
                LOG.info("Cluster rejected by LLM verify: articleId={} clusterSize={} reason={}",
                    item.articleId(), clusterSize, verification.reason());
            }
        } else {
            steps.add(String.format(
                "4. DECISION: NOT BREAKING YET (cluster %d/%d) -> stored in RocksDB window",
                clusterSize, minClusterSize
            ));
        }

        store.put(item.articleId(), current);

        DetectorDecision decision = new DetectorDecision(
            item.articleId(),
            item.headline(),
            System.currentTimeMillis(),
            vec.length,
            windowMs,
            scannedCount,
            similarityThreshold,
            minClusterSize,
            bestSim,
            bestMatchId,
            matchedNeighbors,
            clusterSize,
            llmVerified,
            llmReason,
            outcome,
            retroIds,
            steps
        );
        context.forward(new Record<>(
            item.articleId(),
            DetectorOutput.ofDecision(decision),
            now
        ));
    }

    private void evictExpired(long wallClockTs) {
        long cutoff = wallClockTs - windowMs;
        List<String> toDelete = new ArrayList<>();
        try (KeyValueIterator<String, WindowedArticle> it = store.all()) {
            while (it.hasNext()) {
                KeyValue<String, WindowedArticle> kv = it.next();
                if (kv.value != null && kv.value.eventTimeMs() < cutoff) {
                    toDelete.add(kv.key);
                }
            }
        }
        for (String key : toDelete) {
            store.delete(key);
        }
        if (!toDelete.isEmpty()) {
            LOG.debug("Evicted {} expired articles from {}", toDelete.size(), STORE_NAME);
        }
    }
}
