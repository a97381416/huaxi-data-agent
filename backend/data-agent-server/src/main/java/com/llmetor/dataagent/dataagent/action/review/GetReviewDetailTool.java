package com.llmetor.dataagent.dataagent.action.review;

import com.fasterxml.jackson.databind.JsonNode;
import com.llmetor.dataagent.dataagent.action.ActionAuditLogger;
import com.llmetor.dataagent.dataagent.action.RestActionClient;
import com.llmetor.dataagent.dataagent.action.task.DocLabels;
import com.llmetor.miniagentx.agent.ToolExecutionContext;
import lombok.extern.slf4j.Slf4j;
import org.springframework.ai.tool.annotation.Tool;
import org.springframework.ai.tool.annotation.ToolParam;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 审核详情聚合工具（M-E3，读）：一次调用拼出「台账头 + 文件填报 + 审批轨迹 + 审批链」，
 * 并发射 {@code REVIEW_DETAIL} 非阻塞详情卡。
 *
 * <p>卡片载荷按 {@code nodeName} 分组（异常节点默认展开），前端在正文渲染三段式详情卡，
 * 支持「更多字段 440px」「宽屏全貌 880px」抽屉；{@code version: 2} 原地叠加 {@code precheck}
 * 红黄绿体检单（未命中缓存时触发 ON_DEMAND 按需入队，不阻塞卡片返回）。
 * 返回给 LLM 的正文压缩为 2~3 句风险重点，不再重复输出长表格。</p>
 */
@Slf4j
@Component
public class GetReviewDetailTool {

    /** 同一用户提问轮次（rootSessionId）防盲扫容量上限，避免内存无界增长 */
    private static final int MAX_SESSION_GUARDS = 2048;

    private final RestActionClient restActionClient;
    private final ReviewSupport support;
    private final ActionAuditLogger auditLogger;
    private final ReviewPrecheckViewAssembler precheckAssembler;

    /**
     * 同轮防盲扫护栏：记录每个 rootSessionId 当轮已展开的 taskId 与标题。
     * 防止模型在未指定具体任务时连调多次 getReviewDetail 逐条遍历（误触发多条预审与强制切换工作台）。
     */
    private final Map<String, SessionTaskSlot> sessionDetailGuards = Collections.synchronizedMap(
            new LinkedHashMap<>(128, 0.75f, true) {
                @Override
                protected boolean removeEldestEntry(Map.Entry<String, SessionTaskSlot> eldest) {
                    return size() > MAX_SESSION_GUARDS;
                }
            });

    private record SessionTaskSlot(String taskId, String title) {
    }

    private record ClaimResult(SessionTaskSlot conflict, boolean newlyClaimed) {
    }

    public GetReviewDetailTool(RestActionClient restActionClient,
                               ReviewSupport support,
                               ActionAuditLogger auditLogger,
                               ReviewPrecheckViewAssembler precheckAssembler) {
        this.restActionClient = restActionClient;
        this.support = support;
        this.auditLogger = auditLogger;
        this.precheckAssembler = precheckAssembler;
    }

    @Tool(name = "getReviewDetail",
            description = "查看用户唯一指定的 1 条审核任务的详情：文件填报逐条清单（按节点分组，含类别/类别编码、原始文件名与链接、补充附件、" +
                    "申报摘要、提供人与提供时间、备注、上次PM意见、状态）、流程类型（常规=通过即定稿；特殊=通过后需选下级审批人）、" +
                    "我的审核角色（PM=需逐条填意见 / 部门·领导=只填总意见）、会签位置（是否本节点最后一位审核人）、" +
                    "审批轨迹（含「发起提交 / 补正重提」语义与时间顺序）、审批链（驳回目标候选）。" +
                    "待办任务调用后会在右侧工作台展开详情卡，正文用 2~3 句 Markdown 做风险研判，严禁「详见下方卡片」或手写长表格；" +
                    "已办任务采用轻量只读模式，不弹出右侧工作台卡片，直接返回办结结论、条目明细与审批轨迹供你在正文呈现。" +
                    "铁律：单轮仅可查看用户明确指定的 1 条任务，严禁未经用户指定擅自猜测或连续调用本工具遍历多条任务！" +
                    "若用户未指定具体任务，请调用 listReviewTasks 打开待审任务工作台或 ask_user_question(required=true) 对齐。" +
                    "taskId 来自 listReviewTasks 返回的任务ID（字符串，原样传入）。")
    public String getReviewDetail(
            @ToolParam(description = "任务ID（来自 listReviewTasks 返回，字符串原样传入）", required = true)
            String taskId,
            @ToolParam(description = "用户身份标识，由框架自动注入真实值", required = false) String userId,
            @ToolParam(description = "访问令牌，由框架自动注入真实值", required = false) String token,
            @ToolParam(description = "租户标识，由框架自动注入真实值", required = false) String tenantId,
            @ToolParam(description = "会话标识，由框架自动注入真实值", required = false) String conversationId) {

        Long uid = ReviewSupport.parseUserId(userId);
        if (uid == null) {
            return "❌ 未获取到当前用户身份，请让用户重新登录后再试。";
        }
        String normalizedTaskId = taskId == null ? "" : taskId.trim();
        if (normalizedTaskId.isEmpty()) {
            return "❌ 缺少 taskId，请先通过 listReviewTasks 打开待审任务工作台或 ask_user_question(required=true) 让用户选定具体任务。";
        }
        Long tenant = ReviewSupport.parseLong(tenantId);

        String rootSessionId = ToolExecutionContext.currentRootSessionId();
        ClaimResult claim = claimSessionTask(rootSessionId, normalizedTaskId);
        if (claim.conflict() != null) {
            SessionTaskSlot prev = claim.conflict();
            String label = (prev.title() == null || prev.title().isBlank())
                    ? "taskId=" + prev.taskId()
                    : "「" + prev.title() + "」";
            log.info("[review] 拦截同轮连续展开多条详情: rootSessionId={}, prevTask={}, rejectedTask={}",
                    rootSessionId, prev.taskId(), normalizedTaskId);
            return "⛔ 本轮已展开任务 " + label + " 的详情卡，单轮禁止未经用户指定连续猜测或遍历展开其他任务详情。"
                    + "若用户未明确指定要审哪条（如「我要去审核任务 / 重新审核新任务」），"
                    + "请立即调用 listReviewTasks(status=\"todo\") 打开右侧待审任务工作台供用户点选；"
                    + "若目标存在多条候选歧义，请调用 ask_user_question(required=true) 与用户对齐。";
        }

        boolean emittedDetail = false;
        try {
            ReviewSupport.ReviewTaskRef task = support.findMyReviewTask(normalizedTaskId, uid, token, tenant);
            if (task == null) {
                return "❌ 未在您的待办/已办中找到该任务（任务 ID 无效、已办结或不属于您）。请先用 listReviewTasks 确认任务 ID。";
            }
            if ("submitter".equals(task.nodeType())) {
                return "ℹ️ 任务 `" + task.taskId() + "` 是**重新填写任务**（您自己申报的台账被驳回/部分通过待重提），"
                        + "不属于审核操作。请切换到申报技能（declarant-workflow）处理：查被驳明细、改资料、重新提交。";
            }

            updateSessionTaskTitle(rootSessionId, normalizedTaskId, task.title());
            if (!task.todo()) {
                // 已办任务走轻量只读复盘：不触发按需预审、不发射 REVIEW_DETAIL 抢占右侧审批工作台
                emittedDetail = true;
                return buildDoneReviewSummary(task, uid, conversationId, token, tenant);
            }
            if (!task.docLedger()) {
                emittedDetail = true;
                return buildPlainTaskSummary(task, uid, conversationId, token, tenant);
            }

            // 采集 + 载荷组装主体（快轨 REST 复用同一入口，保证对话/快轨同源）
            DetailPayload detail = buildDetail(task, token, tenant, true);
            boolean emitted = ToolExecutionContext.emitUiBlock("REVIEW_DETAIL", detail.payload());
            emittedDetail = true;
            log.debug("[review] REVIEW_DETAIL emitted={}, taskId={}, nodes={}, rows={}",
                    emitted, task.taskId(), detail.nodesCount(), detail.pendingRows().size());

            audit(uid, conversationId, task, "doc");

            // L1 正文：极简 1 句话摘要（≤60字），明细/流程/风险已完整呈现在详情卡中，禁止正文展开罗列
            List<JsonNode> pendingRows = detail.pendingRows();
            int vacant = detail.vacantCount();
            int returnedCount = detail.returnedCount();
            StringBuilder sb = new StringBuilder();
            sb.append("已展开「").append(task.title()).append("」详情卡（")
                    .append(task.isSpecial() ? "特殊流程" : "常规流程")
                    .append(" · ").append(detail.gates().pmOpinion() ? "PM审核" : "部门/领导审核").append("），");
            if (!pendingRows.isEmpty()) {
                sb.append("待审 ").append(pendingRows.size()).append(" 项");
                if (vacant > 0) {
                    sb.append("（含 ").append(vacant).append(" 项空缺）");
                }
                if (returnedCount > 0) {
                    sb.append("（含 ").append(returnedCount).append(" 项上次退回）");
                }
                sb.append("。");
            } else {
                sb.append("本节点暂无待审条目。");
            }
            // 预审完成态追加一句红黄绿计数（排队/执行中不播报，避免误导）
            Object precheckStatus = detail.precheck().precheck().get("status");
            if ("DONE".equals(precheckStatus) || "PARTIAL_DONE".equals(precheckStatus)) {
                sb.append("AI 预审：🟢").append(intValue(detail.precheck().precheck().get("greenCount")))
                        .append(" 🟡").append(intValue(detail.precheck().precheck().get("yellowCount")))
                        .append(" 🔴").append(intValue(detail.precheck().precheck().get("redCount"))).append("。");
            }
            sb.append("\n[系统提示：详情已在右侧工作台展开；请用 2~3 句 Markdown 做风险研判（总量体检 + 红黄灯重点 + 建议动作），"
                    + "严禁「详见下方卡片」式空话，严禁复述卡片已有字段或分点罗列。]");
            return sb.toString();
        } catch (ReviewSupport.TaskFlowException e) {
            return e.getMessage();
        } finally {
            if (!emittedDetail && claim.newlyClaimed()) {
                releaseSessionTask(rootSessionId, normalizedTaskId);
            }
        }
    }

    /** 检查并占用当前提问轮次的任务详情槽位；若本轮已占用其他 taskId，返回冲突槽位 */
    private ClaimResult claimSessionTask(String rootSessionId, String taskId) {
        if (rootSessionId == null || rootSessionId.isBlank()) {
            return new ClaimResult(null, false);
        }
        synchronized (sessionDetailGuards) {
            SessionTaskSlot existing = sessionDetailGuards.get(rootSessionId);
            if (existing != null) {
                return existing.taskId().equals(taskId)
                        ? new ClaimResult(null, false)
                        : new ClaimResult(existing, false);
            }
            sessionDetailGuards.put(rootSessionId, new SessionTaskSlot(taskId, ""));
            return new ClaimResult(null, true);
        }
    }

    /** 补写已占用槽位的任务标题，便于拦截至多条时返回直观提示 */
    private void updateSessionTaskTitle(String rootSessionId, String taskId, String title) {
        if (rootSessionId == null || rootSessionId.isBlank()) {
            return;
        }
        synchronized (sessionDetailGuards) {
            SessionTaskSlot current = sessionDetailGuards.get(rootSessionId);
            if (current != null && current.taskId().equals(taskId)) {
                sessionDetailGuards.put(rootSessionId, new SessionTaskSlot(taskId, title == null ? "" : title));
            }
        }
    }

    /** 未能成功展开详情卡（如任务不存在/为重新填写任务/接口异常）时释放本轮槽位，允许纠错重试 */
    private void releaseSessionTask(String rootSessionId, String taskId) {
        if (rootSessionId == null || rootSessionId.isBlank()) {
            return;
        }
        synchronized (sessionDetailGuards) {
            SessionTaskSlot current = sessionDetailGuards.get(rootSessionId);
            if (current != null && current.taskId().equals(taskId)) {
                sessionDetailGuards.remove(rootSessionId);
            }
        }
    }

    /** 详情载荷组装结果（正文摘要与快轨 REST 共用的采集副产物） */
    public record DetailPayload(Map<String, Object> payload, List<JsonNode> pendingRows,
                                int vacantCount, int returnedCount,
                                ReviewSupport.RoleGates gates,
                                ReviewPrecheckViewAssembler.DetailView precheck, int nodesCount) {
    }

    /**
     * 资料台账详情载荷组装主体（包内复用：快轨 {@code GET /api/review/precheck/detail}）。
     *
     * <p>只组装载荷，不发射 UI_BLOCK、不写审计；采集链与对话工具完全一致
     * （台账头 / 角色门控 / pm-opinion 行 / approve-check / 轨迹 / 审批链 / 三段式节点）。</p>
     *
     * @param triggerOnDemand false=只读轮询：不触发 {@code PrecheckOnDemandService.ensureEnqueued}
     *                        （通过传入 docLedger=false 的只读投影关闭按需入队副作用，采集内容不变）
     */
    public DetailPayload buildDetail(ReviewSupport.ReviewTaskRef task, String token, Long tenant,
                                     boolean triggerOnDemand) {
        JsonNode header = task.ledgerHeader();
        ReviewSupport.RoleGates gates = support.loadRoleGates(token, tenant);

        // 待审行集（主后端已滤掉 待上传/已通过 行，与 PC 审核弹框同源）
        RestActionClient.ActionResult pr = restActionClient.get(
                "/doc/ledger-process/pm-opinion/list", Map.of("ledgerId", task.ledgerId()), token, tenant);
        JsonNode stats = pr.success() && pr.data().isObject() ? pr.data().path("stats") : null;
        List<JsonNode> pendingRows = new ArrayList<>();
        Map<String, PendingMeta> pendingByEntry = new LinkedHashMap<>();
        if (pr.success() && pr.data().isObject()) {
            int rowNo = 0;
            for (JsonNode row : pr.data().path("rows")) {
                rowNo++;
                pendingRows.add(row);
                pendingByEntry.put(entryKey(row), new PendingMeta(rowNo, row));
            }
        }

        // 会签位置
        boolean lastInNode = true;
        String strategy = "";
        RestActionClient.ActionResult cr = restActionClient.get(
                "/task-center/task/approve-check", Map.of("taskId", task.taskId()), token, tenant);
        if (cr.success() && cr.data() != null && cr.data().isObject()) {
            lastInNode = cr.data().path("isLastInNode").asBoolean(true);
            strategy = ReviewSupport.strategyLabel(cr.data().path("approvalStrategy").asText(""));
        }

        // 审批轨迹 / 审批链
        List<Map<String, Object>> auditLogs = loadAuditLogs(task.ledgerId(), token, tenant);
        List<Map<String, Object>> chain = loadChain(task.taskId(), token, tenant);

        // 三段式节点（以台账完整文件填报为骨架，合并待审行状态）
        List<Map<String, Object>> nodes = buildNodes(header, pendingByEntry, pendingRows);

        // 块 3：按 entryId 索引的最原始条目字段快照（pm-opinion 行优先 / 台账 nodeGroups 归档行兜底），
        // 供 focusItems/normalItems 两数组无差别透出，前端核验卡无需再拼凑字段
        Map<String, ReviewPrecheckViewAssembler.RawEntry> rawEntries = buildRawEntries(header, pendingRows);

        int vacant = stats == null ? 0 : stats.path("vacant").asInt(0);
        int returnedCount = countReturned(pendingRows);
        List<String> risks = buildRisks(task, gates, lastInNode, strategy, vacant, returnedCount, auditLogs);

        // 预审体检单：分桶明细 + 拟办分流 + 按需入队（任何失败均降级为空，不阻断详情卡）
        ReviewPrecheckViewAssembler.DetailView precheck =
                precheckAssembler.buildPrecheckDetail(readOnlyTask(task, triggerOnDemand),
                        header, gates, pendingRows, rawEntries, lastInNode, token, tenant);
        precheckAssembler.injectNodeLightColors(nodes, precheck);

        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("version", 2);
        payload.put("taskId", task.taskId());
        payload.put("ledgerId", task.ledgerId());
        payload.put("docLedger", true);
        payload.put("basicInfo", buildBasicInfo(task, header, gates, lastInNode, chain));
        payload.put("risks", risks);
        payload.put("nodes", nodes);
        payload.put("chain", chain);
        payload.put("auditLogs", auditLogs);
        payload.put("precheck", precheck.precheck());
        return new DetailPayload(payload, List.copyOf(pendingRows), vacant, returnedCount,
                gates, precheck, nodes.size());
    }

    /**
     * 按需入队开关投影：{@code buildPrecheckDetail} 仅在 {@code task.docLedger()} 为 true 时
     * 才触发 ON_DEMAND 入队，故只读轮询场景传入 docLedger=false 的副本即可关闭副作用；
     * 本方法其余字段原样保留，体检单内容不受影响。
     */
    private static ReviewSupport.ReviewTaskRef readOnlyTask(ReviewSupport.ReviewTaskRef task,
                                                            boolean triggerOnDemand) {
        if (triggerOnDemand) {
            return task;
        }
        return new ReviewSupport.ReviewTaskRef(task.taskId(), task.instanceId(), task.ledgerId(),
                task.nodeType(), task.title(), task.category(), task.categoryLabel(),
                task.approveStatus(), task.partialFlag(), task.priority(), task.initiatorName(),
                task.createTime(), task.endTime(), task.opinion(), task.nodeName(),
                task.todo(), false, task.ledgerHeader());
    }

    /**
     * 已办任务轻量只读复盘（不触发预审、不发射 UI_BLOCK、不占右侧审批工作台）：
     * 汇聚任务办结信息、台账归档条目（如有）与完整审批轨迹，供对话内直接呈现。
     */
    private String buildDoneReviewSummary(ReviewSupport.ReviewTaskRef task, Long uid,
                                          String conversationId, String token, Long tenant) {
        StringBuilder sb = new StringBuilder();
        String flowLabel = task.isSpecial() ? "特殊流程" : "常规流程";
        String approveLabel = doneApproveLabel(task);
        sb.append("### 已办任务复盘：").append(task.title()).append('\n');
        sb.append("- **流程类型**：").append(flowLabel);
        if (!task.nodeName().isBlank()) {
            sb.append("｜**办理节点**：").append(task.nodeName());
        }
        sb.append('\n');
        sb.append("- **提交人**：").append(firstNonBlank(task.initiatorName(), "—"))
                .append("｜**发起时间**：").append(firstNonBlank(normalizeTime(task.createTime()), "—")).append('\n');
        sb.append("- **本人审批结论**：").append(approveLabel)
                .append("｜**办结时间**：").append(firstNonBlank(normalizeTime(task.endTime()), "—")).append('\n');
        if (!task.opinion().isBlank()) {
            sb.append("- **本人审批意见**：").append(task.opinion().trim()).append('\n');
        }

        if (!task.docLedger()) {
            sb.append("- **任务类别**：").append(firstNonBlank(task.categoryLabel(), "非台账审核任务")).append('\n');
            audit(uid, conversationId, task, "done-plain-readonly");
            sb.append("\n[系统提示：此为非台账已办任务的只读复盘，未弹出右侧工作台卡片，请直接清晰呈现上述办结结论与意见，严禁暴露 taskId。]");
            return sb.toString();
        }

        JsonNode header = task.ledgerHeader();
        String docNumber = header.path("docNumber").asText("");
        String projectName = header.path("projectName").asText("");
        String stage = header.path("stageName").asText("");
        String phase = header.path("phaseName").asText("");
        String stageDisplay = stage.isBlank() ? phase : (phase.isBlank() ? stage : stage + " / " + phase);
        String ledgerStatus = DocLabels.ledgerStatus(ReviewSupport.intOrNull(header.path("status")));

        if (!docNumber.isBlank()) {
            sb.append("- **台账批次**：").append(docNumber).append("（当前台账状态：").append(ledgerStatus).append("）\n");
        } else {
            sb.append("- **当前台账状态**：").append(ledgerStatus).append('\n');
        }
        if (!projectName.isBlank() || !stageDisplay.isBlank()) {
            sb.append("- **项目 / 阶段**：").append(firstNonBlank(projectName, "—"));
            if (!stageDisplay.isBlank()) {
                sb.append(" / ").append(stageDisplay);
            }
            sb.append('\n');
        }

        // 读取台账归档条目（只读，不调 pm-opinion/list 也不触发预审）
        appendDoneLedgerEntries(sb, header);

        // 审批轨迹与审批链
        List<Map<String, Object>> auditLogs = loadAuditLogs(task.ledgerId(), token, tenant);
        sb.append("\n### 审批轨迹\n");
        if (auditLogs.isEmpty()) {
            sb.append("暂无审批轨迹记录。\n");
        } else {
            sb.append("| 时间 | 节点 | 处理人 | 结论 | 意见 |\n");
            sb.append("|---|---|---|---|---|\n");
            for (Map<String, Object> logItem : auditLogs) {
                sb.append("| ").append(escapeMdCell(String.valueOf(logItem.getOrDefault("time", ""))))
                        .append(" | ").append(escapeMdCell(String.valueOf(logItem.getOrDefault("node", ""))))
                        .append(" | ").append(escapeMdCell(String.valueOf(logItem.getOrDefault("assignee", ""))))
                        .append(" | ").append(escapeMdCell(String.valueOf(logItem.getOrDefault("status", ""))))
                        .append(" | ").append(escapeMdCell(String.valueOf(logItem.getOrDefault("opinion", ""))))
                        .append(" |\n");
            }
        }

        List<Map<String, Object>> chain = loadChain(task.taskId(), token, tenant);
        if (!chain.isEmpty()) {
            sb.append("\n### 审批链\n");
            for (Map<String, Object> node : chain) {
                sb.append("- ").append(firstNonBlank(String.valueOf(node.getOrDefault("nodeName", "")), "未命名节点"))
                        .append("（审批人：").append(firstNonBlank(String.valueOf(node.getOrDefault("assigneeNames", "")), "—"))
                        .append("，状态：").append(firstNonBlank(String.valueOf(node.getOrDefault("status", "")), "未知"))
                        .append("）\n");
            }
        }

        audit(uid, conversationId, task, "done-doc-readonly");
        sb.append("\n[系统提示：此为已办任务的轻量只读复盘，未触发预审且未打开右侧工作台卡片。请直接在正文中清晰呈现上述办结结论、资料条目情况与审批轨迹，严禁暴露 taskId/ledgerId 等内部编码。]");
        return sb.toString();
    }

    private static void appendDoneLedgerEntries(StringBuilder sb, JsonNode header) {
        List<String[]> rows = new ArrayList<>();
        List<String> bizTableCodes = new ArrayList<>();
        for (JsonNode group : header.path("nodeGroups")) {
            String nodeName = displayNodeName(group.path("nodeName").asText(""));
            for (JsonNode entry : group.path("fileEntries")) {
                Integer na = ReviewSupport.intOrNull(entry.path("notApplicable"));
                Integer auditSt = ReviewSupport.intOrNull(entry.path("auditStatus"));
                String pmOp = firstNonBlank(entry.path("pmOpinion").asText(""), entry.path("lastPmOpinion").asText(""));
                rows.add(new String[]{
                        nodeName,
                        entry.path("category").asText(""),
                        entry.path("fileName").asText(""),
                        na == null ? "待上传" : DocLabels.notApplicable(na),
                        DocLabels.auditStatus(auditSt),
                        pmOp
                });
            }
            for (JsonNode bt : group.path("bizTables")) {
                String code = bt.path("code").asText("");
                if (!code.isBlank()) {
                    bizTableCodes.add(nodeName + "（" + code + "）");
                }
            }
        }
        sb.append("\n### 申报资料条目\n");
        if (!rows.isEmpty()) {
            sb.append("| 序号 | 节点 | 类别 | 文件 | 取得状态 | 审核状态 | PM意见 |\n");
            sb.append("|---|---|---|---|---|---|---|\n");
            for (int i = 0; i < rows.size(); i++) {
                String[] r = rows.get(i);
                sb.append("| ").append(i + 1)
                        .append(" | ").append(escapeMdCell(r[0]))
                        .append(" | ").append(escapeMdCell(r[1]))
                        .append(" | ").append(escapeMdCell(r[2]))
                        .append(" | ").append(escapeMdCell(r[3]))
                        .append(" | ").append(escapeMdCell(r[4]))
                        .append(" | ").append(escapeMdCell(r[5]))
                        .append(" |\n");
            }
        } else if (!bizTableCodes.isEmpty()) {
            sb.append("无独立文件条目，包含业务表单台账：").append(String.join("、", bizTableCodes)).append("。\n");
        } else {
            sb.append("本台账无文件条目记录（提交时未包含文件条目）。\n");
        }
    }

    private static String doneApproveLabel(ReviewSupport.ReviewTaskRef task) {
        String label = DocLabels.todoApproveStatus(task.approveStatus());
        if (!label.isEmpty()) {
            return label;
        }
        return task.partialFlag() ? "部分通过" : "已办结";
    }

    private static String normalizeTime(String raw) {
        if (raw == null || raw.isBlank()) {
            return "";
        }
        String s = raw.trim().replace('T', ' ');
        return s.length() > 19 ? s.substring(0, 19) : s;
    }

    private static String escapeMdCell(String raw) {
        if (raw == null || raw.isBlank()) {
            return "—";
        }
        return raw.trim().replace("\r\n", " ").replace('\n', ' ').replace('\r', ' ').replace("|", "｜");
    }

    /** 非资料台账类任务：给通用信息 + 轨迹（不渲染文件节点区） */
    private String buildPlainTaskSummary(ReviewSupport.ReviewTaskRef task, Long uid,
                                         String conversationId, String token, Long tenant) {
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("version", 1);
        payload.put("taskId", task.taskId());
        payload.put("ledgerId", task.ledgerId());
        payload.put("docLedger", false);
        Map<String, Object> basic = new LinkedHashMap<>();
        basic.put("title", task.title());
        basic.put("docNumber", "");
        basic.put("projectName", "");
        basic.put("projectCode", "");
        basic.put("stageName", "");
        basic.put("deptName", "");
        basic.put("ledgerStatusLabel", task.todo() ? "审批中" : DocLabels.todoApproveStatus(task.approveStatus()));
        basic.put("initiatorName", task.initiatorName());
        basic.put("createTime", task.createTime());
        basic.put("flowType", "normal");
        basic.put("pmOpinion", false);
        basic.put("isLastInNode", true);
        basic.put("canFinish", false);
        payload.put("basicInfo", basic);
        payload.put("risks", List.of("非资料台账类任务：无文件条目，仅支持总体审核意见（通过/驳回）"));
        payload.put("nodes", List.of());
        payload.put("chain", List.of());
        payload.put("auditLogs", List.of());
        ToolExecutionContext.emitUiBlock("REVIEW_DETAIL", payload);
        audit(uid, conversationId, task, "plain");
        return "已展示「" + task.title() + "」详情卡。该任务是非资料台账类（无文件条目），"
                + "只支持总体意见（通过/驳回）；确认后可直接说「通过」或「驳回并说明原因」。";
    }

    private record PendingMeta(int rowNo, JsonNode row) {
    }

    /**
     * 台账头基础信息（卡片第一段）。
     *
     * <p>块 3：{@code stageName} 三级兜底（stage+phase 拼接 → header.nodeName → task.categoryLabel → 空串，
     * 空串由前端隐藏分隔符，禁止出现孤立「· —」）；新增 {@code currentNodeName}（审批链上首个未完成节点）。</p>
     */
    private Map<String, Object> buildBasicInfo(ReviewSupport.ReviewTaskRef task, JsonNode header,
                                               ReviewSupport.RoleGates gates, boolean lastInNode,
                                               List<Map<String, Object>> chain) {
        String stage = header.path("stageName").asText("");
        String phase = header.path("phaseName").asText("");
        String stageName = stage.isBlank() ? phase : (phase.isBlank() ? stage : stage + " / " + phase);
        if (stageName.isBlank()) {
            stageName = header.path("nodeName").asText("");
        }
        if (stageName.isBlank()) {
            stageName = nullToEmpty(task.categoryLabel());
        }
        Map<String, Object> basic = new LinkedHashMap<>();
        basic.put("title", task.title());
        basic.put("docNumber", header.path("docNumber").asText(""));
        basic.put("projectName", header.path("projectName").asText(""));
        basic.put("projectCode", header.path("projectCode").asText(""));
        basic.put("stageName", stageName);
        basic.put("deptName", header.path("deptName").asText(""));
        basic.put("ledgerStatusLabel", DocLabels.ledgerStatus(ReviewSupport.intOrNull(header.path("status"))));
        basic.put("initiatorName", task.initiatorName());
        basic.put("createTime", task.createTime());
        basic.put("flowType", task.isSpecial() ? "special" : "normal");
        basic.put("pmOpinion", gates.pmOpinion());
        basic.put("isLastInNode", lastInNode);
        basic.put("canFinish", gates.canFinish());
        basic.put("partialFlag", task.partialFlag());
        basic.put("currentNodeName", currentNodeName(chain, gates));
        return basic;
    }

    /**
     * 当前节点名：审批链上第一个未完成节点（跳过已通过/已驳回/已取消）；
     * 链缺失时按我的角色兜底（PM 审核 / 部门·领导审核）。
     */
    private static String currentNodeName(List<Map<String, Object>> chain, ReviewSupport.RoleGates gates) {
        if (chain != null) {
            for (Map<String, Object> node : chain) {
                String name = String.valueOf(node.getOrDefault("nodeName", ""));
                String status = String.valueOf(node.getOrDefault("status", ""));
                if (!name.isBlank() && !"已通过".equals(status)
                        && !"已驳回".equals(status) && !"已取消".equals(status)) {
                    return name;
                }
            }
        }
        return gates != null && gates.pmOpinion() ? "PM审核" : "部门/领导审核";
    }

    /** 节点手风琴：以台账完整文件填报为骨架，合并待审行的 PM 意见/退回标记；异常节点默认展开 */
    private List<Map<String, Object>> buildNodes(JsonNode header,
                                                 Map<String, PendingMeta> pendingByEntry,
                                                 List<JsonNode> pendingRows) {
        List<Map<String, Object>> nodes = new ArrayList<>();
        java.util.Set<String> matchedEntries = new java.util.LinkedHashSet<>();
        int[] displayNo = {0};

        for (JsonNode group : header.path("nodeGroups")) {
            String nodeId = group.path("nodeId").asText("");
            String nodeName = group.path("nodeName").asText("");
            List<Map<String, Object>> items = new ArrayList<>();
            for (JsonNode entry : group.path("fileEntries")) {
                displayNo[0]++;
                String key = entryKey(entry);
                PendingMeta pm = pendingByEntry.get(key);
                if (pm != null) {
                    matchedEntries.add(key);
                }
                items.add(buildItem(entry, pm, displayNo[0]));
            }
            if (!items.isEmpty()) {
                nodes.add(node(nodeId, displayNodeName(nodeName), items));
            }
        }

        // 台账头无 nodeGroups（或待审行未命中）时兜底：把 pending 行归入“其他待审条目”
        List<Map<String, Object>> leftovers = new ArrayList<>();
        int fallbackNo = displayNo[0];
        for (JsonNode row : pendingRows) {
            String key = entryKey(row);
            if (matchedEntries.contains(key)) {
                continue;
            }
            fallbackNo++;
            leftovers.add(buildItem(row, pendingByEntry.get(key), fallbackNo));
        }
        if (!leftovers.isEmpty()) {
            nodes.add(node("", "其他待审条目", leftovers));
        }
        return nodes;
    }

    private static String displayNodeName(String name) {
        return (name == null || name.isBlank() || "未知节点".equals(name.trim())) ? "文件填报" : name;
    }

    private Map<String, Object> node(String nodeId, String nodeName, List<Map<String, Object>> items) {
        Map<String, Object> n = new LinkedHashMap<>();
        n.put("nodeId", nodeId);
        n.put("nodeName", nodeName);
        boolean abnormal = items.stream().anyMatch(it ->
                "空缺".equals(it.get("statusLabel")) || Boolean.TRUE.equals(it.get("returned")));
        n.put("defaultOpen", abnormal);
        n.put("items", items);
        return n;
    }

    private Map<String, Object> buildItem(JsonNode row, PendingMeta pm, int displayNo) {
        JsonNode pmRow = pm == null ? null : pm.row();
        // 待审行（pm-opinion）的类别/摘要/文件为最新事实，台账头 entries 兜底
        JsonNode src = pmRow != null ? pmRow : row;
        Integer na = ReviewSupport.intOrNull(src.path("notApplicable"));
        if (na == null) {
            na = ReviewSupport.intOrNull(row.path("notApplicable"));
        }
        boolean returned = (pmRow != null && pmRow.path("auditStatus").asInt(0) == 2)
                || row.path("returned").asBoolean(false);
        Map<String, Object> it = new LinkedHashMap<>();
        it.put("rowNo", pm == null ? displayNo : pm.rowNo());
        it.put("pending", pm != null);
        it.put("entryId", entryKey(row));
        it.put("category", textOr(src, row, "category"));
        it.put("categoryCode", firstNonBlank(firstText(src, "categoryCode"), firstText(row, "categoryCode")));
        it.put("notApplicable", na == null ? -1 : na);
        it.put("statusLabel", na == null ? "待上传" : DocLabels.notApplicable(na));
        it.put("isConfidential", isConfidentialRow(src) || isConfidentialRow(row));
        it.put("fileName", textOr(src, row, "fileName"));
        it.put("fileUrl", textOr(src, row, "fileUrl"));
        it.put("extraAttachmentName", firstNonBlank(
                firstText(src, "extraAttachmentName", "attachmentName"),
                firstText(row, "extraAttachmentName", "attachmentName")));
        it.put("extraAttachmentUrl", firstNonBlank(
                firstText(src, "extraAttachmentUrl", "attachmentUrl"),
                firstText(row, "extraAttachmentUrl", "attachmentUrl")));
        it.put("summary", textOr(src, row, "summary"));
        it.put("provider", textOr(src, row, "provider"));
        it.put("providerTime", textOr(src, row, "providerTime"));
        it.put("remark", firstNonBlank(
                firstText(src, "remark", "description"), firstText(row, "remark", "description")));
        String pmOpinion = pmRow == null ? "" : pmRow.path("pmOpinion").asText("");
        it.put("pmOpinion", pmOpinion);
        it.put("lastPmOpinion", firstNonBlank(pmOpinion,
                firstNonBlank(firstText(src, "lastPmOpinion", "pmOpinion"),
                        firstText(row, "lastPmOpinion", "pmOpinion"))));
        it.put("returned", returned);
        return it;
    }

    private static boolean isConfidentialRow(JsonNode node) {
        if (node == null) {
            return false;
        }
        JsonNode v = node.path("isConfidential");
        return v.isBoolean() ? v.asBoolean(false) : v.asInt(0) == 1;
    }

    /**
     * 最原始条目字段快照（块 3）：台账 {@code nodeGroups} 归档行打底，{@code pm-opinion/list} 待审行
     * 逐字段覆盖（非空优先）；两者皆无的字段留空串，交由前端按空值隐藏。
     */
    private Map<String, ReviewPrecheckViewAssembler.RawEntry> buildRawEntries(JsonNode header,
                                                                             List<JsonNode> pendingRows) {
        Map<String, JsonNode> archivedByKey = new LinkedHashMap<>();
        Map<String, String> groupNameByKey = new LinkedHashMap<>();
        for (JsonNode group : header.path("nodeGroups")) {
            String groupName = displayNodeName(group.path("nodeName").asText(""));
            for (JsonNode entry : group.path("fileEntries")) {
                String key = entryKey(entry);
                if (!key.isBlank() && !archivedByKey.containsKey(key)) {
                    archivedByKey.put(key, entry);
                    groupNameByKey.put(key, groupName);
                }
            }
        }
        Map<String, JsonNode> pendingByKey = new LinkedHashMap<>();
        for (JsonNode row : pendingRows) {
            String key = entryKey(row);
            if (!key.isBlank()) {
                pendingByKey.putIfAbsent(key, row);
            }
        }
        Set<String> keys = new LinkedHashSet<>(archivedByKey.keySet());
        keys.addAll(pendingByKey.keySet());

        Map<String, ReviewPrecheckViewAssembler.RawEntry> out = new LinkedHashMap<>();
        for (String key : keys) {
            JsonNode pending = pendingByKey.get(key);
            JsonNode archived = archivedByKey.get(key);
            String groupName = prefer(pending, archived, "groupName", "nodeName");
            if (groupName.isBlank()) {
                groupName = nullToEmpty(groupNameByKey.get(key));
            }
            if (groupName.isBlank()) {
                groupName = "文件填报";
            }
            out.put(key, new ReviewPrecheckViewAssembler.RawEntry(
                    groupName,
                    prefer(pending, archived, "categoryCode"),
                    prefer(pending, archived, "fileName"),
                    prefer(pending, archived, "fileUrl"),
                    prefer(pending, archived, "extraAttachmentName", "attachmentName"),
                    prefer(pending, archived, "extraAttachmentUrl", "attachmentUrl"),
                    prefer(pending, archived, "summary"),
                    prefer(pending, archived, "provider"),
                    prefer(pending, archived, "providerTime"),
                    prefer(pending, archived, "remark", "description"),
                    prefer(pending, archived, "pmOpinion", "lastPmOpinion")));
        }
        return out;
    }

    /** 多字段按序取第一个非空值（primary 全空才看 fallback），全部缺失返回空串 */
    private static String prefer(JsonNode primary, JsonNode fallback, String... fields) {
        for (JsonNode node : new JsonNode[]{primary, fallback}) {
            if (node == null) {
                continue;
            }
            for (String field : fields) {
                String v = node.path(field).asText("");
                if (!v.isBlank()) {
                    return v.trim();
                }
            }
        }
        return "";
    }

    private static String nullToEmpty(String v) {
        return v == null ? "" : v;
    }

    private static String textOr(JsonNode primary, JsonNode fallback, String field) {
        String v = primary.path(field).asText("");
        return v.isBlank() ? fallback.path(field).asText("") : v;
    }

    private static String firstNonBlank(String a, String b) {
        return a != null && !a.isBlank() ? a : (b == null ? "" : b);
    }

    /**
     * 审批轨迹（块 3）：发起人节点文案归一（发起提交/补正重提，杜绝「发起人：通过」）、
     * 排序（已完成按时间升序，待审核恒排末尾，杜绝时间倒挂）、每条形如 {@code statusType}
     * （done/returned/current）供前端时间轴圆点着色。
     */
    private List<Map<String, Object>> loadAuditLogs(String ledgerId, String token, Long tenant) {
        List<Map<String, Object>> logs = new ArrayList<>();
        RestActionClient.ActionResult r = restActionClient.get(
                "/doc/ledger-process/audit-logs", Map.of("ledgerId", ledgerId), token, tenant);
        if (!r.success() || !r.data().isArray()) {
            return logs;
        }
        List<JsonNode> rows = new ArrayList<>();
        r.data().forEach(rows::add);

        List<Map<String, Object>> done = new ArrayList<>();
        List<Map<String, Object>> pending = new ArrayList<>();
        for (int i = 0; i < rows.size(); i++) {
            JsonNode log = rows.get(i);
            Integer approveStatus = ReviewSupport.intOrNull(log.path("approveStatus"));
            String label = isSubmitterNode(log) && approveStatus != null && approveStatus == 1
                    ? (hasPriorReturn(rows, i) ? "补正重提" : "发起提交")
                    : auditLogStatus(approveStatus);
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("time", logTime(log));
            item.put("node", log.path("nodeName").asText(""));
            item.put("assignee", log.path("assigneeName").asText(""));
            // status 保留旧字段名（历史前端渲染），actionLabel 为块 3 显式契约字段，两者同值
            item.put("status", label);
            item.put("actionLabel", label);
            item.put("opinion", log.path("opinion").asText(""));
            item.put("statusType", auditStatusType(label));
            if ("待审核".equals(label)) {
                pending.add(item);
            } else {
                done.add(item);
            }
        }
        // 排序键归一 'T' → 空格：防主平台混用 yyyy-MM-ddTHH:mm:ss 与 yyyy-MM-dd HH:mm:ss 时同日跨格式错序
        done.sort(Comparator.comparing(m -> String.valueOf(m.get("time")).replace('T', ' ')));
        logs.addAll(done);
        logs.addAll(pending); // 待审核恒排末尾（不参与时间排序）
        return logs;
    }

    /** 发起人节点识别：nodeName 含「发起」或 nodeType=submitter */
    private static boolean isSubmitterNode(JsonNode log) {
        return log.path("nodeName").asText("").contains("发起")
                || "submitter".equalsIgnoreCase(log.path("nodeType").asText(""));
    }

    /**
     * 该条发起人记录之前是否已有驳回/部分通过（补正重提判定）：
     * 双方时间可解析时按时间先后，时间缺失回退接口入参顺序。
     */
    private static boolean hasPriorReturn(List<JsonNode> rows, int index) {
        String current = logTime(rows.get(index));
        for (int j = 0; j < rows.size(); j++) {
            if (j == index) {
                continue;
            }
            Integer status = ReviewSupport.intOrNull(rows.get(j).path("approveStatus"));
            if (status == null || (status != 2 && status != 4)) {
                continue;
            }
            String other = logTime(rows.get(j));
            boolean prior = current.isBlank() || other.isBlank()
                    ? j < index
                    : other.replace('T', ' ').compareTo(current.replace('T', ' ')) <= 0;
            if (prior) {
                return true;
            }
        }
        return false;
    }

    private static String logTime(JsonNode log) {
        return log.path("endTime").asText(log.path("createTime").asText(""));
    }

    /** 轨迹状态色：待审核→current；驳回/部分通过→returned；其余完成→done */
    private static String auditStatusType(String label) {
        if ("待审核".equals(label)) {
            return "current";
        }
        if ("驳回".equals(label) || "部分通过".equals(label) || "退回".equals(label)) {
            return "returned";
        }
        return "done";
    }

    private List<Map<String, Object>> loadChain(String taskId, String token, Long tenant) {
        List<Map<String, Object>> chain = new ArrayList<>();
        RestActionClient.ActionResult r = restActionClient.get(
                "/task-center/task/approve-chain", Map.of("taskId", taskId), token, tenant);
        if (!r.success() || !r.data().isArray()) {
            return chain;
        }
        for (JsonNode n : r.data()) {
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("nodeName", n.path("nodeName").asText(""));
            item.put("assigneeNames", n.path("assigneeNames").asText(""));
            item.put("status", ReviewSupport.chainNodeStatus(n.path("status").asText("")));
            chain.add(item);
        }
        return chain;
    }

    private List<String> buildRisks(ReviewSupport.ReviewTaskRef task, ReviewSupport.RoleGates gates,
                                    boolean lastInNode, String strategy, int vacant, int returnedCount,
                                    List<Map<String, Object>> auditLogs) {
        List<String> risks = new ArrayList<>();
        if (vacant > 0) {
            risks.add("存在 " + vacant + " 项空缺，PM 审核须逐条说明原因");
        }
        if (returnedCount > 0) {
            risks.add("存在 " + returnedCount + " 项上次退回条目，请核对补正情况");
        }
        if (task.partialFlag()) {
            risks.add("本任务为部分通过后重提，重点核对上次退回条目是否已补正");
        }
        if (task.isSpecial() && !lastInNode) {
            risks.add("本节点还有其他审核人未审（" + strategy + "）：通过后需等待他们全部通过");
        }
        for (Map<String, Object> log : auditLogs) {
            String st = String.valueOf(log.get("status"));
            if ("驳回".equals(st) || "部分通过".equals(st)) {
                String opinion = String.valueOf(log.get("opinion"));
                risks.add("上次审核结论为「" + st + "」（" + log.get("assignee") + "）："
                        + (opinion.isBlank() ? "详见审批轨迹" : opinion));
                break;
            }
        }
        return risks;
    }

    /** 载荷数值安全读取（缺失/非数值按 0，防 NPE） */
    private static int intValue(Object v) {
        return v instanceof Number n ? n.intValue() : 0;
    }

    private static int countReturned(List<JsonNode> rows) {
        int count = 0;
        for (JsonNode row : rows) {
            if (row.path("auditStatus").asInt(0) == 2 || row.path("returned").asBoolean(false)) {
                count++;
            }
        }
        return count;
    }

    /** 行唯一键：entryId 优先，其次 id；缺失时退回 类别+文件名 组合 */
    private static String entryKey(JsonNode row) {
        String entryId = row.path("entryId").asText("");
        if (!entryId.isBlank()) {
            return entryId;
        }
        String id = row.path("id").asText("");
        if (!id.isBlank()) {
            return id;
        }
        return row.path("category").asText("") + "|" + row.path("fileName").asText("");
    }

    private static String firstText(JsonNode node, String... fields) {
        for (String f : fields) {
            String v = node.path(f).asText("");
            if (!v.isBlank()) {
                return v;
            }
        }
        return "";
    }

    private static String auditLogStatus(Integer v) {
        if (v == null) {
            return "待审核";
        }
        return switch (v) {
            case 1 -> "通过";
            case 2 -> "驳回";
            case 4 -> "部分通过";
            default -> "待审核";
        };
    }

    private void audit(Long uid, String conversationId, ReviewSupport.ReviewTaskRef task, String kind) {
        auditLogger.log(ActionAuditLogger.entry()
                .conversationId(conversationId).userId(uid)
                .tool("getReviewDetail").action("get-review-detail")
                .businessObject((task.docLedger() ? task.ledgerHeader().path("docNumber").asText("") : "plain-task")
                        + "/task:" + task.taskId())
                .success(true)
                .detail("kind=" + kind + ", special=" + task.isSpecial())
                .build());
    }
}
