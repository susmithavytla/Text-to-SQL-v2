package com.example.texttosql.exception;

/** Safe client-facing errors. Messages never contain a raw database exception or supplied value. */
public final class CatalogException extends RuntimeException {
    private final int status;
    private final String code;
    private final String path;

    private CatalogException(int status, String code, String path, String message) {
        super(message);
        this.status = status;
        this.code = code;
        this.path = path;
    }

    public static CatalogException invalid(String path, String message) {
        return new CatalogException(422, "INVALID_CATALOG", path, message);
    }

    public static CatalogException conflict(String message) {
        return new CatalogException(409, "VERSION_CONFLICT", "version", message);
    }

    public static CatalogException denied(String path) {
        return new CatalogException(403, "FORBIDDEN", path, "The server policy does not allow this operation.");
    }

    public static CatalogException missing() {
        return new CatalogException(404, "NO_ACTIVE_VERSION", "domain.id", "No version has been published yet.");
    }

    public int status() { return status; }
    public String code() { return code; }
    public String path() { return path; }
}
