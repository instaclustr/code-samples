package local.newsdemo;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

/**
 * External vector-search backend that uses Qdrant's REST API. No Qdrant client library is needed.
 *
 * <p>Each article is one point in a cosine-distance collection. Its payload holds the article itself, its event
 * time (indexed, so window filters are fast) and the {@code emittedAsBreaking} flag. For cosine collections,
 * Qdrant's score is the cosine similarity, so no conversion is needed.
 *
 * <p>Search asks Qdrant for the {@code candidateLimit} nearest points inside the time window. On small collections
 * Qdrant scans every point, so the result matches the exact RocksDB search. On large collections it uses an
 * approximate HNSW index, which is the trade-off to measure in the A/B comparison.
 *
 * <p>Writes use {@code wait=true}, so an article is searchable as soon as {@link #upsert} returns. That removes
 * the index-refresh lag that many vector databases otherwise have.
 */
public final class QdrantVectorWindowStore implements VectorWindowStore {

    private static final ObjectMapper MAPPER = JsonSerde.MAPPER;
    private static final String EVENT_TIME_FIELD = "eventTimeMs";

    private final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();
    private final String baseUrl;
    private final String collection;
    private final int candidateLimit;
    private boolean collectionReady;

    public QdrantVectorWindowStore(String baseUrl, String collection, int candidateLimit) {
        this.baseUrl = baseUrl.endsWith("/") ? baseUrl.substring(0, baseUrl.length() - 1) : baseUrl;
        this.collection = collection;
        this.candidateLimit = candidateLimit;
    }

    @Override
    public String backendName() {
        return "qdrant";
    }

    @Override
    public SearchResult search(float[] query, long sinceEpochMs, double minSimilarity, String excludeArticleId) {
        ObjectNode body = MAPPER.createObjectNode();
        body.set("query", MAPPER.valueToTree(query));
        body.put("limit", candidateLimit + 1); // +1 leaves room to drop the excluded article itself
        body.put("with_payload", true);
        body.put("with_vector", false);
        body.set("filter", rangeFilter(EVENT_TIME_FIELD, "gte", sinceEpochMs));

        HttpResponse<String> response = send("POST", collectionPath("/points/query"), json(body));
        if (response.statusCode() == 404) {
            // Collection not created yet, so nothing has been stored in this window.
            return new SearchResult(List.of(), 0.0, null, 0);
        }
        JsonNode points = pointsOf(parse(checked(response, "search").body()));

        List<SearchResult.Neighbor> matches = new ArrayList<>();
        double bestSim = 0.0;
        String bestMatchId = null;
        int candidates = 0;
        for (JsonNode point : points) {
            JsonNode payload = point.path("payload");
            String articleId = payload.path("articleId").asText();
            if (articleId.equals(excludeArticleId)) {
                continue;
            }
            candidates++;
            double sim = point.path("score").asDouble();
            if (sim > bestSim) {
                bestSim = sim;
                bestMatchId = articleId;
            }
            if (sim >= minSimilarity) {
                matches.add(new SearchResult.Neighbor(toWindowed(payload), sim));
            }
        }
        return new SearchResult(matches, bestSim, bestMatchId, candidates);
    }

    @Override
    public void upsert(WindowedArticle article) {
        ensureCollection(article.embedding().length);
        ObjectNode point = MAPPER.createObjectNode();
        point.put("id", pointId(article.item().articleId()));
        point.set("vector", MAPPER.valueToTree(article.embedding()));
        point.set("payload", payloadOf(article));

        ObjectNode body = MAPPER.createObjectNode();
        body.putArray("points").add(point);
        checked(send("PUT", collectionPath("/points?wait=true"), json(body)), "upsert");
    }

    @Override
    public void markEmitted(String articleId) {
        ObjectNode body = MAPPER.createObjectNode();
        body.putObject("payload").put("emittedAsBreaking", true);
        body.putArray("points").add(pointId(articleId));
        checked(send("POST", collectionPath("/points/payload?wait=true"), json(body)), "markEmitted");
    }

    @Override
    public void evictOlderThan(long cutoffEpochMs) {
        ObjectNode body = MAPPER.createObjectNode();
        body.set("filter", rangeFilter(EVENT_TIME_FIELD, "lt", cutoffEpochMs));
        HttpResponse<String> response = send("POST", collectionPath("/points/delete?wait=true"), json(body));
        if (response.statusCode() != 404) {
            checked(response, "evict");
        }
    }

    /** Deletes the whole collection. Used by tests and cleanup; the next upsert recreates it. */
    public void dropCollection() {
        send("DELETE", collectionPath(""), null);
        collectionReady = false;
    }

    // ----- internals -----

    /** Creates the collection (cosine distance, indexed eventTime) on first use, once the vector size is known. */
    private void ensureCollection(int dimension) {
        if (collectionReady) {
            return;
        }
        HttpResponse<String> existing = send("GET", collectionPath(""), null);
        if (existing.statusCode() == 404) {
            ObjectNode config = MAPPER.createObjectNode();
            ObjectNode vectors = config.putObject("vectors");
            vectors.put("size", dimension);
            vectors.put("distance", "Cosine");
            checked(send("PUT", collectionPath(""), json(config)), "create collection");

            ObjectNode index = MAPPER.createObjectNode();
            index.put("field_name", EVENT_TIME_FIELD);
            index.put("field_schema", "integer");
            checked(send("PUT", collectionPath("/index"), json(index)), "create payload index");
        } else {
            checked(existing, "check collection");
        }
        collectionReady = true;
    }

    private static ObjectNode rangeFilter(String key, String op, long value) {
        ObjectNode filter = MAPPER.createObjectNode();
        ObjectNode condition = filter.putArray("must").addObject();
        condition.put("key", key);
        condition.putObject("range").put(op, value);
        return filter;
    }

    private static ObjectNode payloadOf(WindowedArticle article) {
        ObjectNode payload = MAPPER.createObjectNode();
        payload.put("articleId", article.item().articleId());
        payload.put(EVENT_TIME_FIELD, article.eventTimeMs());
        payload.put("emittedAsBreaking", article.emittedAsBreaking());
        payload.set("item", MAPPER.valueToTree(article.item()));
        return payload;
    }

    /** Rebuilds a window entry from a payload. The vector stays in Qdrant, and callers never read it. */
    private static WindowedArticle toWindowed(JsonNode payload) {
        NewsItem item = MAPPER.convertValue(payload.path("item"), NewsItem.class);
        return new WindowedArticle(
            item,
            new float[0],
            payload.path(EVENT_TIME_FIELD).asLong(),
            payload.path("emittedAsBreaking").asBoolean()
        );
    }

    /** Qdrant point IDs must be UUIDs or integers, so derive a stable UUID from the article ID. */
    private static String pointId(String articleId) {
        return UUID.nameUUIDFromBytes(articleId.getBytes(StandardCharsets.UTF_8)).toString();
    }

    /** Points are under {@code result.points} in current Qdrant versions, or are a bare {@code result} array. */
    private static JsonNode pointsOf(JsonNode root) {
        JsonNode result = root.path("result");
        return result.has("points") ? result.path("points") : result;
    }

    private String collectionPath(String suffix) {
        return "/collections/" + collection + suffix;
    }

    private HttpResponse<String> send(String method, String path, String body) {
        HttpRequest.Builder request = HttpRequest.newBuilder(URI.create(baseUrl + path))
            .timeout(Duration.ofSeconds(30))
            .header("Content-Type", "application/json");
        request.method(method, body == null
            ? HttpRequest.BodyPublishers.noBody()
            : HttpRequest.BodyPublishers.ofString(body));
        try {
            return http.send(request.build(), HttpResponse.BodyHandlers.ofString());
        } catch (IOException e) {
            throw new IllegalStateException("Qdrant request " + method + " " + path + " failed: " + e.getMessage(), e);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("Interrupted while calling Qdrant", e);
        }
    }

    private static HttpResponse<String> checked(HttpResponse<String> response, String what) {
        if (response.statusCode() / 100 != 2) {
            throw new IllegalStateException(
                "Qdrant " + what + " failed: HTTP " + response.statusCode() + " " + response.body());
        }
        return response;
    }

    private static String json(JsonNode node) {
        try {
            return MAPPER.writeValueAsString(node);
        } catch (IOException e) {
            throw new IllegalStateException("Could not serialise Qdrant request", e);
        }
    }

    private static JsonNode parse(String body) {
        try {
            return MAPPER.readTree(body);
        } catch (IOException e) {
            throw new IllegalStateException("Could not parse Qdrant response: " + body, e);
        }
    }
}
