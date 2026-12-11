package com.llmetor.miniagentx.agent;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.llmetor.miniagentx.interrupt.HitlParkException;
import com.llmetor.miniagentx.interrupt.InterruptContext;
import com.llmetor.miniagentx.model.AgentStreamEvent;
import com.llmetor.miniagentx.model.RunnableParams;
import com.llmetor.miniagentx.trace.TraceCollector;
import com.llmetor.miniagentx.trace.TraceSpanContext;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.ai.chat.model.ToolContext;
import org.springframework.ai.tool.ToolCallback;
import reactor.core.publisher.Sinks;

import java.util.ArrayList;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReferenceArray;
import java.util.function.Consumer;

/**
 * 工具执行器：每个 toolCall 并行执行（boundedElastic），结果按原始顺序回灌；
 * 全部完成后按顺序统一发 ToolEnd（失败也发、success=false，错误 JSON 照回灌，循环不终止）。
 *
 * <p>单工具流程：args 空→"{}" → toolMap 查找（找不到返回错误 JSON 不抛异常）→
 * toolParams 白名单注入（按工具 inputSchema properties，强制覆盖：漏填补、乱填盖）→
 * 构建 ToolContext → 发 ToolStart → call() 同步阻塞 → 成功记录结果。
 */
public class ToolCallExecutor {

    private static final Logger log = LoggerFactory.getLogger(ToolCallExecutor.class);

    /** 已按 id 合并完分片的完整工具调用 */
    public record MergedToolCall(String id, String name, String arguments) {
    }

    /** 执行结果（success=false 时 result 为错误 JSON） */
    public record ToolExecutionOutcome(String id, String name, String arguments, String result, boolean success) {
    }

    public interface AllDoneCallback {
        void accept(List<ToolExecutionOutcome> outcomesInOrder);
    }

    /** 二期 HITL：进入阻塞等待前的预落盘钩子 */
    public interface PreParkHook {
        void onPrePark(String decisionId, MergedToolCall currentCall,
                       List<MergedToolCall> remainingCalls, List<ToolExecutionOutcome> completedOutcomes);
    }

    /** 二期 HITL：超时或停机挂起回调（截断后续工具，立即优雅落盘 PAUSED） */
    public interface ParkCallback {
        void onPark(String decisionId, MergedToolCall parkedCall,
                    List<MergedToolCall> remainingCalls, List<ToolExecutionOutcome> completedOutcomes);
    }

    /** 默认非并发安全（HITL 高危/交互/向导卡）工具集合：一轮命中多个时自动切入串行队列逐个审批并预落盘快照 */
    public static final Set<String> DEFAULT_SERIAL_TOOLS = Set.of(
            "approveTask",
            "rejectTask",
            "partialApproveLedger",
            "submitLedgerForReview",
            "resubmitLedger",
            "ask_user_question",
            "confirm_plan",
            "open_fill_locator",
            "open_fill_form",
            "fillFileEntry",
            "stageDraft"
    );

    /** HITL（人工交互）工具白名单：这些工具一次调用要等用户点击，耗时口径与普通工具不同 */
    public static final Set<String> HITL_TOOLS = Set.of(
            "ask_user_question",
            "confirm_plan"
    );

    /** HITL（人工交互）工具名前缀：open_fill_* / open_review_* 打开表单或评审面板等人工环节 */
    private static final List<String> HITL_TOOL_PREFIXES = List.of("open_fill_", "open_review_");

    /** errorMessage 截断长度（与落库表 text 列对齐，避免超长堆栈污染） */
    private static final int SPAN_ERROR_MAX_LENGTH = 2000;

    private final ObjectMapper mapper = new ObjectMapper();
    private volatile Set<String> serialTools = DEFAULT_SERIAL_TOOLS;
    /** 工具单步 Span 采集器（null = 不埋点；AgentLoopExecutor 每轮执行工具前注入） */
    private volatile TraceCollector traceCollector;
    /** Span 归属：当前执行会话 ID（主 Agent 为本次提问 sessionId，子 Agent 为其子会话 ID） */
    private volatile String spanSessionId;
    /** Span 归属：当前轮次 */
    private volatile int spanRound;

    public void setSerialTools(Set<String> serialTools) {
        this.serialTools = serialTools == null ? Set.of() : Set.copyOf(serialTools);
    }

    /**
     * 绑定工具单步 Span 埋点上下文（AgentLoopExecutor 每轮执行工具前调用）。
     *
     * <p>纯旁路可观测能力：collector 为 null 时仍会绑定 {@link TraceSpanContext}
     * （供工具内外部 HTTP 拦截归属 toolCallId），但不再回调采集器；
     * 无论是否埋点，均不改变工具执行语义。
     */
    public void setTraceContext(TraceCollector traceCollector, String sessionId, int round) {
        this.traceCollector = traceCollector;
        this.spanSessionId = sessionId;
        this.spanRound = round;
    }

    public boolean isSerialTool(String toolName) {
        return toolName != null && serialTools.contains(toolName);
    }

    /**
     * 并发执行全部工具调用，完成（全部结束）后回调按原始顺序的结果列表。
     *
     * @param sink      事件出口（ToolStart 各自发；ToolEnd 全部完成后按序统一发，只发成功的）
     * @param emitLock  事件发射锁（与主循环共享，保证 Sinks 串行化）
     * @param executor  执行线程池（各调用并行跑）
     */
    public void executeAsync(List<MergedToolCall> calls,
                             Map<String, ToolCallback> toolMap,
                             RunnableParams params,
                             String conversationId,
                             Sinks.Many<AgentStreamEvent> sink,
                             Object emitLock,
                             ExecutorService executor,
                             AllDoneCallback allDone) {
        executeAsync(calls, toolMap, params, conversationId, null, null, sink, emitLock, executor, allDone);
    }

    /** M-SA1 扩展版：向 ToolContext 注入 parentSessionId / toolCallId / stepEmitter / interruptContext */
    public void executeAsync(List<MergedToolCall> calls,
                             Map<String, ToolCallback> toolMap,
                             RunnableParams params,
                             String conversationId,
                             String parentSessionId,
                             InterruptContext interruptCtx,
                             Sinks.Many<AgentStreamEvent> sink,
                             Object emitLock,
                             ExecutorService executor,
                             AllDoneCallback allDone) {
        executeAsync(calls, toolMap, params, conversationId, parentSessionId, interruptCtx,
                sink, emitLock, executor, null, null, allDone);
    }

    /** 二期 HITL 扩展版：支持串行队列 + 60s 挂起预落盘 + Park 截断回调 */
    public void executeAsync(List<MergedToolCall> calls,
                             Map<String, ToolCallback> toolMap,
                             RunnableParams params,
                             String conversationId,
                             String parentSessionId,
                             InterruptContext interruptCtx,
                             Sinks.Many<AgentStreamEvent> sink,
                             Object emitLock,
                             ExecutorService executor,
                             PreParkHook preParkHook,
                             ParkCallback onPark,
                             AllDoneCallback allDone) {
        executeAsync(calls, toolMap, params, conversationId, parentSessionId, interruptCtx,
                sink, emitLock, executor, preParkHook, onPark, null, allDone);
    }

    /** 扩展版：支持透传当轮调用工具前已输出的文本 roundText */
    public void executeAsync(List<MergedToolCall> calls,
                             Map<String, ToolCallback> toolMap,
                             RunnableParams params,
                             String conversationId,
                             String parentSessionId,
                             InterruptContext interruptCtx,
                             Sinks.Many<AgentStreamEvent> sink,
                             Object emitLock,
                             ExecutorService executor,
                             PreParkHook preParkHook,
                             ParkCallback onPark,
                             String roundText,
                             AllDoneCallback allDone) {
        // 单步 Span 归属快照：在批量入口一次性抓取，避免工作线程读到下一轮被改写的字段
        SpanHint spanHint = captureSpanHint(params, conversationId);
        boolean hasSerial = calls.stream().anyMatch(c ->
                isSerialTool(c.name()) || toolMap.get(c.name()) instanceof SubAgentTool);
        if (hasSerial) {
            executeSerialAsync(calls, toolMap, params, conversationId, parentSessionId, interruptCtx,
                    sink, emitLock, executor, preParkHook, onPark, roundText, spanHint, allDone);
            return;
        }
        int n = calls.size();
        AtomicReferenceArray<ToolExecutionOutcome> outcomes = new AtomicReferenceArray<>(n);
        AtomicInteger remaining = new AtomicInteger(n);
        AtomicBoolean parked = new AtomicBoolean(false);
        Object parallelLock = new Object();
        Consumer<AgentStreamEvent> stepEmitter = ev -> emit(sink, emitLock, ev);

        for (int i = 0; i < n; i++) {
            final int index = i;
            final MergedToolCall call = calls.get(i);
            final Consumer<String> preParkSaver = preParkHook == null ? null : decId -> {
                List<ToolExecutionOutcome> completedSnapshot;
                List<MergedToolCall> remainingSnapshot;
                synchronized (parallelLock) {
                    completedSnapshot = collectCompletedExcluding(outcomes, index);
                    remainingSnapshot = collectUnfinishedExcluding(calls, outcomes, index);
                }
                preParkHook.onPrePark(decId, call, remainingSnapshot, completedSnapshot);
            };
            executor.execute(() -> {
                ToolExecutionOutcome outcome;
                try {
                    outcome = executeOne(call, toolMap, params, conversationId,
                            parentSessionId, interruptCtx, stepEmitter, sink, emitLock,
                            null, null, preParkSaver, null, roundText, spanHint);
                } catch (HitlParkException parkEx) {
                    List<ToolExecutionOutcome> completedSnapshot = null;
                    List<MergedToolCall> remainingSnapshot = null;
                    boolean shouldPark = false;
                    synchronized (parallelLock) {
                        if (parked.compareAndSet(false, true)) {
                            shouldPark = true;
                            completedSnapshot = collectCompletedExcluding(outcomes, index);
                            remainingSnapshot = collectUnfinishedExcluding(calls, outcomes, index);
                        }
                    }
                    if (shouldPark && onPark != null) {
                        for (ToolExecutionOutcome o : completedSnapshot) {
                            emit(sink, emitLock, AgentStreamEvent.toolEnd(o.name(), o.id(), o.result(), o.success()));
                        }
                        onPark.onPark(parkEx.getDecisionId(), call, remainingSnapshot, completedSnapshot);
                    }
                    return;
                }
                boolean emitAll = false;
                synchronized (parallelLock) {
                    if (parked.get()) {
                        return;
                    }
                    outcomes.set(index, outcome);
                    if (remaining.decrementAndGet() == 0) {
                        emitAll = true;
                    }
                }
                if (emitAll) {
                    // 全部完成：按原始顺序统一发 ToolEnd（失败也发，success=false，前端徽章才能落地不再空转）
                    for (int k = 0; k < n; k++) {
                        ToolExecutionOutcome o = outcomes.get(k);
                        if (o != null) {
                            emit(sink, emitLock, AgentStreamEvent.toolEnd(o.name(), o.id(), o.result(), o.success()));
                        }
                    }
                    List<ToolExecutionOutcome> ordered = new ArrayList<>(n);
                    for (int k = 0; k < n; k++) {
                        ordered.add(outcomes.get(k));
                    }
                    allDone.accept(ordered);
                }
            });
        }
    }

    private static List<ToolExecutionOutcome> collectCompletedExcluding(
            AtomicReferenceArray<ToolExecutionOutcome> outcomes, int excludeIndex) {
        List<ToolExecutionOutcome> completed = new ArrayList<>();
        for (int k = 0; k < outcomes.length(); k++) {
            if (k != excludeIndex) {
                ToolExecutionOutcome o = outcomes.get(k);
                if (o != null) {
                    completed.add(o);
                }
            }
        }
        return completed;
    }

    private static List<MergedToolCall> collectUnfinishedExcluding(
            List<MergedToolCall> calls, AtomicReferenceArray<ToolExecutionOutcome> outcomes, int excludeIndex) {
        List<MergedToolCall> unfinished = new ArrayList<>();
        for (int k = 0; k < calls.size(); k++) {
            if (k != excludeIndex && outcomes.get(k) == null) {
                unfinished.add(calls.get(k));
            }
        }
        return unfinished;
    }

    /**
     * 二期 HITL 串行队列执行：按 ordinal 逐个执行，单个完成立即发射 TOOL_END；
     * 任一工具触发 HitlParkException 或 REJECT_ALL 时，立即截断后续工具绝不偷跑。
     */
    private void executeSerialAsync(List<MergedToolCall> calls,
                                    Map<String, ToolCallback> toolMap,
                                    RunnableParams params,
                                    String conversationId,
                                    String parentSessionId,
                                    InterruptContext interruptCtx,
                                    Sinks.Many<AgentStreamEvent> sink,
                                    Object emitLock,
                                    ExecutorService executor,
                                    PreParkHook preParkHook,
                                    ParkCallback onPark,
                                    String roundText,
                                    SpanHint spanHint,
                                    AllDoneCallback allDone) {
        Consumer<AgentStreamEvent> stepEmitter = ev -> emit(sink, emitLock, ev);
        executor.execute(() -> {
            int n = calls.size();
            List<Integer> serialIndices = new ArrayList<>();
            for (int i = 0; i < n; i++) {
                if (isSerialTool(calls.get(i).name())) {
                    serialIndices.add(i);
                }
            }
            int totalSerial = serialIndices.size();
            List<ToolExecutionOutcome> outcomes = new ArrayList<>(n);
            boolean rejectAllTriggered = false;

            for (int i = 0; i < n; i++) {
                MergedToolCall call = calls.get(i);
                if (interruptCtx != null && interruptCtx.isInterrupted()) {
                    return;
                }
                if (rejectAllTriggered) {
                    outcomes.add(markToolNotStarted(call, toolMap, params, sink, emitLock));
                    continue;
                }

                ToolExecutionContext.HitlQueueInfo queueInfo = buildQueueInfo(calls, serialIndices, i, totalSerial);
                final int idx = i;
                final List<MergedToolCall> remForPrePark = idx + 1 < n ? calls.subList(idx + 1, n) : List.of();
                Consumer<String> preParkSaver = preParkHook == null ? null
                        : decId -> preParkHook.onPrePark(decId, call, remForPrePark, List.copyOf(outcomes));
                AtomicBoolean rejectAllFlag = new AtomicBoolean(false);

                ToolExecutionOutcome outcome;
                try {
                    outcome = executeOne(call, toolMap, params, conversationId,
                            parentSessionId, interruptCtx, stepEmitter, sink, emitLock,
                            queueInfo, null, preParkSaver, rejectAllFlag, roundText, spanHint);
                } catch (HitlParkException parkEx) {
                    log.info("[ToolCallExecutor] HITL 工具超时挂起，截断后续 {} 个工具: tool={}, decisionId={}",
                            Math.max(0, n - 1 - i), call.name(), parkEx.getDecisionId());
                    if (onPark != null) {
                        List<MergedToolCall> rem = i + 1 < n ? calls.subList(i + 1, n) : List.of();
                        onPark.onPark(parkEx.getDecisionId(), call, rem, List.copyOf(outcomes));
                    }
                    return;
                }

                emit(sink, emitLock, AgentStreamEvent.toolEnd(outcome.name(), outcome.id(),
                        outcome.result(), outcome.success()));
                outcomes.add(outcome);
                if (rejectAllFlag.get()) {
                    rejectAllTriggered = true;
                }
            }
            allDone.accept(outcomes);
        });
    }

    /** 构造当前工具在串行审批队列中的位置与后续预览 */
    public static ToolExecutionContext.HitlQueueInfo buildQueueInfo(List<MergedToolCall> calls,
                                                                     List<Integer> serialIndices,
                                                                     int currentIdx,
                                                                     int totalSerial) {
        int pos = serialIndices.indexOf(currentIdx);
        if (pos < 0 || totalSerial <= 0) {
            return null;
        }
        List<ToolExecutionContext.HitlQueueItem> upcoming = new ArrayList<>();
        for (int k = pos + 1; k < serialIndices.size(); k++) {
            MergedToolCall next = calls.get(serialIndices.get(k));
            upcoming.add(new ToolExecutionContext.HitlQueueItem(next.id(), next.name(), next.arguments()));
        }
        return new ToolExecutionContext.HitlQueueInfo(pos + 1, totalSerial, upcoming);
    }

    /** 标记被【全部拒绝】截断的未执行工具为 TOOL_NOT_STARTED */
    public ToolExecutionOutcome markToolNotStarted(MergedToolCall call,
                                                   Map<String, ToolCallback> toolMap,
                                                   RunnableParams params,
                                                   Sinks.Many<AgentStreamEvent> sink,
                                                   Object emitLock) {
        ToolCallback callback = toolMap.get(call.name());
        String effectiveArgs = normalizeArgs(call.arguments());
        if (callback != null) {
            effectiveArgs = injectToolParams(effectiveArgs, callback, params);
        }
        emit(sink, emitLock, AgentStreamEvent.toolStart(call.name(), call.id(), maskSensitiveArgs(effectiveArgs)));
        String skippedJson = "{\"status\":\"TOOL_NOT_STARTED\",\"message\":\"前序审批已全部拒绝，后续操作已取消\"}";
        emit(sink, emitLock, AgentStreamEvent.toolEnd(call.name(), call.id(), skippedJson, false));
        String modelResult = "TOOL_NOT_STARTED: 前序操作已被用户【全部拒绝】，本工具未执行。";
        return new ToolExecutionOutcome(call.id(), call.name(), effectiveArgs, modelResult, false);
    }

    /**
     * 恢复重放通道（M3）：同步执行单个工具调用，含 ToolStart 发射与 toolParams 注入。
     * ToolEnd 不在此发（成功与否由调用方 {@code AgentLoopExecutor} 决定），
     * 失败时返回错误 JSON 的 outcome、不抛异常——与批量通道同一自愈语义。
     */
    public ToolExecutionOutcome executeSync(MergedToolCall call,
                                            Map<String, ToolCallback> toolMap,
                                            RunnableParams params,
                                            String conversationId,
                                            Sinks.Many<AgentStreamEvent> sink,
                                            Object emitLock) {
        return executeSync(call, toolMap, params, conversationId, null, null, sink, emitLock);
    }

    /** M-SA1 扩展版恢复重放：同样注入 parentSessionId / stepEmitter / interruptContext */
    public ToolExecutionOutcome executeSync(MergedToolCall call,
                                            Map<String, ToolCallback> toolMap,
                                            RunnableParams params,
                                            String conversationId,
                                            String parentSessionId,
                                            InterruptContext interruptCtx,
                                            Sinks.Many<AgentStreamEvent> sink,
                                            Object emitLock) {
        return executeSync(call, toolMap, params, conversationId, parentSessionId, interruptCtx,
                sink, emitLock, null, null, null, null);
    }

    /** 二期 HITL 恢复重放通道：支持携带 queueInfo / resumeDecisionId / preParkSaver / rejectAllFlag */
    public ToolExecutionOutcome executeSync(MergedToolCall call,
                                            Map<String, ToolCallback> toolMap,
                                            RunnableParams params,
                                            String conversationId,
                                            String parentSessionId,
                                            InterruptContext interruptCtx,
                                            Sinks.Many<AgentStreamEvent> sink,
                                            Object emitLock,
                                            ToolExecutionContext.HitlQueueInfo queueInfo,
                                            String resumeDecisionId,
                                            Consumer<String> preParkSaver,
                                            AtomicBoolean rejectAllFlag) {
        Consumer<AgentStreamEvent> stepEmitter = ev -> emit(sink, emitLock, ev);
        return executeOne(call, toolMap, params, conversationId, parentSessionId, interruptCtx,
                stepEmitter, sink, emitLock, queueInfo, resumeDecisionId, preParkSaver, rejectAllFlag,
                null, captureSpanHint(params, conversationId));
    }

    /** 单个工具调用（同步执行，含 ToolStart 发射与 toolParams 注入） */
    private ToolExecutionOutcome executeOne(MergedToolCall call,
                                            Map<String, ToolCallback> toolMap,
                                            RunnableParams params,
                                            String conversationId,
                                            String parentSessionId,
                                            InterruptContext interruptCtx,
                                            Consumer<AgentStreamEvent> stepEmitter,
                                            Sinks.Many<AgentStreamEvent> sink,
                                            Object emitLock,
                                            ToolExecutionContext.HitlQueueInfo queueInfo,
                                            String resumeDecisionId,
                                            Consumer<String> preParkSaver,
                                            AtomicBoolean rejectAllFlag,
                                            String roundText,
                                            SpanHint spanHint) {
        ToolCallback callback = toolMap.get(call.name());
        String effectiveArgs = normalizeArgs(call.arguments());

        if (callback != null) {
            effectiveArgs = injectToolParams(effectiveArgs, callback, params);
        }

        emit(sink, emitLock, AgentStreamEvent.toolStart(call.name(), call.id(), maskSensitiveArgs(effectiveArgs)));

        // 单步 Span 埋点（纯旁路）：先绑定 toolCallId 线程上下文（供工具内外部 HTTP 归属），
        // finally 记录精确毫秒耗时并恢复外层快照；埋点异常全自吞，不改变工具返回值/异常/超时语义
        long spanStartedAt = System.currentTimeMillis();
        TraceSpanContext.Scope spanScope = TraceSpanContext.open(
                spanHint.conversationId(), spanHint.sessionId(), spanHint.round(),
                call.id(), spanHint.agentCode());
        boolean spanSuccess = false;
        String spanError = null;
        try {
            if (callback == null) {
                String err = "{\"error\":\"不存在名为 '" + call.name() + "' 的工具\",\"tool\":\"" + call.name() + "\"}";
                log.warn("工具不存在: {}", call.name());
                spanError = "工具不存在: " + call.name();
                return new ToolExecutionOutcome(call.id(), call.name(), effectiveArgs, err, false);
            }

            String result;
            boolean success;
            try {
                Map<String, Object> ctxMap = new LinkedHashMap<>();
                ctxMap.put("userId", params.getUserId() == null ? "" : params.getUserId());
                ctxMap.put("conversationId", conversationId);
                ctxMap.put("runnableParams", params);
                ctxMap.put("toolCallId", call.id());
                if (parentSessionId != null) {
                    ctxMap.put("parentSessionId", parentSessionId);
                }
                if (stepEmitter != null) {
                    ctxMap.put("stepEmitter", stepEmitter);
                }
                if (interruptCtx != null) {
                    ctxMap.put("interruptContext", interruptCtx);
                }
                ToolContext toolContext = new ToolContext(ctxMap);
                // UI_BLOCK 归轮：子 Agent 取父会话（根轮次）sessionId，主 Agent 取本次执行 sessionId
                String rootSessionId = (params != null && params.isSubAgent()
                        && params.getParentSessionId() != null && !params.getParentSessionId().isBlank())
                        ? params.getParentSessionId() : parentSessionId;
                ToolExecutionContext.set(params, conversationId, call.id(), call.name(), stepEmitter,
                        queueInfo, resumeDecisionId, preParkSaver, rejectAllFlag, rootSessionId, roundText);
                try {
                    result = callback.call(effectiveArgs, toolContext);
                } finally {
                    ToolExecutionContext.clear();
                }
                if (result == null) {
                    result = "{\"error\":\"工具返回空结果\",\"tool\":\"" + call.name() + "\"}";
                    success = false;
                    spanError = "工具返回空结果";
                } else {
                    success = true;
                }
            } catch (HitlParkException parkEx) {
                throw parkEx;
            } catch (Exception e) {
                HitlParkException parkEx = unwrapHitlParkException(e);
                if (parkEx != null) {
                    throw parkEx;
                }
                log.warn("工具执行失败: {} - {}", call.name(), e.getMessage());
                result = errorJson(call.name(), "工具调用失败：" + safeMessage(e));
                success = false;
                spanError = safeMessage(e);
            }
            spanSuccess = success;
            return new ToolExecutionOutcome(call.id(), call.name(), effectiveArgs, result, success);
        } catch (RuntimeException e) {
            if (e instanceof HitlParkException || unwrapHitlParkException(e) != null) {
                // HITL 正常挂起等待人工：不是失败（否则块 3「success=false 即报错」会把等待全部计成 ❌），
                // 固定文案便于上层与真实失败区分；异常照旧向上抛，挂起语义不变
                spanSuccess = true;
                spanError = "HITL挂起等待人工处理";
            } else {
                // 其余原生语义异常：只补 Span 失败摘要，异常照旧向上抛（不被埋点吞掉）
                spanError = String.valueOf(e);
            }
            throw e;
        } finally {
            spanScope.close();
            recordToolSpan(spanHint, call, spanTypeOf(callback, call.name()),
                    spanStartedAt, System.currentTimeMillis(), spanSuccess, spanError);
        }
    }

    /**
     * toolParams 白名单注入：解析工具 inputSchema 的 properties 键，
     * toolParams 中命中键名的强制覆盖进 args（LLM 漏填→补、乱填→覆盖），不暴露给 LLM。
     * 任一环节解析失败保持原 args 不变（fail-safe 不 fail-stop）。
     */
    String injectToolParams(String arguments, ToolCallback callback, RunnableParams params) {
        if (params == null || params.getToolParams().isEmpty()) {
            return arguments;
        }
        try {
            @SuppressWarnings("unchecked")
            Map<String, Object> argsMap = mapper.readValue(arguments, Map.class);
            JsonNode schema = mapper.readTree(callback.getToolDefinition().inputSchema());
            JsonNode props = schema.path("properties");
            Iterator<String> keys = props.fieldNames();
            boolean changed = false;
            while (keys.hasNext()) {
                String key = keys.next();
                Object value = params.getToolParams().get(key);
                if (value != null) {
                    argsMap.put(key, value);
                    changed = true;
                }
            }
            return changed ? mapper.writeValueAsString(argsMap) : arguments;
        } catch (Exception e) {
            log.debug("toolParams 注入失败，保持原参数: {}", e.getMessage());
            return arguments;
        }
    }

    /** 对外发射 TOOL_START 时脱敏敏感凭证字段（token/password/secret），防止明文暴露到前端 UI */
    private String maskSensitiveArgs(String argsJson) {
        if (argsJson == null || argsJson.isBlank() || !argsJson.contains("\"")) {
            return argsJson;
        }
        try {
            @SuppressWarnings("unchecked")
            Map<String, Object> map = mapper.readValue(argsJson, Map.class);
            boolean masked = false;
            for (String key : List.of("token", "accessToken", "password", "secret", "authorization")) {
                if (map.containsKey(key) && map.get(key) != null && !String.valueOf(map.get(key)).isBlank()) {
                    map.put(key, "***");
                    masked = true;
                }
            }
            return masked ? mapper.writeValueAsString(map) : argsJson;
        } catch (Exception ignored) {
            return argsJson;
        }
    }

    private static String normalizeArgs(String arguments) {
        if (arguments == null || arguments.isBlank()) {
            return "{}";
        }
        return arguments.trim();
    }

    private static String errorJson(String toolName, String reason) {
        String safe = reason == null ? "未知原因" : reason.replace("\"", "'");
        return "{\"error\":\"" + toolName + " " + safe + "\",\"tool\":\"" + toolName + "\"}";
    }

    private static String safeMessage(Exception e) {
        String msg = e.getMessage();
        return (msg == null || msg.isBlank()) ? e.getClass().getSimpleName() : msg;
    }

    /** 穿透 Spring AI MethodToolCallback 等包装异常（如 ToolExecutionException），还原 HitlParkException */
    private static HitlParkException unwrapHitlParkException(Throwable t) {
        Throwable cur = t;
        for (int i = 0; i < 12 && cur != null; i++) {
            if (cur instanceof HitlParkException hpe) {
                return hpe;
            }
            cur = cur.getCause();
        }
        return null;
    }

    // ==================== 工具单步 Span 埋点（纯旁路） ====================

    /**
     * 单步 Span 归属快照：批量执行入口一次性抓取会话/轮次/Agent 标识，
     * 避免工作线程在轮次切换后读到被改写的字段。
     */
    private record SpanHint(TraceCollector collector, String conversationId, String sessionId,
                            int round, String agentCode) {
    }

    /** 抓取当前轮次的 Span 归属快照（collector 为 null 时仅维护 toolCallId 上下文，不回调采集器） */
    private SpanHint captureSpanHint(RunnableParams params, String conversationId) {
        String agentCode = (params != null && params.getAgentCode() != null && !params.getAgentCode().isBlank())
                ? params.getAgentCode() : "router";
        // 归一口径与 openSession/trace 一致：子 Agent 的 Span 挂到根会话，列表按 conversationId 聚合才不漏
        String rootConvId = params != null ? params.effectiveRootConversationId() : conversationId;
        String effConvId = (rootConvId == null || rootConvId.isBlank()) ? conversationId : rootConvId;
        String sessionId = spanSessionId == null ? "" : spanSessionId;
        return new SpanHint(traceCollector, effConvId, sessionId, spanRound, agentCode);
    }

    /**
     * spanType 判定（零 LLM 成本纯规则）：
     * 子智能体委派工具 → subagent；人工交互工具（ask_user_question / confirm_plan /
     * open_fill_* / open_review_*）→ hitl；其余 → tool。
     */
    static String spanTypeOf(ToolCallback callback, String toolName) {
        if (callback instanceof SubAgentTool) {
            return TraceCollector.SPAN_SUBAGENT;
        }
        String name = toolName == null ? "" : toolName;
        if (HITL_TOOLS.contains(name)) {
            return TraceCollector.SPAN_HITL;
        }
        for (String prefix : HITL_TOOL_PREFIXES) {
            if (name.startsWith(prefix)) {
                return TraceCollector.SPAN_HITL;
            }
        }
        return TraceCollector.SPAN_TOOL;
    }

    /** 旁路回调采集器记录单步 Span：任何异常（含采集器内部抛错）一律自吞，绝不影响工具主流程 */
    private void recordToolSpan(SpanHint spanHint, MergedToolCall call, String spanType,
                                long startedAt, long endedAt, boolean success, String errorMessage) {
        TraceCollector collector = spanHint.collector();
        if (collector == null) {
            return;
        }
        try {
            collector.recordToolSpan(new TraceCollector.ToolSpan(
                    spanHint.conversationId(), spanHint.sessionId(), spanHint.round(),
                    call.id(), spanHint.agentCode(), call.name(), spanType,
                    startedAt, endedAt, Math.max(0L, endedAt - startedAt),
                    success, truncate(errorMessage, SPAN_ERROR_MAX_LENGTH)));
        } catch (Exception e) {
            log.debug("[ToolCallExecutor] recordToolSpan 失败（旁路自吞，不影响工具执行）: tool={}, toolCallId={}",
                    call.name(), call.id(), e);
        }
    }

    private static String truncate(String text, int max) {
        if (text == null) {
            return null;
        }
        return text.length() <= max ? text : text.substring(0, max);
    }

    private static void emit(Sinks.Many<AgentStreamEvent> sink, Object lock, AgentStreamEvent event) {
        synchronized (lock) {
            sink.tryEmitNext(event);
        }
    }
}
