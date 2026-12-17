package local.newsdemo;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.io.IOException;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.Locale;

/**
 * External vector-search backend backed by OpenSearch's REST API (including Instaclustr managed OpenSearch).
 * No OpenSearch client library is needed.
 *
 * <p>Each article is stored as a document with a {@code knn_vector} field ({@code cosinesimil}, Lucene HNSW)
 * and an indexed {@code eventTimeMs} long field for window filtering. Because OpenSearch normalizes {@code _score}
 * rather than returning raw cosine similarity, exact cosine similarity is computed in Java from each hit's stored
 * vector so thresholds match RocksDB, Qdrant, and pgvector.
 *
 * <p>Writes use {@code refresh=wait_for}, so an article is searchable as soon as {@link #upsert} returns.
 */
public final class OpenSearchVectorWindowStore implements VectorWindowStore {

    private static final ObjectMapper MAPPER = JsonSerde.MAPPER;
    private static final String EVENT_TIME_FIELD = "eventTimeMs";

    private final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(10)).build();
    private final String baseUrl;
    private final String authHeader;
    private final String index;
    private final int candidateLimit;
    private boolean indexReady;

    public OpenSearchVectorWindowStore(
        String baseUrl, String username, String password, String index, int candidateLimit
    ) {
        this.baseUrl = baseUrl.endsWith("/") ? baseUrl.substring(0, baseUrl.length() - 1) : baseUrl;
        if (username != null && !username.isBlank()) {
            String creds = username + ":" + (password == null ? "" : password);
            this.authHeader = "Basic " + Base64.getEncoder().encodeToString(creds.getBytes(StandardCharsets.UTF_8));
        } else {
            this.authHeader = null;
        }
        this.index = sanitizeIndexName(index);
        this.candidateLimit = candidateLimit;
    }

    @Override
    public String backendName() {
        return "opensearch";
    }

    @Override
    public SearchResult search(float[] query, long sinceEpochMs, double minSimilarity, String excludeArticleId) {
        int k = candidateLimit + 1; // +1 leaves room to drop the excluded article itself
        ObjectNode body = MAPPER.createObjectNode();
        body.put("size", k);
        ObjectNode knnEmbedding = body.putObject("query").putObject("knn").putObject("embedding");
        knnEmbedding.set("vector", MAPPER.valueToTree(query));
        knnEmbedding.put("k", k);
        knnEmbedding.putObject("filter").putObject("range").putObject(EVENT_TIME_FIELD).put("gte", sinceEpochMs);

        HttpResponse<String> response = send("POST", indexPath("/_search"), json(body));
        if (response.statusCode() == 404) {
            // Index not created yet, so nothing has been stored in this window.
            return new SearchResult(List.of(), 0.0, null, 0);
        }
        JsonNode hits = parse(checked(response, "search").body()).path("hits").path("hits");

        List<SearchResult.Neighbor> matches = new ArrayList<>();
        double bestSim = 0.0;
        String bestMatchId = null;
        int candidates = 0;
        for (JsonNode hit : hits) {
            JsonNode source = hit.path("_source");
            String articleId = source.path("articleId").asText();
            if (articleId.equals(excludeArticleId)) {
                continue;
            }
            candidates++;
            float[] hitVec = toFloatArray(source.path("embedding"));
            double sim = VectorMath.cosineSimilarity(query, hitVec);
            if (sim > bestSim) {
                bestSim = sim;
                bestMatchId = articleId;
            }
            if (sim >= minSimilarity) {
                matches.add(new SearchResult.Neighbor(toWindowed(source), sim));
            }
        }
        return new SearchResult(matches, bestSim, bestMatchId, candidates);
    }

    @Override
    public void upsert(WindowedArticle article) {
        ensureIndex(article.embedding().length);
        ObjectNode doc = MAPPER.createObjectNode();
        doc.put("articleId", article.item().articleId());
        doc.put(EVENT_TIME_FIELD, article.eventTimeMs());
        doc.put("emittedAsBreaking", article.emittedAsBreaking());
        doc.set("item", MAPPER.valueToTree(article.item()));
        doc.set("embedding", MAPPER.valueToTree(article.embedding()));

        String docPath = indexPath("/_doc/" + encodeId(article.item().articleId()) + "?refresh=wait_for");
        checked(send("PUT", docPath, json(doc)), "upsert");
    }

    @Override
    public void markEmitted(String articleId) {
        if (!indexReady) {
            return;
        }
        ObjectNode body = MAPPER.createObjectNode();
        body.putObject("doc").put("emittedAsBreaking", true);
        String updatePath = indexPath("/_update/" + encodeId(articleId) + "?refresh=wait_for");
        checked(send("POST", updatePath, json(body)), "markEmitted");
    }

    @Override
    public void evictOlderThan(long cutoffEpochMs) {
        ObjectNode body = MAPPER.createObjectNode();
        body.putObject("query").putObject("range").putObject(EVENT_TIME_FIELD).put("lt", cutoffEpochMs);
        HttpResponse<String> response = send("POST", indexPath("/_delete_by_query?refresh=true"), json(body));
        if (response.statusCode() != 404) {
            checked(response, "evict");
        }
    }

    /** Deletes the whole index. Used by tests and cleanup; the next upsert recreates it. */
    public void dropIndex() {
        send("DELETE", indexPath(""), null);
        indexReady = false;
    }

    // ----- internals -----

    /** Creates the k-NN index on first use, once the embedding dimension is known. */
    private void ensureIndex(int dimension) {
        if (indexReady) {
            return;
        }
        HttpResponse<String> existing = send("GET", indexPath(""), null);
        if (existing.statusCode() == 404) {
            ObjectNode body = MAPPER.createObjectNode();
            body.putObject("settings").put("index.knn", true);

            ObjectNode props = body.putObject("mappings").putObject("properties");
            props.putObject("articleId").put("type", "keyword");
            props.putObject(EVENT_TIME_FIELD).put("type", "long");
            props.putObject("emittedAsBreaking").put("type", "boolean");
            ObjectNode itemProp = props.putObject("item");
            itemProp.put("type", "object");
            itemProp.put("enabled", false);

            ObjectNode embProp = props.putObject("embedding");
            embProp.put("type", "knn_vector");
            embProp.put("dimension", dimension);
            ObjectNode method = embProp.putObject("method");
            method.put("name", "hnsw");
            method.put("space_type", "cosinesimil");
            method.put("engine", "lucene");

            checked(send("PUT", indexPath(""), json(body)), "create index");
        } else {
            checked(existing, "check index");
        }
        indexReady = true;
    }

    private static WindowedArticle toWindowed(JsonNode source) {
        NewsItem item = MAPPER.convertValue(source.path("item"), NewsItem.class);
        return new WindowedArticle(
            item,
            new float[0],
            source.path(EVENT_TIME_FIELD).asLong(),
            source.path("emittedAsBreaking").asBoolean()
        );
    }

    private static float[] toFloatArray(JsonNode node) {
        if (!node.isArray()) {
            return new float[0];
        }
        float[] vec = new float[node.size()];
        for (int i = 0; i < vec.length; i++) {
            vec[i] = (float) node.get(i).asDouble();
        }
        return vec;
    }

    private static String encodeId(String articleId) {
        return URLEncoder.encode(articleId, StandardCharsets.UTF_8);
    }

    private static String sanitizeIndexName(String raw) {
        String cleaned = raw.toLowerCase(Locale.ROOT).replaceAll("[^a-z0-9_-]", "-");
        while (cleaned.startsWith("-") || cleaned.startsWith("_")) {
            cleaned = cleaned.substring(1);
        }
        return cleaned.isEmpty() ? "news-window" : cleaned;
    }

    private String indexPath(String suffix) {
        return "/" + index + suffix;
    }

    private HttpResponse<String> send(String method, String path, String body) {
        HttpRequest.Builder request = HttpRequest.newBuilder(URI.create(baseUrl + path))
            .timeout(Duration.ofSeconds(30))
            .header("Content-Type", "application/json");
        if (authHeader != null) {
            request.header("Authorization", authHeader);
        }
        request.method(method, body == null
            ? HttpRequest.BodyPublishers.noBody()
            : HttpRequest.BodyPublishers.ofString(body));
        try {
            return http.send(request.build(), HttpResponse.BodyHandlers.ofString());
        } catch (IOException e) {
            throw new IllegalStateException("OpenSearch request " + method + " " + path + " failed: " + e.getMessage(), e);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("Interrupted while calling OpenSearch", e);
        }
    }

    private static HttpResponse<String> checked(HttpResponse<String> response, String what) {
        if (response.statusCode() / 100 != 2) {
            throw new IllegalStateException(
                "OpenSearch " + what + " failed: HTTP " + response.statusCode() + " " + response.body());
        }
        return response;
    }

    private static String json(JsonNode node) {
        try {
            return MAPPER.writeValueAsString(node);
        } catch (IOException e) {
            throw new IllegalStateException("Could not serialise OpenSearch request", e);
        }
    }

    private static JsonNode parse(String body) {
        try {
            return MAPPER.readTree(body);
        } catch (IOException e) {
            throw new IllegalStateException("Could not parse OpenSearch response: " + body, e);
        }
    }
}
