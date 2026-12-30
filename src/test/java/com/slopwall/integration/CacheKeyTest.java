package com.slopwall.integration;

import com.slopwall.SlopwallGateway;
import com.slopwall.cache.*;
import com.slopwall.client.*;
import com.slopwall.ratelimit.TokenBucketRateLimiter;
import com.slopwall.router.*;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.io.TempDir;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Proxy;
import java.nio.file.Path;
import java.sql.DriverManager;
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

    private final BlockingQueue<Optional<Throwable>> stores = new LinkedBlockingQueue<>();
    private SqliteSemanticCache sqlite;
    private SlopwallGateway gateway;

    @BeforeEach
    void setUp() throws Exception {
        open(":memory:");
    }

    @AfterEach
    void tearDown() throws Exception {
        gateway.close();
        sqlite.close();
    }

    private void open(String path) throws Exception {
        sqlite = new SqliteSemanticCache(path, SAME_VECTOR, 0.95f);
        var signalling = (SemanticCache) Proxy.newProxyInstance(getClass().getClassLoader(),
            new Class<?>[] {SemanticCache.class}, (proxy, method, args) -> {
                Throwable failure = null;
                try {
                    return method.invoke(sqlite, args);
                } catch (InvocationTargetException e) {
                    failure = e.getCause();
                    throw failure;
                } finally {
                    if (method.getName().equals("store")) stores.add(Optional.ofNullable(failure));
                }
            });
        gateway = SlopwallGateway
            .builder(new FallbackRouter(RouterConfig.of(ECHO, ECHO)), new TokenBucketRateLimiter())
            .semanticCache(signalling)
            .build();
    }

    private AiResponse chat(String model, int maxTokens, String prompt) throws Exception {
        var resp = gateway.chat(new AiRequest("t1", model, prompt, maxTokens, Duration.ofSeconds(5)));
        if (!resp.cacheHit()) {
            var failure = stores.poll(10, TimeUnit.SECONDS);
            assertNotNull(failure, "answer was never cached");
            if (failure.isPresent()) throw new AssertionError("store failed", failure.get());
        }
        return resp;
    }

    @Test
    void sameModelAndLimit_similarPromptHits() throws Exception {
        chat("small", 100, "hello");
        var near = chat("small", 100, "hello again");
        assertTrue(near.cacheHit());
        assertEquals("t1/small/100", near.content());
    }

    @Test
    void differentModel_misses() throws Exception {
        chat("small", 100, "hello");
        assertEquals("t1/large/100", chat("large", 100, "hello").content());
        var first = chat("small", 100, "hello");
        assertTrue(first.cacheHit());
        assertEquals("t1/small/100", first.content());
    }

    @Test
    void differentMaxTokens_misses() throws Exception {
        chat("small", 5, "hello");
        assertEquals("t1/small/100", chat("small", 100, "hello").content());
        var first = chat("small", 5, "hello");
        assertTrue(first.cacheHit());
        assertEquals("t1/small/5", first.content());
    }

    @Test
    void nullModel_isCached() throws Exception {
        chat(null, 100, "hello");
        assertTrue(chat(null, 100, "hello").cacheHit());
    }

    @Test
    @SuppressWarnings("deprecation")
    void answerStoredWithoutRequest_isNotSeenByGateway() throws Exception {
        sqlite.store("t1", "hello", "no model");
        assertEquals("t1/small/100", chat("small", 100, "hello").content());
        assertEquals("t1/null/0", chat(null, 0, "hello").content());
        assertEquals("t1/null/-1", chat(null, -1, "hello").content());
        assertEquals(Optional.of("no model"), sqlite.lookup("t1", "hello"));
    }

    @Test
    @SuppressWarnings("deprecation")
    void olderDatabase_keepsItsRowsAndSeparatesModels(@TempDir Path dir) throws Exception {
        String path = dir.resolve("cache.db").toString();
        String hash = "2cf24dba5fb0a30e26e83b2ac5b9e29e1b161e5c1fa7425e73043362938b9824";
        try (var conn = DriverManager.getConnection("jdbc:sqlite:" + path); var st = conn.createStatement()) {
            st.execute("""
                CREATE TABLE semantic_cache (
                    id INTEGER PRIMARY KEY AUTOINCREMENT, tenant TEXT NOT NULL, prompt_hash TEXT NOT NULL,
                    prompt_text TEXT NOT NULL, embedding BLOB NOT NULL, response TEXT NOT NULL,
                    created_at INTEGER NOT NULL)""");
            st.execute("CREATE UNIQUE INDEX idx_tenant_hash ON semantic_cache(tenant, prompt_hash)");
            st.execute("INSERT INTO semantic_cache VALUES(1, 't1', '" + hash + "', 'hello', x'3f80000000000000', 'old', 0)");
        }
        tearDown();
        open(path);
        assertEquals("t1/small/100", chat("small", 100, "hello").content());
        assertEquals("t1/large/100", chat("large", 100, "hello").content());
        assertEquals("t1/null/0", chat(null, 0, "hello").content());
        assertEquals("t1/null/-1", chat(null, -1, "hello").content());
        assertEquals(Optional.of("old"), sqlite.lookup("t1", "hello"));

        try (var conn = DriverManager.getConnection("jdbc:sqlite:" + path); var st = conn.createStatement()) {
            assertEquals(5, st.executeUpdate("DELETE FROM semantic_cache WHERE tenant = 't1'"));
        }
    }
}
