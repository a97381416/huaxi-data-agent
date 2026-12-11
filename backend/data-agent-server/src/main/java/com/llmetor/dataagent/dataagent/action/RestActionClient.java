package com.llmetor.dataagent.dataagent.action;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.llmetor.dataagent.dataagent.trace.TraceSpanStore;
import com.llmetor.miniagentx.trace.TraceSpanContext;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.MediaType;
import org.springframework.http.client.SimpleClientHttpRequestFactory;
import org.springframework.stereotype.Component;
import org.springframework.web.client.ResourceAccessException;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientException;
import org.springframework.web.client.RestClientResponseException;
import org.springframework.web.util.UriComponentsBuilder;

import java.io.EOFException;
import java.io.IOException;
import java.net.ConnectException;
import java.net.NoRouteToHostException;
import java.net.SocketException;
import java.net.SocketTimeoutException;
import java.net.UnknownHostException;
import javax.net.ssl.SSLHandshakeException;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 写通道 REST 转发客户端（M-E0）：agent 进程内以**当前用户身份**调主后端 /admin-api/*。
 *
 * <p>转发协议（对齐 yudao）：{@code Authorization: Bearer {token}} + {@code tenant-id: {租户}}；
 * 响应为 CommonResult {code, data, msg}，code=0 成功，非 0 结构化透出 msg 给 LLM。
 *
 * <p>重试策略：**写请求（POST/PUT/DELETE）一律不重试**（幂等性未知，重复提交可能重复推进审批流）；
 * 读请求（GET）在网络异常/5xx 时可重试（默认 1 次，{@code data-agent.action.read-retry-times}）。
 *
 * <p>错误映射（面向 LLM，结构化而非裸栈）：
 * <ul>
 *   <li>401 → 登录已过期，引导重新登录</li>
 *   <li>403 → 无权限（不泄露权限机制细节，对齐数据披露红线话术风格）</li>
 *   <li>其他非 0 code → 业务错误，透出主后端 msg</li>
 *   <li>网络不可达 → 降级话术，读能力不受影响</li>
 * </ul>
 */
@Slf4j
@Component
public class RestActionClient {

    /** 错误分类：驱动上层（工具层/提示词）给出针对性话术 */
    public enum ErrorType {
        /** 成功 */
        NONE,
        /** 缺少登录态（本侧就没拿到 token） */
        AUTH_MISSING,
        /** 主后端判定登录过期/无效（code=401） */
        AUTH_EXPIRED,
        /** 主后端判定无权限（code=403） */
        NO_PERMISSION,
        /** 主后端业务错误（其他非 0 code） */
        BIZ_ERROR,
        /** 主后端不可达（网络/超时） */
        UNREACHABLE,
        /** 主后端 5xx（服务异常，响应体非 CommonResult） */
        SERVER_ERROR
    }

    /**
     * 转发结果：成功携带 data（JsonNode）；失败携带分类 + 话术。
     * {@link #toToolMessage()} 产出面向 LLM 的结构化文本。
     */
    public record ActionResult(boolean success, int httpStatus, Integer code, String msg,
                               JsonNode data, ErrorType errorType) {

        public static ActionResult ok(int httpStatus, JsonNode data) {
            return new ActionResult(true, httpStatus, 0, null, data, ErrorType.NONE);
        }

        public static ActionResult fail(int httpStatus, Integer code, String msg, ErrorType type) {
            return new ActionResult(false, httpStatus, code, msg, null, type);
        }

        /** 面向 LLM 的结构化输出：成功给数据，失败给分类话术（含主后端原始 msg） */
        public String toToolMessage() {
            if (success) {
                return "✅ 主系统操作成功。返回数据（JSON）：" + (data == null ? "无" : data.toString());
            }
            return "❌ 主系统操作未完成：" + msg;
        }
    }

    private final RestClient restClient;
    private final ObjectMapper mapper = new ObjectMapper();
    private final int readRetryTimes;
    /** 主后端基址（拼 Span 的完整 URL） */
    private final String baseUrl;
    /** 基址路径部分（如 /admin-api），拼 Span 的 short_path */
    private final String basePath;

    /**
     * 外部 HTTP Span 落库（链路追踪块 2）：容器内注入；
     * 单测直接构造时保持 null，零影响（不得为此改动既有构造器签名）。
     */
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private TraceSpanStore traceSpanStore;

    @org.springframework.beans.factory.annotation.Autowired
    public RestActionClient(
            @Value("${data-agent.action.base-url:http://127.0.0.1:9031/admin-api}") String baseUrl,
            @Value("${data-agent.action.connect-timeout-ms:3000}") int connectTimeoutMs,
            @Value("${data-agent.action.read-timeout-ms:15000}") int readTimeoutMs,
            @Value("${data-agent.action.read-retry-times:1}") int readRetryTimes) {
        this(RestClient.builder(), baseUrl, connectTimeoutMs, readTimeoutMs, readRetryTimes, true);
    }

    /**
     * 测试构造：builder 已被 MockRestServiceServer 绑定（requestFactory 为 mock，
     * 不可再覆盖），因此本构造不设超时工厂。
     */
    public RestActionClient(RestClient.Builder mockBoundBuilder, String baseUrl, int readRetryTimes) {
        this(mockBoundBuilder, baseUrl, 0, 0, readRetryTimes, false);
    }

    private RestActionClient(RestClient.Builder builder, String baseUrl,
                             int connectTimeoutMs, int readTimeoutMs, int readRetryTimes,
                             boolean applyTimeoutFactory) {
        if (applyTimeoutFactory) {
            SimpleClientHttpRequestFactory factory = new SimpleClientHttpRequestFactory();
            factory.setConnectTimeout(connectTimeoutMs);
            factory.setReadTimeout(readTimeoutMs);
            builder.requestFactory(factory);
        }
        this.restClient = builder.baseUrl(baseUrl).build();
        this.readRetryTimes = readRetryTimes;
        this.baseUrl = baseUrl;
        this.basePath = extractBasePath(baseUrl);
        log.info("[action] RestActionClient 就绪: baseUrl={}, readRetryTimes={}, 写请求不重试",
                baseUrl, readRetryTimes);
    }

    /** 测试注入：外部 HTTP Span 落库（生产由容器 @Autowired(required=false) 注入） */
    void setTraceSpanStore(TraceSpanStore traceSpanStore) {
        this.traceSpanStore = traceSpanStore;
    }

    /** 基址路径部分（如 {@code /admin-api}）；解析失败返回空串（short_path 退化为 path 本身） */
    private static String extractBasePath(String baseUrl) {
        try {
            String path = java.net.URI.create(baseUrl).getPath();
            return path == null ? "" : path;
        } catch (Exception e) {
            return "";
        }
    }

    // ── 对外方法：path 为 /admin-api 之后的路径（如 /doc/ledger/get）────────────

    /** 读（GET）：网络异常/5xx 重试 readRetryTimes 次 */
    public ActionResult get(String path, Map<String, String> query, String token, Long tenantId) {
        ActionResult result = exchangeOnce(path, query, token, tenantId, HttpMethod.GET, null, 1);
        for (int attempt = 0; attempt < readRetryTimes && isRetryable(result); attempt++) {
            log.warn("[action] GET {} 第{}次重试（errorType={}）", path, attempt + 1, result.errorType());
            result = exchangeOnce(path, query, token, tenantId, HttpMethod.GET, null, attempt + 2);
        }
        return result;
    }

    /** 写（POST）：不重试 */
    public ActionResult post(String path, Object body, String token, Long tenantId) {
        return exchangeOnce(path, null, token, tenantId, HttpMethod.POST, body, 1);
    }

    /** 写（PUT）：不重试 */
    public ActionResult put(String path, Object body, String token, Long tenantId) {
        return exchangeOnce(path, null, token, tenantId, HttpMethod.PUT, body, 1);
    }

    /** 写（DELETE）：不重试 */
    public ActionResult delete(String path, Map<String, String> query, String token, Long tenantId) {
        return exchangeOnce(path, query, token, tenantId, HttpMethod.DELETE, null, 1);
    }

    // ── 内部实现 ──────────────────────────────────────────────────────────────

    /** 网络/5xx 才重试；4xx 与业务错误不重试（重试必然同样失败） */
    private static boolean isRetryable(ActionResult r) {
        return r.errorType() == ErrorType.UNREACHABLE || r.errorType() == ErrorType.SERVER_ERROR;
    }

    private static final DateTimeFormatter REQ_TS_FMT = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss");

    private ActionResult exchangeOnce(String path, Map<String, String> query,
                                      String token, Long tenantId, HttpMethod method, Object body,
                                      int attemptNo) {
        if (token == null || token.isBlank()) {
            // 缺登录态：本次没有发出任何 HTTP 请求，不记 HTTP Span
            return ActionResult.fail(0, 401, "当前会话缺少登录凭证，请重新登录后再执行该操作。", ErrorType.AUTH_MISSING);
        }
        boolean isWrite = method != HttpMethod.GET;
        String requestTime = LocalDateTime.now().format(REQ_TS_FMT);

        // 链路追踪块 2：单次尝试的 HTTP Span 采集（纯旁路；无 TraceSpanContext 时直接跳过，零影响）
        long spanStartedAt = System.currentTimeMillis();
        Integer spanHttpStatus = null;
        String spanStatusText = null;
        String spanRespHeadersJson = null;
        String spanRespBody = null;
        boolean spanSuccess = false;
        String spanErrorMessage = null;
        try {
            RestClient.RequestBodySpec spec = restClient
                    .method(method)
                    .uri(uriBuilder -> {
                        uriBuilder.path(path);
                        if (query != null) {
                            query.forEach((k, v) -> {
                                if (k != null && v != null) {
                                    uriBuilder.queryParam(k, v);
                                }
                            });
                        }
                        return uriBuilder.build();
                    })
                    .headers(h -> applyAuthHeaders(h, token, tenantId));
            RestClient.ResponseSpec response = (body != null)
                    ? spec.contentType(MediaType.APPLICATION_JSON).body(body).retrieve()
                    : spec.retrieve();
            String json = response.body(String.class);
            spanHttpStatus = 200;
            spanStatusText = "OK";
            spanRespBody = json;
            spanSuccess = true;
            return parseCommonResult(200, json);
        } catch (RestClientResponseException e) {
            int status = e.getStatusCode().value();
            String json = e.getResponseBodyAsString();
            spanHttpStatus = status;
            spanStatusText = e.getStatusText();
            spanRespBody = json;
            spanRespHeadersJson = headersToJson(e.getResponseHeaders());
            spanSuccess = status >= 200 && status < 300;
            if (isWrite && status == 504) {
                log.warn("[action] 写请求 504 超时（结果未知，严禁自动重试）: {} {}", method, path);
                spanErrorMessage = "HTTP 504 Gateway Timeout";
                throw new UnknownOutcomeException(method.name(), path, requestTime,
                        "HTTP 504 Gateway Timeout", status, e);
            }
            if (status >= 500) {
                // 5xx：服务级异常，可重试分类；尽量从 body 取原因，取不到用固定降级话术
                String reason = extractMsg(json);
                spanErrorMessage = "HTTP " + status + (reason == null ? "" : "：" + reason);
                return ActionResult.fail(status, null,
                        "主系统服务异常（HTTP " + status + "）"
                                + (reason == null ? "，请稍后再试或前往主平台操作。" : "：" + reason),
                        ErrorType.SERVER_ERROR);
            }
            // 4xx：yudao GlobalExceptionHandler 仍返回 CommonResult JSON（401/403/400）
            ActionResult result = parseCommonResult(status, json);
            if (!result.success()) {
                spanErrorMessage = result.msg();
            }
            return result;
        } catch (ResourceAccessException e) {
            spanHttpStatus = 0;
            spanStatusText = e.getClass().getSimpleName();
            spanErrorMessage = summarizeNetworkError(e);
            if (isWrite && isUnknownOutcomeCause(e)) {
                String summary = summarizeNetworkError(e);
                log.warn("[action] 写请求发生未知结果网络异常（严禁自动重试）: {} {} - {}", method, path, summary);
                throw new UnknownOutcomeException(method.name(), path, requestTime, summary, 0, e);
            }
            log.warn("[action] 主系统不可达: {} {} - {}", method, path, e.getMessage());
            return ActionResult.fail(0, null,
                    "主系统暂不可达（网络异常），请稍后再试，或前往主平台操作。查询类问题不受影响。",
                    ErrorType.UNREACHABLE);
        } catch (RestClientException e) {
            spanHttpStatus = 0;
            spanStatusText = e.getClass().getSimpleName();
            spanErrorMessage = summarizeNetworkError(e);
            if (isWrite && isUnknownOutcomeCause(e)) {
                String summary = summarizeNetworkError(e);
                log.warn("[action] 写请求响应中断（结果未知，严禁自动重试）: {} {} - {}", method, path, summary);
                throw new UnknownOutcomeException(method.name(), path, requestTime, summary, 0, e);
            }
            log.warn("[action] 转发异常: {} {} - {}", method, path, e.getMessage());
            return ActionResult.fail(0, null, "调用主系统时发生未知异常，请稍后再试。", ErrorType.SERVER_ERROR);
        } catch (Exception e) {
            spanHttpStatus = 0;
            spanStatusText = e.getClass().getSimpleName();
            spanErrorMessage = e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage();
            log.warn("[action] 转发异常: {} {} - {}", method, path, e.getMessage());
            return ActionResult.fail(0, null, "调用主系统时发生未知异常，请稍后再试。", ErrorType.SERVER_ERROR);
        } finally {
            recordHttpSpan(path, query, token, tenantId, method, body, attemptNo,
                    spanStartedAt, System.currentTimeMillis(), spanHttpStatus, spanStatusText,
                    spanRespHeadersJson, spanRespBody, spanSuccess, spanErrorMessage);
        }
    }

    /**
     * 链路追踪块 2：把本次 HTTP 尝试旁路写入 agentx_trace_http_span。
     * <ul>
     *   <li>无 {@link TraceSpanStore}（单测构造路径）或不在工具执行线程（{@link TraceSpanContext#current()} 为 null）→ 不写；</li>
     *   <li>请求头统一走 {@link TraceSpanStore#maskHeadersJson}：token 明文绝不落库；</li>
     *   <li>任何异常自吞（debug），绝不改变业务返回值 / 重试 / 异常抛出语义。</li>
     * </ul>
     */
    private void recordHttpSpan(String path, Map<String, String> query, String token, Long tenantId,
                               HttpMethod method, Object body, int attemptNo,
                               long startedAt, long endedAt, Integer httpStatus, String statusText,
                               String respHeadersJson, String respBody, boolean success, String errorMessage) {
        TraceSpanStore store = this.traceSpanStore;
        if (store == null) {
            return;
        }
        try {
            TraceSpanContext.Info ctx = TraceSpanContext.current();
            if (ctx == null) {
                return;
            }
            String reqBody = null;
            if (body != null) {
                try {
                    reqBody = mapper.writeValueAsString(body);
                } catch (Exception e) {
                    reqBody = String.valueOf(body);
                }
            }
            Map<String, String> reqHeaders = new LinkedHashMap<>();
            reqHeaders.put("Authorization", "Bearer " + token);
            if (tenantId != null) {
                reqHeaders.put("tenant-id", String.valueOf(tenantId));
            }
            reqHeaders.put("Accept", MediaType.APPLICATION_JSON_VALUE);
            if (body != null) {
                reqHeaders.put("Content-Type", MediaType.APPLICATION_JSON_VALUE);
            }
            String queryJson = null;
            if (query != null && !query.isEmpty()) {
                try {
                    queryJson = mapper.writeValueAsString(query);
                } catch (Exception e) {
                    queryJson = String.valueOf(query);
                }
            }
            store.saveHttpSpan(new TraceSpanStore.HttpSpanRecord(
                    ctx.conversationId(), ctx.sessionId(), ctx.toolCallId(), ctx.agentCode(),
                    attemptNo, method.name(), fullUrl(path, query), basePath + path, queryJson,
                    TraceSpanStore.maskHeadersJson(reqHeaders), reqBody, false,
                    httpStatus, statusText, respHeadersJson, respBody, false,
                    startedAt, endedAt, Math.max(0L, endedAt - startedAt), success, errorMessage));
        } catch (Exception e) {
            log.debug("[action] HTTP Span 采集失败（旁路自吞）: {} {}", method, path, e);
        }
    }

    /** 完整请求 URL = baseUrl + path + query（与 RestClient 实际请求同源） */
    private String fullUrl(String path, Map<String, String> query) {
        UriComponentsBuilder builder = UriComponentsBuilder.fromUriString(baseUrl).path(path);
        if (query != null) {
            query.forEach((k, v) -> {
                if (k != null && v != null) {
                    builder.queryParam(k, v);
                }
            });
        }
        return builder.build().toUriString();
    }

    /** 响应头 JSON（脱敏后；取不到返回 null） */
    private String headersToJson(HttpHeaders headers) {
        if (headers == null || headers.isEmpty()) {
            return null;
        }
        Map<String, String> flat = new LinkedHashMap<>();
        headers.forEach((name, values) -> flat.put(name, String.join(", ", values)));
        return TraceSpanStore.maskHeadersJson(flat);
    }

    /**
     * 精细区分连接未建立（确定未发送）vs 已发送但结果未知（ReadTimeout / 断流 / 连接重置）。
     */
    public static boolean isUnknownOutcomeCause(Throwable t) {
        Throwable cur = t;
        while (cur != null) {
            // 连接建立前即失败（DNS / 路由不可达 / 连接拒绝 / TLS 握手失败）：请求确定未发出
            if (cur instanceof ConnectException
                    || cur instanceof UnknownHostException
                    || cur instanceof NoRouteToHostException
                    || cur instanceof SSLHandshakeException) {
                return false;
            }
            if (cur instanceof SocketTimeoutException ste) {
                String msg = ste.getMessage();
                if (msg != null && msg.toLowerCase().contains("connect timed out")) {
                    return false;
                }
                return true;
            }
            if (cur instanceof EOFException || cur instanceof SocketException) {
                return true;
            }
            if (cur instanceof IOException ioe) {
                String msg = ioe.getMessage();
                if (msg != null) {
                    String lower = msg.toLowerCase();
                    if (lower.contains("connect") || lower.contains("handshake") || lower.contains("unknown host")) {
                        return false;
                    }
                }
                return true;
            }
            cur = cur.getCause();
        }
        return false;
    }

    private static String summarizeNetworkError(Throwable t) {
        Throwable root = t;
        while (root.getCause() != null) {
            root = root.getCause();
        }
        String msg = root.getMessage();
        return root.getClass().getSimpleName() + (msg != null && !msg.isBlank() ? ": " + msg : "");
    }

    private void applyAuthHeaders(HttpHeaders headers, String token, Long tenantId) {
        headers.setBearerAuth(token);
        if (tenantId != null) {
            headers.set("tenant-id", String.valueOf(tenantId));
        }
        headers.setAccept(List.of(MediaType.APPLICATION_JSON));
    }

    /** CommonResult {code,msg,data} 解析：code=0 成功；401/403/其他分类映射 */
    private ActionResult parseCommonResult(int httpStatus, String json) {
        if (json == null || json.isBlank()) {
            return ActionResult.fail(httpStatus, null, "主系统返回空响应。", ErrorType.SERVER_ERROR);
        }
        try {
            JsonNode node = mapper.readTree(json);
            int code = node.path("code").asInt(-1);
            String msg = node.path("msg").asText("");
            if (code == 0 && httpStatus < 400) {
                return ActionResult.ok(httpStatus, node.path("data"));
            }
            return ActionResult.fail(httpStatus, code, bizMessage(code, msg), mapErrorType(code));
        } catch (Exception e) {
            return ActionResult.fail(httpStatus, null,
                    "主系统响应格式异常（无法解析），请稍后再试。", ErrorType.SERVER_ERROR);
        }
    }

    /** 尽力从响应体提取 msg（不要求是合法 CommonResult） */
    private String extractMsg(String json) {
        try {
            JsonNode node = mapper.readTree(json);
            String msg = node.path("msg").asText(null);
            return (msg == null || msg.isBlank()) ? null : msg;
        } catch (Exception e) {
            return null;
        }
    }

    /** code → 错误分类（对齐 yudao GlobalErrorCodeConstants） */
    private static ErrorType mapErrorType(int code) {
        if (code == 401) {
            return ErrorType.AUTH_EXPIRED;
        }
        if (code == 403) {
            return ErrorType.NO_PERMISSION;
        }
        return ErrorType.BIZ_ERROR;
    }

    /** code + 主后端 msg → 面向 LLM 的话术（401/403 固定话术，其余透出 msg） */
    private static String bizMessage(int code, String mainMsg) {
        String safeMsg = (mainMsg == null || mainMsg.isBlank()) ? "（主系统未返回原因）" : mainMsg;
        return switch (code) {
            case 401 -> "登录已过期或登录态无效，请引导用户重新登录后再试。";
            case 403 -> "您没有执行该操作的权限。如需开通，请联系管理员在主平台配置后再试。";
            default -> "主系统返回错误（code=" + code + "）：" + safeMsg;
        };
    }
}
