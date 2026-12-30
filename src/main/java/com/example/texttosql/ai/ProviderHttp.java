package com.example.texttosql.ai;

import com.example.texttosql.exception.ModelQuotaException;
import tools.jackson.databind.json.JsonMapper;
import java.net.URI;
import java.time.Instant;
import java.util.concurrent.ConcurrentHashMap;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.cloud.client.circuitbreaker.CircuitBreaker;
import org.springframework.web.client.ResourceAccessException;


import java.io.EOFException;
import java.net.SocketException;
import java.net.UnknownHostException;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpTimeoutException;
import java.net.http.HttpResponse;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicBoolean;
import java.time.Duration;
import java.util.Set;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

/** One bounded HTTP exchange per attempt, shared by all provider protocols. */
class ProviderHttp {
    private static final Logger log = LoggerFactory.getLogger(ProviderHttp.class);
    private static final Set<Integer> TRANSIENT_STATUS = Set.of(408, 429, 500, 502, 503, 504);
    private static final JsonMapper JSON = JsonMapper.builder().build();
    // This transport serves one configured provider and at most two fixed model endpoints.
    private final ConcurrentHashMap<URI, Instant> quotaUntil = new ConcurrentHashMap<>();
    private final Duration deadline;
    private final CircuitBreaker breaker;
    private final HttpClient http;
    private final GeminiFallback fallback;

    ProviderHttp(Duration deadline, CircuitBreaker breaker) {
        this(deadline, breaker, null);
    }

    ProviderHttp(Duration deadline, CircuitBreaker breaker, GeminiFallback fallback) {
        this.fallback = fallback;
        this.deadline = deadline;
        this.breaker = breaker;
        this.http =
                HttpClient.newBuilder()
                        .connectTimeout(Duration.ofMillis(Math.min(5000, deadline.toMillis())))
                        .followRedirects(HttpClient.Redirect.NEVER)
                        .build();
    }

    byte[] exchange(HttpRequest outbound) {
        // The retry state belongs to this one provider round, never another user or tool call.
        var useFallback = new AtomicBoolean();
        var quotaDenied = new AtomicBoolean();
        byte[] result =
                breaker.run(
                        () -> {
                            var request = outbound;
                            if (fallback != null && useFallback.get()) {
                                request = fallback.retry(outbound);
                                log.info("Retrying Gemini round on configured fallback model");
                            }
                            // A daily quota is not a transient outage. Skip both Spring retry
                            // and breaker failure accounting, then propagate a typed error.
                            try {
                                return send(request, useFallback);
                            } catch (ModelQuotaException exhausted) {
                                quotaDenied.set(true);
                                return null;
                            }
                        },
                        failure -> {
                            throw new IllegalStateException(
                                    "The model is temporarily unavailable.");
                        });
        if (quotaDenied.get()) throw new ModelQuotaException();
        if (result == null) throw new IllegalStateException("Model request failed.");
        return result;
    }

    CompletableFuture<HttpResponse<byte[]>> dispatch(HttpRequest request) {
        return http.sendAsync(request, info -> new LimitedBody());
    }

    /** Only transient transport errors count against the shared provider circuit. */
    private byte[] send(HttpRequest request, AtomicBoolean useFallback) {
        var until = quotaUntil.get(request.uri());
        if (until != null && Instant.now().isBefore(until)) throw new ModelQuotaException();
        log.debug("Requesting a structured model response");
        var pending = dispatch(request);
        try {
            var response = pending.get(deadline.toMillis(), TimeUnit.MILLISECONDS);
            int status = response.statusCode();
            if (status == 200) return response.body();
            log.warn("Model request rejected status={}", status);
            if (status == 429 && "generativelanguage.googleapis.com".equals(request.uri().getHost())) {
                long delay = dailyQuotaDelay(response.body());
                if (delay >= 0) {
                    if (delay > 0) quotaUntil.merge(request.uri(), Instant.now().plusSeconds(delay),
                            (old, next) -> old.isAfter(next) ? old : next);
                    log.warn("Daily Gemini quota exhausted, cooldownSeconds={}", delay);
                    throw new ModelQuotaException();
                }
            }
            if (TRANSIENT_STATUS.contains(status)) {
                // Preserve ordinary retry behaviour on 429 without switching around quotas.
                if (status != 429) useFallback.set(true);
                throw new ResourceAccessException("Temporary model provider error.");
            }
            return null;
        } catch (InterruptedException stopped) {
            Thread.currentThread().interrupt();
            return null;
        } catch (TimeoutException timeout) {
            useFallback.set(true);
            throw new ResourceAccessException("Model request timed out.");
        } catch (ExecutionException failed) {
            log.warn("Model request failed type={}", failed.getCause().getClass().getSimpleName());
            // The JDK can wrap a dropped connection in an IOException. A size-limit
            // rejection is also an IOException, so only retry known network failures.
            for (var cause = failed.getCause(); cause != null; cause = cause.getCause()) {
                if (cause instanceof HttpTimeoutException) useFallback.set(true);
                if (cause instanceof HttpTimeoutException
                        || cause instanceof SocketException
                        || cause instanceof UnknownHostException
                        || cause instanceof EOFException) {
                    throw new ResourceAccessException("Model connection failed.");
                }
            }
            return null;
        } finally {
            if (!pending.isDone()) pending.cancel(true);
        }
    }

    // Only read structured quota metadata. Never log the upstream text or credentials.
    // -1 indicates an ordinary 429, 0 a daily limit without a usable retry time.
    static long dailyQuotaDelay(byte[] body) {
        if (body == null) return -1;
        try {
            boolean daily = false;
            long seconds = 0;
            for (var detail : JSON.readTree(body).at("/error/details")) {
                for (var violation : detail.path("violations")) {
                    String id = violation.path("quotaId").asString("");
                    daily |= id.toLowerCase(java.util.Locale.ROOT).contains("perday");
                }
                String delay = detail.path("retryDelay").asString("");
                if (delay.matches("[0-9]{1,6}([.][0-9]{1,9})?s")) {
                    seconds = Math.min(86400, (long) Math.ceil(Double.parseDouble(
                            delay.substring(0, delay.length() - 1))));
                }
            }
            return daily ? seconds : -1;
        } catch (RuntimeException malformed) {
            return -1;
        }
    }
}
