package com.example.texttosql.config;

import com.example.texttosql.dto.ErrorBody;
import com.example.texttosql.security.QuestionUsers;
import com.example.texttosql.security.SessionRevisionFilter;
import com.example.texttosql.web.RequestTrace;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.annotation.Order;
import org.springframework.security.authentication.AuthenticationServiceException;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.http.SessionCreationPolicy;
import org.springframework.security.web.AuthenticationEntryPoint;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.security.web.access.AccessDeniedHandler;
import org.springframework.security.web.authentication.AuthenticationFailureHandler;
import org.springframework.security.web.context.SecurityContextHolderFilter;

import tools.jackson.databind.json.JsonMapper;

import java.io.IOException;

@Configuration(proxyBeanMethods = false)
public class SecurityConfig {
    private static final Logger log = LoggerFactory.getLogger(SecurityConfig.class);

    // Isolate command-line Basic authentication from browser sessions. A browser may still send
    // cached Authorization headers from an older version of the demo, even after form logout.
    @Bean
    @Order(1)
    SecurityFilterChain scripts(HttpSecurity http, JsonMapper mapper) throws Exception {
        http.securityMatcher(SecurityConfig::scriptRequest)
                .sessionManagement(s -> s.sessionCreationPolicy(SessionCreationPolicy.STATELESS))
                .csrf(c -> c.ignoringRequestMatchers(SecurityConfig::scriptPost))
                .httpBasic(b -> b.authenticationEntryPoint(unauthorized(mapper)));
        return protect(http, mapper);
    }

    @Bean
    SecurityFilterChain browser(HttpSecurity http, JsonMapper mapper, QuestionUsers users)
            throws Exception {
        http.addFilterAfter(
                new SessionRevisionFilter(users, mapper), SecurityContextHolderFilter.class);
        // Spring's session CSRF token protects login, logout, questions and catalog publication.
        // Authentication rotates the session ID and invalidates the anonymous token.
        http.sessionManagement(s -> s.sessionFixation(f -> f.changeSessionId()))
                .formLogin(
                        f ->
                                f.loginPage("/login.html")
                                        .loginProcessingUrl("/login")
                                        .successHandler((req, res, user) -> res.setStatus(204))
                                        .failureHandler(loginFailed(mapper))
                                        .permitAll())
                .logout(
                        l ->
                                l.logoutUrl("/logout")
                                        .invalidateHttpSession(true)
                                        .deleteCookies("TEXTSQLSESSION")
                                        .logoutSuccessHandler(
                                                (req, res, user) -> res.setStatus(204)));
        return protect(http, mapper);
    }

    private SecurityFilterChain protect(HttpSecurity http, JsonMapper mapper) throws Exception {
        return http.requestCache(c -> c.disable())
                .authorizeHttpRequests(
                        a ->
                                a.requestMatchers(
                                                "/actuator/health",
                                                "/actuator/health/readiness",
                                                "/api/session",
                                                "/login.html",
                                                "/login.js",
                                                "/login.css",
                                                "/brand.svg",
                                                "/landscape.svg",
                                                "/session.css",
                                                "/session.js")
                                        .permitAll()
                                        .requestMatchers("/api/mcp")
                                        .access((auth, ctx) -> new org.springframework.security.authorization.AuthorizationDecision(
                                                scriptRequest(ctx.getRequest()) && auth.get().getAuthorities().stream()
                                                        .anyMatch(grant -> "ASK".equals(grant.getAuthority()))))
                                        .requestMatchers(
                                                "/ask.html",
                                                "/ask.js",
                                                "/overview.js",
                                                "/ask.css",
                                                "/api/questions",
                                                "/api/questions/context",
                                                "/api/questions/overview")
                                        .hasAuthority("ASK")
                                        .anyRequest()
                                        .hasRole("ADMIN"))
                .exceptionHandling(
                        e ->
                                e.authenticationEntryPoint(unauthorized(mapper))
                                        .accessDeniedHandler(forbidden(mapper)))
                .headers(
                        h ->
                                h.contentSecurityPolicy(
                                        c ->
                                                c.policyDirectives(
                                                        "default-src 'self'; frame-ancestors"
                                                            + " 'none'; base-uri 'none'; object-src"
                                                            + " 'none'; form-action 'self'")))
                .build();
    }

    private AuthenticationFailureHandler loginFailed(JsonMapper mapper) {
        return (req, res, ex) -> {
            if (ex instanceof AuthenticationServiceException) {
                loginUnavailable(res, mapper);
                return;
            }
            reject(res, mapper, 401, "INVALID_CREDENTIALS", "Check your username and password.");
        };
    }

    private void loginUnavailable(HttpServletResponse res, JsonMapper mapper) throws IOException {
        reject(res, mapper, 503, "DATABASE_UNAVAILABLE", "Login service unavailable.");
    }

    private AccessDeniedHandler forbidden(JsonMapper mapper) {
        return (req, res, ex) -> {
            if (pageNavigation(req)) {
                // Redirect an authenticated user to their own workspace.
                res.sendRedirect("/ask.html".equals(req.getRequestURI()) ? "/" : "/ask.html");
                return;
            }
            reject(
                    res,
                    mapper,
                    403,
                    "FORBIDDEN",
                    "Check your access or refresh the page and try again.");
        };
    }

    private AuthenticationEntryPoint unauthorized(JsonMapper mapper) {
        return (req, res, ex) -> {
            if (ex instanceof AuthenticationServiceException) {
                loginUnavailable(res, mapper);
                return;
            }
            if (pageNavigation(req)) {
                res.sendRedirect("/login.html");
                return;
            }
            reject(res, mapper, 401, "UNAUTHENTICATED", "Sign in with your account credentials.");
        };
    }

    private static boolean pageNavigation(HttpServletRequest request) {
        return "GET".equals(request.getMethod())
                && switch (request.getRequestURI()) {
                    case "/", "/index.html", "/ask.html" -> acceptsHtml(request);
                    default -> false;
                };
    }

    private static boolean acceptsHtml(HttpServletRequest request) {
        String accept = request.getHeader("Accept");
        return "navigate".equals(request.getHeader("Sec-Fetch-Mode"))
                || (accept != null && accept.contains("text/html"));
    }

    private static boolean scriptRequest(HttpServletRequest request) {
        if (request.getRequestedSessionId() != null
                || request.getHeader("Sec-Fetch-Mode") != null
                || request.getHeader("Origin") != null
                || acceptsHtml(request)) return false;
        return switch (request.getRequestURI()) {
            case "/login", "/logout", "/api/session" -> false;
            default ->
                    request.getRequestURI().startsWith("/api/")
                            || request.getHeader("Authorization") != null;
        };
    }

    private static boolean scriptPost(HttpServletRequest request) {
        return "POST".equals(request.getMethod())
                && "XMLHttpRequest".equals(request.getHeader("X-Requested-With"))
                && ("/api/domains".equals(request.getRequestURI())
                        || "/api/questions".equals(request.getRequestURI())
                        || "/api/mcp".equals(request.getRequestURI())
                        || request.getRequestURI()
                                .matches(
                                        "/api/admin/users(?:/[a-z][a-z0-9]{0,30}/(?:status|password))?"));
    }

    private void reject(
            HttpServletResponse res, JsonMapper mapper, int status, String code, String message)
            throws IOException {
        log.warn("Security check rejected request code={}", code);
        res.setStatus(status);
        res.setContentType("application/json");
        res.getOutputStream()
                .write(
                        mapper.writeValueAsBytes(
                                new ErrorBody(code, message, "request", RequestTrace.id())));
    }
}
