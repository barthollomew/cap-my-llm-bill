package com.slopwall.integration;

import com.slopwall.SlopwallGateway;
import com.slopwall.breaker.SlidingWindowCircuitBreaker;
import com.slopwall.client.*;
import com.slopwall.ratelimit.TokenBucketRateLimiter;
import com.slopwall.router.*;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.*;
import java.net.*;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicInteger;
import static org.junit.jupiter.api.Assertions.*;

class PartialResponseTest {

    private static final String PARTIAL = "{\"content\":[{\"type\":\"text\",\"text\":\"first tok";

    private final AtomicInteger fallbackCalls = new AtomicInteger();
    private final CountDownLatch testDone = new CountDownLatch(1);
    private final TokenBucketRateLimiter limiter = new TokenBucketRateLimiter();
    private HttpServer server;

    @BeforeEach
    void setUp() throws Exception {
        server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        limiter.registerTenant("t1", 1000, 0);
    }

    @AfterEach
    void tearDown() {
        testDone.countDown();
        server.stop(0);
    }

    private void servePartialBody(boolean thenStall) {
        server.createContext("/v1/messages", ex -> {
            ex.getRequestBody().readAllBytes();
            ex.sendResponseHeaders(200, 500);
            ex.getResponseBody().write(PARTIAL.getBytes(StandardCharsets.US_ASCII));
            ex.getResponseBody().flush();
            try {
                if (thenStall) testDone.await();
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            ex.close();
        });
        server.start();
    }

    private SlopwallGateway gateway(Duration primaryTimeout) {
        var fallback = new AiProvider() {
            public AiResponse call(AiRequest req) {
                fallbackCalls.incrementAndGet();
                return new AiResponse("whole answer", 10, 20, "fallback", false);
            }
            public int estimateTokens(AiRequest req) { return 0; }
            public String name() { return "fallback"; }
        };
        var primary = new AnthropicProvider("http://127.0.0.1:" + server.getAddress().getPort(), "k");
        return SlopwallGateway.builder(new FallbackRouter(new RouterConfig(primary, fallback, primaryTimeout,
            new SlidingWindowCircuitBreaker(), new SlidingWindowCircuitBreaker())), limiter).build();
    }

    // "ping" is 4 characters, so the reservation is 1 + 100
    private static AiRequest request() {
        return new AiRequest("t1", "m", "ping", 100, Duration.ofSeconds(10));
    }

    private void assertRemaining(long tokens) {
        assertTrue(limiter.tryConsume("t1", tokens), "fewer than " + tokens + " tokens left");
        assertFalse(limiter.tryConsume("t1", 1), "more than " + tokens + " tokens left");
    }

    @Test
    void primaryStallsMidBody_fallbackAnswersAndOnlyItsUsageIsCharged() {
        servePartialBody(true);
        try (var gateway = gateway(Duration.ofSeconds(1))) {
            var answer = assertTimeout(Duration.ofSeconds(5), () -> gateway.chat(request()));
            assertEquals("whole answer", answer.content());
        }
        assertEquals(1, fallbackCalls.get());
        assertRemaining(970);
    }

    @Test
    void primaryDropsConnectionMidBody_failsWithoutFallbackAndKeepsEstimate() {
        servePartialBody(false);
        try (var gateway = gateway(Duration.ofSeconds(10))) {
            var e = assertThrows(ProviderException.class, () -> gateway.chat(request()));
            assertEquals(0, e.httpStatus());
            assertEquals("anthropic", e.provider());
        }
        assertEquals(0, fallbackCalls.get());
        assertRemaining(899);
    }
}
