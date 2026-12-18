package local.newsdemo;

import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;
import java.util.function.IntSupplier;
import org.apache.kafka.clients.admin.Admin;
import org.apache.kafka.clients.admin.AdminClientConfig;
import org.apache.kafka.clients.admin.RecordsToDelete;
import org.apache.kafka.clients.admin.TopicDescription;
import org.apache.kafka.common.TopicPartition;
import org.apache.kafka.common.TopicPartitionInfo;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Starts, pauses, resumes and stops a demo run from the Web GUI.
 *
 * <ul>
 *   <li><b>Start</b> makes sure both Kafka Streams detectors (vector-only and vector + LLM) are RUNNING
 *       (launching them with unique application IDs and {@code latest} offsets if needed), clears the view,
 *       and launches {@link NewsGeneratorProducerMain} as a child process.</li>
 *   <li><b>Pause / Resume</b> sends SIGSTOP / SIGCONT to the generator process, so generation halts
 *       immediately without touching Kafka.</li>
 *   <li><b>Stop</b> kills the generator process. The detectors stay warm for the next run.</li>
 * </ul>
 *
 * Status changes are published to {@code news-run-status} so every open GUI updates via SSE.
 */
final class DemoRunController {

    private static final Logger LOG = LoggerFactory.getLogger(DemoRunController.class);
    private static final long DETECTOR_READY_TIMEOUT_MS = 90_000L;

    private final String bootstrap;
    private final String classpath;
    private final Path logDir;
    private final Consumer<RunStatusEvent> publisher;
    private final Runnable onRunStart;
    private final IntSupplier publishedCount;

    private Process generator;
    private String runId;
    private int expectedArticles;
    private int totalMinutes;
    private boolean paused;
    private String selectedBackend = VectorStoreFactory.backendId();
    private String runningBackend = null;

    DemoRunController(
        String bootstrap,
        String classpath,
        Path logDir,
        Consumer<RunStatusEvent> publisher,
        Runnable onRunStart,
        IntSupplier publishedCount
    ) {
        this.bootstrap = bootstrap;
        this.classpath = classpath;
        this.logDir = logDir;
        this.publisher = publisher;
        this.onRunStart = onRunStart;
        this.publishedCount = publishedCount;
    }

    synchronized Map<String, Object> start(int minutes, int articlesPerMinute) throws IOException, InterruptedException {
        if (isGeneratorAlive()) {
            throw new IllegalStateException("A run is already in progress");
        }
        List<BackendHealthChecker.BackendHealth> failures =
            BackendHealthChecker.checkRequiredFailures(selectedBackend);
        if (!failures.isEmpty()) {
            String summary = failures.stream()
                .map(h -> h.label() + ": " + h.detail())
                .reduce((a, b) -> a + "; " + b)
                .orElse("");
            throw new IllegalStateException("Cannot start run — backend not ready: " + summary);
        }
        Files.createDirectories(logDir);
        ensureDetectorsRunning();

        onRunStart.run();

        runId = "run-" + UUID.randomUUID().toString().substring(0, 8);
        totalMinutes = minutes;
        expectedArticles = minutes * articlesPerMinute;

        ProcessBuilder pb = new ProcessBuilder(javaBinary(), "-cp", classpath, NewsGeneratorProducerMain.class.getName());
        pb.environment().put("KAFKA_BOOTSTRAP_SERVERS", bootstrap);
        pb.environment().put("RUN_ID", runId);
        pb.environment().put("DEMO_MINUTES", String.valueOf(minutes));
        pb.environment().put("ARTICLES_PER_MINUTE", String.valueOf(articlesPerMinute));
        pb.environment().put("BREAKING_EVERY_N_MINUTES", "2");
        pb.environment().put("BREAKING_ARTICLES_PER_BURST", "4");
        pb.redirectErrorStream(true);
        pb.redirectOutput(logDir.resolve("generator-" + runId + ".log").toFile());
        generator = pb.start();
        paused = false;
        LOG.info("Started generator {} ({} min x {}/min)", runId, minutes, articlesPerMinute);
        return status();
    }

    synchronized Map<String, Object> pause() throws IOException, InterruptedException {
        requireAlive();
        if (paused) {
            throw new IllegalStateException("Run is already paused");
        }
        signal("STOP");
        paused = true;
        publish("PAUSED");
        return status();
    }

    synchronized Map<String, Object> resume() throws IOException, InterruptedException {
        requireAlive();
        if (!paused) {
            throw new IllegalStateException("Run is not paused");
        }
        signal("CONT");
        paused = false;
        publish("RUNNING");
        return status();
    }

    synchronized Map<String, Object> stop() throws InterruptedException {
        if (!isGeneratorAlive()) {
            throw new IllegalStateException("No run in progress");
        }
        generator.destroyForcibly();
        generator.waitFor(5, TimeUnit.SECONDS);
        paused = false;
        publish("STOPPED");
        generator = null;
        return status();
    }

    /**
     * Returns the demo to a clean slate: stops the generator, stops both detectors, deletes every record
     * from all demo topics (articles, ground truth, traces, alerts, routing and run status), then clears the view.
     * The detectors start with fresh state the next time a run starts, because each launch uses a new app ID.
     */
    synchronized Map<String, Object> reset(Runnable clearView) throws Exception {
        if (isGeneratorAlive()) {
            generator.destroyForcibly();
            generator.waitFor(5, TimeUnit.SECONDS);
        }
        generator = null;
        paused = false;
        runId = null;
        expectedArticles = 0;
        totalMinutes = 0;

        stopDetectors();
        runningBackend = null;
        int purged = purgeDemoTopics();
        // Give the GUI consumer a moment to drain records it had already fetched before the purge.
        Thread.sleep(1500);
        clearView.run();

        LOG.info("Reset complete: purged {} topic partitions", purged);
        Map<String, Object> result = status();
        result.put("purgedPartitions", purged);
        return result;
    }

    synchronized String selectedBackend() {
        return selectedBackend;
    }

    synchronized Map<String, Object> setBackend(String backend) throws IOException, InterruptedException {
        if (isGeneratorAlive()) {
            throw new IllegalStateException("Stop the current run before changing the vector backend");
        }
        String norm = backend == null ? "" : backend.trim().toLowerCase();
        if (!Set.of("rocksdb", "qdrant", "pgvector", "opensearch", "all").contains(norm)) {
            throw new IllegalArgumentException("Unknown backend: " + backend);
        }
        if (!norm.equals(selectedBackend)) {
            selectedBackend = norm;
            runningBackend = null;
            stopDetectors();
            LOG.info("Switched vector backend to {} (detectors will relaunch on next Start)", selectedBackend);
        }
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("ok", true);
        m.put("id", selectedBackend);
        m.put("label", VectorStoreFactory.backendLabel(selectedBackend));
        return m;
    }

    synchronized Map<String, Object> status() {
        Map<String, Object> m = new LinkedHashMap<>();
        String state = !isGeneratorAlive() ? "IDLE" : (paused ? "PAUSED" : "RUNNING");
        m.put("ok", true);
        m.put("state", state);
        m.put("runId", runId);
        m.put("expectedArticles", expectedArticles);
        return m;
    }

    // ----- internals -----

    private boolean isGeneratorAlive() {
        return generator != null && generator.isAlive();
    }

    private void requireAlive() {
        if (!isGeneratorAlive()) {
            throw new IllegalStateException("No run in progress");
        }
    }

    private void signal(String sig) throws IOException, InterruptedException {
        new ProcessBuilder("kill", "-" + sig, String.valueOf(generator.pid())).start().waitFor();
    }

    private void publish(String status) {
        publisher.accept(new RunStatusEvent(
            runId, status, expectedArticles, publishedCount.getAsInt(), totalMinutes, System.currentTimeMillis()
        ));
    }

    /** Ensures the required detectors for {@code selectedBackend} are RUNNING, launching fresh ones if needed. */
    private void ensureDetectorsRunning() throws IOException, InterruptedException {
        int needed = "all".equals(selectedBackend) ? 4 : 2;
        if (selectedBackend.equals(runningBackend) && countStreamsProcesses() >= needed) {
            LOG.info("Kafka Streams detectors for '{}' already running; reusing them", selectedBackend);
            return;
        }
        stopDetectors();
        String ts = String.valueOf(System.currentTimeMillis() / 1000);
        List<Path> logs = new ArrayList<>();

        if ("all".equals(selectedBackend)) {
            LOG.info("Starting all 4 vector-search detectors side-by-side (RocksDB + Qdrant + pgvector + OpenSearch)");
            logs.add(launchDetector(ts, "rocksdb", "ai-news-rocksdb-" + ts,
                NewsCategories.BREAKING_TOPIC, NewsCategories.DETECTOR_TRACE_TOPIC, true, false));
            logs.add(launchDetector(ts, "qdrant", "ai-news-qdrant-" + ts,
                NewsCategories.BREAKING_QDRANT_TOPIC, NewsCategories.DETECTOR_TRACE_QDRANT_TOPIC, false, false));
            logs.add(launchDetector(ts, "pgvector", "ai-news-pgvector-" + ts,
                NewsCategories.BREAKING_PGVECTOR_TOPIC, NewsCategories.DETECTOR_TRACE_PGVECTOR_TOPIC, false, false));
            logs.add(launchDetector(ts, "opensearch", "ai-news-opensearch-" + ts,
                NewsCategories.BREAKING_OPENSEARCH_TOPIC, NewsCategories.DETECTOR_TRACE_OPENSEARCH_TOPIC, false, false));
        } else {
            LOG.info("Starting Kafka Streams detectors on '{}' (vector-only + vector + LLM)", selectedBackend);
            logs.add(launchDetector(ts, selectedBackend, "ai-news-breaking-detector-" + ts,
                NewsCategories.BREAKING_TOPIC, NewsCategories.DETECTOR_TRACE_TOPIC, true, false));
            logs.add(launchDetector(ts, selectedBackend, "ai-news-llm-verify-" + ts,
                NewsCategories.BREAKING_LLM_TOPIC, NewsCategories.DETECTOR_TRACE_LLM_TOPIC, false, true));
        }

        waitForRunning(logs);
        runningBackend = selectedBackend;
    }

    private Path launchDetector(
        String ts,
        String backend,
        String appId,
        String breakingTopic,
        String traceTopic,
        boolean enableRouting,
        boolean llmVerify
    ) throws IOException {
        Path log = logDir.resolve("streams-" + backend + (llmVerify ? "-llm-" : "-") + ts + ".log");
        ProcessBuilder pb = new ProcessBuilder(javaBinary(), "-cp", classpath, NewsStreamsApplication.class.getName());
        pb.environment().put("KAFKA_BOOTSTRAP_SERVERS", bootstrap);
        pb.environment().put("VECTOR_BACKEND", backend);
        pb.environment().put("STREAMS_APP_ID", appId);
        pb.environment().put("STREAMS_OFFSET_RESET", "latest");
        pb.environment().put("BREAKING_TOPIC", breakingTopic);
        pb.environment().put("DETECTOR_TRACE_TOPIC", traceTopic);
        pb.environment().put("ENABLE_CATEGORY_ROUTING", String.valueOf(enableRouting));
        pb.environment().put("BREAKING_LLM_VERIFY", String.valueOf(llmVerify));
        pb.redirectErrorStream(true);
        pb.redirectOutput(log.toFile());
        pb.start();
        return log;
    }

    private void waitForRunning(List<Path> logs) throws IOException, InterruptedException {
        long deadline = System.currentTimeMillis() + DETECTOR_READY_TIMEOUT_MS;
        while (System.currentTimeMillis() < deadline) {
            boolean allReady = true;
            for (Path log : logs) {
                if (!logContains(log, "to RUNNING")) {
                    allReady = false;
                    break;
                }
            }
            if (allReady) {
                return;
            }
            Thread.sleep(500);
        }
        throw new IllegalStateException("Detectors did not reach RUNNING within 90s; see " + logDir);
    }

    /** Stops all Kafka Streams detectors and waits for them to exit (SIGKILL as a last resort). */
    private static void stopDetectors() throws IOException, InterruptedException {
        new ProcessBuilder("pkill", "-f", "local.newsdemo.NewsStreamsApplication").start().waitFor();
        long deadline = System.currentTimeMillis() + 15_000L;
        while (countStreamsProcesses() > 0 && System.currentTimeMillis() < deadline) {
            Thread.sleep(300);
        }
        if (countStreamsProcesses() > 0) {
            new ProcessBuilder("pkill", "-9", "-f", "local.newsdemo.NewsStreamsApplication").start().waitFor();
            Thread.sleep(1000);
        }
    }

    /** Every topic the demo writes to: the fixed topics plus the 20 news.&lt;category&gt; topics. */
    static List<String> demoTopics() {
        List<String> topics = new ArrayList<>(List.of(
            NewsCategories.UNSORTED_TOPIC,
            NewsCategories.BREAKING_TOPIC,
            NewsCategories.BREAKING_LLM_TOPIC,
            NewsCategories.GROUND_TRUTH_TOPIC,
            NewsCategories.DETECTOR_TRACE_TOPIC,
            NewsCategories.DETECTOR_TRACE_LLM_TOPIC,
            NewsCategories.BREAKING_QDRANT_TOPIC,
            NewsCategories.DETECTOR_TRACE_QDRANT_TOPIC,
            NewsCategories.BREAKING_PGVECTOR_TOPIC,
            NewsCategories.DETECTOR_TRACE_PGVECTOR_TOPIC,
            NewsCategories.BREAKING_OPENSEARCH_TOPIC,
            NewsCategories.DETECTOR_TRACE_OPENSEARCH_TOPIC,
            NewsCategories.BREAKING_SUMMARY_TOPIC,
            NewsCategories.RUN_STATUS_TOPIC
        ));
        for (String cat : NewsCategories.ALL) {
            topics.add(NewsCategories.topicFor(cat));
        }
        return topics;
    }

    /** Deletes all records up to the high watermark (offset -1) on every partition of the demo topics. */
    private int purgeDemoTopics() throws Exception {
        Properties p = new Properties();
        p.put(AdminClientConfig.BOOTSTRAP_SERVERS_CONFIG, bootstrap);
        try (Admin admin = Admin.create(p)) {
            Set<String> existing = admin.listTopics().names().get(15, TimeUnit.SECONDS);
            List<String> topics = demoTopics().stream().filter(existing::contains).toList();
            if (topics.isEmpty()) {
                return 0;
            }
            Map<String, TopicDescription> descriptions =
                admin.describeTopics(topics).allTopicNames().get(15, TimeUnit.SECONDS);
            Map<TopicPartition, RecordsToDelete> toDelete = new HashMap<>();
            for (TopicDescription td : descriptions.values()) {
                for (TopicPartitionInfo pi : td.partitions()) {
                    toDelete.put(new TopicPartition(td.name(), pi.partition()), RecordsToDelete.beforeOffset(-1L));
                }
            }
            admin.deleteRecords(toDelete).all().get(30, TimeUnit.SECONDS);
            return toDelete.size();
        }
    }

    private static boolean logContains(Path log, String text) throws IOException {
        return Files.exists(log) && Files.readString(log).contains(text);
    }

    private static int countStreamsProcesses() throws IOException, InterruptedException {
        Process p = new ProcessBuilder("pgrep", "-f", "local.newsdemo.NewsStreamsApplication").start();
        String out = new String(p.getInputStream().readAllBytes());
        p.waitFor();
        return (int) out.lines().filter(s -> !s.isBlank()).count();
    }

    private static String javaBinary() {
        return ProcessHandle.current().info().command().orElse("java");
    }
}
