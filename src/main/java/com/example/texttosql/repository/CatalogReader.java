package com.example.texttosql.repository;

import com.example.texttosql.entity.DomainCatalog;

import java.util.Optional;

public interface CatalogReader {
    Optional<DomainCatalog> active(String domainId);
}
