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
        int purged = purgeDemoTopics();
        // Give the GUI consumer a moment to drain records it had already fetched before the purge.
        Thread.sleep(1500);
        clearView.run();

        LOG.info("Reset complete: purged {} topic partitions", purged);
        Map<String, Object> result = status();
        result.put("purgedPartitions", purged);
        return result;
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

    /** Ensures both detectors are RUNNING, launching fresh ones (unique app IDs, latest offsets) if needed. */
    private void ensureDetectorsRunning() throws IOException, InterruptedException {
        if (countStreamsProcesses() >= 2) {
            LOG.info("Both Kafka Streams detectors already running; reusing them");
            return;
        }
        LOG.info("Starting Kafka Streams detectors (vector-only + vector + LLM)");
        new ProcessBuilder("pkill", "-f", "local.newsdemo.NewsStreamsApplication").start().waitFor();
        Thread.sleep(1500);

        String ts = String.valueOf(System.currentTimeMillis() / 1000);
        Path vectorLog = logDir.resolve("streams-vector-" + ts + ".log");
        Path llmLog = logDir.resolve("streams-llm-" + ts + ".log");

        ProcessBuilder vector = new ProcessBuilder(javaBinary(), "-cp", classpath, NewsStreamsApplication.class.getName());
        vector.environment().put("KAFKA_BOOTSTRAP_SERVERS", bootstrap);
        vector.environment().put("STREAMS_APP_ID", "ai-news-breaking-detector-" + ts);
        vector.environment().put("STREAMS_OFFSET_RESET", "latest");
        vector.redirectErrorStream(true);
        vector.redirectOutput(vectorLog.toFile());
        vector.start();

        ProcessBuilder llm = new ProcessBuilder(javaBinary(), "-cp", classpath, NewsStreamsApplication.class.getName());
        llm.environment().put("KAFKA_BOOTSTRAP_SERVERS", bootstrap);
        llm.environment().put("STREAMS_APP_ID", "ai-news-llm-verify-" + ts);
        llm.environment().put("STREAMS_OFFSET_RESET", "latest");
        llm.environment().put("BREAKING_LLM_VERIFY", "true");
        llm.environment().put("BREAKING_TOPIC", NewsCategories.BREAKING_LLM_TOPIC);
        llm.environment().put("DETECTOR_TRACE_TOPIC", NewsCategories.DETECTOR_TRACE_LLM_TOPIC);
        llm.environment().put("ENABLE_CATEGORY_ROUTING", "false");
        llm.redirectErrorStream(true);
        llm.redirectOutput(llmLog.toFile());
        llm.start();

        waitForRunning(vectorLog, llmLog);
    }

    private void waitForRunning(Path a, Path b) throws IOException, InterruptedException {
        long deadline = System.currentTimeMillis() + DETECTOR_READY_TIMEOUT_MS;
        while (System.currentTimeMillis() < deadline) {
            if (logContains(a, "to RUNNING") && logContains(b, "to RUNNING")) {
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
