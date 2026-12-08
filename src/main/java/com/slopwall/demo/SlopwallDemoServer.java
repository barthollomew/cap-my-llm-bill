package com.slopwall.demo;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.slopwall.SlopwallGateway;
import com.slopwall.breaker.SlidingWindowCircuitBreaker;
import com.slopwall.cache.EmbeddingEngine;
import com.slopwall.cache.SqliteSemanticCache;
import com.slopwall.client.AiProvider;
import com.slopwall.client.AiRequest;
import com.slopwall.client.AiResponse;
import com.slopwall.client.ProviderException;
import com.slopwall.ratelimit.TokenBucketRateLimiter;
import com.slopwall.router.FallbackRouter;
import com.slopwall.router.RouterConfig;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;

import java.io.IOException;
import java.io.InputStream;
import java.net.InetSocketAddress;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.SQLException;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

public final class SlopwallDemoServer implements AutoCloseable {

    static final String DEFAULT_TENANT = "demo-tenant";
    static final int DEFAULT_BUDGET = 250;

    private static final ObjectMapper JSON = new ObjectMapper();

    private final HttpServer server;
    private final byte[] indexHtml;
    private final long simulatedLatencyMs;
    private volatile Session session;

    public SlopwallDemoServer(int port) throws IOException {
        this(port, 25L);
    }

    public SlopwallDemoServer(int port, long simulatedLatencyMs) throws IOException {
        this.simulatedLatencyMs = simulatedLatencyMs;
        this.indexHtml = loadIndexHtml();
        this.session = createSession(DEFAULT_BUDGET);
        this.server = HttpServer.create(new InetSocketAddress("0.0.0.0", port), 0);
        this.server.setExecutor(Executors.newVirtualThreadPerTaskExecutor());
        this.server.createContext("/", this::handleIndex);
        this.server.createContext("/health", this::handleHealth);
        this.server.createContext("/api/state", this::handleState);
        this.server.createContext("/api/chat", this::handleChat);
        this.server.createContext("/api/fault", this::handleFault);
        this.server.createContext("/api/reset", this::handleReset);
    }

    public void start() {
        server.start();
    }

    public int port() {
        return server.getAddress().getPort();
    }

    @Override
    public void close() {
        server.stop(0);
        closeSession(session);
    }

    public static void main(String[] args) throws Exception {
        String envPort = System.getenv("PORT");
        int port = (envPort == null || envPort.isBlank()) ? 8080 : Integer.parseInt(envPort.trim());
        var demo = new SlopwallDemoServer(port);
        Runtime.getRuntime().addShutdownHook(new Thread(demo::close));
        demo.start();
        System.out.println("Slopwall demo server listening on http://0.0.0.0:" + demo.port());
    }

    private void handleIndex(HttpExchange ex) throws IOException {
        if (!"GET".equalsIgnoreCase(ex.getRequestMethod()) || !"/".equals(ex.getRequestURI().getPath())) {
            sendJson(ex, 404, Map.of("error", "not found"));
            return;
        }
        ex.getResponseHeaders().set("Content-Type", "text/html; charset=utf-8");
        ex.sendResponseHeaders(200, indexHtml.length);
        try (var out = ex.getResponseBody()) {
            out.write(indexHtml);
        }
    }

    private void handleHealth(HttpExchange ex) throws IOException {
        if (!"GET".equalsIgnoreCase(ex.getRequestMethod())) {
            sendJson(ex, 405, Map.of("error", "method not allowed"));
            return;
        }
        sendJson(ex, 200, Map.of("status", "ok"));
    }

    private void handleState(HttpExchange ex) throws IOException {
        if (!"GET".equalsIgnoreCase(ex.getRequestMethod())) {
            sendJson(ex, 405, Map.of("error", "method not allowed"));
            return;
        }
        sendJson(ex, 200, stateSnapshot(session));
    }

    private void handleChat(HttpExchange ex) throws IOException {
        if (!"POST".equalsIgnoreCase(ex.getRequestMethod())) {
            sendJson(ex, 405, Map.of("error", "method not allowed"));
            return;
        }
        JsonNode body = readJson(ex);
        if (body == null) {
            sendJson(ex, 400, Map.of("error", "invalid json"));
            return;
        }
        String prompt = body.path("prompt").asText("").trim();
        if (prompt.isEmpty()) {
            sendJson(ex, 400, Map.of("error", "prompt is required"));
            return;
        }
        String tenantId = body.path("tenantId").asText(DEFAULT_TENANT).trim();
        if (tenantId.isEmpty()) {
            tenantId = DEFAULT_TENANT;
        }

        Session s = this.session;
        s.totalRequests.incrementAndGet();
        long start = System.nanoTime();
        try {
            AiResponse resp = s.gateway.chat(AiRequest.of(tenantId, "gpt-4o", prompt));
            long latencyMs = (System.nanoTime() - start) / 1_000_000;
            if (resp.cacheHit()) {
                s.cacheHits.incrementAndGet();
            } else {
                if (DEFAULT_TENANT.equals(tenantId)) {
                    s.tokensSpent.addAndGet(resp.promptTokens() + resp.completionTokens());
                }
                if (s.fallback.name().equals(resp.provider())) {
                    s.failovers.incrementAndGet();
                }
            }
            var payload = new LinkedHashMap<String, Object>();
            payload.put("content", resp.content());
            payload.put("provider", resp.provider());
            payload.put("cacheHit", resp.cacheHit());
            payload.put("promptTokens", resp.promptTokens());
            payload.put("completionTokens", resp.completionTokens());
            payload.put("latencyMs", latencyMs);
            payload.put("state", stateSnapshot(s));
            sendJson(ex, 200, payload);
        } catch (ProviderException e) {
            if ("gateway".equals(e.provider()) && e.httpStatus() == 429) {
                s.budgetRejections.incrementAndGet();
            }
            int status = e.httpStatus() > 0 ? e.httpStatus() : 502;
            var payload = new LinkedHashMap<String, Object>();
            payload.put("error", e.getMessage());
            payload.put("provider", e.provider());
            payload.put("status", status);
            payload.put("state", stateSnapshot(s));
            sendJson(ex, status, payload);
        }
    }

    private void handleFault(HttpExchange ex) throws IOException {
        if (!"POST".equalsIgnoreCase(ex.getRequestMethod())) {
            sendJson(ex, 405, Map.of("error", "method not allowed"));
            return;
        }
        JsonNode body = readJson(ex);
        if (body == null || !body.has("status") || !body.get("status").canConvertToInt()) {
            sendJson(ex, 400, Map.of("error", "status must be 0, 429, or 503"));
            return;
        }
        int status = body.get("status").asInt();
        if (status != 0 && status != 429 && status != 503) {
            sendJson(ex, 400, Map.of("error", "status must be 0, 429, or 503"));
            return;
        }
        Session s = this.session;
        s.primary.setForcedStatus(status);
        sendJson(ex, 200, stateSnapshot(s));
    }

    private synchronized void handleReset(HttpExchange ex) throws IOException {
        if (!"POST".equalsIgnoreCase(ex.getRequestMethod())) {
            sendJson(ex, 405, Map.of("error", "method not allowed"));
            return;
        }
        int budget = DEFAULT_BUDGET;
        JsonNode body = readJson(ex);
        if (body != null && body.has("budget") && body.get("budget").canConvertToInt()) {
            budget = Math.max(20, body.get("budget").asInt());
        }
        Session previous = this.session;
        this.session = createSession(budget);
        closeSession(previous);
        sendJson(ex, 200, stateSnapshot(this.session));
    }

    private Map<String, Object> stateSnapshot(Session s) {
        long spent = s.tokensSpent.get();
        long remaining = Math.max(0, s.budgetLimit - spent);
        var map = new LinkedHashMap<String, Object>();
        map.put("tenantId", DEFAULT_TENANT);
        map.put("primaryProvider", s.primary.name());
        map.put("fallbackProvider", s.fallback.name());
        map.put("primaryFault", s.primary.forcedStatus());
        map.put("primaryBreaker", s.primaryBreaker.state().name());
        map.put("fallbackBreaker", s.fallbackBreaker.state().name());
        map.put("budgetLimit", s.budgetLimit);
        map.put("tokensSpent", spent);
        map.put("tokensRemaining", remaining);
        map.put("totalRequests", s.totalRequests.get());
        map.put("cacheHits", s.cacheHits.get());
        map.put("failovers", s.failovers.get());
        map.put("budgetRejections", s.budgetRejections.get());
        return map;
    }

    private Session createSession(int budgetLimit) throws IOException {
        Path dbDir = Files.createTempDirectory("slopwall-demo-");
        Path dbFile = dbDir.resolve("cache.db");
        var primary = new SimulatedProvider("openai-primary", simulatedLatencyMs);
        var fallback = new SimulatedProvider("anthropic-fallback", simulatedLatencyMs);
        var primaryBreaker = new SlidingWindowCircuitBreaker(6, 3, 0.34, 8_000);
        var fallbackBreaker = new SlidingWindowCircuitBreaker(6, 3, 0.34, 8_000);
        var router = new FallbackRouter(new RouterConfig(
            primary, fallback, Duration.ofSeconds(2), primaryBreaker, fallbackBreaker));
        var limiter = new TokenBucketRateLimiter();
        limiter.registerTenant(DEFAULT_TENANT, budgetLimit, 0);
        try {
            var cache = new SqliteSemanticCache(dbFile.toString(), new HashEmbeddingEngine(), 0.92f);
            var gateway = SlopwallGateway.builder(router, limiter).semanticCache(cache).build();
            return new Session(gateway, primary, fallback, primaryBreaker, fallbackBreaker, dbDir, budgetLimit);
        } catch (SQLException e) {
            deleteDirQuietly(dbDir);
            throw new IOException("failed to initialize sqlite semantic cache", e);
        }
    }

    private static void closeSession(Session s) {
        if (s == null) return;
        s.gateway.close();
        deleteDirQuietly(s.dbDir);
    }

    private static void deleteDirQuietly(Path dir) {
        if (dir == null || !Files.exists(dir)) return;
        try (var stream = Files.list(dir)) {
            stream.forEach(p -> {
                try { Files.deleteIfExists(p); } catch (IOException ignored) {}
            });
            Files.deleteIfExists(dir);
        } catch (IOException ignored) {}
    }

    private static byte[] loadIndexHtml() throws IOException {
        try (InputStream in = SlopwallDemoServer.class.getResourceAsStream("/demo/index.html")) {
            if (in == null) {
                throw new IOException("missing /demo/index.html resource");
            }
            return in.readAllBytes();
        }
    }

    private static JsonNode readJson(HttpExchange ex) throws IOException {
        byte[] bytes = ex.getRequestBody().readAllBytes();
        if (bytes.length == 0) return null;
        try {
            return JSON.readTree(bytes);
        } catch (IOException e) {
            return null;
        }
    }

    private static void sendJson(HttpExchange ex, int status, Object body) throws IOException {
        byte[] data = JSON.writeValueAsBytes(body);
        ex.getResponseHeaders().set("Content-Type", "application/json; charset=utf-8");
        ex.sendResponseHeaders(status, data.length);
        try (var out = ex.getResponseBody()) {
            out.write(data);
        }
    }

    private static final class Session {
        final SlopwallGateway gateway;
        final SimulatedProvider primary;
        final SimulatedProvider fallback;
        final SlidingWindowCircuitBreaker primaryBreaker;
        final SlidingWindowCircuitBreaker fallbackBreaker;
        final Path dbDir;
        final int budgetLimit;
        final AtomicLong tokensSpent = new AtomicLong();
        final AtomicInteger totalRequests = new AtomicInteger();
        final AtomicInteger cacheHits = new AtomicInteger();
        final AtomicInteger failovers = new AtomicInteger();
        final AtomicInteger budgetRejections = new AtomicInteger();

        Session(SlopwallGateway gateway,
                SimulatedProvider primary,
                SimulatedProvider fallback,
                SlidingWindowCircuitBreaker primaryBreaker,
                SlidingWindowCircuitBreaker fallbackBreaker,
                Path dbDir,
                int budgetLimit) {
            this.gateway = gateway;
            this.primary = primary;
            this.fallback = fallback;
            this.primaryBreaker = primaryBreaker;
            this.fallbackBreaker = fallbackBreaker;
            this.dbDir = dbDir;
            this.budgetLimit = budgetLimit;
        }
    }

    static final class SimulatedProvider implements AiProvider {
        private final String name;
        private final long latencyMs;
        private final AtomicInteger forcedStatus = new AtomicInteger(0);

        SimulatedProvider(String name, long latencyMs) {
            this.name = name;
            this.latencyMs = latencyMs;
        }

        void setForcedStatus(int status) {
            forcedStatus.set(status);
        }

        int forcedStatus() {
            return forcedStatus.get();
        }

        @Override
        public AiResponse call(AiRequest request) throws ProviderException {
            if (latencyMs > 0) {
                try {
                    Thread.sleep(latencyMs);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    throw new ProviderException(name, 0, "interrupted");
                }
            }
            int status = forcedStatus.get();
            if (status != 0) {
                throw new ProviderException(name, status, "simulated upstream HTTP " + status);
            }
            int promptTokens = Math.max(12, request.prompt().length() / 4);
            int completionTokens = 48;
            String reply = "[" + name + "] Processed prompt: \"" + request.prompt() + "\"";
            return new AiResponse(reply, promptTokens, completionTokens, name, false);
        }

        @Override
        public int estimateTokens(AiRequest request) {
            return Math.max(12, request.prompt().length() / 4) + 50;
        }

        @Override
        public String name() {
            return name;
        }
    }

    static final class HashEmbeddingEngine implements EmbeddingEngine {
        private static final int DIM = 64;

        @Override
        public float[] embed(String text) {
            float[] vec = new float[DIM];
            String normalized = text.toLowerCase(Locale.ROOT).replaceAll("[^a-z0-9 ]", " ");
            for (String token : normalized.split("\\s+")) {
                if (token.isEmpty()) continue;
                int idx = Math.floorMod(token.hashCode(), DIM);
                vec[idx] += 1.0f;
            }
            float norm = 0f;
            for (float v : vec) norm += v * v;
            if (norm > 0f) {
                float inv = (float) (1.0 / Math.sqrt(norm));
                for (int i = 0; i < DIM; i++) vec[i] *= inv;
            }
            return vec;
        }

        @Override
        public int dimensions() {
            return DIM;
        }

        @Override
        public void close() {}
    }
}
