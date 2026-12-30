package com.example.texttosql.exception;

/** A confirmed daily model quota. Never carry upstream messages or keys to the user. */
public final class ModelQuotaException extends RuntimeException {
    public ModelQuotaException() {
        super("The daily model quota is exhausted.");
    }

    public static boolean causedBy(Throwable failure) {
        for (int i = 0; i < 16 && failure != null; i++, failure = failure.getCause()) {
            if (failure instanceof ModelQuotaException) return true;
        }
        return false;
    }
}
