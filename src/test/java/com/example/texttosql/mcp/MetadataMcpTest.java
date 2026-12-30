package com.example.texttosql.mcp;

import org.junit.jupiter.api.Test;
import tools.jackson.databind.json.JsonMapper;
import java.util.concurrent.CompletableFuture;
import static org.junit.jupiter.api.Assertions.*;

class MetadataMcpTest {
    private static final JsonMapper JSON = JsonMapper.builder().build();
    private static final String CATALOG = """
            {"domainId":"museum","version":3,"role":"CURATOR","schema":"internal",
             "today":"2026-03-01","allowedGroupings":["pieces.medium","rooms.floor"],
             "tables":[{"name":"pieces","description":"Art collection","synonyms":["sculptures"],
             "columns":[{"name":"medium","description":"Material","values":["WOOD"]}]},
             {"name":"rooms","description":"Exhibition space","columns":[{"name":"floor"}]}],
             "relationships":[{"id":"located","fromTable":"pieces","toTable":"rooms"}],
             "businessDefinitions":[{"id":"acquired","table":"pieces","term":"acquisitions"},
             {"id":"capacity","table":"rooms","term":"capacity"}]}
            """;

    @Test void discoversAndRetrievesOnlyRequestedMetadata() {
        var session = new MetadataMcp().open(CATALOG);
        assertEquals(2, session.tools().size());
        assertEquals("{\"today\":\"2026-03-01\"}",session.header());
        for (var query : new String[]{"sculptures","acquisitions","material"}) {
            String found = session.call("searchMetadata","{\"query\":\""+query+"\"}");
            assertTrue(found.contains("pieces"));
            assertFalse(found.contains("WOOD") || found.contains("floor"));
        }
        String slice = session.call("getMetadata","{\"tables\":[\"pieces\"]}");
        assertTrue(slice.contains("WOOD") && slice.contains("acquired"));
        assertFalse(slice.contains("floor") || slice.contains("capacity") || slice.contains("internal"));
        assertFalse(JSON.readTree(slice).path("relationships").iterator().hasNext());
        var pair = JSON.readTree(session.call("getMetadata","{\"tables\":[\"pieces\",\"rooms\"]}"));
        assertEquals("located", pair.at("/relationships/0/id").asString());
    }

    @Test void rejectsScopeOverridesAndUnexpectedArguments() {
        var session = new MetadataMcp().open(CATALOG);
        for (var args : new String[]{"{}","{\"tables\":[\"unknown\"]}","{\"tables\":[\"pieces\"],\"role\":\"ADMIN\"}",
                "{\"tables\":[\"pieces\",\"pieces\"]}","{\"tables\":[\"pieces\"],\"tables\":[\"rooms\"]}",
                "{\"tables\":[\"pieces\"]} {}", "{\"tables\":[\"*\"]}","{\"tables\":[42]}"}) {
            assertThrows(IllegalStateException.class, () -> session.call("getMetadata",args));
        }
        assertThrows(IllegalStateException.class, () -> session.call("executeSql","{}"));
        assertThrows(IllegalStateException.class, () -> session.call("searchMetadata","{\"query\":\" \"}"));
    }

    @Test void concurrentSessionsCannotShareMetadata() {
        var server = new MetadataMcp();
        var a = server.open(CATALOG);
        var b = server.open(CATALOG.replace("WOOD","CLAY"));
        var x = CompletableFuture.supplyAsync(() -> a.call("getMetadata","{\"tables\":[\"pieces\"]}"));
        var y = CompletableFuture.supplyAsync(() -> b.call("getMetadata","{\"tables\":[\"pieces\"]}"));
        assertTrue(x.join().contains("WOOD") && !x.join().contains("CLAY"));
        assertTrue(y.join().contains("CLAY") && !y.join().contains("WOOD"));
    }
}
