package com.example.texttosql.exception;

/** Allows metadata administration to work before a live provider is configured. */
public final class ModelNotConfiguredException extends IllegalStateException {
    public ModelNotConfiguredException() {
        super("Configure MODEL_URL and MODEL_NAME, plus MODEL_KEY for remote providers.");
    }
}
