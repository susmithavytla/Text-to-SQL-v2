package com.example.texttosql.config;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

import com.example.texttosql.controller.DomainController;
import com.example.texttosql.entity.DomainCatalog;
import com.example.texttosql.repository.JdbcCatalogStore;
import com.example.texttosql.service.catalog.CatalogService;

import org.junit.jupiter.api.Test;
import org.mockito.ArgumentMatchers;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.transaction.PlatformTransactionManager;

import tools.jackson.databind.exc.UnrecognizedPropertyException;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.ResultSet;
import java.util.List;

/** A stored v2.2 document remains readable without relaxing the upload contract. */
class StoredCatalogCompatibilityTest {
    private final JsonMapper mapper;
    private final JdbcTemplate jdbc = mock(JdbcTemplate.class);
    private final JdbcCatalogStore store;

    StoredCatalogCompatibilityTest() {
        var builder = JsonMapper.builder();
        new JsonConfig().strictCatalogJson().customize(builder);
        mapper = builder.build();
        store = new JdbcCatalogStore(jdbc, mapper, mock(PlatformTransactionManager.class));
    }

    @Test
    void legacyHistoryReadsPreserveTheVersionAndEveryCurrentField() throws Exception {
        var stored = sample();
        var expected = mapper.treeToValue(stored, DomainCatalog.class);
        for (var definition : stored.path("businessDefinitions")) {
            ((ObjectNode) definition).putArray("cacheQuestions");
        }
        obsoleteQuestions(stored);
        DomainCatalog active = read(stored);
        assertEquals(57, active.version());
        assertEquals(expected, active);
        assertFalse(mapper.writeValueAsString(active).contains("cacheQuestions"));
        verifyNoMoreInteractions(jdbc);
    }

    @Test
    void controllerRejectsObsoletePropertiesEvenAfterReadingLegacyHistory() throws Exception {
        var stored = sample();
        obsoleteQuestions(stored);
        read(stored);
        var service = mock(CatalogService.class);
        var request = new MockHttpServletRequest();
        request.setContent(mapper.writeValueAsBytes(stored));
        var response = new DomainController(service, mapper).publish(request, () -> "admin");
        assertEquals(400, response.getStatusCode().value());
        verifyNoInteractions(service);
    }

    @Test
    void registryStillRejectsOtherUnknownBusinessDefinitionFields() throws Exception {
        var stored = sample();
        obsoleteQuestions(stored);
        ((ObjectNode) stored.at("/businessDefinitions/0")).put("unknownFlag", true);
        var error = assertThrows(UnrecognizedPropertyException.class, () -> read(stored));
        assertEquals("unknownFlag", error.getPropertyName());
    }

    @Test
    void obsoletePropertyIsIgnoredOnlyUnderBusinessDefinitions() throws Exception {
        var stored = sample();
        ((ObjectNode) stored.at("/security")).putArray("cacheQuestions");
        assertThrows(UnrecognizedPropertyException.class, () -> read(stored));
    }

    private ObjectNode sample() throws Exception {
        var catalog =
                (ObjectNode) mapper.readTree(Files.readString(Path.of("samples/banking-v1.json")));
        return catalog.put("version", 57);
    }

    private void obsoleteQuestions(ObjectNode catalog) {
        ((ObjectNode) catalog.at("/businessDefinitions/0"))
                .putArray("cacheQuestions")
                .add("Count entries in <month>");
    }

    private DomainCatalog read(ObjectNode stored) throws Exception {
        var row = mock(ResultSet.class);
        when(row.getString("catalog")).thenReturn(mapper.writeValueAsString(stored));
        when(jdbc.query(
                        startsWith("SELECT catalog"),
                        ArgumentMatchers.<RowMapper<DomainCatalog>>any(),
                        eq("banking")))
                .thenAnswer(
                        call -> {
                            RowMapper<DomainCatalog> decode = call.getArgument(1);
                            return List.of(decode.mapRow(row, 0));
                        });
        var active = store.active("banking").orElseThrow();
        verify(jdbc)
                .query(
                        startsWith("SELECT catalog"),
                        ArgumentMatchers.<RowMapper<DomainCatalog>>any(),
                        eq("banking"));
        return active;
    }
}
