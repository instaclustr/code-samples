package local.newsdemo;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import java.util.List;

/**
 * Output record written to {@code news-breaking} when a breaking-news cluster is detected.
 */
@JsonIgnoreProperties(ignoreUnknown = true)
public record BreakingNewsAlert(
    String articleId,
    long detectedAtEpochMs,
    int clusterSize,
    double maxSimilarity,
    List<String> matchedArticleIds,
    boolean llmVerified,
    String llmReason,
    NewsItem article
) {}
