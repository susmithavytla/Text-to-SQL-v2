package com.example.texttosql.service.question;

import com.example.texttosql.exception.Decision;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Component;
import tools.jackson.core.StreamReadFeature;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import java.util.Set;

/** Inspect planner estimates without running the answer or exposing the plan to the caller. */
@Component
final class QueryCostGuard {
    private static final Logger log = LoggerFactory.getLogger(QueryCostGuard.class);
    private static final JsonMapper JSON = JsonMapper.builder()
            .enable(StreamReadFeature.STRICT_DUPLICATE_DETECTION)
            .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS).build();
    private static final Set<String> JOINS = Set.of("Nested Loop", "Hash Join", "Merge Join");

    private final long maxCost;
    private final long maxRows;
    private final int maxNodes;
    private final int maxJoins;
    private final int maxDepth;

    QueryCostGuard(
            @Value("${QUERY_MAX_COST:100000}") long maxCost,
            @Value("${QUERY_MAX_PLAN_ROWS:1000000}") long maxRows,
            @Value("${QUERY_MAX_PLAN_NODES:128}") int maxNodes,
            @Value("${QUERY_MAX_PLAN_JOINS:24}") int maxJoins,
            @Value("${QUERY_MAX_PLAN_DEPTH:32}") int maxDepth) {
        if (maxCost < 1 || maxRows < 1 || maxNodes < 1 || maxJoins < 0
                || maxDepth < 1 || maxDepth > 128)
            throw new IllegalArgumentException("Invalid query planning limits.");
        this.maxCost = maxCost;
        this.maxRows = maxRows;
        this.maxNodes = maxNodes;
        this.maxJoins = maxJoins;
        this.maxDepth = maxDepth;
    }

    void verify(NamedParameterJdbcTemplate jdbc, ApprovedQuery query) {
        // Identical connection, scope, SQL and typed parameters. Never EXPLAIN ANALYZE.
        String plan = jdbc.queryForObject(
                "EXPLAIN (FORMAT JSON) " + query.sql(), query.parameters(), String.class);
        check(plan);
    }

    void check(String json) {
        try {
            if (json == null || json.length() > 1_048_576) throw unavailable();
            var result = JSON.readTree(json);
            if (!result.isArray() || result.size() != 1) throw unavailable();
            var work = new Work();
            visit(result.get(0).path("Plan"), 1, work);
            log.debug("Plan accepted cost={} rows={} nodes={} joins={}",
                    work.cost, work.rows, work.nodes, work.joins);
        } catch (Decision refused) {
            throw refused;
        } catch (RuntimeException malformed) {
            throw unavailable();
        }
    }

    private static final class Work {
        int nodes;
        int joins;
        long rows;
        double cost;
    }

    private void visit(JsonNode node, int depth, Work work) {
        if (depth > maxDepth || ++work.nodes > maxNodes) throw tooExpensive();
        var name = node.path("Node Type");
        var cost = node.path("Total Cost");
        var rows = node.path("Plan Rows");
        if (!name.isString() || name.asString().isBlank() || !cost.isNumber()
                || !Double.isFinite(cost.asDouble()) || cost.asDouble() < 0
                || !rows.isIntegralNumber() || !rows.canConvertToLong() || rows.asLong() < 0)
            throw unavailable();
        // Parent cost already includes its children. Row estimates count intermediate work.
        work.cost = Math.max(work.cost, cost.asDouble());
        if (JOINS.contains(name.asString())) work.joins++;
        if (work.cost > maxCost || work.joins > maxJoins || rows.asLong() > maxRows - work.rows)
            throw tooExpensive();
        work.rows += rows.asLong();
        if (node.has("Plans")) {
            if (!node.get("Plans").isArray()) throw unavailable();
            for (var child : node.get("Plans")) visit(child, depth + 1, work);
        }
    }

    private static Decision unavailable() {
        return new Decision(503, "PLAN_UNAVAILABLE", "The database plan could not be verified.");
    }

    private static Decision tooExpensive() {
        return new Decision(422, "QUERY_TOO_EXPENSIVE",
                "The report exceeds the query budget. Try a shorter date range or fewer groupings.");
    }
}
