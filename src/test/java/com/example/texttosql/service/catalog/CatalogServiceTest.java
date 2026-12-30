package com.example.texttosql.service.catalog;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

import com.example.texttosql.entity.DomainCatalog;
import com.example.texttosql.exception.CatalogException;
import com.example.texttosql.repository.CatalogReader;
import com.example.texttosql.repository.CatalogWriter;
import com.example.texttosql.repository.SchemaInspector;
import com.example.texttosql.security.SourcePolicy;
import com.example.texttosql.validation.CatalogValidator;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.core.io.ClassPathResource;

import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Optional;

class CatalogServiceTest {
    private final JsonMapper mapper = JsonMapper.builder().build();
    private final SchemaInspector inspector = mock(SchemaInspector.class);
    private final CatalogReader reader = mock(CatalogReader.class);
    private final CatalogWriter writer = mock(CatalogWriter.class);
    private final CatalogService service = new CatalogService(
            new SourcePolicy(mapper, new ClassPathResource("approvals.json")),
            new CatalogValidator(), inspector, reader, writer);

    @ParameterizedTest
    @ValueSource(strings = {"banking-v1", "banking-v2", "travel-v1"})
    void theSameServiceVerifiesAndPublishesEachCatalog(String sample) throws IOException {
        var data = catalog(sample);
        service.publish("admin", data);
        var order = inOrder(inspector, writer);
        order.verify(inspector).verify(data);
        order.verify(writer).publish(data);
    }

    @Test
    void checksThePublisherBeforeReadingOrInspecting() throws IOException {
        var data = catalog("banking-v1");
        assertThrows(CatalogException.class, () -> service.publish("other", data));
        assertThrows(CatalogException.class, () -> service.active("other", "banking"));
        verifyNoInteractions(reader, inspector, writer);
    }

    @Test
    void schemaMismatchCannotReachPersistence() throws IOException {
        var input = catalog("travel-v1");
        doThrow(CatalogException.invalid("tables", "Missing table")).when(inspector).verify(input);
        assertThrows(CatalogException.class, () -> service.publish("admin", input));
        verifyNoInteractions(writer);
    }

    @Test
    void rejectsAccessExpansionBeforeAnyPhysicalLookup() throws IOException {
        for (var edit : new String[][] {
                {"/schema", "platform"}, {"/sourceRef", "travel_read"},
                {"/security/roles/1/mode", "DETAIL_AND_AGGREGATE"},
                {"/security/roles/0/scopeClaim", "unitId"}, {"/security/tenantClaim", "anotherId"}}) {
            ObjectNode data = (ObjectNode) mapper.readTree(Files.readString(Path.of("samples/banking-v1.json")));
            int last = edit[0].lastIndexOf('/');
            ((ObjectNode)data.at(edit[0].substring(0, last))).put(edit[0].substring(last+1), edit[1]);
            var input = mapper.treeToValue(data, DomainCatalog.class);
            var error = assertThrows(CatalogException.class, () -> service.publish("admin", input));
            assertEquals(403, error.status(), edit[0]);
        }
        verifyNoInteractions(inspector, writer);
    }

    @Test
    void cannotRemoveSensitiveFlag() throws IOException {
        var data = (ObjectNode) mapper.readTree(Files.readString(Path.of("samples/travel-v1.json")));
        ((ObjectNode)data.at("/tables/0/columns/2")).put("sensitive", false);
        var input = mapper.treeToValue(data, DomainCatalog.class);
        assertThrows(CatalogException.class, () -> service.publish("admin", input));
        verifyNoInteractions(inspector, writer);
    }

    @Test
    void readsOnlyAnApprovedActiveCatalog() throws IOException {
        var travel = catalog("travel-v1");
        when(reader.active("travel")).thenReturn(Optional.empty()).thenReturn(Optional.of(travel));
        assertEquals(404, assertThrows(CatalogException.class, () -> service.active("admin","travel")).status());
        assertEquals(travel, service.active("admin","travel"));
        assertThrows(CatalogException.class, () -> service.active("admin","unapproved"));
        verify(reader, never()).active("unapproved");
    }

    private DomainCatalog catalog(String name) throws IOException {
        return mapper.readValue(Files.readString(Path.of("samples", name + ".json")), DomainCatalog.class);
    }
}
