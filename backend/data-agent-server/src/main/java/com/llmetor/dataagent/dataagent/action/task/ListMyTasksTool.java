package com.llmetor.dataagent.dataagent.action.task;

import com.fasterxml.jackson.databind.JsonNode;
import com.llmetor.dataagent.dataagent.action.ActionAuditLogger;
import com.llmetor.dataagent.dataagent.action.RestActionClient;
import lombok.extern.slf4j.Slf4j;
import org.springframework.ai.tool.annotation.Tool;
import org.springframework.ai.tool.annotation.ToolParam;
import org.springframework.stereotype.Component;

import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * 我的任务列表工具（M-E1，读）：待办/已办服务端真分页 + 台账信息富化。
 *
 * <p>透传 {@code pageNo}/{@code pageSize}（默认 10 条、上限 20 条）至主后端
 * {@code /task-center/task/todo-page|done-page}，严禁一次性拉取 100 条大页污染上下文；
 * 仅对本页条目富化 GET /doc/ledger/get（docNumber/台账状态/被驳条数）。</p>
 *
 * <p>任务归属由主后端按 assignee 过滤（越权天然不可见）；taskId 一律字符串返回。</p>
 */
@Slf4j
@Component
public class ListMyTasksTool {

    public static final int DEFAULT_PAGE_SIZE = 10;
    public static final int MAX_PAGE_SIZE = 20;
    /** 关键字小页早停扫描参数（主后端暂仅用分页参数时避免拉 100 条） */
    private static final int KEYWORD_SCAN_PAGE_SIZE = 20;
    private static final int KEYWORD_MAX_SCAN_PAGES = 3;
    private static final DateTimeFormatter SNAPSHOT_TS = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss");

    private final RestActionClient restActionClient;
    private final TaskLedgerSupport support;
    private final ActionAuditLogger auditLogger;

    public ListMyTasksTool(RestActionClient restActionClient,
                           TaskLedgerSupport support,
                           ActionAuditLogger auditLogger) {
        this.restActionClient = restActionClient;
        this.support = support;
        this.auditLogger = auditLogger;
    }

    @Tool(name = "listMyTasks",
            description = "查询当前用户本人的任务列表（资料申报审核任务：被驳回待重提、审批中等），支持服务端真分页。" +
                    "适用：『我有哪些任务/待办』『哪些被驳回了』『我的已办任务』『看下一页任务』。" +
                    "分页参数：pageNo（页码，从 1 开始，默认 1）、pageSize（每页条数，默认 10，最大 20），可选 keyword 按标题/类型关键字筛选。" +
                    "返回：任务ID（字符串）、标题（含项目/阶段）、批次号、台账状态、被驳条目数与当前页码/总数。" +
                    "强实时约束：用户在新轮次询问当前待办/已办或最新任务状态时必须重新调用本工具刷新，严禁复用历史快照。" +
                    "拿到任务ID后用 getTaskDetail(taskId) 查看被驳明细与 PM 意见。")
    public String listMyTasks(
            @ToolParam(description = "todo=待办任务（默认），done=已办任务", required = false)
            String status,
            @ToolParam(description = "可选：页码，从 1 开始（默认 1）；用户要翻页/看下一页时递增", required = false)
            Integer pageNo,
            @ToolParam(description = "可选：每页条数（默认 10，最大 20）", required = false)
            Integer pageSize,
            @ToolParam(description = "可选：按任务标题或任务类型关键字过滤", required = false)
            String keyword,
            @ToolParam(description = "用户身份标识，由框架自动注入真实值", required = false) String userId,
            @ToolParam(description = "访问令牌，由框架自动注入真实值", required = false) String token,
            @ToolParam(description = "租户标识，由框架自动注入真实值", required = false) String tenantId,
            @ToolParam(description = "会话标识，由框架自动注入真实值", required = false) String conversationId) {

        Long uid = TaskIds.parseUserId(userId);
        if (uid == null) {
            return "❌ 未获取到当前用户身份，请让用户重新登录后再试。";
        }
        Long tenant = TaskIds.parseLong(tenantId);
        boolean todo = !"done".equalsIgnoreCase(status == null ? "" : status.trim());
        int safePageNo = (pageNo == null || pageNo < 1) ? 1 : pageNo;
        int safePageSize = (pageSize == null || pageSize <= 0) ? DEFAULT_PAGE_SIZE : Math.min(pageSize, MAX_PAGE_SIZE);
        String kwRaw = keyword == null ? "" : keyword.trim();
        String kw = kwRaw.toLowerCase(Locale.ROOT);
        String endpoint = "/task-center/task/" + (todo ? "todo-page" : "done-page");

        try {
            List<JsonNode> visible;
            long serverTotal;
            long matchedTotal;
            boolean scannedLimited = false;

            if (kw.isEmpty()) {
                RestActionClient.ActionResult r = restActionClient.get(
                        endpoint,
                        TaskLedgerSupport.query("pageNo", String.valueOf(safePageNo),
                                "pageSize", String.valueOf(safePageSize)), token, tenant);
                support.requireOk(r, "查询任务列表");

                visible = new ArrayList<>();
                r.data().path("list").forEach(visible::add);
                serverTotal = r.data().path("total").asLong(visible.size());
                matchedTotal = serverTotal;
            } else {
                int needUpTo = safePageNo * safePageSize;
                List<JsonNode> matched = new ArrayList<>();
                serverTotal = 0L;
                int scannedCount = 0;

                for (int scanPage = 1; scanPage <= KEYWORD_MAX_SCAN_PAGES; scanPage++) {
                    RestActionClient.ActionResult r = restActionClient.get(
                            endpoint,
                            TaskLedgerSupport.query("pageNo", String.valueOf(scanPage),
                                    "pageSize", String.valueOf(KEYWORD_SCAN_PAGE_SIZE)), token, tenant);
                    support.requireOk(r, "查询任务列表");

                    List<JsonNode> batch = new ArrayList<>();
                    r.data().path("list").forEach(batch::add);
                    serverTotal = r.data().path("total").asLong(scannedCount + batch.size());
                    if (batch.isEmpty()) {
                        break;
                    }
                    scannedCount += batch.size();
                    for (JsonNode t : batch) {
                        if (matchesTaskKeyword(t, kw)) {
                            matched.add(t);
                        }
                    }
                    if (matched.size() >= needUpTo || scannedCount >= serverTotal || batch.size() < KEYWORD_SCAN_PAGE_SIZE) {
                        break;
                    }
                    if (scanPage == KEYWORD_MAX_SCAN_PAGES && scannedCount < serverTotal) {
                        scannedLimited = true;
                    }
                }
                matchedTotal = matched.size();
                int from = (safePageNo - 1) * safePageSize;
                if (from >= matched.size()) {
                    visible = List.of();
                } else {
                    visible = matched.subList(from, Math.min(from + safePageSize, matched.size()));
                }
            }

            int totalPages = matchedTotal <= 0 ? 1 : (int) Math.max(1L, (matchedTotal + safePageSize - 1) / safePageSize);
            boolean hasMore = safePageNo < totalPages;
            String kindLabel = todo ? "待办" : "已办";

            StringBuilder sb = new StringBuilder();
            if (visible.isEmpty()) {
                if (serverTotal == 0) {
                    sb.append("您的").append(kindLabel).append("任务共 0 条，当前没有").append(kindLabel).append("任务。");
                } else if (safePageNo > 1 && matchedTotal > 0) {
                    sb.append("您的").append(kindLabel).append("任务共 ").append(matchedTotal)
                            .append(" 条，第 ").append(safePageNo).append(" 页已无更多数据（共 ").append(totalPages).append(" 页）。");
                } else {
                    sb.append("您的").append(kindLabel).append("任务共 ").append(serverTotal)
                            .append(" 条，未匹配到含「").append(kwRaw).append("」的任务。");
                }
                sb.append('\n').append(snapshotNote());
                return sb.toString();
            }

            if (kw.isEmpty()) {
                sb.append("您的").append(kindLabel).append("任务共 ").append(serverTotal)
                        .append(" 条（第 ").append(safePageNo).append("/").append(totalPages)
                        .append(" 页，本页展示 ").append(visible.size()).append(" 条）：\n");
            } else {
                sb.append("按关键字「").append(kwRaw).append("」匹配到 ").append(matchedTotal)
                        .append(" 条").append(kindLabel).append("（全部 ").append(serverTotal).append(" 条");
                if (scannedLimited) {
                    sb.append("，已扫描前 ").append(KEYWORD_SCAN_PAGE_SIZE * KEYWORD_MAX_SCAN_PAGES).append(" 条");
                }
                sb.append("；第 ").append(safePageNo).append("/").append(totalPages)
                        .append(" 页，本页展示 ").append(visible.size()).append(" 条）：\n");
            }

            int startSeq = (safePageNo - 1) * safePageSize;
            for (int i = 0; i < visible.size(); i++) {
                JsonNode t = visible.get(i);
                int seq = startSeq + i + 1;
                String taskId = t.path("id").asText("");
                sb.append(seq).append(". 任务ID `").append(taskId).append("`｜")
                        .append(t.path("title").asText("（无标题）")).append('\n');

                Integer approveStatus = t.path("approveStatus").isNumber() ? t.path("approveStatus").asInt() : null;
                boolean partial = t.path("partialFlag").asBoolean(false);
                String roundLabel = "";
                if (approveStatus != null) {
                    String label = partial ? "部分驳回" : DocLabels.todoApproveStatus(approveStatus);
                    if (!label.isEmpty()) {
                        roundLabel = "（" + label + "）";
                    }
                }

                String ledgerId = t.path("businessId").asText("");
                String line = enrichLine(ledgerId, token, tenant);
                if (line != null) {
                    sb.append("   批次号 ").append(line).append(roundLabel).append('\n');
                } else {
                    sb.append("   任务类型：").append(t.path("categoryLabel").asText(""))
                            .append("｜创建 ").append(t.path("createTime").asText("")).append(roundLabel).append('\n');
                }
            }
            if (hasMore) {
                sb.append("\n分页提示：当前第 ").append(safePageNo).append("/").append(totalPages)
                        .append(" 页，还有下一页；用户要查看更多时请传 pageNo=").append(safePageNo + 1)
                        .append("、pageSize=").append(safePageSize).append("。");
            }
            sb.append('\n').append("下一步：用 getTaskDetail(taskId) 查看某条任务的被驳明细、PM 意见与可修改项。");
            sb.append('\n').append(snapshotNote());

            auditLogger.log(ActionAuditLogger.entry()
                    .conversationId(conversationId).userId(uid)
                    .tool("listMyTasks").action(todo ? "list-todo" : "list-done")
                    .businessObject("task-page")
                    .success(true)
                    .detail("total=" + serverTotal + ", matched=" + matchedTotal
                            + ", page=" + safePageNo + "/" + totalPages
                            + ", pageSize=" + safePageSize + ", returned=" + visible.size())
                    .build());
            return sb.toString();
        } catch (TaskLedgerSupport.TaskFlowException e) {
            return e.getMessage();
        }
    }

    /** 兼容既有单测 5 参调用（无 @Tool 注解） */
    public String listMyTasks(String status, String userId, String token, String tenantId, String conversationId) {
        return listMyTasks(status, null, null, null, userId, token, tenantId, conversationId);
    }

    private static boolean matchesTaskKeyword(JsonNode t, String kw) {
        return t.path("title").asText("").toLowerCase(Locale.ROOT).contains(kw)
                || t.path("categoryLabel").asText("").toLowerCase(Locale.ROOT).contains(kw)
                || t.path("nodeName").asText("").toLowerCase(Locale.ROOT).contains(kw);
    }

    private static String snapshotNote() {
        return "[实时快照 " + LocalDateTime.now().format(SNAPSHOT_TS)
                + "｜注意：任务状态随时可能因审核推进而变化（不经当前对话历史），新轮次询问待办/已办或最新状态必须重新调用 listMyTasks 刷新，严禁复用历史快照；仅点名本表某条看明细时可直接用上方 taskId 调 getTaskDetail。]";
    }

    /** 富化行：docNumber｜台账状态｜被驳条数；失败返回 null（回退基础信息行） */
    private String enrichLine(String ledgerId, String token, Long tenantId) {
        if (ledgerId == null || ledgerId.isBlank()) {
            return null;
        }
        RestActionClient.ActionResult r = restActionClient.get(
                "/doc/ledger/get", Map.of("id", ledgerId), token, tenantId);
        if (!r.success()) {
            return null;
        }
        JsonNode data = r.data();
        int rejected = 0;
        int totalEntries = 0;
        for (JsonNode group : data.path("nodeGroups")) {
            for (JsonNode entry : group.path("fileEntries")) {
                totalEntries++;
                if (entry.path("auditStatus").asInt(-1) == 3) {
                    rejected++;
                }
            }
        }
        return data.path("docNumber").asText("") + "｜台账状态：" + DocLabels.ledgerStatus(TaskIds.intOrNull(data.path("status")))
                + "｜条目 " + totalEntries + " 条，被驳 " + rejected + " 条";
    }
}
