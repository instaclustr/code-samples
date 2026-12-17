package local.newsdemo;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;

/**
 * Published ONLY to {@code news-ground-truth} by the generator and read ONLY by
 * {@link AccuracyEvaluatorMain}. Never seen by the Kafka Streams detector.
 */
@JsonIgnoreProperties(ignoreUnknown = true)
public record GroundTruthLabel(
    String articleId,
    long publishedAtEpochMs,
    boolean breaking,
    String storyId,
    String storySummary,
    int minuteIndex
) {}
