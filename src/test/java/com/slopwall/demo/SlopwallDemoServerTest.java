package com.slopwall.demo;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;

import static org.junit.jupiter.api.Assertions.*;

class SlopwallDemoServerTest {

    private static final ObjectMapper JSON = new ObjectMapper();

    private SlopwallDemoServer server;
    private HttpClient client;
    private String baseUrl;

    @BeforeEach
    void setUp() throws Exception {
        server = new SlopwallDemoServer(0, 0L);
        server.start();
        client = HttpClient.newHttpClient();
        baseUrl = "http://127.0.0.1:" + server.port();
    }

    @AfterEach
    void tearDown() {
        server.close();
    }

    @Test
    void servesDashboardAndHealth() throws Exception {
        var ui = get("/");
        assertEquals(200, ui.statusCode());
        assertTrue(ui.headers().firstValue("Content-Type").orElse("").contains("text/html"));
        assertTrue(ui.body().contains("cap-my-llm-bill"));

        var health = get("/health");
        assertEquals(200, health.statusCode());
        assertEquals("ok", JSON.readTree(health.body()).get("status").asText());
    }

    @Test
    void failsOverToFallbackOnPrimary429And503() throws Exception {
        assertEquals(200, post("/api/fault", "{\"status\":429}").statusCode());
        var res429 = post("/api/chat", "{\"prompt\":\"failover test 429\"}");
        assertEquals(200, res429.statusCode());
        JsonNode body429 = JSON.readTree(res429.body());
        assertEquals("anthropic-fallback", body429.get("provider").asText());
        assertFalse(body429.get("cacheHit").asBoolean());
        assertEquals(1, body429.path("state").get("failovers").asInt());

        assertEquals(200, post("/api/fault", "{\"status\":503}").statusCode());
        var res503 = post("/api/chat", "{\"prompt\":\"failover test 503\"}");
        assertEquals(200, res503.statusCode());
        JsonNode body503 = JSON.readTree(res503.body());
        assertEquals("anthropic-fallback", body503.get("provider").asText());
        assertEquals(2, body503.path("state").get("failovers").asInt());
    }

    @Test
    void returnsSqliteCacheHitForRepeatedPrompt() throws Exception {
        String payload = "{\"prompt\":\"Explain sqlite wal mode\"}";
        var first = post("/api/chat", payload);
        assertEquals(200, first.statusCode());
        JsonNode firstBody = JSON.readTree(first.body());
        assertEquals("openai-primary", firstBody.get("provider").asText());
        assertFalse(firstBody.get("cacheHit").asBoolean());

        JsonNode secondBody = null;
        for (int i = 0; i < 20; i++) {
            Thread.sleep(25);
            var res = post("/api/chat", payload);
            assertEquals(200, res.statusCode());
            secondBody = JSON.readTree(res.body());
            if (secondBody.get("cacheHit").asBoolean()) break;
        }
        assertNotNull(secondBody);
        assertTrue(secondBody.get("cacheHit").asBoolean());
        assertEquals("cache", secondBody.get("provider").asText());
        assertEquals(0, secondBody.get("promptTokens").asInt());
        assertEquals(0, secondBody.get("completionTokens").asInt());
    }

    @Test
    void enforcesHardTokenBudgetAndResetsCleanly() throws Exception {
        assertEquals(200, post("/api/reset", "{\"budget\":90}").statusCode());

        var first = post("/api/chat", "{\"prompt\":\"alpha budget probe\"}");
        assertEquals(200, first.statusCode());

        var blocked = post("/api/chat", "{\"prompt\":\"beta budget probe\"}");
        assertEquals(429, blocked.statusCode());
        JsonNode blockedBody = JSON.readTree(blocked.body());
        assertEquals("gateway", blockedBody.get("provider").asText());
        assertEquals(1, blockedBody.path("state").get("budgetRejections").asInt());

        var reset = post("/api/reset", "{\"budget\":250}");
        assertEquals(200, reset.statusCode());
        assertEquals(250, JSON.readTree(reset.body()).get("tokensRemaining").asInt());
    }

    private HttpResponse<String> get(String path) throws Exception {
        var req = HttpRequest.newBuilder(URI.create(baseUrl + path)).GET().build();
        return client.send(req, HttpResponse.BodyHandlers.ofString());
    }

    private HttpResponse<String> post(String path, String json) throws Exception {
        var req = HttpRequest.newBuilder(URI.create(baseUrl + path))
            .header("Content-Type", "application/json")
            .POST(HttpRequest.BodyPublishers.ofString(json))
            .build();
        return client.send(req, HttpResponse.BodyHandlers.ofString());
    }
}
