-- =====================================================================
-- huaxi-data-agent 长期记忆模块建表脚本（pg-native，L1/L2/L3 + 游标 + 审计 + 热开关）
-- 在主库 zrkj-huaxi (schema=public) 幂等执行；
-- 表名统一 agentx_mem_* 前缀，天然命中 mschema.exclude-tables: agentx_*
-- =====================================================================

-- 0. 启用向量检索与中文三元组分词索引扩展
CREATE EXTENSION IF NOT EXISTS vector;
CREATE EXTENSION IF NOT EXISTS pg_trgm;

-- 1. 长期记忆热开关配置表（全局总开关 + 用户级开关，支持运行时热启停）
CREATE TABLE IF NOT EXISTS agentx_mem_setting (
    scope_key         varchar(128) PRIMARY KEY,
    tenant_id         varchar(64) NOT NULL DEFAULT '0',
    user_id           varchar(64) NOT NULL DEFAULT '',
    enabled           boolean NOT NULL DEFAULT true,
    updated_by        varchar(64),
    updated_at        timestamp NOT NULL DEFAULT CURRENT_TIMESTAMP
);

-- 默认全局开关（已启用）
INSERT INTO agentx_mem_setting (scope_key, tenant_id, user_id, enabled, updated_by)
VALUES ('global', '0', '', true, 'system')
ON CONFLICT (scope_key) DO NOTHING;

-- 2. L1 原子事实便签（pgvector 1024 维 + 分词文本 + 软删版本链）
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
    embedding         vector(1024),
    content_tokens    text,
    source_conv_id    varchar(100),
    source_session_id varchar(100),
    status            varchar(20) NOT NULL DEFAULT 'active',
    superseded_by     varchar(64),
    version           int NOT NULL DEFAULT 1,
    created_at        timestamp NOT NULL DEFAULT CURRENT_TIMESTAMP,
    updated_at        timestamp NOT NULL DEFAULT CURRENT_TIMESTAMP
);
CREATE INDEX IF NOT EXISTS idx_mem_atom_scope ON agentx_mem_atom (tenant_id, user_id, status, agent_scope);
CREATE INDEX IF NOT EXISTS idx_mem_atom_updated ON agentx_mem_atom (tenant_id, user_id, updated_at DESC);
CREATE INDEX IF NOT EXISTS idx_mem_atom_vec   ON agentx_mem_atom USING hnsw (embedding vector_cosine_ops);
CREATE INDEX IF NOT EXISTS idx_mem_atom_trgm  ON agentx_mem_atom USING gin (content_tokens gin_trgm_ops);

-- 3. L2 场景档案（单用户硬上限 15 个，每份 <= 1500 字）
CREATE TABLE IF NOT EXISTS agentx_mem_scene (
    id                varchar(64) PRIMARY KEY,
    tenant_id         varchar(64) NOT NULL,
    user_id           varchar(64) NOT NULL,
    agent_scope       varchar(50) NOT NULL DEFAULT 'global',
    scene_name        varchar(100) NOT NULL,
    summary           varchar(250) NOT NULL,
    content_md        text NOT NULL,
    heat              int NOT NULL DEFAULT 1,
    version           int NOT NULL DEFAULT 1,
    updated_at        timestamp NOT NULL DEFAULT CURRENT_TIMESTAMP,
    CONSTRAINT uk_mem_scene UNIQUE (tenant_id, user_id, agent_scope, scene_name)
);
CREATE INDEX IF NOT EXISTS idx_mem_scene_user ON agentx_mem_scene (tenant_id, user_id, heat DESC, updated_at DESC);

-- 4. L3 用户长期画像（每用户 1 行，<= 2000 字）
CREATE TABLE IF NOT EXISTS agentx_mem_persona (
    id                varchar(64) PRIMARY KEY,
    tenant_id         varchar(64) NOT NULL,
    user_id           varchar(64) NOT NULL,
    content_md        text NOT NULL,
    atom_count_at_gen int NOT NULL DEFAULT 0,
    version           int NOT NULL DEFAULT 1,
    updated_at        timestamp NOT NULL DEFAULT CURRENT_TIMESTAMP,
    CONSTRAINT uk_mem_persona UNIQUE (tenant_id, user_id)
);

-- 5. 游标断点表（防重防漏 + 记录 tenant_id/agent_scope 供 SweepJob 兜底）
CREATE TABLE IF NOT EXISTS agentx_mem_checkpoint (
    conversation_id       varchar(100) PRIMARY KEY,
    tenant_id             varchar(64) NOT NULL,
    user_id               varchar(64) NOT NULL,
    agent_scope           varchar(50) NOT NULL DEFAULT 'global',
    last_extracted_seq    int NOT NULL DEFAULT 0,
    pending_turns         int NOT NULL DEFAULT 0,
    extract_batches       int NOT NULL DEFAULT 0,
    last_active_at        timestamp NOT NULL DEFAULT CURRENT_TIMESTAMP,
    updated_at            timestamp NOT NULL DEFAULT CURRENT_TIMESTAMP
);
CREATE INDEX IF NOT EXISTS idx_mem_ckpt_pending ON agentx_mem_checkpoint (pending_turns, last_active_at);

-- 6. 变更审计日志（记录 L1/L2/L3 变更及原因，支持可解释排障与前端审计）
CREATE TABLE IF NOT EXISTS agentx_mem_op_log (
    id                bigint PRIMARY KEY,
    tenant_id         varchar(64) NOT NULL,
    user_id           varchar(64) NOT NULL,
    layer             varchar(16) NOT NULL,
    op                varchar(32) NOT NULL,
    target_id         varchar(100),
    before_json       text,
    after_json        text,
    reason            text,
    created_at        timestamp NOT NULL DEFAULT CURRENT_TIMESTAMP
);
CREATE INDEX IF NOT EXISTS idx_mem_op_log_user ON agentx_mem_op_log (tenant_id, user_id, created_at DESC);
CREATE INDEX IF NOT EXISTS idx_mem_op_log_time ON agentx_mem_op_log (created_at DESC);
