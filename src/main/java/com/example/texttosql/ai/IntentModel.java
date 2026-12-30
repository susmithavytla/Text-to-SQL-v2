package com.example.texttosql.ai;

import com.example.texttosql.dto.ai.DraftInput;
import com.example.texttosql.dto.ai.QueryIntent;

/** Interpret one question using only its role-visible context. */
@FunctionalInterface
public interface IntentModel {
    QueryIntent interpret(DraftInput input);
}
