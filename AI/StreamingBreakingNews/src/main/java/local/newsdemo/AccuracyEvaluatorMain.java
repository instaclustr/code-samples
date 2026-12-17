package local.newsdemo;

import java.time.Duration;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.Set;
import java.util.UUID;
import org.apache.kafka.clients.consumer.ConsumerConfig;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.apache.kafka.clients.consumer.ConsumerRecords;
import org.apache.kafka.clients.consumer.KafkaConsumer;
import org.apache.kafka.common.serialization.StringDeserializer;

/**
 * Independent accuracy evaluator ("no cheating"):
 * consumes {@code news-ground-truth} (from the generator) and {@code news-breaking}
 * (from the Kafka Streams detector) and prints live Precision, Recall, F1,
 * false positives, missed breaking articles, and per-story detection latency.
 */
public final class AccuracyEvaluatorMain {

    public static void main(String[] args) {
        String bootstrap = env("KAFKA_BOOTSTRAP_SERVERS", "localhost:9092");
        String groupId = env("EVAL_GROUP_ID", "news-accuracy-eval-" + UUID.randomUUID().toString().substring(0, 8));

        Properties props = new Properties();
        props.put(ConsumerConfig.BOOTSTRAP_SERVERS_CONFIG, bootstrap);
        props.put(ConsumerConfig.GROUP_ID_CONFIG, groupId);
        props.put(ConsumerConfig.AUTO_OFFSET_RESET_CONFIG, "earliest");
        props.put(ConsumerConfig.KEY_DESERIALIZER_CLASS_CONFIG, StringDeserializer.class.getName());
        props.put(ConsumerConfig.VALUE_DESERIALIZER_CLASS_CONFIG, StringDeserializer.class.getName());

        Map<String, GroundTruthLabel> truthByArticle = new LinkedHashMap<>();
        Map<String, BreakingNewsAlert> detectedByArticle = new LinkedHashMap<>();

        try (KafkaConsumer<String, String> consumer = new KafkaConsumer<>(props)) {
            consumer.subscribe(List.of(NewsCategories.GROUND_TRUTH_TOPIC, NewsCategories.BREAKING_TOPIC));
            System.out.println("Accuracy Evaluator listening on " + NewsCategories.GROUND_TRUTH_TOPIC
                + " and " + NewsCategories.BREAKING_TOPIC + " (Ctrl+C to stop)...");

            long lastReport = System.currentTimeMillis();
            while (true) {
                ConsumerRecords<String, String> records = consumer.poll(Duration.ofMillis(500));
                for (ConsumerRecord<String, String> rec : records) {
                    try {
                        if (NewsCategories.GROUND_TRUTH_TOPIC.equals(rec.topic())) {
                            GroundTruthLabel label = JsonSerde.MAPPER.readValue(rec.value(), GroundTruthLabel.class);
                            truthByArticle.put(label.articleId(), label);
                        } else if (NewsCategories.BREAKING_TOPIC.equals(rec.topic())) {
                            BreakingNewsAlert alert = JsonSerde.MAPPER.readValue(rec.value(), BreakingNewsAlert.class);
                            detectedByArticle.putIfAbsent(alert.articleId(), alert);
                        }
                    } catch (Exception e) {
                        System.err.println("Parse error on " + rec.topic() + ": " + e.getMessage());
                    }
                }
                long now = System.currentTimeMillis();
                if (now - lastReport >= 15_000 && !truthByArticle.isEmpty()) {
                    printReport(truthByArticle, detectedByArticle);
                    lastReport = now;
                }
            }
        }
    }

    private static void printReport(
        Map<String, GroundTruthLabel> truthByArticle,
        Map<String, BreakingNewsAlert> detectedByArticle
    ) {
        int tp = 0, fp = 0, fn = 0, tn = 0;
        Set<String> trueStories = new LinkedHashSet<>();
        Set<String> detectedStories = new LinkedHashSet<>();
        Map<String, Long> storyFirstPublished = new LinkedHashMap<>();
        Map<String, Long> storyFirstDetected = new LinkedHashMap<>();

        for (GroundTruthLabel label : truthByArticle.values()) {
            BreakingNewsAlert alert = detectedByArticle.get(label.articleId());
            boolean predicted = alert != null;
            if (label.breaking()) {
                trueStories.add(label.storyId());
                storyFirstPublished.merge(label.storyId(), label.publishedAtEpochMs(), Math::min);
                if (predicted) {
                    tp++;
                    detectedStories.add(label.storyId());
                    storyFirstDetected.merge(label.storyId(), alert.detectedAtEpochMs(), Math::min);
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

        System.out.println("\n================ BREAKING NEWS ACCURACY REPORT ================");
        System.out.printf("Articles seen: %d  (TP=%d, FP=%d, FN=%d, TN=%d)%n",
            truthByArticle.size(), tp, fp, fn, tn);
        System.out.printf("Precision: %.1f%%   Recall: %.1f%%   F1: %.1f%%%n",
            precision * 100, recall * 100, f1 * 100);
        System.out.printf("Breaking stories detected: %d / %d%n", detectedStories.size(), trueStories.size());
        for (String storyId : trueStories) {
            Long pub = storyFirstPublished.get(storyId);
            Long det = storyFirstDetected.get(storyId);
            if (det != null && pub != null) {
                System.out.printf("  - Story %-12s: DETECTED (latency %.1fs from 1st article)%n",
                    storyId, (det - pub) / 1000.0);
            } else {
                System.out.printf("  - Story %-12s: MISSED%n", storyId);
            }
        }
        System.out.println("===============================================================\n");
    }

    private static String env(String key, String fallback) {
        String v = System.getenv(key);
        return (v == null || v.isBlank()) ? fallback : v.trim();
    }
}
