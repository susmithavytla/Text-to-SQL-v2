package com.example.texttosql.repository;

import com.example.texttosql.entity.DomainCatalog;

public interface CatalogWriter {
    void publish(DomainCatalog catalog);
}
