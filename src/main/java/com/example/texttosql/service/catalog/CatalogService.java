package com.example.texttosql.service.catalog;

import com.example.texttosql.entity.DomainCatalog;
import com.example.texttosql.exception.CatalogException;
import com.example.texttosql.repository.CatalogReader;
import com.example.texttosql.repository.CatalogWriter;
import com.example.texttosql.repository.SchemaInspector;
import com.example.texttosql.security.SourcePolicy;
import com.example.texttosql.validation.CatalogValidator;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

@Service
public class CatalogService {
    private static final Logger log = LoggerFactory.getLogger(CatalogService.class);
    private final SourcePolicy policy;
    private final CatalogValidator validator;
    private final SchemaInspector inspector;
    private final CatalogReader reader;
    private final CatalogWriter writer;

    public CatalogService(SourcePolicy policy, CatalogValidator validator, SchemaInspector inspector,
                          CatalogReader reader, CatalogWriter writer) {
        this.policy = policy;
        this.validator = validator;
        this.inspector = inspector;
        this.reader = reader;
        this.writer = writer;
    }

    public void publish(String actor, DomainCatalog catalog) {
        if (catalog == null || catalog.domain() == null) {
            throw CatalogException.invalid("domain", "Provide the catalog domain.");
        }
        var id = catalog.domain().id();
        policy.authorize(actor, id);
        log.info("Validating domain={} version={} actor={}", id, catalog.version(), actor);
        validator.validate(catalog);
        policy.verify(catalog);
        inspector.verify(catalog);
        writer.publish(catalog);
        log.info("Activated domain={} version={} actor={} tables={} joins={} definitions={}",
                id, catalog.version(), actor, catalog.tables().size(),
                catalog.relationships().size(), catalog.businessDefinitions().size());
    }

    public DomainCatalog active(String actor, String id) {
        policy.authorize(actor, id);
        var snapshot = reader.active(id).orElseThrow(CatalogException::missing);
        policy.verify(snapshot); // A deployment may have tightened permissions since publication.
        log.debug("Read active metadata domain={} version={}", id, snapshot.version());
        return snapshot;
    }
}
