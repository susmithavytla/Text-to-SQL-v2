package com.example.texttosql.dto.ai;

import java.time.LocalDate;
import java.util.List;

/** A proposed interpretation. The server must validate every reference and permission. */
public record QueryIntent(
        String status,
        String metric,
        String operation,
        String table,
        List<String> fields,
        List<String> groupBy,
        List<String> joins,
        List<Filter> filters,
        LocalDate from,
        LocalDate until,
        String dateColumn,
        LocalDate asOf,
        Integer limit,
        String sort,
        String component,
        String clarification) {

    public record Filter(String column, String op, String value) {}

    public QueryIntent {
        fields = immutable(fields);
        groupBy = immutable(groupBy);
        joins = immutable(joins);
        filters = immutable(filters);
    }

    private static <T> List<T> immutable(List<T> entries) {
        return entries == null ? List.of() : List.copyOf(entries);
    }
}
