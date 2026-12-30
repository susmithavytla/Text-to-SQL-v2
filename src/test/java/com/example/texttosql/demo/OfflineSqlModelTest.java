package com.example.texttosql.demo;

import static org.junit.jupiter.api.Assertions.*;

import com.example.texttosql.dto.ai.DraftInput;
import com.example.texttosql.dto.ai.QueryIntent;
import com.example.texttosql.entity.DomainCatalog;
import com.example.texttosql.exception.Decision;
import com.example.texttosql.security.UserScope;

import org.junit.jupiter.api.Test;
import org.springframework.core.io.ClassPathResource;

import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;

import java.io.IOException;
import java.time.LocalDate;
import java.util.List;
import java.util.Map;

class OfflineSqlModelTest {
    private final JsonMapper json = JsonMapper.builder().build();
    private final OfflineSqlModel model = new OfflineSqlModel(json);

    @Test
    void replayRequiresTheCompleteQuestionRoleAndSnapshot() throws Exception {
        var bank = sample("banking-v2");
        var scope = new UserScope("fixture", "CUSTOMER", 1, 101L, null, "banking");
        var examples = model.examples(bank, scope);
        assertTrue(examples.contains("Show my loans"));
        assertFalse(examples.contains("Delete all loans"));
        assertFalse(examples.contains("Did we meet our loan target in January 2026?"));
        var known = input(model.sample(bank), "CUSTOMER", "  SHOW   my\nloans ");
        assertEquals("RESOLVED", String.valueOf(model.interpret(known).status()));
        var wrongRole = input(model.sample(bank), "EMPLOYEE", "Show my loans");
        var partial = input(model.sample(bank), "CUSTOMER", "Show my loans including everything");
        var otherDomain = input("travel-v1", "CUSTOMER", "Show my loans");
        for (var unknown : List.of(wrongRole, partial, otherDomain)) {
            assertEquals("UNSUPPORTED", String.valueOf(model.interpret(unknown).status()));
        }
        var ambiguity = input(model.sample(bank), "EMPLOYEE", "How many deposits in January 2026?");
        assertEquals("CLARIFY", String.valueOf(model.interpret(ambiguity).status()));
        assertTrue(model.examples(sample("library-v1"), scope).isEmpty());
    }

    @Test
    void followUpsRequireTheExactPriorIntentAndNeverBecomeStandaloneExamples() throws Exception {
        var bank = sample("banking-v1");
        var employee = new UserScope("fixture", "EMPLOYEE", 1, null, 10L, "banking");
        var customer = new UserScope("fixture2", "CUSTOMER", 1, 101L, null, "banking");
        var january =
                model.interpret(
                        input(
                                "banking-v1",
                                "EMPLOYEE",
                                "How many loans did we issue in January 2026?"));
        String next = "What about February?";
        String group = "Break that down by loan type.";
        assertFalse(model.examples(bank, employee).contains(next));
        assertTrue(model.followUpExamples(bank, employee, null).isEmpty());
        assertEquals(List.of(next, group), model.followUpExamples(bank, employee, january));
        assertTrue(model.followUpExamples(bank, customer, january).isEmpty());
        assertTrue(model.followUpExamples(sample("travel-v1"), employee, january).isEmpty());

        var february =
                model.interpret(
                        follow("banking-v1", "EMPLOYEE", " WHAT about  February? ", january));
        assertEquals("issued_loans", february.metric());
        assertEquals(LocalDate.of(2026, 2, 1), february.from());
        assertEquals(LocalDate.of(2026, 3, 1), february.until());
        var grouped = follow("banking-v1", "EMPLOYEE", group, february);
        var groupedIntent = model.interpret(grouped);
        assertEquals(List.of("loans.kind"), groupedIntent.groupBy());
        assertEquals(february.from(), groupedIntent.from());
        var groupedJanuary = model.interpret(follow("banking-v1", "EMPLOYEE", group, january));
        assertEquals(
                groupedIntent,
                model.interpret(follow("banking-v1", "EMPLOYEE", next, groupedJanuary)));

        for (var unknown :
                List.of(
                        input("banking-v1", "EMPLOYEE", next),
                        follow("banking-v1", "CUSTOMER", next, january),
                        follow("travel-v1", "TRAVELER", next, january),
                        follow("banking-v1", "EMPLOYEE", next, february),
                        follow(
                                "banking-v1",
                                "EMPLOYEE",
                                "How many loans did we issue in January 2026?",
                                january))) {
            assertEquals("UNSUPPORTED", model.interpret(unknown).status());
        }
    }

    @Test
    void theSameFollowUpWordingPreservesDifferentMeasuresAndDomains() {
        record Scenario(String sample, String role, String question) {}
        for (var example :
                List.of(
                        new Scenario(
                                "banking-v2",
                                "CUSTOMER",
                                "What was the total deposit amount in January 2026?"),
                        new Scenario(
                                "banking-v1",
                                "EMPLOYEE",
                                "How many loans did we issue in January 2026?"),
                        new Scenario(
                                "banking-v1",
                                "EMPLOYEE",
                                "How many home loans were issued in January 2026?"),
                        new Scenario(
                                "travel-v1",
                                "TRAVELER",
                                "How many confirmed bookings in January 2026?"))) {
            var prior =
                    model.interpret(input(example.sample(), example.role(), example.question()));
            var next =
                    model.interpret(
                            follow(
                                    example.sample(),
                                    example.role(),
                                    "What about February?",
                                    prior));
            assertEquals("RESOLVED", next.status());
            assertEquals(prior.operation(), next.operation());
            assertEquals(prior.metric(), next.metric());
            assertEquals(prior.table(), next.table());
            assertEquals(prior.filters(), next.filters());
            assertEquals(prior.until(), next.from());
        }
    }

    @Test
    void onlyVersionAndMaximumRowsMayDifferFromABundledSnapshot() throws Exception {
        var published = sample("travel-v1");
        ObjectNode changed = (ObjectNode) json.valueToTree(published);
        changed.put("version", 14);
        ((ObjectNode) changed.get("security")).put("maximumRows", 3);
        assertEquals("travel-v1", model.sample(json.treeToValue(changed, DomainCatalog.class)));
        ((ObjectNode) changed.at("/businessDefinitions/0"))
                .put("definition", "Different semantics");
        var unrecorded = json.treeToValue(changed, DomainCatalog.class);
        assertEquals("", model.sample(unrecorded));
        assertTrue(
                model.examples(
                                unrecorded,
                                new UserScope("fixture", "TRAVELER", 1, 101L, null, "travel"))
                        .isEmpty());
    }

    private DraftInput input(String sample, String role, String question) {
        return new DraftInput(
                question,
                json.writeValueAsString(Map.of("sample", sample, "role", role)),
                DraftInput.Attempt.INITIAL);
    }

    private DraftInput follow(String sample, String role, String question, QueryIntent previous) {
        return new DraftInput(
                question,
                json.writeValueAsString(
                        Map.of("sample", sample, "role", role, "previousIntent", previous)),
                DraftInput.Attempt.INITIAL);
    }

    private DomainCatalog sample(String name) throws IOException {
        try (var in = new ClassPathResource("static/samples/" + name + ".json").getInputStream()) {
            return json.readValue(in, DomainCatalog.class);
        }
    }
}
