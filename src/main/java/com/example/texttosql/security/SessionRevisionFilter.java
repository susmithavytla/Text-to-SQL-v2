package com.example.texttosql.security;

import com.example.texttosql.dto.ErrorBody;
import com.example.texttosql.web.RequestTrace;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;

import org.springframework.dao.DataAccessException;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.web.filter.OncePerRequestFilter;

import tools.jackson.databind.json.JsonMapper;

import java.io.IOException;

/** Registered inside the browser security chain only, after loading the SecurityContext. */
public final class SessionRevisionFilter extends OncePerRequestFilter {
    private final QuestionUsers users;

    private final JsonMapper mapper;

    public SessionRevisionFilter(QuestionUsers users, JsonMapper mapper) {
        this.users = users;
        this.mapper = mapper;
    }

    // Let Spring check CSRF and invalidate the local session even when PostgreSQL is unavailable.
    @Override
    protected boolean shouldNotFilter(HttpServletRequest request) {
        return "POST".equals(request.getMethod())
                && (request.getContextPath() + "/logout").equals(request.getRequestURI());
    }

    private void reject(HttpServletResponse res, int status, String code, String message)
            throws IOException {
        res.setStatus(status);
        res.setHeader("Cache-Control", "no-store");
        res.setContentType("application/json");
        res.getOutputStream()
                .write(
                        mapper.writeValueAsBytes(
                                new ErrorBody(code, message, "request", RequestTrace.id())));
    }

    @Override
    protected void doFilterInternal(
            HttpServletRequest req, HttpServletResponse res, FilterChain chain)
            throws ServletException, IOException {
        var actor = SecurityContextHolder.getContext().getAuthentication();
        if (actor != null && actor.isAuthenticated()) {
            try {
                if (!users.current(actor)) {
                    SecurityContextHolder.clearContext();
                    var session = req.getSession(false);
                    if (session != null) session.invalidate();
                    // A stale POST must not be treated as a fresh login or pass with an old token.
                    if (!"GET".equals(req.getMethod())) {
                        reject(res, 401, "UNAUTHENTICATED", "Sign in again.");
                        return;
                    }
                }
            } catch (DataAccessException unavailable) {
                reject(res, 503, "DATABASE_UNAVAILABLE", "Login service unavailable.");
                return;
            }
        }
        chain.doFilter(req, res);
    }
}
