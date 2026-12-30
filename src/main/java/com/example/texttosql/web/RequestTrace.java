package com.example.texttosql.web;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.slf4j.MDC;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;

import java.io.IOException;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

/** Adds a fresh ID before authentication. Never log headers, request bodies or arbitrary URLs. */
@Component
@Order(Ordered.HIGHEST_PRECEDENCE + 1)
public class RequestTrace extends OncePerRequestFilter {
    private static final Logger log = LoggerFactory.getLogger(RequestTrace.class);

    public static String id() { return MDC.get("requestId"); }

    @Override
    protected void doFilterInternal(HttpServletRequest req, HttpServletResponse res, FilterChain chain)
            throws ServletException, IOException {
        long start = System.nanoTime();
        String id = UUID.randomUUID().toString();
        res.setHeader("X-Request-Id", id);
        try (var ignored = MDC.putCloseable("requestId", id)) {
            boolean api = req.getRequestURI().startsWith("/api/");
            try {
                if (api) log.debug("Received API request method={}", req.getMethod());
                chain.doFilter(req, res);
            } finally {
                if (api || res.getStatus() >= 400) {
                    long elapsed = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start);
                    log.info("HTTP method={} status={} elapsedMs={}", req.getMethod(), res.getStatus(), elapsed);
                }
            }
        }
    }
}
