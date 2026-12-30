package com.slopwall.integration;

import com.slopwall.SlopwallGateway;
import com.slopwall.cache.*;
import com.slopwall.client.*;
import com.slopwall.ratelimit.TokenBucketRateLimiter;
import com.slopwall.router.*;
import org.junit.jupiter.api.*;
import java.time.Duration;
import java.util.Optional;
import java.util.concurrent.*;
import static org.junit.jupiter.api.Assertions.*;

class CacheKeyTest {

    private static final EmbeddingEngine SAME_VECTOR = new EmbeddingEngine() {
        public float[] embed(String text) { return new float[] {1f, 0f}; }
        public int dimensions() { return 2; }
        public void close() {}
    };

    private static final AiProvider ECHO = new AiProvider() {
        public AiResponse call(AiRequest req) {
            return new AiResponse(req.tenantId() + "/" + req.model() + "/" + req.maxTokens(), 1, 1, "echo", false);
        }
        public int estimateTokens(AiRequest req) { return 2; }
        public String name() { return "echo"; }
    };

    private final Semaphore stored = new Semaphore(0);
    private SqliteSemanticCache sqlite;
    private SlopwallGateway gateway;

    @BeforeEach
    void setUp() throws Exception {
        sqlite = new SqliteSemanticCache(":memory:", SAME_VECTOR, 0.95f);
        var signalling = new SemanticCache() {
            public Optional<String> lookup(String tenantId, String prompt) { return sqlite.lookup(tenantId, prompt); }
            public void store(String tenantId, String prompt, String response) {
                sqlite.store(tenantId, prompt, response);
                stored.release();
            }
        };
        gateway = SlopwallGateway
            .builder(new FallbackRouter(RouterConfig.of(ECHO, ECHO)), new TokenBucketRateLimiter())
            .semanticCache(signalling)
            .build();
    }

    @AfterEach
    void tearDown() throws Exception {
        gateway.close();
        sqlite.close();
    }

    private AiResponse chat(String tenant, String model, int maxTokens, String prompt) throws InterruptedException {
        var resp = gateway.chat(new AiRequest(tenant, model, prompt, maxTokens, Duration.ofSeconds(5)));
        if (!resp.cacheHit()) assertTrue(stored.tryAcquire(10, TimeUnit.SECONDS), "answer was never cached");
        return resp;
    }

    @Test
    void sameTenantModelAndLimit_hits() throws Exception {
        chat("t1", "small", 100, "hello");
        assertTrue(chat("t1", "small", 100, "hello").cacheHit());
        var near = chat("t1", "small", 100, "hello again");
        assertTrue(near.cacheHit());
        assertEquals("t1/small/100", near.content());
    }

    @Test
    void differentModel_misses() throws Exception {
        chat("t1", "small", 100, "hello");
        assertEquals("t1/large/100", chat("t1", "large", 100, "hello").content());
    }

    @Test
    void differentMaxTokens_misses() throws Exception {
        chat("t1", "small", 5, "hello");
        assertEquals("t1/small/100", chat("t1", "small", 100, "hello").content());
    }

    @Test
    void separatorInsideTenantOrModel_doesNotMixTenants() throws Exception {
        chat("a:100:b", "c", 100, "hello");
        assertEquals("a/b:100:c/100", chat("a", "b:100:c", 100, "hello").content());
    }
}
