package com.example.texttosql.dto;

import java.util.UUID;

/** Clients may refer to a turn but cannot send a prior intent, role, result or history. */
public record QuestionRequest(String domainId, String question, String conversationId) {
    public QuestionRequest {
        if (conversationId != null
                && !UUID.fromString(conversationId).toString().equals(conversationId))
            throw new IllegalArgumentException("Invalid conversation ID");
    }
}
