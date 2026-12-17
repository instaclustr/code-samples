package local.newsdemo;

import java.util.List;

/**
 * Result of a {@link VectorWindowStore#search} call.
 *
 * @param matches             window articles at or above the similarity threshold, with their scores
 * @param bestSimilarity      highest similarity seen among the candidates, even if below the threshold
 * @param bestMatchArticleId  article ID that produced {@code bestSimilarity}, or {@code null}
 * @param candidatesEvaluated number of window articles whose similarity was computed
 */
public record SearchResult(
    List<Neighbor> matches,
    double bestSimilarity,
    String bestMatchArticleId,
    int candidatesEvaluated
) {

    /** A window article that matched the query, with its cosine similarity. */
    public record Neighbor(WindowedArticle article, double similarity) {}
}
