package com.llmetor.miniagentx.agent;

import com.llmetor.miniagentx.interrupt.HitlParkException;
import com.llmetor.miniagentx.model.AgentStreamEvent;
import com.llmetor.miniagentx.model.RunnableParams;
import com.llmetor.miniagentx.trace.CompositeTraceCollector;
import com.llmetor.miniagentx.trace.TraceCollector;
import com.llmetor.miniagentx.trace.TraceSpanContext;
import org.junit.jupiter.api.Test;
import org.springframework.ai.chat.messages.Message;
import org.springframework.ai.chat.model.ToolContext;
import org.springframework.ai.tool.ToolCallback;
import org.springframework.ai.tool.definition.ToolDefinition;
import reactor.core.publisher.Sinks;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Supplier;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 工具单步 Span 埋点单测（链路追踪块 1）：覆盖并行/串行/同步恢复三通道、
 * spanType 纯规则判定、TraceSpanContext 嵌套恢复、采集器异常旁路自吞。
 */
class ToolCallExecutorTraceTest {

    private static final String CONV = "conv_trace_1";
    private static final String SESSION = "sess_trace_1";

    // ==================== 测试替身 ====================

    /** 记录全部 ToolSpan 的采集器 */
    private static final class RecordingCollector implements TraceCollector {
        final List<ToolSpan> spans = new CopyOnWriteArrayList<>();

        @Override
        public void recordToolSpan(ToolSpan span) {
            spans.add(span);
        }

        @Override
        public void trace(String sessionId, String conversationId, int round,
                          List<Message> inputMessages, String outputData, String think,
                          long promptTokens, long completionTokens, long durationMs,
                          long thinkDurationMs, boolean success, String errorMessage) {
        }
    }

    /** recordToolSpan 必抛异常的采集器：验证旁路自吞不影响工具主流程 */
    private static final class ThrowingCollector implements TraceCollector {
        final AtomicInteger calls = new AtomicInteger();

        @Override
        public void recordToolSpan(ToolSpan span) {
            calls.incrementAndGet();
            throw new IllegalStateException("collector down");
        }

        @Override
        public void trace(String sessionId, String conversationId, int round,
                          List<Message> inputMessages, String outputData, String think,
                          long promptTokens, long completionTokens, long durationMs,
                          long thinkDurationMs, boolean success, String errorMessage) {
        }
    }

    /** 纯函数工具：可返回固定结果或抛异常 */
    private static ToolCallback callback(String name, Supplier<String> body) {
        return new ToolCallback() {
            @Override
            public ToolDefinition getToolDefinition() {
                return ToolDefinition.builder()
                        .name(name)
                        .description("测试工具")
                        .inputSchema("{\"type\":\"object\",\"properties\":{}}")
                        .build();
            }

            @Override
            public String call(String toolInput) {
                return body.get();
            }

            @Override
            public String call(String toolInput, ToolContext toolContext) {
                return body.get();
            }
        };
    }

    /** 真实 SubAgentTool 子类（instanceof 判定走 subagent 分支，不真正拉起子 Agent） */
    private static SubAgentTool subAgentTool(String name) {
        return new SubAgentTool(name, "data-analysis", "测试子智能体", () -> {
            throw new UnsupportedOperationException("测试不拉起真实子 Agent");
        }) {
            @Override
            public String call(String toolInput) {
                return "子助手已完成";
            }

            @Override
            public String call(String toolInput, ToolContext toolContext) {
                return "子助手已完成";
            }
        };
    }

    private static Map<String, ToolCallback> toolMap(ToolCallback... callbacks) {
        Map<String, ToolCallback> map = new LinkedHashMap<>();
        for (ToolCallback cb : callbacks) {
            map.put(cb.getToolDefinition().name(), cb);
        }
        return map;
    }

    private static RunnableParams params() {
        return RunnableParams.builder().conversationId(CONV).userId("u1").build();
    }

    /** 走并行/串行批量通道并等待全部完成 */
    private static List<ToolCallExecutor.ToolExecutionOutcome> runAsync(
            ToolCallExecutor executor, List<ToolCallExecutor.MergedToolCall> calls,
            Map<String, ToolCallback> toolMap) throws Exception {
        return runAsync(executor, calls, toolMap, params(), CONV);
    }

    private static List<ToolCallExecutor.ToolExecutionOutcome> runAsync(
            ToolCallExecutor executor, List<ToolCallExecutor.MergedToolCall> calls,
            Map<String, ToolCallback> toolMap, RunnableParams params, String conversationId) throws Exception {
        CompletableFuture<List<ToolCallExecutor.ToolExecutionOutcome>> done = new CompletableFuture<>();
        Sinks.Many<AgentStreamEvent> sink = Sinks.many().unicast().onBackpressureBuffer();
        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            executor.executeAsync(calls, toolMap, params, conversationId, SESSION, null, sink, new Object(), pool,
                    done::complete);
            return done.get(5, TimeUnit.SECONDS);
        } finally {
            pool.shutdownNow();
        }
    }

    // ==================== 场景 1：普通工具成功（并行通道） ====================

    @Test
    void normalToolParallelRecordsSingleToolSpan() throws Exception {
        RecordingCollector collector = new RecordingCollector();
        ToolCallExecutor executor = new ToolCallExecutor();
        executor.setTraceContext(collector, SESSION, 2);

        AtomicReference<TraceSpanContext.Info> boundInTool = new AtomicReference<>();
        Map<String, ToolCallback> tools = toolMap(callback("query_data", () -> {
            boundInTool.set(TraceSpanContext.current());
            return "{\"rows\":3}";
        }));
        List<ToolCallExecutor.MergedToolCall> calls = List.of(
                new ToolCallExecutor.MergedToolCall("call_1", "query_data", "{}"));

        List<ToolCallExecutor.ToolExecutionOutcome> outcomes = runAsync(executor, calls, tools);

        assertEquals(1, outcomes.size());
        assertTrue(outcomes.get(0).success(), "工具执行成功语义不变");
        assertEquals("{\"rows\":3}", outcomes.get(0).result(), "返回值语义不变");

        // 工具执行线程内已绑定上下文（供工具内外部 HTTP 拦截归属 toolCallId）
        assertNotNull(boundInTool.get(), "工具执行期间必须绑定 TraceSpanContext");
        assertEquals("call_1", boundInTool.get().toolCallId());
        assertEquals(SESSION, boundInTool.get().sessionId());
        // 工具结束后线程上下文已清理，不污染线程池
        assertNull(TraceSpanContext.current(), "工具执行结束后上下文必须清理");

        assertEquals(1, collector.spans.size(), "每次工具执行恰好回调一次 recordToolSpan");
        TraceCollector.ToolSpan span = collector.spans.get(0);
        assertEquals(CONV, span.conversationId());
        assertEquals(SESSION, span.sessionId());
        assertEquals(2, span.round());
        assertEquals("call_1", span.toolCallId());
        assertEquals("router", span.agentCode());
        assertEquals("query_data", span.toolName());
        assertEquals(TraceCollector.SPAN_TOOL, span.spanType());
        assertTrue(span.success());
        assertNull(span.errorMessage());
        assertTrue(span.startedAt() > 0L, "startedAt 应为毫秒时间戳");
        assertTrue(span.endedAt() >= span.startedAt(), "endedAt 不早于 startedAt");
        assertTrue(span.durationMs() >= 0L);
        assertEquals(span.endedAt() - span.startedAt(), span.durationMs(), "durationMs 必须等于起止差");
    }

    // ==================== 场景 2：工具失败 ====================

    @Test
    void failingToolKeepsErrorSemanticsAndRecordsFailureSpan() throws Exception {
        RecordingCollector collector = new RecordingCollector();
        ToolCallExecutor executor = new ToolCallExecutor();
        executor.setTraceContext(collector, SESSION, 1);

        Map<String, ToolCallback> tools = toolMap(callback("query_data", () -> {
            throw new IllegalStateException("数据库连接失败");
        }));
        List<ToolCallExecutor.MergedToolCall> calls = List.of(
                new ToolCallExecutor.MergedToolCall("call_err", "query_data", "{}"));

        List<ToolCallExecutor.ToolExecutionOutcome> outcomes = runAsync(executor, calls, tools);

        // 原语义：异常被折叠为错误 JSON 回灌（success=false），不向上抛
        assertEquals(1, outcomes.size());
        assertFalse(outcomes.get(0).success());
        assertTrue(outcomes.get(0).result().contains("工具调用失败"),
                "错误 JSON 语义不变: " + outcomes.get(0).result());

        assertEquals(1, collector.spans.size());
        TraceCollector.ToolSpan span = collector.spans.get(0);
        assertFalse(span.success());
        assertNotNull(span.errorMessage());
        assertTrue(span.errorMessage().contains("数据库连接失败"),
                "errorMessage 应带异常摘要: " + span.errorMessage());
        assertEquals(TraceCollector.SPAN_TOOL, span.spanType());
    }

    // ==================== 场景 2b：HITL 挂起不算失败，异常照旧向上抛 ====================

    @Test
    void hitlParkExceptionPropagatesAndRecordsNonFailureSpan() {
        RecordingCollector collector = new RecordingCollector();
        ToolCallExecutor executor = new ToolCallExecutor();
        executor.setTraceContext(collector, SESSION, 3);

        Map<String, ToolCallback> tools = toolMap(callback("confirm_plan", () -> {
            throw new HitlParkException("dec_1", "等待人工审批超时");
        }));

        HitlParkException thrown = assertThrows(HitlParkException.class, () ->
                        executor.executeSync(new ToolCallExecutor.MergedToolCall("call_park", "confirm_plan", "{}"),
                                tools, params(), CONV, SESSION, null,
                                Sinks.many().unicast().onBackpressureBuffer(), new Object()),
                "HITL 挂起异常必须按原语义向上抛，不被埋点吞掉");

        assertEquals("dec_1", thrown.getDecisionId(), "decisionId 语义不变");
        assertNull(TraceSpanContext.current(), "异常路径也必须清理线程上下文");

        assertEquals(1, collector.spans.size(), "挂起也记一条 Span 便于展示等待窗口");
        TraceCollector.ToolSpan span = collector.spans.get(0);
        assertTrue(span.success(), "HITL 挂起等待人工属正常流程，不得记为失败（避免块 3 错误数虚高）");
        assertEquals("HITL挂起等待人工处理", span.errorMessage(),
                "挂起必须用固定文案，便于与真实失败区分");
        assertEquals(TraceCollector.SPAN_HITL, span.spanType());
    }

    // ==================== 场景 3：HITL 工具 spanType（串行通道） ====================

    @Test
    void hitlToolsRecordedAsHitlSpanOnSerialPath() throws Exception {
        RecordingCollector collector = new RecordingCollector();
        ToolCallExecutor executor = new ToolCallExecutor();
        executor.setTraceContext(collector, SESSION, 4);

        List<ToolCallback> callbacks = List.of(
                callback("ask_user_question", () -> "已回复"),
                callback("confirm_plan", () -> "已确认"),
                callback("open_fill_form", () -> "已打开表单"),
                callback("open_review_task", () -> "已打开评审"));
        Map<String, ToolCallback> tools = toolMap(callbacks.toArray(new ToolCallback[0]));
        List<ToolCallExecutor.MergedToolCall> calls = List.of(
                new ToolCallExecutor.MergedToolCall("c1", "ask_user_question", "{}"),
                new ToolCallExecutor.MergedToolCall("c2", "confirm_plan", "{}"),
                new ToolCallExecutor.MergedToolCall("c3", "open_fill_form", "{}"),
                new ToolCallExecutor.MergedToolCall("c4", "open_review_task", "{}"));

        List<ToolCallExecutor.ToolExecutionOutcome> outcomes = runAsync(executor, calls, tools);

        assertEquals(4, outcomes.size(), "串行通道逐个执行，全部工具都产出结果");
        outcomes.forEach(o -> assertTrue(o.success()));
        assertEquals(4, collector.spans.size(), "串行通道每个工具都要记 Span");
        for (TraceCollector.ToolSpan span : collector.spans) {
            assertEquals(TraceCollector.SPAN_HITL, span.spanType(),
                    "人工交互工具应判定为 hitl: " + span.toolName());
            assertTrue(span.success());
        }
        assertEquals(List.of("c1", "c2", "c3", "c4"),
                collector.spans.stream().map(TraceCollector.ToolSpan::toolCallId).toList(),
                "工具按原始顺序执行并归属各自 toolCallId");
    }

    // ==================== 场景 3b：子智能体委派工具 spanType ====================

    @Test
    void subAgentToolRecordedAsSubagentSpan() throws Exception {
        RecordingCollector collector = new RecordingCollector();
        ToolCallExecutor executor = new ToolCallExecutor();
        executor.setTraceContext(collector, SESSION, 5);

        Map<String, ToolCallback> tools = toolMap(subAgentTool("call_data_analysis"));
        List<ToolCallExecutor.MergedToolCall> calls = List.of(
                new ToolCallExecutor.MergedToolCall("call_sub", "call_data_analysis", "{\"task\":\"统计\"}"));

        List<ToolCallExecutor.ToolExecutionOutcome> outcomes = runAsync(executor, calls, tools);

        assertEquals(1, outcomes.size());
        assertTrue(outcomes.get(0).success());
        assertEquals(1, collector.spans.size());
        assertEquals(TraceCollector.SPAN_SUBAGENT, collector.spans.get(0).spanType(),
                "SubAgentTool 应判定为 subagent");
        assertEquals("call_sub", collector.spans.get(0).toolCallId());
        assertEquals("router", collector.spans.get(0).agentCode(), "委派方为主路由");
    }

    // ==================== 场景 3c：子 Agent 内执行的工具归一到根会话 ====================

    @Test
    void subAgentExecutionNormalizesConversationIdToRoot() throws Exception {
        RecordingCollector collector = new RecordingCollector();
        ToolCallExecutor executor = new ToolCallExecutor();
        executor.setTraceContext(collector, "sess_sub_1", 1);

        RunnableParams subParams = RunnableParams.builder()
                .conversationId(CONV + "::data-analysis")
                .rootConversationId(CONV)
                .subAgent(true)
                .agentCode("data-analysis")
                .userId("u1")
                .build();
        Map<String, ToolCallback> tools = toolMap(callback("execute_sql", () -> "ok"));
        List<ToolCallExecutor.MergedToolCall> calls = List.of(
                new ToolCallExecutor.MergedToolCall("call_sub_sql", "execute_sql", "{}"));

        runAsync(executor, calls, tools, subParams, subParams.getConversationId());

        assertEquals(1, collector.spans.size());
        TraceCollector.ToolSpan span = collector.spans.get(0);
        assertEquals(CONV, span.conversationId(), "子 Agent 的工具 Span 必须归到根会话，保证按会话聚合不漏");
        assertEquals("sess_sub_1", span.sessionId(), "sessionId 为子会话 ID");
        assertEquals("data-analysis", span.agentCode(), "agentCode 为子 Agent 标识");
    }

    // ==================== 场景 4：TraceSpanContext 嵌套与恢复 ====================

    @Test
    void traceSpanContextNestedCloseRestoresOuterAndClears() {
        assertNull(TraceSpanContext.current(), "初始无上下文");

        try (TraceSpanContext.Scope outer =
                     TraceSpanContext.open(CONV, SESSION, 1, "call_outer", "router")) {
            assertEquals("call_outer", TraceSpanContext.currentToolCallId());

            try (TraceSpanContext.Scope inner =
                         TraceSpanContext.open(CONV, "sess_sub", 3, "call_inner", "data-analysis")) {
                TraceSpanContext.Info cur = TraceSpanContext.current();
                assertEquals("call_inner", cur.toolCallId());
                assertEquals(3, cur.round());
                assertEquals("sess_sub", cur.sessionId());
                assertEquals("data-analysis", cur.agentCode());
            }

            // 内层 close 后恢复外层快照，而非清空
            TraceSpanContext.Info restored = TraceSpanContext.current();
            assertNotNull(restored, "内层关闭后应恢复外层快照");
            assertEquals("call_outer", restored.toolCallId());
            assertEquals(SESSION, restored.sessionId());
            assertEquals(1, restored.round());
            assertEquals("router", restored.agentCode());
        }

        assertNull(TraceSpanContext.current(), "最外层关闭后必须清理");
        assertNull(TraceSpanContext.currentToolCallId());
    }

    @Test
    void traceSpanContextCloseIsIdempotentAndNeverThrows() {
        TraceSpanContext.Scope scope = TraceSpanContext.open(CONV, SESSION, 1, "call_1", "router");
        assertEquals("call_1", TraceSpanContext.current().toolCallId());
        scope.close();
        assertNull(TraceSpanContext.current());
        scope.close(); // 重复 close 幂等且不抛异常
        assertNull(TraceSpanContext.current());
    }

    // ==================== 场景 5：采集器异常旁路自吞 ====================

    @Test
    void throwingCollectorDoesNotAffectToolExecution() throws Exception {
        ThrowingCollector collector = new ThrowingCollector();
        ToolCallExecutor executor = new ToolCallExecutor();
        executor.setTraceContext(collector, SESSION, 1);

        Map<String, ToolCallback> tools = toolMap(callback("query_data", () -> "ok"));
        List<ToolCallExecutor.MergedToolCall> calls = List.of(
                new ToolCallExecutor.MergedToolCall("call_ok", "query_data", "{}"));

        List<ToolCallExecutor.ToolExecutionOutcome> outcomes = runAsync(executor, calls, tools);

        assertEquals(1, collector.calls.get(), "采集器确实被回调");
        assertEquals(1, outcomes.size());
        assertTrue(outcomes.get(0).success(), "采集器抛异常不得影响工具成功语义");
        assertEquals("ok", outcomes.get(0).result(), "返回值不得被埋点改变");
    }

    @Test
    void compositeCollectorForwardsAndIsolatesFailures() {
        RecordingCollector recording = new RecordingCollector();
        ThrowingCollector throwing = new ThrowingCollector();
        CompositeTraceCollector composite = new CompositeTraceCollector(List.of(throwing, recording));

        TraceCollector.ToolSpan span = new TraceCollector.ToolSpan(
                CONV, SESSION, 1, "call_1", "router", "query_data", TraceCollector.SPAN_TOOL,
                1000L, 1250L, 250L, true, null);
        composite.recordToolSpan(span); // 不抛异常

        assertEquals(1, throwing.calls.get());
        assertEquals(1, recording.spans.size(), "前序采集器抛异常不得阻断后续子采集器");
        assertSame(span, recording.spans.get(0));
    }

    // ==================== 场景 6：roundText 透传至 ToolExecutionContext ====================

    @Test
    void executeAsyncPropagatesRoundTextToToolContextAndClearsAfterward() throws Exception {
        ToolCallExecutor executor = new ToolCallExecutor();
        AtomicReference<String> seenParallel = new AtomicReference<>();
        AtomicReference<String> seenSerial = new AtomicReference<>();

        Map<String, ToolCallback> tools = toolMap(
                callback("query_data", () -> {
                    seenParallel.set(ToolExecutionContext.currentRoundText());
                    return "ok";
                }),
                callback("ask_user_question", () -> {
                    seenSerial.set(ToolExecutionContext.currentRoundText());
                    return "answered";
                }));

        CompletableFuture<List<ToolCallExecutor.ToolExecutionOutcome>> pDone = new CompletableFuture<>();
        CompletableFuture<List<ToolCallExecutor.ToolExecutionOutcome>> sDone = new CompletableFuture<>();
        Sinks.Many<AgentStreamEvent> sink = Sinks.many().unicast().onBackpressureBuffer();
        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            executor.executeAsync(
                    List.of(new ToolCallExecutor.MergedToolCall("p1", "query_data", "{}")),
                    tools, params(), CONV, SESSION, null, sink, new Object(), pool,
                    null, null, "并行前正文", pDone::complete);
            pDone.get(5, TimeUnit.SECONDS);
            assertEquals("并行前正文", seenParallel.get());

            executor.executeAsync(
                    List.of(new ToolCallExecutor.MergedToolCall("s1", "ask_user_question", "{}")),
                    tools, params(), CONV, SESSION, null, sink, new Object(), pool,
                    null, null, "| 项目 | 状态 |\n|---|---|", sDone::complete);
            sDone.get(5, TimeUnit.SECONDS);
            assertEquals("| 项目 | 状态 |\n|---|---|", seenSerial.get());
            assertNull(ToolExecutionContext.currentRoundText(), "执行结束后上下文必须清理");
        } finally {
            pool.shutdownNow();
        }
    }
}
