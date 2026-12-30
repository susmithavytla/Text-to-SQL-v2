package com.example.texttosql.service.question;

import static org.junit.jupiter.api.Assertions.*;

import com.example.texttosql.dto.ai.QueryIntent;
import com.example.texttosql.dto.ai.SqlCandidate;
import com.example.texttosql.entity.DomainCatalog;
import com.example.texttosql.exception.Decision;
import com.example.texttosql.security.UserScope;
import org.junit.jupiter.api.Test;
import org.springframework.core.io.ClassPathResource;
import tools.jackson.databind.json.JsonMapper;

class JooqReportBuilderTest {
    private final JsonMapper json = JsonMapper.builder().build();

    private QueryPlan plan(String schema) throws Exception {
        try (var in = new ClassPathResource("static/samples/library-v1.json").getInputStream()) {
            var node = (tools.jackson.databind.node.ObjectNode) json.readTree(in);
            node.put("schema", schema);
            return QueryPlan.validate(json.treeToValue(node, DomainCatalog.class),
                    new UserScope("operator", "LIBRARIAN", 9, null, 31L, "library"),
                    json.readValue("""
                    {"status":"RESOLVED","table":"checkouts","metric":"open_checkouts","operation":"COUNT",
                    "groupBy":["books.genre"],"joins":["checkouts_to_books"],"sort":"DESC","limit":3}
                    """, QueryIntent.class));
        }
    }

    @Test
    void schemaComesFromCurrentCatalog() throws Exception {
        var plan = plan("another_schema");
        var built = JooqReportBuilder.build(plan);
        assertTrue(built.sql().contains("another_schema.books"));
        assertTrue(built.sql().contains("another_schema.checkouts"));
        new SqlGuard().check(built, plan);
    }

    @Test
    void categoryAndLimitAreSeparateTypedBindings() throws Exception {
        var built = JooqReportBuilder.build(plan("library"));
        assertFalse(built.sql().contains("OPEN"));
        assertTrue(built.parameters().contains(new SqlCandidate.Binding("p0", "TEXT", "OPEN")));
        assertTrue(built.parameters().contains(new SqlCandidate.Binding("p1", "INTEGER", "3")));
    }

    @Test
    void compositeJoinTamperingFailsIndependentVerification() throws Exception {
        var plan = plan("library");
        var built = JooqReportBuilder.build(plan);
        new SqlGuard().check(built, plan);
        var changed = built.sql().replace("books.site_id", "books.network_id");
        assertNotEquals(built.sql(), changed);
        assertThrows(Decision.class, () -> new SqlGuard().check(new SqlCandidate(changed, built.parameters()), plan));
    }

    @Test
    void replayAndOverviewResourcesContainNoSql() throws Exception {
        for (var resource : java.util.List.of("recordings.json", "overviews.json"))
            try (var in = new ClassPathResource(resource).getInputStream()) {
                for (var row : json.readTree(in)) {
                    assertTrue(row.has("intent"));
                    assertFalse(row.has("draft") || row.has("sql") || row.has("parameters"));
                }
            }
    }
}
