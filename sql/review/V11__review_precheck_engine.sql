-- V11：异步预审引擎 · 阶段 1（队列底座）+ 阶段 2（条目/整单预审缓存）
-- 在主库 zrkj-huaxi (schema=public) 幂等执行（无 Flyway，手工按编号顺延执行）。
-- 本期范围：
--   1) agentx_review_precheck_job 持久化任务队列（状态机 + SKIP LOCKED 抢单 + 租约防僵死）
--   2) agentx_review_precheck_entry 条目级四元组缓存（阶段 2）
--   3) agentx_review_precheck_summary 整单汇总（阶段 2，task_id 唯一键 UPSERT + job_id 单调守护）
-- 表归属说明：
--   agentx_review_rule / agentx_review_rule_version / agentx_review_rule_suggestion /
--   agentx_review_rule_global 归规则管理模块所有（V10__review_rule_management.sql，
--   应用启动时 ReviewRuleService.ensureSchema() 亦会幂等建表），本脚本不做任何触碰。
--   预审引擎经 review.rule.JdbcReviewRuleReader 只读其发布生效快照
--   （生效口径：status='ENABLED' AND active_version IS NOT NULL，版本号以 active_version 为准）。

-- ─────────────────────────────────────────────────────────────────────────────
-- 异步预审任务队列表（阶段 1 核心）
-- ─────────────────────────────────────────────────────────────────────────────
CREATE TABLE IF NOT EXISTS agentx_review_precheck_job (
    id                 BIGSERIAL    PRIMARY KEY,
    task_id            VARCHAR(64)  NOT NULL,                    -- 华西 ru_task.id
    ledger_id          VARCHAR(64)  NOT NULL,                    -- 华西 doc_ledger.id
    instance_id        VARCHAR(64),                              -- 流程实例 ID（doc_ledger.current_instance_id）
    trigger_type       VARCHAR(24)  NOT NULL,                    -- SUBMIT / RESUBMIT / RULE_UPDATE / ON_DEMAND / BACKFILL
    priority           INT          NOT NULL DEFAULT 50,         -- P1重提=100, 点开按需=90, 超期=80, 特殊/RULE_UPDATE=60, 常规=50, 补跑=10
    ledger_fingerprint VARCHAR(64)  NOT NULL,                    -- 台账条目+file_url+attachment_url+状态聚合指纹（防重复入队）
    rule_bundle_hash   VARCHAR(64)  NOT NULL,                    -- 涉及规则生效版本号（active_version）组合哈希（规则发版自动重审）
    status             VARCHAR(24)  NOT NULL DEFAULT 'QUEUED',   -- QUEUED / RUNNING / PARTIAL_DONE / DONE / FAILED / CANCELLED
    total_entries      INT          NOT NULL DEFAULT 0,
    done_entries       INT          NOT NULL DEFAULT 0,
    retry_count        INT          NOT NULL DEFAULT 0,
    next_retry_at      TIMESTAMP,                                -- FAILED 退避重试到期时间
    lease_until        TIMESTAMP,                                -- 防宕机僵死租约截止时间
    worker_id          VARCHAR(64),
    error_message      VARCHAR(1000),
    created_at         TIMESTAMP    NOT NULL DEFAULT NOW(),
    updated_at         TIMESTAMP    NOT NULL DEFAULT NOW()
);

-- 抢单排序索引：status + priority DESC + created_at ASC
CREATE INDEX IF NOT EXISTS idx_precheck_job_dispatch
    ON agentx_review_precheck_job (status, priority DESC, created_at ASC);

-- 租约回收索引：轮询器顺带回收 lease_until < NOW() 的僵死 RUNNING
CREATE INDEX IF NOT EXISTS idx_precheck_job_lease
    ON agentx_review_precheck_job (status, lease_until);

-- 活跃任务防重入队（部分唯一索引，PG 专属；应用层在入队前已做同指纹跳过双重防护，
-- H2 单测环境不支持部分索引故测试内不建，由应用层语义保证）
CREATE UNIQUE INDEX IF NOT EXISTS uk_precheck_job_active_dedup
    ON agentx_review_precheck_job (task_id, ledger_fingerprint, rule_bundle_hash)
    WHERE status IN ('QUEUED', 'RUNNING', 'DONE', 'PARTIAL_DONE');

-- ─────────────────────────────────────────────────────────────────────────────
-- 条目级预审缓存表（阶段 2 核心：四元组增量缓存复用）
-- ─────────────────────────────────────────────────────────────────────────────
CREATE TABLE IF NOT EXISTS agentx_review_precheck_entry (
    id                 BIGSERIAL    PRIMARY KEY,
    ledger_id          VARCHAR(64)  NOT NULL,
    entry_id           VARCHAR(64)  NOT NULL,                    -- 华西 doc_file_entry.id
    category_code      VARCHAR(64)  NOT NULL DEFAULT '',         -- 华西文件类别编码快照
    category_name      VARCHAR(128) NOT NULL,
    content_md5        VARCHAR(64)  NOT NULL,                    -- 条目所有附件合并内容 MD5（空缺无件='EMPTY'，涉密='CONFIDENTIAL'）
    rule_version       INT          NOT NULL DEFAULT 0,          -- 0=通用底线，>0=专属规则版本号
    last_reject_hash   VARCHAR(64)  NOT NULL DEFAULT '',         -- 上次退回意见哈希（防原样重提误复用绿灯）
    doc_mode           VARCHAR(24)  NOT NULL DEFAULT 'ELECTRONIC', -- ELECTRONIC / SCAN / OFFICE / IMAGE / VACANT / VACANT_WITH_PROOF / CONFIDENTIAL / CORRUPTED
    parsed_pages_json  JSONB,                                    -- 带页码正文切片摘要（供穿透追问复用）
    seal_result_json   JSONB,                                    -- HSV初筛 + VLM验章结构化 JSON
    light_color        VARCHAR(16)  NOT NULL,                    -- GREEN / YELLOW / RED
    suggest_action     VARCHAR(16)  NOT NULL,                    -- APPROVE / REJECT / MANUAL_REVIEW
    evidence_summary   TEXT,                                     -- 带页码核验依据
    history_tips_json  JSONB,                                    -- 第三层历史高频坑 💡 轻提示
    prefill_pm_opinion TEXT,                                     -- AI 预填 PM 意见
    status             VARCHAR(16)  NOT NULL DEFAULT 'DONE',     -- DONE / DEGRADED / FAILED
    cost_ms            INT          NOT NULL DEFAULT 0,
    created_at         TIMESTAMP    NOT NULL DEFAULT NOW(),
    UNIQUE (entry_id, content_md5, rule_version, last_reject_hash)
);

CREATE INDEX IF NOT EXISTS idx_precheck_entry_ledger
    ON agentx_review_precheck_entry (ledger_id, entry_id);

-- ─────────────────────────────────────────────────────────────────────────────
-- 整单预审汇总表（阶段 2 核心：4 桶分类 + 封面速报，供工作台秒级加载）
-- ─────────────────────────────────────────────────────────────────────────────
CREATE TABLE IF NOT EXISTS agentx_review_precheck_summary (
    id                    BIGSERIAL    PRIMARY KEY,
    task_id               VARCHAR(64)  NOT NULL UNIQUE,
    ledger_id             VARCHAR(64)  NOT NULL,
    job_id                BIGINT       NOT NULL,
    bucket_code           VARCHAR(24)  NOT NULL,                 -- P1_RESUBMIT / P2_OVERDUE / P3_SPECIAL / P4_NORMAL
    tags_json             JSONB        NOT NULL,                 -- 行内多标签叠加
    cover_brief           VARCHAR(256) NOT NULL,                 -- 封面一句话速报
    green_count           INT          NOT NULL DEFAULT 0,
    yellow_count          INT          NOT NULL DEFAULT 0,
    red_count             INT          NOT NULL DEFAULT 0,
    overall_action        VARCHAR(24)  NOT NULL,                 -- APPROVE / PARTIAL_APPROVE / MANUAL_ONLY
    recommended_approvers JSONB,                                 -- 特殊流程推荐下级人选快照
    entry_cache_ids_json  JSONB        NOT NULL,                 -- 关联的条目缓存 ID 列表
    rule_bundle_hash      VARCHAR(64)  NOT NULL,
    updated_at            TIMESTAMP    NOT NULL DEFAULT NOW()
);

-- 消费侧按桶扫描索引
CREATE INDEX IF NOT EXISTS idx_precheck_summary_bucket
    ON agentx_review_precheck_summary (bucket_code, updated_at DESC);
