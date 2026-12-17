package local.newsdemo;

import java.util.List;

/**
 * Abstraction for embedding articles and optionally verifying breaking-news clusters with an LLM.
 */
public interface EmbeddingService {

    float[] embed(String text);

    default VerificationResult verifyCluster(NewsItem candidate, List<NewsItem> similarArticles) {
        return new VerificationResult(true, "LLM verification disabled (vector-only mode)");
    }

    record VerificationResult(boolean confirmed, String reason) {}
}
