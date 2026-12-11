package com.llmetor.dataagent.dataagent.action.review;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.llmetor.dataagent.auth.HuaxiAuthContext;
import com.llmetor.dataagent.dataagent.action.ActionAuditLogger;
import com.llmetor.dataagent.dataagent.action.RestActionClient;
import com.llmetor.dataagent.dataagent.action.task.DocLabels;
import com.llmetor.dataagent.dataagent.review.precheck.PrecheckSummaryAggregator;
import com.llmetor.dataagent.dataagent.review.precheck.poll.HuaxiTaskReadRepository;
import com.llmetor.miniagentx.agent.ToolExecutionContext;
import lombok.extern.slf4j.Slf4j;
import org.springframework.ai.tool.annotation.Tool;
import org.springframework.ai.tool.annotation.ToolParam;
import org.springframework.beans.factory.annotation.Autowired;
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
 * <p>待办模式发射 {@code REVIEW_TODO_LIST}（UI_BLOCK，{@code version: 3}：完整保留 v1/v2 字段，
 * 新增非互斥六维统计 {@code facets}、行富化字段与 {@code filter} 直达筛选），前端渲染可搜索/筛选/分页的
 * 智能分拣驾驶舱，全程不触发 HITL、不锁底部输入框；返回给 LLM 的正文压缩为态势概述 + Top 50 任务索引。</p>
 */
@Slf4j
@Component
public class ListReviewTasksTool {

    /** 富化并发度（单页最多 30 条，并发 8 路毫秒级完成） */
    private static final int ENRICH_PARALLELISM = 8;
    public static final int TODO_DEFAULT_PAGE_SIZE = 15;
    public static final int TODO_MAX_PAGE_SIZE = 30;
    public static final int DONE_DEFAULT_LIMIT = 10;
    public static final int DONE_MAX_LIMIT = 30;
    /** 带关键字查已办时的有界小页早停扫描参数（避免一次性 pageSize=100） */
    private static final int DONE_KEYWORD_SCAN_PAGE_SIZE = 20;
    private static final int DONE_KEYWORD_MAX_SCAN_PAGES = 3;
    private static final DateTimeFormatter SNAPSHOT_TS = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss");

    private final RestActionClient restActionClient;
    private final ReviewSupport support;
    private final ActionAuditLogger auditLogger;
    private final ReviewPrecheckViewAssembler precheckAssembler;
    private final ObjectMapper mapper = new ObjectMapper();

    /**
     * 共享只读库仓库（方案 A：全量 6 维 facets 统计与跨页筛选分页）。
     * 容器内自动注入；单测直构时保持 null，自动平滑降级为当页 REST 口径（零破坏）。
     */
    @Autowired(required = false)
    private HuaxiTaskReadRepository taskReadRepository;

    public ListReviewTasksTool(RestActionClient restActionClient,
                               ReviewSupport support,
                               ActionAuditLogger auditLogger,
                               ReviewPrecheckViewAssembler precheckAssembler) {
        this.restActionClient = restActionClient;
        this.support = support;
        this.auditLogger = auditLogger;
        this.precheckAssembler = precheckAssembler;
    }

    /** 测试/手动装配注入共享只读库仓库 */
    void setTaskReadRepository(HuaxiTaskReadRepository taskReadRepository) {
        this.taskReadRepository = taskReadRepository;
    }

    @Tool(name = "listReviewTasks",
            description = "查询当前用户名下的审核任务列表（我要审的：待审核任务、已办结审核），支持服务端真分页。" +
                    "适用：『有什么要审的』『我的待审/已办』『查看最近已办』『翻到下一页』『哪些是特殊流程』『只看有风险的/超期的/待预审的』，" +
                    "以及用户仅泛泛说『我要去审核任务』『我想重新审核新的任务』『换一条审』但未明确指定具体哪一条时（此时必须调用本工具打开右侧待审任务工作台，严禁替用户猜任务）。" +
                    "分页参数：pageNo（页码，从 1 开始，默认 1）、pageSize（每页条数；todo 默认 15 最大 30，done 默认 10 最大 30，兼容 limit）。" +
                    "status=todo（默认）会生成右侧「待审任务工作台」（支持搜索/筛选/服务端翻页，用户可点行进入审核），只需用 2~3 句 Markdown 概述总量、检出风险数、超期数、特殊流程数与优先关注项；" +
                    "status=done（已办）不占右侧工作台，按办结时间倒序返回当页结构化明细，请直接在正文中以 Markdown 表格呈现并告知当前页码与总数（支持用户说『下一页』递增 pageNo 翻页）。" +
                    "可选 filter 仅待办生效：all|risk|resubmit|overdue|special|unprechecked（默认 all，非法值按 all）。" +
                    "强实时约束：用户在新的提问轮次询问待办/已办列表或最新状态时，必须重新调用本工具刷新，严禁复用历史轮次的返回结果。" +
                    "仅当用户明确点名或选定唯一任务看详情时，才用 getReviewDetail(taskId)。")
    public String listReviewTasks(
            @ToolParam(description = "todo=待审任务（默认），done=已办审核", required = false)
            String status,
            @ToolParam(description = "可选：按任务标题/项目名/台账编号/提交人关键字过滤", required = false)
            String keyword,
            @ToolParam(description = "可选：直达筛选 all|risk|resubmit|overdue|special|unprechecked（仅 todo 生效，默认 all，非法值静默按 all）",
                    required = false)
            String filter,
            @ToolParam(description = "可选：页码，从 1 开始（默认 1）；用户要求翻页/看下一页/查看更多时递增",
                    required = false)
            Integer pageNo,
            @ToolParam(description = "可选：每页条数（todo 默认 15 最大 30；done 默认 10 最大 30）",
                    required = false)
            Integer pageSize,
            @ToolParam(description = "可选（兼容旧参）：等同于 done 的 pageSize（默认 10，最大 30），优先使用 pageSize",
                    required = false)
            Integer limit,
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
        String kwRaw = keyword == null ? "" : keyword.trim();
        String kw = kwRaw.toLowerCase(java.util.Locale.ROOT);
        int effectivePageNo = normalizePageNo(pageNo);

        try {
            if (!todo) {
                Integer effectiveReqSize = pageSize != null ? pageSize : limit;
                return listDone(uid, kwRaw, kw, effectivePageNo, effectiveReqSize, token, tenant, conversationId);
            }

            // 待办采集与快轨 REST 同源（collectTodoSnapshot），此处只负责发射 UI_BLOCK 与压缩正文
            int effectiveTodoSize = normalizeTodoPageSize(pageSize != null ? pageSize : limit);
            TodoSnapshot snapshot = collectTodoSnapshot(
                    uid, kwRaw, filter, null, effectivePageNo, effectiveTodoSize, token, tenant);
            List<TodoItemBrief> items = snapshot.items();
            int allCount = snapshot.facets().getOrDefault("all", 0);
            if (items.isEmpty()) {
                if (allCount == 0) {
                    return "您名下待审任务共 0 条，当前没有待审任务。\n" + snapshotNote(true);
                }
                if (effectivePageNo > 1 && snapshot.viewTotal() > 0) {
                    return "您名下待审任务共 " + allCount + " 条（当前筛选共 " + snapshot.viewTotal()
                            + " 条），第 " + effectivePageNo + " 页已无更多数据（共 " + snapshot.totalPages()
                            + " 页）。\n" + snapshotNote(true);
                }
                return "您名下待审任务共 " + allCount
                        + " 条，当前筛选条件下没有匹配任务（可传 filter=all 查看全部）。\n" + snapshotNote(true);
            }

            boolean emitted = ToolExecutionContext.emitUiBlock("REVIEW_TODO_LIST", snapshot.payload());
            log.debug("[review] REVIEW_TODO_LIST emitted={}, page={}/{}, pageItems={}, total={}",
                    emitted, snapshot.pageNo(), snapshot.totalPages(), items.size(), allCount);

            StringBuilder sb = new StringBuilder();
            sb.append("您名下待审任务共 ").append(allCount).append(" 条");
            // 当前视图（keyword/filter）与全量统计分离：四项态势数字恒为全量口径，避免筛选后统计缩水
            if (!kw.isEmpty() || !"all".equals(snapshot.initialFilter())) {
                sb.append("（当前视图 ").append(snapshot.viewTotal()).append(" 条");
                if (!"all".equals(snapshot.initialFilter())) {
                    sb.append("，筛选：").append(filterLabel(snapshot.initialFilter()));
                }
                if (!kw.isEmpty()) {
                    sb.append("，关键字「").append(kwRaw).append("」");
                }
                sb.append("）");
            }
            sb.append("：检出风险 ").append(snapshot.facets().getOrDefault("risk", 0)).append(" 条")
                    .append("，超期 ").append(snapshot.facets().getOrDefault("overdue", 0)).append(" 条")
                    .append("，特殊流程 ").append(snapshot.facets().getOrDefault("special", 0)).append(" 条")
                    .append("，待预审 ").append(snapshot.facets().getOrDefault("unprechecked", 0)).append(" 条。");
            sb.append("\n当前第 ").append(snapshot.pageNo()).append("/").append(snapshot.totalPages())
                    .append(" 页（本页 ").append(items.size()).append(" 条 / 每页 ").append(snapshot.pageSize()).append(" 条");
            if (snapshot.hasMore()) {
                sb.append("，还有下一页，可传 pageNo=").append(snapshot.pageNo() + 1).append(" 或在右侧工作台翻页");
            }
            sb.append("）。");
            // 一句话点名最需优先关注项（列表已按等待时长倒序，首位即最急）
            TodoItemBrief top = items.get(0);
            sb.append("\n请优先关注：").append(top.title());
            if (top.overdue()) {
                sb.append("（已等待 ").append(top.waitingDays()).append(" 天）");
            } else if ("special".equals(top.flowType())) {
                sb.append("（特殊流程）");
            } else if (top.hasRisk()) {
                sb.append("（检出风险）");
            }
            sb.append("。");
            sb.append("\n已在右侧工作台展开待办队列（支持搜索/筛选/服务端翻页，点行内「查看详情」即可展开明细）。");
            sb.append("\n本页任务索引（供后续调用 getReviewDetail(taskId) 定位使用，回复正文严禁输出 taskId 或手写表格）：");
            int startSeq = (snapshot.pageNo() - 1) * snapshot.pageSize();
            for (int i = 0; i < items.size(); i++) {
                TodoItemBrief it = items.get(i);
                sb.append("\n").append(startSeq + i + 1).append(". [taskId=").append(it.taskId()).append("] ").append(it.title());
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
            if (snapshot.hasMore()) {
                sb.append("\n其余待办见后续页（共 ").append(snapshot.viewTotal())
                        .append(" 条，可传 pageNo=").append(snapshot.pageNo() + 1).append(" 或 keyword 精准筛选）。");
            }
            sb.append("\n[系统提示：请用 2~3 句 Markdown 概述待审总量、检出风险数、超期数与特殊流程数，"
                    + "并点名 1~2 项最需优先关注的任务；严禁复述四桶分拣、逐条罗列或暴露 taskId——列表卡已在右侧工作台展示。]");
            sb.append("\n").append(snapshotNote(true));

            auditLogger.log(ActionAuditLogger.entry()
                    .conversationId(conversationId).userId(uid)
                    .tool("listReviewTasks").action("list-todo")
                    .businessObject("task-page")
                    .success(true)
                    .detail("total=" + allCount + ", viewTotal=" + snapshot.viewTotal()
                            + ", page=" + snapshot.pageNo() + "/" + snapshot.totalPages()
                            + ", pageSize=" + snapshot.pageSize() + ", returned=" + items.size()
                            + ", filter=" + snapshot.initialFilter()
                            + ", risk=" + snapshot.facets().getOrDefault("risk", 0)
                            + ", overdue=" + snapshot.overdueCount()
                            + ", special=" + snapshot.specialCount())
                    .build());
            return sb.toString();
        } catch (ReviewSupport.TaskFlowException e) {
            return e.getMessage();
        }
    }

    /** 兼容包内/单测旧 7 参调用（无 @Tool 注解，避免与 Spring AI 同名工具冲突） */
    String listReviewTasks(String status, String keyword, String filter,
                           String userId, String token, String tenantId, String conversationId) {
        return listReviewTasks(status, keyword, filter, null, null, null, userId, token, tenantId, conversationId);
    }

    /** 兼容包内/单测旧 8 参调用（带 limit，无 @Tool 注解） */
    String listReviewTasks(String status, String keyword, String filter, Integer limit,
                           String userId, String token, String tenantId, String conversationId) {
        return listReviewTasks(status, keyword, filter, null, null, limit, userId, token, tenantId, conversationId);
    }

    /** 已办列表：真分页透传 pageNo/pageSize（默认 10 / 最大 30）、不占右侧工作台，输出 Markdown 表格 */
    private String listDone(Long uid, String keyword, String kw, int pageNo, Integer requestedSize,
                            String token, Long tenant, String conversationId) {
        int effectivePageSize = normalizeDoneLimit(requestedSize);
        List<JsonNode> visibleTasks;
        List<Enriched> visibleEnriched;
        long serverTotal;
        long matchedTotal;
        boolean scannedLimited = false;

        if (kw.isEmpty()) {
            // 常规查询：直接将 pageNo & pageSize 下推主后端 done-page，彻底避免一次拉 100 条
            RestActionClient.ActionResult r = restActionClient.get(
                    "/task-center/task/done-page",
                    ReviewSupport.query("pageNo", String.valueOf(pageNo),
                            "pageSize", String.valueOf(effectivePageSize)), token, tenant);
            support.requireOk(r, "查询审核任务列表");

            List<JsonNode> pageList = new ArrayList<>();
            r.data().path("list").forEach(pageList::add);
            serverTotal = r.data().path("total").asLong(pageList.size());
            // 页内按办结时间（兜底创建时间）倒序，确保展示稳定
            pageList.sort((a, b) -> doneSortTime(b).compareTo(doneSortTime(a)));
            matchedTotal = serverTotal;
            visibleTasks = pageList;
            visibleEnriched = enrichAll(visibleTasks, token, tenant);
        } else {
            // 带关键字过滤（主后端暂仅用分页参数）：有界小页早停扫描（每页 20 条，最多 3 页），杜绝一次拉 100 条
            int needUpTo = pageNo * effectivePageSize;
            List<JsonNode> matchedTasks = new ArrayList<>();
            List<Enriched> matchedEnriched = new ArrayList<>();
            serverTotal = 0L;
            int scannedCount = 0;

            for (int scanPage = 1; scanPage <= DONE_KEYWORD_MAX_SCAN_PAGES; scanPage++) {
                RestActionClient.ActionResult r = restActionClient.get(
                        "/task-center/task/done-page",
                        ReviewSupport.query("pageNo", String.valueOf(scanPage),
                                "pageSize", String.valueOf(DONE_KEYWORD_SCAN_PAGE_SIZE)), token, tenant);
                support.requireOk(r, "查询审核任务列表");

                List<JsonNode> batch = new ArrayList<>();
                r.data().path("list").forEach(batch::add);
                serverTotal = r.data().path("total").asLong(scannedCount + batch.size());
                if (batch.isEmpty()) {
                    break;
                }
                scannedCount += batch.size();
                batch.sort((a, b) -> doneSortTime(b).compareTo(doneSortTime(a)));

                // 先用基础字段快速过滤；若首批条数不多（<= DONE_KEYWORD_SCAN_PAGE_SIZE 且第 1 页），富化后允许命中项目名/台账编号
                List<Enriched> batchEnriched = enrichAll(batch, token, tenant);
                for (int i = 0; i < batch.size(); i++) {
                    JsonNode t = batch.get(i);
                    Enriched e = batchEnriched.get(i);
                    if (matchesDone(t, e, kw)) {
                        matchedTasks.add(t);
                        matchedEnriched.add(e);
                    }
                }
                if (matchedTasks.size() >= needUpTo || scannedCount >= serverTotal || batch.size() < DONE_KEYWORD_SCAN_PAGE_SIZE) {
                    break;
                }
                if (scanPage == DONE_KEYWORD_MAX_SCAN_PAGES && scannedCount < serverTotal) {
                    scannedLimited = true;
                }
            }
            matchedTotal = matchedTasks.size();
            int from = (pageNo - 1) * effectivePageSize;
            if (from >= matchedTasks.size()) {
                visibleTasks = List.of();
                visibleEnriched = List.of();
            } else {
                int to = Math.min(from + effectivePageSize, matchedTasks.size());
                visibleTasks = matchedTasks.subList(from, to);
                visibleEnriched = matchedEnriched.subList(from, to);
            }
        }

        int totalPages = computeTotalPages(matchedTotal, effectivePageSize);
        if (visibleTasks.isEmpty()) {
            if (serverTotal == 0) {
                return "您名下已办任务共 0 条，当前没有已办任务。\n" + snapshotNote(false);
            }
            if (pageNo > 1 && matchedTotal > 0) {
                return "您名下已办任务共 " + matchedTotal + " 条，第 " + pageNo + " 页已无更多数据（共 "
                        + totalPages + " 页）。\n" + snapshotNote(false);
            }
            return "您名下已办任务共 " + serverTotal + " 条"
                    + (kw.isEmpty() ? "，当前页没有数据。" : "，未在最近已办中找到匹配「" + keyword + "」的任务。")
                    + "\n" + snapshotNote(false);
        }

        boolean hasMore = pageNo < totalPages;
        int startSeq = (pageNo - 1) * effectivePageSize;

        StringBuilder sb = new StringBuilder();
        if (kw.isEmpty()) {
            sb.append("您名下已办任务共 ").append(serverTotal).append(" 条（按办结时间倒序，第 ")
                    .append(pageNo).append("/").append(totalPages).append(" 页，本页 ")
                    .append(visibleTasks.size()).append(" 条");
        } else {
            sb.append("按关键字「").append(keyword).append("」匹配到 ").append(matchedTotal)
                    .append(" 条已办（全部已办 ").append(serverTotal).append(" 条");
            if (scannedLimited) {
                sb.append("，已扫描最近 ").append(DONE_KEYWORD_SCAN_PAGE_SIZE * DONE_KEYWORD_MAX_SCAN_PAGES).append(" 条");
            }
            sb.append("，第 ").append(pageNo).append("/").append(totalPages).append(" 页，本页 ")
                    .append(visibleTasks.size()).append(" 条");
        }
        if (requestedSize != null && requestedSize > DONE_MAX_LIMIT) {
            sb.append("；单页最多返回 ").append(DONE_MAX_LIMIT).append(" 条");
        }
        sb.append("）：\n\n");

        sb.append("| 序号 | 任务名称 | 流程类型 | 审核节点 | 提交人 | 审批结果 | 审批意见 | 办结时间 |\n");
        sb.append("|---|---|---|---|---|---|---|---|\n");
        StringBuilder idxSb = new StringBuilder();
        idxSb.append("\n任务索引（仅供用户后续点名「展开第 N 条 / 某条已办明细」时调用 getReviewDetail(taskId)，回复正文严禁输出 taskId）：");
        for (int i = 0; i < visibleTasks.size(); i++) {
            JsonNode t = visibleTasks.get(i);
            Enriched e = visibleEnriched.get(i);
            String taskId = t.path("id").asText("");
            String title = t.path("title").asText("（无标题）");
            String flowLabel = e.special() ? "特殊流程" : "常规流程";
            String nodeName = firstNonBlank(t.path("nodeName").asText(""), "—");
            String initiator = firstNonBlank(t.path("initiatorName").asText(""), "—");
            String approveLabel = doneApproveLabel(t);
            String opinion = firstNonBlank(t.path("opinion").asText(""), "—");
            String endTime = firstNonBlank(doneSortTime(t), "—");
            int seq = startSeq + i + 1;

            sb.append("| ").append(seq)
                    .append(" | ").append(escapeCell(title))
                    .append(" | ").append(flowLabel)
                    .append(" | ").append(escapeCell(nodeName))
                    .append(" | ").append(escapeCell(initiator))
                    .append(" | ").append(escapeCell(approveLabel))
                    .append(" | ").append(escapeCell(opinion))
                    .append(" | ").append(escapeCell(endTime))
                    .append(" |\n");

            idxSb.append("\n").append(seq).append(". [taskId=").append(taskId).append("] ")
                    .append(title).append("（").append(flowLabel)
                    .append("｜").append(approveLabel)
                    .append("｜").append(endTime).append("）");
        }
        sb.append(idxSb);
        if (hasMore) {
            sb.append("\n分页提示：当前第 ").append(pageNo).append("/").append(totalPages)
                    .append(" 页，还有下一页；用户要求查看下一页/更多已办时，请调用 listReviewTasks(status=\"done\", pageNo=")
                    .append(pageNo + 1).append(", pageSize=").append(effectivePageSize).append(")。");
        }
        sb.append("\n[系统提示：已办查询不在右侧工作台弹窗，请直接在正文中以 Markdown 表格完整呈现上述已返回条目"
                + "（列：序号、任务名称、流程类型、审核节点、提交人、审批结果、审批意见、办结时间），"
                + "注明当前页码与总数，并可用 1 句话提示用户可点名展开某条只读审批轨迹、翻到下一页或按关键字筛选；严禁在正文暴露 taskId。]");
        sb.append("\n").append(snapshotNote(false));

        auditLogger.log(ActionAuditLogger.entry()
                .conversationId(conversationId).userId(uid)
                .tool("listReviewTasks").action("list-done")
                .businessObject("task-page")
                .success(true)
                .detail("total=" + serverTotal + ", matched=" + matchedTotal
                        + ", page=" + pageNo + "/" + totalPages
                        + ", pageSize=" + effectivePageSize + ", returned=" + visibleTasks.size())
                .build());
        return sb.toString();
    }

    private static int normalizePageNo(Integer pageNo) {
        return (pageNo == null || pageNo < 1) ? 1 : pageNo;
    }

    private static int normalizeTodoPageSize(Integer pageSize) {
        if (pageSize == null || pageSize <= 0) {
            return TODO_DEFAULT_PAGE_SIZE;
        }
        return Math.min(pageSize, TODO_MAX_PAGE_SIZE);
    }

    private static int normalizeDoneLimit(Integer limit) {
        if (limit == null || limit <= 0) {
            return DONE_DEFAULT_LIMIT;
        }
        return Math.min(limit, DONE_MAX_LIMIT);
    }

    private static int computeTotalPages(long total, int pageSize) {
        if (total <= 0) {
            return 1;
        }
        return (int) Math.max(1L, (total + pageSize - 1) / pageSize);
    }

    private static String doneSortTime(JsonNode t) {
        String end = normalizeTimeStr(t.path("endTime").asText(""));
        return end.isEmpty() ? normalizeTimeStr(t.path("createTime").asText("")) : end;
    }

    private static String normalizeTimeStr(String raw) {
        if (raw == null || raw.isBlank()) {
            return "";
        }
        String s = raw.trim().replace('T', ' ');
        return s.length() > 19 ? s.substring(0, 19) : s;
    }

    private static String doneApproveLabel(JsonNode t) {
        Integer st = ReviewSupport.intOrNull(t.path("approveStatus"));
        String label = DocLabels.todoApproveStatus(st);
        if (!label.isEmpty()) {
            return label;
        }
        return t.path("partialFlag").asBoolean(false) ? "部分通过" : "已办结";
    }

    private static boolean matchesDone(JsonNode t, Enriched e, String kw) {
        if (t.path("title").asText("").toLowerCase(java.util.Locale.ROOT).contains(kw)
                || t.path("categoryLabel").asText("").toLowerCase(java.util.Locale.ROOT).contains(kw)
                || t.path("initiatorName").asText("").toLowerCase(java.util.Locale.ROOT).contains(kw)
                || t.path("nodeName").asText("").toLowerCase(java.util.Locale.ROOT).contains(kw)
                || t.path("opinion").asText("").toLowerCase(java.util.Locale.ROOT).contains(kw)) {
            return true;
        }
        if (e == null) {
            return false;
        }
        return e.projectName().toLowerCase(java.util.Locale.ROOT).contains(kw)
                || e.docNumber().toLowerCase(java.util.Locale.ROOT).contains(kw);
    }

    private static String escapeCell(String raw) {
        if (raw == null || raw.isBlank()) {
            return "—";
        }
        return raw.trim().replace("\r\n", " ").replace('\n', ' ').replace('\r', ' ').replace("|", "｜");
    }

    private static String snapshotNote(boolean todo) {
        return "[实时快照 " + LocalDateTime.now().format(SNAPSHOT_TS)
                + "｜注意：任务状态可能随时通过右侧工作台快轨或业务主平台变更（不经对话历史），"
                + "本结果仅代表该时刻库内状态。后续新轮次只要用户再问"
                + (todo ? "待办/已办清单或最新状态" : "已办/待办清单或最新状态")
                + "，必须重新调用 listReviewTasks 刷新，严禁复用本历史快照；"
                + "仅当用户直接点名本表某条任务看详情时，才可直接用上方 taskId 调 getReviewDetail。]";
    }

    // ── 快轨 REST 复用的待办采集入口 ──────────────────────────────────────────

    /** 待办行轻量投影（供快轨「下一条高优待审」与剩余数播报） */
    public record TodoItemBrief(String taskId, String title, String flowType, String nodeType,
                                long waitingDays, boolean overdue, String bucketCode, String coverBrief,
                                boolean hasRisk) {
    }

    /**
     * 待办采集快照：payload 恒为 {@code REVIEW_TODO_LIST(version=3)} 结构（空待办为 total=0/items=[]），
     * 新增 {@code pagination} 字段支撑服务端真分页。
     *
     * <p>{@code items} 为当页展示行；{@code facets} 与 {@code overdueCount/specialCount}
     * 恒为全量待办口径（方案 A 下由共享只读库单次聚合计算，不随当页或筛选缩水）。</p>
     */
    public record TodoSnapshot(Map<String, Object> payload, List<TodoItemBrief> items,
                               long serverTotal, long viewTotal, int pageNo, int pageSize,
                               int totalPages, boolean hasMore,
                               int overdueCount, int specialCount,
                               Map<String, Integer> buckets, Map<String, Integer> facets,
                               String initialFilter) {
    }

    /** 兼容入口（快轨/其他服务只取第 1 页待办，不做 keyword/filter 过滤） */
    public TodoSnapshot collectTodoSnapshot(String keyword, String token, Long tenant) {
        return collectTodoSnapshot(HuaxiAuthContext.getCurrentUserIdOrNull(), keyword, null, null, 1,
                TODO_DEFAULT_PAGE_SIZE, token, tenant);
    }

    /** 兼容入口（4 参：默认第 1 页） */
    public TodoSnapshot collectTodoSnapshot(String keyword, String filter, String token, Long tenant) {
        return collectTodoSnapshot(HuaxiAuthContext.getCurrentUserIdOrNull(), keyword, filter, null, 1,
                TODO_DEFAULT_PAGE_SIZE, token, tenant);
    }

    /**
     * 采集当前用户待办并组装 {@code REVIEW_TODO_LIST}（version=3 + pagination）载荷。
     *
     * <p>方案 A 真分页管线：</p>
     * <ol>
     *   <li>常规默认浏览（{@code filter=all && keyword="" && 无自定义排序}）：直接调用主后端
     *       {@code GET /task-center/task/todo-page?pageNo=P&pageSize=S} 拉当页（默认 15 条），
     *       仅对当页并发富化 {@code /doc/ledger/get} 与预审叠加，再用共享只读库单次轻量 SQL 算出全量 6 维
     *       {@code facets} 与 4 桶 {@code buckets}；</li>
     *   <li>带 {@code filter}/{@code keyword}/{@code sort}：优先由共享只读库在全量待办上精准过滤/排序/切片
     *       并计算全量 {@code facets}，再仅对当页行并发富化；无只读库时自动平滑降级为当页 REST 过滤；</li>
     *   <li>{@code payload.pagination} 携带 {@code pageNo/pageSize/total/totalPages/hasMore}，
     *       前后端统一真分页，绝不再拉 100 条大页或发起 100 次并发 RPC。</li>
     * </ol>
     *
     * @throws ReviewSupport.TaskFlowException 主平台 todo-page 不可用
     */
    public TodoSnapshot collectTodoSnapshot(Long userId, String keyword, String filter, String sort,
                                            Integer pageNo, Integer pageSize,
                                            String token, Long tenant) {
        String kwRaw = keyword == null ? "" : keyword.trim();
        String kw = kwRaw.toLowerCase(java.util.Locale.ROOT);
        String effectiveFilter = normalizeFilter(filter);
        String effectiveSort = sort == null ? "" : sort.trim();
        int safePageNo = normalizePageNo(pageNo);
        int safePageSize = normalizeTodoPageSize(pageSize);

        Long resolvedUid = userId != null ? userId : HuaxiAuthContext.getCurrentUserIdOrNull();
        boolean needsCrossPageQuery = !"all".equals(effectiveFilter) || !kw.isEmpty() || !effectiveSort.isEmpty();

        List<JsonNode> pageRawTasks = null;
        long serverTotal = 0L;
        long viewTotal = 0L;
        HuaxiTaskReadRepository.TodoFacetStats fullStats = null;
        boolean usedDbFilteredPage = false;

        if (needsCrossPageQuery && taskReadRepository != null && resolvedUid != null) {
            try {
                HuaxiTaskReadRepository.FilteredTodoPage dbPage = taskReadRepository.queryFilteredTodoPage(
                        resolvedUid, tenant, effectiveFilter, kwRaw, effectiveSort, safePageNo, safePageSize);
                pageRawTasks = dbPage.rows().stream().map(this::toTaskJsonNode).toList();
                fullStats = dbPage.stats();
                serverTotal = fullStats.total();
                viewTotal = dbPage.matchedTotal();
                usedDbFilteredPage = true;
            } catch (Exception e) {
                log.warn("[review] 共享只读库跨页筛选查询失败，降级走 todo-page 当页 REST：{}", e.getMessage());
            }
        }

        if (!usedDbFilteredPage) {
            RestActionClient.ActionResult r = restActionClient.get(
                    "/task-center/task/todo-page",
                    ReviewSupport.query("pageNo", String.valueOf(safePageNo),
                            "pageSize", String.valueOf(safePageSize)), token, tenant);
            support.requireOk(r, "查询审核任务列表");

            List<JsonNode> fetched = new ArrayList<>();
            r.data().path("list").forEach(fetched::add);
            pageRawTasks = fetched;
            serverTotal = r.data().path("total").asLong(fetched.size());
            viewTotal = serverTotal;

            if (taskReadRepository != null && resolvedUid != null) {
                try {
                    fullStats = taskReadRepository.computeUserTodoStats(resolvedUid, tenant);
                } catch (Exception e) {
                    log.warn("[review] 共享只读库计算全量 facets 失败，降级使用当页统计：{}", e.getMessage());
                }
            }
        }

        // 仅对当页（最多 15~30 条）并发富化 /doc/ledger/get，彻底消除 100 次并发 RPC 风暴
        List<Enriched> enriched = enrichAll(pageRawTasks, token, tenant);
        List<Item> pageItems = buildItems(pageRawTasks, enriched, usedDbFilteredPage);

        Map<String, ReviewPrecheckViewAssembler.TodoRowView> precheckByTask = new LinkedHashMap<>();
        Map<String, Integer> pageBuckets = ReviewPrecheckViewAssembler.emptyBuckets();
        if (!pageItems.isEmpty()) {
            ReviewPrecheckViewAssembler.TodoPrecheck precheck = precheckAssembler.attachTodoPrecheck(pageItems.stream()
                    .map(it -> new ReviewPrecheckViewAssembler.TodoRow(it.taskId(), it.ledgerId(),
                            it.flowType(), it.partialFlag(), it.waitingDays()))
                    .toList(), token, tenant);
            pageBuckets = precheck.buckets();
            for (ReviewPrecheckViewAssembler.TodoRowView row : precheck.rows()) {
                precheckByTask.put(row.taskId(), row);
            }
        }

        Map<String, Integer> pageFacets = computeFacets(pageItems, precheckByTask);
        Map<String, Integer> facets;
        Map<String, Integer> buckets;
        if (fullStats != null) {
            facets = new LinkedHashMap<>(fullStats.facets());
            buckets = new LinkedHashMap<>(fullStats.buckets());
            if (!usedDbFilteredPage && serverTotal > 0 && fullStats.total() == 0) {
                // 防御：例如 H2 测试环境库表为空但 REST 返回了 mock 数据时，回退使用当页口径
                facets = pageFacets;
                facets.put("all", (int) Math.max(serverTotal, pageItems.size()));
                buckets = pageBuckets;
            }
        } else {
            facets = pageFacets;
            if (!usedDbFilteredPage && serverTotal > pageItems.size()) {
                facets.put("all", (int) serverTotal);
            }
            buckets = pageBuckets;
        }

        List<Item> visible;
        if (usedDbFilteredPage) {
            visible = pageItems;
        } else {
            visible = new ArrayList<>();
            for (Item it : pageItems) {
                if (!matchesKeyword(it, kw)) {
                    continue;
                }
                if (!matchesFilter(it, precheckByTask.get(it.taskId()), effectiveFilter)) {
                    continue;
                }
                visible.add(it);
            }
            if (needsCrossPageQuery) {
                viewTotal = visible.size();
            }
        }

        int totalPages = computeTotalPages(viewTotal, safePageSize);
        boolean hasMore = safePageNo < totalPages;
        int overdueCount = facets.getOrDefault("overdue", 0);
        int specialCount = facets.getOrDefault("special", 0);

        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("version", 3);
        Map<String, Object> summary = new LinkedHashMap<>();
        summary.put("total", facets.getOrDefault("all", (int) serverTotal));
        summary.put("overdueCount", overdueCount);
        summary.put("specialCount", specialCount);
        summary.put("initialFilter", effectiveFilter);
        summary.put("buckets", buckets);
        summary.put("facets", facets);
        payload.put("summary", summary);

        Map<String, Object> pagination = new LinkedHashMap<>();
        pagination.put("pageNo", safePageNo);
        pagination.put("pageSize", safePageSize);
        pagination.put("total", viewTotal);
        pagination.put("totalPages", totalPages);
        pagination.put("hasMore", hasMore);
        payload.put("pagination", pagination);

        payload.put("items", visible.stream().map(it -> it.toMap(precheckByTask.get(it.taskId()))).toList());

        List<TodoItemBrief> briefs = new ArrayList<>(visible.size());
        for (Item it : visible) {
            ReviewPrecheckViewAssembler.TodoRowView view = precheckByTask.get(it.taskId());
            briefs.add(new TodoItemBrief(it.taskId(), it.title(), it.flowType(), it.nodeType(),
                    it.waitingDays(), it.overdue(),
                    view == null ? "" : view.bucketCode(),
                    view == null ? "" : view.coverBrief(),
                    hasRisk(view)));
        }
        return new TodoSnapshot(payload, List.copyOf(briefs), serverTotal, viewTotal,
                safePageNo, safePageSize, totalPages, hasMore,
                overdueCount, specialCount, buckets, facets, effectiveFilter);
    }

    private JsonNode toTaskJsonNode(HuaxiTaskReadRepository.UserTaskRow row) {
        ObjectNode n = mapper.createObjectNode();
        n.put("id", row.taskId());
        n.put("instanceId", row.instanceId());
        n.put("businessId", row.businessId());
        n.put("nodeType", row.nodeType());
        n.put("title", row.title());
        n.put("category", row.category());
        n.put("categoryLabel", row.categoryLabel());
        if (row.approveStatus() != null) {
            n.put("approveStatus", row.approveStatus());
        }
        n.put("partialFlag", row.partialFlag());
        n.put("priority", row.priority());
        n.put("initiatorName", row.initiatorName());
        n.put("createTime", row.createTime());
        n.put("nodeName", row.nodeName());
        return n;
    }

    /** filter 白名单归一：合法值原样返回，空值/非法值静默降级 {@code all} */
    private static String normalizeFilter(String filter) {
        String f = filter == null ? "" : filter.trim().toLowerCase(java.util.Locale.ROOT);
        return switch (f) {
            case "risk", "resubmit", "overdue", "special", "unprechecked" -> f;
            default -> "all";
        };
    }

    /** 筛选维度中文标签（LLM 正文使用） */
    private static String filterLabel(String filter) {
        return switch (filter == null ? "all" : filter) {
            case "risk" -> "检出风险";
            case "resubmit" -> "二次重提";
            case "overdue" -> "超期";
            case "special" -> "特殊流程";
            case "unprechecked" -> "待预审";
            default -> "全部";
        };
    }

    /**
     * 非互斥六维真实统计（全量待办口径，同一任务可同时计入多项）：
     * {@code risk=黄+红>0}、{@code resubmit=tags 含「二次重提」}、{@code overdue=超期或等待≥7 天}、
     * {@code special=特殊流程}、{@code unprechecked=预审未完成}；{@code all} 为全量待办总数。
     */
    private static Map<String, Integer> computeFacets(List<Item> items,
                                                      Map<String, ReviewPrecheckViewAssembler.TodoRowView> precheckByTask) {
        int risk = 0;
        int resubmit = 0;
        int overdue = 0;
        int special = 0;
        int unprechecked = 0;
        for (Item it : items) {
            ReviewPrecheckViewAssembler.TodoRowView view = precheckByTask.get(it.taskId());
            if (hasRisk(view)) {
                risk++;
            }
            if (view != null && view.tags().contains("二次重提")) {
                resubmit++;
            }
            if (it.overdue() || it.waitingDays() >= 7) {
                overdue++;
            }
            if ("special".equals(it.flowType())) {
                special++;
            }
            if (view == null || !"DONE".equals(view.precheckStatus())) {
                unprechecked++;
            }
        }
        Map<String, Integer> facets = new LinkedHashMap<>();
        facets.put("all", items.size());
        facets.put("risk", risk);
        facets.put("resubmit", resubmit);
        facets.put("overdue", overdue);
        facets.put("special", special);
        facets.put("unprechecked", unprechecked);
        return facets;
    }

    /** 风险口径：黄/红任一 > 0（未预审行恒 false） */
    private static boolean hasRisk(ReviewPrecheckViewAssembler.TodoRowView view) {
        return view != null && (view.yellowCount() + view.redCount()) > 0;
    }

    /** 当前视图过滤：filter 维度（all 恒通过） */
    private static boolean matchesFilter(Item it, ReviewPrecheckViewAssembler.TodoRowView view, String filter) {
        return switch (filter) {
            case "risk" -> hasRisk(view);
            case "resubmit" -> view != null && view.tags().contains("二次重提");
            case "overdue" -> it.overdue() || it.waitingDays() >= 7;
            case "special" -> "special".equals(it.flowType());
            case "unprechecked" -> view == null || !"DONE".equals(view.precheckStatus());
            default -> true;
        };
    }

    /** 关键字匹配（富化后生效）：标题 / 项目名 / 台账编号 / 提交人 */
    private static boolean matchesKeyword(Item it, String kw) {
        if (kw.isEmpty()) {
            return true;
        }
        return it.title().toLowerCase(java.util.Locale.ROOT).contains(kw)
                || it.projectName().toLowerCase(java.util.Locale.ROOT).contains(kw)
                || it.docNumber().toLowerCase(java.util.Locale.ROOT).contains(kw)
                || it.initiatorName().toLowerCase(java.util.Locale.ROOT).contains(kw);
    }

    /** 行投影；preserveOrder=true 时保持跨页查询顺序，否则按等待时长倒序（最久未处理的排最前） */
    private List<Item> buildItems(List<JsonNode> tasks, List<Enriched> enriched, boolean preserveOrder) {
        List<Item> items = new ArrayList<>();
        for (int i = 0; i < tasks.size(); i++) {
            JsonNode t = tasks.get(i);
            Enriched e = enriched.get(i);
            String createTime = t.path("createTime").asText("");
            long waitingDays = waitingDays(createTime);
            boolean overdue = waitingDays >= 7;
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
                    t.path("priority").asText(""),
                    t.path("businessId").asText(""),
                    t.path("partialFlag").asBoolean(false),
                    e.projectName(),
                    e.docNumber(),
                    e.stageName(),
                    t.path("nodeName").asText("")
            ));
        }
        if (!preserveOrder) {
            // 等待时长倒序（最久未处理的排最前）
            items.sort((a, b) -> Long.compare(b.waitingDays, a.waitingDays));
        }
        return items;
    }

    /** 台账富化结果（一次 /doc/ledger/get 同时取特殊流程/状态标签与高辨识业务字段） */
    private record Enriched(boolean special, String ledgerStatusLabel,
                            String projectName, String docNumber, String stageName) {

        static Enriched empty() {
            return new Enriched(false, "", "", "", "");
        }
    }

    private record Item(String taskId, String title, String categoryLabel, String flowType,
                        String initiatorName, String createTime, long waitingDays, boolean overdue,
                        String nodeType, String ledgerStatusLabel, String priority,
                        String ledgerId, boolean partialFlag,
                        String projectName, String docNumber, String stageName, String nodeName) {

        /**
         * v1/v2 字段全量保留（历史 version=1/2 消息向后兼容）；v3 追加高辨识业务字段与
         * 非互斥多维统计所需的 {@code hasRisk} / 中文拟办标签，未预审行恒为空值/false。
         */
        Map<String, Object> toMap(ReviewPrecheckViewAssembler.TodoRowView precheck) {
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
            // v3 行富化：全部来自既有 /doc/ledger/get 与 todo-page 行，零新增 RPC
            m.put("projectName", projectName);
            m.put("docNumber", docNumber);
            m.put("stageName", stageName);
            m.put("nodeName", nodeName);
            m.put("partialFlag", partialFlag);
            if (precheck != null) {
                m.put("ledgerId", precheck.ledgerId().isBlank() ? ledgerId : precheck.ledgerId());
                m.put("bucketCode", precheck.bucketCode());
                m.put("tags", precheck.tags());
                m.put("precheckStatus", precheck.precheckStatus());
                m.put("doneEntries", precheck.doneEntries());
                m.put("totalEntries", precheck.totalEntries());
                m.put("greenCount", precheck.greenCount());
                m.put("yellowCount", precheck.yellowCount());
                m.put("redCount", precheck.redCount());
                m.put("coverBrief", precheck.coverBrief());
            }
            String status = precheck == null ? "NONE" : precheck.precheckStatus();
            String overallAction = precheck == null ? "" : precheck.overallAction();
            boolean done = "DONE".equals(status);
            m.put("hasRisk", hasRisk(precheck));
            m.put("overallAction", done ? overallAction : "");
            m.put("overallActionLabel", done
                    ? PrecheckSummaryAggregator.overallActionLabel(overallAction) : "");
            return m;
        }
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
                    out.add(Enriched.empty());
                }
            }
        } finally {
            pool.shutdownNow();
        }
        return out;
    }

    private Enriched enrichOne(String ledgerId, String token, Long tenantId) {
        if (ledgerId == null || ledgerId.isBlank()) {
            return Enriched.empty();
        }
        try {
            RestActionClient.ActionResult r = restActionClient.get(
                    "/doc/ledger/get", Map.of("id", ledgerId), token, tenantId);
            if (!r.success() || r.data() == null) {
                return Enriched.empty();
            }
            JsonNode data = r.data();
            JsonNode special = data.path("isSpecial");
            boolean isSpecial = special.isBoolean() ? special.asBoolean() : special.asInt(0) == 1;
            return new Enriched(isSpecial,
                    DocLabels.ledgerStatus(ReviewSupport.intOrNull(data.path("status"))),
                    data.path("projectName").asText(""),
                    data.path("docNumber").asText(""),
                    // 阶段名兜底：stageName 空才取 phaseName，均空为空串（不做无谓拼接）
                    firstNonBlank(data.path("stageName").asText(""), data.path("phaseName").asText("")));
        } catch (Exception e) {
            return Enriched.empty();
        }
    }

    private static String firstNonBlank(String a, String b) {
        return a != null && !a.isBlank() ? a : (b == null ? "" : b);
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
