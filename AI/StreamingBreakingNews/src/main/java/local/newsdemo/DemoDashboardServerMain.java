package local.newsdemo;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.Headers;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.Executors;
import org.apache.kafka.clients.consumer.ConsumerConfig;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.apache.kafka.clients.consumer.ConsumerRecords;
import org.apache.kafka.clients.consumer.KafkaConsumer;
import org.apache.kafka.common.serialization.StringDeserializer;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Lightweight zero-dependency Web GUI server for the AI Streaming News Demo.
 *
 * <p>Consumes all demo Kafka topics ({@code news-unsorted}, {@code news-ground-truth},
 * {@code news-detector-trace}, {@code news-breaking}, and all 20 {@code news.<category>} topics)
 * and streams live updates to browsers via Server-Sent Events (SSE).
 */
public final class DemoDashboardServerMain {

    private static final Logger LOG = LoggerFactory.getLogger(DemoDashboardServerMain.class);
    private static final ObjectMapper MAPPER = JsonSerde.MAPPER;

    private final Object stateLock = new Object();
    private final Map<String, NewsItem> articles = new LinkedHashMap<>();
    private final Map<String, GroundTruthLabel> groundTruth = new LinkedHashMap<>();
    private final Map<String, DetectorDecision> decisions = new LinkedHashMap<>();
    private final Map<String, DetectorDecision> decisionsLlm = new LinkedHashMap<>();
    private final Map<String, BreakingNewsAlert> breakingAlerts = new LinkedHashMap<>();
    private final Map<String, BreakingNewsAlert> breakingLlmAlerts = new LinkedHashMap<>();
    private final Map<String, List<String>> routedByCategory = new LinkedHashMap<>();
    private final Map<String, Set<String>> categoriesByArticle = new LinkedHashMap<>();
    private RunStatusEvent runStatus = null;

    private final CopyOnWriteArrayList<SseClient> sseClients = new CopyOnWriteArrayList<>();

    public DemoDashboardServerMain() {
        for (String cat : NewsCategories.ALL) {
            routedByCategory.put(cat, new ArrayList<>());
        }
    }

    public static void main(String[] args) throws Exception {
        String bootstrap = env("KAFKA_BOOTSTRAP_SERVERS", "localhost:9092");
        int port = Integer.parseInt(env("DASHBOARD_PORT", "8080"));
        String offsetReset = env("DASHBOARD_OFFSET_RESET", "earliest");

        DemoDashboardServerMain app = new DemoDashboardServerMain();
        app.startHttpServer(port);
        app.startKeepAliveThread();
        app.consumeLoop(bootstrap, offsetReset);
    }

    private void startHttpServer(int port) throws IOException {
        HttpServer server = HttpServer.create(new InetSocketAddress(port), 0);
        server.setExecutor(Executors.newCachedThreadPool());

        server.createContext("/", ex -> serveStatic(ex, "web/index.html", "text/html; charset=utf-8"));
        server.createContext("/lanes", ex -> serveStatic(ex, "web/lanes.html", "text/html; charset=utf-8"));
        server.createContext("/app.js", ex -> serveStatic(ex, "web/app.js", "application/javascript; charset=utf-8"));
        server.createContext("/lanes.js", ex -> serveStatic(ex, "web/lanes.js", "application/javascript; charset=utf-8"));
        server.createContext("/styles.css", ex -> serveStatic(ex, "web/styles.css", "text/css; charset=utf-8"));
        server.createContext("/api/state", this::handleState);
        server.createContext("/api/clear", this::handleClear);
        server.createContext("/events", this::handleSse);

        server.start();
        LOG.info("Demo Dashboard running at http://localhost:{}", port);
        System.out.println("============================================================");
        System.out.println("  AI Streaming News Demo GUI -> http://localhost:" + port);
        System.out.println("============================================================");
    }

    private void serveStatic(HttpExchange ex, String resourcePath, String contentType) throws IOException {
        if (!"GET".equalsIgnoreCase(ex.getRequestMethod())) {
            ex.sendResponseHeaders(405, -1);
            ex.close();
            return;
        }
        try (InputStream in = DemoDashboardServerMain.class.getClassLoader().getResourceAsStream(resourcePath)) {
            if (in == null) {
                byte[] msg = ("Not found: " + resourcePath).getBytes(StandardCharsets.UTF_8);
                ex.sendResponseHeaders(404, msg.length);
                ex.getResponseBody().write(msg);
                ex.close();
                return;
            }
            byte[] bytes = in.readAllBytes();
            Headers h = ex.getResponseHeaders();
            h.set("Content-Type", contentType);
            h.set("Cache-Control", "no-cache");
            ex.sendResponseHeaders(200, bytes.length);
            ex.getResponseBody().write(bytes);
            ex.close();
        }
    }

    private void handleState(HttpExchange ex) throws IOException {
        byte[] json;
        synchronized (stateLock) {
            Map<String, Object> payload = new LinkedHashMap<>();
            payload.put("categories", NewsCategories.ALL);
            payload.put("articles", new ArrayList<>(articles.values()));
            payload.put("groundTruth", new LinkedHashMap<>(groundTruth));
            payload.put("decisions", new LinkedHashMap<>(decisions));
            payload.put("decisionsLlm", new LinkedHashMap<>(decisionsLlm));
            payload.put("breakingAlerts", new LinkedHashMap<>(breakingAlerts));
            payload.put("breakingLlmAlerts", new LinkedHashMap<>(breakingLlmAlerts));
            payload.put("routedByCategory", deepCopyCategoryMap());
            payload.put("categoriesByArticle", deepCopyArticleCategories());
            payload.put("metrics", computeMetricsLocked(breakingAlerts));
            payload.put("metricsLlm", computeMetricsLocked(breakingLlmAlerts));
            payload.put("runStatus", runStatus);
            json = MAPPER.writeValueAsBytes(payload);
        }
        Headers h = ex.getResponseHeaders();
        h.set("Content-Type", "application/json; charset=utf-8");
        h.set("Cache-Control", "no-cache");
        ex.sendResponseHeaders(200, json.length);
        ex.getResponseBody().write(json);
        ex.close();
    }

    private void handleClear(HttpExchange ex) throws IOException {
        if (!"POST".equalsIgnoreCase(ex.getRequestMethod())) {
            ex.sendResponseHeaders(405, -1);
            ex.close();
            return;
        }
        synchronized (stateLock) {
            articles.clear();
            groundTruth.clear();
            decisions.clear();
            decisionsLlm.clear();
            breakingAlerts.clear();
            breakingLlmAlerts.clear();
            categoriesByArticle.clear();
            runStatus = null;
            for (List<String> list : routedByCategory.values()) {
                list.clear();
            }
        }
        broadcast("cleared", Map.of("clearedAt", System.currentTimeMillis()));
        byte[] ok = "{\"ok\":true}".getBytes(StandardCharsets.UTF_8);
        ex.getResponseHeaders().set("Content-Type", "application/json; charset=utf-8");
        ex.sendResponseHeaders(200, ok.length);
        ex.getResponseBody().write(ok);
        ex.close();
    }

    private void handleSse(HttpExchange ex) throws IOException {
        Headers h = ex.getResponseHeaders();
        h.set("Content-Type", "text/event-stream; charset=utf-8");
        h.set("Cache-Control", "no-cache");
        h.set("Connection", "keep-alive");
        ex.sendResponseHeaders(200, 0);

        SseClient client = new SseClient(ex, ex.getResponseBody());
        sseClients.add(client);
        try {
            client.sendRaw(": connected\n\n");
        } catch (IOException e) {
            sseClients.remove(client);
            client.closeQuietly();
        }
    }

    private void startKeepAliveThread() {
        Thread t = new Thread(() -> {
            while (true) {
                try {
                    Thread.sleep(15_000);
                    for (SseClient c : sseClients) {
                        try {
                            c.sendRaw(": ping\n\n");
                        } catch (IOException e) {
                            sseClients.remove(c);
                            c.closeQuietly();
                        }
                    }
                } catch (InterruptedException e) {
                    return;
                }
            }
        }, "sse-keepalive");
        t.setDaemon(true);
        t.start();
    }

    private void consumeLoop(String bootstrap, String offsetReset) {
        String groupId = "news-demo-gui-" + UUID.randomUUID().toString().substring(0, 8);
        Properties props = new Properties();
        props.put(ConsumerConfig.BOOTSTRAP_SERVERS_CONFIG, bootstrap);
        props.put(ConsumerConfig.GROUP_ID_CONFIG, groupId);
        props.put(ConsumerConfig.AUTO_OFFSET_RESET_CONFIG, offsetReset);
        props.put(ConsumerConfig.KEY_DESERIALIZER_CLASS_CONFIG, StringDeserializer.class.getName());
        props.put(ConsumerConfig.VALUE_DESERIALIZER_CLASS_CONFIG, StringDeserializer.class.getName());

        List<String> topics = new ArrayList<>();
        topics.add(NewsCategories.UNSORTED_TOPIC);
        topics.add(NewsCategories.GROUND_TRUTH_TOPIC);
        topics.add(NewsCategories.DETECTOR_TRACE_TOPIC);
        topics.add(NewsCategories.BREAKING_TOPIC);
        topics.add(NewsCategories.BREAKING_LLM_TOPIC);
        topics.add(NewsCategories.DETECTOR_TRACE_LLM_TOPIC);
        topics.add(NewsCategories.RUN_STATUS_TOPIC);
        for (String cat : NewsCategories.ALL) {
            topics.add(NewsCategories.topicFor(cat));
        }

        try (KafkaConsumer<String, String> consumer = new KafkaConsumer<>(props)) {
            consumer.subscribe(topics);
            LOG.info("Dashboard subscribed to {} Kafka topics (offsetReset={})", topics.size(), offsetReset);

            while (true) {
                ConsumerRecords<String, String> records = consumer.poll(Duration.ofMillis(250));
                boolean metricsDirty = false;
                for (ConsumerRecord<String, String> rec : records) {
                    try {
                        String topic = rec.topic();
                        if (NewsCategories.UNSORTED_TOPIC.equals(topic)) {
                            NewsItem item = MAPPER.readValue(rec.value(), NewsItem.class);
                            synchronized (stateLock) {
                                articles.put(item.articleId(), item);
                            }
                            broadcast("article", item);
                        } else if (NewsCategories.RUN_STATUS_TOPIC.equals(topic)) {
                            RunStatusEvent ev = MAPPER.readValue(rec.value(), RunStatusEvent.class);
                            synchronized (stateLock) {
                                runStatus = ev;
                            }
                            broadcast("runStatus", ev);
                        } else if (NewsCategories.GROUND_TRUTH_TOPIC.equals(topic)) {
                            GroundTruthLabel label = MAPPER.readValue(rec.value(), GroundTruthLabel.class);
                            synchronized (stateLock) {
                                groundTruth.put(label.articleId(), label);
                            }
                            broadcast("groundTruth", label);
                            metricsDirty = true;
                        } else if (NewsCategories.DETECTOR_TRACE_TOPIC.equals(topic)) {
                            DetectorDecision decision = MAPPER.readValue(rec.value(), DetectorDecision.class);
                            synchronized (stateLock) {
                                decisions.put(decision.articleId(), decision);
                            }
                            broadcast("decision", decision);
                        } else if (NewsCategories.DETECTOR_TRACE_LLM_TOPIC.equals(topic)) {
                            DetectorDecision decision = MAPPER.readValue(rec.value(), DetectorDecision.class);
                            synchronized (stateLock) {
                                decisionsLlm.put(decision.articleId(), decision);
                            }
                            broadcast("decisionLlm", decision);
                        } else if (NewsCategories.BREAKING_TOPIC.equals(topic)) {
                            BreakingNewsAlert alert = MAPPER.readValue(rec.value(), BreakingNewsAlert.class);
                            synchronized (stateLock) {
                                breakingAlerts.putIfAbsent(alert.articleId(), alert);
                            }
                            broadcast("breaking", alert);
                            metricsDirty = true;
                        } else if (NewsCategories.BREAKING_LLM_TOPIC.equals(topic)) {
                            BreakingNewsAlert alert = MAPPER.readValue(rec.value(), BreakingNewsAlert.class);
                            synchronized (stateLock) {
                                breakingLlmAlerts.putIfAbsent(alert.articleId(), alert);
                            }
                            broadcast("breakingLlm", alert);
                            metricsDirty = true;
                        } else if (topic.startsWith(NewsCategories.CATEGORY_TOPIC_PREFIX)) {
                            String cat = topic.substring(NewsCategories.CATEGORY_TOPIC_PREFIX.length());
                            NewsItem item = MAPPER.readValue(rec.value(), NewsItem.class);
                            synchronized (stateLock) {
                                routedByCategory.computeIfAbsent(cat, k -> new ArrayList<>());
                                List<String> list = routedByCategory.get(cat);
                                if (!list.contains(item.articleId())) {
                                    list.add(item.articleId());
                                }
                                categoriesByArticle
                                    .computeIfAbsent(item.articleId(), k -> new LinkedHashSet<>())
                                    .add(cat);
                            }
                            broadcast("routed", Map.of(
                                "category", cat,
                                "topic", topic,
                                "articleId", item.articleId(),
                                "headline", item.headline()
                            ));
                        }
                    } catch (Exception e) {
                        LOG.warn("Failed to parse record from {}: {}", rec.topic(), e.getMessage());
                    }
                }
                if (metricsDirty) {
                    Map<String, Object> metrics;
                    Map<String, Object> metricsLlm;
                    synchronized (stateLock) {
                        metrics = computeMetricsLocked(breakingAlerts);
                        metricsLlm = computeMetricsLocked(breakingLlmAlerts);
                    }
                    broadcast("metrics", metrics);
                    broadcast("metricsLlm", metricsLlm);
                }
            }
        }
    }

    private Map<String, Object> computeMetricsLocked(Map<String, BreakingNewsAlert> alertsMap) {
        int tp = 0, fp = 0, fn = 0, tn = 0;
        Map<String, StoryStat> storyStats = new LinkedHashMap<>();

        for (GroundTruthLabel label : groundTruth.values()) {
            BreakingNewsAlert alert = alertsMap.get(label.articleId());
            boolean predicted = alert != null;
            if (label.breaking()) {
                StoryStat stat = storyStats.computeIfAbsent(
                    label.storyId(),
                    id -> new StoryStat(id, label.storySummary())
                );
                stat.articleCount++;
                stat.firstPublishedMs = Math.min(stat.firstPublishedMs, label.publishedAtEpochMs());
                if (predicted) {
                    tp++;
                    stat.detectedCount++;
                    stat.firstDetectedMs = Math.min(stat.firstDetectedMs, alert.detectedAtEpochMs());
                } else {
                    fn++;
                }
            } else {
                if (predicted) {
                    fp++;
                } else {
                    tn++;
                }
            }
        }

        double precision = (tp + fp) == 0 ? 1.0 : (double) tp / (tp + fp);
        double recall = (tp + fn) == 0 ? 1.0 : (double) tp / (tp + fn);
        double f1 = (precision + recall) == 0 ? 0.0 : 2.0 * precision * recall / (precision + recall);

        List<Map<String, Object>> storiesList = new ArrayList<>();
        int detectedStories = 0;
        for (StoryStat s : storyStats.values()) {
            boolean det = s.detectedCount > 0;
            if (det) {
                detectedStories++;
            }
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("storyId", s.storyId);
            m.put("storySummary", s.storySummary);
            m.put("articleCount", s.articleCount);
            m.put("detectedCount", s.detectedCount);
            m.put("detected", det);
            if (det && s.firstPublishedMs < Long.MAX_VALUE && s.firstDetectedMs < Long.MAX_VALUE) {
                m.put("latencySeconds", Math.max(0.0, (s.firstDetectedMs - s.firstPublishedMs) / 1000.0));
            } else {
                m.put("latencySeconds", null);
            }
            storiesList.add(m);
        }

        Map<String, Object> metrics = new LinkedHashMap<>();
        metrics.put("articlesSeen", groundTruth.size());
        metrics.put("tp", tp);
        metrics.put("fp", fp);
        metrics.put("fn", fn);
        metrics.put("tn", tn);
        metrics.put("precision", precision);
        metrics.put("recall", recall);
        metrics.put("f1", f1);
        metrics.put("detectedStories", detectedStories);
        metrics.put("totalStories", storyStats.size());
        metrics.put("stories", storiesList);
        return metrics;
    }

    private Map<String, List<String>> deepCopyCategoryMap() {
        Map<String, List<String>> copy = new LinkedHashMap<>();
        for (Map.Entry<String, List<String>> e : routedByCategory.entrySet()) {
            copy.put(e.getKey(), new ArrayList<>(e.getValue()));
        }
        return copy;
    }

    private Map<String, List<String>> deepCopyArticleCategories() {
        Map<String, List<String>> copy = new LinkedHashMap<>();
        for (Map.Entry<String, Set<String>> e : categoriesByArticle.entrySet()) {
            copy.put(e.getKey(), new ArrayList<>(e.getValue()));
        }
        return copy;
    }

    private void broadcast(String eventName, Object payload) {
        if (sseClients.isEmpty()) {
            return;
        }
        try {
            String json = MAPPER.writeValueAsString(payload);
            String frame = "event: " + eventName + "\ndata: " + json + "\n\n";
            for (SseClient client : sseClients) {
                try {
                    client.sendRaw(frame);
                } catch (IOException e) {
                    sseClients.remove(client);
                    client.closeQuietly();
                }
            }
        } catch (Exception e) {
            LOG.warn("SSE serialization error: {}", e.getMessage());
        }
    }

    private static String env(String key, String fallback) {
        String v = System.getenv(key);
        return (v == null || v.isBlank()) ? fallback : v.trim();
    }

    private static final class StoryStat {
        final String storyId;
        final String storySummary;
        int articleCount = 0;
        int detectedCount = 0;
        long firstPublishedMs = Long.MAX_VALUE;
        long firstDetectedMs = Long.MAX_VALUE;

        StoryStat(String storyId, String storySummary) {
            this.storyId = storyId;
            this.storySummary = storySummary;
        }
    }

    private static final class SseClient {
        final HttpExchange exchange;
        final OutputStream out;

        SseClient(HttpExchange exchange, OutputStream out) {
            this.exchange = exchange;
            this.out = out;
        }

        synchronized void sendRaw(String s) throws IOException {
            out.write(s.getBytes(StandardCharsets.UTF_8));
            out.flush();
        }

        void closeQuietly() {
            try {
                exchange.close();
            } catch (Exception ignored) {
            }
        }
    }
}
