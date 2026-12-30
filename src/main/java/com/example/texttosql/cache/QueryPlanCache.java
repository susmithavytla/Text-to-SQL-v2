package com.example.texttosql.cache;

import com.example.texttosql.dto.ai.DraftInput;
import com.example.texttosql.dto.ai.QueryIntent;
import com.example.texttosql.exception.Decision;
import com.example.texttosql.security.UserScope;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import tools.jackson.databind.json.JsonMapper;

import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.*;
import java.util.concurrent.*;
import java.util.function.LongSupplier;

/** A single bounded store with exact, semantic and typed-intent lookups. No result rows. */
@Component
public final class QueryPlanCache {
    public record Plan(QueryIntent intent) {}

    // Record equality covers every field, including typed dates, ordered projections and filters.
    private record IntentKey(String partition, QueryIntent intent) {}

    private record Entry(
            IntentKey key, Plan plan, long writtenAt, SemanticMatcher.Signature signature) {}

    private final LinkedHashMap<String, Entry> entries = new LinkedHashMap<>(16, 0.75f, true);
    private final Map<IntentKey, LinkedHashSet<String>> intents = new HashMap<>();
    private final Map<String, CompletableFuture<Entry>> pending = new HashMap<>();
    private final JsonMapper json;
    private final int capacity;
    private final long ttlNanos;
    private final LongSupplier ticker;
    private final SemanticMatcher matcher;
    private final boolean intentEnabled;

    @Autowired
    QueryPlanCache(
            JsonMapper json,
            SemanticMatcher matcher,
            @Value("${app.plan-cache.max-entries:256}") int capacity,
            @Value("${app.plan-cache.ttl-seconds:900}") long seconds,
            @Value("${app.intent-cache.enabled:true}") boolean intentEnabled) {
        this(json, capacity, seconds, System::nanoTime, matcher, intentEnabled);
    }

    public QueryPlanCache(JsonMapper json, int capacity, long seconds, LongSupplier ticker) {
        this(
                json,
                capacity,
                seconds,
                ticker,
                new SemanticMatcher(json, true, 0.86, "local", "", "", "", "live"),
                true);
    }

    QueryPlanCache(
            JsonMapper json,
            int capacity,
            long seconds,
            LongSupplier ticker,
            SemanticMatcher matcher,
            boolean intentEnabled) {
        if (capacity < 0 || capacity > 10000 || seconds < 0 || seconds > 86400)
            throw new IllegalArgumentException(
                    "Plan cache limits are 0–10000 entries and 0–86400 seconds.");
        this.json = json;
        this.capacity = capacity;
        this.ttlNanos = TimeUnit.SECONDS.toNanos(seconds);
        this.ticker = ticker;
        this.matcher = matcher;
        this.intentEnabled = intentEnabled;
    }

    public Lookup lookup(UserScope scope, DraftInput first, String mode) {
        return lookup(scope, first, mode, null);
    }

    public Lookup lookup(UserScope scope, DraftInput first, String mode, UUID conversation) {
        if (capacity == 0 || ttlNanos == 0) return new Lookup(null, null, null, null);
        // Same trusted namespace for all three paths. Context includes the filtered catalog,
        // its version, active grants and today's UTC date. Never key by caller-supplied IDs.
        // Continuations additionally include the prior intent in contextJson and a private
        // per-conversation namespace. The rotating client handle is never a cache key.
        String partition =
                digest(
                        json,
                        List.of(
                                mode,
                                scope,
                                first.contextJson(),
                                first.attempt(),
                                conversation == null ? "" : conversation.toString()));
        String key = digest(json, List.of(partition, first.question()));
        CompletableFuture<Entry> generating;
        synchronized (this) {
            Entry current = entries.get(key);
            if (current != null) {
                if (fresh(current)) return new Lookup(key, partition, current, null);
                remove(key);
            }
            generating = pending.get(key);
            if (generating == null) {
                var owner = new CompletableFuture<Entry>();
                pending.put(key, owner);
                var result = new Lookup(key, partition, null, owner);
                // Fragments such as "And February?" have no safe standalone embedding.
                if (conversation == null) result.input = first;
                result.mode = mode;
                return result;
            }
        }
        // Only identical requests share generation. All callers revalidate and run their own SQL.
        try {
            Entry shared = generating.get(70, TimeUnit.SECONDS);
            if (shared == null || !fresh(shared)) return new Lookup(null, null, null, null);
            return new Lookup(key, partition, shared, null);
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw unavailable();
        } catch (ExecutionException | TimeoutException failure) {
            throw unavailable();
        }
    }

    private boolean fresh(Entry e) {
        return ticker.getAsLong() - e.writtenAt() < ttlNanos;
    }

    private static Decision unavailable() {
        return new Decision(
                503,
                "PLAN_WAIT_INTERRUPTED",
                "The question could not be prepared in time. Please retry.");
    }

    static String digest(JsonMapper json, Object value) {
        try {
            return HexFormat.of()
                    .formatHex(
                            MessageDigest.getInstance("SHA-256")
                                    .digest(json.writeValueAsBytes(value)));
        } catch (NoSuchAlgorithmException impossible) {
            throw new IllegalStateException("Missing standard Java digest", impossible);
        }
    }

    // Mutate both indexes under one monitor. No provider or database I/O under this lock.
    private void remove(String key) {
        var removed = entries.remove(key);
        if (removed == null) return;
        var refs = intents.get(removed.key());
        if (refs != null) {
            refs.remove(key);
            if (refs.isEmpty()) intents.remove(removed.key());
        }
    }

    private void put(String key, Entry saved) {
        var expired =
                entries.entrySet().stream()
                        .filter(e -> !fresh(e.getValue()))
                        .map(Map.Entry::getKey)
                        .toList();
        expired.forEach(this::remove);
        if (!fresh(saved)) return;
        remove(key);
        entries.put(key, saved);
        // Calculated formulas can differ even when represented by the same operands.
        if (intentEnabled && !"CALCULATE".equals(saved.key().intent().operation()))
            intents.computeIfAbsent(saved.key(), ignored -> new LinkedHashSet<>()).add(key);
        if (entries.size() > capacity) remove(entries.keySet().iterator().next());
    }

    public final class Lookup implements AutoCloseable {
        private final String key, partition;
        private final Entry existing;
        private final CompletableFuture<Entry> owner;
        private DraftInput input;
        private String mode;
        private SemanticMatcher.Search search;
        private Entry reused;
        private boolean succeeded;
        private boolean semanticHit;

        private Lookup(
                String key, String partition, Entry existing, CompletableFuture<Entry> owner) {
            this.key = key;
            this.partition = partition;
            this.existing = existing;
            this.owner = owner;
        }

        public Plan plan() {
            return existing == null ? null : existing.plan();
        }

        public int embeddingCalls() {
            return search == null ? 0 : search.calls();
        }

        /**
         * Before interpretation, require independent evidence that all qualifiers are conserved.
         */
        public Plan semantic() {
            if (owner == null || input == null) return null;
            search = matcher.start(input, mode);
            if (search == null) return null;
            var choices = new ArrayList<Map.Entry<String, Entry>>();
            synchronized (QueryPlanCache.this) {
                for (var item : entries.entrySet()) {
                    var e = item.getValue();
                    if (!partition.equals(e.key().partition())
                            || !fresh(e)
                            || !search.compatible(e.signature(), e.plan().intent())) continue;
                    if (!choices.isEmpty() && !choices.get(0).getValue().key().equals(e.key()))
                        return null;
                    choices.add(Map.entry(item.getKey(), e));
                }
            }
            if (choices.isEmpty()) return null;
            var incoming = search.encode(choices.get(0).getValue().plan().intent());
            if (incoming == null) return null;
            double best = -1;
            Map.Entry<String, Entry> selected = null;
            for (var choice : choices) {
                double score =
                        matcher.similarity(
                                incoming.vector(), choice.getValue().signature().vector());
                if (score > best) {
                    selected = choice;
                    best = score;
                }
            }
            if (selected == null) return null;
            synchronized (QueryPlanCache.this) {
                var current = entries.get(selected.getKey());
                if (current != selected.getValue() || !fresh(current)) return null;
                reused = current;
                semanticHit = true;
                return reused.plan();
            }
        }

        /**
         * This lookup accepts only an independently resolved, validated intent. No vectors needed.
         */
        public Plan byIntent(QueryIntent validated) {
            if (owner == null || !intentEnabled) return null;
            synchronized (QueryPlanCache.this) {
                var refs = intents.get(new IntentKey(partition, validated));
                while (refs != null && !refs.isEmpty()) {
                    String candidate = refs.iterator().next();
                    Entry entry = entries.get(candidate);
                    if (!fresh(entry)) {
                        remove(candidate);
                        continue;
                    }
                    reused = entry;
                    return entry.plan();
                }
                return null;
            }
        }

        /** Called after successful validation and execution. Aliases inherit the source expiry. */
        public void success(QueryIntent intent) {
            if (owner == null) {
                succeeded = true;
                return;
            }
            if (reused != null && !reused.plan().equals(new Plan(intent)))
                throw Decision.invalidPlan();
            // Never chain approximate matches. Only freshly interpreted questions can seed vectors.
            var signature = search != null && !semanticHit ? search.encode(intent) : null;
            var saved =
                    reused == null
                            ? new Entry(
                                    new IntentKey(partition, intent),
                                    new Plan(intent),
                                    ticker.getAsLong(),
                                    signature)
                            : new Entry(reused.key(), reused.plan(), reused.writtenAt(), signature);
            synchronized (QueryPlanCache.this) {
                put(key, saved);
                pending.remove(key, owner);
            }
            succeeded = true;
            owner.complete(saved);
        }

        @Override
        public void close() {
            if (succeeded || key == null) return;
            synchronized (QueryPlanCache.this) {
                var failed = existing != null ? existing : reused;
                if (failed != null) {
                    var related =
                            entries.entrySet().stream()
                                    .filter(e -> e.getValue().plan() == failed.plan())
                                    .map(Map.Entry::getKey)
                                    .toList();
                    related.forEach(QueryPlanCache.this::remove);
                }
                if (owner != null) pending.remove(key, owner);
            }
            if (owner != null) owner.complete(null);
        }
    }
}
