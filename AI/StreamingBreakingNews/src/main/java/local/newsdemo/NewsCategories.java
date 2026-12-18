package local.newsdemo;

import java.util.List;
import java.util.Locale;
import java.util.Set;

/**
 * The 20 canonical news categories and their corresponding Kafka topic names.
 */
public final class NewsCategories {

    public static final String UNSORTED_TOPIC = "news-unsorted";
    public static final String BREAKING_TOPIC = "news-breaking";
    public static final String BREAKING_LLM_TOPIC = "news-breaking-llm";
    public static final String GROUND_TRUTH_TOPIC = "news-ground-truth";
    public static final String DETECTOR_TRACE_TOPIC = "news-detector-trace";
    public static final String DETECTOR_TRACE_LLM_TOPIC = "news-detector-trace-llm";
    public static final String BREAKING_QDRANT_TOPIC = "news-breaking-qdrant";
    public static final String DETECTOR_TRACE_QDRANT_TOPIC = "news-detector-trace-qdrant";
    public static final String BREAKING_PGVECTOR_TOPIC = "news-breaking-pgvector";
    public static final String DETECTOR_TRACE_PGVECTOR_TOPIC = "news-detector-trace-pgvector";
    public static final String BREAKING_OPENSEARCH_TOPIC = "news-breaking-opensearch";
    public static final String DETECTOR_TRACE_OPENSEARCH_TOPIC = "news-detector-trace-opensearch";
    public static final String BREAKING_SUMMARY_TOPIC = "news-breaking-summaries";
    public static final String RUN_STATUS_TOPIC = "news-run-status";
    public static final String CATEGORY_TOPIC_PREFIX = "news.";

    public static final List<String> ALL = List.of(
        "world",
        "politics",
        "business",
        "finance",
        "technology",
        "science",
        "health",
        "environment",
        "weather",
        "sports",
        "entertainment",
        "culture",
        "education",
        "travel",
        "food",
        "crime",
        "energy",
        "space",
        "transport",
        "cybersecurity"
    );

    public static final Set<String> VALID_SET = Set.copyOf(ALL);

    private NewsCategories() {}

    public static String normalize(String raw) {
        if (raw == null) {
            return "";
        }
        return raw.trim().toLowerCase(Locale.ROOT).replaceAll("[^a-z0-9-]+", "");
    }

    public static boolean isValid(String category) {
        return VALID_SET.contains(normalize(category));
    }

    public static String topicFor(String category) {
        return CATEGORY_TOPIC_PREFIX + normalize(category);
    }
}
