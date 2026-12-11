package com.llmetor.dataagent.dataagent.trace;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.llmetor.miniagentx.trace.TraceCollector;
import com.llmetor.miniagentx.utils.SnowflakeIdGenerator;
import lombok.extern.slf4j.Slf4j;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.stereotype.Component;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.DefaultTransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

import javax.sql.DataSource;
import java.sql.PreparedStatement;
import java.sql.Timestamp;
import java.sql.Types;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * 链路追踪 Span 明细落库（计划 §2.1 / 块 2）：写两张轻量表——
 * <ul>
 *   <li>{@code agentx_trace_tool_span}：工具单步（tool / hitl / subagent）精确执行时间；</li>
 *   <li>{@code agentx_trace_http_span}：工具内外部 HTTP 请求与响应（含自动重试每次尝试）。</li>
 * </ul>
 *
 * <p>落地姿势对齐 {@code MonitorTraceCollector}：JdbcTemplate 直插 + REQUIRES_NEW 独立小事务 +
 * 构造时幂等建表（与 sql/trace-monitor/V12__agent_trace_spans.sql 同构）。
 * <b>全部写方法自吞异常</b>（失败仅 warn），绝不阻断工具执行、外部 HTTP 请求或对话主流程。
 */
@Slf4j
@Component
public class TraceSpanStore {

    /** 报文截断上限：超过 64*1024 字符即截断并标记 *_truncated=1 */
    public static final int BODY_MAX_CHARS = 64 * 1024;

    /** error_message 截断上限（与 text 列对齐，避免整段堆栈入库） */
    private static final int ERROR_MAX_CHARS = 2000;

    /** 敏感 Header 名（小写比较，不区分大小写）：落库前仅保留 scheme 前缀 + 末 4 位 */
    private static final Set<String> SENSITIVE_HEADERS = Set.of(
            "authorization", "cookie", "set-cookie", "x-api-key");

    /** 脱敏最小长度：值不足 8 位时整值替换为 ***（无可用尾号） */
    private static final int MASK_MIN_LENGTH = 8;

    private static final ObjectMapper JSON = new ObjectMapper();

    /**
     * 外部 HTTP Span 明细（字段对齐 agentx_trace_http_span 列）。
     *
     * <p>reqBody/respBody 传完整文本即可，{@link #saveHttpSpan} 统一按 64KB 截断并回填 truncated 标记；
     * 记录里的 truncated 布尔值用于调用方已提前截断的补充标记（OR 合并）。
     */
    public record HttpSpanRecord(String conversationId, String sessionId, String toolCallId,
                                 String agentCode, int attemptNo, String method, String url,
                                 String shortPath, String queryJson, String reqHeadersJson,
                                 String reqBody, boolean reqTruncated,
                                 Integer httpStatus, String statusText, String respHeadersJson,
                                 String respBody, boolean respTruncated,
                                 long startedAt, long endedAt, long durationMs,
                                 boolean success, String errorMessage) {
    }

    private final JdbcTemplate jdbc;
    private final TransactionTemplate txTemplate;

    public TraceSpanStore(DataSource dataSource) {
        this.jdbc = new JdbcTemplate(dataSource);
        // 独立小事务（REQUIRES_NEW），与 MonitorTraceCollector 同姿势：Span 写失败不污染业务事务
        DefaultTransactionDefinition txDef = new DefaultTransactionDefinition();
        txDef.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
        this.txTemplate = new TransactionTemplate(
                new DataSourceTransactionManager(dataSource), txDef);
        createTable();
    }

    /** 幂等建表（与 sql/trace-monitor/V12__agent_trace_spans.sql 同构，兼容 H2 MODE=PostgreSQL） */
    public void createTable() {
        jdbc.execute("""
                CREATE TABLE IF NOT EXISTS agentx_trace_tool_span (
                  id                bigint PRIMARY KEY,
                  conversation_id   varchar(100) NOT NULL,
                  session_id        varchar(100) NOT NULL,
                  round             int NOT NULL,
                  tool_call_id      varchar(100) NOT NULL,
                  agent_code        varchar(50) DEFAULT 'router',
                  tool_name         varchar(120) NOT NULL,
                  span_type         varchar(20) DEFAULT 'tool',
                  started_at        timestamp(3) NOT NULL,
                  ended_at          timestamp(3) NOT NULL,
                  duration_ms       bigint DEFAULT 0,
                  success           int DEFAULT 1,
                  error_message     text NULL
                )
                """);
        jdbc.execute("CREATE INDEX IF NOT EXISTS idx_tts_session ON agentx_trace_tool_span (session_id, round)");
        jdbc.execute("CREATE INDEX IF NOT EXISTS idx_tts_conv    ON agentx_trace_tool_span (conversation_id)");
        jdbc.execute("CREATE INDEX IF NOT EXISTS idx_tts_call    ON agentx_trace_tool_span (session_id, tool_call_id)");

        jdbc.execute("""
                CREATE TABLE IF NOT EXISTS agentx_trace_http_span (
                  id                 bigint PRIMARY KEY,
                  conversation_id    varchar(100) NOT NULL,
                  session_id         varchar(100) NOT NULL,
                  tool_call_id       varchar(100) NOT NULL,
                  agent_code         varchar(50) DEFAULT 'router',
                  attempt_no         int DEFAULT 1,
                  method             varchar(12) NOT NULL,
                  url                text NOT NULL,
                  short_path         varchar(255) NOT NULL,
                  query_json         text NULL,
                  req_headers_json   text NULL,
                  req_body           text NULL,
                  req_truncated      int DEFAULT 0,
                  http_status        int NULL,
                  status_text        varchar(64) NULL,
                  resp_headers_json  text NULL,
                  resp_body          text NULL,
                  resp_truncated     int DEFAULT 0,
                  started_at         timestamp(3) NOT NULL,
                  ended_at           timestamp(3) NOT NULL,
                  duration_ms        bigint DEFAULT 0,
                  success            int DEFAULT 1,
                  error_message      text NULL
                )
                """);
        jdbc.execute("CREATE INDEX IF NOT EXISTS idx_ths_session_call ON agentx_trace_http_span (session_id, tool_call_id, started_at)");
        jdbc.execute("CREATE INDEX IF NOT EXISTS idx_ths_conv         ON agentx_trace_http_span (conversation_id)");
    }

    // ==================== 写入：工具单步 Span ====================

    /** 工具单步 Span 落库（毫秒 epoch → timestamp(3)）；失败仅 warn，绝不向上抛 */
    public void saveToolSpan(TraceCollector.ToolSpan span) {
        if (span == null) {
            return;
        }
        try {
            long startedAt = span.startedAt() > 0 ? span.startedAt() : System.currentTimeMillis();
            long endedAt = span.endedAt() > 0 ? span.endedAt() : startedAt;
            long durationMs = span.durationMs() >= 0 ? span.durationMs() : Math.max(0L, endedAt - startedAt);
            txTemplate.executeWithoutResult(tx -> jdbc.update("""
                    INSERT INTO agentx_trace_tool_span
                      (id, conversation_id, session_id, round, tool_call_id, agent_code, tool_name, span_type,
                       started_at, ended_at, duration_ms, success, error_message)
                    VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                    """,
                    SnowflakeIdGenerator.nextId(),
                    nvl(span.conversationId()), nvl(span.sessionId()), span.round(), nvl(span.toolCallId()),
                    nvlAgent(span.agentCode()), nvl(span.toolName()), nvlType(span.spanType()),
                    new Timestamp(startedAt), new Timestamp(endedAt), Math.max(0L, durationMs),
                    span.success() ? 1 : 0, truncate(span.errorMessage(), ERROR_MAX_CHARS)));
        } catch (Exception e) {
            log.warn("[trace-span] 工具 Span 写入失败（不影响主流程）: convId={}, sessionId={}, toolCallId={}",
                    span.conversationId(), span.sessionId(), span.toolCallId(), e);
        }
    }

    // ==================== 写入：外部 HTTP Span ====================

    /** 外部 HTTP Span 落库（每次尝试一行）；失败仅 warn，绝不向上抛 */
    public void saveHttpSpan(HttpSpanRecord record) {
        if (record == null) {
            return;
        }
        try {
            BodyText req = truncateBody(record.reqBody());
            BodyText resp = truncateBody(record.respBody());
            boolean reqTruncated = record.reqTruncated() || req.truncated();
            boolean respTruncated = record.respTruncated() || resp.truncated();
            long startedAt = record.startedAt() > 0 ? record.startedAt() : System.currentTimeMillis();
            long endedAt = record.endedAt() > 0 ? record.endedAt() : startedAt;
            long durationMs = record.durationMs() >= 0 ? record.durationMs() : Math.max(0L, endedAt - startedAt);

            txTemplate.executeWithoutResult(tx -> jdbc.update("""
                    INSERT INTO agentx_trace_http_span
                      (id, conversation_id, session_id, tool_call_id, agent_code, attempt_no,
                       method, url, short_path, query_json, req_headers_json, req_body, req_truncated,
                       http_status, status_text, resp_headers_json, resp_body, resp_truncated,
                       started_at, ended_at, duration_ms, success, error_message)
                    VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                    """, (PreparedStatement ps) -> {
                int i = 1;
                ps.setLong(i++, SnowflakeIdGenerator.nextId());
                ps.setString(i++, nvl(record.conversationId()));
                ps.setString(i++, nvl(record.sessionId()));
                ps.setString(i++, nvl(record.toolCallId()));
                ps.setString(i++, nvlAgent(record.agentCode()));
                ps.setInt(i++, Math.max(1, record.attemptNo()));
                ps.setString(i++, nvl(record.method()));
                ps.setString(i++, nvl(record.url()));
                ps.setString(i++, abbreviate(nvl(record.shortPath()), 255));
                ps.setString(i++, record.queryJson());
                ps.setString(i++, record.reqHeadersJson());
                ps.setString(i++, req.text());
                ps.setInt(i++, reqTruncated ? 1 : 0);
                if (record.httpStatus() != null) {
                    ps.setInt(i++, record.httpStatus());
                } else {
                    ps.setNull(i++, Types.INTEGER);
                }
                ps.setString(i++, abbreviate(record.statusText(), 64));
                ps.setString(i++, record.respHeadersJson());
                ps.setString(i++, resp.text());
                ps.setInt(i++, respTruncated ? 1 : 0);
                ps.setTimestamp(i++, new Timestamp(startedAt));
                ps.setTimestamp(i++, new Timestamp(endedAt));
                ps.setLong(i++, Math.max(0L, durationMs));
                ps.setInt(i++, record.success() ? 1 : 0);
                ps.setString(i, truncate(record.errorMessage(), ERROR_MAX_CHARS));
            }));
        } catch (Exception e) {
            log.warn("[trace-span] HTTP Span 写入失败（不影响主流程）: convId={}, toolCallId={}, attemptNo={}",
                    record.conversationId(), record.toolCallId(), record.attemptNo(), e);
        }
    }

    // ==================== Header 脱敏（公开静态，供拦截器复用与单测直测） ====================

    /**
     * Header Map → 脱敏后 JSON。敏感头（Authorization / Cookie / Set-Cookie / X-Api-Key，
     * 不区分大小写）仅保留 scheme 前缀 + {@code ***} + 末 4 位（如 {@code Bearer ***e81a}）；
     * 值不足 8 位整值 {@code ***}；其余 Header 原样保留。null/空入参返回 null。
     */
    public static String maskHeadersJson(Map<String, String> headers) {
        if (headers == null || headers.isEmpty()) {
            return null;
        }
        Map<String, String> masked = new LinkedHashMap<>();
        headers.forEach((name, value) -> {
            if (name == null) {
                return;
            }
            masked.put(name, isSensitiveHeader(name) ? maskHeaderValue(value) : value);
        });
        try {
            return JSON.writeValueAsString(masked);
        } catch (Exception e) {
            log.debug("[trace-span] Header 序列化失败（放弃本次 Header 记录）: {}", e.getMessage());
            return null;
        }
    }

    /** 敏感 Header 判定（不区分大小写） */
    static boolean isSensitiveHeader(String name) {
        return name != null && SENSITIVE_HEADERS.contains(name.toLowerCase(Locale.ROOT));
    }

    /**
     * 敏感值脱敏：{@code Bearer abcdefgh1234e81a} → {@code Bearer ***e81a}；
     * {@code JSESSIONID=abcdefgh9999} → {@code ***9999}；不足 8 位 → {@code ***}。
     * 只有 Bearer/Basic 认证方案保留前缀（避免把 Cookie 的键值内容当"前缀"泄露）。
     */
    static String maskHeaderValue(String value) {
        if (value == null) {
            return null;
        }
        if (value.length() < MASK_MIN_LENGTH) {
            return "***";
        }
        String scheme = "";
        String credential = value;
        int space = value.indexOf(' ');
        if (space > 0) {
            String head = value.substring(0, space);
            if ("bearer".equalsIgnoreCase(head) || "basic".equalsIgnoreCase(head)) {
                scheme = value.substring(0, space + 1);
                credential = value.substring(space + 1);
            }
        }
        if (credential.length() <= 4) {
            return scheme + "***";
        }
        return scheme + "***" + credential.substring(credential.length() - 4);
    }

    // ==================== 小工具 ====================

    /** 截断结果（text 为落库值，truncated 表示是否发生截断） */
    private record BodyText(String text, boolean truncated) {
    }

    private static BodyText truncateBody(String body) {
        if (body == null || body.length() <= BODY_MAX_CHARS) {
            return new BodyText(body, false);
        }
        return new BodyText(body.substring(0, BODY_MAX_CHARS), true);
    }

    private static String truncate(String text, int max) {
        if (text == null) {
            return null;
        }
        return text.length() <= max ? text : text.substring(0, max);
    }

    private static String abbreviate(String text, int max) {
        if (text == null) {
            return null;
        }
        return text.length() <= max ? text : text.substring(0, max);
    }

    private static String nvl(String value) {
        return value == null ? "" : value;
    }

    private static String nvlAgent(String agentCode) {
        return (agentCode == null || agentCode.isBlank()) ? "router" : agentCode;
    }

    private static String nvlType(String spanType) {
        return (spanType == null || spanType.isBlank()) ? TraceCollector.SPAN_TOOL : spanType;
    }
}
