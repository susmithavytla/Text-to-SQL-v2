package com.example.texttosql.security;

import com.example.texttosql.entity.DomainCatalog;
import com.example.texttosql.exception.CatalogException;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.core.io.Resource;
import org.springframework.stereotype.Component;

import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.json.JsonMapper;

import java.io.IOException;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/** Server-owned upper bounds. A catalog may request a subset of these rights. */
@Component
public final class SourcePolicy {
    private static final Logger log = LoggerFactory.getLogger(SourcePolicy.class);

    private record Approval(
            Set<String> publishers,
            String sourceRef,
            String schema,
            Map<String, Set<String>> columns,
            Set<String> sensitive,
            DomainCatalog.Security security) {}

    private final Map<String, Approval> approvals;

    public SourcePolicy(JsonMapper mapper, @Value("${app.approvals}") Resource resource) {
        try (var in = resource.getInputStream()) {
            approvals =
                    Map.copyOf(mapper.readValue(in, new TypeReference<Map<String, Approval>>() {}));
        } catch (IOException | RuntimeException ex) {
            throw new IllegalStateException("Cannot load the server approval file.", ex);
        }
        log.info("Loaded {} approved domain configurations", approvals.size());
    }

    public record AccessOption(String domainId, String role, String scope) {}

    /** Only operator-approved roles can be assigned. An uploaded catalog cannot add a login. */
    public java.util.List<AccessOption> accessOptions() {
        return approvals.entrySet().stream()
                .flatMap(
                        entry ->
                                entry.getValue().security().roles().stream()
                                        .filter(r -> !"ADMIN".equals(r.role()))
                                        .filter(
                                                r ->
                                                        java.util.Set.of("subjectId", "unitId")
                                                                .contains(r.scopeClaim()))
                                        .map(
                                                r ->
                                                        new AccessOption(
                                                                entry.getKey(),
                                                                r.role(),
                                                                "subjectId".equals(r.scopeClaim())
                                                                        ? "subject"
                                                                        : "unit")))
                .sorted(
                        java.util.Comparator.comparing(AccessOption::domainId)
                                .thenComparing(AccessOption::role))
                .toList();
    }

    public boolean permits(UserScope scope) {
        if (scope == null
                || scope.domainId() == null
                || scope.role() == null
                || scope.tenantId() <= 0
                || (scope.subjectId() == null) == (scope.unitId() == null)
                || (scope.subjectId() != null ? scope.subjectId() : scope.unitId()) <= 0
                || "ADMIN".equals(scope.role())) return false;
        var approved = approvals.get(scope.domainId());
        String claim = scope.subjectId() == null ? "unitId" : "subjectId";
        return approved != null
                && approved.security().roles().stream()
                        .anyMatch(
                                r -> r.role().equals(scope.role()) && claim.equals(r.scopeClaim()));
    }

    public void authorize(String actor, String id) {
        if (id == null || !id.matches("[a-z][a-z0-9_-]{0,62}")) {
            throw CatalogException.invalid("domain.id", "Provide a valid lowercase domain ID.");
        }
        Approval approved = approvals.get(id);
        check(approved != null && approved.publishers().contains(actor), "domain.id");
        log.debug("Publisher authorized for domain={}", id);
    }

    public void verify(DomainCatalog catalog) {
        var approved = approvals.get(catalog.domain().id());
        check(approved != null && approved.sourceRef().equals(catalog.sourceRef()), "sourceRef");
        check(approved.schema().equals(catalog.schema()), "schema");
        for (var table : catalog.tables()) {
            var permitted = approved.columns().get(table.name());
            check(permitted != null, "tables");
            for (var column : table.columns()) {
                check(permitted.contains(column.name()), "tables.columns");
                String field = table.name() + "." + column.name();
                check(
                        column.sensitive() || !approved.sensitive().contains(field),
                        "tables.columns.sensitive");
            }
        }
        var ceiling = approved.security();
        var requested = catalog.security();
        check(
                Objects.equals(ceiling.tenantColumn(), requested.tenantColumn())
                        && Objects.equals(ceiling.tenantClaim(), requested.tenantClaim())
                        && requested.maximumRows() <= ceiling.maximumRows(),
                "security");
        for (var role : requested.roles()) {
            var permitted =
                    ceiling.roles().stream()
                            .filter(r -> r.role().equals(role.role()))
                            .findFirst()
                            .orElseThrow(() -> CatalogException.denied("security.roles"));
            check(
                    permitted.mode().equals(role.mode())
                            && permitted.scopeClaim().equals(role.scopeClaim())
                            && permitted.grants().containsAll(role.grants())
                            && permitted.allowedGroupings().containsAll(role.allowedGroupings()),
                    "security.roles");
        }
        log.debug("Source, columns and role limits approved for domain={}", catalog.domain().id());
    }

    private static void check(boolean allowed, String path) {
        if (!allowed) throw CatalogException.denied(path);
    }
}
