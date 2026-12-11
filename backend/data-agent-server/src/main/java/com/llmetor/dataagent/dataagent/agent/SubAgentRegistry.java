package com.llmetor.dataagent.dataagent.agent;

import com.llmetor.dataagent.auth.HuaxiAuthContext;
import com.llmetor.dataagent.dataagent.config.DataAgentToolsConfig;
import com.llmetor.dataagent.memory.hook.MemoryPromptContributor;
import com.llmetor.dataagent.memory.hook.MemoryToolProvider;
import org.springframework.beans.factory.ObjectProvider;
import com.llmetor.dataagent.dataagent.file.FileManageService;
import com.llmetor.dataagent.dataagent.hitl.DecisionService;
import com.llmetor.dataagent.dataagent.mcp.McpClientRegistry;
import com.llmetor.dataagent.dataagent.mcp.McpServerManager;
import com.llmetor.dataagent.dataagent.prompt.SessionFilesPromptBuilder;
import com.llmetor.dataagent.dataagent.prompt.UserContextBuilder;
import com.llmetor.dataagent.dataagent.skill.SkillManager;
import com.llmetor.dataagent.dataagent.tools.AnalyzeFileTool;
import com.llmetor.miniagentx.agent.AgentTaskManager;
import com.llmetor.miniagentx.agent.LoopGuardConfig;
import com.llmetor.miniagentx.agent.ReactAgent;
import com.llmetor.miniagentx.agent.SubAgentTool;
import com.llmetor.miniagentx.context.ContextPolicy;
import com.llmetor.miniagentx.interrupt.PauseStateStore;
import com.llmetor.miniagentx.memory.AgentxSessionStore;
import com.llmetor.miniagentx.model.ThinkingMode;
import com.llmetor.miniagentx.trace.TraceCollector;
import lombok.extern.slf4j.Slf4j;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.support.ToolCallbacks;
import org.springframework.ai.tool.ToolCallback;
import org.springframework.stereotype.Component;

import javax.sql.DataSource;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * M-SA4 垂类有状态子 Agent 注册表：
 * 将华西 4 大业务域（问数 / 首次填报 / 审核处理 / 驳回重提）封装为独立的 {@link SubAgentTool}，
 * 动态读取 {@link SkillManager} 中的最新 SKILL.md 正文（支持 /skills 页面在线编辑与启停热生效）。
 */
@Slf4j
@Component
public class SubAgentRegistry {

    public static final String CODE_DATA_ANALYSIS = "data-analysis";
    public static final String CODE_DECLARANT_FILL = "declarant-fill";
    public static final String CODE_REVIEWER_WORKFLOW = "reviewer-workflow";
    public static final String CODE_DECLARANT_WORKFLOW = "declarant-workflow";

    public static final String TOOL_DATA_ANALYSIS = "call_data_analysis";
    public static final String TOOL_DECLARANT_FILL = "call_declarant_fill";
    public static final String TOOL_REVIEWER_WORKFLOW = "call_reviewer_workflow";
    public static final String TOOL_DECLARANT_RESUBMIT = "call_declarant_resubmit";

    /** 已被提升为独立子 Agent 的 4 个垂类技能名（主路由 SkillsTool 排除它们，仅保留扩展技能） */
    public static final Set<String> VERTICAL_SKILLS = Set.of(
            CODE_DATA_ANALYSIS, CODE_DECLARANT_FILL, CODE_REVIEWER_WORKFLOW, CODE_DECLARANT_WORKFLOW);

    /** 技能名 → 主路由委派工具名（用于 /斜杠命令 强制定向委派） */
    public static final Map<String, String> SKILL_TO_TOOL = Map.of(
            CODE_DATA_ANALYSIS, TOOL_DATA_ANALYSIS,
            CODE_DECLARANT_FILL, TOOL_DECLARANT_FILL,
            CODE_REVIEWER_WORKFLOW, TOOL_REVIEWER_WORKFLOW,
            CODE_DECLARANT_WORKFLOW, TOOL_DECLARANT_RESUBMIT);

    /** 剥离 YAML frontmatter */
    private static final Pattern FRONTMATTER_RE = Pattern.compile("^---\\r?\\n[\\s\\S]*?\\r?\\n---\\r?\\n?");

    private final DataAgentToolsConfig.SubAgentToolGroups toolGroups;
    private final SkillManager skillManager;
    private final UserContextBuilder userContextBuilder;
    private final SessionFilesPromptBuilder sessionFilesPromptBuilder;
    private final FileManageService fileManageService;
    private final AnalyzeFileTool analyzeFileTool;
    private final McpClientRegistry mcpRegistry;
    private final DecisionService decisionService;
    private final MemoryPromptContributor memoryPromptContributor;
    private final MemoryToolProvider memoryToolProvider;

    public SubAgentRegistry(DataAgentToolsConfig.SubAgentToolGroups toolGroups,
                            SkillManager skillManager,
                            UserContextBuilder userContextBuilder,
                            SessionFilesPromptBuilder sessionFilesPromptBuilder,
                            FileManageService fileManageService,
                            AnalyzeFileTool analyzeFileTool,
                            McpClientRegistry mcpRegistry,
                            DecisionService decisionService,
                            ObjectProvider<MemoryPromptContributor> memoryPromptProvider,
                            ObjectProvider<MemoryToolProvider> memoryToolProvider) {
        this.toolGroups = toolGroups;
        this.skillManager = skillManager;
        this.userContextBuilder = userContextBuilder;
        this.sessionFilesPromptBuilder = sessionFilesPromptBuilder;
        this.fileManageService = fileManageService;
        this.analyzeFileTool = analyzeFileTool;
        this.mcpRegistry = mcpRegistry;
        this.decisionService = decisionService;
        this.memoryPromptContributor = memoryPromptProvider != null ? memoryPromptProvider.getIfAvailable() : null;
        this.memoryToolProvider = memoryToolProvider != null ? memoryToolProvider.getIfAvailable() : null;
    }

    public ToolCallback cancelConfirmTool() {
        return toolGroups.cancelConfirmTool();
    }

    public ToolCallback todoWriteTool() {
        return toolGroups.todoWriteTool();
    }

    public ToolCallback askUserQuestionTool() {
        return toolGroups.askUserQuestionTool();
    }

    public ToolCallback confirmPlanTool() {
        return toolGroups.confirmPlanTool();
    }

    /**
     * 为当前请求构建全部已启用的垂类 SubAgentTool 列表。
     */
    public List<ToolCallback> buildSubAgentTools(Long userId,
                                                 String rootConvId,
                                                 List<String> fileIds,
                                                 ChatModel resolvedChatModel,
                                                 String thinkingOffParam,
                                                 ThinkingMode thinkingMode,
                                                 int maxRounds,
                                                 long retryIntervalMs,
                                                 AgentTaskManager taskManager,
                                                 DataSource dataSource,
                                                 AgentxSessionStore sessionStore,
                                                 TraceCollector traceCollector,
                                                 PauseStateStore pauseStateStore,
                                                 ContextPolicy contextPolicy,
                                                 LoopGuardConfig loopGuardConfig) {
        String userCtx = userContextBuilder.build(userId);
        String filesCtx = sessionFilesPromptBuilder.build(rootConvId, fileIds);
        boolean hasAnyFile = !fileManageService.listByConversationId(rootConvId).isEmpty();
        List<ToolCallback> alwaysMcpTools = mcpRegistry.toolsOfInjectMode(McpServerManager.INJECT_ALWAYS);
        // 子 Agent 硬超时必须大于 HITL 在线等待窗口（含多卡串联缓冲），防止填表/审批中途被 600s 兜底强杀
        long subTimeoutMs = resolveSubAgentTimeoutMs();

        List<ToolCallback> result = new ArrayList<>();

        // 1. 问数分析子 Agent（常驻 SQL 六工具 + lookupGlossary + HITL + MCP 图表 + TodoWrite）
        if (isSkillEnabledOrFallback(CODE_DATA_ANALYSIS)) {
            List<ToolCallback> tools = new ArrayList<>(toolGroups.dataAnalysisTools());
            if (alwaysMcpTools != null && !alwaysMcpTools.isEmpty()) {
                tools.addAll(alwaysMcpTools);
            }
            if (hasAnyFile) {
                tools.addAll(List.of(ToolCallbacks.from(analyzeFileTool)));
            }
            tools.addAll(memoryToolsFor(userId, CODE_DATA_ANALYSIS));
            String prompt = buildSubPrompt(CODE_DATA_ANALYSIS,
                    "你是华西项目管理平台的「数据分析专员」，负责查表、统计、对比、趋势分析、明细查询与可视化图表生成。"
                            + "你的 SQL 与图表工具已全部常驻可用，无需调用 tool_search，请直接按业务规范执行。"
                            + "【澄清与消歧时机铁律】1) 用户点名了具体项目/对象（如「南三高速公路项目 分析下这个项目」）时，必须先跑 1 条轻量 SQL 核验对象：命中 0 条直接告知未找到，命中多条则先在同轮正文用简洁 Markdown 输出候选对象对比表，紧接着调用 ask_user_question(required=true) 仅做 1 题对象消歧（卡片仅放标题与单选选项，严禁往 contextMarkdown 重复建表或复述正文），唯一命中则严禁事前弹窗，直接按「全维度概览」输出简洁体检简报并在文末给出可继续深挖的下钻方向；2) 仅当全局/跨项目宽泛分析或核心统计口径存在高歧义（且同会话与记忆未约定）时，才在同轮正文用 1 句简短说明引出问题并调用 ask_user_question(required=false) 弹出 1~2 题轻量澄清卡（优先 multiple 多选、短语选项 + defaultValue 推荐，卡片仅放题目选项，严禁问简版/详版等格式凑数题、严禁把正文长串清单塞进卡片或 contextMarkdown）。"
                            + "【查询收口铁律】轻量问题用 1~2 条聚合 SQL，完整报告用 3~6 条核心聚合 SQL（TopN 用 LIMIT 15）；拿到核心汇总指标后必须立即收口输出报告，严禁发散探测无关表或分页全拉导致无止境查库超时！",
                    userCtx, filesCtx, userId, rootConvId);
            result.add(new SubAgentTool(
                    TOOL_DATA_ANALYSIS,
                    CODE_DATA_ANALYSIS,
                    "委派「数据分析专员」执行数据库统计查询、项目/合同/台账/进度分析、指标口径查询与图表生成（有跨轮记忆，支持追问下钻）",
                    p -> buildSubReactAgent(resolvedChatModel, prompt, tools, thinkingMode, thinkingOffParam,
                            subMaxRounds(maxRounds), retryIntervalMs, taskManager, dataSource, sessionStore, traceCollector,
                            pauseStateStore, contextPolicy, loopGuardConfig),
                    subTimeoutMs));
        }

        // 2. 首次填报子 Agent（常驻填报工具 + 向导卡片工具 + HITL + TodoWrite）
        if (isSkillEnabledOrFallback(CODE_DECLARANT_FILL)) {
            List<ToolCallback> tools = new ArrayList<>(toolGroups.declarantFillTools());
            if (hasAnyFile) {
                tools.addAll(List.of(ToolCallbacks.from(analyzeFileTool)));
            }
            tools.addAll(memoryToolsFor(userId, CODE_DECLARANT_FILL));
            String activeFillFormCtx = decisionService != null
                    ? decisionService.buildActiveFillFormPrompt(rootConvId, userId) : "";
            String basePrompt = buildSubPrompt(CODE_DECLARANT_FILL,
                    "你是华西项目管理平台的「资料填报专员」，负责项目资料首次填报全流程（定位草稿/项目/阶段 → 节点选择卡 → 类别表单卡直写入库 → 提审）。"
                            + "你的全部填报与向导卡片工具已常驻可用，无需调用 tool_search。若任务要求跨项目全量数量统计（如汇总全部已上报/已通过数量），请立即说明本专员仅负责填报办理与草稿管理、无法做全量聚合统计（需交由数据分析专员查库），严禁逐项目循环翻树盲猜！"
                            + "【向导卡片流铁律】"
                            + "1. 缺少项目/阶段/子阶段或存在歧义时，必须直接调用 `open_fill_locator` 弹出三步定位卡（不要用 listMyDrafts/listMyProjects/ask_user_question 手工拼文本选项目/阶段）；仅当三要素全部唯一命中时跳过定位卡，直接调 `open_fill_form(projectId, subStageId)` 打开持久节点卡。"
                            + "2. 用户在节点卡选定节点后，立即调用 `open_fill_form(projectId, subStageId, nodeId)` 弹出类别表单卡；用户点「暂存」后由后端直接入库，你只需输出简短暂存小结并再次调 `open_fill_form(projectId, subStageId)`（不传 nodeId）刷新节点卡。"
                            + "3. 表单打开期间用户口述补充字段时，调用 `prefill_fill_form` 推入AI预填高亮，严禁重开表单或替用户暂存。"
                            + "4. 第 7 步提审保持不变：点击「去提交审核」或明确提审时，先完成预检并在同轮正文用简洁 Markdown 输出提审前全景小结（项目/阶段/批次、已填与待传摘要、缺项提示），紧接着调 `listReviewOptions` + `ask_user_question(required=true)`（卡片仅放标题与 Q1/Q2 选项，严禁再在 `contextMarkdown` 重复写一遍提审小结；Q1 options 必须放具体审核人姓名/姓名+部门、严禁只放部门名称；Q2 提交说明须传 `defaultValue` 默认填充已填报摘要）收齐审核人/说明，再调 `submitLedgerForReview` 弹 PERMISSION 授权卡。"
                            + "输出最终正文的那一轮严禁附带任何工具调用（含 TodoWrite）。",
                    userCtx, filesCtx, userId, rootConvId);
            String prompt = activeFillFormCtx.isBlank() ? basePrompt : basePrompt + "\n\n---\n\n" + activeFillFormCtx;
            result.add(new SubAgentTool(
                    TOOL_DECLARANT_FILL,
                    CODE_DECLARANT_FILL,
                    "委派「资料填报专员」办理项目资料首次填报、续填草稿、查看我的项目/阶段/填报节点清单、暂存资料及提交审核",
                    p -> buildSubReactAgent(resolvedChatModel, prompt, tools, thinkingMode, thinkingOffParam,
                            subMaxRounds(maxRounds), retryIntervalMs, taskManager, dataSource, sessionStore, traceCollector,
                            pauseStateStore, contextPolicy, loopGuardConfig),
                    subTimeoutMs));
        }

        // 3. 审核处理子 Agent（常驻审核 8+2 工具 + HITL + TodoWrite）
        if (isSkillEnabledOrFallback(CODE_REVIEWER_WORKFLOW)) {
            List<ToolCallback> tools = new ArrayList<>(toolGroups.reviewerWorkflowTools());
            if (hasAnyFile) {
                tools.addAll(List.of(ToolCallbacks.from(analyzeFileTool)));
            }
            tools.addAll(memoryToolsFor(userId, CODE_REVIEWER_WORKFLOW));
            String activeReviewCtx = decisionService != null
                    ? decisionService.buildActiveReviewWorkbenchPrompt(rootConvId, userId) : "";
            String basePrompt = buildSubPrompt(CODE_REVIEWER_WORKFLOW,
                    "你是华西项目管理平台的「审核审批专员」，负责查看待审核/已办任务、审阅台账详情、查看会审选项，以及执行通过/驳回/部分通过审批。"
                            + "你的全部审核与 HITL 交互工具已常驻可用，无需调用 tool_search。交互遵循「待办卡片看全景、工作台做决策；已办直接 Markdown 表格呈现；强实时列表禁复用」："
                            + "① 【待办/已办分流与强实时刷新红线】查待办、或用户表示「我要去审核任务 / 重新审核新的任务 / 换一条审」但未明确指定具体哪一条时，必须调用 listReviewTasks(status=\"todo\") 打开右侧「待审任务工作台」供用户点选（有明确筛选条件可传 filter/keyword），正文 2~3 句 Markdown 概述总量/检出风险/超期/特殊流程与优先关注项，严禁复述四桶分拣或手写长表，严禁擅自替用户选第 1 条或下一条，严禁批量遍历展开多条详情；查已办/最近已办时必须调用 listReviewTasks(status=\"done\", limit=N)（默认 10、最大 30；不弹右侧工作台卡），直接在正文输出完整 Markdown 表格（列：序号、任务名称、流程类型、审核节点、提交人、审批结果、审批意见、办结时间；严禁暴露 taskId）。【强实时红线】任务状态可能随时通过右侧快轨或主平台后台改变，用户在新的提问轮次查询待办、已办或最新状态时（对比 [当前时刻] 与 [实时快照]），必须重新调用 listReviewTasks 刷新，严禁复用历史轮次结果！"
                            + "② 【点名例外与目标歧义对齐】若用户直接点名上一轮列表中的某 1 条任务（如「看第 2 条」「展开某条已办」），直接用上轮索引中的 taskId 调 getReviewDetail(taskId)，不要先重调 listReviewTasks；若用户给出简称命中多条待审、或在「重审刚取消的任务」与「挑选新任务」之间存在歧义、或审核意图/退回诉求不明确时，先在同轮正文用简洁 Markdown 列出候选任务对比表或状态小结，紧接着调用 ask_user_question(required=true) 弹出结构化选择卡与用户对齐（卡片仅放标题与选项，严禁在 contextMarkdown 重复复述正文，禁止纯文本让用户手打任务名），严禁盲目猜测执行；"
                            + "③ 【唯一锁定任务→待办出卡片，已办出轻量只读复盘】仅当用户明确点选某 1 条任务或名称唯一命中时，调用 getReviewDetail(taskId)（单轮仅限 1 条）。若为待办任务，工具会在右侧展开「红黄绿预审体检单 + AI 拟办方案」，正文用 2~3 句 Markdown 风险研判，严禁「详见下方卡片」或复述卡片已有字段；若为已办任务，工具走轻量只读模式（不弹出右侧工作台卡片），直接在正文清晰呈现办结结论、资料条目与审批轨迹，严禁暴露 taskId；"
                            + "④ 【已锁定 taskId 触发人工工作台】仅当收到明确携带唯一 taskId 的「开始审核该任务（taskId=...）」点击指令、或已看完详情并由用户明确要求人工审核该唯一任务时，直接调用 open_review_workbench(taskId)（仅在此已唯一锁定 taskId 的场景禁止再弹 ask_user_question 做冗余确认；未锁定唯一 taskId 严禁调用）；"
                            + "⑤ 体检单展示期间用户口述微调（改某条判定/意见、切换整单动作、指名下级审批人）必须调用 patchPrecheckDraft 推送补丁原地更新卡片，但仅限明确的祈使指令；疑问/询问类消息（如「从哪里来/是什么/为什么」）或仅粘贴引用卡片文字（含 💡 历史提示原文）时一律按提问只读答疑（queryPrecheckEvidence），严禁调用 patchPrecheckDraft 或任何改草稿动作；严禁重新调用 getReviewDetail 重发卡片、严禁替用户提交终签；返回含 approverCandidates（重名待指认）时须把候选原样转述给用户请其指认；"
                            + "⑥ 用户追问某条附件原文内容或历史同类审批口径时调用 queryPrecheckEvidence 只读回答（回答带页码引用），严禁借此重发任何卡片、严禁重置体检卡草稿；"
                            + "⑦ 用户明确要提交/采纳建议时，提示其点击体检卡上「⚡ 采纳 AI 建议，直接终签」按钮（快轨直出 L3 授权卡，不经你转述）；传统人工工作台（open_review_workbench、approveTask/rejectTask/partialApproveLedger）仅作兜底，不再主动强推；"
                            + "⑧ 用户在工作台提交后按返回 JSON 直接调用 approveTask / rejectTask / partialApproveLedger（系统自动弹 L3 红色授权卡终签），严禁再用 ask_user_question 重复追问审核结论；工作台打开期间用户口述润色意见或调整判定时调 prefill_review_workbench 推回卡片，严禁重开工作台或替用户提交。"
                            + "若用户意图模糊且你没有待审任务，提示用户可改说「处理驳回重提」切换到驳回重提专员。"
                            + "严禁要求用户手打序号或确认令牌。",
                    userCtx, filesCtx, userId, rootConvId);
            String prompt = activeReviewCtx.isBlank() ? basePrompt : basePrompt + "\n\n---\n\n" + activeReviewCtx;
            result.add(new SubAgentTool(
                    TOOL_REVIEWER_WORKFLOW,
                    CODE_REVIEWER_WORKFLOW,
                    "委派「审核审批专员」查询待我审核的任务清单、查看待审资料详情，以及办理审核通过、驳回或部分通过审批",
                    p -> buildSubReactAgent(resolvedChatModel, prompt, tools, thinkingMode, thinkingOffParam,
                            subMaxRounds(maxRounds), retryIntervalMs, taskManager, dataSource, sessionStore, traceCollector,
                            pauseStateStore, contextPolicy, loopGuardConfig),
                    subTimeoutMs));
        }

        // 4. 驳回重提子 Agent（常驻任务重提 4 工具 + HITL + TodoWrite）
        if (isSkillEnabledOrFallback(CODE_DECLARANT_WORKFLOW)) {
            List<ToolCallback> tools = new ArrayList<>(toolGroups.declarantWorkflowTools());
            if (hasAnyFile) {
                tools.addAll(List.of(ToolCallbacks.from(analyzeFileTool)));
            }
            tools.addAll(memoryToolsFor(userId, CODE_DECLARANT_WORKFLOW));
            String prompt = buildSubPrompt(CODE_DECLARANT_WORKFLOW,
                    "你是华西项目管理平台的「驳回重提专员」，负责查看申报人被驳回的待办任务、查看被驳回明细、暂存修改草稿以及重新提交审核。"
                            + "你的全部重提与 HITL 交互工具已常驻可用，无需调用 tool_search。用户在新的提问轮次询问待办/被驳/已办任务列表或最新状态时，必须重新调用 listMyTasks 刷新（历史轮次仅为当时快照，严禁复用）；若用户直接点名上轮列表某条看明细，则直接调用 getTaskDetail(taskId)。调用 getTaskDetail 前必须确认任务属于资料台账类且带有效台账 ID，严禁把项目批注等非台账任务 ID 反复传入 getTaskDetail！"
                            + "交互遵循「正文看全景，卡片只做选」：多条被驳任务挑选、行消歧及主动上传「待确认」文件类别映射时，先在同轮正文用简洁 Markdown 输出精简列表或状态小结，紧接着调用 ask_user_question(required=true) 弹卡（卡片仅放标题与选项，严禁在 contextMarkdown 重复写正文；唯一命中跳过）；批量修改先走 confirm_plan；重提参数收齐后直接调用 resubmitLedger，由系统自动弹出 HITL 授权确认卡，严禁要求用户手打序号或确认令牌。",
                    userCtx, filesCtx, userId, rootConvId);
            result.add(new SubAgentTool(
                    TOOL_DECLARANT_RESUBMIT,
                    CODE_DECLARANT_WORKFLOW,
                    "委派「驳回重提专员」查询我被驳回需修改重提的待办任务、查看驳回原因详情、暂存修改及重新提审",
                    p -> buildSubReactAgent(resolvedChatModel, prompt, tools, thinkingMode, thinkingOffParam,
                            subMaxRounds(maxRounds), retryIntervalMs, taskManager, dataSource, sessionStore, traceCollector,
                            pauseStateStore, contextPolicy, loopGuardConfig),
                    subTimeoutMs));
        }

        return List.copyOf(result);
    }

    /** 计算子 Agent 硬超时（覆盖长窗口 HITL 多卡联动耗时 + 10 分钟余量） */
    private long resolveSubAgentTimeoutMs() {
        if (decisionService == null || decisionService.getProperties() == null) {
            return SubAgentTool.DEFAULT_TIMEOUT_MS;
        }
        long inlineMs = Math.max(0L, (long) decisionService.getProperties().getInlineAwaitSeconds() * 1000L);
        long ttlMs = Math.max(0L, (long) decisionService.getProperties().getDefaultTtlMinutes() * 60_000L);
        long maxWaitMs = Math.max(inlineMs, ttlMs);
        return Math.max(SubAgentTool.DEFAULT_TIMEOUT_MS, maxWaitMs * 2L + 600_000L);
    }

    /** 限制子 Agent 单次委托最大轮次，防止无限探索拖垮 600s 超时窗口 */
    private static int subMaxRounds(int maxRounds) {
        return Math.min(Math.max(maxRounds, 1), 35);
    }

    private ReactAgent buildSubReactAgent(ChatModel chatModel,
                                          String instructions,
                                          List<ToolCallback> tools,
                                          ThinkingMode thinkingMode,
                                          String thinkingOffParam,
                                          int maxRounds,
                                          long retryIntervalMs,
                                          AgentTaskManager taskManager,
                                          DataSource dataSource,
                                          AgentxSessionStore sessionStore,
                                          TraceCollector traceCollector,
                                          PauseStateStore pauseStateStore,
                                          ContextPolicy contextPolicy,
                                          LoopGuardConfig loopGuardConfig) {
        return ReactAgent.builder()
                .chatModel(chatModel)
                .instructions(instructions)
                .tools(tools)
                .contextPolicy(contextPolicy)
                .thinkingMode(thinkingMode)
                .thinkingOffParam(thinkingOffParam)
                .loopGuard(loopGuardConfig)
                .maxRounds(maxRounds)
                .maxRetries(3)
                .retryIntervalMs(retryIntervalMs)
                .taskManager(taskManager)
                .dataSource(dataSource)
                .sessionStore(sessionStore)
                .traceCollector(traceCollector)
                .stateStore(pauseStateStore)
                .build();
    }

    /** 技能未在 DB 注册时兜底启用，若在 DB 中被显式停用则不挂载 */
    private boolean isSkillEnabledOrFallback(String skillName) {
        if (skillManager.isEnabled(skillName)) {
            return true;
        }
        // 如果 DB 中根本没有该记录（如最小测试库），默认启用；若存在且 disabled 则尊重管理员开关
        return skillManager.list().stream().noneMatch(s -> skillName.equals(s.name()));
    }

    private String buildSubPrompt(String skillName, String fallbackRole, String userCtx, String filesCtx,
                                  Long userId, String rootConvId) {
        String skillBody = loadSkillBody(skillName);
        StringBuilder sb = new StringBuilder();
        sb.append(fallbackRole).append("\n\n");
        if (!skillBody.isBlank()) {
            sb.append("## 业务操作规范（动态加载自技能 ").append(skillName).append("）\n")
                    .append(skillBody).append("\n\n");
        }
        sb.append("## 工具直发说明\n")
                .append("本专员所需全部工具已在当前会话直接提供，禁止调用或提及 `tool_search`。\n\n");
        if (userCtx != null && !userCtx.isBlank()) {
            sb.append("---\n\n").append(userCtx).append("\n\n");
        }
        String memCtx = buildMemoryPrompt(userId, rootConvId, skillName);
        if (!memCtx.isBlank()) {
            sb.append("---\n\n").append(memCtx).append("\n\n")
                    .append("【长期记忆使用提示】若任务中出现未知的项目简称/代称或提及「按之前规矩/习惯」，请先调用 `memory_search` 核查个人偏好或简称映射，再执行 SQL 或业务工具（所有实时数量与状态仍须通过工具查库核验）。\n\n");
        }
        if (filesCtx != null && !filesCtx.isBlank()) {
            sb.append("---\n\n").append(filesCtx).append("\n");
        }
        return sb.toString();
    }

    private String buildMemoryPrompt(Long userId, String rootConvId, String agentCode) {
        if (memoryPromptContributor == null || userId == null) {
            return "";
        }
        try {
            return memoryPromptContributor.build(currentTenantIdStr(), userId.toString(), rootConvId, agentCode);
        } catch (Exception e) {
            log.warn("[SubAgentRegistry] 长期记忆提示词构建失败（降级忽略）: skill={}", agentCode, e);
            return "";
        }
    }

    private List<ToolCallback> memoryToolsFor(Long userId, String agentCode) {
        if (memoryToolProvider == null || userId == null) {
            return List.of();
        }
        try {
            return memoryToolProvider.toolsFor(currentTenantIdStr(), userId.toString(), agentCode);
        } catch (Exception e) {
            log.warn("[SubAgentRegistry] 长期记忆工具装配失败（降级忽略）: skill={}", agentCode, e);
            return List.of();
        }
    }

    private static String currentTenantIdStr() {
        Long tid = HuaxiAuthContext.getTenantIdOrNull();
        return tid == null ? "0" : tid.toString();
    }

    private String loadSkillBody(String skillName) {
        try {
            String dir = skillManager.getEnabledSkillDir(skillName);
            if (dir == null) {
                return "";
            }
            Path md = Path.of(dir, "SKILL.md");
            if (!Files.isRegularFile(md)) {
                return "";
            }
            String raw = Files.readString(md, StandardCharsets.UTF_8);
            String body = FRONTMATTER_RE.matcher(raw).replaceFirst("").trim();
            // 剥离旧版关于必须先调 tool_search 发现工具的提示行，避免子 Agent 困惑
            StringBuilder cleaned = new StringBuilder();
            for (String line : body.split("\\r?\\n")) {
                if (line.contains("tool_search")) {
                    continue;
                }
                cleaned.append(line).append("\n");
            }
            return cleaned.toString().trim();
        } catch (Exception e) {
            log.warn("[SubAgentRegistry] 读取技能正文失败，降级使用内置角色提示: skill={}", skillName, e);
            return "";
        }
    }
}
