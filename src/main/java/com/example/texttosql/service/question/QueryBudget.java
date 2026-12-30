package com.example.texttosql.service.question;

import com.example.texttosql.exception.Decision;
import com.example.texttosql.security.UserScope;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.util.ArrayDeque;
import java.util.HashMap;
import java.util.Map;
import java.util.function.LongSupplier;

/** Per-process admission. Acquire both scopes atomically, without holding a lock during JDBC. */
@Component
final class QueryBudget {
    private static final long MINUTE = Duration.ofMinutes(1).toNanos();
    private static final int MAX_KEYS = 8192;
    private record Key(String domain, long tenant, String username) {}

    private static final class Bucket {
        final ArrayDeque<Long> starts = new ArrayDeque<>();
        int active;

        void prune(long now) {
            while (!starts.isEmpty() && now - starts.getFirst() >= MINUTE) starts.removeFirst();
        }
    }

    private final Map<Key, Bucket> buckets = new HashMap<>();
    private final int userRate, tenantRate, userActive, tenantActive, globalActive;
    private final LongSupplier clock;
    private int active;
    private long lastSweep;

    @Autowired
    QueryBudget(
            @Value("${QUERY_USER_PER_MINUTE:120}") int userRate,
            @Value("${QUERY_TENANT_PER_MINUTE:600}") int tenantRate,
            @Value("${QUERY_USER_CONCURRENCY:2}") int userActive,
            @Value("${QUERY_TENANT_CONCURRENCY:8}") int tenantActive,
            @Value("${QUERY_GLOBAL_CONCURRENCY:16}") int globalActive) {
        this(userRate, tenantRate, userActive, tenantActive, globalActive, System::nanoTime);
    }

    QueryBudget(int userRate, int tenantRate, int userActive, int tenantActive,
                int globalActive, LongSupplier clock) {
        if (userRate < 1 || tenantRate < 1 || userActive < 1 || tenantActive < 1 || globalActive < 1)
            throw new IllegalArgumentException("Query budget limits must be positive.");
        this.userRate = userRate;
        this.tenantRate = tenantRate;
        this.userActive = userActive;
        this.tenantActive = tenantActive;
        this.globalActive = globalActive;
        this.clock = clock;
        lastSweep = clock.getAsLong();
    }

    synchronized Lease acquire(UserScope scope) {
        long now = clock.getAsLong();
        if (now - lastSweep >= MINUTE) {
            buckets.values().removeIf(bucket -> {
                bucket.prune(now);
                return bucket.active == 0 && bucket.starts.isEmpty();
            });
            lastSweep = now;
        }
        if (scope.username() == null || scope.username().isBlank()) throw Decision.forbidden();
        if (active >= globalActive) throw busy();
        var tenant = bucket(new Key(scope.domainId(), scope.tenantId(), null), now);
        check(tenant, tenantRate, tenantActive);
        var user = bucket(new Key(scope.domainId(), scope.tenantId(), scope.username()), now);
        check(user, userRate, userActive);
        user.starts.addLast(now);
        tenant.starts.addLast(now);
        user.active++;
        tenant.active++;
        active++;
        return new Lease(user, tenant);
    }

    private Bucket bucket(Key key, long now) {
        if (buckets.size() >= MAX_KEYS && !buckets.containsKey(key)) throw busy();
        Bucket bucket = buckets.computeIfAbsent(key, ignored -> new Bucket());
        bucket.prune(now);
        return bucket;
    }

    private static void check(Bucket bucket, int rate, int concurrency) {
        if (bucket.active >= concurrency) throw busy();
        if (bucket.starts.size() >= rate)
            throw new Decision(429, "QUERY_RATE_LIMIT", "Too many reports. Try again in a minute.");
    }

    private static Decision busy() {
        return new Decision(429, "QUERY_BUSY", "Too many reports are running. Try again shortly.");
    }

    final class Lease implements AutoCloseable {
        private final Bucket user, tenant;
        private boolean closed;

        private Lease(Bucket user, Bucket tenant) {
            this.user = user;
            this.tenant = tenant;
        }

        @Override
        public void close() {
            synchronized (QueryBudget.this) {
                if (closed) return;
                closed = true;
                user.active--;
                tenant.active--;
                active--;
            }
        }
    }
}
