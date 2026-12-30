package com.example.texttosql.dto.ai;

import java.util.Objects;

/** The caller supplies only authorized metadata and a redacted question. */
public record DraftInput(String question, String contextJson, Attempt attempt) {
    public enum Attempt {
        INITIAL,
        SYNTAX,
        UNKNOWN_COLUMN
    }

    public DraftInput {
        if (question == null
                || question.isBlank()
                || contextJson == null
                || contextJson.isBlank()) {
            throw new IllegalArgumentException("Question and context are required");
        }
        Objects.requireNonNull(attempt);
    }
}
