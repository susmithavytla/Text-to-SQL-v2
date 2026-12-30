package com.example.texttosql.demo;

import com.example.texttosql.entity.DomainCatalog;
import com.example.texttosql.exception.CatalogException;
import com.example.texttosql.repository.CatalogReader;
import com.example.texttosql.service.catalog.CatalogService;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.core.io.ClassPathResource;
import org.springframework.core.io.Resource;
import org.springframework.stereotype.Component;

import tools.jackson.databind.json.JsonMapper;

/** Optional first-run examples. Administrators can publish other domains without a manifest. */
@Component
@ConditionalOnProperty(name = "app.demo-catalogs", havingValue = "true")
final class DemoCatalogs implements ApplicationRunner {
    private final CatalogReader reader;
    private final CatalogService publisher;
    private final JsonMapper json;
    private final Resource manifest;

    DemoCatalogs(
            CatalogReader reader,
            CatalogService publisher,
            JsonMapper json,
            @Value("${app.demo-manifest:classpath:demo-catalogs.json}") Resource manifest) {
        this.reader = reader;
        this.publisher = publisher;
        this.json = json;
        this.manifest = manifest;
    }

    @Override
    public void run(ApplicationArguments args) throws Exception {
        String[] names;
        try (var in = manifest.getInputStream()) {
            names = json.readValue(in, String[].class);
        }
        for (String name : names) {
            if (!name.matches("[A-Za-z0-9_-]+[.]json")) {
                throw new IllegalStateException("Expected a bundled catalog filename.");
            }
            DomainCatalog catalog;
            try (var in = new ClassPathResource("static/samples/" + name).getInputStream()) {
                catalog = json.readValue(in, DomainCatalog.class);
            }
            String domain = catalog.domain().id();
            if (reader.active(domain).isPresent()) continue;
            try {
                publisher.publish("admin", catalog);
            } catch (CatalogException ex) {
                // Another instance may already have initialized the catalog.
                if (ex.status() != 409 || reader.active(domain).isEmpty()) throw ex;
            }
        }
    }
}
