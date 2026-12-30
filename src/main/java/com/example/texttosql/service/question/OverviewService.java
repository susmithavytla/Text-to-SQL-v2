package com.example.texttosql.service.question;

import com.example.texttosql.demo.BundledCatalogs;
import com.example.texttosql.dto.Overview;
import com.example.texttosql.dto.QueryResult;
import com.example.texttosql.dto.ai.QueryIntent;
import com.example.texttosql.exception.CatalogException;
import com.example.texttosql.exception.Decision;
import com.example.texttosql.repository.CatalogReader;
import com.example.texttosql.repository.SchemaInspector;
import com.example.texttosql.security.SourcePolicy;
import com.example.texttosql.security.UserScope;
import com.example.texttosql.validation.CatalogValidator;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.core.io.ClassPathResource;
import org.springframework.stereotype.Service;

import tools.jackson.databind.json.JsonMapper;

import java.io.IOException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/** The landing page uses operator-defined reports only. Never accept SQL or a role from the UI. */
@Service
public final class OverviewService {
    private static final Logger log = LoggerFactory.getLogger(OverviewService.class);

    private record Report(
            List<String> samples,
            String role,
            String name,
            QueryIntent intent, Map<String, String> labels) {}

    private final CatalogReader catalogs;
    private final CatalogValidator validator;
    private final SourcePolicy policy;
    private final SchemaInspector inspector;
    private final QueryMcp queries;
    private final List<Report> reports;
    private final BundledCatalogs samples;

    OverviewService(
            CatalogReader catalogs,
            CatalogValidator validator,
            SourcePolicy policy,
            SchemaInspector inspector,
            QueryMcp queries,
            JsonMapper json)
            throws IOException {
        this.catalogs = catalogs;
        this.validator = validator;
        this.policy = policy;
        this.inspector = inspector;
        this.queries = queries;
        try (var in = new ClassPathResource("overviews.json").getInputStream()) {
            reports = List.of(json.readValue(in, Report[].class));
        }
        samples = new BundledCatalogs(json, reports.stream().flatMap(r -> r.samples().stream()));
    }

    public Optional<Overview> load(UserScope scope) {
        var catalog = catalogs.active(scope.domainId()).orElse(null);
        if (catalog == null) return Optional.empty();
        validator.validate(catalog);
        policy.verify(catalog);
        String sample = samples.match(catalog);
        if (sample.isEmpty()) return Optional.empty();
        try {
            // Check every report before running the first. A revoked grant rejects the whole view.
            var approved = new LinkedHashMap<Report, ApprovedQuery>();
            for (var report : reports) {
                if (!scope.role().equals(report.role()) || !report.samples().contains(sample))
                    continue;
                var plan = QueryPlan.validate(catalog, scope, report.intent());
                approved.put(report, queries.compile(plan));
            }
            if (approved.isEmpty()) return Optional.empty();
            inspector.verify(catalog);
            var data = new LinkedHashMap<String, Object>();
            boolean truncated = false;
            for (var entry : approved.entrySet()) {
                Report report = entry.getKey();
                var result =
                        queries.report(catalog, scope, report.intent(),
                                new QueryMcp.Attempt()).result();
                boolean detail = report.intent().operation().equals("DETAIL");
                data.put(report.name(), detail ? rows(result, report.labels()) : result.rows().get(0).get(0));
                truncated |= result.truncated();
            }
            log.debug(
                    "Loaded authorized overview domain={} version={} reports={} truncated={}",
                    scope.domainId(),
                    catalog.version(),
                    data.size(),
                    truncated);
            return Optional.of(
                    new Overview(
                            scope.domainId(), scope.role(), catalog.version(), data, truncated));
        } catch (Decision denied) {
            log.warn("Overview rejected code={}", denied.code());
            if (denied.http() == 429 || denied.http() == 503
                    || "QUERY_TOO_EXPENSIVE".equals(denied.code())) throw denied;
            throw CatalogException.denied("overview");
        }
    }

    private static List<Map<String, Object>> rows(QueryResult result, Map<String, String> labels) {
        var rows = new ArrayList<Map<String, Object>>();
        for (var values : result.rows()) {
            var row = new LinkedHashMap<String, Object>();
            for (int i = 0; i < values.size(); i++) {
                String name = result.columns().get(i);
                row.put(labels == null ? name : labels.getOrDefault(name, name), values.get(i));
            }
            rows.add(row);
        }
        return rows;
    }
}
