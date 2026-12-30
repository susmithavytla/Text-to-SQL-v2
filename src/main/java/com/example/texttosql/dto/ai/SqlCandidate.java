package com.example.texttosql.dto.ai;

import java.util.List;
import java.util.Objects;

/** Untrusted output. Only a separate SQL validator may approve it for execution. */
public record SqlCandidate(String sql, List<Binding> parameters) {
    public record Binding(String name, String type, String value) {
        public Binding {
            Objects.requireNonNull(name);
            Objects.requireNonNull(type);
            Objects.requireNonNull(value);
        }
    }

    public SqlCandidate {
        if (sql == null || sql.isBlank()) {
            throw new IllegalArgumentException("Missing draft SQL");
        }
        parameters = List.copyOf(parameters);
    }
}
