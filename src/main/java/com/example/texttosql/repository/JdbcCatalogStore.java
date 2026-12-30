package com.example.texttosql.repository;

import com.example.texttosql.entity.DomainCatalog;
import com.example.texttosql.exception.CatalogException;
import com.fasterxml.jackson.annotation.JsonIgnoreProperties;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.json.JsonMapper;

import java.util.Optional;

@Repository
public class JdbcCatalogStore implements CatalogReader, CatalogWriter {
    private static final Logger log = LoggerFactory.getLogger(JdbcCatalogStore.class);

    // The unique history key and the conditional upsert serialize competing publications.
    // A duplicate or stale version affects zero active rows and triggers a full rollback.
    private static final String PUBLISH = """
            WITH saved AS (
                INSERT INTO platform.domain_versions (catalog)
                VALUES (CAST(? AS jsonb))
                ON CONFLICT (domain_id, version) DO NOTHING
                RETURNING domain_id, version
            )
            INSERT INTO platform.active_domains AS current_version (domain_id, version)
            SELECT domain_id, version FROM saved
            ON CONFLICT (domain_id) DO UPDATE SET version = EXCLUDED.version
            WHERE current_version.version < EXCLUDED.version
            """;

    // v2.2 stored this retired property on business definitions. Only the registry reader
    // tolerates it. New uploads use the original strict mapper and history stays immutable.
    @JsonIgnoreProperties("cacheQuestions")
    private interface StoredDefinition {}

    private final JdbcTemplate jdbc;
    private final JsonMapper mapper;
    private final JsonMapper registryReader;
    private final TransactionTemplate transactions;

    public JdbcCatalogStore(JdbcTemplate jdbc, JsonMapper mapper, PlatformTransactionManager manager) {
        this.jdbc = jdbc;
        this.mapper = mapper;
        this.registryReader = mapper.rebuild()
                .addMixIn(DomainCatalog.BusinessDefinition.class, StoredDefinition.class)
                .enable(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES)
                .build();
        this.transactions = new TransactionTemplate(manager);
    }

    @Override
    public Optional<DomainCatalog> active(String domainId) {
        log.debug("Reading the active version from the registry");
        return jdbc.query("SELECT catalog FROM platform.active_catalogs WHERE domain_id = ?",
                (rs, row) -> registryReader.readValue(rs.getString("catalog"), DomainCatalog.class),
                domainId).stream().findFirst();
    }

    @Override
    public void publish(DomainCatalog catalog) {
        String json = mapper.writeValueAsString(catalog);
        log.debug("Starting atomic publication version={}", catalog.version());
        transactions.executeWithoutResult(transaction -> {
            if (jdbc.update(PUBLISH, json) != 1) {
                log.debug("Catalog publication rejected because the version was duplicate or stale");
                throw CatalogException.conflict("Publish a new version higher than the active version.");
            }
        });
        log.debug("Catalog version {} selected as active", catalog.version());
    }
}
