-- =====================================================================
-- 链路追踪 Span 明细表（工具单步 / 外部 HTTP API）· 数据层 V12
-- 方案：.zcode/plans/计划-agent链路追踪.md §2.1
-- 在 data-agent 业务库（PG，schema=public）执行；幂等可重复执行。
--
-- 新建两张轻量 Span 明细表（复用既有 conversation/session/trace/payload 表）：
--   agentx_trace_tool_span   工具单步（tool / hitl / subagent）精确执行时间
--   agentx_trace_http_span   工具内外部 HTTP 请求与响应（含自动重试每次尝试）
--
-- 应用启动时 TraceSpanStore 也会自动幂等建表，本脚本供 DBA 审核与提前执行，
-- 两者结构保持一致（UPSTREAM.md 冲突区约定）。
-- =====================================================================

-- ① 工具单步 Span：一个 toolCall 一行
CREATE TABLE IF NOT EXISTS agentx_trace_tool_span (
  id                bigint PRIMARY KEY,             -- 雪花 ID
  conversation_id   varchar(100) NOT NULL,          -- 会话窗口 ID（子 Agent 归一到根会话）
  session_id        varchar(100) NOT NULL,          -- 主或子会话 ID
  round             int NOT NULL,                   -- 所属轮次
  tool_call_id      varchar(100) NOT NULL,          -- 与 LLM tool_calls[].id 一一对应
  agent_code        varchar(50) DEFAULT 'router',   -- 执行方 Agent 标识
  tool_name         varchar(120) NOT NULL,
  span_type         varchar(20) DEFAULT 'tool',     -- tool | hitl | subagent
  started_at        timestamp(3) NOT NULL,          -- 精确到毫秒
  ended_at          timestamp(3) NOT NULL,          -- 精确到毫秒
  duration_ms       bigint DEFAULT 0,
  success           int DEFAULT 1,                  -- 1 成功 / 0 失败（HITL 挂起不算失败）
  error_message     text NULL
);
CREATE INDEX IF NOT EXISTS idx_tts_session ON agentx_trace_tool_span (session_id, round);
CREATE INDEX IF NOT EXISTS idx_tts_conv    ON agentx_trace_tool_span (conversation_id);
CREATE INDEX IF NOT EXISTS idx_tts_call    ON agentx_trace_tool_span (session_id, tool_call_id);

-- ② 外部 HTTP Span：工具内每次 HTTP 尝试一行（含自动重试）
CREATE TABLE IF NOT EXISTS agentx_trace_http_span (
  id                 bigint PRIMARY KEY,            -- 雪花 ID
  conversation_id    varchar(100) NOT NULL,
  session_id         varchar(100) NOT NULL,
  tool_call_id       varchar(100) NOT NULL,         -- 归属的工具调用 ID
  agent_code         varchar(50) DEFAULT 'router',
  attempt_no         int DEFAULT 1,                 -- 第 1 次尝试、第 2 次重试…
  method             varchar(12) NOT NULL,          -- GET / POST / PUT / DELETE
  url                text NOT NULL,                 -- 完整请求 URL
  short_path         varchar(255) NOT NULL,         -- 路径部分（如 /admin-api/doc/review/todo-page）
  query_json         text NULL,                     -- Query 参数 JSON
  req_headers_json   text NULL,                     -- 脱敏后 Request Headers JSON
  req_body           text NULL,                     -- 超过 64KB 截断
  req_truncated      int DEFAULT 0,
  http_status        int NULL,                      -- 网络不可达为 0
  status_text        varchar(64) NULL,
  resp_headers_json  text NULL,
  resp_body          text NULL,                     -- 超过 64KB 截断
  resp_truncated     int DEFAULT 0,
  started_at         timestamp(3) NOT NULL,
  ended_at           timestamp(3) NOT NULL,
  duration_ms        bigint DEFAULT 0,
  success            int DEFAULT 1,                 -- HTTP 2xx 为 1，其余 0
  error_message      text NULL
);
CREATE INDEX IF NOT EXISTS idx_ths_session_call ON agentx_trace_http_span (session_id, tool_call_id, started_at);
CREATE INDEX IF NOT EXISTS idx_ths_conv         ON agentx_trace_http_span (conversation_id);
