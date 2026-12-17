package local.newsdemo;

/**
 * Control event published by {@link NewsGeneratorProducerMain} to {@code news-run-status}
 * when a demo run starts and finishes, so the Web GUI can display live progress and completion.
 */
public record RunStatusEvent(
    String runId,
    String status,
    int expectedArticles,
    int publishedArticles,
    int totalMinutes,
    long timestampMs
) {}
