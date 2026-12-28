package com.slopwall.integration;

import com.slopwall.SlopwallGateway;
import com.slopwall.breaker.SlidingWindowCircuitBreaker;
import com.slopwall.client.*;
import com.slopwall.ratelimit.TokenBucketRateLimiter;
import com.slopwall.router.*;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import java.net.http.HttpTimeoutException;
import java.time.Duration;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Supplier;
import static org.junit.jupiter.api.Assertions.*;

class FailoverBillingTest {

    private static final class FailingProvider implements AiProvider {
        final AtomicInteger calls = new AtomicInteger();
        final Supplier<ProviderException> failure;

        FailingProvider(Supplier<ProviderException> failure) { this.failure = failure; }

        public AiResponse call(AiRequest req) { calls.incrementAndGet(); throw failure.get(); }
        public int estimateTokens(AiRequest req) { return 40; }
        public String name() { return "stub"; }
    }

    private static FailingProvider status(int status) {
        return new FailingProvider(() -> new ProviderException("stub", status, "error"));
    }

    private static FailingProvider timeout() {
        return new FailingProvider(() ->
            new ProviderException("stub", 0, "timed out", new HttpTimeoutException("timeout")));
    }

    private final TokenBucketRateLimiter limiter = new TokenBucketRateLimiter();
    private final SlidingWindowCircuitBreaker fallbackBreaker = new SlidingWindowCircuitBreaker();

    private int failedStatus(AiProvider primary, AiProvider fallback) {
        return failedStatus(primary, fallback, Duration.ofSeconds(2));
    }

    private int failedStatus(AiProvider primary, AiProvider fallback, Duration primaryTimeout) {
        limiter.registerTenant("t1", 100, 0);
        var router = new FallbackRouter(new RouterConfig(primary, fallback, primaryTimeout,
            new SlidingWindowCircuitBreaker(), fallbackBreaker));
        try (var gateway = SlopwallGateway.builder(router, limiter).build()) {
            return assertThrows(ProviderException.class,
                () -> gateway.chat(AiRequest.of("t1", "gpt-4o", "ping"))).httpStatus();
        }
    }

    private void assertRemaining(long tokens) {
        assertTrue(limiter.tryConsume("t1", tokens), "fewer than " + tokens + " tokens left");
        assertFalse(limiter.tryConsume("t1", 1), "more than " + tokens + " tokens left");
    }

    @Test
    void bothProviders429_refundsEstimate() {
        var primary = status(429);
        var fallback = status(429);
        assertEquals(429, failedStatus(primary, fallback));
        assertEquals(1, primary.calls.get());
        assertEquals(1, fallback.calls.get());
        assertRemaining(100);
    }

    @Test
    void primary429ThenFallback503_refundsEstimate() {
        assertEquals(503, failedStatus(status(429), status(503)));
        assertRemaining(100);
    }

    @Test
    void primary429ThenFallbackBreakerOpen_refundsEstimate() {
        for (int i = 0; i < 10; i++) fallbackBreaker.recordFailure();
        var fallback = status(429);
        assertEquals(503, failedStatus(status(429), fallback));
        assertEquals(0, fallback.calls.get());
        assertRemaining(100);
    }

    @ParameterizedTest
    @ValueSource(ints = {429, 503})
    void routerTimesOutPrimaryThenFallbackRejects_keepsEstimate(int fallbackStatus) {
        var primary = new FailingProvider(() -> {
            try {
                Thread.sleep(Duration.ofSeconds(10));
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            return new ProviderException("stub", 429, "ended after the router gave up");
        });
        var fallback = status(fallbackStatus);
        assertEquals(fallbackStatus, failedStatus(primary, fallback, Duration.ofMillis(50)));
        assertEquals(1, fallback.calls.get());
        assertRemaining(60);
    }

    @Test
    void primaryTimeoutThenFallbackBreakerOpen_keepsEstimate() {
        for (int i = 0; i < 10; i++) fallbackBreaker.recordFailure();
        var fallback = status(429);
        assertEquals(503, failedStatus(timeout(), fallback));
        assertEquals(0, fallback.calls.get());
        assertRemaining(60);
    }

    @Test
    void primary429ThenFallback502_keepsEstimate() {
        assertEquals(502, failedStatus(status(429), status(502)));
        assertRemaining(60);
    }

    @Test
    void sameExceptionFromBothProviders_isRethrownAndRefunded() {
        var shared = new ProviderException("stub", 503, "error");
        var provider = new FailingProvider(() -> shared);
        assertEquals(503, failedStatus(provider, provider));
        assertEquals(2, provider.calls.get());
        assertRemaining(100);
    }
}
