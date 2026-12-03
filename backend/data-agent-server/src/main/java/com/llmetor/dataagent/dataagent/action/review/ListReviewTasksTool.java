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

import java.time.Duration;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * 我的审核任务列表工具（M-E3，读）：审核人视角的待办/已办分页 + 台账富化 + 非阻塞列表卡。
 *
 * <p>待办模式发射 {@code REVIEW_TODO_LIST}（UI_BLOCK），前端渲染可搜索/筛选/分页的列表卡，
 * 全程不触发 HITL、不锁底部输入框；返回给 LLM 的正文压缩为统计摘要 + Top 5。
 */
@Slf4j
@Component
public class ListReviewTasksTool {

    /** 富化并发度（每个任务一次 /doc/ledger/get；56 条也能秒级完成） */
    private static final int ENRICH_PARALLELISM = 8;

    private final RestActionClient restActionClient;
    private final ReviewSupport support;
    private final ActionAuditLogger auditLogger;

    public ListReviewTasksTool(RestActionClient restActionClient,
                               ReviewSupport support,
                               ActionAuditLogger auditLogger) {
        this.restActionClient = restActionClient;
        this.support = support;
        this.auditLogger = auditLogger;
    }

    @Tool(name = "listReviewTasks",
            description = "查询当前用户名下的审核任务列表（我要审的：待审核任务、已办结审核）。" +
                    "适用：『有什么要审的』『我的待审/已办』『哪些是特殊流程』。" +
                    "待办查询会生成一张可搜索/筛选/分页的非阻塞待审列表卡（用户可点行查看详情），" +
                    "你只需用 2~3 句话说明总量、超期、特殊流程与优先关注项，严禁手写长表格或逐条罗列全部任务。" +
                    "拿到任务ID后用 getReviewDetail(taskId) 查看待审明细与流程配置。")
    public String listReviewTasks(
            @ToolParam(description = "todo=待审任务（默认），done=已办审核", required = false)
            String status,
            @ToolParam(description = "可选：按任务标题/类别/提交人关键字过滤", required = false)
            String keyword,
            @ToolParam(description = "用户身份标识，由框架自动注入真实值", required = false) String userId,
            @ToolParam(description = "访问令牌，由框架自动注入真实值", required = false) String token,
            @ToolParam(description = "租户标识，由框架自动注入真实值", required = false) String tenantId,
            @ToolParam(description = "会话标识，由框架自动注入真实值", required = false) String conversationId) {

        Long uid = ReviewSupport.parseUserId(userId);
        if (uid == null) {
            return "❌ 未获取到当前用户身份，请让用户重新登录后再试。";
        }
        Long tenant = ReviewSupport.parseLong(tenantId);
        boolean todo = !"done".equalsIgnoreCase(status == null ? "" : status.trim());
        String kw = keyword == null ? "" : keyword.trim().toLowerCase();

        try {
            RestActionClient.ActionResult r = restActionClient.get(
                    "/task-center/task/" + (todo ? "todo-page" : "done-page"),
                    ReviewSupport.query("pageNo", "1", "pageSize", "100"), token, tenant);
            support.requireOk(r, "查询审核任务列表");

            List<JsonNode> all = new ArrayList<>();
            r.data().path("list").forEach(all::add);
            long serverTotal = r.data().path("total").asLong(all.size());

            List<JsonNode> filtered = new ArrayList<>();
            for (JsonNode t : all) {
                if (kw.isEmpty() || matches(t, kw)) {
                    filtered.add(t);
                }
            }
            if (filtered.isEmpty()) {
                return "您名下" + (todo ? "待审" : "已办") + "任务共 " + serverTotal + " 条"
                        + (kw.isEmpty() ? "，当前没有" + (todo ? "待审" : "已办") + "任务。"
                        : "，没有匹配「" + keyword + "」的任务。");
            }

            // 富化流程类型/台账状态（并发读 /doc/ledger/get，失败降级为常规流程）
            List<Enriched> enriched = enrichAll(filtered, token, tenant);
            List<Item> items = new ArrayList<>();
            int overdueCount = 0;
            int specialCount = 0;
            for (int i = 0; i < filtered.size(); i++) {
                JsonNode t = filtered.get(i);
                Enriched e = enriched.get(i);
                String createTime = t.path("createTime").asText("");
                long waitingDays = waitingDays(createTime);
                boolean overdue = todo && waitingDays >= 7;
                if (overdue) {
                    overdueCount++;
                }
                if (e.special()) {
                    specialCount++;
                }
                items.add(new Item(
                        t.path("id").asText(""),
                        t.path("title").asText("（无标题）"),
                        t.path("categoryLabel").asText(""),
                        e.special() ? "special" : "normal",
                        t.path("initiatorName").asText(""),
                        createTime,
                        waitingDays,
                        overdue,
                        t.path("nodeType").asText("approval"),
                        e.ledgerStatusLabel(),
                        t.path("priority").asText("")
                ));
            }
            // 等待时长倒序（最久未处理的排最前）
            items.sort((a, b) -> Long.compare(b.waitingDays, a.waitingDays));

            if (todo) {
                Map<String, Object> payload = new LinkedHashMap<>();
                payload.put("version", 1);
                Map<String, Object> summary = new LinkedHashMap<>();
                summary.put("total", items.size());
                summary.put("overdueCount", overdueCount);
                summary.put("specialCount", specialCount);
                payload.put("summary", summary);
                payload.put("items", items.stream().map(Item::toMap).toList());
                boolean emitted = ToolExecutionContext.emitUiBlock("REVIEW_TODO_LIST", payload);
                log.debug("[review] REVIEW_TODO_LIST emitted={}, total={}", emitted, items.size());
            }

            StringBuilder sb = new StringBuilder();
            sb.append("您名下").append(todo ? "待审" : "已办").append("任务共 ").append(items.size()).append(" 条");
            if (!kw.isEmpty()) {
                sb.append("（关键字「").append(keyword).append("」过滤后；全部 ").append(serverTotal).append(" 条）");
            }
            if (todo) {
                sb.append("：").append(overdueCount).append(" 条已等待 ≥7 天")
                        .append("，").append(specialCount).append(" 条为特殊流程。")
                        .append("\n已生成待审列表卡（可搜索/筛选/分页，点行内「查看详情」即可展开明细）。");
            } else {
                sb.append("。");
            }
            sb.append("\n任务索引（按等待时长倒序；供后续调用 getReviewDetail(taskId) 定位使用，回复正文严禁输出 taskId 或手写表格）：");
            int limit = Math.min(50, items.size());
            for (int i = 0; i < limit; i++) {
                Item it = items.get(i);
                sb.append("\n").append(i + 1).append(". [taskId=").append(it.taskId()).append("] ").append(it.title());
                if (it.overdue()) {
                    sb.append("（已等待 ").append(it.waitingDays()).append(" 天）");
                }
                if ("special".equals(it.flowType())) {
                    sb.append("｜特殊流程");
                }
                if ("submitter".equals(it.nodeType())) {
                    sb.append("｜重新填写任务");
                }
            }
            if (items.size() > limit) {
                sb.append("\n其余 ").append(items.size() - limit).append(" 条见列表卡（可传 keyword 精准筛选）。");
            }
            sb.append("\n[系统提示：列表卡已展示全量任务；你只需用 1~2 句话概述总量、超期/特殊流程数及最需优先项，严禁展开列表或暴露 taskId。]");

            auditLogger.log(ActionAuditLogger.entry()
                    .conversationId(conversationId).userId(uid)
                    .tool("listReviewTasks").action(todo ? "list-todo" : "list-done")
                    .businessObject("task-page")
                    .success(true)
                    .detail("total=" + items.size() + ", overdue=" + overdueCount + ", special=" + specialCount)
                    .build());
            return sb.toString();
        } catch (ReviewSupport.TaskFlowException e) {
            return e.getMessage();
        }
    }

    private record Enriched(boolean special, String ledgerStatusLabel) {
    }

    private record Item(String taskId, String title, String categoryLabel, String flowType,
                        String initiatorName, String createTime, long waitingDays, boolean overdue,
                        String nodeType, String ledgerStatusLabel, String priority) {

        Map<String, Object> toMap() {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("taskId", taskId);
            m.put("title", title);
            m.put("categoryLabel", categoryLabel);
            m.put("flowType", flowType);
            m.put("initiatorName", initiatorName);
            m.put("createTime", createTime);
            m.put("waitingDays", waitingDays);
            m.put("overdue", overdue);
            m.put("nodeType", nodeType);
            m.put("ledgerStatusLabel", ledgerStatusLabel);
            if (priority != null && !priority.isBlank() && !"NORMAL".equalsIgnoreCase(priority)) {
                m.put("priority", priority);
            }
            return m;
        }
    }

    private boolean matches(JsonNode t, String kw) {
        return t.path("title").asText("").toLowerCase().contains(kw)
                || t.path("categoryLabel").asText("").toLowerCase().contains(kw)
                || t.path("initiatorName").asText("").toLowerCase().contains(kw);
    }

    /** 并发富化：保持输入顺序；单条失败降级为常规流程/空台账状态（不阻断列表卡） */
    private List<Enriched> enrichAll(List<JsonNode> tasks, String token, Long tenant) {
        List<Enriched> out = new ArrayList<>(tasks.size());
        if (tasks.isEmpty()) {
            return out;
        }
        ExecutorService pool = Executors.newFixedThreadPool(Math.min(ENRICH_PARALLELISM, tasks.size()));
        try {
            List<CompletableFuture<Enriched>> futures = new ArrayList<>(tasks.size());
            for (JsonNode t : tasks) {
                String ledgerId = t.path("businessId").asText("");
                futures.add(CompletableFuture.supplyAsync(() -> enrichOne(ledgerId, token, tenant), pool));
            }
            for (CompletableFuture<Enriched> f : futures) {
                try {
                    out.add(f.join());
                } catch (Exception e) {
                    out.add(new Enriched(false, ""));
                }
            }
        } finally {
            pool.shutdownNow();
        }
        return out;
    }

    private Enriched enrichOne(String ledgerId, String token, Long tenantId) {
        if (ledgerId == null || ledgerId.isBlank()) {
            return new Enriched(false, "");
        }
        try {
            RestActionClient.ActionResult r = restActionClient.get(
                    "/doc/ledger/get", Map.of("id", ledgerId), token, tenantId);
            if (!r.success() || r.data() == null) {
                return new Enriched(false, "");
            }
            JsonNode data = r.data();
            JsonNode special = data.path("isSpecial");
            boolean isSpecial = special.isBoolean() ? special.asBoolean() : special.asInt(0) == 1;
            return new Enriched(isSpecial, DocLabels.ledgerStatus(ReviewSupport.intOrNull(data.path("status"))));
        } catch (Exception e) {
            return new Enriched(false, "");
        }
    }

    /** 创建时间距今天数；解析失败返回 0 */
    private static long waitingDays(String createTime) {
        try {
            String normalized = createTime.trim().replace('T', ' ');
            LocalDateTime t = normalized.length() > 10
                    ? LocalDateTime.parse(normalized.substring(0, 19),
                    DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss"))
                    : LocalDate.parse(normalized.substring(0, 10)).atStartOfDay();
            Duration d = Duration.between(t, LocalDateTime.now());
            return d.isNegative() ? 0 : d.toDays();
        } catch (Exception e) {
            return 0;
        }
    }
}
