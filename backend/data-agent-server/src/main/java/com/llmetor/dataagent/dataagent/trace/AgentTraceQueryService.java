package com.llmetor.dataagent.dataagent.trace;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.llmetor.dataagent.auth.service.HuaxiAuthService;
import com.llmetor.dataagent.dataagent.monitor.MonitorQueryService;
import com.llmetor.dataagent.dataagent.monitor.dto.PageResult;
import com.llmetor.dataagent.dataagent.monitor.dto.RoundDetailVO;
import com.llmetor.dataagent.dataagent.trace.dto.AgentTraceVOs.ApiSpan;
import com.llmetor.dataagent.dataagent.trace.dto.AgentTraceVOs.Breakdown;
import com.llmetor.dataagent.dataagent.trace.dto.AgentTraceVOs.DeltaMessage;
import com.llmetor.dataagent.dataagent.trace.dto.AgentTraceVOs.SessionTraceDetail;
import com.llmetor.dataagent.dataagent.trace.dto.AgentTraceVOs.SubAgentTrace;
import com.llmetor.dataagent.dataagent.trace.dto.AgentTraceVOs.TimingBars;
import com.llmetor.dataagent.dataagent.trace.dto.AgentTraceVOs.TraceConversationItem;
import com.llmetor.dataagent.dataagent.trace.dto.AgentTraceVOs.TraceRound;
import com.llmetor.dataagent.dataagent.trace.dto.AgentTraceVOs.TraceSessionItem;
import com.llmetor.dataagent.dataagent.trace.dto.AgentTraceVOs.TraceStep;
import com.llmetor.dataagent.dataagent.trace.dto.AgentTraceVOs.TraceSubAgentItem;
import com.llmetor.dataagent.dataagent.trace.dto.AgentTraceVOs.UserStep;
import lombok.extern.slf4j.Slf4j;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

import javax.sql.DataSource;
import java.sql.Timestamp;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * 独立链路追踪查询服务（计划 §2.2 / 块 3）：只读组装「四张监控表 + 两张 Span 表」，
 * 面向 /api/traces/* 提供会话列表、单次提问完整链路、单轮完整上下文。
 *
 * <p>读模式：DataSource 自建 JdbcTemplate 直查（同 MonitorQueryService），全部只读、无任何写库。
 *
 * <p>关键口径：
 * <ul>
 *   <li>工具 Span 合并：同 tool_call_id 多条（HITL 挂起 + 恢复重放）→ startedAt 取最早、
 *       endedAt 取最晚、durationMs 重算，success/errorMessage 取最晚一条；</li>
 *   <li>错误逐层冒泡：轮次 = LLM 失败 + 工具自身失败 + 工具内 API 失败 + 子智能体内部错误；</li>
 *   <li>无 Span 老数据：轮次步骤照常渲染，工具节点 timing 数值字段为 null（前端显示「—」）。</li>
 * </ul>
 */
@Slf4j
@Service
public class AgentTraceQueryService {

    private static final DateTimeFormatter TS = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss.SSS");
    private static final ObjectMapper MAPPER = new ObjectMapper();
    /** 增量消息单条内容上限（超限截断，与 MonitorQueryService 同口径） */
    private static final int DELTA_CONTENT_CAP = 100_000;
    /** 子智能体递归最大层数（正常只有一层；防御脏数据成环） */
    private static final int MAX_SUB_DEPTH = 3;

    /** 40301：无权查看他人会话的执行链路（HTTP 403） */
    public static final String MSG_FORBIDDEN = "无权查看他人会话的执行链路";
    /** 40401：提问记录不存在（HTTP 404） */
    public static final String MSG_NOT_FOUND = "提问记录不存在";

    private final JdbcTemplate jdbc;
    private final MonitorQueryService monitorQueryService;
    private final HuaxiAuthService authService;

    public AgentTraceQueryService(DataSource dataSource,
                                  MonitorQueryService monitorQueryService,
                                  HuaxiAuthService authService) {
        // 刻意注入 DataSource 自建 JdbcTemplate（同 MonitorQueryService：避免拿到业务专用 JdbcTemplate）
        this.jdbc = new JdbcTemplate(dataSource);
        this.monitorQueryService = monitorQueryService;
        this.authService = authService;
    }

    // ==================== 异常（Controller 映射 HTTP 403/404） ====================

    /** 提问/轮次不存在 → 40401 */
    public static class TraceNotFoundException extends RuntimeException {
        public TraceNotFoundException(String message) {
            super(message);
        }
    }

    /** 越权 / 未登录 → 40301 */
    public static class TraceAccessDeniedException extends RuntimeException {
        public TraceAccessDeniedException(String message) {
            super(message);
        }
    }

    // ==================== 接口 1：按会话分页查询链路列表 ====================

    /**
     * 会话列表（一行 = 一个会话窗口，展开子行 = 根提问）。
     *
     * <p>权限：管理员查全员；普通用户 SQL 强制拼接 {@code c.user_id = currentUserId}（忽略前端入参）。
     * 排序：会话开始时间降序；无 Span 老会话照常返回（聚合列为 0 / 空数组）。
     */
    public PageResult<TraceConversationItem> conversations(Long currentUserId, String q, String agentCode,
                                                           Boolean hasApi, Boolean hasError, Boolean hasHitl,
                                                           Integer page, Integer size) {
        if (currentUserId == null) {
            throw new TraceAccessDeniedException("未登录或登录已失效");
        }
        int p = page == null || page < 0 ? 0 : page;
        int s = size == null || size <= 0 ? 20 : Math.min(size, 100);
        boolean admin = authService.isAdmin(currentUserId);

        StringBuilder where = new StringBuilder(" WHERE 1=1");
        List<Object> args = new ArrayList<>();
        if (!admin) {
            where.append(" AND c.user_id = ?");
            args.add(String.valueOf(currentUserId));
        }
        if (hasText(agentCode)) {
            appendAgentCodeFilter(where, args, agentCode.trim());
        }
        if (Boolean.TRUE.equals(hasApi)) {
            where.append(" AND EXISTS (SELECT 1 FROM agentx_trace_http_span ha")
                    .append(" WHERE ha.conversation_id = c.conversation_id)");
        }
        if (Boolean.TRUE.equals(hasHitl)) {
            where.append(" AND EXISTS (SELECT 1 FROM agentx_trace_tool_span hh")
                    .append(" WHERE hh.conversation_id = c.conversation_id AND hh.span_type = 'hitl')");
        }
        if (Boolean.TRUE.equals(hasError)) {
            where.append(" AND (c.status = 'error'")
                    .append(" OR EXISTS (SELECT 1 FROM agentx_monitor_session es")
                    .append(" WHERE es.conversation_id = c.conversation_id AND es.status = 'error')")
                    .append(" OR EXISTS (SELECT 1 FROM agentx_trace_tool_span et")
                    .append(" WHERE et.conversation_id = c.conversation_id AND et.success = 0)")
                    .append(" OR EXISTS (SELECT 1 FROM agentx_trace_http_span eh")
                    .append(" WHERE eh.conversation_id = c.conversation_id AND eh.success = 0))");
        }
        if (hasText(q)) {
            appendKeywordFilter(where, args, q.trim());
        }

        Long total = jdbc.queryForObject(
                "SELECT COUNT(*) FROM agentx_monitor_conversation c" + where,
                Long.class, args.toArray());

        List<Object> pageArgs = new ArrayList<>(args);
        pageArgs.add(s);
        pageArgs.add((long) p * s);
        List<Map<String, Object>> convRows = jdbc.queryForList(
                "SELECT c.conversation_id, c.user_id, c.title, c.status, c.prompt_tokens, c.completion_tokens, "
                        + "c.started_at, c.last_active_at, c.created_at "
                        + "FROM agentx_monitor_conversation c" + where
                        + " ORDER BY COALESCE(c.started_at, c.created_at) DESC, c.conversation_id DESC"
                        + " LIMIT ? OFFSET ?",
                pageArgs.toArray());
        return PageResult.of(total == null ? 0L : total, p, s, buildConversationItems(convRows));
    }

    /** agentCode 筛选：会话任一 monitor_session.agent_code 或 Span.agent_code 命中；_none = 仅主路由 */
    private void appendAgentCodeFilter(StringBuilder where, List<Object> args, String agentCode) {
        if ("_none".equalsIgnoreCase(agentCode)) {
            where.append(" AND NOT EXISTS (SELECT 1 FROM agentx_monitor_session s0")
                    .append(" WHERE s0.conversation_id = c.conversation_id AND s0.parent_session_id IS NOT NULL)");
            return;
        }
        where.append(" AND (EXISTS (SELECT 1 FROM agentx_monitor_session sa")
                .append(" WHERE sa.conversation_id = c.conversation_id AND sa.agent_code = ?)")
                .append(" OR EXISTS (SELECT 1 FROM agentx_trace_tool_span ta")
                .append(" WHERE ta.conversation_id = c.conversation_id AND ta.agent_code = ?)")
                .append(" OR EXISTS (SELECT 1 FROM agentx_trace_http_span ha2")
                .append(" WHERE ha2.conversation_id = c.conversation_id AND ha2.agent_code = ?))");
        args.add(agentCode);
        args.add(agentCode);
        args.add(agentCode);
    }

    /** q 模糊匹配：标题 / 会话 ID / 任一提问原文 / 外部 API short_path /（尽力）用户名 */
    private void appendKeywordFilter(StringBuilder where, List<Object> args, String q) {
        String like = "%" + q.toLowerCase(Locale.ROOT) + "%";
        where.append(" AND (LOWER(c.title) LIKE ?")
                .append(" OR LOWER(c.conversation_id) LIKE ?")
                .append(" OR EXISTS (SELECT 1 FROM agentx_monitor_session qs")
                .append(" WHERE qs.conversation_id = c.conversation_id AND LOWER(qs.question) LIKE ?)")
                .append(" OR EXISTS (SELECT 1 FROM agentx_trace_http_span qh")
                .append(" WHERE qh.conversation_id = c.conversation_id AND LOWER(qh.short_path) LIKE ?)");
        args.add(like);
        args.add(like);
        args.add(like);
        args.add(like);
        List<Long> nameMatchedUserIds = resolveUserIdsByName(like);
        if (!nameMatchedUserIds.isEmpty()) {
            where.append(" OR c.user_id IN (").append(placeholders(nameMatchedUserIds.size())).append(")");
            nameMatchedUserIds.forEach(id -> args.add(String.valueOf(id)));
        }
        where.append(")");
    }

    /** 用户名模糊命中用户 ID（system_users 不存在/异常时静默跳过，绝不阻断查询） */
    private List<Long> resolveUserIdsByName(String like) {
        try {
            return jdbc.queryForList(
                    "SELECT id FROM system_users WHERE LOWER(COALESCE(nickname, '')) LIKE ?"
                            + " OR LOWER(COALESCE(username, '')) LIKE ?",
                    Long.class, like, like);
        } catch (Exception e) {
            log.debug("[agent-trace] system_users 不可用，跳过用户名匹配: {}", e.getMessage());
            return List.of();
        }
    }

    /** 批量组装会话行（一次取数，避免 N+1） */
    private List<TraceConversationItem> buildConversationItems(List<Map<String, Object>> convRows) {
        if (convRows.isEmpty()) {
            return List.of();
        }
        List<String> convIds = convRows.stream().map(r -> str(r.get("conversation_id"))).toList();
        String in = placeholders(convIds.size());

        List<Map<String, Object>> sessionRows = jdbc.queryForList(
                "SELECT conversation_id, session_id, seq, user_id, question, status, rounds, "
                        + "prompt_tokens, completion_tokens, duration_ms, first_error, "
                        + "created_at, completed_at, agent_code, parent_session_id, parent_tool_call_id "
                        + "FROM agentx_monitor_session WHERE conversation_id IN (" + in + ") "
                        + "ORDER BY conversation_id, seq, id",
                convIds.toArray());
        List<Map<String, Object>> toolSpans = jdbc.queryForList(
                "SELECT conversation_id, session_id, agent_code, span_type, tool_name, duration_ms, success, "
                        + "error_message, started_at FROM agentx_trace_tool_span "
                        + "WHERE conversation_id IN (" + in + ") ORDER BY id ASC",
                convIds.toArray());
        List<Map<String, Object>> httpSpans = jdbc.queryForList(
                "SELECT conversation_id, session_id, agent_code, duration_ms, success, error_message "
                        + "FROM agentx_trace_http_span WHERE conversation_id IN (" + in + ") ORDER BY id ASC",
                convIds.toArray());
        Map<String, Long> llmMsByConv = new HashMap<>();
        for (Map<String, Object> row : jdbc.queryForList(
                "SELECT conversation_id, SUM(COALESCE(duration_ms, 0)) AS llm_ms FROM agentx_monitor_trace "
                        + "WHERE conversation_id IN (" + in + ") GROUP BY conversation_id",
                convIds.toArray())) {
            llmMsByConv.put(str(row.get("conversation_id")), longVal(row.get("llm_ms")));
        }

        Map<String, List<Map<String, Object>>> sessionsByConv = groupBy(sessionRows, "conversation_id");
        Map<String, List<Map<String, Object>>> toolByConv = groupBy(toolSpans, "conversation_id");
        Map<String, List<Map<String, Object>>> httpByConv = groupBy(httpSpans, "conversation_id");
        Map<String, String> userNames = resolveUserNames(convRows);

        List<TraceConversationItem> items = new ArrayList<>(convRows.size());
        for (Map<String, Object> c : convRows) {
            String convId = str(c.get("conversation_id"));
            List<Map<String, Object>> convSessions = sessionsByConv.getOrDefault(convId, List.of());
            List<Map<String, Object>> roots = convSessions.stream()
                    .filter(r -> str(r.get("parent_session_id")).isBlank()).toList();
            List<Map<String, Object>> subs = convSessions.stream()
                    .filter(r -> !str(r.get("parent_session_id")).isBlank()).toList();
            List<Map<String, Object>> convTools = toolByConv.getOrDefault(convId, List.of());
            List<Map<String, Object>> convApis = httpByConv.getOrDefault(convId, List.of());

            // 子会话轮数按父会话汇总（根提问行 subRounds）
            Map<String, Integer> subRoundsByParent = new HashMap<>();
            for (Map<String, Object> sub : subs) {
                subRoundsByParent.merge(str(sub.get("parent_session_id")), intVal(sub.get("rounds")), Integer::sum);
            }
            // 会话（含其子会话）→ 根提问归属，用于根提问行 apiCount/errorCount
            Map<String, String> rootOfSession = new HashMap<>();
            for (Map<String, Object> root : roots) {
                rootOfSession.put(str(root.get("session_id")), str(root.get("session_id")));
            }
            for (Map<String, Object> sub : subs) {
                rootOfSession.put(str(sub.get("session_id")), str(sub.get("parent_session_id")));
            }
            Map<String, int[]> apiErrByRoot = new HashMap<>();
            for (Map<String, Object> h : convApis) {
                String rootId = rootOfSession.getOrDefault(str(h.get("session_id")), str(h.get("session_id")));
                int[] v = apiErrByRoot.computeIfAbsent(rootId, k -> new int[2]);
                v[0]++;
                if (!truthy(h.get("success"))) {
                    v[1]++;
                }
            }
            for (Map<String, Object> t : convTools) {
                if (truthy(t.get("success"))) {
                    continue;
                }
                String rootId = rootOfSession.getOrDefault(str(t.get("session_id")), str(t.get("session_id")));
                apiErrByRoot.computeIfAbsent(rootId, k -> new int[2])[1]++;
            }

            List<TraceSessionItem> sessionItems = new ArrayList<>(roots.size());
            for (Map<String, Object> root : roots) {
                String sid = str(root.get("session_id"));
                int[] apiErr = apiErrByRoot.getOrDefault(sid, new int[2]);
                sessionItems.add(new TraceSessionItem(
                        sid, intVal(root.get("seq")), str(root.get("question")), str(root.get("status")),
                        intVal(root.get("rounds")),
                        subRoundsByParent.getOrDefault(sid, 0),
                        apiErr[0], apiErr[1],
                        longVal(root.get("duration_ms")),
                        longVal(root.get("prompt_tokens")), longVal(root.get("completion_tokens")),
                        formatTs(ts(root.get("created_at"))), formatTs(ts(root.get("completed_at")))));
            }

            List<TraceSubAgentItem> subAgents = buildSubAgentItems(subs, convTools, convApis);

            long llmMs = llmMsByConv.getOrDefault(convId, 0L);
            long toolMs = 0L;
            long apiMs = 0L;
            long hitlMs = 0L;
            int toolCount = 0;
            int apiCount = 0;
            int errorCount = 0;
            int hitlCount = 0;
            String firstSpanError = null;
            for (Map<String, Object> t : convTools) {
                long d = Math.max(0L, longVal(t.get("duration_ms")));
                if ("hitl".equalsIgnoreCase(str(t.get("span_type")))) {
                    hitlMs += d;
                    hitlCount++;
                } else {
                    toolMs += d;
                    toolCount++;
                }
                if (!truthy(t.get("success"))) {
                    errorCount++;
                    if (firstSpanError == null) {
                        firstSpanError = blankToNull(str(t.get("error_message")));
                    }
                }
            }
            for (Map<String, Object> h : convApis) {
                apiMs += Math.max(0L, longVal(h.get("duration_ms")));
                apiCount++;
                if (!truthy(h.get("success"))) {
                    errorCount++;
                    if (firstSpanError == null) {
                        firstSpanError = blankToNull(str(h.get("error_message")));
                    }
                }
            }

            String firstError = null;
            for (Map<String, Object> root : roots) {
                if (hasText(str(root.get("first_error")))) {
                    firstError = str(root.get("first_error"));
                    break;
                }
            }
            if (firstError == null) {
                firstError = firstSpanError;
            }

            Timestamp started = ts(c.get("started_at"));
            Timestamp active = ts(c.get("last_active_at"));
            String userId = str(c.get("user_id"));
            items.add(new TraceConversationItem(
                    convId, str(c.get("title")), userId, userNames.get(userId),
                    roots.size(), str(c.get("status")), firstError,
                    formatTs(started), formatTs(active), wallMs(started, active),
                    longVal(c.get("prompt_tokens")), longVal(c.get("completion_tokens")),
                    toolCount, apiCount, errorCount, hitlCount,
                    timingBars(llmMs, toolMs, apiMs, hitlMs),
                    subAgents, sessionItems));
        }
        return items;
    }

    /** 子智能体聚合：按 agent_code 分组（stepCount=子会话轮数，计数来自该 agent 子会话的 Span） */
    private List<TraceSubAgentItem> buildSubAgentItems(List<Map<String, Object>> subs,
                                                       List<Map<String, Object>> convTools,
                                                       List<Map<String, Object>> convApis) {
        if (subs.isEmpty()) {
            return List.of();
        }
        Map<String, Integer> stepByAgent = new LinkedHashMap<>();
        Map<String, Set<String>> sessionsByAgent = new LinkedHashMap<>();
        for (Map<String, Object> sub : subs) {
            String agent = str(sub.get("agent_code"));
            stepByAgent.merge(agent, intVal(sub.get("rounds")), Integer::sum);
            sessionsByAgent.computeIfAbsent(agent, k -> new HashSet<>()).add(str(sub.get("session_id")));
        }
        Map<String, int[]> counters = new LinkedHashMap<>();
        for (Map<String, Object> t : convTools) {
            for (Map.Entry<String, Set<String>> e : sessionsByAgent.entrySet()) {
                if (!e.getValue().contains(str(t.get("session_id")))) {
                    continue;
                }
                int[] v = counters.computeIfAbsent(e.getKey(), k -> new int[3]);
                if ("hitl".equalsIgnoreCase(str(t.get("span_type")))) {
                    v[2]++;
                }
                if (!truthy(t.get("success"))) {
                    v[1]++;
                }
            }
        }
        for (Map<String, Object> h : convApis) {
            for (Map.Entry<String, Set<String>> e : sessionsByAgent.entrySet()) {
                if (!e.getValue().contains(str(h.get("session_id")))) {
                    continue;
                }
                int[] v = counters.computeIfAbsent(e.getKey(), k -> new int[3]);
                v[0]++;
                if (!truthy(h.get("success"))) {
                    v[1]++;
                }
            }
        }
        List<TraceSubAgentItem> out = new ArrayList<>(stepByAgent.size());
        stepByAgent.forEach((agent, steps) -> {
            int[] v = counters.getOrDefault(agent, new int[3]);
            out.add(new TraceSubAgentItem(agent, steps, v[0], v[1], v[2]));
        });
        out.sort((a, b) -> str(a.agentCode()).compareTo(str(b.agentCode())));
        return out;
    }

    /** 批量取用户名（system_users 不存在/异常/非数字 user_id 时置 null，不影响列表） */
    private Map<String, String> resolveUserNames(List<Map<String, Object>> convRows) {
        List<Long> userIds = new ArrayList<>();
        for (Map<String, Object> row : convRows) {
            Long id = longOrNull(str(row.get("user_id")));
            if (id != null && !userIds.contains(id)) {
                userIds.add(id);
            }
        }
        if (userIds.isEmpty()) {
            return Map.of();
        }
        try {
            Map<String, String> out = new HashMap<>();
            for (Map<String, Object> row : jdbc.queryForList(
                    "SELECT id, username, nickname FROM system_users WHERE id IN (" + placeholders(userIds.size()) + ")",
                    userIds.toArray())) {
                String id = str(row.get("id"));
                String display = blankToNull(str(row.get("nickname")));
                if (display == null) {
                    display = blankToNull(str(row.get("username")));
                }
                out.put(id, display);
            }
            return out;
        } catch (Exception e) {
            log.debug("[agent-trace] system_users 不可用，用户名置空: {}", e.getMessage());
            return Map.of();
        }
    }

    // ==================== 接口 2：单次提问完整链路详情 ====================

    /**
     * 单次提问完整链路（主链路分轮 + 子智能体递归分轮 + 工具/API Span 明细）。
     *
     * @throws TraceNotFoundException     提问不存在（40401）
     * @throws TraceAccessDeniedException 非本人且非管理员（40301）
     */
    public SessionTraceDetail sessionDetail(Long currentUserId, String sessionId) {
        Map<String, Object> root = queryRootSession(sessionId);
        if (root == null) {
            throw new TraceNotFoundException(MSG_NOT_FOUND);
        }
        assertCanAccess(currentUserId, str(root.get("user_id")));

        Timestamp created = ts(root.get("created_at"));
        long anchor = created == null ? System.currentTimeMillis() : created.getTime();
        BuiltSession main = buildSessionRounds(sessionId, "root", anchor, 0, new HashSet<>());

        Timestamp completed = ts(root.get("completed_at"));
        Long sessionDuration = longObj(root.get("duration_ms"));
        long durationMs = sessionDuration != null ? Math.max(0L, sessionDuration)
                : wallMs(created, completed);

        return new SessionTraceDetail(
                str(root.get("conversation_id")),
                sessionId,
                intVal(root.get("seq")),
                str(root.get("user_id")),
                str(root.get("question")),
                str(root.get("status")),
                formatTs(created),
                formatTs(completed),
                durationMs,
                longVal(root.get("prompt_tokens")),
                longVal(root.get("completion_tokens")),
                main.rounds().size(),
                main.subRounds(),
                main.apiCount(),
                main.apiErrorCount(),
                main.spanCount() > 0,
                new Breakdown(main.llmMs(), main.toolMs(), main.apiMs(), main.hitlMs()),
                buildUserStep(root, sessionId, anchor),
                main.rounds());
    }

    /** 根提问行（仅 parent_session_id IS NULL；子会话 ID 直接 404） */
    private Map<String, Object> queryRootSession(String sessionId) {
        List<Map<String, Object>> rows = jdbc.queryForList(
                "SELECT conversation_id, session_id, seq, user_id, question, status, rounds, "
                        + "prompt_tokens, completion_tokens, duration_ms, created_at, completed_at "
                        + "FROM agentx_monitor_session WHERE session_id = ? AND parent_session_id IS NULL",
                sessionId);
        return rows.isEmpty() ? null : rows.get(0);
    }

    /** 提问起点（❓ 收到用户提问）：增量消息取首轮 INPUT 全量（与 MonitorQueryService.user 事件同口径） */
    private UserStep buildUserStep(Map<String, Object> root, String sessionId, long anchorMs) {
        Timestamp created = ts(root.get("created_at"));
        long startMs = created == null ? anchorMs : created.getTime();
        List<Map<String, Object>> first = jdbc.queryForList(
                "SELECT t.created_at, t.duration_ms, p.input_data FROM agentx_monitor_trace t "
                        + "LEFT JOIN agentx_trace_payload p ON p.trace_id = t.id "
                        + "WHERE t.session_id = ? ORDER BY t.round ASC, t.id ASC LIMIT 1",
                sessionId);
        long endMs = startMs;
        List<DeltaMessage> deltas = List.of();
        if (!first.isEmpty()) {
            Map<String, Object> row = first.get(0);
            Timestamp traceEnd = ts(row.get("created_at"));
            endMs = traceEnd == null ? startMs : traceEnd.getTime();
            List<Map<String, Object>> msgs = parseMessages(str(row.get("input_data")));
            deltas = deltaMessages(msgs, 0);
        }
        long duration = Math.max(0L, endMs - startMs);
        return new UserStep(
                sessionId + "-user", formatTs(startMs), formatTs(endMs), 0L, duration,
                str(root.get("question")), deltas);
    }

    /**
     * 组装一次会话（主/子复用）的全部轮次与聚合：主链路 scope=root，子智能体 scope=sub。
     * 递归处理子会话（按 parent_tool_call_id 挂到委派工具位）。
     */
    private BuiltSession buildSessionRounds(String sessionId, String scope, long anchorMs,
                                            int depth, Set<String> visited) {
        if (depth > MAX_SUB_DEPTH || !visited.add(sessionId)) {
            log.warn("[agent-trace] 子会话递归超限/成环，跳过: sessionId={}, depth={}", sessionId, depth);
            return BuiltSession.EMPTY;
        }
        List<Map<String, Object>> traceRows = jdbc.queryForList(
                "SELECT id, session_id, round, round_type, prompt_tokens, completion_tokens, duration_ms, "
                        + "think_duration_ms, success, error_message, created_at "
                        + "FROM agentx_monitor_trace WHERE session_id = ? ORDER BY round ASC, id ASC",
                sessionId);
        if (traceRows.isEmpty()) {
            return BuiltSession.EMPTY;
        }
        Map<Long, Map<String, Object>> payloads = loadPayloads(traceRows);
        List<Map<String, Object>> spanRows = jdbc.queryForList(
                "SELECT id, tool_call_id, span_type, tool_name, started_at, ended_at, duration_ms, success, error_message "
                        + "FROM agentx_trace_tool_span WHERE session_id = ? ORDER BY started_at ASC, id ASC",
                sessionId);
        Map<String, SpanAgg> spansByCall = mergeSpansByCall(spanRows);
        List<Map<String, Object>> httpRows = jdbc.queryForList(
                "SELECT id, tool_call_id, attempt_no, method, url, short_path, query_json, req_headers_json, "
                        + "req_body, req_truncated, http_status, status_text, resp_headers_json, resp_body, "
                        + "resp_truncated, started_at, ended_at, duration_ms, success, error_message "
                        + "FROM agentx_trace_http_span WHERE session_id = ? "
                        + "ORDER BY tool_call_id, attempt_no ASC, started_at ASC",
                sessionId);
        Map<String, List<Map<String, Object>>> httpByCall = groupBy(httpRows, "tool_call_id");

        List<Map<String, Object>> childRows = jdbc.queryForList(
                "SELECT session_id, agent_code, question, status, parent_tool_call_id, rounds, "
                        + "prompt_tokens, completion_tokens, created_at, completed_at "
                        + "FROM agentx_monitor_session WHERE parent_session_id = ? ORDER BY created_at ASC, id ASC",
                sessionId);
        Map<String, Map<String, Object>> childByCall = new LinkedHashMap<>();
        for (Map<String, Object> child : childRows) {
            String ptc = str(child.get("parent_tool_call_id"));
            if (!ptc.isBlank()) {
                childByCall.putIfAbsent(ptc, child);
            }
        }

        int n = traceRows.size();
        List<List<Map<String, Object>>> msgsByRound = new ArrayList<>(n);
        List<List<ToolCallDef>> callsByRound = new ArrayList<>(n);
        List<String> textOutByRound = new ArrayList<>(n);
        List<String> thinkByRound = new ArrayList<>(n);
        for (Map<String, Object> row : traceRows) {
            Map<String, Object> payload = payloads.get(((Number) row.get("id")).longValue());
            msgsByRound.add(parseMessages(payload == null ? null : str(payload.get("input_data"))));
            JsonNode outNode = parseJsonObject(payload == null ? null : str(payload.get("output_data")));
            callsByRound.add(extractToolCalls(outNode));
            textOutByRound.add(outNode == null
                    ? (payload == null ? null : blankToNull(str(payload.get("output_data"))))
                    : blankToNull(outNode.path("content").asText(null)));
            thinkByRound.add(payload == null ? null : blankToNull(str(payload.get("think"))));
        }

        List<TraceRound> rounds = new ArrayList<>(n);
        long llmMs = 0L;
        long toolMs = 0L;
        long apiMs = 0L;
        long hitlMs = 0L;
        int totalError = 0;
        int subRounds = 0;
        int toolCount = 0;
        int apiCount = 0;
        int hitlCount = 0;
        int apiErrorCount = 0;

        for (int i = 0; i < n; i++) {
            Map<String, Object> row = traceRows.get(i);
            boolean llmSuccess = truthy(row.get("success"));
            long roundDur = Math.max(0L, longVal(row.get("duration_ms")));
            llmMs += roundDur;
            Timestamp traceEndTs = ts(row.get("created_at"));
            long roundEndMs = traceEndTs == null ? anchorMs : traceEndTs.getTime();
            long roundStartMs = Math.max(0L, roundEndMs - roundDur);
            if (roundStartMs < anchorMs) {
                // 不早于链路起点（防跨天/时钟误差导致瀑布条越界）
                roundStartMs = anchorMs;
            }
            int roundNo = intVal(row.get("round"));
            List<ToolCallDef> calls = callsByRound.get(i);
            String textOut = textOutByRound.get(i);
            boolean isAnswer = calls.isEmpty() && i == n - 1 && textOut != null;
            String llmType = isAnswer ? "answer" : "llm";

            List<TraceStep> steps = new ArrayList<>(1 + calls.size());
            int roundError = llmSuccess ? 0 : 1;
            String llmSummary = isAnswer
                    ? "生成最终回答" + (textOut == null ? "" : "（" + textOut.length() + " 字）")
                    : "模型决策：调用 " + calls.size() + " 个工具"
                    + (calls.isEmpty() ? "" : "（" + callNames(calls) + "）");
            steps.add(new TraceStep(
                    sessionId + "-r" + roundNo + "-" + llmType, llmType, null, null,
                    isAnswer ? "最终回答" : "模型决策", llmSummary,
                    formatTs(roundStartMs), formatTs(roundEndMs),
                    roundStartMs - anchorMs, roundEndMs - anchorMs, roundDur,
                    llmSuccess ? "ok" : "error", null, null, 0, List.of(),
                    ((Number) row.get("id")).longValue(),
                    textOut, thinkByRound.get(i), longVal(row.get("prompt_tokens")),
                    longVal(row.get("completion_tokens")), llmSuccess, blankToNull(str(row.get("error_message"))),
                    null));

            List<Map<String, Object>> nextMsgs = i + 1 < n ? msgsByRound.get(i + 1) : List.of();
            for (int ci = 0; ci < calls.size(); ci++) {
                ToolCallDef call = calls.get(ci);
                String callId = call.id();
                String result = findToolResult(nextMsgs, callId);
                SpanAgg span = callId == null ? null : spansByCall.get(callId);
                List<Map<String, Object>> callHttp = callId == null ? List.of()
                        : httpByCall.getOrDefault(callId, List.of());
                ApiBuild apiBuild = buildApiSpans(callHttp, anchorMs);
                Map<String, Object> child = callId == null ? null : childByCall.get(callId);
                boolean hitl = span != null && "hitl".equalsIgnoreCase(span.spanType());
                String type = child != null ? "subagent" : (hitl ? "hitl" : "tool");

                long stepStartMs = span != null ? Math.max(0L, span.startedAt())
                        : (roundEndMs >= anchorMs ? roundEndMs : anchorMs);
                long stepEndMs = span != null ? Math.max(stepStartMs, span.endedAt()) : stepStartMs;
                Long stepStartOffset = span != null ? stepStartMs - anchorMs : (roundEndMs - anchorMs);
                Long stepEndOffset = span != null ? stepEndMs - anchorMs : null;
                Long stepDuration = span != null ? Math.max(0L, stepEndMs - stepStartMs) : null;

                SubAgentTrace sub = null;
                int subErrors = 0;
                boolean subFailed = false;
                if (child != null) {
                    String childSessionId = str(child.get("session_id"));
                    Timestamp childStart = ts(child.get("created_at"));
                    Timestamp childEnd = ts(child.get("completed_at"));
                    long childStartMs = childStart == null ? stepStartMs : childStart.getTime();
                    long childEndMs = childEnd == null ? stepEndMs : childEnd.getTime();
                    BuiltSession built = buildSessionRounds(childSessionId, "sub", anchorMs, depth + 1, visited);
                    subRounds += built.rounds().size();
                    llmMs += built.llmMs();
                    toolMs += built.toolMs();
                    apiMs += built.apiMs();
                    hitlMs += built.hitlMs();
                    toolCount += built.toolCount();
                    apiCount += built.apiCount();
                    hitlCount += built.hitlCount();
                    apiErrorCount += built.apiErrorCount();
                    subErrors = built.errorCount();
                    subFailed = (span != null && !span.success()) || subErrors > 0;
                    sub = new SubAgentTrace(
                            childSessionId, str(child.get("agent_code")), str(child.get("question")),
                            str(child.get("status")), formatTs(childStartMs), formatTs(childEndMs),
                            childStartMs - anchorMs, Math.max(0L, childEndMs - childStartMs),
                            built.rounds().size(), built.toolCount(), built.apiCount(), built.errorCount(),
                            built.hitlCount(), longVal(child.get("prompt_tokens")),
                            longVal(child.get("completion_tokens")), miniPills(built),
                            call.arguments(), result, built.rounds());
                }
                String status = resolveStepStatus(type, hitl, span, result, subErrors, subFailed);
                String verb = StepSummaryExtractor.verb(call.name());
                String summary = resolveSummary(type, call.name(), call.arguments(), result,
                        apiBuild.firstMethod(), apiBuild.firstShortPath(), apiBuild.lastStatus(),
                        apiBuild.spans().size(), apiBuild.errorCount(),
                        child == null ? null : str(child.get("agent_code")),
                        child == null ? null : str(child.get("question")));

                // 错误冒泡：工具自身失败（一次）+ 工具内 API 失败 + 子智能体内部错误
                int toolOwnFailure;
                if ("subagent".equals(type)) {
                    toolOwnFailure = (span != null && !span.success()) ? 1 : 0;
                } else if (span != null) {
                    toolOwnFailure = span.success() ? 0 : 1;
                } else {
                    toolOwnFailure = "error".equals(status) ? 1 : 0;
                }
                roundError += apiBuild.errorCount() + toolOwnFailure + subErrors;
                if (!"hitl".equals(type)) {
                    toolCount++;
                }
                if (hitl) {
                    hitlCount++;
                }

                steps.add(new TraceStep(
                        sessionId + "-r" + roundNo + "-tool-" + ci, type, callId, call.name(),
                        verb, summary, formatTs(stepStartMs), formatTs(stepEndMs),
                        stepStartOffset, stepEndOffset, stepDuration, status,
                        call.arguments(), result, apiBuild.errorCount(), apiBuild.spans(),
                        null,
                        null, null, null, null, span == null ? null : span.success(),
                        span == null ? null : span.errorMessage(), sub));
            }

            totalError += roundError;
            rounds.add(new TraceRound(roundNo, scope + "-round-" + roundNo,
                    roundTitle(roundNo, isAnswer, calls.size()), formatTs(roundStartMs), formatTs(roundEndMs),
                    roundStartMs - anchorMs, roundEndMs - anchorMs, roundDur,
                    longVal(row.get("prompt_tokens")), longVal(row.get("completion_tokens")),
                    roundError, steps));
        }

        // Span 只贡献耗时桶（工具/人工计数按轮内步骤统计，避免同一次调用被重复计数）
        for (SpanAgg span : spansByCall.values()) {
            long d = Math.max(0L, span.endedAt() - span.startedAt());
            if ("hitl".equalsIgnoreCase(span.spanType())) {
                hitlMs += d;
            } else {
                toolMs += d;
            }
        }
        for (Map<String, Object> h : httpRows) {
            apiMs += Math.max(0L, longVal(h.get("duration_ms")));
            apiCount++;
            if (!truthy(h.get("success"))) {
                apiErrorCount++;
            }
        }

        return new BuiltSession(rounds, n, subRounds, llmMs, toolMs, apiMs, hitlMs,
                toolCount, apiCount, hitlCount, totalError, apiErrorCount, spanRows.size());
    }

    /** 一次会话组装结果（主/子复用）：轮次 + 累计耗时 + 各类计数 */
    private record BuiltSession(List<TraceRound> rounds, int roundCount, int subRounds,
                                long llmMs, long toolMs, long apiMs, long hitlMs,
                                int toolCount, int apiCount, int hitlCount,
                                int errorCount, int apiErrorCount, int spanCount) {
        static final BuiltSession EMPTY = new BuiltSession(List.of(), 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0);
    }

    /** 合并后的工具 Span（同 tool_call_id 多条：窗口取最早→最晚，成功口径取最晚一条） */
    private record SpanAgg(String toolCallId, String spanType, long startedAt, long endedAt,
                           boolean success, String errorMessage) {
    }

    /** API Span 列表 + 首行/末行摘要信息（供工具节点 summary 使用） */
    private record ApiBuild(List<ApiSpan> spans, int errorCount, String firstMethod,
                            String firstShortPath, Integer lastStatus) {
        static final ApiBuild EMPTY = new ApiBuild(List.of(), 0, null, null, null);
    }

    /** LLM 决策里的工具调用定义 */
    private record ToolCallDef(String id, String name, String arguments) {
    }

    /**
     * 工具 Span 合并（块 1 口径）：startedAt 取最早、endedAt 取最晚、duration 重算，
     * success/errorMessage 取 endedAt 最大的那条（同刻取 startedAt 最大，再同取 id 最大）。
     */
    private Map<String, SpanAgg> mergeSpansByCall(List<Map<String, Object>> rows) {
        Map<String, List<Map<String, Object>>> byCall = groupBy(rows, "tool_call_id");
        Map<String, SpanAgg> out = new LinkedHashMap<>();
        byCall.forEach((callId, list) -> {
            if (callId.isBlank()) {
                return;
            }
            long start = Long.MAX_VALUE;
            long end = Long.MIN_VALUE;
            Map<String, Object> latest = null;
            for (Map<String, Object> row : list) {
                long s = tsMillis(row.get("started_at"));
                long e = tsMillis(row.get("ended_at"));
                start = Math.min(start, s);
                end = Math.max(end, e);
                if (latest == null || isLaterSpan(row, latest)) {
                    latest = row;
                }
            }
            if (latest == null) {
                return;
            }
            out.put(callId, new SpanAgg(callId, str(latest.get("span_type")), start, Math.max(start, end),
                    truthy(latest.get("success")), blankToNull(str(latest.get("error_message")))));
        });
        return out;
    }

    /** 判断 Span 行是否比当前 latest 更晚：endedAt 最大 → startedAt 最大 → id 最大（确定性兜底） */
    private static boolean isLaterSpan(Map<String, Object> row, Map<String, Object> latest) {
        long ended = tsMillis(row.get("ended_at"));
        long latestEnded = tsMillis(latest.get("ended_at"));
        if (ended != latestEnded) {
            return ended > latestEnded;
        }
        long started = tsMillis(row.get("started_at"));
        long latestStarted = tsMillis(latest.get("started_at"));
        if (started != latestStarted) {
            return started > latestStarted;
        }
        return longVal(row.get("id")) > longVal(latest.get("id"));
    }

    /** HTTP Span 行 → ApiSpan 列表（按 attempt 升序；时间偏移相对链路起点） */
    private ApiBuild buildApiSpans(List<Map<String, Object>> rows, long anchorMs) {
        if (rows.isEmpty()) {
            return ApiBuild.EMPTY;
        }
        List<ApiSpan> spans = new ArrayList<>(rows.size());
        int errors = 0;
        for (Map<String, Object> row : rows) {
            boolean ok = truthy(row.get("success"));
            if (!ok) {
                errors++;
            }
            long start = tsMillis(row.get("started_at"));
            long end = tsMillis(row.get("ended_at"));
            Integer httpStatus = intObj(row.get("http_status"));
            spans.add(new ApiSpan(
                    str(row.get("id")), intVal(row.get("attempt_no")), str(row.get("method")), str(row.get("url")),
                    str(row.get("short_path")), str(row.get("query_json")), str(row.get("req_headers_json")),
                    str(row.get("req_body")), intVal(row.get("req_truncated")) == 1,
                    httpStatus, blankToNull(str(row.get("status_text"))), str(row.get("resp_headers_json")),
                    str(row.get("resp_body")), intVal(row.get("resp_truncated")) == 1,
                    formatTs(start), formatTs(end), start - anchorMs, Math.max(0L, longVal(row.get("duration_ms"))),
                    ok ? "ok" : "error", blankToNull(str(row.get("error_message")))));
        }
        Map<String, Object> first = rows.get(0);
        Map<String, Object> last = rows.get(rows.size() - 1);
        return new ApiBuild(spans, errors, str(first.get("method")), str(first.get("short_path")),
                intObj(last.get("http_status")));
    }

    /** 工具节点状态：hitl 固定 hitl；subagent/普通工具看 Span 成功与子智能体错误 */
    private static String resolveStepStatus(String type, boolean hitl, SpanAgg span, String result,
                                            int subErrors, boolean subFailed) {
        if ("subagent".equals(type)) {
            return subFailed ? "error" : "ok";
        }
        if (hitl) {
            return "hitl";
        }
        if (span != null) {
            return span.success() ? "ok" : "error";
        }
        // 无 Span 老数据：按工具结果文本兜底判定
        return result != null && !resultOk(result) ? "error" : "ok";
    }

    /** 工具节点摘要分派：子智能体 > HITL > 外部 API > 普通工具 */
    private static String resolveSummary(String type, String toolName, String arguments, String result,
                                         String firstMethod, String firstShortPath, Integer lastStatus,
                                         int apiCount, int apiErrorCount,
                                         String agentCode, String task) {
        if ("subagent".equals(type)) {
            return StepSummaryExtractor.subAgentSummary(agentCode, task);
        }
        if ("hitl".equals(type)) {
            return StepSummaryExtractor.hitlSummary(toolName, arguments);
        }
        if (apiCount > 0) {
            return StepSummaryExtractor.httpSummary(firstMethod, firstShortPath, lastStatus, apiCount, apiErrorCount);
        }
        return StepSummaryExtractor.toolSummary(toolName, arguments, result);
    }

    private static List<String> miniPills(BuiltSession built) {
        List<String> pills = new ArrayList<>();
        if (built.toolCount() > 0) {
            pills.add("工具 " + built.toolCount());
        }
        if (built.apiCount() > 0) {
            pills.add("API " + built.apiCount());
        }
        if (built.errorCount() > 0) {
            pills.add("报错 " + built.errorCount());
        }
        if (built.hitlCount() > 0) {
            pills.add("人工 " + built.hitlCount());
        }
        return pills;
    }

    private static String roundTitle(int round, boolean isAnswer, int toolCount) {
        if (isAnswer) {
            return "第 " + round + " 轮 · 汇总终答";
        }
        return "第 " + round + " 轮 · 模型决策" + (toolCount > 0 ? "与工具调用" : "");
    }

    private static String callNames(List<ToolCallDef> calls) {
        List<String> names = new ArrayList<>(calls.size());
        for (ToolCallDef call : calls) {
            String name = call.name();
            if (name != null && !name.isBlank()) {
                names.add(name);
            }
        }
        return String.join("、", names);
    }

    /** 从下一轮 INPUT 按 tool_call_id 配对工具结果原文 */
    private static String findToolResult(List<Map<String, Object>> nextMsgs, String callId) {
        if (callId == null || nextMsgs == null) {
            return null;
        }
        for (Map<String, Object> m : nextMsgs) {
            if ("tool".equals(m.get("role")) && callId.equals(m.get("toolCallId"))) {
                return str(m.get("content"));
            }
        }
        return null;
    }

    // ==================== 接口 3：单轮完整上下文 ====================

    /**
     * 单轮完整上下文（payload 懒加载）：先按 traceId 反查所属 session 校验归属，
     * 再委托 MonitorQueryService.roundDetail（复用既有 payload 渲染逻辑，不改原文件）。
     */
    public RoundDetailVO roundDetail(Long currentUserId, long traceId) {
        List<Map<String, Object>> rows = jdbc.queryForList(
                "SELECT t.id, s.user_id FROM agentx_monitor_trace t "
                        + "LEFT JOIN agentx_monitor_session s ON s.session_id = t.session_id WHERE t.id = ?",
                traceId);
        if (rows.isEmpty()) {
            throw new TraceNotFoundException("轮次记录不存在");
        }
        assertCanAccess(currentUserId, str(rows.get(0).get("user_id")));
        RoundDetailVO vo = monitorQueryService.roundDetail(traceId, null);
        if (vo == null) {
            throw new TraceNotFoundException("轮次记录不存在");
        }
        return vo;
    }

    // ==================== 权限 ====================

    /** 本人（varchar user_id 与 Long 当前用户字符串比对）或管理员放行，否则 40301 */
    private void assertCanAccess(Long currentUserId, String ownerUserId) {
        if (currentUserId == null) {
            throw new TraceAccessDeniedException("未登录或登录已失效");
        }
        if (hasText(ownerUserId) && String.valueOf(currentUserId).equals(ownerUserId.trim())) {
            return;
        }
        if (authService.isAdmin(currentUserId)) {
            return;
        }
        throw new TraceAccessDeniedException(MSG_FORBIDDEN);
    }

    // ==================== 消息 / JSON 解析（复制 MonitorQueryService 口径，避免改动原文件） ====================

    private Map<Long, Map<String, Object>> loadPayloads(List<Map<String, Object>> traceRows) {
        List<Object> ids = traceRows.stream().map(r -> ((Number) r.get("id")).longValue()).map(v -> (Object) v).toList();
        Map<Long, Map<String, Object>> out = new HashMap<>();
        for (Map<String, Object> row : jdbc.queryForList(
                "SELECT trace_id, input_data, output_data, think FROM agentx_trace_payload WHERE trace_id IN ("
                        + placeholders(ids.size()) + ")",
                ids.toArray())) {
            out.put(((Number) row.get("trace_id")).longValue(), row);
        }
        return out;
    }

    /** INPUT 大字段 → 消息列表（OpenAI 风格行；解析失败/缺行返回空列表） */
    private List<Map<String, Object>> parseMessages(String inputData) {
        if (!hasText(inputData)) {
            return List.of();
        }
        JsonNode arr;
        try {
            arr = MAPPER.readTree(inputData);
        } catch (Exception e) {
            log.warn("[agent-trace] INPUT 解析失败（按缺行处理）: {}", e.getMessage());
            return List.of();
        }
        if (!arr.isArray()) {
            return List.of();
        }
        List<Map<String, Object>> out = new ArrayList<>();
        for (JsonNode node : arr) {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("role", node.path("role").asText(""));
            JsonNode content = node.get("content");
            m.put("content", content == null || content.isNull() ? ""
                    : content.isTextual() ? content.asText() : content.toString());
            m.put("name", node.path("name").asText(null));
            m.put("toolCallId", node.path("tool_call_id").asText(null));
            out.add(m);
        }
        return out;
    }

    /** assistant 输出 JSON → tool_calls（arguments 保留模型输出字符串原文） */
    private static List<ToolCallDef> extractToolCalls(JsonNode outNode) {
        if (outNode == null) {
            return List.of();
        }
        JsonNode calls = outNode.get("tool_calls");
        if (calls == null || !calls.isArray() || calls.isEmpty()) {
            return List.of();
        }
        List<ToolCallDef> out = new ArrayList<>();
        for (JsonNode c : calls) {
            out.add(new ToolCallDef(
                    c.path("id").asText(null),
                    c.path("name").asText(""),
                    c.path("arguments").isTextual() ? c.path("arguments").asText() : c.path("arguments").toString()));
        }
        return out;
    }

    /** 增量段 [from, size) → 增量消息（content 超限截断标记） */
    private static List<DeltaMessage> deltaMessages(List<Map<String, Object>> msgs, int from) {
        if (from >= msgs.size()) {
            return List.of();
        }
        List<DeltaMessage> out = new ArrayList<>();
        for (Map<String, Object> m : msgs.subList(from, msgs.size())) {
            String content = str(m.get("content"));
            boolean truncated = false;
            if (content.length() > DELTA_CONTENT_CAP) {
                content = content.substring(0, DELTA_CONTENT_CAP);
                truncated = true;
            }
            out.add(new DeltaMessage(str(m.get("role")), content,
                    blankToNull(str(m.get("name"))), blankToNull(str(m.get("toolCallId"))), truncated));
        }
        return out;
    }

    private JsonNode parseJsonObject(String value) {
        if (!hasText(value)) {
            return null;
        }
        try {
            JsonNode node = MAPPER.readTree(value);
            return node.isObject() ? node : null;
        } catch (Exception e) {
            return null;
        }
    }

    /** 工具结果判定：❌/{"error" 开头 = 失败；其余成功 */
    private static boolean resultOk(String content) {
        String t = content.trim();
        return !t.startsWith("❌") && !t.startsWith("{\"error\"");
    }

    // ==================== 共用小工具 ====================

    private static TimingBars timingBars(long llmMs, long toolMs, long apiMs, long hitlMs) {
        long total = llmMs + toolMs + apiMs + hitlMs;
        if (total <= 0) {
            return new TimingBars(llmMs, toolMs, apiMs, hitlMs, 0, 0, 0, 0);
        }
        return new TimingBars(llmMs, toolMs, apiMs, hitlMs,
                (int) Math.round(llmMs * 100.0 / total),
                (int) Math.round(toolMs * 100.0 / total),
                (int) Math.round(apiMs * 100.0 / total),
                (int) Math.round(hitlMs * 100.0 / total));
    }

    private static Map<String, List<Map<String, Object>>> groupBy(List<Map<String, Object>> rows, String key) {
        Map<String, List<Map<String, Object>>> out = new LinkedHashMap<>();
        for (Map<String, Object> row : rows) {
            out.computeIfAbsent(str(row.get(key)), k -> new ArrayList<>()).add(row);
        }
        return out;
    }

    private static String placeholders(int n) {
        return String.join(",", java.util.Collections.nCopies(n, "?"));
    }

    /** 字符串 → Long；非数字/空返回 null（供 system_users 数字主键查询） */
    private static Long longOrNull(String value) {
        if (!hasText(value)) {
            return null;
        }
        try {
            return Long.parseLong(value.trim());
        } catch (NumberFormatException e) {
            return null;
        }
    }

    private static long tsMillis(Object value) {
        Timestamp ts = ts(value);
        return ts == null ? 0L : ts.getTime();
    }

    private static Timestamp ts(Object value) {
        if (value == null) {
            return null;
        }
        if (value instanceof Timestamp t) {
            return t;
        }
        if (value instanceof java.sql.Date d) {
            return new Timestamp(d.getTime());
        }
        try {
            return Timestamp.valueOf(String.valueOf(value).replace('T', ' '));
        } catch (Exception e) {
            return null;
        }
    }

    private static long wallMs(Timestamp started, Timestamp lastActive) {
        if (started == null || lastActive == null) {
            return 0L;
        }
        return Math.max(0L, lastActive.getTime() - started.getTime());
    }

    private static String formatTs(long epochMs) {
        return TS.format(new Timestamp(epochMs).toLocalDateTime());
    }

    private static String formatTs(Timestamp ts) {
        return ts == null ? null : TS.format(ts.toLocalDateTime());
    }

    private static boolean truthy(Object value) {
        if (value instanceof Number number) {
            return number.intValue() == 1;
        }
        return Boolean.TRUE.equals(value);
    }

    private static String str(Object value) {
        return value == null ? "" : String.valueOf(value);
    }

    private static int intVal(Object value) {
        return value == null ? 0 : ((Number) value).intValue();
    }

    private static Integer intObj(Object value) {
        return value == null ? null : ((Number) value).intValue();
    }

    private static long longVal(Object value) {
        return value == null ? 0L : ((Number) value).longValue();
    }

    private static Long longObj(Object value) {
        return value == null ? null : ((Number) value).longValue();
    }

    private static String blankToNull(String value) {
        return value == null || value.isBlank() ? null : value;
    }

    private static boolean hasText(String value) {
        return value != null && !value.isBlank();
    }
}
