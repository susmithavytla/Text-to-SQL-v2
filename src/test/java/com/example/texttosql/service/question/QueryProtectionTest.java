package com.example.texttosql.service.question;

import static org.junit.jupiter.api.Assertions.*;

import com.example.texttosql.exception.Decision;
import com.example.texttosql.security.UserScope;
import java.time.Duration;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.Test;

class QueryProtectionTest {
    private static final String LEAF =
            "{\"Node Type\":\"Seq Scan\",\"Total Cost\":4.5,\"Plan Rows\":50}";
    private final QueryCostGuard guard = new QueryCostGuard(100, 100, 8, 1, 4);

    private String plan(String node) {
        return "[{\"Plan\":" + node + "}]";
    }

    private String parent(String type, String children) {
        return "{\"Node Type\":\"" + type + "\",\"Total Cost\":80,\"Plan Rows\":1,\"Plans\":[" + children + "]}";
    }

    @Test
    void oneOutputRowDoesNotHideAnExpensiveChildOrCumulativeWork() {
        guard.check(plan(parent("Aggregate", LEAF)));
        for (var children : new String[] {
                LEAF.replace("50", "101"), LEAF.replace("4.5", "101"),
                LEAF + "," + LEAF, parent("Hash Join", parent("Nested Loop", LEAF))}) {
            var error = assertThrows(Decision.class,
                    () -> guard.check(plan(parent("Aggregate", children))));
            assertEquals("QUERY_TOO_EXPENSIVE", error.code());
            assertEquals(422, error.http());
        }
    }

    @Test
    void malformedPlansAndMissingEstimatesFailClosedWithoutDetails() {
        for (var input : new String[] {"", "null", "[]", "secret", "[{}]",
                plan(LEAF.replace("50", "-1")), plan(LEAF.replace("4.5", "\"4.5\"")),
                plan(LEAF.replace("Plan Rows", "hidden")), plan(LEAF) + "[]",
                plan(LEAF.replace("50", "50,\"Plans\":{}"))}) {
            var error = assertThrows(Decision.class, () -> guard.check(input));
            assertEquals("PLAN_UNAVAILABLE", error.code());
            assertFalse(error.getMessage().contains("secret"));
        }
    }

    @Test
    void rejectsTooManyPlanNodesOrLevels() {
        var deep = LEAF;
        for (int i = 0; i < 4; i++) deep = parent("Sort", deep);
        String nested = plan(deep);
        assertEquals("QUERY_TOO_EXPENSIVE", assertThrows(Decision.class, () -> guard.check(nested)).code());
        var tiny = LEAF.replace("50", "1");
        var many = String.join(",", java.util.Collections.nCopies(8, tiny));
        assertEquals("QUERY_TOO_EXPENSIVE", assertThrows(Decision.class,
                () -> guard.check(plan(parent("Append", many)))).code());
    }

    private static UserScope user(String name, long tenant) {
        return new UserScope(name,"READER",tenant,1L,null,"example");
    }

    @Test
    void rollingQuotaSurvivesSessionRotationAndExpires() {
        var now = new AtomicLong();
        var gate = new QueryBudget(2,3,1,2,3,now::get);
        gate.acquire(user("a",1)).close();
        gate.acquire(user("a",1)).close();
        var rotated = new UserScope("a","READER",1,1L,null,"example",java.util.UUID.randomUUID());
        assertEquals(429, assertThrows(Decision.class, () -> gate.acquire(rotated)).http());
        gate.acquire(user("b",1)).close();
        assertThrows(Decision.class, () -> gate.acquire(user("c",1)));
        gate.acquire(user("a",2)).close();
        now.addAndGet(Duration.ofMinutes(1).toNanos());
        gate.acquire(rotated).close();
    }

    @Test
    void concurrencyAppliesPerUserTenantAndProcessAndReleasesAfterErrors() {
        var gate = new QueryBudget(100,200,1,2,3,System::nanoTime);
        try (var a = gate.acquire(user("a",1))) {
            assertThrows(Decision.class, () -> gate.acquire(user("a",1)));
            try (var b = gate.acquire(user("b",1)); var c = gate.acquire(user("c",2))) {
                assertThrows(Decision.class, () -> gate.acquire(user("d",1)));
                assertThrows(Decision.class, () -> gate.acquire(user("d",3)));
            }
            try (var b = gate.acquire(user("b",1))) {
                assertThrows(Decision.class, () -> gate.acquire(user("c",1)));
            }
        }
        assertThrows(IllegalArgumentException.class, () -> {
            try (var a = gate.acquire(user("a",1))) { throw new IllegalArgumentException(); }
        });
        gate.acquire(user("a",1)).close();
    }
}
