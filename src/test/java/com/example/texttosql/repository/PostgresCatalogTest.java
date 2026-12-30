package com.example.texttosql.repository;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.example.texttosql.entity.DomainCatalog;
import com.example.texttosql.exception.CatalogException;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;

import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;

@EnabledIfEnvironmentVariable(named = "TEST_DB_URL", matches = ".+")
class PostgresCatalogTest {
    private final JsonMapper mapper = JsonMapper.builder().build();
    private final String suffix = UUID.randomUUID().toString().replace("-", "");
    private JdbcTemplate jdbc;
    private SchemaInspector inspector;
    private JdbcCatalogStore store;

    @BeforeEach
    void connectToFixtureDatabase() {
        var dataSource = new DriverManagerDataSource(System.getenv("TEST_DB_URL"),
                System.getenv("TEST_DB_USER"), System.getenv("TEST_DB_PASSWORD"));
        jdbc = new JdbcTemplate(dataSource);
        inspector = new SchemaInspector(jdbc);
        store = new JdbcCatalogStore(jdbc, mapper, new DataSourceTransactionManager(dataSource));
    }

    @Test
    void publishesCompleteSnapshotsWithoutChangingOtherDomainsOrOlderVersions() throws IOException {
        var banking = fixture("banking-v1");
        var next = fixture("banking-v2");
        var travel = fixture("travel-v1");
        String id = banking.domain().id();
        assertTrue(store.active(id).isEmpty());
        store.publish(banking);
        store.publish(travel);
        assertEquals(banking, store.active(id).orElseThrow());

        store.publish(next);
        assertEquals(next, store.active(id).orElseThrow());
        assertEquals(travel, store.active(travel.domain().id()).orElseThrow());
        assertEquals(List.of(1, 2), versions(id));
        assertThrows(CatalogException.class, () -> store.publish(next));
        assertEquals(next, store.active(id).orElseThrow());
    }

    @Test
    void staleVersionRollsBackEvenWhenItWasAbsentFromHistory() throws IOException {
        var old = fixture("banking-v1");
        var current = fixture("banking-v2");
        store.publish(current);
        assertThrows(CatalogException.class, () -> store.publish(old));
        assertEquals(List.of(2), versions(current.domain().id()));
        assertEquals(current, store.active(current.domain().id()).orElseThrow());
    }

    @Test
    void twoSimultaneousPublicationsOfOneVersionHaveOneWinner() throws Exception {
        var travel = fixture("travel-v1");
        var barrier = new CyclicBarrier(2);
        Callable<Boolean> publish = () -> {
            barrier.await(10, TimeUnit.SECONDS);
            try {
                store.publish(travel);
                return true;
            } catch (CatalogException conflict) {
                return false;
            }
        };
        var pool = Executors.newFixedThreadPool(2);
        try {
            var first = pool.submit(publish);
            var second = pool.submit(publish);
            assertTrue(first.get(15, TimeUnit.SECONDS) ^ second.get(15, TimeUnit.SECONDS));
        } finally {
            pool.shutdownNow();
        }
        assertEquals(List.of(1), versions(travel.domain().id()));
        assertEquals(travel, store.active(travel.domain().id()).orElseThrow());
    }

    @Test
    void verifiesBothSchemasIncludingOptionalThreeColumnForeignKeys() throws IOException {
        inspector.verify(fixture("banking-v1"));
        inspector.verify(fixture("banking-v2"));
        inspector.verify(fixture("travel-v1"));
    }

    @Test
    void rejectsWrongSchemaTableColumnAndShape() throws IOException {
        invalid("travel-v1", doc -> doc.put("schema", "banking"));
        invalid("travel-v1", doc -> object(doc, "/tables/0").put("name", "unknown_table"));
        invalid("travel-v1", doc -> object(doc, "/tables/0/columns/2").put("name", "unknown_column"));
        invalid("travel-v1", doc -> object(doc, "/tables/1/columns/3").put("type", "TEXT"));
        invalid("travel-v1", doc -> object(doc, "/tables/1/columns/3").put("nullable", true));
        invalid("banking-v1", doc -> object(doc, "/tables/2/columns/6").put("type", "NUMERIC(18,3)"));
        invalid("banking-v1", doc -> object(doc, "/tables/5/columns/4").put("type", "VARCHAR(8)"));
        invalid("travel-v1", doc -> object(doc, "/tables/0").putArray("primaryKey")
                .add("traveler_no").add("org_key"));
    }

    @Test
    void requiresTheFullOrderedPhysicalForeignKeyAndCorrectOptionality() throws IOException {
        invalid("travel-v1", doc -> {
            var join = object(doc, "/relationships/0");
            join.putArray("fromColumns").add("guest_no");
            join.putArray("toColumns").add("traveler_no");
        });
        invalid("travel-v1", doc -> object(doc, "/relationships/0").putArray("fromColumns")
                .add("org_key").add("booking_no"));
        invalid("travel-v1", doc -> object(doc, "/relationships/0").putArray("toColumns")
                .add("traveler_no").add("org_key"));
        invalid("travel-v1", doc -> object(doc, "/relationships/0").put("optional", true));
        invalid("banking-v1", doc -> object(doc, "/relationships/10").put("optional", false));
        invalid("banking-v1", doc -> {
            var join = object(doc, "/relationships/10");
            join.putArray("fromColumns").add("bank_id").add("card_id");
            join.putArray("toColumns").add("bank_id").add("card_id");
        });
    }

    @Test
    void applicationRoleCannotReadBusinessDataOrRewriteHistory() {
        String privileges = """
                SELECT has_schema_privilege(current_user, 'banking', 'USAGE')
                    OR has_schema_privilege(current_user, 'travel', 'USAGE')
                    OR has_schema_privilege(current_user, 'bank_auth', 'USAGE')
                    OR has_table_privilege(current_user, 'platform.domain_versions', 'UPDATE')
                    OR has_table_privilege(current_user, 'platform.domain_versions', 'DELETE')
                """;
        assertEquals(Boolean.FALSE, jdbc.queryForObject(privileges, Boolean.class));
    }

    private List<Integer> versions(String domain) {
        return jdbc.queryForList("""
                SELECT version FROM platform.domain_versions
                WHERE domain_id = ? ORDER BY version
                """, Integer.class, domain);
    }

    // Unique domain IDs let tests share the fixture database without deleting other runs.
    private DomainCatalog fixture(String name) throws IOException {
        ObjectNode json = load(name);
        var domain = object(json, "/domain");
        domain.put("id", name.split("-")[0] + "_" + suffix);
        return mapper.treeToValue(json, DomainCatalog.class);
    }

    private void invalid(String name, Consumer<ObjectNode> change) throws IOException {
        ObjectNode json = load(name);
        change.accept(json);
        var catalog = mapper.treeToValue(json, DomainCatalog.class);
        assertThrows(CatalogException.class, () -> inspector.verify(catalog));
    }

    private ObjectNode load(String name) throws IOException {
        return (ObjectNode) mapper.readTree(Files.readString(Path.of("samples", name + ".json")));
    }

    private static ObjectNode object(ObjectNode doc, String path) {
        return (ObjectNode) doc.at(path);
    }
}
