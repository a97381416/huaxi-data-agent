package com.llmetor.dataagent.dataagent.action.review;

import com.fasterxml.jackson.databind.JsonNode;
import com.llmetor.dataagent.auth.HuaxiAuthContext;
import com.llmetor.dataagent.dataagent.action.ActionAuditLogger;
import com.llmetor.dataagent.dataagent.action.RestActionClient;
import com.llmetor.dataagent.dataagent.action.fill.FillContextSupport;
import com.llmetor.dataagent.dataagent.action.task.DocLabels;
import com.llmetor.dataagent.dataagent.hitl.DecisionAwaitRegistry;
import com.llmetor.dataagent.dataagent.hitl.DecisionModels.*;
import com.llmetor.dataagent.dataagent.hitl.DecisionService;
import com.llmetor.dataagent.dataagent.hitl.HitlToolHelper;
import com.llmetor.miniagentx.agent.ToolExecutionContext;
import com.llmetor.miniagentx.interrupt.HitlParkException;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.ai.tool.annotation.Tool;
import org.springframework.ai.tool.annotation.ToolParam;
import org.springframework.stereotype.Component;
import org.springframework.util.StringUtils;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static com.llmetor.dataagent.dataagent.hitl.DecisionModels.*;

/**
 * 审核工作台卡片工具（{@code open_review_workbench}，{@code REVIEW_WORKBENCH}）。
 *
 * <p>对齐填报专员 FillFormCard 范式：「上审下决」同屏闭环——卡片上半区展示任务头
 * （批次/提交人/流程类型/我的角色/会签位置）+ 待审条目表（含附件预览链接、上次 PM 意见）
 * + 审批轨迹；下半区直接完成审核操作：通过 / 部分通过（PM 逐条判定）/ 驳回（目标三选一）、
 * 意见填写、特殊流程选下级审批人。提交后由审核专员子 Agent 按结果 JSON 直连审核写工具，
 * 仅保留最终 L3 红色授权卡一次签字（多卡串联 2~4 张 → 2 张）。
 *
 * <p>卡片打开期间支持对话协同：{@code prefill_review_workbench} 推送 AI 润色意见 /
 * 调整判定（见 {@link PrefillReviewWorkbenchTool}），不作废当前卡片。
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class OpenReviewWorkbenchTool {

    public static final String TOOL_NAME = "open_review_workbench";
    /** 审批轨迹 / 推荐审批人透出上限（防 payload 膨胀） */
    private static final int AUDIT_LOG_CAP = 10;
    private static final int RECOMMEND_CAP = 8;
    private static final int DEPT_CAP = 30;

    private final RestActionClient restActionClient;
    private final ReviewSupport support;
    private final ActionAuditLogger auditLogger;
    private final DecisionService decisionService;
    private final FillContextSupport fillSupport;

    @Tool(name = TOOL_NAME,
            description = "打开传统人工审核工作台卡片（兜底人工审核入口，仅在用户已明确指定唯一 taskId——如点击『开始审核该任务』——时调用；未锁定唯一任务严禁猜测调用）：" +
                    "同屏展示待审条目全景（附件可点击预览/下载原件、上次PM意见、审批轨迹）" +
                    "并由用户在同一张卡上完成审核操作——通过 / 部分通过（PM 逐条判定）/ 驳回（选退回目标）+ 意见 + 特殊流程下级审批人。" +
                    "用户提交后返回结构化操作结果，直接按结果调用 approveTask / partialApproveLedger / rejectTask（系统再弹一次 L3 授权卡终签），" +
                    "严禁再用 ask_user_question 重复询问审核结论或意见。仅支持资料台账（doc）审核任务。")
    public String openReviewWorkbench(
            @ToolParam(description = "审核任务ID（来自 listReviewTasks，字符串原样传入）", required = true)
            String taskId,
            @ToolParam(description = "用户身份标识，由框架自动注入真实值", required = false) String userId,
            @ToolParam(description = "访问令牌，由框架自动注入真实值", required = false) String token,
            @ToolParam(description = "租户标识，由框架自动注入真实值", required = false) String tenantId,
            @ToolParam(description = "会话标识，由框架自动注入真实值", required = false) String conversationId) {

        Long uid = ReviewSupport.parseUserId(userId);
        if (uid == null) {
            uid = HuaxiAuthContext.getCurrentUserIdOrNull();
        }
        if (uid == null) {
            return "❌ 未获取到当前用户身份，请让用户重新登录后再试。";
        }
        Long tenant = ReviewSupport.parseLong(tenantId);

        // 慢路径恢复重放短路：复用已存在的工作台决策单
        String resumeDecId = ToolExecutionContext.currentResumeDecisionId();
        DecisionEntity existingResume = StringUtils.hasText(resumeDecId)
                ? decisionService.findById(resumeDecId) : null;
        if (existingResume != null && existingResume.ownerUserId() == uid
                && TYPE_REVIEW_WORKBENCH.equals(existingResume.type())) {
            return handleResumedEntity(existingResume);
        }

        try {
            ReviewSupport.ReviewTaskRef task = support.findMyReviewTask(taskId, uid, token, tenant);
            if (task == null) {
                return "❌ 未在您的待办/已办中找到该任务（任务 ID 无效、已办结或不属于您）。请先用 listReviewTasks 确认任务 ID。";
            }
            if ("submitter".equals(task.nodeType())) {
                return "ℹ️ 任务 `" + task.taskId() + "` 是**重新填写任务**（您自己申报的台账被驳回/部分通过待重提），"
                        + "不属于审核操作。请切换到申报技能（declarant-workflow）处理。";
            }
            support.requireApprovalTodoTask(task);
            if (!task.docLedger()) {
                return "❌ 该任务为非资料台账类（无文件条目），暂不支持审核工作台。请用 getReviewDetail 查看详情后，"
                        + "按常规流程（approveTask/rejectTask）办理。";
            }
            support.requireLedgerInReview(task);

            decisionService.supersedePendingReviewWorkbench(conversationId, uid);
            return runWorkbenchCard(task, uid, token, tenant, conversationId);
        } catch (ReviewSupport.TaskFlowException e) {
            return e.getMessage();
        }
    }

    private String runWorkbenchCard(ReviewSupport.ReviewTaskRef task, long uid,
                                    String token, Long tenant, String conversationId) {
        Map<String, Object> payload = buildPayload(task, token, tenant);
        JsonNode header = task.ledgerHeader();
        String docNumber = header.path("docNumber").asText("");
        String summary = task.title() + (docNumber.isBlank() ? "" : "（" + docNumber + "）") + "（请在工作台完成审核）";
        String hash = decisionService.payloadHash(payload);

        CreateResult created = decisionService.createOrAutoApprove(new CreateDecisionRequest(
                conversationId, conversationId, null, null, uid,
                TYPE_REVIEW_WORKBENCH, TOOL_NAME, null, null, false,
                "审核工作台", summary,
                List.of(HitlToolHelper.kp("任务", task.title()),
                        HitlToolHelper.kp("台账批次", docNumber),
                        HitlToolHelper.kp("流程类型", task.isSpecial() ? "特殊流程" : "常规流程")),
                summary, payload, hash, null));

        DecisionEntity entity = created.entity();
        if (!STATUS_PENDING.equals(entity.status())) {
            return handleResumedEntity(entity);
        }

        String decId = entity.decisionId();
        audit(uid, conversationId, task, decId, "open");
        DecisionAwaitRegistry.AwaitResult res = decisionService.awaitDecision(decId, true);
        return switch (res.state()) {
            case ANSWERED -> {
                DecisionEntity updated = decisionService.findById(decId);
                decisionService.emitResolved(updated != null ? updated : entity);
                audit(uid, conversationId, task, decId, "submit");
                yield formatAnswered(updated != null ? updated : entity);
            }
            case ABORTED -> {
                DecisionEntity updated = decisionService.findById(decId);
                decisionService.emitResolved(updated != null ? updated : entity);
                audit(uid, conversationId, task, decId, "cancel");
                yield "⏹️ 用户取消了本次审核工作台操作。请简短友好收口，不要执行任何审核写操作。";
            }
            case PARKED -> throw new HitlParkException(decId, "等待用户在审核工作台完成操作超时，已转入后台挂起");
            case EXPIRED, SUPERSEDED -> {
                DecisionEntity updated = decisionService.findById(decId);
                decisionService.emitWithdrawn(updated != null ? updated : entity);
                yield "⏹️ 该审核工作台已过期或被新对话取代。";
            }
            default -> "⏹️ 审核工作台状态已变更。";
        };
    }

    /** 聚合工作台 payload：任务头 + 待审行集（含附件链接）+ 轨迹 + 审批链 + 推荐审批人 + 风险速览 */
    private Map<String, Object> buildPayload(ReviewSupport.ReviewTaskRef task, String token, Long tenant) {
        JsonNode header = task.ledgerHeader();
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("taskId", task.taskId());
        payload.put("ledgerId", task.ledgerId());
        payload.put("taskTitle", task.title());
        payload.put("categoryLabel", task.categoryLabel());
        payload.put("docNumber", header.path("docNumber").asText(""));
        payload.put("initiatorName", task.initiatorName());
        payload.put("createTime", task.createTime());
        payload.put("projectName", header.path("projectName").asText(""));
        String stage = header.path("stageName").asText("");
        payload.put("stageName", stage.isBlank() ? header.path("phaseName").asText("")
                : stage + " / " + header.path("phaseName").asText(""));
        payload.put("flowType", task.isSpecial() ? "special" : "normal");
        payload.put("flowLabel", task.isSpecial() ? "特殊流程（通过后需安排下级协同审核）" : "常规流程（通过即办结定稿）");
        payload.put("partialFlag", task.partialFlag());

        // 角色门控（服务端算好结论，卡片照述）
        ReviewSupport.RoleGates gates = support.loadRoleGates(token, tenant);
        payload.put("pmOpinion", gates.pmOpinion());
        payload.put("canFinish", gates.canFinish());

        // entryId → nodeName（按节点分组展示/逐条判定抽屉分组用）
        Map<String, String> entryNodeNames = new LinkedHashMap<>();
        for (JsonNode group : header.path("nodeGroups")) {
            String nodeName = group.path("nodeName").asText("");
            for (JsonNode entry : group.path("fileEntries")) {
                String entryId = entry.path("entryId").asText(entry.path("id").asText(""));
                if (!entryId.isBlank() && !nodeName.isBlank()) {
                    entryNodeNames.put(entryId, nodeName);
                }
            }
        }

        // 待审行集（与 PC 审核弹框同源：已剔除 待上传/已通过 行）
        RestActionClient.ActionResult pr = restActionClient.get(
                "/doc/ledger-process/pm-opinion/list", ReviewSupport.query("ledgerId", task.ledgerId()), token, tenant);
        List<Map<String, Object>> rows = new ArrayList<>();
        Map<String, Object> stats = new LinkedHashMap<>();
        if (pr.success() && pr.data().isObject()) {
            JsonNode statsNode = pr.data().path("stats");
            stats.put("obtained", statsNode.path("obtained").asInt(0));
            stats.put("vacant", statsNode.path("vacant").asInt(0));
            stats.put("notInvolved", statsNode.path("notInvolved").asInt(0));
            int rowNo = 0;
            for (JsonNode row : pr.data().path("rows")) {
                rowNo++;
                Map<String, Object> item = new LinkedHashMap<>();
                int na = row.path("notApplicable").asInt(-1);
                item.put("rowNo", rowNo);
                item.put("entryId", row.path("entryId").asText(""));
                String rowNodeName = entryNodeNames.getOrDefault(row.path("entryId").asText(""), "");
                item.put("nodeName", (rowNodeName.isBlank() || "未知节点".equals(rowNodeName.trim()))
                        ? "文件填报" : rowNodeName);
                item.put("category", row.path("category").asText(""));
                item.put("fileName", row.path("fileName").asText(""));
                item.put("fileUrl", row.path("fileUrl").asText(""));
                item.put("notApplicable", na);
                item.put("statusLabel", DocLabels.notApplicable(na));
                item.put("summary", row.path("summary").asText(""));
                item.put("pmOpinion", row.path("pmOpinion").asText(""));
                rows.add(item);
            }
        }
        payload.put("rows", rows);
        payload.put("stats", stats);

        // 会签位置（是否本节点最后一位审核人）
        boolean lastInNode = true;
        String strategy = "";
        RestActionClient.ActionResult cr = restActionClient.get(
                "/task-center/task/approve-check", ReviewSupport.query("taskId", task.taskId()), token, tenant);
        if (cr.success() && cr.data() != null && cr.data().isObject()) {
            lastInNode = cr.data().path("isLastInNode").asBoolean(true);
            strategy = ReviewSupport.strategyLabel(cr.data().path("approvalStrategy").asText(""));
        }
        payload.put("isLastInNode", lastInNode);
        payload.put("strategyLabel", strategy);

        // 审批轨迹
        List<Map<String, Object>> logs = new ArrayList<>();
        RestActionClient.ActionResult lr = restActionClient.get(
                "/doc/ledger-process/audit-logs", ReviewSupport.query("ledgerId", task.ledgerId()), token, tenant);
        if (lr.success() && lr.data().isArray()) {
            for (JsonNode log : lr.data()) {
                if (logs.size() >= AUDIT_LOG_CAP) {
                    break;
                }
                Map<String, Object> item = new LinkedHashMap<>();
                item.put("time", log.path("endTime").asText(log.path("createTime").asText("")));
                item.put("node", log.path("nodeName").asText(""));
                item.put("assignee", log.path("assigneeName").asText(""));
                item.put("status", auditStatus(ReviewSupport.intOrNull(log.path("approveStatus"))));
                item.put("opinion", log.path("opinion").asText(""));
                logs.add(item);
            }
        }
        payload.put("auditLogs", logs);

        // 审批链（驳回目标候选）
        List<Map<String, Object>> chain = new ArrayList<>();
        RestActionClient.ActionResult chainR = restActionClient.get(
                "/task-center/task/approve-chain", ReviewSupport.query("taskId", task.taskId()), token, tenant);
        if (chainR.success() && chainR.data().isArray()) {
            for (JsonNode n : chainR.data()) {
                Map<String, Object> item = new LinkedHashMap<>();
                item.put("nodeName", n.path("nodeName").asText(""));
                item.put("assigneeNames", n.path("assigneeNames").asText(""));
                item.put("status", ReviewSupport.chainNodeStatus(n.path("status").asText("")));
                chain.add(item);
            }
        }
        payload.put("chain", chain);

        // 特殊流程末位：常用下级审批人推荐 + 部门清单（供右侧选人抽屉直用）
        if (task.isSpecial() && lastInNode) {
            String projectId = header.path("projectId").asText("");
            String phaseId = header.path("phaseId").asText("");
            List<Map<String, Object>> recommend = new ArrayList<>();
            if (!projectId.isEmpty() && !phaseId.isEmpty()) {
                try {
                    List<com.fasterxml.jackson.databind.node.ObjectNode> assignees =
                            fillSupport.recommendAssignees(projectId, phaseId, token, tenant);
                    for (com.fasterxml.jackson.databind.node.ObjectNode c : assignees) {
                        if (recommend.size() >= RECOMMEND_CAP) {
                            break;
                        }
                        Map<String, Object> item = new LinkedHashMap<>();
                        item.put("userId", c.path("userId").asText(""));
                        item.put("nickname", c.path("nickname").asText(""));
                        item.put("deptName", c.path("deptName").asText(""));
                        recommend.add(item);
                    }
                } catch (Exception e) {
                    log.debug("[review-workbench] 推荐审批人查询失败（不阻断卡片）: {}", e.getMessage());
                }
            }
            payload.put("approverOptions", recommend);

            // 部门清单（选人抽屉部门页签）
            List<Map<String, Object>> depts = new ArrayList<>();
            RestActionClient.ActionResult dr = restActionClient.get(
                    "/system/dept/simple-list", null, token, tenant);
            if (dr.success() && dr.data().isArray()) {
                for (JsonNode d : dr.data()) {
                    if (depts.size() >= DEPT_CAP) {
                        break;
                    }
                    Map<String, Object> item = new LinkedHashMap<>();
                    item.put("deptId", d.path("id").asText(""));
                    item.put("name", d.path("name").asText(""));
                    depts.add(item);
                }
            }
            payload.put("depts", depts);
        }

        // 风险速览
        List<String> risks = new ArrayList<>();
        int vacant = (int) stats.getOrDefault("vacant", 0);
        int notInvolved = (int) stats.getOrDefault("notInvolved", 0);
        if (vacant > 0) {
            risks.add("存在 " + vacant + " 项空缺资料，需重点核对申报人给出的理由");
        }
        if (notInvolved > 0) {
            risks.add(notInvolved + " 项标注「不涉及」，确认与项目实际相符");
        }
        if (task.partialFlag()) {
            risks.add("本任务为**部分通过后重提**，重点核对上次退回的条目是否已补正");
        }
        if (task.isSpecial() && lastInNode) {
            risks.add("特殊流程：通过后需指定下一级部门会签（或由有权终结角色直接办结）");
        } else if (task.isSpecial()) {
            risks.add("本节点还有其他审核人未审（" + strategy + "）：您通过后需等待他们全部通过");
        }
        for (Map<String, Object> l : logs) {
            String st = String.valueOf(l.get("status"));
            if ("驳回".equals(st) || "部分通过".equals(st)) {
                risks.add("上次审核结论为「" + st + "」（" + l.get("assignee") + "）："
                        + (String.valueOf(l.get("opinion")).isBlank() ? "详见审批轨迹" : l.get("opinion")));
                break;
            }
        }
        payload.put("risks", risks);
        return payload;
    }

    /** 用户在工作台提交后的结构化执行指令（子 Agent 据此直连审核写工具，不再重复弹问） */
    private static String formatAnswered(DecisionEntity entity) {
        String opt = entity.decisionOption();
        if (OPTION_CANCEL_REVIEW.equals(opt)) {
            return "⏹️ 用户在审核工作台点击了取消。请简短友好收口，不要执行任何审核写操作。";
        }
        return "✅ 用户已在审核工作台完成审阅与判定（decisionId=" + entity.decisionId() + "）。操作结果 JSON：\n"
                + (StringUtils.hasText(entity.answerJson()) ? entity.answerJson() : "{}")
                + "\n【执行规则——严禁再向用户重复确认或重新弹问答卡，立即按 action 直连工具执行】\n"
                + "- action=\"approve\" → 调 approveTask：taskId/overallOpinion → taskId/opinion；"
                + "我的角色为 PM（payload.pmOpinion=true）且结果含 rowDecisions 时转为 pmOpinions（每条 rowNo + opinion，只转 pass=true 的行）；"
                + "特殊流程（payload.flowType=special）且 payload.isLastInNode=true 时：nextApproverIds 非空则原样传入（下级审批人 ID 列表），"
                + "finishFlow=true 则传 finishFlow（仅有权终结角色可用）。\n"
                + "- action=\"partial\" → 调 partialApproveLedger：taskId + decisions=rowDecisions（每条 rowNo + pass + opinion）+ opinion=overallOpinion。\n"
                + "- action=\"reject\" → 调 rejectTask：taskId + opinion=overallOpinion + target=rejectTarget（originator/parent/specified）"
                + "+ targetNodeName（specified 时必传）。\n"
                + "若参数不全工具校验会直接报错，按报错补齐后重新发起即可。";
    }

    private String handleResumedEntity(DecisionEntity entity) {
        if (STATUS_ANSWERED.equals(entity.status())) {
            decisionService.emitResolved(entity);
            return formatAnswered(entity);
        }
        if (STATUS_ABORTED.equals(entity.status())) {
            decisionService.emitResolved(entity);
            return "⏹️ 用户取消了本次审核工作台操作。请简短友好收口，不要执行任何审核写操作。";
        }
        if (STATUS_EXPIRED.equals(entity.status()) || STATUS_SUPERSEDED.equals(entity.status())) {
            decisionService.emitWithdrawn(entity);
            return "⏹️ 该审核工作台已过期或被新对话取代。";
        }
        throw new HitlParkException(entity.decisionId(), "等待用户在审核工作台完成操作");
    }

    private static String auditStatus(Integer v) {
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

    private void audit(Long uid, String conversationId, ReviewSupport.ReviewTaskRef task,
                       String decisionId, String action) {
        auditLogger.log(ActionAuditLogger.entry()
                .conversationId(conversationId).userId(uid)
                .tool(TOOL_NAME).action(action)
                .businessObject(task.ledgerHeader().path("docNumber").asText("") + "/task:" + task.taskId())
                .decisionId(decisionId)
                .success(true)
                .detail("special=" + task.isSpecial())
                .build());
    }
}
