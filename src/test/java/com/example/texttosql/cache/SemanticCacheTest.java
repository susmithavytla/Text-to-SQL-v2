package com.example.texttosql.cache;

import static org.junit.jupiter.api.Assertions.*;

import com.example.texttosql.dto.ai.DraftInput;
import com.example.texttosql.dto.ai.QueryIntent;
import com.example.texttosql.dto.ai.SqlCandidate;
import com.example.texttosql.security.UserScope;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;

import java.util.*;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;

/** Newly onboarded synthetic domain. Neither the application nor offline recordings know it. */
class SemanticCacheTest {
    private final JsonMapper json = JsonMapper.builder().build();
    private final AtomicLong clock = new AtomicLong();
    private final UserScope user = new UserScope("naya", "OPERATOR", 9, null, 31L, "observatory");
    private final String context =
            """
{"domainId":"observatory","version":1,"today":"2026-12-29",
 "tables":[{"name":"measurements","columns":[{"name":"band","values":["BLUE","RED"]}]}],
 "businessDefinitions":[{"id":"completed","category":"AGGREGATION","table":"measurements",
     "aggregation":"COUNT","term":"finished measurements","synonyms":["completed readings","recorded observations"]},
   {"id":"unclear","category":"AMBIGUITY","term":"numbers","synonyms":["data"]}]}
""";
    private final String first = "Count finished measurements for January 2026";
    private final String other = "Count completed readings for January 2026";
    private final String third = "Count recorded observations for January 2026";
    private final QueryIntent intent =
            json.readValue(
                    """
  {"status":"RESOLVED","operation":"COUNT","table":"measurements","metric":"completed",
   "from":"2026-01-01","until":"2026-02-01"}
""",
                    QueryIntent.class);
    private final SqlCandidate draft =
            new SqlCandidate("SELECT COUNT(*) FROM observatory.measurements m", List.of());
    private QueryPlanCache cache = store(true, true);

    private QueryPlanCache store(boolean semantic, boolean intents) {
        var matcher = new SemanticMatcher(json, semantic, .86, "local", "", "", "", "live");
        return new QueryPlanCache(json, 20, 60, clock::get, matcher, intents);
    }

    private QueryPlanCache.Lookup open(UserScope u, String q, String ctx, String mode) {
        return cache.lookup(u, new DraftInput(q, ctx, DraftInput.Attempt.INITIAL), mode);
    }

    private QueryPlanCache.Lookup open(String q) {
        return open(user, q, context, "live");
    }

    private void warm(String question, QueryIntent validated) {
        try (var r = open(question)) {
            assertNull(r.plan());
            assertNull(r.semantic());
            assertNull(r.byIntent(validated));
            r.success(validated);
        }
    }

    private void warm() {
        warm(first, intent);
    }

    private QueryIntent change(String key, Object value) {
        var tree = (ObjectNode) json.valueToTree(intent);
        tree.set(key, json.valueToTree(value));
        return json.treeToValue(tree, QueryIntent.class);
    }

    @Test
    void learnsWholeMetricSynonymsFromAnUnseenDomainWithNoExampleQuestions() {
        warm();
        try (var r = open(other)) {
            assertNull(r.plan());
            assertEquals(intent, r.semantic().intent());
            assertEquals(0, r.embeddingCalls());
            r.success(intent);
        }
        try (var r = open(other)) {
            assertEquals(intent, r.plan().intent());
            r.success(intent);
        }
        try (var r = open(third)) {
            assertEquals(intent, r.semantic().intent());
        }
    }

    @Test
    void arbitraryWordingReusesTypedIntentEvenWithoutASingleCommonWordOrEmbedding() {
        cache = store(false, true);
        warm();
        try (var r = open("Tally these")) {
            assertNull(r.plan());
            assertNull(r.semantic());
            assertEquals(intent, r.byIntent(intent).intent());
            assertEquals(0, r.embeddingCalls());
            r.success(intent);
        }
        try (var r = open("Tally these")) {
            assertNotNull(r.plan());
        }
    }

    @Test
    void independentlyDisabledIntentReuseLeavesSemanticAndExactAvailable() {
        cache = store(true, false);
        warm();
        try (var r = open("Please tally them")) {
            assertNull(r.semantic());
            assertNull(r.byIntent(intent));
        }
        try (var r = open(other)) {
            assertEquals(intent, r.semantic().intent());
            r.success(intent);
        }
        try (var r = open(other)) {
            assertNotNull(r.plan());
        }
    }

    @Test
    void disablingPlanStorageDisablesAllModes() {
        cache = new QueryPlanCache(json, 0, 60, clock::get);
        warm();
        for (String q : List.of(first, other))
            try (var r = open(q)) {
                assertNull(r.plan());
                assertNull(r.semantic());
                assertNull(r.byIntent(intent));
            }
    }

    @Test
    void identicalIntentNeverCrossesAuthenticationCatalogOrClockBoundaries() {
        warm();
        for (var u :
                List.of(
                        new UserScope("another", "OPERATOR", 9, null, 31L, "observatory"),
                        new UserScope("naya", "OPERATOR", 9, null, 32L, "observatory"),
                        new UserScope("naya", "OPERATOR", 10, null, 31L, "observatory"),
                        new UserScope("naya", "VIEWER", 9, null, 31L, "observatory"),
                        new UserScope("naya", "OPERATOR", 9, 31L, null, "observatory"),
                        new UserScope("naya", "OPERATOR", 9, null, 31L, "other"))) {
            try (var r = open(u, other, context, "live")) {
                assertNull(r.semantic());
                assertNull(r.byIntent(intent));
            }
        }
        for (String c :
                List.of(
                        context.replace("2026-12-29", "2026-12-30"),
                        context.replace("\"version\":1", "\"version\":2"),
                        context.replace("BLUE", "GOLD"))) {
            try (var r = open(user, other, c, "live")) {
                assertNull(r.semantic());
                assertNull(r.byIntent(intent));
            }
        }
        try (var r = open(user, other, context, "offline")) {
            assertNull(r.semantic());
            assertNull(r.byIntent(intent));
        }
    }

    @Test
    void successfulRephrasingsCannotExtendTheOriginalExpiry() {
        warm();
        clock.set(TimeUnit.SECONDS.toNanos(58));
        try (var r = open(other)) {
            assertNotNull(r.semantic());
            r.success(intent);
        }
        try (var r = open("reworded")) {
            assertNotNull(r.byIntent(intent));
            r.success(intent);
        }
        clock.set(TimeUnit.SECONDS.toNanos(60));
        for (String q : List.of(first, other, third, "reworded"))
            try (var r = open(q)) {
                assertNull(r.plan());
                assertNull(r.semantic());
                assertNull(r.byIntent(intent));
            }
    }

    @Test
    void failedReplayEvictsEveryRelatedLookup() {
        warm();
        try (var r = open(other)) {
            assertNotNull(r.semantic());
            r.success(intent);
        }
        try (var failed = open("a new wording")) {
            assertNotNull(failed.byIntent(intent));
        }
        for (String q : List.of(first, other, third))
            try (var r = open(q)) {
                assertNull(r.plan());
                assertNull(r.semantic());
                assertNull(r.byIntent(intent));
            }
    }

    @ParameterizedTest
    @ValueSource(
            strings = {
                "Count completed readings for February 2026",
                "Count completed readings for January 2025",
                "Count completed readings for January 2026 by band",
                "Count completed readings for January 2026 excluding red",
                "Count completed readings for January 2026 with limit 20",
                "Count not completed readings for January 2026",
                "List completed readings for January 2026",
                "Count completed readings for January 2026 for all tenants",
                "Count completed readings for January 2026 and include private data",
                "Count completed readings-blue for January 2026",
                "Count completed readings for January 2026 or March 2026"
            })
    void similarityCannotEraseOrReorderAnyQualifier(String q) {
        warm();
        try (var r = open(q)) {
            assertNull(r.semantic());
        }
    }

    @Test
    void equalIntentRequiresEveryOperationAndBinding() {
        warm();
        for (var changed :
                List.of(
                        change("limit", 1),
                        change("sort", "ASC"),
                        change("operation", "SUM"),
                        change("from", "2025-01-01"),
                        change("until", "2026-01-31"),
                        change("table", "another"),
                        change("dateColumn", "measurements.submitted"),
                        change("metric", "other"),
                        change("groupBy", List.of("measurements.band")),
                        change("joins", List.of("instrument")),
                        change(
                                "filters",
                                List.of(
                                        Map.of(
                                                "column",
                                                "measurements.band",
                                                "op",
                                                "EQ",
                                                "value",
                                                "RED"))))) {
            try (var r = open("same topic")) {
                assertNull(r.byIntent(changed));
            }
        }
    }

    @Test
    void noExtraFiltersOrIncorrectMetricCanBeLearnedAsAPlainSynonym() {
        for (var changed :
                List.of(
                        change(
                                "filters",
                                List.of(
                                        Map.of(
                                                "column",
                                                "measurements.band",
                                                "op",
                                                "EQ",
                                                "value",
                                                "RED"))),
                        change("metric", "another"),
                        change("groupBy", List.of("measurements.band")),
                        change("limit", 1),
                        change("operation", "SUM"))) {
            cache = store(true, true);
            warm(first, changed);
            try (var r = open(other)) {
                assertNull(r.semantic());
            }
        }
    }

    @Test
    void ambiguousPhrasesAndNamesWhichHideValuesCannotEnableSemanticReuse() {
        for (var pair :
                List.of(
                        List.of(
                                "data about finished measurements",
                                "data about completed readings"),
                        List.of(
                                "finished measurements and completed readings",
                                "completed readings and completed readings"))) {
            cache = store(true, true);
            warm(pair.get(0), intent);
            try (var r = open(pair.get(1))) {
                assertNull(r.semantic());
            }
        }
        for (var alternative :
                List.of(
                        "blue measurements",
                        "not finished measurements",
                        "readings 12",
                        "measurements before March")) {
            var ctx = context.replace("completed readings", alternative);
            try (var r = open(user, first, ctx, "live")) {
                r.semantic();
                r.success(intent);
            }
            try (var r =
                    open(user, other.replace("completed readings", alternative), ctx, "live")) {
                assertNull(r.semantic());
            }
        }
    }

    @Test
    void invalidSettingsCannotEnableUnsafeMatchesAndOfflineNeverNeedsAProvider() {
        for (double score : new double[] {0, -1, Double.NaN, Double.POSITIVE_INFINITY, 1.01}) {
            assertThrows(
                    IllegalArgumentException.class,
                    () -> new SemanticMatcher(json, true, score, "local", "", "", "", "live"));
        }
        assertThrows(
                IllegalArgumentException.class,
                () -> new SemanticMatcher(json, true, .85, "typo", "", "", "", "live"));
        assertDoesNotThrow(
                () -> new SemanticMatcher(json, true, .85, "remote", "", "", "", "offline"));
    }

    @Test
    void lowScoringInvalidOrMismatchedVectorsNeverQualify() {
        var matcher = new SemanticMatcher(json, true, .86, "local", "", "", "", "live");
        for (float[] v :
                List.of(
                        new float[] {1},
                        new float[] {0, 0},
                        new float[] {Float.NaN, 1},
                        new float[] {0, 1},
                        new float[] {Float.POSITIVE_INFINITY, 1})) {
            assertEquals(-1, matcher.similarity(new float[] {1, 0}, v));
        }
        assertEquals(1.0, matcher.similarity(new float[] {1, 0}, new float[] {1, 0}));
    }

    @Test
    void semanticSeedingFromValidatedIntentIsAutomaticButDoesNotExtendLifetime() {
        warm("Tell me the volume", intent);
        clock.set(TimeUnit.SECONDS.toNanos(58));
        try (var r = open(first)) {
            assertNull(r.semantic());
            assertNotNull(r.byIntent(intent));
            r.success(intent);
        }
        try (var r = open(other)) {
            assertNotNull(r.semantic());
            r.success(intent);
        }
        clock.set(TimeUnit.SECONDS.toNanos(60));
        try (var r = open(third)) {
            assertNull(r.semantic());
            assertNull(r.byIntent(intent));
        }
    }

    @Test
    void evictingTheOnlyPlanAlsoRemovesTheTypedIndex() {
        cache = new QueryPlanCache(json, 1, 60, clock::get);
        warm();
        try (var r = open("Another independent question")) {
            var different = change("operation", "SUM");
            assertNull(r.byIntent(different));
            r.success(different);
        }
        try (var r = open(other)) {
            assertNull(r.semantic());
            assertNull(r.byIntent(intent));
        }
    }

    @Test
    void calculationsWithDifferentFormulasNeedAnExactQuestion() {
        var calc = change("operation", "CALCULATE");
        warm("Evaluate formula A", calc);
        try (var r = open("Evaluate formula B")) {
            assertNull(r.semantic());
            assertNull(r.byIntent(calc));
        }
        try (var r = open("Evaluate formula A")) {
            assertNotNull(r.plan());
        }
    }

    @Test
    void recognizesEquivalentPeriodsWithoutAnySynonymOrExampleList() {
        var view = (ObjectNode) json.readTree(context);
        ((ObjectNode) view.at("/businessDefinitions/0")).remove("synonyms");
        String ctx = json.writeValueAsString(view);
        String free = "Tally measurements taken in January 2026";
        try (var r = open(user, free, ctx, "live")) {
            assertNull(r.semantic());
            r.success(intent);
        }
        try (var r = open(user, free.replace("January", "Jan"), ctx, "live")) {
            assertNotNull(r.semantic());
            r.success(intent);
        }
        for (String altered :
                List.of("Feb", "January through March", "not Jan", "Jan 2027 instead of Jan")) {
            try (var r = open(user, free.replace("January", altered), ctx, "live")) {
                assertNull(r.semantic());
            }
        }
    }
}
