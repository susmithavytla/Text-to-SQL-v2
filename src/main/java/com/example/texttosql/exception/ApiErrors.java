package com.example.texttosql.exception;

import com.example.texttosql.dto.ErrorBody;
import com.example.texttosql.web.RequestTrace;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DataAccessException;
import org.springframework.http.ResponseEntity;
import org.springframework.transaction.TransactionException;
import org.springframework.web.HttpMediaTypeNotSupportedException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;

@RestControllerAdvice
public class ApiErrors {
    private static final Logger log = LoggerFactory.getLogger(ApiErrors.class);

    public static ResponseEntity<ErrorBody> error(
            int status, String code, String path, String message) {
        if (status == 404) log.debug("No active catalog");
        else log.warn("Request rejected code={} field={}", code, path);
        return ResponseEntity.status(status)
                .body(new ErrorBody(code, message, path, RequestTrace.id()));
    }

    @ExceptionHandler(Decision.class)
    ResponseEntity<ErrorBody> reporting(Decision e) {
        return error(e.http(), e.code(), "report", e.getMessage());
    }

    @ExceptionHandler(CatalogException.class)
    ResponseEntity<ErrorBody> catalog(CatalogException e) {
        return error(e.status(), e.code(), e.path(), e.getMessage());
    }

    @ExceptionHandler(HttpMediaTypeNotSupportedException.class)
    ResponseEntity<ErrorBody> unsupported() {
        return error(415, "UNSUPPORTED_MEDIA_TYPE", "body", "Send an application/json body.");
    }

    @ExceptionHandler({DataAccessException.class, TransactionException.class})
    ResponseEntity<ErrorBody> database(RuntimeException e) {
        log.error("Registry transaction failed type={}", e.getClass().getSimpleName());
        return error(
                503,
                "DATABASE_UNAVAILABLE",
                "registry",
                "The catalog operation could not be completed.");
    }

    @ExceptionHandler(RuntimeException.class)
    ResponseEntity<ErrorBody> unexpected(RuntimeException e) {
        log.error(
                "Unexpected error type={} location={}",
                e.getClass().getSimpleName(),
                e.getStackTrace().length == 0 ? "unknown" : e.getStackTrace()[0]);
        return error(
                500, "INTERNAL_ERROR", "request", "Report the request ID to the administrator.");
    }
}
