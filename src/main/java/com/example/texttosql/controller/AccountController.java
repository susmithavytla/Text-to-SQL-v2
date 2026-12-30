package com.example.texttosql.controller;

import com.example.texttosql.exception.AccountProblem;
import com.example.texttosql.exception.ApiErrors;
import com.example.texttosql.security.SourcePolicy;
import com.example.texttosql.security.UserScope;
import com.example.texttosql.service.AccountService;

import jakarta.servlet.http.HttpServletRequest;

import org.springframework.dao.DataAccessException;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

import tools.jackson.core.JacksonException;
import tools.jackson.databind.json.JsonMapper;

import java.io.IOException;
import java.util.List;

/** Only the platform administrator can use these routes, via the shared SecurityFilterChain. */
@RestController
@RequestMapping("/api/admin")
final class AccountController {
    private final AccountService accounts;
    private final JsonMapper json;

    AccountController(AccountService accounts, JsonMapper json) {
        this.accounts = accounts;
        this.json = json;
    }

    private record Create(
            String username,
            String password,
            String domainId,
            String role,
            Long tenantId,
            Long subjectId,
            Long unitId) {
        @Override
        public String toString() {
            return "Create[redacted]";
        }
    }

    private record Password(String password) {
        @Override
        public String toString() {
            return "Password[redacted]";
        }
    }

    private record Status(Boolean enabled) {}

    @GetMapping("/access-options")
    List<SourcePolicy.AccessOption> options() {
        return accounts.options();
    }

    @PostMapping(value = "/users", consumes = "application/json")
    ResponseEntity<Void> create(HttpServletRequest req) throws IOException {
        var body = read(req, Create.class);
        if (body.tenantId() == null
                || body.username() == null
                || body.role() == null
                || body.domainId() == null
                || body.password() == null) throw malformed();
        accounts.create(
                new UserScope(
                        body.username(),
                        body.role(),
                        body.tenantId(),
                        body.subjectId(),
                        body.unitId(),
                        body.domainId()),
                body.password());
        return ResponseEntity.status(201).build();
    }

    @PostMapping(value = "/users/{username}/status", consumes = "application/json")
    ResponseEntity<Void> status(@PathVariable String username, HttpServletRequest req)
            throws IOException {
        var body = read(req, Status.class);
        if (body.enabled() == null) throw malformed();
        accounts.status(username, body.enabled());
        return ResponseEntity.noContent().build();
    }

    @PostMapping(value = "/users/{username}/password", consumes = "application/json")
    ResponseEntity<Void> reset(@PathVariable String username, HttpServletRequest req)
            throws IOException {
        var body = read(req, Password.class);
        if (body.password() == null) throw malformed();
        accounts.reset(username, body.password());
        return ResponseEntity.noContent().build();
    }

    private <T> T read(HttpServletRequest req, Class<T> type) throws IOException {
        if (req.getQueryString() != null) throw malformed();
        byte[] bytes = req.getInputStream().readNBytes(8193);
        try {
            if (bytes.length > 8192)
                throw new AccountProblem(413, "TOO_LARGE", "Login payload exceeds 8 KiB.");
            T body = json.readValue(bytes, type);
            if (body == null) throw malformed();
            return body;
        } catch (JacksonException bad) {
            throw malformed();
        } finally {
            java.util.Arrays.fill(bytes, (byte) 0);
        }
    }

    private static AccountProblem malformed() {
        return new AccountProblem(400, "INVALID_JSON", "Check the required account fields.");
    }

    @ExceptionHandler(AccountProblem.class)
    ResponseEntity<?> rejected(AccountProblem problem) {
        return ApiErrors.error(problem.status, problem.code, "account", problem.getMessage());
    }

    @ExceptionHandler(DataAccessException.class)
    ResponseEntity<?> unavailable() {
        return ApiErrors.error(
                503, "DATABASE_UNAVAILABLE", "account", "Login service unavailable.");
    }
}
