package com.example.texttosql.cache;

import com.example.texttosql.ai.QuestionEmbeddingModel;
import com.example.texttosql.dto.ai.DraftInput;
import com.example.texttosql.dto.ai.QueryIntent;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.ai.embedding.EmbeddingModel;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import tools.jackson.databind.json.JsonMapper;

import java.util.*;
import java.util.regex.Pattern;

/** Candidate ranking only. Similarity can never approve an interpretation or authorize SQL. */
@Component
final class SemanticMatcher {
    private static final Logger log = LoggerFactory.getLogger(SemanticMatcher.class);
    private static final Pattern WORD = Pattern.compile("[\\p{L}\\p{N}]+");
    private final JsonMapper json;
    private final boolean enabled;
    private final double threshold;
    private final EmbeddingModel remote;

    SemanticMatcher(
            JsonMapper json,
            @Value("${app.semantic-cache.enabled:true}") boolean enabled,
            @Value("${app.semantic-cache.min-similarity:0.86}") double threshold,
            @Value("${app.semantic-cache.provider:local}") String provider,
            @Value("${app.semantic-cache.embedding-url:}") String url,
            @Value("${app.semantic-cache.embedding-model:}") String name,
            @Value("${app.semantic-cache.embedding-key:}") String key,
            @Value("${app.model:live}") String mode) {
        if (!Double.isFinite(threshold)
                || threshold <= 0
                || threshold > 1
                || !Set.of("local", "remote").contains(provider)) {
            throw new IllegalArgumentException(
                    "Use local or remote semantic search and a similarity threshold in (0, 1].");
        }
        this.json = json;
        this.enabled = enabled;
        this.threshold = threshold;
        this.remote =
                enabled && "live".equals(mode) && "remote".equals(provider)
                        ? new QuestionEmbeddingModel(json, url, name, key)
                        : null;
    }

    record Signature(String guard, float[] vector) {}

    Search start(DraftInput first, String mode) {
        if (!enabled) return null;
        var mention = MetricMention.extract(json, first.question(), first.contextJson());
        return mention == null ? null : new Search(first.question(), mention, mode);
    }

    /** Request state only. The cache retains neither question text nor a model prompt. */
    final class Search {
        private final String question;
        private final MetricMention mention;
        private final String mode;
        private int calls;
        private Signature encoded;
        private boolean attempted;

        private Search(String question, MetricMention mention, String mode) {
            this.question = question;
            this.mention = mention;
            this.mode = mode;
        }

        boolean compatible(Signature saved, QueryIntent intent) {
            return saved != null
                    && mention.guard().equals(saved.guard())
                    && mention.describes(intent);
        }

        // At most one provider request even on failure. Unknown or denied questions are never
        // embedded merely because a cache is enabled. The caller supplies a validated plan.
        Signature encode(QueryIntent validated) {
            if (!mention.describes(validated)) return null;
            if (attempted) return encoded;
            attempted = true;
            float[] vector;
            if (remote != null && "live".equals(mode)) {
                try {
                    calls++;
                    vector = remote.embed(question);
                } catch (RuntimeException unavailable) {
                    log.warn("Embedding unavailable, using independent intent validation");
                    return null;
                }
            } else {
                vector = local(question, mention.conceptText());
            }
            encoded = new Signature(mention.guard(), vector);
            return encoded;
        }

        int calls() {
            return calls;
        }
    }

    // A lightweight local vector. All concepts come from the current authorized view, before
    // any chat interpretation. Keep an independent channel for the question's original words.
    private static float[] local(String question, String canonical) {
        float[] vector = new float[512];
        addWords(vector, 0, canonical, 0.8);
        addWords(vector, 256, question, 0.2);
        return vector;
    }

    private static void addWords(float[] vector, int offset, String text, double weight) {
        var words = WORD.matcher(text.toLowerCase(Locale.ROOT));
        int count = 0;
        while (words.find()) {
            int index = offset + Math.floorMod(words.group().hashCode(), 256);
            if (vector[index] == 0) {
                vector[index] = 1;
                count++;
            }
        }
        double scale = Math.sqrt(weight / Math.max(1, count));
        for (int n = offset; n < offset + 256; n++) vector[n] *= scale;
    }

    double similarity(float[] a, float[] b) {
        if (a.length != b.length || a.length == 0) return -1;
        double dot = 0, aa = 0, bb = 0;
        for (int i = 0; i < a.length; i++) {
            double x = a[i], y = b[i];
            dot += x * y;
            aa += x * x;
            bb += y * y;
        }
        double cosine = dot / Math.sqrt(aa * bb);
        return Double.isFinite(cosine) && cosine >= threshold ? Math.min(1, cosine) : -1;
    }
}
