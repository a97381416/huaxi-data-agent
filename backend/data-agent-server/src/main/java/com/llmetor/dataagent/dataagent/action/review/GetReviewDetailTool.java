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
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 审核详情聚合工具（M-E3，读）：一次调用拼出「台账头 + 文件填报 + 审批轨迹 + 审批链」，
 * 并发射 {@code REVIEW_DETAIL} 非阻塞详情卡。
 *
 * <p>卡片载荷按 {@code nodeName} 分组（异常节点默认展开），前端在正文渲染三段式详情卡，
 * 支持「更多字段 440px」「宽屏全貌 880px」抽屉；返回给 LLM 的正文压缩为 2~3 句风险重点，
 * 不再重复输出长表格。
 */
@Slf4j
@Component
public class GetReviewDetailTool {

    private final RestActionClient restActionClient;
    private final ReviewSupport support;
    private final ActionAuditLogger auditLogger;

    public GetReviewDetailTool(RestActionClient restActionClient,
                               ReviewSupport support,
                               ActionAuditLogger auditLogger) {
        this.restActionClient = restActionClient;
        this.support = support;
        this.auditLogger = auditLogger;
    }

    @Tool(name = "getReviewDetail",
            description = "查看一条审核任务的详情：文件填报逐条清单（按节点分组，含类别、文件、状态、摘要、提供人、上次PM意见）、" +
                    "流程类型（常规=通过即定稿；特殊=通过后需选下级审批人）、我的审核角色（PM=需逐条填意见 / " +
                    "部门·领导=只填总意见）、会签位置（是否本节点最后一位审核人）、审批轨迹、审批链（驳回目标候选）。" +
                    "调用后正文只输出 2~3 句风险重点（空缺/退回/特殊流程/权限），详情由 REVIEW_DETAIL 卡片呈现；" +
                    "严禁再手写长表格或重复罗列全部条目。适用：审核前必看（禁止跳过本工具直接出审核计划）。" +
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
        Long tenant = ReviewSupport.parseLong(tenantId);

        try {
            ReviewSupport.ReviewTaskRef task = support.findMyReviewTask(taskId, token, tenant);
            if (task == null) {
                return "❌ 未在您的待办/已办中找到该任务（任务 ID 无效、已办结或不属于您）。请先用 listReviewTasks 确认任务 ID。";
            }
            if ("submitter".equals(task.nodeType())) {
                return "ℹ️ 任务 `" + task.taskId() + "` 是**重新填写任务**（您自己申报的台账被驳回/部分通过待重提），"
                        + "不属于审核操作。请切换到申报技能（declarant-workflow）处理：查被驳明细、改资料、重新提交。";
            }

            if (!task.docLedger()) {
                return buildPlainTaskSummary(task, uid, conversationId, token, tenant);
            }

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

            int vacant = stats == null ? 0 : stats.path("vacant").asInt(0);
            int returnedCount = countReturned(pendingRows);
            List<String> risks = buildRisks(task, gates, lastInNode, strategy, vacant, returnedCount, auditLogs);

            Map<String, Object> payload = new LinkedHashMap<>();
            payload.put("version", 1);
            payload.put("taskId", task.taskId());
            payload.put("ledgerId", task.ledgerId());
            payload.put("docLedger", true);
            payload.put("basicInfo", buildBasicInfo(task, header, gates, lastInNode));
            payload.put("risks", risks);
            payload.put("nodes", nodes);
            payload.put("chain", chain);
            payload.put("auditLogs", auditLogs);

            boolean emitted = ToolExecutionContext.emitUiBlock("REVIEW_DETAIL", payload);
            log.debug("[review] REVIEW_DETAIL emitted={}, taskId={}, nodes={}, rows={}",
                    emitted, task.taskId(), nodes.size(), pendingRows.size());

            audit(uid, conversationId, task, "doc");

            // L1 正文：极简 1 句话摘要（≤60字），明细/流程/风险已完整呈现在详情卡中，禁止正文展开罗列
            StringBuilder sb = new StringBuilder();
            sb.append("已展开「").append(task.title()).append("」详情卡（")
                    .append(task.isSpecial() ? "特殊流程" : "常规流程")
                    .append(" · ").append(gates.pmOpinion() ? "PM审核" : "部门/领导审核").append("），");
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
            sb.append("\n[系统提示：基础信息、风险提示、待审明细与操作按钮均已在详情卡完整呈现，回复正文必须控制在 1~2 句极简概述（≤60字），严禁分点罗列或重复卡片已有信息。]");
            return sb.toString();
        } catch (ReviewSupport.TaskFlowException e) {
            return e.getMessage();
        }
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

    /** 台账头基础信息（卡片第一段） */
    private Map<String, Object> buildBasicInfo(ReviewSupport.ReviewTaskRef task, JsonNode header,
                                               ReviewSupport.RoleGates gates, boolean lastInNode) {
        String stage = header.path("stageName").asText("");
        String phase = header.path("phaseName").asText("");
        Map<String, Object> basic = new LinkedHashMap<>();
        basic.put("title", task.title());
        basic.put("docNumber", header.path("docNumber").asText(""));
        basic.put("projectName", header.path("projectName").asText(""));
        basic.put("projectCode", header.path("projectCode").asText(""));
        basic.put("stageName", stage.isBlank() ? phase : (phase.isBlank() ? stage : stage + " / " + phase));
        basic.put("deptName", header.path("deptName").asText(""));
        basic.put("ledgerStatusLabel", DocLabels.ledgerStatus(ReviewSupport.intOrNull(header.path("status"))));
        basic.put("initiatorName", task.initiatorName());
        basic.put("createTime", task.createTime());
        basic.put("flowType", task.isSpecial() ? "special" : "normal");
        basic.put("pmOpinion", gates.pmOpinion());
        basic.put("isLastInNode", lastInNode);
        basic.put("canFinish", gates.canFinish());
        basic.put("partialFlag", task.partialFlag());
        return basic;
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
        it.put("entryId", entryKey(row));
        it.put("category", textOr(src, row, "category"));
        it.put("notApplicable", na == null ? -1 : na);
        it.put("statusLabel", na == null ? "待上传" : DocLabels.notApplicable(na));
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
        it.put("pmOpinion", pmRow == null ? "" : pmRow.path("pmOpinion").asText(""));
        it.put("returned", returned);
        return it;
    }

    private static String textOr(JsonNode primary, JsonNode fallback, String field) {
        String v = primary.path(field).asText("");
        return v.isBlank() ? fallback.path(field).asText("") : v;
    }

    private static String firstNonBlank(String a, String b) {
        return a != null && !a.isBlank() ? a : (b == null ? "" : b);
    }

    private List<Map<String, Object>> loadAuditLogs(String ledgerId, String token, Long tenant) {
        List<Map<String, Object>> logs = new ArrayList<>();
        RestActionClient.ActionResult r = restActionClient.get(
                "/doc/ledger-process/audit-logs", Map.of("ledgerId", ledgerId), token, tenant);
        if (!r.success() || !r.data().isArray()) {
            return logs;
        }
        for (JsonNode log : r.data()) {
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("time", log.path("endTime").asText(log.path("createTime").asText("")));
            item.put("node", log.path("nodeName").asText(""));
            item.put("assignee", log.path("assigneeName").asText(""));
            item.put("status", auditLogStatus(ReviewSupport.intOrNull(log.path("approveStatus"))));
            item.put("opinion", log.path("opinion").asText(""));
            logs.add(item);
        }
        return logs;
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
