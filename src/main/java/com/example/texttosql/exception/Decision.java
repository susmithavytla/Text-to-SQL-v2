package com.example.texttosql.exception;

/** Only safe, user-facing messages and fixed reason codes are allowed here. */
public final class Decision extends RuntimeException {
    private final int http;
    private final String code;

    public Decision(int http, String code, String message) {
        super(message);
        this.http = http;
        this.code = code;
    }

    public int http() {
        return http;
    }

    public String code() {
        return code;
    }

    public static Decision forbidden() {
        return new Decision(403, "FORBIDDEN", "This question is outside your authorized scope.");
    }

    public static Decision clarify(String message) {
        return new Decision(200, "CLARIFICATION_REQUIRED", message);
    }

    public static Decision unsafe() {
        return new Decision(422, "UNSAFE", "Only read-only questions are supported.");
    }

    public static Decision unsupported() {
        return new Decision(
                422,
                "UNSUPPORTED",
                "I cannot match the complete question to approved metadata. Try one of the"
                        + " examples.");
    }

    public static Decision invalidPlan() {
        return new Decision(
                422,
                "INVALID_INTENT",
                "The active metadata does not support that interpretation. Ask an administrator to"
                        + " review it.");
    }

    public static Decision invalidSql() {
        return new Decision(
                422,
                "UNAPPROVED_SQL",
                "The proposed SQL failed independent validation. No query ran.");
    }
}
