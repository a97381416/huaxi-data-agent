-- =====================================================================
-- V10 · AI 预审规则管理（《规则管理》拆分方案 P1/P2）
-- 在華西业务库执行（同库同 schema=public）；幂等可重复执行。
-- 应用启动时 ReviewRuleService.ensureSchema() 也会自动幂等建表，
-- 本脚本供 DBA 提前审核/建表，两者结构保持一致。
-- =====================================================================

-- 1. 文件类别专属规则表（草稿 + 线上生效版本指针）
CREATE TABLE IF NOT EXISTS agentx_review_rule (
  id             BIGSERIAL PRIMARY KEY,
  category_code  VARCHAR(64)  NOT NULL,                 -- 对齐华西 doc_file_category.code（主匹配键）
  category_name  VARCHAR(128) NOT NULL,                 -- 展示名称（改名不漂移）
  scope_type     VARCHAR(32)  NOT NULL DEFAULT 'GLOBAL',-- P1 全局统一；P2 可扩展 PROJECT_TYPE
  scope_value    VARCHAR(64)  NOT NULL DEFAULT '*',     -- P1 固定 '*'；P2 可填 'HIGHWAY' 等
  status         VARCHAR(16)  NOT NULL DEFAULT 'DISABLED', -- ENABLED / DISABLED
  active_version INT,                                   -- 线上生效版本号；NULL=尚未发布
  latest_version INT          NOT NULL DEFAULT 0,       -- 历史最高已分配版本号（单调递增，删历史版本不回退防缓存复号）
  draft_config   JSONB,                                 -- 未发布草稿（发布后清空）
  -- 发布生效快照：预审引擎只读本组列（review.rule.JdbcReviewRuleReader），发布/回退时同步刷新
  rule_version   INT          NOT NULL DEFAULT 0,
  check_points   JSONB,
  seal_config    JSONB,
  vacant_config  JSONB,
  created_by     VARCHAR(64),
  created_at     TIMESTAMP    NOT NULL DEFAULT NOW(),
  updated_by     VARCHAR(64),
  updated_at     TIMESTAMP    NOT NULL DEFAULT NOW()
);

-- 已存在旧表时幂等补列（对齐预审引擎 ReviewRuleSnapshot 只读契约 + 版本单调递增列）
ALTER TABLE agentx_review_rule ADD COLUMN IF NOT EXISTS latest_version INT NOT NULL DEFAULT 0;
ALTER TABLE agentx_review_rule ADD COLUMN IF NOT EXISTS rule_version INT NOT NULL DEFAULT 0;
ALTER TABLE agentx_review_rule ADD COLUMN IF NOT EXISTS check_points JSONB;
ALTER TABLE agentx_review_rule ADD COLUMN IF NOT EXISTS seal_config JSONB;
ALTER TABLE agentx_review_rule ADD COLUMN IF NOT EXISTS vacant_config JSONB;

CREATE UNIQUE INDEX IF NOT EXISTS uk_agentx_review_rule_code_scope
  ON agentx_review_rule (category_code, scope_type, scope_value);
CREATE INDEX IF NOT EXISTS idx_agentx_review_rule_status
  ON agentx_review_rule (status, updated_at DESC);

-- 2. 规则版本快照表（发布即新增一行，支持回退/删除历史版本）
CREATE TABLE IF NOT EXISTS agentx_review_rule_version (
  id           BIGSERIAL PRIMARY KEY,
  rule_id      BIGINT       NOT NULL,                   -- agentx_review_rule.id
  version      INT          NOT NULL,                   -- 从 1 自增
  config_json  JSONB        NOT NULL,                   -- 完整规则快照（check_points/seal/vacant）
  publish_note VARCHAR(500) NOT NULL DEFAULT '',        -- 版本发布说明
  published_by VARCHAR(64),
  published_at TIMESTAMP    NOT NULL DEFAULT NOW()
);

CREATE UNIQUE INDEX IF NOT EXISTS uk_agentx_review_rule_version
  ON agentx_review_rule_version (rule_id, version);

-- 存量升级回填 latest_version（在 version 表已创建之后执行）
UPDATE agentx_review_rule
   SET latest_version = COALESCE(active_version, 0)
 WHERE latest_version = 0 AND active_version IS NOT NULL;
UPDATE agentx_review_rule r
   SET latest_version = (SELECT MAX(v.version) FROM agentx_review_rule_version v WHERE v.rule_id = r.id)
 WHERE EXISTS (
   SELECT 1 FROM agentx_review_rule_version v
   WHERE v.rule_id = r.id AND v.version > r.latest_version
 );

-- 3. 历史高频驳回规则建议表（定时聚类写入，管理员一键转正/忽略）
CREATE TABLE IF NOT EXISTS agentx_review_rule_suggestion (
  id               BIGSERIAL PRIMARY KEY,
  category_code    VARCHAR(64),                         -- 关联文件类别编码（可为空，采纳时补选）
  category_name    VARCHAR(128) NOT NULL,               -- 文件类别名称
  pattern_summary  VARCHAR(256) NOT NULL,               -- 聚类提炼的高频驳回要点摘要
  suggested_point  JSONB        NOT NULL,               -- 建议生成的 check_points 结构项
  hit_count        INT          NOT NULL DEFAULT 0,     -- 近 30 天命中退回次数
  sample_audit_ids JSONB,                               -- 支撑建议的历史退回记录 ID 样例
  status           VARCHAR(16)  NOT NULL DEFAULT 'PENDING', -- PENDING / ADOPTED / IGNORED
  created_at       TIMESTAMP    NOT NULL DEFAULT NOW(),
  handled_by       VARCHAR(64),
  handled_at       TIMESTAMP
);

CREATE INDEX IF NOT EXISTS idx_agentx_review_rule_suggestion_status
  ON agentx_review_rule_suggestion (status, created_at DESC);

-- 4. 全局通用底线规则 + 空缺默认兜底策略（单行配置 id=1）
CREATE TABLE IF NOT EXISTS agentx_review_rule_global (
  id                  INT         PRIMARY KEY,
  generic_rules       JSONB       NOT NULL,
  default_vacant_mode VARCHAR(16) NOT NULL DEFAULT 'CONDITIONAL',
  updated_by          VARCHAR(64),
  updated_at          TIMESTAMP   NOT NULL DEFAULT NOW()
);

-- 默认 G1~G5（G1 二次重提闭环锁定且强制启用）
INSERT INTO agentx_review_rule_global
  (id, generic_rules, default_vacant_mode, updated_by, updated_at)
VALUES (
  1,
  $json$[
    {"code":"G1","name":"二次重提闭环","desc":"若存在上次退回意见，优先核查附件 MD5 是否更新且是否已彻底整改上次退回点（最高优先级，永远置顶）","channel":"代码MD5 + LLM/VLM","level":"RED","locked":true,"enabled":true},
    {"code":"G2","name":"文实相符","desc":"附件标题与正文主题须与所报「文件类别」一致，严防传错文件或以会议纪要/草稿充数","channel":"Tika/OCR + LLM","level":"RED","locked":false,"enabled":true},
    {"code":"G3","name":"关键摘要一致","desc":"附件载明的项目名称、批复文号、总投资金额、落款日期须与台账填报摘要一致","channel":"Tika/OCR + LLM","level":"RED","locked":false,"enabled":true},
    {"code":"G4","name":"完整性与清晰度","desc":"文件可读非空白、无明显缺页断档或“征求意见稿/待补”字样，文字清晰可辨","channel":"Tika/OCR + LLM","level":"YELLOW","locked":false,"enabled":true},
    {"code":"G5","name":"时效性检查","desc":"若批文明确载明有效期，已过期直接亮红灯退回；距到期不足 30 天亮黄灯提前预警","channel":"LLM 日期核对","level":"YELLOW","locked":false,"enabled":true}
  ]$json$::jsonb,
  'CONDITIONAL',
  'system',
  NOW()
)
ON CONFLICT (id) DO NOTHING;

-- =====================================================================
-- 预审缓存联动说明（阶段 2 表建好后执行）：
--   ALTER TABLE agentx_review_precheck_entry
--     ADD COLUMN IF NOT EXISTS rule_version INT NOT NULL DEFAULT 0;
--   UNIQUE (entry_id, content_md5, rule_version, last_reject_hash)
-- 规则发布后 active_version 自增，缓存键中的 rule_version 随之变化，旧缓存自然失效。
-- =====================================================================
