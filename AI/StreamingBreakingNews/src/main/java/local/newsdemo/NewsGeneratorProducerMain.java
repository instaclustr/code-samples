package local.newsdemo;

import com.fasterxml.jackson.databind.JsonNode;
import java.util.ArrayList;
import java.util.List;
import java.util.Properties;
import java.util.Random;
import java.util.UUID;
import org.apache.kafka.clients.producer.KafkaProducer;
import org.apache.kafka.clients.producer.ProducerConfig;
import org.apache.kafka.clients.producer.ProducerRecord;
import org.apache.kafka.common.serialization.StringSerializer;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Local AI streaming news producer using Ollama ({@code llama3:latest}).
 *
 * <p>Generates short (~40-80 word) news articles across the 20 categories.
 * Every {@code BREAKING_EVERY_N_MINUTES} minutes, injects a breaking-news burst
 * (3-4 related articles from different angles/categories inside one minute)
 * interleaved with unrelated background news. Other minutes have zero breaking stories.
 *
 * <p>Publishes:
 * <ul>
 *   <li>Clean {@link NewsItem} (NO ground-truth label) to {@code news-unsorted}</li>
 *   <li>{@link GroundTruthLabel} to {@code news-ground-truth} (only for {@link AccuracyEvaluatorMain})</li>
 * </ul>
 */
public final class NewsGeneratorProducerMain {

    private static final Logger LOG = LoggerFactory.getLogger(NewsGeneratorProducerMain.class);

    private static final List<BreakingScenario> BREAKING_SCENARIOS = List.of(
        new BreakingScenario(
            "Major undersea fibre-optic cables severed in the North Atlantic disrupting global banking and cloud traffic",
            List.of("technology", "finance", "world", "cybersecurity", "business")
        ),
        new BreakingScenario(
            "Sudden volcanic eruption in Iceland sends ash plume across northern Europe grounding commercial flights",
            List.of("weather", "travel", "transport", "science", "world")
        ),
        new BreakingScenario(
            "Critical zero-day vulnerability exploited across major international hospital scheduling systems",
            List.of("cybersecurity", "health", "technology", "crime", "politics")
        ),
        new BreakingScenario(
            "Unprecedented solar geomagnetic storm knocks out regional power grids and satellite navigation",
            List.of("space", "energy", "science", "weather", "transport")
        ),
        new BreakingScenario(
            "Emergency central bank coordination announced after sudden sovereign bond market sell-off",
            List.of("finance", "business", "politics", "world")
        )
    );

    private static final List<String> BREAKING_ANGLES = List.of(
        "initial breaking alert and immediate impact",
        "official response from regulators or emergency services",
        "economic or industry fallout and expert reaction",
        "eyewitness accounts and recovery timeline update"
    );

    private static final List<String> REGIONS = List.of(
        "North America",
        "Latin America (LATAM)",
        "Europe",
        "UK & Ireland",
        "Nordics",
        "DACH (Germany, Austria, Switzerland)",
        "Middle East & North Africa (MENA)",
        "Sub-Saharan Africa",
        "South Asia",
        "East Asia",
        "Southeast Asia (ASEAN)",
        "Australia & New Zealand (ANZ)",
        "Central Asia",
        "Caribbean",
        "Balkans",
        "International"
    );

    public static void main(String[] args) throws Exception {
        String bootstrap = env("KAFKA_BOOTSTRAP_SERVERS", "localhost:9092");
        int totalMinutes = Integer.parseInt(env("DEMO_MINUTES", "6"));
        int articlesPerMinute = Integer.parseInt(env("ARTICLES_PER_MINUTE", "6"));
        int breakingEveryNMinutes = Integer.parseInt(env("BREAKING_EVERY_N_MINUTES", "2"));
        int breakingCountPerBurst = Integer.parseInt(env("BREAKING_ARTICLES_PER_BURST", "4"));
        boolean mockMode = Boolean.parseBoolean(env("NEWS_MOCK_MODE", "false"));

        OllamaClient ollama = OllamaClient.fromEnv();
        Random rng = new Random();

        Properties props = new Properties();
        props.put(ProducerConfig.BOOTSTRAP_SERVERS_CONFIG, bootstrap);
        props.put(ProducerConfig.KEY_SERIALIZER_CLASS_CONFIG, StringSerializer.class.getName());
        props.put(ProducerConfig.VALUE_SERIALIZER_CLASS_CONFIG, StringSerializer.class.getName());

        long intervalMs = Math.max(1000L, 60_000L / Math.max(1, articlesPerMinute));

        LOG.info("Starting AI News Generator (minutes={}, articles/min={}, breakingEvery={}m, burstSize={}, mockMode={})",
            totalMinutes, articlesPerMinute, breakingEveryNMinutes, breakingCountPerBurst, mockMode);

        try (KafkaProducer<String, String> producer = new KafkaProducer<>(props)) {
            String runId = env("RUN_ID", "run-" + UUID.randomUUID().toString().substring(0, 8));
            int expectedArticles = totalMinutes * articlesPerMinute;
            int publishedCount = 0;

            RunStatusEvent started = new RunStatusEvent(
                runId, "RUNNING", expectedArticles, 0, totalMinutes, System.currentTimeMillis()
            );
            producer.send(new ProducerRecord<>(
                NewsCategories.RUN_STATUS_TOPIC, runId, JsonSerde.MAPPER.writeValueAsString(started)
            )).get();

            int scenarioIdx = 0;

            for (int minute = 1; minute <= totalMinutes; minute++) {
                boolean isBreakingMinute = (minute % breakingEveryNMinutes == 0);
                BreakingScenario scenario = null;
                String storyId = null;

                if (isBreakingMinute) {
                    scenario = BREAKING_SCENARIOS.get(scenarioIdx % BREAKING_SCENARIOS.size());
                    scenarioIdx++;
                    storyId = "story-" + minute;
                    LOG.info("=== MINUTE {} [BREAKING BURST: {}] ===", minute, scenario.summary());
                } else {
                    LOG.info("=== MINUTE {} [QUIET / RANDOM NEWS ONLY] ===", minute);
                }

                // Decide which slots in this minute are breaking vs background
                List<Boolean> slots = new ArrayList<>();
                for (int i = 0; i < articlesPerMinute; i++) {
                    slots.add(isBreakingMinute && i < breakingCountPerBurst);
                }
                // Simple interleave so breaking articles are spread across the minute
                java.util.Collections.shuffle(slots, rng);

                int angleIdx = 0;
                for (int i = 0; i < articlesPerMinute; i++) {
                    long slotStart = System.currentTimeMillis();
                    boolean breaking = slots.get(i);
                    String articleId = "art-m" + minute + "-" + (i + 1) + "-" + UUID.randomUUID().toString().substring(0, 6);

                    NewsItem item;
                    if (breaking) {
                        String angle = BREAKING_ANGLES.get(angleIdx % BREAKING_ANGLES.size());
                        angleIdx++;
                        item = mockMode
                            ? mockBreakingArticle(articleId, scenario, angle, rng)
                            : generateBreakingArticle(ollama, articleId, scenario, angle, rng);
                    } else {
                        item = mockMode
                            ? mockRandomArticle(articleId, rng)
                            : generateRandomArticle(ollama, articleId, rng);
                    }

                    // 1. Send clean NewsItem (NO ground-truth label) to news-unsorted
                    String itemJson = JsonSerde.MAPPER.writeValueAsString(item);
                    producer.send(new ProducerRecord<>(NewsCategories.UNSORTED_TOPIC, item.articleId(), itemJson)).get();

                    // 2. Send GroundTruthLabel ONLY to news-ground-truth (for AccuracyEvaluatorMain)
                    GroundTruthLabel truth = new GroundTruthLabel(
                        item.articleId(),
                        item.publishedAtEpochMs(),
                        breaking,
                        breaking ? storyId : "",
                        breaking ? scenario.summary() : "",
                        minute
                    );
                    String truthJson = JsonSerde.MAPPER.writeValueAsString(truth);
                    producer.send(new ProducerRecord<>(NewsCategories.GROUND_TRUTH_TOPIC, item.articleId(), truthJson)).get();
                    publishedCount++;

                    LOG.info("Published [m{} {}/{}] {} categories={} headline=\"{}\"",
                        minute, i + 1, articlesPerMinute,
                        breaking ? "BREAKING(" + storyId + ")" : "random",
                        item.categories(), item.headline());

                    long elapsed = System.currentTimeMillis() - slotStart;
                    long sleepMs = intervalMs - elapsed;
                    if (sleepMs > 0) {
                        Thread.sleep(sleepMs);
                    }
                }
            }

            RunStatusEvent finished = new RunStatusEvent(
                runId, "FINISHED", expectedArticles, publishedCount, totalMinutes, System.currentTimeMillis()
            );
            producer.send(new ProducerRecord<>(
                NewsCategories.RUN_STATUS_TOPIC, runId, JsonSerde.MAPPER.writeValueAsString(finished)
            )).get();
        }
        LOG.info("News generator finished {} minutes.", totalMinutes);
    }

    private static NewsItem generateRandomArticle(OllamaClient ollama, String articleId, Random rng) {
        String primary = NewsCategories.ALL.get(rng.nextInt(NewsCategories.ALL.size()));
        String region = REGIONS.get(rng.nextInt(REGIONS.size()));
        String setting = "International".equals(region)
            ? "Set it as an international story spanning multiple countries, naming specific cities, organisations, and details. "
            : "Set it in " + region + ", naming specific local cities, institutions, agencies, or people a reporter in that region would include. ";
        String prompt = "Write a short, realistic, standalone news article in the category '" + primary + "'. "
            + setting
            + "Keep the article body concise (40 to 80 words). "
            + "Pick 1 or 2 categories strictly from this list: " + String.join(", ", NewsCategories.ALL) + ". "
            + "Respond ONLY with JSON: {\"headline\": \"...\", \"categories\": [\"...\"], \"article\": \"...\"}";
        return parseGenerated(ollama, articleId, prompt, List.of(primary));
    }

    private static NewsItem generateBreakingArticle(
        OllamaClient ollama,
        String articleId,
        BreakingScenario scenario,
        String angle,
        Random rng
    ) {
        String cat1 = scenario.categories().get(rng.nextInt(scenario.categories().size()));
        String prompt = "Write a short, realistic breaking-news update about this unfolding event: "
            + scenario.summary() + ". "
            + "Focus on this angle: " + angle + ". "
            + "Keep the article body concise (40 to 80 words). "
            + "Pick 1 or 2 categories strictly from this list: " + String.join(", ", NewsCategories.ALL) + ". "
            + "Respond ONLY with JSON: {\"headline\": \"...\", \"categories\": [\"...\"], \"article\": \"...\"}";
        return parseGenerated(ollama, articleId, prompt, List.of(cat1));
    }

    private static NewsItem parseGenerated(
        OllamaClient ollama,
        String articleId,
        String prompt,
        List<String> fallbackCategories
    ) {
        try {
            String raw = ollama.generateJson(prompt);
            JsonNode node = JsonSerde.MAPPER.readTree(raw);
            String headline = node.path("headline").asText("Untitled News Update").trim();
            String article = node.path("article").asText("").trim();
            List<String> cats = new ArrayList<>();
            JsonNode catNode = node.path("categories");
            if (catNode.isArray()) {
                for (JsonNode c : catNode) {
                    String norm = NewsCategories.normalize(c.asText());
                    if (NewsCategories.isValid(norm) && !cats.contains(norm)) {
                        cats.add(norm);
                    }
                }
            }
            if (cats.isEmpty()) {
                cats = fallbackCategories;
            }
            return new NewsItem(articleId, System.currentTimeMillis(), headline, cats, article);
        } catch (Exception e) {
            LOG.warn("LLM generation parse error ({}), using fallback", e.getMessage());
            return new NewsItem(
                articleId,
                System.currentTimeMillis(),
                "News update in " + fallbackCategories.get(0),
                fallbackCategories,
                "Brief report generated as fallback for category " + fallbackCategories.get(0) + "."
            );
        }
    }

    private static NewsItem mockBreakingArticle(String articleId, BreakingScenario scenario, String angle, Random rng) {
        String cat = scenario.categories().get(rng.nextInt(scenario.categories().size()));
        return new NewsItem(
            articleId,
            System.currentTimeMillis(),
            "Update (" + angle + "): " + scenario.summary(),
            List.of(cat),
            "Breaking report covering " + angle + ". " + scenario.summary() + ". Authorities and analysts are monitoring developments closely."
        );
    }

    private static NewsItem mockRandomArticle(String articleId, Random rng) {
        String cat = NewsCategories.ALL.get(rng.nextInt(NewsCategories.ALL.size()));
        return new NewsItem(
            articleId,
            System.currentTimeMillis(),
            "Routine " + cat + " digest #" + rng.nextInt(10_000),
            List.of(cat),
            "A standalone brief covering everyday developments in " + cat + " with no connection to other stories."
        );
    }

    private static String env(String key, String fallback) {
        String v = System.getenv(key);
        return (v == null || v.isBlank()) ? fallback : v.trim();
    }

    private record BreakingScenario(String summary, List<String> categories) {}
}
