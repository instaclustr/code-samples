package local.newsdemo;

import com.fasterxml.jackson.databind.JsonNode;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Lightweight local Ollama HTTP client for:
 * <ul>
 *   <li>News article generation ({@code /api/generate} with JSON mode)</li>
 *   <li>Embeddings ({@code /api/embed}, defaulting to {@code nomic-embed-text} with fallback to {@code llama3:latest})</li>
 *   <li>Optional Stage-2 breaking-news cluster verification ({@code /api/generate})</li>
 * </ul>
 */
public class OllamaClient implements EmbeddingService {

    private static final Logger LOG = LoggerFactory.getLogger(OllamaClient.class);

    private final String baseUrl;
    private final String chatModel;
    private volatile String embedModel;
    private final boolean llmVerifyEnabled;
    private final HttpClient http;

    public OllamaClient(String baseUrl, String chatModel, String embedModel, boolean llmVerifyEnabled) {
        this.baseUrl = baseUrl.endsWith("/") ? baseUrl.substring(0, baseUrl.length() - 1) : baseUrl;
        this.chatModel = chatModel;
        this.embedModel = embedModel;
        this.llmVerifyEnabled = llmVerifyEnabled;
        this.http = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(10))
            .build();
    }

    public static OllamaClient fromEnv() {
        String baseUrl = env("OLLAMA_BASE_URL", "http://localhost:11434");
        String chatModel = env("OLLAMA_MODEL", "llama3:latest");
        String embedModel = env("OLLAMA_EMBED_MODEL", "nomic-embed-text");
        boolean verify = Boolean.parseBoolean(env("BREAKING_LLM_VERIFY", "false"));
        return new OllamaClient(baseUrl, chatModel, embedModel, verify);
    }

    private static String env(String key, String fallback) {
        String v = System.getenv(key);
        return (v == null || v.isBlank()) ? fallback : v.trim();
    }

    public String generateJson(String prompt) {
        Map<String, Object> body = new HashMap<>();
        body.put("model", chatModel);
        body.put("prompt", prompt);
        body.put("format", "json");
        body.put("stream", false);
        body.put("options", Map.of("temperature", 0.8));

        JsonNode resp = postJson("/api/generate", body, Duration.ofSeconds(120));
        return resp.path("response").asText("");
    }

    @Override
    public float[] embed(String text) {
        try {
            return callEmbed(embedModel, text);
        } catch (RuntimeException ex) {
            if (!embedModel.equals(chatModel)) {
                LOG.warn("Embedding model '{}' failed ({}); falling back to '{}'",
                    embedModel, ex.getMessage(), chatModel);
                this.embedModel = chatModel;
                return callEmbed(chatModel, text);
            }
            throw ex;
        }
    }

    private float[] callEmbed(String model, String text) {
        Map<String, Object> body = Map.of(
            "model", model,
            "input", text
        );
        JsonNode resp = postJson("/api/embed", body, Duration.ofSeconds(60));
        JsonNode embeddings = resp.path("embeddings");
        if (!embeddings.isArray() || embeddings.isEmpty()) {
            throw new IllegalStateException("Ollama /api/embed returned no embeddings for model " + model);
        }
        JsonNode first = embeddings.get(0);
        float[] vec = new float[first.size()];
        for (int i = 0; i < first.size(); i++) {
            vec[i] = (float) first.get(i).asDouble();
        }
        return vec;
    }

    @Override
    public VerificationResult verifyCluster(NewsItem candidate, List<NewsItem> similarArticles) {
        if (!llmVerifyEnabled) {
            return new VerificationResult(true, "Vector-only mode (LLM verify off)");
        }
        StringBuilder sb = new StringBuilder();
        sb.append("You are a breaking-news editor. Determine whether the following news articles ");
        sb.append("describe the SAME unfolding breaking news event (true) or are merely unrelated ");
        sb.append("articles in a similar general topic (false).\n\n");
        sb.append("Respond ONLY with JSON: {\"isBreaking\": true|false, \"reason\": \"short explanation\"}\n\n");
        sb.append("Candidate article:\n- Headline: ").append(candidate.headline()).append("\n");
        sb.append("  Excerpt: ").append(truncate(candidate.article(), 240)).append("\n\n");
        sb.append("Recent similar articles in the last 60 seconds:\n");
        for (NewsItem item : similarArticles) {
            sb.append("- Headline: ").append(item.headline()).append("\n");
            sb.append("  Excerpt: ").append(truncate(item.article(), 180)).append("\n");
        }
        try {
            String raw = generateJson(sb.toString());
            JsonNode node = JsonSerde.MAPPER.readTree(raw);
            boolean ok = node.path("isBreaking").asBoolean(false);
            String reason = node.path("reason").asText("no reason");
            return new VerificationResult(ok, reason);
        } catch (Exception e) {
            LOG.warn("LLM verification failed, defaulting to vector match: {}", e.getMessage());
            return new VerificationResult(true, "LLM verify error fallback: " + e.getMessage());
        }
    }

    private JsonNode postJson(String path, Map<String, Object> body, Duration timeout) {
        try {
            String json = JsonSerde.MAPPER.writeValueAsString(body);
            HttpRequest req = HttpRequest.newBuilder()
                .uri(URI.create(baseUrl + path))
                .timeout(timeout)
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(json))
                .build();
            HttpResponse<String> resp = http.send(req, HttpResponse.BodyHandlers.ofString());
            if (resp.statusCode() < 200 || resp.statusCode() >= 300) {
                throw new IllegalStateException("HTTP " + resp.statusCode() + " from Ollama " + path + ": " + truncate(resp.body(), 200));
            }
            return JsonSerde.MAPPER.readTree(resp.body());
        } catch (IOException | InterruptedException e) {
            if (e instanceof InterruptedException) {
                Thread.currentThread().interrupt();
            }
            throw new IllegalStateException("Failed calling Ollama " + path + ": " + e.getMessage(), e);
        }
    }

    private static String truncate(String s, int max) {
        if (s == null) {
            return "";
        }
        return s.length() <= max ? s : s.substring(0, max) + "...";
    }
}
