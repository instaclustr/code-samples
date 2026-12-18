package local.newsdemo;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import java.util.List;

/**
 * AI-written summary of one breaking-news cluster, published to {@code news-breaking-summaries}.
 * A newer {@code version} for the same {@code briefId} replaces the older brief in the GUI.
 */
@JsonIgnoreProperties(ignoreUnknown = true)
public record BreakingBrief(
    String briefId,
    int version,
    long generatedAtEpochMs,
    String headline,
    String summary,
    List<String> sourceArticleIds,
    List<String> sourceHeadlines
) {}
