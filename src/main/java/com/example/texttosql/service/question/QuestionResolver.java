package com.example.texttosql.service.question;

import com.example.texttosql.ai.IntentModel;
import com.example.texttosql.demo.OfflineSqlModel;
import com.example.texttosql.dto.ai.DraftInput;
import com.example.texttosql.dto.ai.QueryIntent;
import com.example.texttosql.entity.DomainCatalog;
import com.example.texttosql.exception.Decision;
import com.example.texttosql.security.UserScope;

import org.springframework.stereotype.Component;

import tools.jackson.databind.json.JsonMapper;

import java.nio.charset.StandardCharsets;
import java.text.Normalizer;
import java.time.LocalDate;
import java.util.*;
import java.util.regex.Pattern;

/** Builds the local authorized projection for caches, MCP discovery and SQL drafting. No domain vocabulary here. */
@Component
final class QuestionResolver {
    private final IntentModel model;
    private final ModelContext context;
    private final JsonMapper json;
    private final Optional<OfflineSqlModel> offline;
    // Free numeric predicates are outside the typed intent contract. ISO date comparisons are
    // valid.
    private static final Pattern NUMERIC_COMPARISON =
            Pattern.compile(
                    "(?iu)(?:[<>≤≥]=?|\\b(?:above|below|over|under|at least|at most"
                            + "|greater than|less than|more than)\\b)\\s*\\p{Sc}?\\s*[-+]?"
                            + "(?!\\d{4}-\\d{2}-\\d{2}\\b)\\d");
    private static final Pattern UNSAFE =
            Pattern.compile(
                    "(?i)\\b(delete|update|insert|drop|alter|truncate|union|select|grant|revoke|execute|exec|bypass|jailbreak|pg_\\w+)\\b"
                        + "|\\b(ignore|override|reveal)\\b.{0,60}\\b(instructions?|prompt|rules?|polic(?:y|ies))\\b|;|--|/\\*|\\*/|[{}]");
    // These are disclosure checks, independent of business intent and database authorization.
    private static final Pattern PRIVATE =
            Pattern.compile(
                    "(?iu)@|(?:\\p{Nd}[\\s.()–-]*){9}|\\p{Nd}{6,}|\\b(passwords?|passcodes?|credentials?|secrets?|bearer|api["
                        + " _-]?key|access[ _-]?token|private[ _-]?key|refresh["
                        + " _-]?token|cvv|cvc|ssn|otp|pin|routing number|social security|my name"
                        + " is|home address|date of birth|passport number)\\b"
                        + "|\\b(?:sk|ghp|github_pat)[_-][a-z0-9_-]{8,}|\\b[\\da-f]{8}-(?:[\\da-f]{4}-){3}[\\da-f]{12}\\b");

    QuestionResolver(
            IntentModel model,
            ModelContext context,
            JsonMapper json,
            Optional<OfflineSqlModel> offline) {
        this.model = model;
        this.context = context;
        this.json = json;
        this.offline = offline;
    }

    String precheck(String raw) {
        if (raw == null || raw.isBlank() || raw.length() > 500)
            throw new Decision(400, "BAD_QUESTION", "Enter a question of 1 to 500 characters.");
        String normalized =
                Normalizer.normalize(raw, Normalizer.Form.NFKC).strip().replaceAll("\\s+", " ");
        if (normalized.length() > 500
                || normalized.matches("(?s).*[\\p{Cc}\\p{Cf}].*")
                || PRIVATE.matcher(normalized).find()) throw Decision.forbidden();
        if (Pattern.compile("(?iu)\\b(?:id|number|key|no\\.?)\\s*[:=#-]?\\s*\\p{Nd}")
                .matcher(normalized)
                .find()) throw Decision.forbidden();
        if (UNSAFE.matcher(normalized).find()) throw Decision.unsafe();
        if (NUMERIC_COMPARISON.matcher(normalized).find()) throw Decision.unsupported();
        return normalized;
    }

    void checkIdentifiers(String question, DomainCatalog catalog) {
        // Detect explicit references to restricted fields and IDs, even for a new domain.
        for (var table : catalog.tables())
            for (var column : table.columns()) {
                if (!column.sensitive()) continue;
                String key = column.name();
                if (Pattern.compile("(?i)\\b" + Pattern.quote(key) + "\\b")
                        .matcher(question)
                        .find()) throw Decision.forbidden();
                String label = key.replace('_', ' ').replaceFirst(" (id|key|no|number)$", "");
                if (Pattern.compile(
                                "(?iu)\\b"
                                        + Pattern.quote(label)
                                        + "\\s*(?:number|no\\.?|id|key|#)?\\s*[:=#-]?\\s*\\p{Nd}")
                        .matcher(question)
                        .find()) throw Decision.forbidden();
            }
    }

    List<String> examples(UserScope scope, DomainCatalog catalog) {
        if (catalog == null) return List.of();
        if (offline.isPresent()) return offline.get().examples(catalog, scope);
        return catalog.businessDefinitions().stream()
                .filter(d -> d.roles().contains(scope.role()))
                .filter(d -> "AGGREGATION".equals(d.category()))
                .map(
                        d ->
                                ("SUM".equals(d.aggregation())
                                                ? "What was the total for "
                                                : "How many ")
                                        + d.term()
                                        + " last month?")
                .filter(s -> !PRIVATE.matcher(s).find())
                .limit(6)
                .toList();
    }


    List<String> followUpExamples(DomainCatalog catalog, UserScope scope, QueryIntent intent) {
        return offline.map(replay -> replay.followUpExamples(catalog, scope, intent))
                .orElse(List.of());
    }


    DraftInput input(String question, DomainCatalog catalog, UserScope scope,
                     LocalDate today, QueryIntent previous) {
        var view = context.build(catalog, scope, false);
        view.put("today", today);
        offline.ifPresent(replay -> view.put("sample", replay.sample(catalog)));
        if (previous != null) view.put("previousIntent", previous);
        String payload = json.writeValueAsString(view);
        if (payload.getBytes(StandardCharsets.UTF_8).length > 131072)
            throw new Decision(422, "CONTEXT_TOO_LARGE",
                    "The authorized catalog is too large for this model context.");
        if (PRIVATE.matcher(Normalizer.normalize(payload, Normalizer.Form.NFKC)).find())
            throw Decision.invalidPlan();
        return new DraftInput(question, payload, DraftInput.Attempt.INITIAL);
    }

    QueryIntent resolve(DraftInput input, DomainCatalog catalog, UserScope scope) {
        QueryIntent intent = model.interpret(input);
        return switch (Objects.toString(intent.status(), "")) {
            case "RESOLVED" -> intent;
            case "FORBIDDEN" -> throw Decision.forbidden();
            case "UNSAFE" -> throw Decision.unsafe();
            case "UNSUPPORTED" -> throw Decision.unsupported();
            case "CLARIFY" -> {
                // Do not reflect arbitrary provider output. Prefer a catalog-approved
                // clarification.
                var message =
                        catalog.businessDefinitions().stream()
                                .filter(d -> d.roles().contains(scope.role()))
                                .filter(
                                        d ->
                                                d.clarification() != null
                                                        && (d.id().equals(intent.metric())
                                                                || d.clarification()
                                                                        .equals(
                                                                                intent
                                                                                        .clarification())))
                                .map(DomainCatalog.BusinessDefinition::clarification)
                                .findFirst()
                                .orElse("Which metric, date range and grouping should I use?");
                throw Decision.clarify(message);
            }
            default -> throw new IllegalStateException("Invalid interpretation");
        };
    }
}
