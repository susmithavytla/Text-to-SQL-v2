package com.example.texttosql.cache;

import com.example.texttosql.dto.ai.QueryIntent;
import com.example.texttosql.entity.DomainCatalog;
import com.example.texttosql.exception.Decision;
import com.example.texttosql.security.UserScope;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import tools.jackson.databind.json.JsonMapper;

import java.util.*;
import java.util.concurrent.TimeUnit;
import java.util.function.LongSupplier;

/** One validated intent per conversation. No transcripts, SQL, result rows or credentials. */
@Component
public final class ConversationMemory {
    private record Entry(String owner, UUID partition, QueryIntent intent, long savedAt) {}

    private final JsonMapper json;
    private final int capacity;
    private final long ttl;
    private final LongSupplier clock;
    private final Map<String, Entry> entries = new LinkedHashMap<>();
    private final Set<String> pending = new HashSet<>();

    @Autowired
    public ConversationMemory(
            JsonMapper json,
            @Value("${app.conversations.max-entries:256}") int capacity,
            @Value("${app.conversations.ttl-seconds:900}") long seconds) {
        this(json, capacity, seconds, System::nanoTime);
    }

    ConversationMemory(JsonMapper json, int capacity, long seconds, LongSupplier clock) {
        if (capacity < 0 || capacity > 10000 || seconds < 0 || seconds > 86400)
            throw new IllegalArgumentException(
                    "Conversation limits are 0–10000 entries and 0–86400 seconds.");
        this.json = json;
        this.capacity = capacity;
        this.ttl = TimeUnit.SECONDS.toNanos(seconds);
        this.clock = clock;
    }

    /** Browser sessions are distinct from each other and from sessionless authenticated scripts. */
    public Turn begin(UserScope scope, DomainCatalog catalog, String session, String id) {
        boolean enabled = capacity > 0 && ttl > 0;
        if (!enabled && id != null) throw unavailable();
        String owner =
                enabled
                        ? QueryPlanCache.digest(
                                json, List.of(scope, catalog, Objects.toString(session, "")))
                        : null;
        if (id == null) return new Turn(owner, null, null);
        synchronized (this) {
            expire(clock.getAsLong());
            var entry = entries.get(id);
            // Respond identically for unknown, stale, busy and other users' handles.
            if (entry == null || !entry.owner().equals(owner) || !pending.add(id))
                throw unavailable();
            return new Turn(owner, id, entry);
        }
    }

    private void expire(long now) {
        entries.entrySet()
                .removeIf(
                        e -> now - e.getValue().savedAt() >= ttl && !pending.contains(e.getKey()));
    }

    private static Decision unavailable() {
        return new Decision(
                409,
                "CONVERSATION_UNAVAILABLE",
                "This follow-up is no longer available. Start a new question.");
    }

    /**
     * Reserve one turn during I/O without holding the store lock. Failure preserves the old expiry.
     */
    public final class Turn implements AutoCloseable {
        private final String owner;
        private final String id;
        private final Entry prior;
        private boolean closed;

        private Turn(String owner, String id, Entry prior) {
            this.owner = owner;
            this.id = id;
            this.prior = prior;
        }

        public QueryIntent previous() {
            return prior == null ? null : prior.intent();
        }

        /** This internal cache namespace never leaves the server. */
        public UUID partition() {
            return prior == null ? null : prior.partition();
        }

        /** Rotate the handle only after a validated query succeeds, including an empty result. */
        public String complete(QueryIntent intent) {
            Objects.requireNonNull(intent);
            synchronized (ConversationMemory.this) {
                if (closed) throw new IllegalStateException("Turn already closed");
                close();
                if (owner == null) return null;
                if (id != null) entries.remove(id);
                long now = clock.getAsLong();
                expire(now);
                if (entries.size() >= capacity) {
                    var oldest =
                            entries.keySet().stream().filter(k -> !pending.contains(k)).findFirst();
                    if (oldest.isEmpty()) return null; // Never displace an in-flight request.
                    entries.remove(oldest.get());
                }
                String next = UUID.randomUUID().toString();
                UUID family = prior == null ? UUID.randomUUID() : prior.partition();
                entries.put(next, new Entry(owner, family, intent, now));
                return next;
            }
        }

        @Override
        public void close() {
            synchronized (ConversationMemory.this) {
                if (!closed && id != null) pending.remove(id);
                closed = true;
            }
        }
    }
}
