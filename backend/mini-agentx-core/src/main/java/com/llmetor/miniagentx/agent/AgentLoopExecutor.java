package com.llmetor.miniagentx.agent;

import com.llmetor.miniagentx.context.ContextCompactor;
import com.llmetor.miniagentx.context.ContextReloadTool;
import com.llmetor.miniagentx.context.InMemoryOffloadStore;
import com.llmetor.miniagentx.context.OffloadStore;
import com.llmetor.miniagentx.interrupt.HitlParkException;
import com.llmetor.miniagentx.interrupt.InterruptContext;
import com.llmetor.miniagentx.interrupt.PauseStateStore;
import com.llmetor.miniagentx.memory.AgentxSessionStore;
import com.llmetor.miniagentx.memory.MessageJsonSerializer;
import com.llmetor.miniagentx.model.AgentResult;
import com.llmetor.miniagentx.model.AgentStreamEvent;
import com.llmetor.miniagentx.model.PauseState;
import com.llmetor.miniagentx.model.RunnableParams;
import com.llmetor.miniagentx.model.ThinkingMode;
import com.llmetor.miniagentx.model.think.ThinkTagParser;
import com.llmetor.miniagentx.tools.search.DeferredToolRegistry;
import com.llmetor.miniagentx.tools.search.ToolSearchTool;
import com.llmetor.miniagentx.trace.TraceCollector;
import com.llmetor.miniagentx.utils.AnswerExtractor;
import com.llmetor.miniagentx.utils.JsonRepairUtil;
import com.llmetor.miniagentx.utils.MessageTextRenderer;
import com.llmetor.miniagentx.utils.SnowflakeIdGenerator;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.Message;
import org.springframework.ai.chat.messages.SystemMessage;
import org.springframework.ai.chat.messages.ToolResponseMessage;
import org.springframework.ai.chat.messages.UserMessage;
import org.springframework.ai.chat.metadata.Usage;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.chat.model.Generation;
import org.springframework.ai.chat.messages.AssistantMessage.ToolCall;
import org.springframework.ai.chat.prompt.Prompt;
import org.springframework.ai.converter.BeanOutputConverter;
import org.springframework.ai.model.tool.ToolCallingChatOptions;
import org.springframework.ai.tool.ToolCallback;
import reactor.core.Disposable;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.core.publisher.Sinks;
import reactor.core.scheduler.Schedulers;

import java.time.Duration;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

/**
 * ReAct 主循环执行器（一次 stream / resumeStream 调用一个实例）。
 *
 * <p>一轮 = 「LLM 流式调用 → chunk 聚合 → 分流（纯文本终止 / 工具调用续跑）」。
 * 四种停止条件：① 一轮内无 tool call（自然终止）② 达 maxRounds → forceFinal
 * 无工具强答 ③ interrupt → Paused ④ LLM 流错误且重试耗尽 → Error+Complete。
 *
 * <p>落库策略：循环期间零 DB 写入，终态一次落库（tryMarkPersisted CAS 幂等，
 * doFinally 兜底按 CANCEL 处理）。事件发射经共享锁串行化。
 *
 * <p>M3 恢复语义（resumeState 非空时从 PauseState 快照续跑，对应 docs/03 M3）：
 * <ul>
 *   <li>resumeQuery 为空：pendingToolCalls 本地真实重放（不重调 LLM），随后继续循环</li>
 *   <li>resumeQuery 非空：不重放工具（注入"已跳过"占位），追加澄清语包装的用户消息，
 *       由模型基于快照上下文自决策续跑</li>
 *   <li>恢复轮沿快照的 sessionId 落库（同一逻辑轮次），非 Paused 终态时删除快照</li>
 * </ul>
 */
public class AgentLoopExecutor {

    private static final Logger log = LoggerFactory.getLogger(AgentLoopExecutor.class);

    private final ChatModel chatModel;
    private final String instructions;
    private final List<ToolCallback> tools;
    private final Map<String, ToolCallback> toolMap;
    private final int maxRounds;
    private final int maxRetries;
    private final long retryIntervalMs;
    private final ThinkingMode thinkingMode;
    /** 非空 = 用户关"深度思考"：按模型把该 JSON 注入请求体 extra_body（null = 思考走模型默认） */
    private final String thinkingOffParam;
    private final AgentTaskManager taskManager;
    private final AgentxSessionStore sessionStore;   // null=不落库
    private final TraceCollector traceCollector;     // null=不审计（TraceCollector SPI：旧 TraceManager / 组合双写）
    private final PauseStateStore stateStore;        // null=中断不存快照
    private final MessageJsonSerializer serializer = new MessageJsonSerializer();
    private final ToolCallExecutor toolExecutor = new ToolCallExecutor();
    private final ExecutorService toolPool = Executors.newCachedThreadPool();

    private final String query;
    private final RunnableParams params;
    private final BeanOutputConverter<?> outputConverter;
    /** 非空 = 从快照恢复执行（resumeStream 通道） */
    private final PauseState resumeState;
    /** 恢复时用户补充消息（空 = 纯恢复） */
    private final String resumeQuery;

    // ==================== M7 上下文工程 ====================
    /** 延迟工具注册表（null = 不启用 tool_search，全部工具常驻） */
    private final DeferredToolRegistry deferredRegistry;
    /** 每请求发现会话：发现的工具请求内跨轮累积、请求间隔离 */
    private final DeferredToolRegistry.Session deferredSession;
    /** tool_search 工具（延迟目录为空时为 null） */
    private final ToolCallback toolSearchTool;
    /** 上下文压缩器（null = 不压缩） */
    private final ContextCompactor compactor;
    /** 循环熔断器（null = 未启用；Fix A，每请求一个实例、纯内存计数） */
    private final LoopGuard loopGuard;
    /** 执行计划同步提醒（TodoWrite 节奏护栏，每请求一个实例；无 TodoWrite 的会话零开销） */
    private final PlanSyncReminder planSyncReminder = new PlanSyncReminder();
    /** offload 存取（压缩启用时非空；context_reload 与取回共用） */
    private final OffloadStore offloadStore;
    /** context_reload 工具（压缩启用时非空） */
    private final ToolCallback contextReloadTool;
    /** 原始消息链（只增不减，永不被压缩污染）——original 视图落库来源 */
    private final List<Message> originalChain = new ArrayList<>();

    private final Sinks.Many<AgentStreamEvent> sink =
            Sinks.many().unicast().onBackpressureBuffer();
    private final Object emitLock = new Object();
    private final List<Message> messages = new ArrayList<>();
    private final Set<String> respondedToolCallIds = new LinkedHashSet<>();
    private final InterruptContext interruptCtx = new InterruptContext();
    private final AtomicBoolean persisted = new AtomicBoolean(false);
    private final AtomicBoolean terminalEmitted = new AtomicBoolean(false);
    private final AtomicReference<AgentResult> resultRef = new AtomicReference<>();

    private int historySize = 0;
    private int round = 0;
    private int retries = 0;
    private long totalPromptTokens = 0;
    private long totalCompletionTokens = 0;
    /** 首轮开始时间戳（毫秒）；0 = 尚未开跑。COMPLETE 事件据此带总耗时 */
    private long startAtMs = 0L;
    private String sessionId = SnowflakeIdGenerator.nextIdStr();
    private volatile RoundState current;

    public AgentLoopExecutor(ChatModel chatModel, String instructions, List<ToolCallback> tools,
                             int maxRounds, int maxRetries, long retryIntervalMs,
                             ThinkingMode thinkingMode, AgentTaskManager taskManager,
                             AgentxSessionStore sessionStore, TraceCollector traceCollector,
                             PauseStateStore stateStore,
                             String query, RunnableParams params) {
        this(chatModel, instructions, tools, maxRounds, maxRetries, retryIntervalMs, thinkingMode,
                taskManager, sessionStore, traceCollector, stateStore, query, params, null, null,
                null, null, null, null, null);
    }

    /** 恢复执行通道：resumeState 非空时从快照续跑（ReactAgent.resumeStream 专用） */
    public AgentLoopExecutor(ChatModel chatModel, String instructions, List<ToolCallback> tools,
                             int maxRounds, int maxRetries, long retryIntervalMs,
                             ThinkingMode thinkingMode, AgentTaskManager taskManager,
                             AgentxSessionStore sessionStore, TraceCollector traceCollector,
                             PauseStateStore stateStore,
                             String query, RunnableParams params,
                             PauseState resumeState, String resumeQuery) {
        this(chatModel, instructions, tools, maxRounds, maxRetries, retryIntervalMs, thinkingMode,
                taskManager, sessionStore, traceCollector, stateStore, query, params,
                resumeState, resumeQuery, null, null, null, null, null);
    }

    /**
     * M7 全参构造：deferredRegistry 非空启用 tool_search 延迟发现；
     * compactor 非空启用上下文压缩（+ context_reload 取回工具）。
     *
     * @param thinkingOffParam 用户关"深度思考"时注入请求体 extra_body 的 JSON 对象
     *                         （按模型可配，如 {"enable_thinking":false}）；null = 思考走模型默认
     */
    public AgentLoopExecutor(ChatModel chatModel, String instructions, List<ToolCallback> tools,
                             int maxRounds, int maxRetries, long retryIntervalMs,
                             ThinkingMode thinkingMode, AgentTaskManager taskManager,
                             AgentxSessionStore sessionStore, TraceCollector traceCollector,
                             PauseStateStore stateStore,
                             String query, RunnableParams params,
                             PauseState resumeState, String resumeQuery,
                             DeferredToolRegistry deferredRegistry,
                             ContextCompactor compactor,
                             OffloadStore offloadStore,
                             LoopGuardConfig loopGuardConfig,
                             String thinkingOffParam) {
        this.chatModel = chatModel;
        this.instructions = instructions == null ? "" : instructions;
        this.tools = List.copyOf(tools);
        Map<String, ToolCallback> map = new LinkedHashMap<>();
        for (ToolCallback t : this.tools) {
            map.putIfAbsent(t.getToolDefinition().name(), t);
        }
        this.toolMap = Collections.unmodifiableMap(map);
        this.maxRounds = maxRounds;
        this.maxRetries = maxRetries;
        this.retryIntervalMs = retryIntervalMs;
        this.thinkingMode = thinkingMode;
        this.thinkingOffParam = thinkingOffParam == null || thinkingOffParam.isBlank() ? null : thinkingOffParam.trim();
        this.taskManager = taskManager;
        this.sessionStore = sessionStore;
        this.traceCollector = traceCollector;
        this.stateStore = stateStore;
        this.query = query;
        this.params = params;
        this.resumeState = resumeState;
        this.resumeQuery = resumeQuery;
        this.deferredRegistry = deferredRegistry;
        this.deferredSession = deferredRegistry != null ? deferredRegistry.newSession() : null;
        this.toolSearchTool = ToolSearchTool.buildOrNull(deferredRegistry, this.deferredSession);
        this.compactor = compactor;
        this.offloadStore = offloadStore != null ? offloadStore
                : (compactor != null ? new InMemoryOffloadStore() : null);
        this.contextReloadTool = this.offloadStore != null
                ? ContextReloadTool.build(this.offloadStore, conversationId())
                : null;
        this.loopGuard = loopGuardConfig != null && loopGuardConfig.enabled()
                ? new LoopGuard(loopGuardConfig)
                : null;
        this.outputConverter = params.getOutputType() != null
                ? new BeanOutputConverter<>(params.getOutputType())
                : null;
    }

    // ==================== 入口 ====================

    /**
     * 启动执行，返回事件流。每个流必以 Paused 或 Complete 收尾。
     */
    public Flux<AgentStreamEvent> run() {
        // 1、把任务保存起来,onInterrupt(stop中断的时候、会触发这个方法)，onForceStop(超时/强停彻底终止循环)
        taskManager.registerTask(conversationId(), sink, this::onInterrupt, this::onForceStop);
        if (resumeState != null) {
            // 恢复通道异步执行：空消息恢复可能同步重放耗时工具（如 SubAgentTool），
            // 绝不能阻塞 HTTP 线程，确保 SSE 响应头 1ms 内发给前端且实时推送重放事件
            Schedulers.boundedElastic().schedule(() -> {
                try {
                    boolean shouldContinue = initMessagesFromResume();
                    if (shouldContinue) {
                        scheduleRound(false);
                    }
                } catch (Exception e) {
                    log.error("恢复会话初始化失败: convId={}", conversationId(), e);
                    errorTerminal(e);
                }
            });
        } else {
            try {
                initMessages();
            } catch (Exception e) {
                taskManager.unregisterTask(conversationId());
                throw e;
            }
            // 执行轮次round
            scheduleRound(false);
        }

        return sink.asFlux()
                .doFinally(this::fallbackPersist)
                .name("mini-agentx-stream");
    }

    public AgentResult getResult() {
        AgentResult r = resultRef.get();
        return r == null ? AgentResult.failed("NO_RESULT", "流未终止") : r;
    }

    private String conversationId() {
        return params.getConversationId();
    }

    // ==================== 初始化 ====================

    private void initMessages() {
        List<Message> history = sessionStore != null ? sessionStore.loadHistory(conversationId()) : List.of();
        historySize = history.size();
        messages.add(new SystemMessage(buildSystemPrompt()));
        messages.addAll(history);
        String userContent = query;
        if (outputConverter != null) {
            userContent = query + "\n\n" + outputConverter.getFormat();
        }
        if (params.isAppendTurnTime()) {
            userContent = appendTurnTimeTag(userContent);
        }
        UserMessage userMessage = new UserMessage(userContent);
        messages.add(userMessage);
        // 原始链 = 历史 + 本次新增（working 链会被压缩替换，original 只增不减）
        originalChain.addAll(history);
        originalChain.add(userMessage);
        if (sessionStore != null && !params.isSubAgent()) {
            // 存对话表 agentx_conversation（M-SA1：子 Agent 跳过，保一问一行）
            sessionStore.initConversation(SnowflakeIdGenerator.nextId(),conversationId(), sessionId, params.getUserId(), query);
        }
        // 监控中心挂点：提问开始（M-SA3：子 Agent 传 rootConvId + parentSessionId + agentCode）
        if (traceCollector != null) {
            String agentCode = (params.getAgentCode() == null || params.getAgentCode().isBlank())
                    ? "router" : params.getAgentCode();
            traceCollector.openSession(sessionId, params.effectiveRootConversationId(), params.getUserId(), query,
                    agentCode, params.getParentSessionId(), params.getParentToolCallId());
        }
        // Fix B：从历史恢复延迟工具发现态（多轮续问与 resume 同样适用）
        restoreDiscoveredToolsFromHistory();
    }

    private static final DateTimeFormatter TURN_TIME_FMT =
            DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss");

    private static String appendTurnTimeTag(String content) {
        String base = content == null ? "" : content;
        return base + "\n\n[当前时刻：" + LocalDateTime.now().format(TURN_TIME_FMT) + "]";
    }

    private String buildSystemPrompt() {
        if (params.getCustomParams().isEmpty()) {
            return instructions;
        }
        StringBuilder sb = new StringBuilder(instructions).append("\n\n## 系统参数\n");
        params.getCustomParams().forEach((k, v) -> sb.append("- ").append(k).append(": ").append(v).append("\n"));
        return sb.toString();
    }

    // ==================== 恢复初始化（M3） ====================

    /** 中断恢复的澄清语包装模板（对齐原框架 PromptConstants.RESUME_INTERRUPT_USER_PROMPT） */
    static final String RESUME_INTERRUPT_USER_PROMPT = """
            [用户中断后返回]

            你之前的执行已被用户中断，以下是用户返回后发送的消息。
            请根据原始任务和用户消息之间的关系，判断用户意图并继续执行：
            - 如果用户是对原任务的细化或方向调整，请据此修正后续输出
            - 如果用户是提出新问题，请将其作为新任务处理
            - 如果用户只是让你继续，请无缝恢复执行

            原始任务：
            %s

            用户消息：
            %s

            注意：工具发现状态已重置，历史中用过的延迟工具已自动恢复可用；若仍缺少某工具，请先用 tool_search 重新发现。
            """;

    /** 带新消息恢复时，被跳过工具的占位响应（不重放，让模型按新指示自决策） */
    static final String TOOL_SKIPPED_PLACEHOLDER = """
            工具执行被用户中断，用户返回后给出了新的指示。
            请根据用户补充的消息判断是否需要继续执行该工具，或调整方案。
            原工具调用：%s(%s)
            """;

    /** 占位工具响应标记（与 placeholderResponses 文案一致，恢复时据此识别可替换的占位行） */
    private static final String PLACEHOLDER_MARKER = "[占位]";

    /** 达到最大轮次上限触发 forceFinal 时的占位文案 */
    private static final String PLACEHOLDER_MAX_ROUNDS =
            PLACEHOLDER_MARKER + " 本轮工具调用已达最大轮次上限，请基于已有信息作答。";

    /** 用户手动停止（USER_INTERRUPT）时的占位文案：明确告知模型已放弃本轮，防后续新提问被跨轮污染 */
    private static final String PLACEHOLDER_USER_INTERRUPT =
            PLACEHOLDER_MARKER + " 本轮执行已被用户手动停止，工具调用已取消。若用户随后提出新问题，视为已放弃本轮未完成请求，无需延续或拼接本轮的查询条件。";

    /**
     * 从 PauseState 快照重建消息链并续跑：
     * 反序列化快照链 → 剥离链尾中断占位响应 → 按 resume 语义回灌工具结果
     * （空 query=本地重放 / 带 query=跳过占位）→ 追加澄清语 → 继续循环。
     */
    private boolean initMessagesFromResume() {
        for (String row : resumeState.getMessagesJson()) {
            messages.addAll(serializer.fromJsonArray(row));
        }
        // 同一逻辑轮次：沿用快照的轮次号与 sessionId（落库/trace 归属一致）
        round = Math.max(resumeState.getCurrentRound(), 0);
        if (resumeState.getSessionId() != null && !resumeState.getSessionId().isBlank()) {
            this.sessionId = resumeState.getSessionId();
        }
        if (resumeState.getTotalPromptTokens() > 0) {
            totalPromptTokens = resumeState.getTotalPromptTokens();
        }
        if (resumeState.getTotalCompletionTokens() > 0) {
            totalCompletionTokens = resumeState.getTotalCompletionTokens();
        }

        stripTrailingPlaceholderResponses();
        boolean shouldContinue = appendResumeToolResponses(
                resumeState.getPendingToolCalls(),
                resumeState.getRemainingToolCalls(),
                resumeState.getReason(),
                resumeState.getDecisionId());
        if (!shouldContinue) {
            return false;
        }

        if (resumeQuery != null && !resumeQuery.isBlank()) {
            String original = resumeState.getQuery() == null ? "无" : resumeState.getQuery();
            String resumeText = RESUME_INTERRUPT_USER_PROMPT.formatted(original, resumeQuery);
            if (params.isAppendTurnTime()) {
                resumeText = appendTurnTimeTag(resumeText);
            }
            messages.add(new UserMessage(resumeText));
        }
        // 已被中断轮落库的部分（user/assistant 到剥离点为止）不再重复追加
        historySize = (int) messages.stream().filter(m -> !(m instanceof SystemMessage)).count();
        // 原始链以快照链（去 system）为基线（快照即当前已知最完整的链）
        for (Message m : messages) {
            if (!(m instanceof SystemMessage)) {
                originalChain.add(m);
            }
        }
        log.info("恢复执行初始化: convId={}, round={}, pending={}, remaining={}, resumeQuery={}",
                conversationId(), round, resumeState.getPendingToolCalls().size(),
                resumeState.getRemainingToolCalls() == null ? 0 : resumeState.getRemainingToolCalls().size(),
                resumeQuery == null ? "" : resumeQuery);
        // Fix B：从快照链恢复延迟工具发现态（发现态按请求隔离，快照历史里的工具需重登记）
        restoreDiscoveredToolsFromHistory();
        return true;
    }

    /**
     * Fix B：从历史消息恢复延迟工具发现态——让"系统账本"追上模型认知
     * （历史里看得见的延迟工具重新真正可调用，消除 resume/多轮续问的发现态断裂）。
     *
     * <p>扫描口径 = 有限名单（延迟注册表全部工具名）× 每条消息可见文本 contains 匹配
     * （覆盖 L1 压缩标记、L4 摘要提及、context_reload 取回原文等无结构化字段的形态），
     * 由 {@link MessageTextRenderer} 按消息类型展开（含结构化 toolCalls/tool 响应名）。
     * 恢复不变量：名字在模型可见内容里出现过才恢复；过度恢复无害、漏恢复才危险。
     */
    private void restoreDiscoveredToolsFromHistory() {
        if (deferredRegistry == null || deferredSession == null || deferredRegistry.size() == 0) {
            return;
        }
        Set<String> hit = scanDeferredToolNames(messages, deferredRegistry.names());
        deferredSession.restore(hit);
    }

    /** 扫描消息链中出现的延迟工具名（含渲染文本匹配；包可见便于单测） */
    static Set<String> scanDeferredToolNames(List<Message> messages, List<String> candidates) {
        Set<String> hit = new LinkedHashSet<>();
        if (messages == null || candidates == null || candidates.isEmpty()) {
            return hit;
        }
        for (Message m : messages) {
            String text = MessageTextRenderer.renderMessage(m);
            if (text.isEmpty()) {
                continue;
            }
            for (String name : candidates) {
                if (text.contains(name)) {
                    hit.add(name);
                }
            }
        }
        return hit;
    }

    /**
     * 剥离链尾的中断占位工具响应（恢复时替换为真实重放/跳过结果，
     * 避免 OpenAI 协议下同一 tool_call_id 被回答两次）。
     */
    private void stripTrailingPlaceholderResponses() {
        Set<String> pendingIds = new LinkedHashSet<>();
        for (PauseState.PendingToolCall ptc : resumeState.getPendingToolCalls()) {
            pendingIds.add(ptc.id());
        }
        if (resumeState.getRemainingToolCalls() != null) {
            for (PauseState.PendingToolCall ptc : resumeState.getRemainingToolCalls()) {
                pendingIds.add(ptc.id());
            }
        }
        if (pendingIds.isEmpty()) {
            return;
        }
        while (!messages.isEmpty()) {
            Message last = messages.get(messages.size() - 1);
            if (last instanceof ToolResponseMessage trm && isPlaceholderBatch(trm, pendingIds)) {
                messages.remove(messages.size() - 1);
                for (ToolResponseMessage.ToolResponse r : trm.getResponses()) {
                    respondedToolCallIds.remove(r.id());
                }
            } else {
                break;
            }
        }
    }

    /** 仅当整批响应都属于 pending 的占位行时才可剥离（真实结果永不匹配） */
    private static boolean isPlaceholderBatch(ToolResponseMessage trm, Set<String> pendingIds) {
        List<ToolResponseMessage.ToolResponse> responses = trm.getResponses();
        if (responses == null || responses.isEmpty()) {
            return false;
        }
        for (ToolResponseMessage.ToolResponse r : responses) {
            if (!pendingIds.contains(r.id())) {
                return false;
            }
            String data = r.responseData();
            if (data == null || !data.contains(PLACEHOLDER_MARKER)) {
                return false;
            }
        }
        return true;
    }

    /** 按恢复语义回灌 pending 工具调用：空 query=本地真实重放；带 query=跳过占位；支持 HITL 串行队列续跑 */
    private boolean appendResumeToolResponses(List<PauseState.PendingToolCall> pending,
                                              List<PauseState.PendingToolCall> remaining,
                                              PauseState.Reason reason,
                                              String parkedDecisionId) {
        List<PauseState.PendingToolCall> allCalls = new ArrayList<>();
        if (pending != null) {
            allCalls.addAll(pending);
        }
        if (remaining != null) {
            allCalls.addAll(remaining);
        }
        if (allCalls.isEmpty()) {
            return true;
        }
        boolean replay = resumeQuery == null || resumeQuery.isBlank();
        // 重放用全量可用映射：pending 可能是上个请求里发现的延迟工具
        Map<String, ToolCallback> replayMap = fullAvailableToolMap();
        List<ToolResponseMessage.ToolResponse> responses = new ArrayList<>();
        if (!replay) {
            for (PauseState.PendingToolCall ptc : allCalls) {
                responses.add(new ToolResponseMessage.ToolResponse(ptc.id(), ptc.name(),
                        TOOL_SKIPPED_PLACEHOLDER.formatted(ptc.name(),
                                ptc.arguments() == null ? "" : ptc.arguments())));
            }
            appendToolResponses(responses);
            return true;
        }

        List<ToolCallExecutor.MergedToolCall> mergedAll = allCalls.stream()
                .map(ptc -> new ToolCallExecutor.MergedToolCall(ptc.id(), ptc.name(), ptc.arguments()))
                .toList();
        List<Integer> serialIndices = new ArrayList<>();
        for (int i = 0; i < mergedAll.size(); i++) {
            if (toolExecutor.isSerialTool(mergedAll.get(i).name())) {
                serialIndices.add(i);
            }
        }
        int totalSerial = serialIndices.size();
        List<ToolCallExecutor.ToolExecutionOutcome> completedOutcomes = new ArrayList<>();
        boolean rejectAllTriggered = false;

        // 单步 Span 归属：恢复重放沿用快照轮次（initMessagesFromResume 已回填 round/sessionId）
        toolExecutor.setTraceContext(traceCollector, sessionId, round);

        for (int i = 0; i < mergedAll.size(); i++) {
            ToolCallExecutor.MergedToolCall call = mergedAll.get(i);
            if (rejectAllTriggered) {
                ToolCallExecutor.ToolExecutionOutcome skipped = toolExecutor.markToolNotStarted(
                        call, replayMap, params, sink, emitLock);
                completedOutcomes.add(skipped);
                responses.add(new ToolResponseMessage.ToolResponse(call.id(), call.name(), skipped.result()));
                continue;
            }
            String resDecId = (i == 0 && reason == PauseState.Reason.HITL_TOOL_REQUEST) ? parkedDecisionId : null;
            ToolExecutionContext.HitlQueueInfo queueInfo = ToolCallExecutor.buildQueueInfo(
                    mergedAll, serialIndices, i, totalSerial);
            final int idx = i;
            java.util.function.Consumer<String> preParkSaver = decId -> preSaveHitlSnapshot(
                    decId, mergedAll.get(idx),
                    idx + 1 < mergedAll.size() ? mergedAll.subList(idx + 1, mergedAll.size()) : List.of(),
                    List.copyOf(completedOutcomes));
            java.util.concurrent.atomic.AtomicBoolean rejectAllFlag = new java.util.concurrent.atomic.AtomicBoolean(false);

            ToolCallExecutor.ToolExecutionOutcome o;
            try {
                o = toolExecutor.executeSync(call, replayMap, params, conversationId(), sessionId,
                        interruptCtx, sink, emitLock, queueInfo, resDecId, preParkSaver, rejectAllFlag);
            } catch (HitlParkException parkEx) {
                List<ToolCallExecutor.MergedToolCall> rem = i + 1 < mergedAll.size()
                        ? mergedAll.subList(i + 1, mergedAll.size()) : List.of();
                handleHitlPark(parkEx.getDecisionId(), call, rem, completedOutcomes);
                return false;
            }
            emit(AgentStreamEvent.toolEnd(o.name(), o.id(), o.result(), o.success()));
            completedOutcomes.add(o);
            responses.add(new ToolResponseMessage.ToolResponse(call.id(), call.name(), o.result()));
            if (rejectAllFlag.get()) {
                rejectAllTriggered = true;
            }
            log.info("恢复重放工具: convId={}, tool={}, success={}", conversationId(), call.name(), o.success());
        }
        appendToolResponses(responses);
        discardSnapshot();
        return true;
    }

    // ==================== 轮次调度 ====================

    private void scheduleRound(boolean noTools) {
        if (interruptCtx.isInterrupted() || terminalEmitted.get()) {
            return;
        }
        round++;
        if (startAtMs == 0L) {
            startAtMs = System.currentTimeMillis();
        }
        // M7：每轮 LLM 调用前尝试上下文压缩（超阈值才进策略链；内联实现，不做 Hook）
        compactIfNeeded();
        // M7：每轮重建工具清单 = 常驻 + 已发现（延迟）+ tool_search + context_reload
        List<ToolCallback> roundTools = buildRoundTools(noTools);
        interruptCtx.enterLlmStreaming();


        RoundState rs = new RoundState(new ArrayList<>(messages), toolMapOf(roundTools));
        current = rs;

        // 注册工具
        ToolCallingChatOptions options = buildRoundOptions(noTools, roundTools);

        // 调用llm
        Disposable d = chatModelStream(new Prompt(rs.inputSnapshot, options))
                .subscribeOn(Schedulers.boundedElastic())

                // 处理chunk
                .doOnNext(this::handleChunk)

                // 单轮round结束
                .doOnComplete(() -> finishRound(noTools))

                // llm异常处理
                .doOnError(this::handleLlmError)

                .subscribe();

        // 2、任务管理器绑定disposable
        taskManager.bindDisposable(conversationId(), d);
    }

    /** 可覆写：测试注入 scripted 模型响应 */
    protected Flux<org.springframework.ai.chat.model.ChatResponse> chatModelStream(Prompt prompt) {
        return Flux.from(chatModel.stream(prompt));
    }

    /**
     * 每轮 LLM 调用选项：默认通用工具选项（保持既有行为）；用户关"深度思考"且模型配了
     * 关思考参数时，改用 OpenAiChatOptions 把该 JSON 注入请求体 extra_body
     * （OpenAI 兼容端点通用透传，Spring AI 1.1+ 支持）。
     */
    private ToolCallingChatOptions buildRoundOptions(boolean noTools, List<ToolCallback> roundTools) {
        Map<String, Object> extraBody = parseThinkingOffParam();
        if (extraBody != null) {
            return org.springframework.ai.openai.OpenAiChatOptions.builder()
                    .toolCallbacks(noTools ? List.of() : roundTools)
                    .internalToolExecutionEnabled(false)
                    .extraBody(extraBody)
                    .build();
        }
        return ToolCallingChatOptions.builder()
                .toolCallbacks(noTools ? List.of() : roundTools)
                .internalToolExecutionEnabled(false)
                .build();
    }

    /** 关思考参数 JSON → Map；解析失败仅告警并回退模型默认（不阻断对话） */
    private Map<String, Object> parseThinkingOffParam() {
        if (thinkingOffParam == null) {
            return null;
        }
        try {
            Map<String, Object> parsed = new com.fasterxml.jackson.databind.ObjectMapper()
                    .readValue(thinkingOffParam, new com.fasterxml.jackson.core.type.TypeReference<Map<String, Object>>() { });
            return parsed == null || parsed.isEmpty() ? null : parsed;
        } catch (Exception e) {
            log.warn("[AgentLoop] 关思考参数非法，忽略并走模型默认: {}", thinkingOffParam);
            return null;
        }
    }

    // ==================== M7：压缩与每轮工具重建 ====================

    /** 每轮 LLM 调用前尝试上下文压缩（超阈值才进策略链；失败仅告警不阻断） */
    private void compactIfNeeded() {
        if (compactor == null) {
            return;
        }
        synchronized (this) {
            if (interruptCtx.isInterrupted() || terminalEmitted.get()) {
                return;
            }
            try {
                ContextCompactor.CompactOutcome outcome = compactor.tryCompact(conversationId(), messages);
                if (outcome.result().compacted()) {
                    messages.clear();
                    messages.addAll(outcome.newChain());
                    log.info("[data-agent] 上下文已压缩: convId={}, round={}, 策略={}, {}",
                            conversationId(), round, outcome.result().strategy(), outcome.result().detail());
                }
            } catch (Exception e) {
                log.warn("上下文压缩失败（跳过，不影响主流程）: convId={}", conversationId(), e);
            }
        }
    }

    /**
     * 每轮工具清单：常驻 + 已发现（延迟）+ tool_search + context_reload。
     * 延迟注册表未启用时即原 tools + context_reload（若有）。
     */
    private List<ToolCallback> buildRoundTools(boolean noTools) {
        if (noTools) {
            return List.of();
        }
        List<ToolCallback> round = new ArrayList<>(tools);
        if (deferredSession != null) {
            round.addAll(deferredSession.discoveredTools());
        }
        if (toolSearchTool != null) {
            round.add(toolSearchTool);
        }
        if (contextReloadTool != null) {
            round.add(contextReloadTool);
        }
        return List.copyOf(round);
    }

    /** 本轮可执行工具映射：roundTools（含发现工具）保序构建 */
    private static Map<String, ToolCallback> toolMapOf(List<ToolCallback> roundTools) {
        Map<String, ToolCallback> map = new LinkedHashMap<>();
        for (ToolCallback t : roundTools) {
            map.putIfAbsent(t.getToolDefinition().name(), t);
        }
        return Collections.unmodifiableMap(map);
    }

    /**
     * 全量可用工具映射：常驻 + 延迟目录全部 + tool_search + context_reload。
     * 用于中断恢复重放（pending 工具可能属于上一个请求发现过的延迟工具）。
     */
    private Map<String, ToolCallback> fullAvailableToolMap() {
        List<ToolCallback> all = new ArrayList<>(tools);
        if (deferredRegistry != null) {
            deferredRegistry.names().forEach(n -> {
                ToolCallback cb = deferredRegistry.get(n);
                if (cb != null) {
                    all.add(cb);
                }
            });
        }
        if (toolSearchTool != null) {
            all.add(toolSearchTool);
        }
        if (contextReloadTool != null) {
            all.add(contextReloadTool);
        }
        return toolMapOf(all);
    }

    // ==================== chunk 处理 ====================

    private void handleChunk(org.springframework.ai.chat.model.ChatResponse resp) {
        RoundState rs = current;
        if (rs == null || interruptCtx.isInterrupted()) {
            return;
        }
        if (resp.getMetadata() != null) {
            Usage usage = resp.getMetadata().getUsage();
            if (usage != null) {
                rs.roundPromptTokens += nz(usage.getPromptTokens());
                rs.roundCompletionTokens += nz(usage.getCompletionTokens());
            }
        }
        List<Generation> generations = resp.getResults();
        if (generations == null) {
            return;
        }
        for (Generation gen : generations) {
            AssistantMessage msg = gen.getOutput();
            if (msg == null) {
                continue;
            }
            if (thinkingMode == ThinkingMode.REASONING_CONTENT) {
                String reasoning = reasoningOf(msg);
                if (!reasoning.isEmpty()) {
                    markThinkChunk(rs);
                    rs.reasoningBuffer.append(reasoning);
                    emit(AgentStreamEvent.thinking(reasoning));
                }
            }
            List<ToolCall> calls = msg.getToolCalls();
            if (calls != null && !calls.isEmpty()) {
                rs.sawToolCall = true;
                for (ToolCall tc : calls) {
                    mergeToolCall(rs, tc);
                }
            }
            processContent(rs, msg.getText());
        }
    }

    private void processContent(RoundState rs, String content) {
        if (content == null || content.isEmpty()) {
            return;
        }
        switch (thinkingMode) {
            case THINK_TAG -> {
                ThinkTagParser.Output out = rs.parser.feed(content);
                if (out.thinkingDelta() != null) {
                    markThinkChunk(rs);
                    rs.reasoningBuffer.append(out.thinkingDelta());
                    emit(AgentStreamEvent.thinking(out.thinkingDelta()));
                }
                if (out.textDelta() != null) {
                    rs.textBuffer.append(out.textDelta());
                    emit(AgentStreamEvent.text(out.textDelta()));
                }
            }
            case DISABLED -> {
                ThinkTagParser.Output out = rs.parser.feed(content);
                if (out.textDelta() != null) {
                    rs.textBuffer.append(out.textDelta());
                    emit(AgentStreamEvent.text(out.textDelta()));
                }
                // 思考内容丢弃
            }
            case REASONING_CONTENT -> {
                // 思考走独立 reasoning_content 字段（见 handleChunk），content 全部是正文，原样透传
                rs.textBuffer.append(content);
                emit(AgentStreamEvent.text(content));
            }
        }
    }

    /**
     * 取本块模型的思考增量（REASONING_CONTENT 模式）。
     *
     * <p>Spring AI 的 OpenAI 兼容模型把 OpenAI 响应里的 {@code reasoning_content} 字段放进
     * AssistantMessage.metadata 的 {@code reasoningContent} 键（流式下逐块给增量）。
     */
    private static String reasoningOf(AssistantMessage msg) {
        Map<String, Object> meta = msg.getMetadata();
        if (meta == null) {
            return "";
        }
        Object value = meta.get("reasoningContent");
        return value == null ? "" : String.valueOf(value);
    }

    private void mergeToolCall(RoundState rs, ToolCall tc) {
        String id = (tc.id() == null || tc.id().isBlank())
                ? "call_" + rs.toolCallBuilders.size()
                : tc.id();
        MergedBuilder builder = rs.toolCallBuilders.computeIfAbsent(id, k -> {
            MergedBuilder b = new MergedBuilder();
            b.id = k;
            return b;
        });
        if (tc.name() != null && !tc.name().isBlank()) {
            builder.name = tc.name();
        }
        if (tc.arguments() != null && !tc.arguments().isEmpty()) {
            builder.arguments.append(tc.arguments());
        }
    }

    // ==================== 轮次收尾分流 ====================

    private void finishRound(boolean noTools) {
        RoundState rs = current;
        if (rs == null || interruptCtx.isInterrupted()) {
            return;
        }
        synchronized (this) {
            if (current == null) {
                return;
            }
            current = null;

            // thinking 和 text 分流收集
            flushParser(rs);

            // 累加消耗token数
            accumulateTokens(rs);
        }

        // 收集、合并 调用工具数量
        List<ToolCall> merged = buildToolCalls(rs);

        // ---> 出口1：没有工具返回，直接返回答案
        if (merged.isEmpty()) {
            String rawAnswer = rs.textBuffer.toString();

            // 记录trace
            traceRound(rs, rawAnswer, rs.reasoningBuffer.toString(), true, null);

            synchronized (this) {
                AssistantMessage finalMsg = AssistantMessage.builder()
                        .content(rawAnswer)
                        .properties(reasoningProps(rs.reasoningBuffer.toString()))
                        .toolCalls(List.of())
                        .build();
                messages.add(finalMsg);
                originalChain.add(finalMsg);  // original 视图同步追加（真相链只增不减）
            }
            String answer = outputConverter != null ? JsonRepairUtil.fixJson(rawAnswer) : rawAnswer;

            completeTerminal(answer, rs.reasoningBuffer.toString());
            return;
        }

        // B. 工具调用轮
        synchronized (this) {
            AssistantMessage toolRoundMsg = AssistantMessage.builder()
                    .content(rs.textBuffer.toString())
                    .properties(reasoningProps(rs.reasoningBuffer.toString()))
                    .toolCalls(merged)
                    .build();
            messages.add(toolRoundMsg);
            originalChain.add(toolRoundMsg);  // original 视图同步追加（真相链只增不减）
        }

        // 记录trace
        traceRound(rs, toolCallsJson(merged), rs.reasoningBuffer.toString(), true, null);

        // Fix A 循环熔断评估（forceFinal 轮不再评估）：纯单工具轮按工具名累计，穿插不重置
        final LoopGuard.Decision guard = (!noTools && loopGuard != null)
                ? loopGuard.evaluate(merged)
                : LoopGuard.Decision.NONE;
        if (guard.action() == LoopGuard.Action.BREAK) {
            synchronized (this) {
                List<ToolResponseMessage.ToolResponse> breakResponses = new ArrayList<>();
                for (ToolCall tc : merged) {
                    breakResponses.add(new ToolResponseMessage.ToolResponse(
                            tc.id(), tc.name(), LoopGuard.breakText(guard)));
                }
                appendToolResponses(breakResponses);
            }
            log.warn("[loop-guard] 熔断: convId={}, tool={}, 纯单工具轮累计 {} 次，进入 forceFinal",
                    conversationId(), guard.toolName(), guard.count());
            scheduleRound(true);
            return;
        }

        if (noTools) {
            // forceFinal 轮模型仍幻觉 tool call：按文本终止
            String answer = rs.textBuffer.isEmpty()
                    ? "已达最大轮次限制，未能产出最终答案。"
                    : rs.textBuffer.toString();

            completeTerminal(answer, rs.reasoningBuffer.toString());
            return;
        }

        if (round >= maxRounds) {
            // forceFinal：占位响应补配对 → 不带工具再调一次逼出最终答案
            synchronized (this) {
                // 追加消息上下文
                appendToolResponses(placeholderResponses(merged, PLACEHOLDER_MAX_ROUNDS));
            }
            log.info("达到 maxRounds={}，进入 forceFinal 终轮: convId={}", maxRounds, conversationId());
            scheduleRound(true);
            return;
        }

        // 正常：并发执行工具 → 全部完成后按序回灌 → 下一轮
        // 计划同步提醒评估（主线程做，计数严格按轮次顺序；有 TodoWrite 的会话才可能产出文本）
        final String syncReminder = planSyncReminder.evaluate(merged);
        List<PauseState.PendingToolCall> pending = merged.stream()
                .map(tc -> new PauseState.PendingToolCall(tc.id(), tc.name(), tc.arguments()))
                .toList();
        interruptCtx.enterToolExecution(pending);
        List<ToolCallExecutor.MergedToolCall> calls = merged.stream()
                .map(tc -> new ToolCallExecutor.MergedToolCall(tc.id(), tc.name(), tc.arguments()))
                .toList();

        // 批量调用该轮的工具集合，填充对应的工具调用结果（用本轮工具映射——含已发现的延迟工具）
        // 单步 Span 归属：会话/轮次/采集器按本批执行时刻快照，随工具结果旁路回调
        toolExecutor.setTraceContext(traceCollector, sessionId, round);
        toolExecutor.executeAsync(calls, rs.toolMap, params, conversationId(), sessionId, interruptCtx, sink, emitLock,
                toolPool,
                (decId, currentCall, remainingCalls, completedOutcomes) -> preSaveHitlSnapshot(
                        decId, currentCall, remainingCalls, completedOutcomes),
                (decId, parkedCall, remainingCalls, completedOutcomes) -> handleHitlPark(
                        decId, parkedCall, remainingCalls, completedOutcomes),
                rs.textBuffer.toString(),
                outcomes -> {
                    synchronized (AgentLoopExecutor.this) {
                        if (interruptCtx.isInterrupted() || terminalEmitted.get()) {
                            return; // 中断处理器已收尾
                        }
                        List<ToolResponseMessage.ToolResponse> responses = new ArrayList<>();
                        for (int ci = 0; ci < outcomes.size(); ci++) {
                            ToolCallExecutor.ToolExecutionOutcome o = outcomes.get(ci);
                            String resultText = o.result();
                            // Fix A：WARN/ESCALATE 时对触发工具的结果追加系统提示
                            if (guard.hasNote() && guard.toolName() != null
                                    && guard.toolName().equals(o.name())) {
                                resultText = resultText + LoopGuard.noteText(guard);
                            }
                            // 计划同步提醒：追加到本轮最后一个工具结果末尾（滞后攒批的过程性纠正）
                            if (syncReminder != null && ci == outcomes.size() - 1) {
                                resultText = resultText + syncReminder;
                            }
                            responses.add(new ToolResponseMessage.ToolResponse(o.id(), o.name(), resultText));
                        }
                        appendToolResponses(responses);
                        discardSnapshot();
                    }
                    scheduleRound(false);
                });
    }

    // ==================== LLM 错误与重试 ====================

    private void handleLlmError(Throwable err) {
        RoundState rs = current;
        if (interruptCtx.isInterrupted()) {
            return; // dispose 引发的取消不算错误
        }
        synchronized (this) {
            if (current == null && rs == null) {
                // 已被其他路径收尾
            }
            current = null;
        }
        if (rs != null) {
            accumulateTokens(rs);
            traceRound(rs, null, rs.reasoningBuffer.toString(), false, err.toString());
        }
        retries++;
        log.warn("LLM 调用失败(第 {} 次): {}", retries, err.getMessage());
        if (retries <= maxRetries) {
            emit(AgentStreamEvent.error("LLM_ERROR",
                    "LLM 调用失败，正在重试 " + retries + "/" + maxRetries, err.getMessage()));
            Disposable d = Mono.delay(Duration.ofMillis(retryIntervalMs))
                    .subscribe(v -> scheduleRound(false));
            taskManager.bindDisposable(conversationId(), d);
        } else {
            emit(AgentStreamEvent.error("LLM_ERROR", "LLM 调用失败且重试已耗尽", err.getMessage()));
            synchronized (this) {
                if (rs != null) {
                    flushParser(rs);
                }
            }
            errorTerminal(err);
        }
    }

    // ==================== 中断（interrupt → Paused） ====================

    private void onInterrupt(String interruptMessage) {
        // M-SA2：触发中断回调链，级联打断挂载的子 Agent（父停子必停）
        interruptCtx.fireInterrupt();
        PauseState snapshot;
        synchronized (this) {
            RoundState rs = current;
            current = null;
            if (rs != null) {
                // LLM 流被打断：半截输出刷成 AssistantMessage 入链
                flushParser(rs);
                List<ToolCall> merged = buildToolCalls(rs);
                AssistantMessage flushedMsg = AssistantMessage.builder()
                        .content(rs.textBuffer.toString())
                        .properties(reasoningProps(rs.reasoningBuffer.toString()))
                        .toolCalls(merged)
                        .build();
                messages.add(flushedMsg);
                originalChain.add(flushedMsg);  // original 视图同步追加（真相链只增不减）
                if (!merged.isEmpty()) {
                    // 已解析出 toolCall 但尚未执行：登记为 pending（恢复时按语义重放/跳过）
                    // 并补占位响应（协议配对；恢复时按占位标记剥离替换）
                    interruptCtx.enterToolExecution(merged.stream()
                            .map(tc -> new PauseState.PendingToolCall(tc.id(), tc.name(), tc.arguments()))
                            .toList());
                    appendToolResponses(placeholderResponses(merged, PLACEHOLDER_USER_INTERRUPT));
                }
                accumulateTokens(rs);
            } else {
                // 工具执行期被打断：给未回灌的 toolCall 补占位响应（OpenAI 协议配对）
                closeDanglingToolCalls();
            }
            snapshot = buildSnapshot(interruptMessage);
        }
        if (stateStore != null) {
            stateStore.save(snapshot);
        }
        if (!terminalEmitted.compareAndSet(false, true)) {
            return;
        }
        persistTerminal("interrupted");
        emit(AgentStreamEvent.paused("USER_INTERRUPT", sessionId));
        resultRef.set(AgentResult.paused(snapshot));
        finishSink();
        log.info("执行已暂停: convId={}, round={}, safePoint={}",
                conversationId(), snapshot.getCurrentRound(), snapshot.getSafePoint());
    }

    private void closeDanglingToolCalls() {
        // 找链尾最近的带 toolCalls 的 assistant，其后无对应响应的 → 补占位
        List<ToolCall> dangling = new ArrayList<>();
        for (int i = messages.size() - 1; i >= 0; i--) {
            Message m = messages.get(i);
            if (m instanceof ToolResponseMessage) {
                continue;
            }
            if (m instanceof AssistantMessage am && am.getToolCalls() != null && !am.getToolCalls().isEmpty()) {
                for (ToolCall tc : am.getToolCalls()) {
                    if (!respondedToolCallIds.contains(tc.id())) {
                        dangling.add(tc);
                    }
                }
                break;
            }
            break;
        }
        if (!dangling.isEmpty()) {
            appendToolResponses(placeholderResponses(dangling, PLACEHOLDER_USER_INTERRUPT));
        }
    }

    private PauseState buildSnapshot(String interruptMessage) {
        List<String> rows = new ArrayList<>();
        for (Message m : messages) {
            rows.add(serializer.toJsonArray(List.of(m)));
        }
        List<PauseState.PendingToolCall> pending = interruptCtx.getPendingToolCalls();
        return new PauseState(conversationId(), sessionId, query, params,
                rows, round, pending, totalPromptTokens, totalCompletionTokens,
                PauseState.Reason.USER_INTERRUPT, interruptCtx.getSafePoint(), interruptMessage);
    }

    /** 二期 HITL：进入 60s await 前预落盘快照（不修改内存 messages 链，快路径唤醒后自动失效） */
    private void preSaveHitlSnapshot(String decisionId,
                                     ToolCallExecutor.MergedToolCall currentCall,
                                     List<ToolCallExecutor.MergedToolCall> remainingCalls,
                                     List<ToolCallExecutor.ToolExecutionOutcome> completedOutcomes) {
        if (stateStore == null || decisionId == null) {
            return;
        }
        PauseState snapshot;
        synchronized (this) {
            List<Message> temp = new ArrayList<>(messages);
            if (completedOutcomes != null && !completedOutcomes.isEmpty()) {
                List<ToolResponseMessage.ToolResponse> doneResps = completedOutcomes.stream()
                        .map(o -> new ToolResponseMessage.ToolResponse(o.id(), o.name(), o.result()))
                        .toList();
                temp.add(ToolResponseMessage.builder().responses(doneResps).build());
            }
            List<ToolResponseMessage.ToolResponse> phResps = new ArrayList<>();
            phResps.add(new ToolResponseMessage.ToolResponse(
                    currentCall.id(), currentCall.name(),
                    PLACEHOLDER_MARKER + " 等待人工审批：" + decisionId));
            for (ToolCallExecutor.MergedToolCall rem : remainingCalls) {
                phResps.add(new ToolResponseMessage.ToolResponse(
                        rem.id(), rem.name(),
                        PLACEHOLDER_MARKER + " 排队等待前序审批：" + rem.name()));
            }
            temp.add(ToolResponseMessage.builder().responses(phResps).build());

            List<String> rows = new ArrayList<>();
            for (Message m : temp) {
                rows.add(serializer.toJsonArray(List.of(m)));
            }
            List<PauseState.PendingToolCall> pending = List.of(
                    new PauseState.PendingToolCall(currentCall.id(), currentCall.name(), currentCall.arguments()));
            List<PauseState.PendingToolCall> remaining = remainingCalls.stream()
                    .map(c -> new PauseState.PendingToolCall(c.id(), c.name(), c.arguments()))
                    .toList();
            snapshot = new PauseState(conversationId(), sessionId, query, params,
                    rows, round, pending, totalPromptTokens, totalCompletionTokens,
                    PauseState.Reason.HITL_TOOL_REQUEST, PauseState.SafePoint.TOOL_EXECUTION,
                    "等待人工审批：" + decisionId, System.currentTimeMillis(), decisionId, remaining);
        }
        stateStore.save(snapshot);
    }

    /** 二期 HITL：60s 超时或优雅停机挂起收尾（落盘 HITL_TOOL_REQUEST 快照 + 发 PAUSED 释放线程） */
    private void handleHitlPark(String decisionId,
                                ToolCallExecutor.MergedToolCall parkedCall,
                                List<ToolCallExecutor.MergedToolCall> remainingCalls,
                                List<ToolCallExecutor.ToolExecutionOutcome> completedOutcomes) {
        interruptCtx.fireInterrupt();
        PauseState snapshot;
        synchronized (this) {
            if (completedOutcomes != null && !completedOutcomes.isEmpty()) {
                List<ToolResponseMessage.ToolResponse> doneResps = completedOutcomes.stream()
                        .map(o -> new ToolResponseMessage.ToolResponse(o.id(), o.name(), o.result()))
                        .toList();
                appendToolResponses(doneResps);
            }
            List<ToolResponseMessage.ToolResponse> phResps = new ArrayList<>();
            phResps.add(new ToolResponseMessage.ToolResponse(
                    parkedCall.id(), parkedCall.name(),
                    PLACEHOLDER_MARKER + " 等待人工审批：" + decisionId));
            for (ToolCallExecutor.MergedToolCall rem : remainingCalls) {
                phResps.add(new ToolResponseMessage.ToolResponse(
                        rem.id(), rem.name(),
                        PLACEHOLDER_MARKER + " 排队等待前序审批：" + rem.name()));
            }
            appendToolResponses(phResps);

            List<String> rows = new ArrayList<>();
            for (Message m : messages) {
                rows.add(serializer.toJsonArray(List.of(m)));
            }
            List<PauseState.PendingToolCall> pending = List.of(
                    new PauseState.PendingToolCall(parkedCall.id(), parkedCall.name(), parkedCall.arguments()));
            List<PauseState.PendingToolCall> remaining = remainingCalls.stream()
                    .map(c -> new PauseState.PendingToolCall(c.id(), c.name(), c.arguments()))
                    .toList();
            snapshot = new PauseState(conversationId(), sessionId, query, params,
                    rows, round, pending, totalPromptTokens, totalCompletionTokens,
                    PauseState.Reason.HITL_TOOL_REQUEST, PauseState.SafePoint.TOOL_EXECUTION,
                    "等待人工审批：" + decisionId, System.currentTimeMillis(), decisionId, remaining);
        }
        if (stateStore != null) {
            stateStore.save(snapshot);
        }
        if (!terminalEmitted.compareAndSet(false, true)) {
            return;
        }
        persistTerminal("interrupted");
        emit(AgentStreamEvent.paused("HITL_TOOL_REQUEST", sessionId, decisionId));
        resultRef.set(AgentResult.paused(snapshot));
        finishSink();
        log.info("[AgentLoop] HITL 等待超时挂起: convId={}, round={}, decisionId={}, remaining={}",
                conversationId(), round, decisionId, remainingCalls.size());
    }

    // ==================== 终态 ====================

    private void completeTerminal(String answer, String think) {
        if (!terminalEmitted.compareAndSet(false, true)) {
            return;
        }
        // 持久化磁盘，三种形态：completed、error、interrupted
        persistTerminal("completed");
        // 非暂停终态：中断快照已消费/失效，删除防僵尸恢复
        discardSnapshot();

        emit(AgentStreamEvent.complete(totalPromptTokens, totalCompletionTokens,
                elapsedMs(), round, conversationId(), sessionId));

        resultRef.set(AgentResult.completed(answer, think));

        finishSink();
    }

    private void errorTerminal(Throwable err) {
        if (!terminalEmitted.compareAndSet(false, true)) {
            return;
        }
        persistTerminal("error");
        discardSnapshot();
        emit(AgentStreamEvent.complete(totalPromptTokens, totalCompletionTokens,
                elapsedMs(), round, conversationId(), sessionId));
        resultRef.set(AgentResult.failed("LLM_ERROR", err.getMessage()));
        finishSink();
    }

    /** 本次执行累计耗时（毫秒）；尚未开跑返回 null（序列化时省略） */
    private Long elapsedMs() {
        return startAtMs == 0L ? null : System.currentTimeMillis() - startAtMs;
    }

    /** 删除该会话的中断快照（非 Paused 终态时调用；主 Agent 同步级联清理 :: 子快照防僵尸恢复） */
    private void discardSnapshot() {
        if (stateStore == null) {
            return;
        }
        try {
            stateStore.delete(conversationId());
            if (!params.isSubAgent()) {
                stateStore.deleteByPrefix(conversationId() + "::");
            }
        } catch (Exception e) {
            log.warn("中断快照清理失败: convId={}", conversationId(), e);
        }
    }

    private void finishSink() {
        sink.tryEmitComplete();
        taskManager.unregisterTask(conversationId());
        if (interruptCtx.isInterrupted()) {
            toolPool.shutdownNow();
        } else {
            toolPool.shutdown();
        }
    }

    // ==================== 落库（终态一次 + 兜底） ====================
    // 持久化磁盘，三种形态：completed、error、interrupted
    private void persistTerminal(String status) {
        if (!persisted.compareAndSet(false, true)) {
            return;
        }
        if (sessionStore != null) {
            try {
                // original 视图从历史条数(即本轮 user 消息)起追加（原始链不被压缩污染）；working 全量替换
                // M-SA1：子 Agent 跳过 agentx_conversation 状态更新
                sessionStore.persistTerminal(conversationId(), sessionId, status, originalChain, messages, historySize, !params.isSubAgent());
            } catch (Exception e) {
                log.error("终态落库失败: convId={}, status={}", conversationId(), status, e);
            }
        }
        // 监控中心挂点：提问终态（completed 才提取最终回答，口径 = AnswerExtractor，与聊天回放同源）
        if (traceCollector != null) {
            String answer = "completed".equals(status) ? AnswerExtractor.extract(originalChain) : null;
            try {
                traceCollector.closeSession(sessionId, params.effectiveRootConversationId(), status, answer);
            } catch (Exception e) {
                log.warn("监控 closeSession 失败（不影响主流程）: convId={}, sessionId={}, status={}",
                        params.effectiveRootConversationId(), sessionId, status, e);
            }
        }
    }

    /**
     * 强制停止回调（stopTask / 子 Agent 超时触发）：
     * 1) 置位中断与终态标记，阻断工具异步回调续跑下一轮（防僵尸循环）；
     * 2) 立即中断线程池并抢占 persisted 标记，跳过失败半截轨迹的 sessionStore 写入（防脏上下文污染）；
     * 3) 仅关闭监控会话，防止监控表状态永久停留在 running。
     */
    private void onForceStop() {
        interruptCtx.fireInterrupt();
        terminalEmitted.set(true);
        current = null;
        toolPool.shutdownNow();
        if (persisted.compareAndSet(false, true) && traceCollector != null) {
            try {
                traceCollector.closeSession(sessionId, params.effectiveRootConversationId(), "interrupted", null);
            } catch (Exception e) {
                log.warn("强制停止 closeSession 失败（不影响主流程）: convId={}, sessionId={}",
                        params.effectiveRootConversationId(), sessionId, e);
            }
        }
        taskManager.unregisterTask(conversationId());
        log.info("执行已强制停止: convId={}, round={}", conversationId(), round);
    }

    /** doFinally 兜底：外部 CANCEL 走强停阻断（防僵尸循环与脏上下文），其余未落库情况按 interrupted 处理 */
    private void fallbackPersist(reactor.core.publisher.SignalType sig) {
        if (sig == reactor.core.publisher.SignalType.CANCEL) {
            onForceStop();
            return;
        }
        if (persisted.compareAndSet(false, true)) {
            if (sessionStore != null) {
                try {
                    sessionStore.persistTerminal(conversationId(), sessionId, "interrupted", originalChain, messages, historySize, !params.isSubAgent());
                } catch (Exception e) {
                    log.warn("兜底落库失败: convId={}", conversationId(), e);
                }
            }
            // M-SA3 补充：stopStream / 超时取消等未经过 onInterrupt 的路径也必须关闭监控会话，防状态永久停留在 running
            if (traceCollector != null) {
                try {
                    traceCollector.closeSession(sessionId, params.effectiveRootConversationId(), "interrupted", null);
                } catch (Exception e) {
                    log.warn("兜底 closeSession 失败（不影响主流程）: convId={}, sessionId={}",
                            params.effectiveRootConversationId(), sessionId, e);
                }
            }
        }
        taskManager.unregisterTask(conversationId());
    }

    // ==================== 小工具 ====================

    private void appendToolResponses(List<ToolResponseMessage.ToolResponse> responses) {
        ToolResponseMessage trm = ToolResponseMessage.builder().responses(responses).build();
        messages.add(trm);
        originalChain.add(trm);  // original 视图同步追加（真相链只增不减）
        for (ToolResponseMessage.ToolResponse r : responses) {
            respondedToolCallIds.add(r.id());
        }
    }

    // 任务未正常完成时、针对未匹配对的工具、填充响应response结果。保证【工具调用 --- 工具结果返回】成对出现
    private List<ToolResponseMessage.ToolResponse> placeholderResponses(List<ToolCall> calls, String text) {
        List<ToolResponseMessage.ToolResponse> list = new ArrayList<>();
        for (ToolCall tc : calls) {
            list.add(new ToolResponseMessage.ToolResponse(tc.id(), tc.name(), text));
        }
        return list;
    }

    private List<ToolCall> buildToolCalls(RoundState rs) {
        List<ToolCall> list = new ArrayList<>();
        for (MergedBuilder b : rs.toolCallBuilders.values()) {
            String args = sanitizeArgs(b.arguments.toString());
            list.add(new ToolCall(b.id, "function", b.name == null ? "" : b.name, args));
        }
        return list;
    }

    private static String sanitizeArgs(String args) {
        if (args == null || args.isBlank()) {
            return "{}";
        }
        String trimmed = args.trim();
        if (!JsonRepairUtil.isValidJson(trimmed)) {
            return "{}";
        }
        return trimmed;
    }

    private String toolCallsJson(List<ToolCall> calls) {
        StringBuilder sb = new StringBuilder("{\"tool_calls\":[");
        for (int i = 0; i < calls.size(); i++) {
            ToolCall tc = calls.get(i);
            if (i > 0) {
                sb.append(",");
            }
            sb.append("{\"id\":").append(quote(tc.id()))
                    .append(",\"name\":").append(quote(tc.name()))
                    .append(",\"arguments\":").append(quote(tc.arguments())).append("}");
        }
        return sb.append("]}").toString();
    }

    private static String quote(String s) {
        return "\"" + (s == null ? "" : s.replace("\\", "\\\\").replace("\"", "\\\"")
                .replace("\n", "\\n").replace("\r", "\\r")) + "\"";
    }

    private Map<String, Object> reasoningProps(String reasoning) {
        if (reasoning == null || reasoning.isEmpty()) {
            return Map.of();
        }
        return Map.of(MessageJsonSerializer.KEY_REASONING, reasoning);
    }

    private void accumulateTokens(RoundState rs) {
        totalPromptTokens += rs.roundPromptTokens;
        totalCompletionTokens += rs.roundCompletionTokens;
    }

    private void flushParser(RoundState rs) {
        ThinkTagParser.Output out = rs.parser.flush();
        if (out.thinkingDelta() != null) {
            markThinkChunk(rs);
            rs.reasoningBuffer.append(out.thinkingDelta());
            if (thinkingMode == ThinkingMode.THINK_TAG) {
                emit(AgentStreamEvent.thinking(out.thinkingDelta()));
            }
        }
        if (out.textDelta() != null) {
            rs.textBuffer.append(out.textDelta());
            emit(AgentStreamEvent.text(out.textDelta()));
        }
    }

    private void traceRound(RoundState rs, String output, String think, boolean success, String error) {
        if (traceCollector == null) {
            return;
        }
        long thinkDurationMs = rs.thinkStartAtMs > 0L
                ? Math.max(0L, rs.thinkEndAtMs - rs.thinkStartAtMs) : 0L;
        String agentCode = (params.getAgentCode() == null || params.getAgentCode().isBlank())
                ? "router" : params.getAgentCode();
        traceCollector.trace(sessionId, params.effectiveRootConversationId(), round,
                rs.inputSnapshot, output, think,
                rs.roundPromptTokens, rs.roundCompletionTokens,
                System.currentTimeMillis() - rs.startedAt, thinkDurationMs, success, error,
                agentCode, params.getParentSessionId());
    }

    /** 记录本轮 reasoning chunk 的首末时刻（trace 的 think_duration_ms 数据源） */
    private static void markThinkChunk(RoundState rs) {
        long now = System.currentTimeMillis();
        if (rs.thinkStartAtMs == 0L) {
            rs.thinkStartAtMs = now;
        }
        rs.thinkEndAtMs = now;
    }

    private void emit(AgentStreamEvent event) {
        synchronized (emitLock) {
            sink.tryEmitNext(event);
        }
    }

    private static long nz(Integer v) {
        return v == null ? 0L : v;
    }

    // ==================== 轮次状态 ====================

    private static final class RoundState {
        final List<Message> inputSnapshot;
        /** 本轮可用工具映射（常驻 + 已发现延迟 + tool_search + context_reload） */
        final Map<String, ToolCallback> toolMap;
        final StringBuilder textBuffer = new StringBuilder();
        final StringBuilder reasoningBuffer = new StringBuilder();
        final Map<String, MergedBuilder> toolCallBuilders = new LinkedHashMap<>();
        final ThinkTagParser parser = new ThinkTagParser();
        final long startedAt = System.currentTimeMillis();
        long roundPromptTokens;
        long roundCompletionTokens;
        /** 本轮首/末 reasoning chunk 时刻（毫秒；0 = 本轮无思考），trace 落 think_duration_ms */
        long thinkStartAtMs;
        long thinkEndAtMs;
        volatile boolean sawToolCall;

        RoundState(List<Message> inputSnapshot, Map<String, ToolCallback> toolMap) {
            this.inputSnapshot = inputSnapshot;
            this.toolMap = toolMap;
        }
    }

    private static final class MergedBuilder {
        String id;
        String name;
        final StringBuilder arguments = new StringBuilder();
    }
}
