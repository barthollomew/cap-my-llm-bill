package com.slopwall.cache;

import com.slopwall.client.AiRequest;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.security.MessageDigest;
import java.sql.*;
import java.util.Optional;

public final class SqliteSemanticCache implements SemanticCache, AutoCloseable {

    private final Connection conn;
    private final EmbeddingEngine engine;
    private final float threshold;

    public SqliteSemanticCache(String jdbcPath, EmbeddingEngine engine, float threshold)
            throws SQLException {
        this.engine = engine;
        this.threshold = threshold;
        conn = DriverManager.getConnection("jdbc:sqlite:" + jdbcPath);
        try (var st = conn.createStatement()) {
            st.execute("PRAGMA journal_mode=WAL");
            st.execute("PRAGMA synchronous=NORMAL");
            st.execute("""
                CREATE TABLE IF NOT EXISTS semantic_cache (
                    id           INTEGER PRIMARY KEY AUTOINCREMENT,
                    tenant       TEXT    NOT NULL,
                    prompt_hash  TEXT    NOT NULL,
                    prompt_text  TEXT    NOT NULL,
                    embedding    BLOB    NOT NULL,
                    response     TEXT    NOT NULL,
                    created_at   INTEGER NOT NULL,
                    model        TEXT    NOT NULL DEFAULT '',
                    max_tokens   INTEGER NOT NULL DEFAULT 0
                )""");
            if (!hasModelColumn(st)) addScopeColumns(st);
            st.execute("CREATE UNIQUE INDEX IF NOT EXISTS idx_scope_hash ON semantic_cache(tenant, model, max_tokens, prompt_hash)");
            st.execute("DROP INDEX IF EXISTS idx_tenant_hash");
            st.execute("CREATE INDEX IF NOT EXISTS idx_tenant ON semantic_cache(tenant)");
        } catch (Throwable t) {
            try (conn) { throw t; }
        }
    }

    private static boolean hasModelColumn(Statement st) throws SQLException {
        try (var rs = st.executeQuery("SELECT 1 FROM pragma_table_info('semantic_cache') WHERE name='model'")) {
            return rs.next();
        }
    }

    private static void addScopeColumns(Statement st) throws SQLException {
        st.execute("BEGIN IMMEDIATE");
        // Another process may have added them while this one waited for the write lock
        if (!hasModelColumn(st)) {
            st.execute("ALTER TABLE semantic_cache ADD COLUMN model TEXT NOT NULL DEFAULT ''");
            st.execute("ALTER TABLE semantic_cache ADD COLUMN max_tokens INTEGER NOT NULL DEFAULT 0");
        }
        st.execute("COMMIT");
    }

    @Override
    public Optional<String> lookup(AiRequest request) {
        String hash = sha256(request.prompt());
        try (var ps = conn.prepareStatement(
                "SELECT response FROM semantic_cache WHERE tenant=? AND model=? AND max_tokens=? AND prompt_hash=?")) {
            bindScope(ps, request);
            ps.setString(4, hash);
            var rs = ps.executeQuery();
            if (rs.next()) return Optional.of(rs.getString(1));
        } catch (SQLException e) {
            throw new RuntimeException(e);
        }

        float[] queryVec = engine.embed(request.prompt());
        try (var ps = conn.prepareStatement(
                "SELECT embedding, response FROM semantic_cache WHERE tenant=? AND model=? AND max_tokens=? ORDER BY created_at DESC LIMIT 1000")) {
            bindScope(ps, request);
            var rs = ps.executeQuery();
            float bestSim = -1f;
            String bestResp = null;
            while (rs.next()) {
                float[] storedVec = bytesToFloats(rs.getBytes(1));
                float sim = CosineDistance.similarity(queryVec, storedVec);
                if (sim > bestSim) { bestSim = sim; bestResp = rs.getString(2); }
            }
            if (bestSim >= threshold) return Optional.of(bestResp);
        } catch (SQLException e) {
            throw new RuntimeException(e);
        }
        return Optional.empty();
    }

    @Override
    public synchronized void store(AiRequest request, String response) {
        String hash = sha256(request.prompt());
        float[] vec = engine.embed(request.prompt());
        byte[] blob = floatsToBytes(vec);
        try (var ps = conn.prepareStatement(
                "INSERT OR REPLACE INTO semantic_cache(tenant,model,max_tokens,prompt_hash,prompt_text,embedding,response,created_at) VALUES(?,?,?,?,?,?,?,?)")) {
            bindScope(ps, request);
            ps.setString(4, hash);
            ps.setString(5, request.prompt());
            ps.setBytes(6, blob);
            ps.setString(7, response);
            ps.setLong(8, System.currentTimeMillis() / 1000);
            ps.executeUpdate();
        } catch (SQLException e) {
            throw new RuntimeException(e);
        }
    }

    @Override
    public void close() throws Exception {
        conn.close();
    }

    private static void bindScope(PreparedStatement ps, AiRequest request) throws SQLException {
        ps.setString(1, request.tenantId());
        ps.setString(2, request.model() == null ? "" : request.model());
        ps.setInt(3, request.maxTokens());
    }

    private static byte[] floatsToBytes(float[] v) {
        var bb = ByteBuffer.allocate(4 * v.length).order(ByteOrder.BIG_ENDIAN);
        for (float f : v) bb.putFloat(f);
        return bb.array();
    }

    private static float[] bytesToFloats(byte[] b) {
        var bb = ByteBuffer.wrap(b).order(ByteOrder.BIG_ENDIAN);
        float[] v = new float[b.length / 4];
        for (int i = 0; i < v.length; i++) v[i] = bb.getFloat();
        return v;
    }

    private static String sha256(String text) {
        try {
            var md = MessageDigest.getInstance("SHA-256");
            var hash = md.digest(text.getBytes(java.nio.charset.StandardCharsets.UTF_8));
            var sb = new StringBuilder(64);
            for (byte b : hash) sb.append(String.format("%02x", b));
            return sb.toString();
        } catch (java.security.NoSuchAlgorithmException e) {
            throw new RuntimeException(e);
        }
    }
}
