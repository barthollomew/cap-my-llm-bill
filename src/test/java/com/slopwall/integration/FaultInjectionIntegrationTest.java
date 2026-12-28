package com.slopwall.integration;

import com.github.tomakehurst.wiremock.client.ResponseDefinitionBuilder;
import com.github.tomakehurst.wiremock.http.Fault;
import com.github.tomakehurst.wiremock.junit5.WireMockExtension;
import com.slopwall.SlopwallGateway;
import com.slopwall.client.*;
import com.slopwall.ratelimit.TokenBucketRateLimiter;
import com.slopwall.router.*;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import java.time.Duration;
import static com.github.tomakehurst.wiremock.client.WireMock.*;
import static com.github.tomakehurst.wiremock.core.WireMockConfiguration.wireMockConfig;
import static org.junit.jupiter.api.Assertions.*;

class FaultInjectionIntegrationTest {

    @RegisterExtension
    static WireMockExtension slowServer = WireMockExtension.newInstance()
        .options(wireMockConfig().dynamicPort()).build();

    @RegisterExtension
    static WireMockExtension fastServer = WireMockExtension.newInstance()
        .options(wireMockConfig().dynamicPort()).build();

    private static String okBody() {
        return """
            {"id":"t","object":"chat.completion","choices":[{"message":{"role":"assistant","content":"ok"},"finish_reason":"stop","index":0}],"usage":{"prompt_tokens":5,"completion_tokens":5,"total_tokens":10}}
            """;
    }

    @Test
    void hangingPrimary_fallbackServesWithin2100ms() {
        slowServer.stubFor(post(urlPathEqualTo("/v1/chat/completions"))
            .willReturn(aResponse()
                .withStatus(200)
                .withFixedDelay(30_000)
                .withHeader("Content-Type", "application/json")
                .withBody(okBody())));

        fastServer.stubFor(post(urlPathEqualTo("/v1/chat/completions"))
            .willReturn(aResponse()
                .withStatus(200)
                .withHeader("Content-Type", "application/json")
                .withBody(okBody())));

        var config = new RouterConfig(
            new OpenAiProvider(slowServer.baseUrl(), "k"),
            new OpenAiProvider(fastServer.baseUrl(), "k"),
            Duration.ofSeconds(2),
            new com.slopwall.breaker.SlidingWindowCircuitBreaker(),
            new com.slopwall.breaker.SlidingWindowCircuitBreaker()
        );
        var router = new FallbackRouter(config);

        long start = System.currentTimeMillis();
        var resp = router.route(AiRequest.of("t1", "gpt-4o", "ping"));
        long elapsed = System.currentTimeMillis() - start;

        assertEquals("ok", resp.content());
        assertTrue(elapsed < 2_100,
            "Expected fallback within 2100ms, actual: " + elapsed + "ms");
    }

    @Test
    void primaryCleanlyInterruptedOnTimeout() {
        slowServer.stubFor(post(urlPathEqualTo("/v1/chat/completions"))
            .willReturn(aResponse().withFixedDelay(10_000).withStatus(200).withBody(okBody())));
        fastServer.stubFor(post(urlPathEqualTo("/v1/chat/completions"))
            .willReturn(aResponse().withStatus(200)
                .withHeader("Content-Type", "application/json")
                .withBody(okBody())));

        var config = new RouterConfig(
            new OpenAiProvider(slowServer.baseUrl(), "k"),
            new OpenAiProvider(fastServer.baseUrl(), "k"),
            Duration.ofMillis(500),
            new com.slopwall.breaker.SlidingWindowCircuitBreaker(),
            new com.slopwall.breaker.SlidingWindowCircuitBreaker()
        );
        var router = new FallbackRouter(config);
        assertDoesNotThrow(() -> {
            for (int i = 0; i < 5; i++) router.route(AiRequest.of("t1", "gpt-4o", "ping"));
        });
    }

    private AiResponse chatWithFaultyPrimary(ResponseDefinitionBuilder fault, TokenBucketRateLimiter limiter) {
        slowServer.stubFor(post(urlPathEqualTo("/v1/chat/completions")).willReturn(fault));
        fastServer.stubFor(post(urlPathEqualTo("/v1/chat/completions")).willReturn(ok(okBody())));
        limiter.registerTenant("t1", 10_000, 0);
        var router = new FallbackRouter(new RouterConfig(
            new OpenAiProvider(slowServer.baseUrl(), "k"),
            new OpenAiProvider(fastServer.baseUrl(), "k"),
            Duration.ofSeconds(5),
            new com.slopwall.breaker.SlidingWindowCircuitBreaker(),
            new com.slopwall.breaker.SlidingWindowCircuitBreaker()));
        try (var gateway = SlopwallGateway.builder(router, limiter).build()) {
            return gateway.chat(AiRequest.of("t1", "gpt-4o", "ping"));
        }
    }

    private void assertFallbackAnswersOnceAndChargesOnce(ResponseDefinitionBuilder fault) {
        var limiter = new TokenBucketRateLimiter();
        assertEquals("ok", chatWithFaultyPrimary(fault, limiter).content());
        slowServer.verify(1, postRequestedFor(urlPathEqualTo("/v1/chat/completions")));
        fastServer.verify(1, postRequestedFor(urlPathEqualTo("/v1/chat/completions")));
        assertCharged(limiter, 10);
    }

    private static void assertCharged(TokenBucketRateLimiter limiter, long tokens) {
        assertTrue(limiter.tryConsume("t1", 10_000 - tokens), "charged more than " + tokens);
        assertFalse(limiter.tryConsume("t1", 1), "charged less than " + tokens);
    }

    @Test
    void primary429_fallbackAnswersOnceAndChargesOnce() {
        assertFallbackAnswersOnceAndChargesOnce(aResponse().withStatus(429));
    }

    @Test
    void primarySlowHeaders_fallbackAnswersOnceAndChargesOnce() {
        assertFallbackAnswersOnceAndChargesOnce(ok(okBody()).withFixedDelay(10_000));
    }

    @Test
    void primaryStallsMidBody_fallbackAnswersOnceAndChargesOnce() {
        assertFallbackAnswersOnceAndChargesOnce(ok(okBody()).withChunkedDribbleDelay(4, 10_000));
    }

    @Test
    void primaryDisconnectsMidBody_isNotReplayedAndKeepsEstimate() {
        var limiter = new TokenBucketRateLimiter();
        var e = assertThrows(ProviderException.class, () -> chatWithFaultyPrimary(
            aResponse().withFault(Fault.MALFORMED_RESPONSE_CHUNK), limiter));
        assertEquals(0, e.httpStatus());
        slowServer.verify(1, postRequestedFor(urlPathEqualTo("/v1/chat/completions")));
        fastServer.verify(0, postRequestedFor(urlPathEqualTo("/v1/chat/completions")));
        assertCharged(limiter, 1025); // 1 prompt token + 1024 max tokens
    }
}
