package com.example.texttosql.cache;

import static org.junit.jupiter.api.Assertions.*;

import com.example.texttosql.dto.ai.DraftInput;
import com.example.texttosql.dto.ai.QueryIntent;
import com.example.texttosql.dto.ai.SqlCandidate;
import com.example.texttosql.security.UserScope;

import org.junit.jupiter.api.Test;

import tools.jackson.databind.json.JsonMapper;

import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicLong;

class QueryPlanCacheTest {
    private final JsonMapper json = JsonMapper.builder().build();
    private final AtomicLong nanos = new AtomicLong();
    private final QueryPlanCache cache = new QueryPlanCache(json, 2, 60, nanos::get);
    private final UserScope user = new UserScope("u", "ROLE", 1, 5L, null, "domain");
    private final DraftInput first = input("Count open events", 1, "2026-12-29");
    private final QueryIntent intent =
            json.readValue(
                    """
                    {"status":"RESOLVED","table":"events","operation":"COUNT","metric":"open"}
                    """,
                    QueryIntent.class);
    private final SqlCandidate sql =
            new SqlCandidate("SELECT COUNT(*) FROM records.events e", List.of());

    private DraftInput input(String text, int version, String today) {
        return new DraftInput(
                text,
                json.writeValueAsString(Map.of("version", version, "today", today)),
                DraftInput.Attempt.INITIAL);
    }

    private void remember(QueryPlanCache store, DraftInput input) {
        try (var request = store.lookup(user, input, "live")) {
            assertNull(request.plan());
            request.success(intent);
        }
    }

    private boolean hit(QueryPlanCache store, UserScope scope, DraftInput input, String mode) {
        try (var request = store.lookup(scope, input, mode)) {
            if (request.plan() == null) return false;
            assertEquals(intent, request.plan().intent());
            assertEquals(intent, request.plan().intent());
            request.success(intent);
            return true;
        }
    }

    @Test
    void keysIncludeScopeQuestionDateCatalogAndMode() {
        remember(cache, first);
        assertTrue(hit(cache, user, first, "live"));
        for (var scope :
                List.of(
                        new UserScope("someone", "ROLE", 1, 5L, null, "domain"),
                        new UserScope("u", "OTHER", 1, 5L, null, "domain"),
                        new UserScope("u", "ROLE", 2, 5L, null, "domain"),
                        new UserScope("u", "ROLE", 1, 6L, null, "domain"),
                        new UserScope("u", "ROLE", 1, null, 5L, "domain"),
                        new UserScope("u", "ROLE", 1, 5L, null, "other"))) {
            assertFalse(hit(cache, scope, first, "live"));
        }
        assertFalse(hit(cache, user, input("Count closed events", 1, "2026-12-29"), "live"));
        assertFalse(hit(cache, user, input(first.question(), 2, "2026-12-29"), "live"));
        assertFalse(hit(cache, user, input(first.question(), 1, "2026-12-30"), "live"));
        assertFalse(hit(cache, user, first, "offline"));
    }

    @Test
    void timeToLiveIsFixedEvenOnFrequentHits() {
        remember(cache, first);
        nanos.set(TimeUnit.SECONDS.toNanos(59));
        assertTrue(hit(cache, user, first, "live"));
        nanos.set(TimeUnit.SECONDS.toNanos(60));
        assertFalse(hit(cache, user, first, "live"));
    }

    @Test
    void leastRecentlyUsedPlanIsEvicted() {
        var b = input("B", 1, "today");
        var c = input("C", 1, "today");
        remember(cache, first);
        remember(cache, b);
        assertTrue(hit(cache, user, first, "live"));
        remember(cache, c);
        assertFalse(hit(cache, user, b, "live"));
        assertTrue(hit(cache, user, first, "live"));
        assertTrue(hit(cache, user, c, "live"));
    }

    @Test
    void disabledCacheStoresNothing() {
        for (var disabled :
                List.of(
                        new QueryPlanCache(json, 0, 60, nanos::get),
                        new QueryPlanCache(json, 2, 0, nanos::get))) {
            remember(disabled, first);
            assertFalse(hit(disabled, user, first, "live"));
        }
    }

    @Test
    void abortedRequestAndFailedReplayAreNeverReused() {
        assertFalse(hit(cache, user, first, "live"));
        remember(cache, first);
        try (var failed = cache.lookup(user, first, "live")) {
            assertNotNull(failed.plan());
        }
        assertFalse(hit(cache, user, first, "live"));
    }

    @Test
    void simultaneousMissesShareOneSuccessfulGenerationWithoutBlockingOtherKeys() throws Exception {
        var pool = Executors.newFixedThreadPool(2);
        try (var owner = cache.lookup(user, first, "live")) {
            assertNull(owner.plan());
            var other = pool.submit(() -> hit(cache, user, first, "live"));
            assertFalse(
                    pool.submit(() -> hit(cache, user, input("unrelated", 1, "today"), "live"))
                            .get(2, TimeUnit.SECONDS));
            owner.success(intent);
            assertTrue(other.get(2, TimeUnit.SECONDS));
        } finally {
            pool.shutdownNow();
        }
    }
}
