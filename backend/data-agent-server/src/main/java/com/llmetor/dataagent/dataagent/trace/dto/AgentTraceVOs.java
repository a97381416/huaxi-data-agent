package com.llmetor.dataagent.dataagent.trace.dto;

import java.util.List;

/**
 * 独立链路追踪模块 VO 集（/api/traces/*，计划 §2.2）：列表页会话聚合、详情页完整链路、
 * 单轮完整上下文（复用 monitor 的 RoundDetailVO，不在此重复定义）。
 *
 * <p>全部字段名与计划示例 JSON 对齐；时间字符串统一 {@code yyyy-MM-dd HH:mm:ss.SSS}。
 * 采用集中嵌套 record 形态（同 SessionTimelineVO 风格），避免散落大量单字段 DTO。
 */
public final class AgentTraceVOs {

    private AgentTraceVOs() {
    }

    /** 会话链接口（/api/traces/conversations）一行 = 一个会话窗口。 */
    public record TraceConversationItem(
            String conversationId,
            String title,
            String userId,
            String userName,
            int questionCount,
            String status,
            String firstError,
            String startAt,
            String endAt,
            long durationMs,
            long promptTokens,
            long completionTokens,
            int toolCount,
            int apiCount,
            int errorCount,
            int hitlCount,
            TimingBars timingBars,
            List<TraceSubAgentItem> subAgents,
            List<TraceSessionItem> sessions) {
    }

    /** 会话下参与过的子智能体聚合（按 agent_code 分组）。 */
    public record TraceSubAgentItem(
            String agentCode,
            int stepCount,
            int apiCount,
            int errorCount,
            int hitlCount) {
    }

    /** 会话下的根提问（一次提问一行；点「查看链路」进入详情）。 */
    public record TraceSessionItem(
            String sessionId,
            int seq,
            String question,
            String status,
            int rounds,
            int subRounds,
            int apiCount,
            int errorCount,
            long durationMs,
            long promptTokens,
            long completionTokens,
            String startAt,
            String endAt) {
    }

    /** 会话级累计耗时构成：ms 四桶 + 占总和百分比（总和为 0 时全 0）。 */
    public record TimingBars(
            long llmMs,
            long toolMs,
            long apiMs,
            long hitlMs,
            int llmPct,
            int toolPct,
            int apiPct,
            int hitlPct) {
    }

    /** 单次提问完整链路（/api/traces/sessions/{sessionId}）。 */
    public record SessionTraceDetail(
            String conversationId,
            String sessionId,
            int seq,
            String userId,
            String question,
            String status,
            String startAt,
            String endAt,
            long durationMs,
            long promptTokens,
            long completionTokens,
            int rootRounds,
            int subRounds,
            int totalApiCalls,
            int failedApiCalls,
            /** 该提问链路是否存在新表精确单步 Span（老数据 false，前端降级提示） */
            boolean hasSpanTiming,
            Breakdown breakdown,
            UserStep userStep,
            List<TraceRound> rounds) {
    }

    /** 提问起点（❓ 收到用户提问）：起点时刻 + 增量消息（首轮 INPUT 全量）。 */
    public record UserStep(
            String id,
            String startAt,
            String endAt,
            long startOffsetMs,
            long durationMs,
            String question,
            List<DeltaMessage> deltaMessages) {
    }

    /** 累计耗时构成（毫秒）。 */
    public record Breakdown(long llmMs, long toolMs, long apiMs, long hitlMs) {
    }

    /** 主链路 / 子链路一轮（结构与计划 rounds[] 同构，子智能体内部递归复用）。 */
    public record TraceRound(
            int round,
            /** 如 root-round-1 / sub-round-1 */
            String roundKey,
            String title,
            String startAt,
            String endAt,
            Long startOffsetMs,
            Long endOffsetMs,
            long durationMs,
            long promptTokens,
            long completionTokens,
            /** 逐层冒泡：本轮 LLM 失败 + 工具失败 + 子智能体内部/API 报错总数 */
            int errorCount,
            List<TraceStep> steps) {
    }

    /**
     * 链路节点（一步一行）。type = llm | answer | tool | hitl | subagent。
     *
     * <p>llm/answer 使用 llmOutput/llmThink/promptTokens/completionTokens/success/errorMessage；
     * tool/hitl 使用 toolCallId/toolName/rawArgs/rawResult/apiErrorCount/apis；
     * subagent 额外携带 subAgent 完整子链路对象。无 Span 的老数据 timing 数值字段为 null（前端显示「—」）。
     */
    public record TraceStep(
            String id,
            String type,
            String toolCallId,
            String toolName,
            /** 中文短名（零 LLM 成本映射；抽不出为 null，前端回退 toolName） */
            String verb,
            /** 一句话确定性摘要（抽不出为 null） */
            String summary,
            String startAt,
            String endAt,
            Long startOffsetMs,
            Long endOffsetMs,
            Long durationMs,
            /** ok | error | hitl */
            String status,
            String rawArgs,
            String rawResult,
            int apiErrorCount,
            List<ApiSpan> apis,
            // ── llm / answer ──
            /** 该轮 agentx_monitor_trace 主键（前端「完整上下文」Tab 的懒加载入口；tool/hitl/subagent 为 null） */
            Long traceId,
            String llmOutput,
            String llmThink,
            Long promptTokens,
            Long completionTokens,
            Boolean success,
            String errorMessage,
            // ── subagent ──
            SubAgentTrace subAgent) {
    }

    /** 子智能体委派完整对象（挂在 span_type=subagent 的 tool 节点上）。 */
    public record SubAgentTrace(
            String subSessionId,
            String agentCode,
            /** 委派任务原文（子会话 question） */
            String task,
            String status,
            String startAt,
            String endAt,
            Long startOffsetMs,
            long durationMs,
            int roundsCount,
            int toolCount,
            int apiCount,
            int errorCount,
            int hitlCount,
            long promptTokens,
            long completionTokens,
            /** 子链路迷你步骤胶囊（如「工具 3」「API 2」「报错 1」「人工 1」） */
            List<String> miniPills,
            String rawArgs,
            String rawResult,
            /** 子智能体内部按 Sub-R1/R2… 递归分轮（结构与主链路同构） */
            List<TraceRound> rounds) {
    }

    /** 工具内触发的一次外部 HTTP 尝试明细（agentx_trace_http_span 一行）。 */
    public record ApiSpan(
            String id,
            int attemptNo,
            String method,
            String url,
            String shortPath,
            /** Query 参数 JSON 原文 */
            String queryParams,
            /** 脱敏后 Request Headers JSON 原文 */
            String reqHeaders,
            String reqBody,
            boolean reqTruncated,
            /** 网络不可达为 0 */
            Integer httpStatus,
            String statusText,
            String respHeaders,
            String respBody,
            boolean respTruncated,
            String startAt,
            String endAt,
            Long startOffsetMs,
            long durationMs,
            /** ok | error */
            String status,
            String errorMessage) {
    }

    /** 提问起点消息流（userStep.deltaMessages 一项；镜像 SessionTimelineVO.DeltaMessage 精简版）。 */
    public record DeltaMessage(
            String role,
            String content,
            String name,
            String toolCallId,
            boolean truncated) {
    }
}
