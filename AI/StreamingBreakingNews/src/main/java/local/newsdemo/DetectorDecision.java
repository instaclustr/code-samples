package local.newsdemo;

import java.util.List;

/**
 * Step-by-step decision trace emitted by {@link BreakingNewsProcessor} for every article
 * evaluated in Kafka Streams (without any access to ground truth).
 *
 * <p>Published to {@code news-detector-trace} so the live demo GUI can visualize the
 * vector-search similarity scores, cluster formation, retroactive promotions, and outcomes.
 */
public record DetectorDecision(
    String articleId,
    String headline,
    long evaluatedAtEpochMs,
    int embeddingDim,
    long windowMs,
    int windowScannedCount,
    double similarityThreshold,
    int minClusterSize,
    double bestSimilarity,
    String bestMatchArticleId,
    List<MatchedNeighbor> matches,
    int clusterSize,
    boolean llmVerified,
    String llmReason,
    String outcome,
    List<String> retroactiveAlertIds,
    List<String> steps
) {
    public record MatchedNeighbor(
        String articleId,
        String headline,
        double similarity
    ) {}
}
