package com.example.texttosql.controller;

import com.example.texttosql.dto.Publication;
import com.example.texttosql.entity.DomainCatalog;
import com.example.texttosql.exception.ApiErrors;
import com.example.texttosql.service.catalog.CatalogService;
import com.example.texttosql.web.RequestTrace;

import jakarta.servlet.http.HttpServletRequest;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import tools.jackson.core.JacksonException;
import tools.jackson.databind.json.JsonMapper;

import java.io.IOException;
import java.net.URI;
import java.security.Principal;

@RestController
@RequestMapping("/api/domains")
public class DomainController {
    private static final Logger log = LoggerFactory.getLogger(DomainController.class);
    private static final int MAX_BYTES = 1_048_576;
    private final CatalogService service;
    private final JsonMapper mapper;

    public DomainController(CatalogService service, JsonMapper mapper) {
        this.service = service;
        this.mapper = mapper;
    }

    @PostMapping(consumes = "application/json")
    public ResponseEntity<?> publish(HttpServletRequest request, Principal actor)
            throws IOException {
        // Bound even chunked uploads before constructing the object graph.
        byte[] bytes = request.getInputStream().readNBytes(MAX_BYTES + 1);
        if (bytes.length > MAX_BYTES) {
            return ApiErrors.error(413, "TOO_LARGE", "body", "Upload a catalog of 1 MiB or less.");
        }
        log.debug("Reading catalog bytes={}", bytes.length);
        DomainCatalog catalog;
        try {
            catalog = mapper.readValue(bytes, DomainCatalog.class);
        } catch (JacksonException e) {
            log.debug("JSON decoding failed type={}", e.getClass().getSimpleName());
            return ApiErrors.error(
                    400,
                    "INVALID_JSON",
                    "body",
                    "Check the JSON syntax, field names, required numbers and value types.");
        }
        if (catalog == null)
            return ApiErrors.error(400, "INVALID_JSON", "body", "Expected a catalog object.");
        service.publish(actor.getName(), catalog);
        String domainId = catalog.domain().id();
        return ResponseEntity.created(URI.create("/api/domains/" + domainId))
                .body(new Publication(domainId, catalog.version(), "ACTIVE", RequestTrace.id()));
    }

    @GetMapping("/{domainId}")
    public DomainCatalog active(@PathVariable String domainId, Principal actor) {
        log.debug("Looking up the active catalog");
        return service.active(actor.getName(), domainId);
    }
}
