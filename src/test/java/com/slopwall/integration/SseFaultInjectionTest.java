package com.slopwall.integration;

import com.slopwall.SlopwallGateway;
import com.slopwall.client.*;
import com.slopwall.ratelimit.TokenBucketRateLimiter;
import com.slopwall.router.*;
import org.junit.jupiter.api.Test;
import java.io.*;
import java.net.*;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.concurrent.atomic.AtomicInteger;
import static org.junit.jupiter.api.Assertions.*;

class SseFaultInjectionTest {

    private static final long CAPACITY = 10_000;
    private static final String BODY =
        "{\"choices\":[{\"message\":{\"content\":\"ok\"}}],\"usage\":{\"prompt_tokens\":5,\"completion_tokens\":5}}";

    enum Fault { NONE, HTTP_429, SLOW_HEADERS, STALL_MID_BODY, DISCONNECT_MID_BODY }

    static final class MockSseServer implements AutoCloseable {
        final ServerSocket socket;
        final AtomicInteger hits = new AtomicInteger();

        MockSseServer(Fault fault) throws IOException {
            socket = new ServerSocket(0, 50, InetAddress.getLoopbackAddress());
            Thread.ofVirtual().start(() -> {
                while (!socket.isClosed()) {
                    try {
                        Socket s = socket.accept();
                        Thread.ofVirtual().start(() -> serve(s, fault));
                    } catch (IOException e) {
                        return;
                    }
                }
            });
        }

        String baseUrl() { return "http://127.0.0.1:" + socket.getLocalPort(); }

        private void serve(Socket s, Fault fault) {
            try (s) {
                var in = new BufferedReader(new InputStreamReader(s.getInputStream(), StandardCharsets.UTF_8));
                int contentLength = 0;
                for (String line; (line = in.readLine()) != null && !line.isEmpty(); ) {
                    if (line.toLowerCase().startsWith("content-length:")) {
                        contentLength = Integer.parseInt(line.substring(15).trim());
                    }
                }
                for (int i = 0; i < contentLength; i++) in.read();
                hits.incrementAndGet();
                OutputStream out = s.getOutputStream();
                if (fault == Fault.HTTP_429) {
                    out.write(("HTTP/1.1 429 Too Many Requests\r\nContent-Length: 0\r\n\r\n").getBytes());
                    out.flush();
                    return;
                }
                if (fault == Fault.SLOW_HEADERS) Thread.sleep(5_000);
                out.write(("HTTP/1.1 200 OK\r\nContent-Type: text/event-stream\r\n"
                    + "Transfer-Encoding: chunked\r\n\r\n").getBytes());
                out.flush();
                String first = BODY.substring(0, 20);
                String rest = BODY.substring(20);
                out.write((Integer.toHexString(first.length()) + "\r\n" + first + "\r\n").getBytes());
                out.flush();
                if (fault == Fault.DISCONNECT_MID_BODY) return;
                if (fault == Fault.STALL_MID_BODY) Thread.sleep(5_000);
                out.write((Integer.toHexString(rest.length()) + "\r\n" + rest + "\r\n0\r\n\r\n").getBytes());
                out.flush();
            } catch (IOException | InterruptedException ignored) {
            }
        }

        @Override
        public void close() throws IOException { socket.close(); }
    }

    private static TokenBucketRateLimiter limiter() {
        var limiter = new TokenBucketRateLimiter();
        limiter.registerTenant("t1", CAPACITY, 0);
        return limiter;
    }

    private static SlopwallGateway gateway(MockSseServer primary, MockSseServer fallback,
                                           TokenBucketRateLimiter limiter) {
        var router = new FallbackRouter(new RouterConfig(
            new OpenAiProvider(primary.baseUrl(), "k"),
            new OpenAiProvider(fallback.baseUrl(), "k"),
            Duration.ofMillis(800),
            new com.slopwall.breaker.SlidingWindowCircuitBreaker(),
            new com.slopwall.breaker.SlidingWindowCircuitBreaker()));
        return SlopwallGateway.builder(router, limiter).build();
    }

    private static void assertCharged(TokenBucketRateLimiter limiter, long expected) {
        assertTrue(limiter.tryConsume("t1", CAPACITY - expected), "tenant charged more than " + expected);
        assertFalse(limiter.tryConsume("t1", 1), "tenant charged less than " + expected);
    }

    private void assertFailoverServesOnce(Fault primaryFault) throws IOException {
        var limiter = limiter();
        try (var primary = new MockSseServer(primaryFault);
             var fallback = new MockSseServer(Fault.NONE);
             var gw = gateway(primary, fallback, limiter)) {
            long start = System.currentTimeMillis();
            var resp = gw.chat(AiRequest.of("t1", "gpt-4o", "ping"));
            long elapsed = System.currentTimeMillis() - start;

            assertEquals("ok", resp.content());
            assertEquals("openai", resp.provider());
            assertEquals(1, primary.hits.get());
            assertEquals(1, fallback.hits.get());
            assertTrue(elapsed < 2_000, "failover took " + elapsed + "ms");
            assertCharged(limiter, 10);
        }
    }

    @Test
    void primary429_failsOverOnceAndChargesActualTokensOnce() throws IOException {
        assertFailoverServesOnce(Fault.HTTP_429);
    }

    @Test
    void primarySlowHeaders_failsOverOnceAndChargesActualTokensOnce() throws IOException {
        assertFailoverServesOnce(Fault.SLOW_HEADERS);
    }

    @Test
    void primaryStallsMidStream_failsOverOnceAndChargesActualTokensOnce() throws IOException {
        assertFailoverServesOnce(Fault.STALL_MID_BODY);
    }

    @Test
    void primaryDisconnectsMidStream_isNotReplayedOnFallbackAndKeepsEstimate() throws IOException {
        var limiter = limiter();
        try (var primary = new MockSseServer(Fault.DISCONNECT_MID_BODY);
             var fallback = new MockSseServer(Fault.NONE);
             var gw = gateway(primary, fallback, limiter)) {
            var e = assertThrows(ProviderException.class, () -> gw.chat(AiRequest.of("t1", "gpt-4o", "ping")));
            assertEquals(0, e.httpStatus());
            assertEquals(1, primary.hits.get());
            assertEquals(0, fallback.hits.get());
            assertCharged(limiter, 1025);
        }
    }

    @Test
    void bothProviders429_refundsEstimateSoRetryIsNotChargedTwice() throws IOException {
        var limiter = limiter();
        try (var primary = new MockSseServer(Fault.HTTP_429);
             var fallback = new MockSseServer(Fault.HTTP_429);
             var gw = gateway(primary, fallback, limiter)) {
            var e = assertThrows(ProviderException.class, () -> gw.chat(AiRequest.of("t1", "gpt-4o", "ping")));
            assertEquals(429, e.httpStatus());
            assertEquals(1, fallback.hits.get());
            assertCharged(limiter, 0);
        }
    }

    @Test
    void primaryTimeoutThenFallback429_keepsEstimateBecausePrimaryMayHaveBilled() throws IOException {
        var limiter = limiter();
        try (var primary = new MockSseServer(Fault.STALL_MID_BODY);
             var fallback = new MockSseServer(Fault.HTTP_429);
             var gw = gateway(primary, fallback, limiter)) {
            var e = assertThrows(ProviderException.class, () -> gw.chat(AiRequest.of("t1", "gpt-4o", "ping")));
            assertEquals(429, e.httpStatus());
            assertCharged(limiter, 1025);
        }
    }
}
