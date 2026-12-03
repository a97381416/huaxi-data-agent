package com.llmetor.dataagent.memory.adapter.pgnative;

import com.llmetor.dataagent.memory.config.MemoryProperties;
import lombok.extern.slf4j.Slf4j;
import org.springframework.jdbc.core.JdbcTemplate;

import javax.sql.DataSource;
import java.sql.Connection;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.Locale;

/**
 * 长期记忆幂等建表器（PostgreSQL 生产建 vector+pg_trgm 索引；H2 单测环境自动兼容建表）。
 */
@Slf4j
public class MemorySchemaInitializer {

    private final JdbcTemplate jdbc;
    private final MemoryProperties properties;
    private final boolean postgres;
    private volatile boolean pgvectorAvailable;
    private volatile boolean pgTrgmAvailable;

    public MemorySchemaInitializer(DataSource dataSource, MemoryProperties properties) {
        this.jdbc = new JdbcTemplate(dataSource);
        this.properties = properties;
        this.postgres = detectPostgres(dataSource);
    }

    public boolean isPostgres() {
        return postgres;
    }

    public boolean isPgvectorAvailable() {
        return pgvectorAvailable;
    }

    public boolean isPgTrgmAvailable() {
        return pgTrgmAvailable;
    }

    public void initSchema() {
        if (postgres) {
            tryExec("CREATE EXTENSION IF NOT EXISTS vector");
            tryExec("CREATE EXTENSION IF NOT EXISTS pg_trgm");
            this.pgvectorAvailable = hasPgExtension("vector");
            this.pgTrgmAvailable = hasPgExtension("pg_trgm");
        } else {
            this.pgvectorAvailable = false;
            this.pgTrgmAvailable = false;
        }

        jdbc.execute("""
                CREATE TABLE IF NOT EXISTS agentx_mem_setting (
                    scope_key   varchar(128) PRIMARY KEY,
                    tenant_id   varchar(64) NOT NULL DEFAULT '0',
                    user_id     varchar(64) NOT NULL DEFAULT '',
                    enabled     boolean NOT NULL DEFAULT true,
                    updated_by  varchar(64),
                    updated_at  timestamp NOT NULL DEFAULT CURRENT_TIMESTAMP
                )
                """);
        seedGlobalSetting();

        String embeddingCol = (postgres && pgvectorAvailable) ? "vector(1024)" : "text";
        jdbc.execute("""
                CREATE TABLE IF NOT EXISTS agentx_mem_atom (
                    id                varchar(64) PRIMARY KEY,
                    tenant_id         varchar(64) NOT NULL,
                    user_id           varchar(64) NOT NULL,
                    agent_scope       varchar(50) NOT NULL DEFAULT 'global',
                    atom_type         varchar(32) NOT NULL,
                    scene_name        varchar(100),
                    content           text NOT NULL,
                    background        text,
                    priority          int NOT NULL DEFAULT 50,
                    embedding         %s,
                    content_tokens    text,
                    source_conv_id    varchar(100),
                    source_session_id varchar(100),
                    status            varchar(20) NOT NULL DEFAULT 'active',
                    superseded_by     varchar(64),
                    version           int NOT NULL DEFAULT 1,
                    created_at        timestamp NOT NULL DEFAULT CURRENT_TIMESTAMP,
                    updated_at        timestamp NOT NULL DEFAULT CURRENT_TIMESTAMP
                )
                """.formatted(embeddingCol));
        if (postgres && pgvectorAvailable && !isAtomEmbeddingVectorColumn()) {
            // 若历史建表时曾退化为 text 列，运行期统一保持关闭 vector 强制转换以免 SQL 类型报错
            this.pgvectorAvailable = false;
        }
        tryExec("CREATE INDEX IF NOT EXISTS idx_mem_atom_scope ON agentx_mem_atom (tenant_id, user_id, status, agent_scope)");
        tryExec("CREATE INDEX IF NOT EXISTS idx_mem_atom_updated ON agentx_mem_atom (tenant_id, user_id, updated_at DESC)");
        if (postgres && pgvectorAvailable) {
            tryExec("CREATE INDEX IF NOT EXISTS idx_mem_atom_vec ON agentx_mem_atom USING hnsw (embedding vector_cosine_ops)");
        }
        if (postgres && pgTrgmAvailable) {
            tryExec("CREATE INDEX IF NOT EXISTS idx_mem_atom_trgm ON agentx_mem_atom USING gin (content_tokens gin_trgm_ops)");
        }

        jdbc.execute("""
                CREATE TABLE IF NOT EXISTS agentx_mem_scene (
                    id          varchar(64) PRIMARY KEY,
                    tenant_id   varchar(64) NOT NULL,
                    user_id     varchar(64) NOT NULL,
                    agent_scope varchar(50) NOT NULL DEFAULT 'global',
                    scene_name  varchar(100) NOT NULL,
                    summary     varchar(250) NOT NULL,
                    content_md  text NOT NULL,
                    heat        int NOT NULL DEFAULT 1,
                    version     int NOT NULL DEFAULT 1,
                    updated_at  timestamp NOT NULL DEFAULT CURRENT_TIMESTAMP,
                    CONSTRAINT uk_mem_scene UNIQUE (tenant_id, user_id, agent_scope, scene_name)
                )
                """);
        tryExec("CREATE INDEX IF NOT EXISTS idx_mem_scene_user ON agentx_mem_scene (tenant_id, user_id, heat DESC, updated_at DESC)");

        jdbc.execute("""
                CREATE TABLE IF NOT EXISTS agentx_mem_persona (
                    id                varchar(64) PRIMARY KEY,
                    tenant_id         varchar(64) NOT NULL,
                    user_id           varchar(64) NOT NULL,
                    content_md        text NOT NULL,
                    atom_count_at_gen int NOT NULL DEFAULT 0,
                    version           int NOT NULL DEFAULT 1,
                    updated_at        timestamp NOT NULL DEFAULT CURRENT_TIMESTAMP,
                    CONSTRAINT uk_mem_persona UNIQUE (tenant_id, user_id)
                )
                """);

        jdbc.execute("""
                CREATE TABLE IF NOT EXISTS agentx_mem_checkpoint (
                    conversation_id    varchar(100) PRIMARY KEY,
                    tenant_id          varchar(64) NOT NULL,
                    user_id            varchar(64) NOT NULL,
                    agent_scope        varchar(50) NOT NULL DEFAULT 'global',
                    last_extracted_seq int NOT NULL DEFAULT 0,
                    pending_turns      int NOT NULL DEFAULT 0,
                    extract_batches    int NOT NULL DEFAULT 0,
                    last_active_at     timestamp NOT NULL DEFAULT CURRENT_TIMESTAMP,
                    updated_at         timestamp NOT NULL DEFAULT CURRENT_TIMESTAMP
                )
                """);
        tryExec("CREATE INDEX IF NOT EXISTS idx_mem_ckpt_pending ON agentx_mem_checkpoint (pending_turns, last_active_at)");

        jdbc.execute("""
                CREATE TABLE IF NOT EXISTS agentx_mem_op_log (
                    id          bigint PRIMARY KEY,
                    tenant_id   varchar(64) NOT NULL,
                    user_id     varchar(64) NOT NULL,
                    layer       varchar(16) NOT NULL,
                    op          varchar(32) NOT NULL,
                    target_id   varchar(100),
                    before_json text,
                    after_json  text,
                    reason      text,
                    created_at  timestamp NOT NULL DEFAULT CURRENT_TIMESTAMP
                )
                """);
        tryExec("CREATE INDEX IF NOT EXISTS idx_mem_op_log_user ON agentx_mem_op_log (tenant_id, user_id, created_at DESC)");
        tryExec("CREATE INDEX IF NOT EXISTS idx_mem_op_log_time ON agentx_mem_op_log (created_at DESC)");

        log.info("[memory-pg] 长期记忆表结构就绪 (postgres={}, pgvector={}, pg_trgm={})",
                postgres, pgvectorAvailable, pgTrgmAvailable);
    }

    private boolean hasPgExtension(String extName) {
        try {
            Integer cnt = jdbc.queryForObject(
                    "SELECT COUNT(*) FROM pg_extension WHERE extname = ?", Integer.class, extName);
            return cnt != null && cnt > 0;
        } catch (Exception e) {
            log.warn("[memory-pg] 探测扩展 {} 失败，降级关闭: {}", extName, e.getMessage());
            return false;
        }
    }

    private boolean isAtomEmbeddingVectorColumn() {
        try {
            String udt = jdbc.queryForObject(
                    "SELECT udt_name FROM information_schema.columns "
                            + "WHERE table_schema = current_schema() AND table_name = 'agentx_mem_atom' AND column_name = 'embedding'",
                    String.class);
            return "vector".equalsIgnoreCase(udt);
        } catch (Exception e) {
            return true;
        }
    }

    private void seedGlobalSetting() {
        Integer cnt = jdbc.queryForObject(
                "SELECT COUNT(*) FROM agentx_mem_setting WHERE scope_key = 'global'", Integer.class);
        if (cnt != null && cnt == 0) {
            jdbc.update(
                    "INSERT INTO agentx_mem_setting (scope_key, tenant_id, user_id, enabled, updated_by, updated_at) "
                            + "VALUES ('global', '0', '', ?, 'system', ?)",
                    properties.isDefaultRuntimeEnabled(),
                    Timestamp.from(Instant.now()));
        }
    }

    private void tryExec(String sql) {
        try {
            jdbc.execute(sql);
        } catch (Exception e) {
            log.warn("[memory-pg] 执行 DDL 警告（忽略继续）: {} -> {}", sql, e.getMessage());
        }
    }

    private static boolean detectPostgres(DataSource ds) {
        try (Connection conn = ds.getConnection()) {
            String product = conn.getMetaData().getDatabaseProductName();
            return product != null && product.toLowerCase(Locale.ROOT).contains("postgres");
        } catch (Exception e) {
            return true;
        }
    }
}
