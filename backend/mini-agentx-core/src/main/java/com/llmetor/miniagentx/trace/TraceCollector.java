package com.llmetor.miniagentx.trace;

import org.springframework.ai.chat.messages.Message;

import java.util.List;

/**
 * trace 采集 SPI（监控中心自有表方案 §4.1）：AgentLoopExecutor 唯一的审计出口，
 * 内核只依赖本接口，具体落库由组合装配决定（旧 TraceManager / 监控 Collector / 组合）。
 *
 * <p>三个生命周期挂点与一次提问对齐：
 * <ul>
 *   <li>{@link #openSession}：提问开始（AgentLoopExecutor.initMessages，initConversation 同点位）</li>
 *   <li>{@link #trace}：每轮 LLM 调用收尾（原 TraceManager.trace 签名，行为不变）</li>
 *   <li>{@link #closeSession}：终态（persistTerminal 之后，status = completed/error/interrupted）</li>
 * </ul>
 *
 * <p>实现约定：所有方法自吞异常尽力而为（审计数据不阻断主流程）；
 * openSession/closeSession/recordToolSpan 提供 default 空实现，旧实现零改动即可接入。
 */
public interface TraceCollector {

    /** Span 类型：普通工具调用 */
    String SPAN_TOOL = "tool";
    /** Span 类型：人工交互（HITL）工具调用 */
    String SPAN_HITL = "hitl";
    /** Span 类型：子智能体委派工具调用 */
    String SPAN_SUBAGENT = "subagent";

    /**
     * 工具单步 Span 明细（一个 toolCall 一行）：普通工具 / HITL / 子智能体委派共用一套载体。
     *
     * @param conversationId 会话窗口 ID（子 Agent 归一到根会话）
     * @param sessionId      执行该工具的会话 ID（主会话或子会话）
     * @param round          所属轮次
     * @param toolCallId     LLM {@code tool_calls[].id}，与工具调用一一对应
     * @param agentCode      执行方 Agent 标识（主路由 "router"，子 Agent 如 "data-analysis"）
     * @param toolName       工具名
     * @param spanType       {@link #SPAN_TOOL} / {@link #SPAN_HITL} / {@link #SPAN_SUBAGENT}
     * @param startedAt      开始时刻（毫秒 epoch）
     * @param endedAt        结束时刻（毫秒 epoch）
     * @param durationMs     耗时（毫秒，= endedAt - startedAt）
     * @param success        是否成功
     * @param errorMessage   失败摘要（成功为 null，最长 2000 字符）
     */
    record ToolSpan(String conversationId, String sessionId, int round, String toolCallId,
                    String agentCode, String toolName, String spanType,
                    long startedAt, long endedAt, long durationMs,
                    boolean success, String errorMessage) {
    }

    /**
     * 提问开始：一次用户提问一行。恢复执行（resume）不回调——session 行在原请求已建。
     *
     * @param sessionId      内核本次提问的 sessionId（与 agentx_conversation 1:1）
     * @param conversationId 对话窗口 ID
     * @param userId         用户 ID（可空字符串）
     * @param question       用户原始提问
     */
    default void openSession(String sessionId, String conversationId, String userId, String question) {
    }

    /** M-SA3 扩展版：记录多 Agent 归属（agentCode / parentSessionId / parentToolCallId） */
    default void openSession(String sessionId, String conversationId, String userId, String question,
                             String agentCode, String parentSessionId, String parentToolCallId) {
        openSession(sessionId, conversationId, userId, question);
    }

    /**
     * 记一轮（每轮 LLM 调用一行，同 TraceManager.trace 契约）。
     *
     * @param thinkDurationMs 本轮"思考"单独耗时；无思考为 0
     */
    void trace(String sessionId, String conversationId, int round,
               List<Message> inputMessages, String outputData, String think,
               long promptTokens, long completionTokens, long durationMs,
               long thinkDurationMs, boolean success, String errorMessage);

    /** M-SA3 扩展版：附带 agentCode 与 parentSessionId */
    default void trace(String sessionId, String conversationId, int round,
                       List<Message> inputMessages, String outputData, String think,
                       long promptTokens, long completionTokens, long durationMs,
                       long thinkDurationMs, boolean success, String errorMessage,
                       String agentCode, String parentSessionId) {
        trace(sessionId, conversationId, round, inputMessages, outputData, think,
                promptTokens, completionTokens, durationMs, thinkDurationMs, success, errorMessage);
    }

    /**
     * 提问终态（persistTerminal 之后回调；每请求恰好一次，含 doFinally 兜底）。
     *
     * @param status      completed / error / interrupted
     * @param finalAnswer 最终回答（口径 = AnswerExtractor.extract(originalChain)；
     *                    仅 completed 非空，error/interrupted 传 null）
     */
    default void closeSession(String sessionId, String conversationId, String status, String finalAnswer) {
    }

    /**
     * 工具单步 Span：每个工具调用执行完成后（成功/失败/超时/HITL 挂起）回调一次。
     *
     * <p>纯旁路可观测能力：默认空实现，旧实现类零改动；实现方必须自吞异常，
     * 绝不能让埋点失败阻断工具执行或对话主流程。
     */
    default void recordToolSpan(ToolSpan span) {
    }
}
