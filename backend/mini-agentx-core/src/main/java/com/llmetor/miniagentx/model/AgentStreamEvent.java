package com.llmetor.miniagentx.model;

import com.fasterxml.jackson.annotation.JsonAnyGetter;
import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonProperty;
import lombok.Getter;
import lombok.ToString;

import java.util.Map;

/**
 * 流式事件模型（7 种，对齐原框架 AgentStreamEvent）。
 *
 * <p>每个流必以 Paused 或 Complete 收尾。事件经 Sinks 发出，序列化为
 * {@code {"type":"THINKING","content":"..."}} 风格 JSON 给前端。
 */
@Getter
@ToString
@JsonInclude(JsonInclude.Include.NON_NULL)
public class AgentStreamEvent {

    public enum Type {
        /** 思考增量 */
        THINKING,
        /** 正文增量 */
        TEXT,
        /** 工具开始（多工具并发时可能交错） */
        TOOL_START,
        /** 工具结束（全部工具完成后按顺序统一发；失败也发，success=false，result 为错误 JSON） */
        TOOL_END,
        /** 暂停（HITL 或用户中断），发完立即 complete */
        PAUSED,
        /** 错误（LLM 异常，重试中每次都发） */
        ERROR,
        /** 终态（成功/失败都发） */
        COMPLETE,
        /** HITL 请求挂起决策（授权/收集/核对/计划确认） */
        HITL_REQUEST,
        /** HITL 决策已处理（批准/拒绝/自动放行/已消费） */
        HITL_RESOLVED,
        /** HITL 决策已撤回/过期/被新消息取代 */
        HITL_WITHDRAWN,
        /** 资料填报向导：表单打开期间对话协同 AI 预填推送 */
        FILL_FORM_PREFILL,
        /** 非阻塞业务卡（消息流内嵌，不占用 HITL 工作台、不锁输入框） */
        UI_BLOCK,
        /** 预审体检单对话微调：按 taskId 原地合并草稿补丁（不重发卡片、不提交终签） */
        PRECHECK_DRAFT_PATCH
    }

    private final Type type;
    private final String content;
    private final String toolName;
    private final String toolCallId;
    private final String arguments;
    private final String result;
    /** 仅 TOOL_END 携带：工具是否执行成功（失败时 result 为错误 JSON，前端据此标红徽章） */
    private final Boolean success;
    private final String code;
    private final String message;
    private final String detail;
    @JsonProperty("pauseReason")
    private final String pauseReason;
    private final Long totalPromptTokens;
    private final Long totalCompletionTokens;
    private final String conversationId;
    private final String sessionId;
    /** 仅 COMPLETE 携带：本次回答总耗时毫秒（首轮开始→终态；暂停恢复后从恢复点起算） */
    @JsonProperty("elapsedMs")
    private final Long elapsedMs;
    /** 仅 COMPLETE 携带：LLM 执行轮次数 */
    @JsonProperty("rounds")
    private final Integer rounds;
    /** M-SA1：子 Agent 归属标识（主 Agent 为 null，JSON 自动省略保持老报文兼容） */
    private final String agentCode;
    /** M-SA1：父级调用该子 Agent 的 toolCallId（主 Agent 为 null） */
    private final String parentToolCallId;
    /** 一期 HITL：决策单 ID */
    private final String decisionId;
    /** 一期 HITL：决策单类型（PERMISSION / QUESTION / VERIFY_OUTCOME / PLAN_CONFIRM） */
    private final String hitlType;
    /** 一期 HITL：结构化卡片数据载荷 */
    private final Object hitlPayload;
    /** UI_BLOCK：业务卡类型（如 REVIEW_TODO_LIST / REVIEW_DETAIL） */
    private final String blockType;
    /** UI_BLOCK：业务卡载荷（版本化 JSON，前端按 blockType 分发渲染） */
    private final Object blockPayload;
    /**
     * PRECHECK_DRAFT_PATCH：预审草稿补丁载荷。
     *
     * <p>JSON 序列化时经 {@link #getPatchPayload()} 的 {@code @JsonAnyGetter} 拍平到事件顶层，
     * 前端直接取 {@code data.taskId / data.action / data.overallOpinion / data.rowPatches /
     * data.selectedApprovers / data.approverCandidates / data.note}；其余事件该字段为 null，
     * 不产生任何多余顶层键，老报文保持零变化。</p>
     */
    private final Map<String, Object> patchPayload;

    private AgentStreamEvent(Type type, String content, String toolName, String toolCallId,
                             String arguments, String result, Boolean success, String code, String message,
                             String detail, String pauseReason, Long totalPromptTokens,
                             Long totalCompletionTokens, String conversationId, String sessionId,
                             Long elapsedMs, Integer rounds) {
        this(type, content, toolName, toolCallId, arguments, result, success, code, message, detail,
                pauseReason, totalPromptTokens, totalCompletionTokens, conversationId, sessionId,
                elapsedMs, rounds, null, null, null, null, null, null, null, null);
    }

    private AgentStreamEvent(Type type, String content, String toolName, String toolCallId,
                             String arguments, String result, Boolean success, String code, String message,
                             String detail, String pauseReason, Long totalPromptTokens,
                             Long totalCompletionTokens, String conversationId, String sessionId,
                             Long elapsedMs, Integer rounds, String agentCode, String parentToolCallId) {
        this(type, content, toolName, toolCallId, arguments, result, success, code, message, detail,
                pauseReason, totalPromptTokens, totalCompletionTokens, conversationId, sessionId,
                elapsedMs, rounds, agentCode, parentToolCallId, null, null, null, null, null, null);
    }

    private AgentStreamEvent(Type type, String content, String toolName, String toolCallId,
                             String arguments, String result, Boolean success, String code, String message,
                             String detail, String pauseReason, Long totalPromptTokens,
                             Long totalCompletionTokens, String conversationId, String sessionId,
                             Long elapsedMs, Integer rounds, String agentCode, String parentToolCallId,
                             String decisionId, String hitlType, Object hitlPayload) {
        this(type, content, toolName, toolCallId, arguments, result, success, code, message, detail,
                pauseReason, totalPromptTokens, totalCompletionTokens, conversationId, sessionId,
                elapsedMs, rounds, agentCode, parentToolCallId, decisionId, hitlType, hitlPayload,
                null, null, null);
    }

    private AgentStreamEvent(Type type, String content, String toolName, String toolCallId,
                             String arguments, String result, Boolean success, String code, String message,
                             String detail, String pauseReason, Long totalPromptTokens,
                             Long totalCompletionTokens, String conversationId, String sessionId,
                             Long elapsedMs, Integer rounds, String agentCode, String parentToolCallId,
                             String decisionId, String hitlType, Object hitlPayload,
                             String blockType, Object blockPayload) {
        this(type, content, toolName, toolCallId, arguments, result, success, code, message, detail,
                pauseReason, totalPromptTokens, totalCompletionTokens, conversationId, sessionId,
                elapsedMs, rounds, agentCode, parentToolCallId, decisionId, hitlType, hitlPayload,
                blockType, blockPayload, null);
    }

    private AgentStreamEvent(Type type, String content, String toolName, String toolCallId,
                             String arguments, String result, Boolean success, String code, String message,
                             String detail, String pauseReason, Long totalPromptTokens,
                             Long totalCompletionTokens, String conversationId, String sessionId,
                             Long elapsedMs, Integer rounds, String agentCode, String parentToolCallId,
                             String decisionId, String hitlType, Object hitlPayload,
                             String blockType, Object blockPayload, Map<String, Object> patchPayload) {
        this.type = type;
        this.content = content;
        this.toolName = toolName;
        this.toolCallId = toolCallId;
        this.arguments = arguments;
        this.result = result;
        this.success = success;
        this.code = code;
        this.message = message;
        this.detail = detail;
        this.pauseReason = pauseReason;
        this.totalPromptTokens = totalPromptTokens;
        this.totalCompletionTokens = totalCompletionTokens;
        this.conversationId = conversationId;
        this.sessionId = sessionId;
        this.elapsedMs = elapsedMs;
        this.rounds = rounds;
        this.agentCode = agentCode;
        this.parentToolCallId = parentToolCallId;
        this.decisionId = decisionId;
        this.hitlType = hitlType;
        this.hitlPayload = hitlPayload;
        this.blockType = blockType;
        this.blockPayload = blockPayload;
        this.patchPayload = patchPayload;
    }

    /**
     * PRECHECK_DRAFT_PATCH 任意字段展开：把 {@link #patchPayload} 的键值直接写到事件 JSON 顶层，
     * 与 {@code type} 并列（null 时不产生任何额外字段）。
     */
    @JsonAnyGetter
    public Map<String, Object> getPatchPayload() {
        return patchPayload;
    }

    /** M-SA1：为事件附加子 Agent 溯源归属标记，返回新实例 */
    public AgentStreamEvent withSource(String agentCode, String parentToolCallId) {
        return new AgentStreamEvent(type, content, toolName, toolCallId, arguments, result, success,
                code, message, detail, pauseReason, totalPromptTokens, totalCompletionTokens,
                conversationId, sessionId, elapsedMs, rounds, agentCode, parentToolCallId,
                decisionId, hitlType, hitlPayload, blockType, blockPayload, patchPayload);
    }

    public static AgentStreamEvent thinking(String delta) {
        return new AgentStreamEvent(Type.THINKING, delta, null, null, null, null, null, null, null, null,
                null, null, null, null, null, null, null);
    }

    public static AgentStreamEvent text(String delta) {
        return new AgentStreamEvent(Type.TEXT, delta, null, null, null, null, null, null, null, null,
                null, null, null, null, null, null, null);
    }

    public static AgentStreamEvent toolStart(String toolName, String toolCallId, String arguments) {
        return new AgentStreamEvent(Type.TOOL_START, null, toolName, toolCallId, arguments, null, null, null, null, null,
                null, null, null, null, null, null, null);
    }

    public static AgentStreamEvent toolEnd(String toolName, String toolCallId, String result, boolean success) {
        return new AgentStreamEvent(Type.TOOL_END, null, toolName, toolCallId, null, result, success, null, null, null,
                null, null, null, null, null, null, null);
    }

    public static AgentStreamEvent error(String code, String message, String detail) {
        return new AgentStreamEvent(Type.ERROR, null, null, null, null, null, null, code, message, detail,
                null, null, null, null, null, null, null);
    }

    public static AgentStreamEvent paused(String reason) {
        return new AgentStreamEvent(Type.PAUSED, null, null, null, null, null, null, null, null, null,
                reason, null, null, null, null, null, null);
    }

    /**
     * 带 sessionId 的 Paused（M5）：文件-会话双阶段关联需要在被打断的轮次上补写
     * agentx_file.session_id（历史回放按轮取附件），业务层从事件直接取，不必查快照表。
     */
    public static AgentStreamEvent paused(String reason, String sessionId) {
        return new AgentStreamEvent(Type.PAUSED, null, null, null, null, null, null, null, null, null,
                reason, null, null, null, sessionId, null, null);
    }

    /** 二期 HITL：带 decisionId 的 Paused（HITL_TOOL_REQUEST 挂起时透传决策单 ID） */
    public static AgentStreamEvent paused(String reason, String sessionId, String decisionId) {
        return new AgentStreamEvent(Type.PAUSED, null, null, null, null, null, null, null, null, null,
                reason, null, null, null, sessionId, null, null, null, null,
                decisionId, null, null);
    }

    public static AgentStreamEvent complete(long totalPromptTokens, long totalCompletionTokens,
                                            String conversationId, String sessionId) {
        return complete(totalPromptTokens, totalCompletionTokens, null, null, conversationId, sessionId);
    }

    /** 完整版 COMPLETE：带总耗时与轮次，前端执行过程条据此展示耗时 */
    public static AgentStreamEvent complete(long totalPromptTokens, long totalCompletionTokens,
                                            Long elapsedMs, Integer rounds,
                                            String conversationId, String sessionId) {
        return new AgentStreamEvent(Type.COMPLETE, null, null, null, null, null, null, null, null, null,
                null, totalPromptTokens, totalCompletionTokens, conversationId, sessionId, elapsedMs, rounds);
    }

    public static AgentStreamEvent hitlRequest(String decisionId, String hitlType, Object hitlPayload) {
        return new AgentStreamEvent(Type.HITL_REQUEST, null, null, null, null, null, null, null, null, null,
                null, null, null, null, null, null, null, null, null,
                decisionId, hitlType, hitlPayload);
    }

    public static AgentStreamEvent hitlResolved(String decisionId, String hitlType, Object hitlPayload) {
        return new AgentStreamEvent(Type.HITL_RESOLVED, null, null, null, null, null, null, null, null, null,
                null, null, null, null, null, null, null, null, null,
                decisionId, hitlType, hitlPayload);
    }

    public static AgentStreamEvent hitlWithdrawn(String decisionId, String hitlType, Object hitlPayload) {
        return new AgentStreamEvent(Type.HITL_WITHDRAWN, null, null, null, null, null, null, null, null, null,
                null, null, null, null, null, null, null, null, null,
                decisionId, hitlType, hitlPayload);
    }

    /** 资料填报向导：推送 AI 预填增量到前端活跃表单卡（不创建新决策单，不触发 SUPERSEDED） */
    public static AgentStreamEvent fillFormPrefill(String decisionId, Object hitlPayload) {
        return new AgentStreamEvent(Type.FILL_FORM_PREFILL, null, null, null, null, null, null, null, null, null,
                null, null, null, null, null, null, null, null, null,
                decisionId, "FILL_FORM", hitlPayload);
    }

    /**
     * UI_BLOCK：消息流内嵌非阻塞业务卡（不触发 PAUSED、不占用 HITL 工作台、不锁底部输入框）。
     * 随当前 assistant 消息持久化，历史回放直接渲染，不重新触发主后端查询。
     */
    public static AgentStreamEvent uiBlock(String blockType, Object blockPayload,
                                           String toolName, String toolCallId,
                                           String conversationId, String sessionId) {
        return new AgentStreamEvent(Type.UI_BLOCK, null, toolName, toolCallId, null, null, null,
                null, null, null, null, null, null, conversationId, sessionId,
                null, null, null, null, null, null, null, blockType, blockPayload);
    }

    /**
     * PRECHECK_DRAFT_PATCH：预审体检单对话微调补丁（不重发卡片、不创建决策单、不提交终签）。
     *
     * <p>载荷经 {@code @JsonAnyGetter} 拍平到事件顶层，序列化形态：</p>
     * <pre>{@code
     * {"type":"PRECHECK_DRAFT_PATCH","taskId":"1908812001","action":"partial",
     *  "overallOpinion":"部分通过。","rowPatches":[{"rowNo":2,"pass":false,"opinion":"..."}],
     *  "selectedApprovers":[{"userId":"101","nickname":"王建国","deptName":"分管副总"}],
     *  "approverCandidates":[],"note":"已按指令更新 #2"}
     * }</pre>
     */
    public static AgentStreamEvent precheckDraftPatch(Map<String, Object> patchPayload) {
        return new AgentStreamEvent(Type.PRECHECK_DRAFT_PATCH,
                null, null, null, null, null, null, null, null,
                null, null, null, null, null, null, null, null,
                null, null, null, null, null, null, null,
                patchPayload);
    }
}
