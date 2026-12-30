package com.example.texttosql.service.question;

import static com.example.texttosql.dto.QuestionResponse.*;
import static com.example.texttosql.service.question.AnswerBuilder.*;

import com.example.texttosql.cache.ConversationMemory;
import com.example.texttosql.cache.QueryPlanCache;
import com.example.texttosql.dto.QueryResult;
import com.example.texttosql.dto.QuestionContext;
import com.example.texttosql.dto.QuestionResponse;
import com.example.texttosql.dto.ai.QueryIntent;
import com.example.texttosql.entity.DomainCatalog;
import com.example.texttosql.exception.CatalogException;
import com.example.texttosql.exception.Decision;
import com.example.texttosql.exception.ModelNotConfiguredException;
import com.example.texttosql.exception.ModelQuotaException;
import com.example.texttosql.repository.CatalogReader;
import com.example.texttosql.repository.SchemaInspector;
import com.example.texttosql.security.SourcePolicy;
import com.example.texttosql.security.UserScope;
import com.example.texttosql.validation.CatalogValidator;

import org.slf4j.*;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.dao.DataAccessException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.TransactionException;

import java.time.*;
import java.util.*;
import java.util.concurrent.TimeUnit;

@Service
public final class QuestionService {
    private static final Logger log = LoggerFactory.getLogger(QuestionService.class);
    // New users and password resets must not grow a permanent map of personal identifiers.
    private final Map<UserScope, UUID> auditRefs =
            Collections.synchronizedMap(
                    new LinkedHashMap<>(64, 0.75f, true) {
                        @Override
                        protected boolean removeEldestEntry(Map.Entry<UserScope, UUID> eldest) {
                            return size() > 1024;
                        }
                    });
    private final CatalogReader catalogs;
    private final SourcePolicy policy;
    private final CatalogValidator validator;
    private final SchemaInspector inspector;
    private final QuestionResolver resolver;
    private final QueryPlanCache cache;
    private final ConversationMemory conversations;
    private final QueryMcp queries;
    private final String mode;

    public QuestionService(
            CatalogReader catalogs,
            SourcePolicy policy,
            CatalogValidator validator,
            SchemaInspector inspector,
            QuestionResolver resolver,
            QueryMcp queries,
            QueryPlanCache cache,
            ConversationMemory conversations,
            @Value("${app.model}") String mode) {
        this.catalogs = catalogs;
        this.policy = policy;
        this.validator = validator;
        this.inspector = inspector;
        this.resolver = resolver;
        this.cache = cache;
        this.conversations = conversations;

        this.queries = queries;
        this.mode = mode;
    }

    public QuestionContext context(UserScope scope) {
        var active = catalogs.active(scope.domainId()).orElse(null);
        if (active != null) {
            policy.verify(active);
            if (active.security().roles().stream().noneMatch(r -> r.role().equals(scope.role())))
                throw CatalogException.invalid(
                        "security", "Your role is not available for this catalog.");
        }
        return new QuestionContext(
                scope.username(),
                scope.role(),
                scope.domainId(),
                mode,
                active == null ? null : active.version(),
                resolver.examples(scope, active));
    }

    /** External applications may supply a proposal, never a principal, SQL or a cached result. */
    public QueryResult report(UserScope scope, String raw, QueryIntent intent, int version) {
        String question = resolver.precheck(raw);
        var catalog = catalogs.active(scope.domainId()).orElseThrow(Decision::forbidden);
        if (catalog.version() != version)
            throw new Decision(409, "CATALOG_CHANGED", "Refresh the report definition.");
        validator.validate(catalog);
        policy.verify(catalog);
        resolver.checkIdentifiers(question, catalog);
        inspector.verify(catalog);
        var plan = QueryPlan.validate(catalog, scope, intent);
        var today = LocalDate.now(ZoneOffset.UTC);
        QuestionEvidence.assess(question, plan, today);
        FollowUpGuard.check(null, plan, question, today);
        return queries.report(catalog, scope, intent, new QueryMcp.Attempt()).result();
    }

    public QuestionResponse ask(UserScope scope, String domain, String raw, String requestId) {
        return ask(scope, domain, raw, requestId, null, null);
    }

    public QuestionResponse ask(
            UserScope scope,
            String domain,
            String raw,
            String requestId,
            String conversationId,
            String sessionId) {
        long begin = System.nanoTime();
        var attempt = new QueryMcp.Attempt();
        boolean cacheHit = false;
        int calls = 0, embeddingCalls = 0;
        String cacheType = "NONE";
        Integer version = null;
        QuestionResponse answer;
        try {
            if (!scope.domainId().equals(domain)) throw Decision.forbidden();
            var normalized = resolver.precheck(raw);
            DomainCatalog catalog =
                    catalogs.active(domain)
                            .orElseThrow(
                                    () ->
                                            new Decision(
                                                    409,
                                                    "NO_ACTIVE_CATALOG",
                                                    "Ask an administrator to publish this domain"
                                                            + " first."));
            version = catalog.version();
            validator.validate(catalog);
            policy.verify(catalog);
            resolver.checkIdentifiers(normalized, catalog);
            inspector.verify(catalog);
            var today = LocalDate.now(ZoneOffset.UTC);
            try (var turn = conversations.begin(scope, catalog, sessionId, conversationId)) {
                var prior = turn.previous();
                if (prior != null) QueryPlan.validate(catalog, scope, prior);
                var first = resolver.input(normalized, catalog, scope, today, prior);
                QueryIntent intent;
                QueryPlan plan;
                QuestionEvidence evidence;
                ApprovedQuery query;
                QueryResult result;
                try (var lookup = cache.lookup(scope, first, mode, turn.partition())) {
                    var previous = lookup.plan();
                    if (previous != null) cacheType = "EXACT";
                    else {
                        previous = lookup.semantic();
                        embeddingCalls = lookup.embeddingCalls();
                        if (previous != null) cacheType = "SEMANTIC";
                    }
                    cacheHit = previous != null;
                    if (cacheHit) {
                        intent = previous.intent();
                    } else {
                        log.debug(
                                "Interpreting question domain={} version={} role={} mode={}",
                                domain,
                                version,
                                scope.role(),
                                mode);
                        try {
                            calls++;
                            intent = resolver.resolve(first, catalog, scope);
                        } catch (ModelNotConfiguredException missing) {
                            calls--;
                            throw new Decision(
                                    503,
                                    "MODEL_NOT_CONFIGURED",
                                    "Configure MODEL_URL and MODEL_NAME to enable live questions.");
                        } catch (Decision stopped) {
                            throw stopped;
                        } catch (RuntimeException failure) {
                            throw modelError(failure);
                        }
                    }
                    // Always re-check the active grants and the complete interpretation.
                    plan = QueryPlan.validate(catalog, scope, intent);
                    evidence = QuestionEvidence.assess(normalized, plan, today);
                    FollowUpGuard.check(prior, plan, normalized, today);
                    log.debug(
                            "Validated intent tables={} joins={} definitions={}",
                            plan.tables.size(),
                            plan.joins.size(),
                            plan.rules.size());
                    if (!cacheHit) {
                        previous = lookup.byIntent(intent);
                        embeddingCalls = lookup.embeddingCalls();
                        if (previous != null) {
                            cacheType = "INTENT";
                            cacheHit = true;
                        }
                    }
                    var report = queries.report(catalog, scope, intent, attempt);
                    query = report.query();
                    result = report.result();
                    lookup.success(intent);
                    embeddingCalls = lookup.embeddingCalls();
                }
                var warnings = new ArrayList<String>();
                boolean unavailable =
                        plan.derived && result.rows().stream().anyMatch(row -> row.contains(null));
                if (unavailable)
                    warnings.add(
                            "A required value was missing or zero. The calculation is"
                                    + " unavailable.");
                if (result.truncated())
                    warnings.add(
                            "The row limit was reached. Narrow your question to see a smaller"
                                    + " result.");
                if (result.rowCount() == 0)
                    warnings.add("An empty result applies only to your access scope and filters.");
                var assumptions = new ArrayList<String>();
                assumptions.add("Limited to your signed-in scope.");
                if (prior != null) assumptions.add("Refined the previous approved report.");
                if (!plan.hasPeriod())
                    assumptions.add("No date range was requested.");
                String summary = summary(plan, result);
                var suggestions = resolver.followUpExamples(catalog, scope, intent);
                answer =
                        new QuestionResponse(
                                requestId,
                                "COMPLETED",
                                200,
                                "OK",
                                summary,
                                mode,
                                domain,
                                version,
                                raw.strip(),
                                normalized,
                                new Interpretation(
                                        List.of(plan.label()),
                                        plan.aggregate ? intent.groupBy() : intent.fields(),
                                        plan.conditions.stream().map(Object::toString).toList(),
                                        plan.period(),
                                        assumptions),
                                query.sql(),
                                query.parameters(),
                                List.copyOf(plan.tables.keySet()),
                                List.copyOf(plan.joins.keySet()),
                                List.copyOf(plan.rules.keySet()),
                                result,
                                new Explanation(rationale(plan), summary, warnings),
                                confidence(evidence),
                                relevance(evidence, result, unavailable),
                                warnings,
                                new Execution(
                                        ms(begin),
                                        result.rowCount(),
                                        result.truncated(),
                                        true,
                                        true,
                                        calls,
                                        cacheHit,
                                        cacheType,
                                        embeddingCalls),
                                turn.complete(intent),
                                suggestions);
            }
        } catch (RuntimeException failure) {
            var decision = translate(failure);
            log.debug(
                    "Question stopped code={} type={}",
                    decision.code(),
                    failure.getClass().getSimpleName());
            answer =
                    stopped(
                            requestId,
                            mode,
                            scope.domainId(),
                            version,
                            decision,
                            new Execution(
                                    ms(begin),
                                    0,
                                    false,
                                    attempt.executed,
                                    attempt.validated,
                                    calls,
                                    cacheHit,
                                    cacheType,
                                    embeddingCalls));
        }
        log.info(
                "Question requestId={} domain={} version={} role={} scope={} scopeRef={}"
                        + " decision={} validated={} attempted={} calls={} cacheHit={} cacheType={}"
                        + " embeddingCalls={} rows={} elapsedMs={}",
                requestId,
                scope.domainId(),
                version,
                scope.role(),
                scope.unitId() == null ? "subject" : "unit",
                auditRefs.computeIfAbsent(scope, ignored -> UUID.randomUUID()),
                answer.code(),
                attempt.validated,
                attempt.executed,
                calls,
                cacheHit,
                cacheType,
                embeddingCalls,
                answer.result().rowCount(),
                ms(begin));
        return answer;
    }

    private static Decision modelError(RuntimeException error) {
        if (ModelQuotaException.causedBy(error)) {
            return new Decision(429, "MODEL_QUOTA_EXHAUSTED",
                    "The daily Gemini quota has been reached. Try again after the quota resets. No answer query ran.");
        }
        log.warn("Model response unavailable type={}", error.getClass().getSimpleName());
        return new Decision(
                502,
                "MODEL_ERROR",
                "The model did not return a usable response. No answer query ran.");
    }

    private static Decision translate(RuntimeException ex) {
        if (ex instanceof Decision d) return d;
        if (ex instanceof CatalogException e)
            return e.status() == 403 ? Decision.forbidden() : Decision.invalidPlan();
        if (ex instanceof DataAccessException || ex instanceof TransactionException)
            return new Decision(
                    503,
                    "DATABASE_ERROR",
                    "The database could not complete this request. Report the request ID.");
        log.error(
                "Unexpected question failure type={} location={}",
                ex.getClass().getSimpleName(),
                ex.getStackTrace().length == 0 ? "unknown" : ex.getStackTrace()[0]);
        return new Decision(
                500,
                "INTERNAL_ERROR",
                "The question could not be processed. Report the request ID.");
    }

    private static long ms(long begin) {
        return TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - begin);
    }
}
