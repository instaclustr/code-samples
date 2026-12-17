package local.newsdemo;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import java.util.List;

/**
 * Wire format on {@code news-unsorted} and the 20 {@code news.<category>} topics.
 * Intentionally contains NO ground-truth breaking-news label so the detector cannot cheat.
 */
@JsonIgnoreProperties(ignoreUnknown = true)
public record NewsItem(
    String articleId,
    long publishedAtEpochMs,
    String headline,
    List<String> categories,
    String article
) {
    public String embeddingText() {
        String h = headline == null ? "" : headline;
        String a = article == null ? "" : article;
        return h + "\n\n" + a;
    }
}
