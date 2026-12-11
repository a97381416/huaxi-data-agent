package com.llmetor.dataagent.dataagent.action;

import com.llmetor.dataagent.dataagent.trace.TraceSpanStore;
import com.llmetor.miniagentx.trace.TraceCollector;
import com.llmetor.miniagentx.trace.TraceSpanContext;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.test.web.client.MockRestServiceServer;
import org.springframework.web.client.RestClient;

import javax.sql.DataSource;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.method;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.requestTo;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withStatus;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withSuccess;

/**
 * RestActionClient 外部 HTTP Span 旁路单测（链路追踪块 2）：H2（PostgreSQL 模式）真实落库。
 *
 * <p>覆盖矩阵：GET 200 单条落库（Header 脱敏）/ GET 502 重试 200 双条 attemptNo /
 * Header 脱敏大小写直测 / 超大响应 64KB 截断但业务返回值完整 / 无上下文零落库 /
 * POST 504 抛 UnknownOutcomeException 仍落失败 Span；另覆盖工具单步 Span 落库（采集器委托写入路径）。
 */
class RestActionClientTraceTest {

    private static final String BASE = "http://192.168.2.77:9031/admin-api";
    /** 末 4 位 e81a：脱敏后应为 Bearer ***e81a */
    private static final String TOKEN = "trace-token-abcdefgh-e81a";
    private static final long TENANT = 1L;
    private static final String CONV = "conv_trace_1";
    private static final String SESSION = "sess_trace_1";
    private static final String CALL_ID = "call_trace_1";

    private JdbcTemplate jdbc;
    private TraceSpanStore spanStore;
    private MockRestServiceServer server;
    private RestActionClient client;

    @BeforeEach
    void setUp() {
        DataSource ds = new DriverManagerDataSource(
                "jdbc:h2:mem:tracehttp" + System.nanoTime() + ";MODE=PostgreSQL;DB_CLOSE_DELAY=-1", "sa", "");
        jdbc = new JdbcTemplate(ds);
        spanStore = new TraceSpanStore(ds); // 构造即幂等建表

        RestClient.Builder builder = RestClient.builder();
        server = MockRestServiceServer.bindTo(builder).build();
        client = new RestActionClient(builder, BASE, 1); // GET 最多重试 1 次
        client.setTraceSpanStore(spanStore);
    }

    // ==================== 1. GET 200：单条落库 + Header 脱敏 ====================

    @Test
    void getSuccessWritesSingleHttpSpanWithMaskedHeaders() {
        server.expect(requestTo(BASE + "/doc/ledger/get?id=42"))
                .andExpect(method(HttpMethod.GET))
                .andRespond(withSuccess(
                        "{\"code\":0,\"data\":{\"id\":42,\"name\":\"台账A\"},\"msg\":\"\"}",
                        MediaType.APPLICATION_JSON));

        RestActionClient.ActionResult result;
        try (TraceSpanContext.Scope ignored = openContext()) {
            result = client.get("/doc/ledger/get", Map.of("id", "42"), TOKEN, TENANT);
        }

        assertThat(result.success()).isTrue();
        assertThat(result.data().path("id").asLong()).isEqualTo(42);

        List<Map<String, Object>> rows = httpSpans();
        assertThat(rows).hasSize(1);
        Map<String, Object> row = rows.get(0);
        assertThat(num(row, "attemptNo")).isEqualTo(1);
        assertThat(num(row, "httpStatus")).isEqualTo(200);
        assertThat(str(row, "method")).isEqualTo("GET");
        assertThat(str(row, "url")).isEqualTo(BASE + "/doc/ledger/get?id=42");
        assertThat(str(row, "shortPath")).isEqualTo("/admin-api/doc/ledger/get");
        assertThat(str(row, "queryJson")).contains("\"id\"").contains("42");
        assertThat(num(row, "success")).isEqualTo(1);
        assertThat(str(row, "conversationId")).isEqualTo(CONV);
        assertThat(str(row, "sessionId")).isEqualTo(SESSION);
        assertThat(str(row, "toolCallId")).isEqualTo(CALL_ID);
        assertThat(str(row, "agentCode")).isEqualTo("router");
        assertThat(str(row, "respBody")).contains("台账A");
        assertThat(num(row, "respTruncated")).isEqualTo(0);
        assertThat(num(row, "durationMs")).isGreaterThanOrEqualTo(0);

        String headers = str(row, "reqHeaders");
        assertThat(headers).contains("\"Bearer ***e81a\"");
        assertThat(headers).doesNotContain(TOKEN); // token 明文绝不落库
        assertThat(headers).contains("tenant-id");
        assertThat(headers).contains("Accept");
        assertThat(num(row, "reqTruncated")).isEqualTo(0);
    }

    // ==================== 2. GET 502 → 重试 200：两条 Span 各自 attemptNo ====================

    @Test
    void get502ThenRetryWritesTwoSpansWithAttemptNumbers() {
        server.expect(requestTo(BASE + "/doc/ledger/get-draft"))
                .andExpect(method(HttpMethod.GET))
                .andRespond(withStatus(HttpStatus.BAD_GATEWAY)
                        .body("upstream down").contentType(MediaType.TEXT_PLAIN));
        server.expect(requestTo(BASE + "/doc/ledger/get-draft"))
                .andExpect(method(HttpMethod.GET))
                .andRespond(withSuccess("{\"code\":0,\"data\":{},\"msg\":\"\"}",
                        MediaType.APPLICATION_JSON));

        RestActionClient.ActionResult result;
        try (TraceSpanContext.Scope ignored = openContext()) {
            result = client.get("/doc/ledger/get-draft", Map.of(), TOKEN, TENANT);
        }

        assertThat(result.success()).isTrue();
        server.verify(); // 恰好两次请求

        List<Map<String, Object>> rows = httpSpans();
        assertThat(rows).hasSize(2);
        assertThat(num(rows.get(0), "attemptNo")).isEqualTo(1);
        assertThat(num(rows.get(0), "httpStatus")).isEqualTo(502);
        assertThat(num(rows.get(0), "success")).isEqualTo(0);
        assertThat(str(rows.get(0), "statusText")).isNotNull();
        assertThat(num(rows.get(1), "attemptNo")).isEqualTo(2);
        assertThat(num(rows.get(1), "httpStatus")).isEqualTo(200);
        assertThat(num(rows.get(1), "success")).isEqualTo(1);
    }

    // ==================== 3. Header 脱敏直测（大小写/短值/非敏感头） ====================

    @Test
    void maskHeadersJsonMasksSensitiveHeadersCaseInsensitively() {
        Map<String, String> headers = new LinkedHashMap<>();
        headers.put("Authorization", "Bearer abcdefgh-1234-e81a");
        headers.put("authorization", "Bearer abcdefgh-1234-zzzz");
        headers.put("X-Api-Key", "api-key-abcdefgh7777");
        headers.put("x-api-key", "api-key-abcdefgh8888");
        headers.put("Cookie", "JSESSIONID=abcdefgh9999");
        headers.put("SET-COOKIE", "SESSION=abcdefgh8888");
        headers.put("tenant-id", "1");
        headers.put("Accept", "application/json");

        String json = TraceSpanStore.maskHeadersJson(headers);

        assertThat(json).contains("\"Bearer ***e81a\"");
        assertThat(json).contains("\"Bearer ***zzzz\"");
        assertThat(json).contains("\"***7777\"");
        assertThat(json).contains("\"***8888\"");
        assertThat(json).contains("\"***9999\"");
        assertThat(json).contains("\"tenant-id\":\"1\"");
        assertThat(json).contains("\"Accept\":\"application/json\"");
        // 敏感值原文（含 Cookie 键名）一律不出现
        assertThat(json).doesNotContain("abcdefgh");
        assertThat(json).doesNotContain("JSESSIONID");
        assertThat(json).doesNotContain("SESSION=");

        // 不足 8 位的敏感值整值 ***；null/空入参返回 null
        assertThat(TraceSpanStore.maskHeadersJson(Map.of("X-Api-Key", "abc"))).contains("\"***\"");
        assertThat(TraceSpanStore.maskHeadersJson(null)).isNull();
        assertThat(TraceSpanStore.maskHeadersJson(Map.of())).isNull();
    }

    // ==================== 4. 超大响应：Span 截断 64KB，业务返回值完整 ====================

    @Test
    void oversizedResponseTruncatedInSpanButBusinessResultKeepsFullPayload() {
        String blob = "A".repeat(70 * 1024) + "TAIL_MARKER";
        String body = "{\"code\":0,\"data\":{\"blob\":\"" + blob + "\"},\"msg\":\"\"}";
        server.expect(requestTo(BASE + "/doc/big/get"))
                .andRespond(withSuccess(body, MediaType.APPLICATION_JSON));

        RestActionClient.ActionResult result;
        try (TraceSpanContext.Scope ignored = openContext()) {
            result = client.get("/doc/big/get", Map.of(), TOKEN, TENANT);
        }

        // 业务返回值不受截断影响（RestActionClient 主语义不变）
        assertThat(result.success()).isTrue();
        assertThat(result.toToolMessage()).contains("TAIL_MARKER");
        assertThat(result.toToolMessage().length()).isGreaterThan(70 * 1024);

        Map<String, Object> row = httpSpans().get(0);
        assertThat(str(row, "respBody")).hasSize(64 * 1024);
        assertThat(num(row, "respTruncated")).isEqualTo(1);
        assertThat(str(row, "respBody")).doesNotContain("TAIL_MARKER");
    }

    // ==================== 5. 无 TraceSpanContext：零落库、业务不受影响 ====================

    @Test
    void withoutTraceContextNoSpanIsWrittenAndBusinessResultUnaffected() {
        server.expect(requestTo(BASE + "/doc/ledger/get"))
                .andRespond(withSuccess("{\"code\":0,\"data\":{\"ok\":true},\"msg\":\"\"}",
                        MediaType.APPLICATION_JSON));

        // 模拟工具外/无工具线程上下文的调用（如启动自检、后台任务）
        RestActionClient.ActionResult result =
                client.get("/doc/ledger/get", Map.of(), TOKEN, TENANT);

        assertThat(result.success()).isTrue();
        assertThat(result.data().path("ok").asBoolean()).isTrue();
        assertThat(httpSpans()).isEmpty();
    }

    // ==================== 6. POST 504：抛 UnknownOutcomeException 且仍落失败 Span ====================

    @Test
    void post504ThrowsUnknownOutcomeAndStillWritesFailedSpan() {
        server.expect(requestTo(BASE + "/doc/ledger/submit"))
                .andExpect(method(HttpMethod.POST))
                .andRespond(withStatus(HttpStatus.GATEWAY_TIMEOUT).body("gateway timeout"));

        try (TraceSpanContext.Scope ignored = openContext()) {
            assertThatThrownBy(() ->
                    client.post("/doc/ledger/submit", Map.of("ledgerId", 9), TOKEN, TENANT))
                    .isInstanceOf(UnknownOutcomeException.class);
        }

        List<Map<String, Object>> rows = httpSpans();
        assertThat(rows).hasSize(1);
        Map<String, Object> row = rows.get(0);
        assertThat(num(row, "attemptNo")).isEqualTo(1);
        assertThat(str(row, "method")).isEqualTo("POST");
        assertThat(num(row, "httpStatus")).isEqualTo(504);
        assertThat(num(row, "success")).isEqualTo(0);
        assertThat(str(row, "errorMessage")).contains("504");
        assertThat(str(row, "reqBody")).contains("ledgerId").contains("9");
        assertThat(str(row, "reqHeaders")).contains("Content-Type");
        assertThat(str(row, "queryJson")).isNull();
    }

    // ==================== 7. 工具单步 Span 落库（MonitorTraceCollector 委托的写入路径） ====================

    @Test
    void saveToolSpanWritesRowToToolSpanTable() {
        long startedAt = System.currentTimeMillis() - 120L;
        long endedAt = System.currentTimeMillis();
        spanStore.saveToolSpan(new TraceCollector.ToolSpan(
                CONV, SESSION, 3, "call_tool_1", "data-analysis", "executeSql",
                TraceCollector.SPAN_TOOL, startedAt, endedAt, endedAt - startedAt,
                false, "SQL 语法错误"));

        // 幂等：null 与重复调用不抛异常（采集器 recordToolSpan 自吞链路的兜底）
        spanStore.saveToolSpan(null);

        Map<String, Object> row = jdbc.queryForMap("""
                SELECT conversation_id AS "conversationId",
                       session_id      AS "sessionId",
                       round           AS "round",
                       tool_call_id    AS "toolCallId",
                       agent_code      AS "agentCode",
                       tool_name       AS "toolName",
                       span_type       AS "spanType",
                       duration_ms     AS "durationMs",
                       success         AS "success",
                       error_message   AS "errorMessage"
                FROM agentx_trace_tool_span
                """);
        assertThat(str(row, "conversationId")).isEqualTo(CONV);
        assertThat(str(row, "sessionId")).isEqualTo(SESSION);
        assertThat(num(row, "round")).isEqualTo(3);
        assertThat(str(row, "toolCallId")).isEqualTo("call_tool_1");
        assertThat(str(row, "agentCode")).isEqualTo("data-analysis");
        assertThat(str(row, "toolName")).isEqualTo("executeSql");
        assertThat(str(row, "spanType")).isEqualTo(TraceCollector.SPAN_TOOL);
        assertThat(num(row, "durationMs")).isEqualTo(120);
        assertThat(num(row, "success")).isEqualTo(0);
        assertThat(str(row, "errorMessage")).isEqualTo("SQL 语法错误");
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM agentx_trace_tool_span", Integer.class))
                .isEqualTo(1);
    }

    // ==================== 辅助 ====================

    private static TraceSpanContext.Scope openContext() {
        return TraceSpanContext.open(CONV, SESSION, 2, CALL_ID, "router");
    }

    /** 按 attempt_no 升序读取 HTTP Span 行（列别名保留驼峰，便于断言） */
    private List<Map<String, Object>> httpSpans() {
        return jdbc.queryForList("""
                SELECT conversation_id  AS "conversationId",
                       session_id       AS "sessionId",
                       tool_call_id     AS "toolCallId",
                       agent_code       AS "agentCode",
                       attempt_no       AS "attemptNo",
                       method           AS "method",
                       url              AS "url",
                       short_path       AS "shortPath",
                       query_json       AS "queryJson",
                       req_headers_json AS "reqHeaders",
                       req_body         AS "reqBody",
                       req_truncated    AS "reqTruncated",
                       http_status      AS "httpStatus",
                       status_text      AS "statusText",
                       resp_headers_json AS "respHeaders",
                       resp_body        AS "respBody",
                       resp_truncated   AS "respTruncated",
                       duration_ms      AS "durationMs",
                       success          AS "success",
                       error_message    AS "errorMessage"
                FROM agentx_trace_http_span
                ORDER BY attempt_no ASC, started_at ASC
                """);
    }

    private static int num(Map<String, Object> row, String key) {
        Object value = row.get(key);
        return value == null ? 0 : ((Number) value).intValue();
    }

    private static String str(Map<String, Object> row, String key) {
        Object value = row.get(key);
        return value == null ? null : String.valueOf(value);
    }
}
