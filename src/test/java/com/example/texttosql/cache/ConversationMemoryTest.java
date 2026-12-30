package com.example.texttosql.cache;

import static org.junit.jupiter.api.Assertions.*;

import com.example.texttosql.dto.ai.QueryIntent;
import com.example.texttosql.entity.DomainCatalog;
import com.example.texttosql.exception.Decision;
import com.example.texttosql.security.UserScope;

import org.junit.jupiter.api.Test;

import tools.jackson.databind.json.JsonMapper;

import java.nio.file.*;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicLong;

class ConversationMemoryTest {
    private final JsonMapper json = JsonMapper.builder().build();
    private final AtomicLong clock = new AtomicLong();
    private final ConversationMemory memory = new ConversationMemory(json, 2, 10, clock::get);
    private final UserScope employee = new UserScope("one", "EMPLOYEE", 1, null, 10L, "banking");
    private final QueryIntent intent =
            json.readValue(
                    """
{"status":"RESOLVED","metric":"issued_loans","operation":"COUNT","table":"loans"}
""",
                    QueryIntent.class);
    private final DomainCatalog catalog = read("banking-v1");

    private DomainCatalog read(String name) {
        return json.readValue(Path.of("samples", name + ".json").toFile(), DomainCatalog.class);
    }

    private String start() {
        try (var turn = memory.begin(employee, catalog, "session", null)) {
            assertNull(turn.previous());
            return turn.complete(intent);
        }
    }

    private void unavailable(UserScope actor, DomainCatalog active, String session, String id) {
        var failure = assertThrows(Decision.class, () -> memory.begin(actor, active, session, id));
        assertEquals(409, failure.http());
        assertEquals("CONVERSATION_UNAVAILABLE", failure.code());
        assertFalse(failure.getMessage().contains(id));
    }

    @Test
    void boundToIdentityScopeBrowserSessionAndCatalogContent() {
        String id = start();
        for (var other :
                List.of(
                        new UserScope("two", "EMPLOYEE", 1, null, 10L, "banking"),
                        new UserScope("one", "ANALYST", 1, null, 10L, "banking"),
                        new UserScope("one", "EMPLOYEE", 2, null, 10L, "banking"),
                        new UserScope("one", "EMPLOYEE", 1, null, 20L, "banking"),
                        new UserScope("one", "EMPLOYEE", 1, 101L, null, "banking"),
                        new UserScope("one", "EMPLOYEE", 1, null, 10L, "travel")))
            unavailable(other, catalog, "session", id);
        unavailable(employee, catalog, null, id);
        unavailable(employee, catalog, "second-session", id);
        unavailable(employee, read("banking-v2"), "session", id);
        var changed = (tools.jackson.databind.node.ObjectNode) json.valueToTree(catalog);
        ((tools.jackson.databind.node.ObjectNode) changed.get("security")).put("maximumRows", 1);
        unavailable(employee, json.treeToValue(changed, DomainCatalog.class), "session", id);
        unavailable(employee, catalog, "session", UUID.randomUUID().toString());
        try (var turn = memory.begin(employee, catalog, "session", id)) {
            assertEquals(intent, turn.previous());
        }
    }

    @Test
    void singleWriterRollsBackFailureAndRotatesOnSuccess() {
        String id = start();
        try (var pending = memory.begin(employee, catalog, "session", id)) {
            unavailable(employee, catalog, "session", id);
            // Simulate a rejected, interrupted or failed follow-up.
        }
        String next;
        try (var retry = memory.begin(employee, catalog, "session", id)) {
            next = retry.complete(intent);
            assertNotEquals(next, id);
            assertThrows(IllegalStateException.class, () -> retry.complete(intent));
        }
        unavailable(employee, catalog, "session", id);
        try (var follow = memory.begin(employee, catalog, "session", next)) {
            assertEquals(intent, follow.previous());
        }
    }

    @Test
    void expiresAtDeadlineAndFailedRequestsDoNotRefreshIt() {
        String first = start();
        clock.set(9_999_999_999L);
        try (var turn = memory.begin(employee, catalog, "session", first)) {
            assertNotNull(turn.previous());
        }
        clock.incrementAndGet();
        unavailable(employee, catalog, "session", first);
    }

    @Test
    void evictsOldestAndSupportsDisabledMemory() {
        String first = start();
        String second = start();
        start();
        unavailable(employee, catalog, "session", first);
        try (var turn = memory.begin(employee, catalog, "session", second)) {
            assertNotNull(turn.previous());
        }
        for (var disabled :
                List.of(
                        new ConversationMemory(json, 0, 10, clock::get),
                        new ConversationMemory(json, 100, 0, clock::get))) {
            try (var fresh = disabled.begin(employee, catalog, null, null)) {
                assertNull(fresh.complete(intent));
            }
            assertThrows(Decision.class, () -> disabled.begin(employee, catalog, null, first));
        }
        assertThrows(
                IllegalArgumentException.class,
                () -> new ConversationMemory(json, -1, 10, clock::get));
        assertThrows(
                IllegalArgumentException.class,
                () -> new ConversationMemory(json, 10, 86401, clock::get));
    }
}
