package com.example.texttosql.exception;

/** Safe, fixed messages only. Never attach a request or a database exception. */
public final class AccountProblem extends RuntimeException {
    public final int status;
    public final String code;

    public AccountProblem(int status, String code, String message) {
        super(message);
        this.status = status;
        this.code = code;
    }

    public static AccountProblem denied() {
        return new AccountProblem(403, "FORBIDDEN", "That account or scope is not permitted.");
    }

    public static AccountProblem invalid() {
        return new AccountProblem(
                422, "INVALID_ACCOUNT", "Check the login, password and existing scope.");
    }
}
