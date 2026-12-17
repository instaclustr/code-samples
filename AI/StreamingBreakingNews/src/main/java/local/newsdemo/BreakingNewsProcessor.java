package local.newsdemo;

import java.time.Duration;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import org.apache.kafka.streams.processor.PunctuationType;
import org.apache.kafka.streams.processor.api.Processor;
import org.apache.kafka.streams.processor.api.ProcessorContext;
import org.apache.kafka.streams.processor.api.Record;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Embedded vector-search breaking-news detector (Option A).
 *
 * <p>For each article it embeds the text, asks a {@link VectorWindowStore} for similar articles inside the
 * sliding window, and promotes a cluster to a {@link BreakingNewsAlert} once it reaches {@code minClusterSize}
 * (optionally confirmed by an LLM). It emits a {@link DetectorDecision} trace for every article.
 *
 * <p>The window's storage and search backend comes from a {@link VectorStoreFactory}. RocksDB inside Kafka Streams
 * is the default. External vector databases such as Qdrant can be swapped in without changing this logic.
 */
public class BreakingNewsProcessor implements Processor<String, NewsItem, String, DetectorOutput> {

    private static final Logger LOG = LoggerFactory.getLogger(BreakingNewsProcessor.class);
    public static final String STORE_NAME = "breaking-window-store";

    private final EmbeddingService embeddingService;
    private final VectorStoreFactory storeFactory;
    private final long windowMs;
    private final double similarityThreshold;
    private final int minClusterSize;

    private ProcessorContext<String, DetectorOutput> context;
    private VectorWindowStore store;
    private long maxEventTimeMs = 0L;

    public BreakingNewsProcessor(
        EmbeddingService embeddingService,
        VectorStoreFactory storeFactory,
        long windowMs,
        double similarityThreshold,
        int minClusterSize
    ) {
        this.embeddingService = embeddingService;
        this.storeFactory = storeFactory;
        this.windowMs = windowMs;
        this.similarityThreshold = similarityThreshold;
        this.minClusterSize = minClusterSize;
    }

    @Override
    public void init(ProcessorContext<String, DetectorOutput> context) {
        this.context = context;
        this.store = storeFactory.create(context);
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
        if (now > maxEventTimeMs) {
            maxEventTimeMs = now;
        }
        float[] vec = embeddingService.embed(item.embeddingText());

        SearchResult search = store.search(vec, now - windowMs, similarityThreshold, item.articleId());
        List<WindowedArticle> matches = search.matches().stream()
            .map(SearchResult.Neighbor::article)
            .toList();
        List<DetectorDecision.MatchedNeighbor> matchedNeighbors = search.matches().stream()
            .map(n -> new DetectorDecision.MatchedNeighbor(
                n.article().item().articleId(),
                n.article().item().headline(),
                n.similarity()))
            .sorted(Comparator.comparingDouble(DetectorDecision.MatchedNeighbor::similarity).reversed())
            .toList();
        double maxMatchSim = search.matches().stream()
            .mapToDouble(SearchResult.Neighbor::similarity)
            .max()
            .orElse(0.0);
        double bestSim = search.bestSimilarity();
        String bestMatchId = search.bestMatchArticleId();
        int scannedCount = search.candidatesEvaluated();

        WindowedArticle current = new WindowedArticle(item, vec, now, false);
        int clusterSize = matches.size() + 1;
        List<String> steps = new ArrayList<>();
        steps.add(String.format("1. Embedded headline + body into %d-dim vector", vec.length));
        steps.add(String.format(
            "2. Searched %d candidates in %ds %s window; best cosine similarity = %.3f (threshold %.2f)",
            scannedCount, windowMs / 1000L, store.backendName(), bestSim, similarityThreshold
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

                // Retroactively promote earlier cluster members that were not yet emitted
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
                        store.markEmitted(prev.item().articleId());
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
                "4. DECISION: NOT BREAKING YET (cluster %d/%d) -> stored in window",
                clusterSize, minClusterSize
            ));
        }

        store.upsert(current);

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

    private void evictExpired(long ignoredWallClockTs) {
        if (maxEventTimeMs > 0) {
            store.evictOlderThan(maxEventTimeMs - windowMs);
        }
    }

    @Override
    public void close() {
        if (store != null) {
            store.close();
        }
    }
}
