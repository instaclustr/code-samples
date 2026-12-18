package local.newsdemo;

import com.fasterxml.jackson.databind.JsonNode;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.function.Function;
import org.apache.kafka.clients.producer.KafkaProducer;
import org.apache.kafka.clients.producer.ProducerRecord;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Writes an AI brief for each detected breaking-news cluster and publishes it to {@code news-breaking-summaries}.
 *
 * <p>Alerts are grouped into clusters when they share article ids. A cluster waits {@code debounceMs} after its
 * latest alert, so the brief covers every report that joined it. The local LLM then writes a headline and summary
 * from the report text only. Work runs on a single background thread, so detection is never blocked.
 *
 * <p>Alerts detected before this dashboard started (replayed history) are ignored, so restarting the dashboard does
 * not regenerate old briefs.
 */
final class BreakingBriefWriter {

    private static final Logger LOG = LoggerFactory.getLogger(BreakingBriefWriter.class);
    private static final int MAX_SOURCES = 6;
    private static final int MAX_REPORT_CHARS = 500;

    private final KafkaProducer<String, String> producer;
    private final OllamaClient ollama;
    private final Function<String, NewsItem> articleLookup;
    private final long debounceMs;
    private final long startedAtMs = System.currentTimeMillis();
    private final ScheduledExecutorService scheduler;
    private final Map<String, Cluster> clusters = new LinkedHashMap<>();

    BreakingBriefWriter(
        KafkaProducer<String, String> producer,
        OllamaClient ollama,
        Function<String, NewsItem> articleLookup,
        long debounceMs
    ) {
        this.producer = producer;
        this.ollama = ollama;
        this.articleLookup = articleLookup;
        this.debounceMs = debounceMs;
        this.scheduler = Executors.newSingleThreadScheduledExecutor(r -> {
            Thread t = new Thread(r, "brief-writer");
            t.setDaemon(true);
            return t;
        });
    }

    /** Called for every primary breaking alert. Adds it to its cluster and (re)schedules that cluster's brief. */
    synchronized void onAlert(BreakingNewsAlert alert) {
        if (alert.detectedAtEpochMs() < startedAtMs) {
            return;
        }
        Set<String> ids = new LinkedHashSet<>();
        ids.add(alert.articleId());
        if (alert.matchedArticleIds() != null) {
            ids.addAll(alert.matchedArticleIds());
        }

        Cluster cluster = null;
        for (Cluster c : clusters.values()) {
            if (!Collections.disjoint(c.memberIds, ids)) {
                cluster = c;
                break;
            }
        }
        if (cluster == null) {
            cluster = new Cluster("brief-" + alert.articleId());
            clusters.put(cluster.briefId, cluster);
        }
        cluster.memberIds.addAll(ids);
        if (cluster.pending != null) {
            cluster.pending.cancel(false);
        }
        Cluster target = cluster;
        cluster.pending = scheduler.schedule(() -> summarise(target), debounceMs, TimeUnit.MILLISECONDS);
    }

    /** Forgets all clusters and cancels pending briefs. Called when the view is cleared or the demo is reset. */
    synchronized void reset() {
        for (Cluster c : clusters.values()) {
            if (c.pending != null) {
                c.pending.cancel(false);
            }
        }
        clusters.clear();
    }

    private void summarise(Cluster cluster) {
        List<String> memberIds;
        int version;
        synchronized (this) {
            if (clusters.get(cluster.briefId) != cluster) {
                return; // cleared while waiting
            }
            memberIds = new ArrayList<>(cluster.memberIds);
            version = ++cluster.version;
        }

        List<NewsItem> sources = new ArrayList<>();
        for (String id : memberIds) {
            NewsItem item = articleLookup.apply(id);
            if (item != null) {
                sources.add(item);
            }
            if (sources.size() == MAX_SOURCES) {
                break;
            }
        }
        if (sources.isEmpty()) {
            return;
        }

        try {
            BreakingBrief brief = writeBrief(cluster.briefId, version, sources);
            String json = JsonSerde.MAPPER.writeValueAsString(brief);
            producer.send(new ProducerRecord<>(NewsCategories.BREAKING_SUMMARY_TOPIC, cluster.briefId, json))
                .get(10, TimeUnit.SECONDS);
            LOG.info("Published breaking brief {} v{} from {} reports", cluster.briefId, version, sources.size());
        } catch (Exception e) {
            LOG.warn("Breaking brief {} v{} failed: {}", cluster.briefId, version, e.getMessage());
        }
    }

    private BreakingBrief writeBrief(String briefId, int version, List<NewsItem> sources) throws Exception {
        StringBuilder reports = new StringBuilder();
        List<String> ids = new ArrayList<>();
        List<String> headlines = new ArrayList<>();
        for (NewsItem s : sources) {
            ids.add(s.articleId());
            headlines.add(s.headline());
            reports.append("- Headline: ").append(s.headline()).append('\n')
                .append("  Body: ").append(truncate(s.embeddingText(), MAX_REPORT_CHARS)).append('\n');
        }

        String prompt = "You are a news editor. The reports below describe the same breaking event. "
            + "Write one headline and a 2 to 3 sentence summary of what happened. "
            + "Use only facts stated in the reports. Do not add details, dates, numbers or speculation that the reports do not contain. "
            + "Respond ONLY with JSON: {\"headline\": \"...\", \"summary\": \"...\"}\n\n"
            + "Reports:\n" + reports;

        JsonNode node = JsonSerde.MAPPER.readTree(ollama.generateJson(prompt));
        String headline = node.path("headline").asText("").trim();
        String summary = node.path("summary").asText("").trim();
        if (headline.isEmpty() || summary.isEmpty()) {
            throw new IllegalStateException("model returned an empty brief");
        }
        return new BreakingBrief(briefId, version, System.currentTimeMillis(), headline, summary, ids, headlines);
    }

    private static String truncate(String s, int max) {
        return s.length() <= max ? s : s.substring(0, max) + "...";
    }

    /** One detected cluster: the article ids it covers and the number of briefs written for it. */
    private static final class Cluster {
        final String briefId;
        final Set<String> memberIds = new LinkedHashSet<>();
        ScheduledFuture<?> pending;
        int version;

        Cluster(String briefId) {
            this.briefId = briefId;
        }
    }
}
