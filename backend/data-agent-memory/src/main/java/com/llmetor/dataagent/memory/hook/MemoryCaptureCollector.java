package com.llmetor.dataagent.memory.hook;

import com.llmetor.dataagent.memory.spi.LongTermMemoryPort;
import com.llmetor.dataagent.memory.spi.MemoryTenantResolver;
import com.llmetor.dataagent.memory.spi.TurnRecord;
import com.llmetor.miniagentx.trace.TraceCollector;
import lombok.extern.slf4j.Slf4j;
import org.springframework.ai.chat.messages.Message;
import org.springframework.jdbc.core.JdbcTemplate;

import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 挂点 3：实现内核 TraceCollector SPI，在会话终态（completed）后 0ms 异步投递给记忆引擎。
 *
 * <p>兼容 HITL 恢复执行（resume 不再调 openSession，closeSession 时若内存未命中则从会话表兜底补查归属）。
 */
@Slf4j
public class MemoryCaptureCollector implements TraceCollector {

    private record SessionMeta(String userId, String tenantId, String agentCode,
                               String parentSessionId, String question) {
    }

    private final LongTermMemoryPort memoryPort;
    private final MemoryTenantResolver tenantResolver;
    private final JdbcTemplate jdbc;
    private final Map<String, SessionMeta> openSessions = new ConcurrentHashMap<>();

    public MemoryCaptureCollector(LongTermMemoryPort memoryPort,
                                  MemoryTenantResolver tenantResolver,
                                  JdbcTemplate jdbc) {
        this.memoryPort = memoryPort;
        this.tenantResolver = tenantResolver;
        this.jdbc = jdbc;
    }

    @Override
    public void openSession(String sessionId, String conversationId, String userId, String question,
                            String agentCode, String parentSessionId, String parentToolCallId) {
        if (sessionId == null || userId == null || userId.isBlank()) {
            return;
        }
        try {
            String tenantId = tenantResolver != null ? tenantResolver.resolveTenantId(userId) : "0";
            openSessions.put(sessionId, new SessionMeta(
                    userId.trim(),
                    tenantId == null || tenantId.isBlank() ? "0" : tenantId.trim(),
                    agentCode == null || agentCode.isBlank() ? "router" : agentCode.trim(),
                    parentSessionId,
                    question));
        } catch (Exception e) {
            log.debug("[memory-capture] openSession 记录异常（忽略）: {}", e.getMessage());
        }
    }

    @Override
    public void trace(String sessionId, String conversationId, int round,
                      List<Message> inputMessages, String outputData, String think,
                      long promptTokens, long completionTokens, long durationMs,
                      long thinkDurationMs, boolean success, String errorMessage) {
        // 记忆仅在终态从 original_messages 增量切片，轮次中零操作
    }

    @Override
    public void closeSession(String sessionId, String conversationId, String status, String finalAnswer) {
        if (sessionId == null) {
            return;
        }
        SessionMeta meta = openSessions.remove(sessionId);
        if (!"completed".equals(status)) {
            return;
        }
        try {
            if (meta == null) {
                meta = lookupSessionMetaFallback(sessionId);
            }
            if (meta == null || meta.userId().isBlank()) {
                return;
            }
            // 子 Agent 在 agentx_session 中的 conversation_id 为 rootConvId::agentCode
            boolean isSub = meta.parentSessionId() != null && !meta.parentSessionId().isBlank();
            String sessionConvId = isSub
                    ? conversationId + "::" + meta.agentCode()
                    : conversationId;
            memoryPort.onTurnCompleted(new TurnRecord(
                    meta.tenantId(),
                    meta.userId(),
                    meta.agentCode(),
                    conversationId,
                    sessionConvId,
                    sessionId,
                    status,
                    meta.question(),
                    finalAnswer));
        } catch (Exception e) {
            log.warn("[memory-capture] closeSession 投递记忆失败（不影响主流程）: sessionId={}, err={}",
                    sessionId, e.getMessage());
        }
    }

    private SessionMeta lookupSessionMetaFallback(String sessionId) {
        if (jdbc == null) {
            return null;
        }
        try {
            List<Map<String, Object>> rows = jdbc.queryForList(
                    "SELECT user_id, question, agent_code, parent_session_id FROM agentx_monitor_session WHERE session_id = ?",
                    sessionId);
            if (!rows.isEmpty()) {
                Map<String, Object> r = rows.get(0);
                String uid = r.get("user_id") == null ? "" : String.valueOf(r.get("user_id"));
                if (!uid.isBlank()) {
                    String tid = tenantResolver != null ? tenantResolver.resolveTenantId(uid) : "0";
                    return new SessionMeta(
                            uid,
                            tid == null || tid.isBlank() ? "0" : tid,
                            r.get("agent_code") == null ? "router" : String.valueOf(r.get("agent_code")),
                            r.get("parent_session_id") == null ? null : String.valueOf(r.get("parent_session_id")),
                            r.get("question") == null ? null : String.valueOf(r.get("question")));
                }
            }
        } catch (Exception ignored) {
        }
        try {
            List<Map<String, Object>> rows = jdbc.queryForList(
                    "SELECT user_id, question FROM agentx_conversation WHERE session_id = ?",
                    sessionId);
            if (!rows.isEmpty()) {
                Map<String, Object> r = rows.get(0);
                String uid = r.get("user_id") == null ? "" : String.valueOf(r.get("user_id"));
                if (!uid.isBlank()) {
                    String tid = tenantResolver != null ? tenantResolver.resolveTenantId(uid) : "0";
                    return new SessionMeta(uid, tid == null || tid.isBlank() ? "0" : tid,
                            "router", null,
                            r.get("question") == null ? null : String.valueOf(r.get("question")));
                }
            }
        } catch (Exception ignored) {
        }
        return null;
    }
}
