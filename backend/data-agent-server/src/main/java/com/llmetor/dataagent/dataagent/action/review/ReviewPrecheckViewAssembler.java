package com.llmetor.dataagent.dataagent.action.review;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.llmetor.dataagent.dataagent.action.RestActionClient;
import com.llmetor.dataagent.dataagent.action.fill.FillContextSupport;
import com.llmetor.dataagent.dataagent.action.task.DocLabels;
import com.llmetor.dataagent.dataagent.review.precheck.PrecheckOnDemandService;
import com.llmetor.dataagent.dataagent.review.precheck.PrecheckSummaryAggregator;
import com.llmetor.dataagent.dataagent.review.precheck.cache.PrecheckCacheStore;
import com.llmetor.dataagent.dataagent.review.precheck.cache.PrecheckEntryResult;
import com.llmetor.dataagent.dataagent.review.precheck.cache.PrecheckSummaryRecord;
import com.llmetor.dataagent.dataagent.review.precheck.queue.PrecheckJob;
import com.llmetor.dataagent.dataagent.review.precheck.queue.PrecheckJobStore;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 预审视图公共装配器（块 2）：把引擎落库的分桶汇总与条目缓存，翻译成前端驾驶舱/体检单载荷。
 *
 * <p>两个能力：</p>
 * <ul>
 *   <li>{@link #attachTodoPrecheck}：待办列表卡批量叠加四桶互斥主桶 + 多标签 + 速报（一次批量查库，绝无 N+1）；</li>
 *   <li>{@link #buildPrecheckDetail}：详情卡红黄绿体检单（focus/normal 分层、PM/非 PM 拟办分流、
 *       按需入队、特殊流程推荐审批人与部门清单），并给出 nodes 灯色注入映射。</li>
 * </ul>
 *
 * <p>容错口径：任何单条/单段失败只降级为空值或空数组，绝不阻断卡片返回
 * （按需入队异常由 {@link PrecheckOnDemandService} 内部隔离；推荐人与部门清单本地兜底）。</p>
 */
@Slf4j
@Component
public class ReviewPrecheckViewAssembler {

    /** 超期口径：待办等待天数 ≥ 7 天（与 ListReviewTasksTool 既有 overdue 判定一致） */
    private static final long OVERDUE_DAYS = 7;

    /** 推荐审批人透出上限（与 open_review_workbench 一致） */
    private static final int RECOMMEND_CAP = 5;

    /** 部门清单透出上限（防 payload 膨胀） */
    private static final int DEPT_CAP = 30;

    private static final String STATUS_QUEUED = PrecheckJob.STATUS_QUEUED;
    private static final String STATUS_RUNNING = PrecheckJob.STATUS_RUNNING;
    private static final String STATUS_DONE = PrecheckJob.STATUS_DONE;
    private static final String STATUS_PARTIAL_DONE = PrecheckJob.STATUS_PARTIAL_DONE;
    private static final String STATUS_FAILED = PrecheckJob.STATUS_FAILED;
    private static final String STATUS_CANCELLED = PrecheckJob.STATUS_CANCELLED;

    private static final String COLOR_GREEN = "GREEN";
    private static final String COLOR_YELLOW = "YELLOW";
    private static final String COLOR_RED = "RED";

    private static final String ACTION_APPROVE = "approve";
    private static final String ACTION_PARTIAL = "partial";
    private static final String ACTION_REJECT = "reject";

    /** 未命中预审缓存的待审行兜底话术（黄灯降级占位，杜绝「待审 N 项但 0/0/0」） */
    public static final String PRECHECK_MISSING_EVIDENCE = "该条目暂未命中预审缓存，请人工核对原件";

    /** 历史 cover_brief 里的英文拟办枚举（含无空格变体「拟办MANUAL_ONLY」），读取时实时清洗为中文 */
    private static final Pattern LEGACY_ACTION_ENUM =
            Pattern.compile("\\b(PARTIAL_APPROVE|MANUAL_ONLY|APPROVE)\\b");

    private final PrecheckCacheStore cacheStore;
    private final PrecheckJobStore jobStore;
    private final PrecheckOnDemandService onDemandService;
    private final RestActionClient restActionClient;
    private final FillContextSupport fillSupport;
    private final ObjectMapper objectMapper;

    public ReviewPrecheckViewAssembler(PrecheckCacheStore cacheStore,
                                       PrecheckJobStore jobStore,
                                       PrecheckOnDemandService onDemandService,
                                       RestActionClient restActionClient,
                                       FillContextSupport fillSupport,
                                       ObjectMapper objectMapper) {
        this.cacheStore = cacheStore;
        this.jobStore = jobStore;
        this.onDemandService = onDemandService;
        this.restActionClient = restActionClient;
        this.fillSupport = fillSupport;
        this.objectMapper = objectMapper != null ? objectMapper : new ObjectMapper();
    }

    // ────────────────────────── A. 待办分桶装配 ──────────────────────────

    /** 待办行分桶所需的最小事实（由 todo-page 行投影；ID 一律字符串防 19 位雪花精度丢失） */
    public record TodoRow(String taskId, String ledgerId, String flowType,
                          boolean partialFlag, long waitingDays) {

        boolean special() {
            return "special".equals(flowType);
        }
    }

    /** 单行预审叠加视图（全部字段均为前端可直接渲染的扁平值） */
    public record TodoRowView(String taskId, String ledgerId, String bucketCode, List<String> tags,
                              String precheckStatus, int doneEntries, int totalEntries,
                              int greenCount, int yellowCount, int redCount, String coverBrief,
                              String overallAction) {
    }

    /** 待办批量装配结果：rows 按 waitingDays 倒序（桶内排序口径），buckets 四桶缺桶补 0 */
    public record TodoPrecheck(List<TodoRowView> rows, Map<String, Integer> buckets) {
    }

    /**
     * 待办列表批量叠加预审分桶与速报。
     *
     * <p>严格一次 {@code findSummariesByTaskIds} + 一次 {@code findLatestByTaskIds}，
     * 严禁在行循环内单条查库（56 条待办也不产生 N+1）。</p>
     */
    public TodoPrecheck attachTodoPrecheck(List<TodoRow> rows, String token, Long tenant) {
        List<TodoRow> ordered = new ArrayList<>(rows == null ? List.of() : rows);
        ordered.removeIf(r -> r == null || r.taskId() == null || r.taskId().isBlank());
        // 桶内排序：等待时长倒序（与既有列表排序一致，稳定排序不打乱同等待天数行）
        ordered.sort(Comparator.comparingLong(TodoRow::waitingDays).reversed());

        List<String> taskIds = ordered.stream().map(TodoRow::taskId).toList();
        Map<String, PrecheckSummaryRecord> summaries;
        Map<String, PrecheckJob> jobs;
        try {
            summaries = cacheStore.findSummariesByTaskIds(taskIds);
            jobs = jobStore.findLatestByTaskIds(taskIds);
        } catch (Exception e) {
            // 预审缓存不可用时不阻断待办列表：全部按数据事实兜底归桶
            log.warn("[review-precheck] 待办预审批量查询失败（降级为服务端兜底分桶）: {}", e.getMessage());
            summaries = Map.of();
            jobs = Map.of();
        }

        Map<String, Integer> buckets = emptyBuckets();
        List<TodoRowView> views = new ArrayList<>(ordered.size());
        for (TodoRow row : ordered) {
            PrecheckSummaryRecord summary = summaries.get(row.taskId());
            PrecheckJob job = jobs.get(row.taskId());
            String bucket = resolveBucket(summary, row);
            buckets.merge(bucket, 1, Integer::sum);
            String status = todoPrecheckStatus(summary, job);
            views.add(new TodoRowView(
                    row.taskId(),
                    firstNonBlank(row.ledgerId(), summary == null ? "" : summary.getLedgerId()),
                    bucket,
                    resolveTags(summary, row),
                    status,
                    job == null ? 0 : intOrZero(job.getDoneEntries()),
                    job == null ? 0 : intOrZero(job.getTotalEntries()),
                    summary == null ? 0 : summary.getGreenCount(),
                    summary == null ? 0 : summary.getYellowCount(),
                    summary == null ? 0 : summary.getRedCount(),
                    summary == null ? "" : sanitizeCoverBrief(summary.getCoverBrief()),
                    // 拟办枚举原值仅在完成态透出（块 2 行富化），中文标签由调用方经 overallActionLabel 映射
                    STATUS_DONE.equals(status) && summary != null ? nullToEmpty(summary.getOverallAction()) : ""));
        }
        return new TodoPrecheck(List.copyOf(views), buckets);
    }

    /** 四桶有序初值（缺桶补 0，前端可直接渲染） */
    public static Map<String, Integer> emptyBuckets() {
        Map<String, Integer> buckets = new LinkedHashMap<>();
        buckets.put(PrecheckSummaryAggregator.BUCKET_P1_RESUBMIT, 0);
        buckets.put(PrecheckSummaryAggregator.BUCKET_P2_OVERDUE, 0);
        buckets.put(PrecheckSummaryAggregator.BUCKET_P3_SPECIAL, 0);
        buckets.put(PrecheckSummaryAggregator.BUCKET_P4_NORMAL, 0);
        return buckets;
    }

    /**
     * 互斥主桶：优先 summary.bucket_code；无缓存时按同优先级兜底
     * （重提 &gt; 超期 ≥7 天 &gt; 特殊流程 &gt; 常规），保证四桶之和严格等于总数。
     */
    private String resolveBucket(PrecheckSummaryRecord summary, TodoRow row) {
        if (summary != null) {
            String cached = nullToEmpty(summary.getBucketCode()).trim();
            if (isKnownBucket(cached)) {
                return cached;
            }
        }
        if (row.partialFlag()) {
            return PrecheckSummaryAggregator.BUCKET_P1_RESUBMIT;
        }
        if (row.waitingDays() >= OVERDUE_DAYS) {
            return PrecheckSummaryAggregator.BUCKET_P2_OVERDUE;
        }
        if (row.special()) {
            return PrecheckSummaryAggregator.BUCKET_P3_SPECIAL;
        }
        return PrecheckSummaryAggregator.BUCKET_P4_NORMAL;
    }

    private static boolean isKnownBucket(String bucket) {
        return PrecheckSummaryAggregator.BUCKET_P1_RESUBMIT.equals(bucket)
                || PrecheckSummaryAggregator.BUCKET_P2_OVERDUE.equals(bucket)
                || PrecheckSummaryAggregator.BUCKET_P3_SPECIAL.equals(bucket)
                || PrecheckSummaryAggregator.BUCKET_P4_NORMAL.equals(bucket);
    }

    /** 多标签叠加（不与主桶互斥）：缓存标签 + 本次可观测的数据事实 */
    private List<String> resolveTags(PrecheckSummaryRecord summary, TodoRow row) {
        Set<String> tags = new LinkedHashSet<>(parseStringList(summary == null ? null : summary.getTagsJson()));
        if (row.partialFlag()) {
            tags.add("二次重提");
        }
        if (row.waitingDays() >= OVERDUE_DAYS) {
            tags.add("超期");
        }
        if (row.special()) {
            tags.add("特殊流程");
        }
        if (row.partialFlag() && summary != null && summary.getRedCount() > 0) {
            tags.add("未补齐");
        }
        return List.copyOf(tags);
    }

    /**
     * 待办卡状态口径（防伪 DONE，块 1）：仅当 summary 可信（有红黄绿计数或条目缓存 ID）才返回 DONE；
     * 历史脏数据（Job 终态完成但 summary 缺失 / 计数全 0 且无条目缓存）一律降级为 NONE，
     * 绝不出现「AI 已预审 + ✨ —」；存在活跃 Job 时透出 QUEUED / RUNNING 真实进度。
     */
    private static String todoPrecheckStatus(PrecheckSummaryRecord summary, PrecheckJob job) {
        if (hasReliableSummary(summary)) {
            return STATUS_DONE;
        }
        String status = job == null ? "" : nullToEmpty(job.getStatus());
        if (STATUS_QUEUED.equals(status) || STATUS_RUNNING.equals(status)) {
            return status;
        }
        return "NONE";
    }

    // ────────────────────────── B. 详情体检单装配 ──────────────────────────

    /** 详情装配结果：precheck 载荷 + entryId→灯色（供既有 nodes[].items[] 注入） */
    public record DetailView(Map<String, Object> precheck, Map<String, String> lightColorByEntry) {
    }

    /**
     * 单条目最原始业务字段快照（块 3）：由 {@code pm-opinion/list} 待审行优先、台账
     * {@code header.nodeGroups} 归档行兜底合并而成，供 focusItems/normalItems 两数组无差别透出。
     *
     * <p>字段全部为字符串，缺失统一空串（前端按空值隐藏，不做二次拼凑）。</p>
     */
    public record RawEntry(String groupName, String categoryCode, String fileName, String fileUrl,
                           String extraAttachmentName, String extraAttachmentUrl, String summary,
                           String provider, String providerTime, String remark, String lastPmOpinion) {

        public static RawEntry empty() {
            return new RawEntry("", "", "", "", "", "", "", "", "", "", "");
        }
    }

    /**
     * 详情卡预审体检单装配（旧签名兼容：无原始条目上下文，仅透出缓存与待审行字段）。
     *
     * @param task        已归属校验的任务引用（docLedger=true 才可能触发按需入队）
     * @param header      台账头（取 projectId/phaseId 供推荐审批人）
     * @param gates       我的审核角色门控（PM 逐条 vs 部门/领导总意见）
     * @param pendingRows 本节点待审行（pm-opinion/list 原序，行号即展示序）
     * @param lastInNode  是否本节点最后一位审核人（特殊流程推荐下级审批人的前提）
     */
    public DetailView buildPrecheckDetail(ReviewSupport.ReviewTaskRef task, JsonNode header,
                                          ReviewSupport.RoleGates gates, List<JsonNode> pendingRows,
                                          boolean lastInNode, String token, Long tenant) {
        return buildPrecheckDetail(task, header, gates, pendingRows, Map.of(), lastInNode, token, tenant);
    }

    /**
     * 详情卡预审体检单装配（块 3 完整签名）。
     *
     * @param rawEntries 按 entryId 索引的最原始条目字段快照（空 Map 时各原始字段透出空串）
     */
    public DetailView buildPrecheckDetail(ReviewSupport.ReviewTaskRef task, JsonNode header,
                                          ReviewSupport.RoleGates gates, List<JsonNode> pendingRows,
                                          Map<String, RawEntry> rawEntries,
                                          boolean lastInNode, String token, Long tenant) {
        Map<String, RawEntry> rawEntryMap = rawEntries == null ? Map.of() : rawEntries;
        String taskId = task.taskId();
        PrecheckSummaryRecord summary = null;
        PrecheckJob job = null;
        try {
            summary = cacheStore.findSummary(taskId).orElse(null);
            job = jobStore.findLatestByTaskIds(List.of(taskId)).get(taskId);
        } catch (Exception e) {
            // 缓存不可用：降级为无预审（详情卡其余内容照常返回）
            log.warn("[review-precheck] 读取预审缓存失败（降级为无预审） task={} err={}", taskId, e.getMessage());
        }

        // 按需入队：无缓存且无活跃 Job 且为资料台账 → 补 ON_DEMAND（异常安全，绝不阻塞详情卡）
        boolean enqueued = false;
        if (summary == null && !isActive(job) && task.docLedger()) {
            var triggered = onDemandService.ensureEnqueued(taskId, task.ledgerId(), task.instanceId());
            if (triggered.isPresent()) {
                job = triggered.get();
                enqueued = true;
            }
        }

        List<PrecheckEntryResult> entries = List.of();
        if (summary != null) {
            try {
                entries = cacheStore.findEntriesByIds(parseIds(summary.getEntryCacheIdsJson()));
            } catch (Exception e) {
                log.warn("[review-precheck] 条目缓存批量查询失败（降级为空体检单） task={} err={}",
                        taskId, e.getMessage());
            }
        }

        List<Map<String, Object>> focusItems = new ArrayList<>();
        List<Map<String, Object>> normalItems = new ArrayList<>();
        Map<String, String> lightColorByEntry = new LinkedHashMap<>();
        List<Integer> redRowNos = new ArrayList<>();
        int degradedCount = 0;

        Map<String, JsonNode> rowByEntry = indexPendingRows(pendingRows);
        Map<String, Integer> rowNoByEntry = rowNos(pendingRows);

        for (PrecheckEntryResult entry : entries) {
            String entryId = nullToEmpty(entry.getEntryId());
            JsonNode row = rowByEntry.get(entryId);
            int rowNo = rowNoByEntry.getOrDefault(entryId, 0);
            // 孤儿缓存条目直接丢弃（entryId 未命中当前待审行，多为重提后同类别遗留旧条目）：
            // 不渲染、不计数、不注入灯色，体检单口径与待审清单严格一致，杜绝与真实待审行
            // 并排呈现同文案红灯卡的误导（提交/判定前端本就只认 rowNo>0，无功能损失）
            if (row == null) {
                log.info("[review-precheck] 丢弃孤儿缓存条目 task={} entryId={} category={}",
                        taskId, entryId, entry.getCategoryName());
                continue;
            }
            String color = upper(entry.getLightColor());
            boolean returned = isReturned(row);
            int notApplicable = intOrElse(ReviewSupport.intOrNull(row.path("notApplicable")),
                    isVacant(entry) ? 1 : 0);

            if (COLOR_RED.equals(color)) {
                redRowNos.add(rowNo);
            }
            if ("DEGRADED".equals(upper(entry.getStatus()))) {
                degradedCount++;
            }
            if (!color.isEmpty()) {
                lightColorByEntry.put(entryId, color);
            }

            // 分层：RED/YELLOW/上次退回项置顶展开；其余正常绿灯折叠（两数组共用同一套字段构造）
            boolean focus = !(COLOR_GREEN.equals(color) && !returned);
            Map<String, Object> item = buildPrecheckItem(entry, row, rawEntryMap.get(entryId),
                    rowNo, color, returned, notApplicable);
            if (focus) {
                focusItems.add(item);
            } else {
                normalItems.add(item);
            }
        }

        // 块1：条目对齐守恒 —— 未命中预审缓存的待审行按黄灯降级补入 focusItems，
        // 杜绝「待审 N 项但正常 0 预警 0 异常 0 / 抽屉精修 0 项」（仅在已有 summary 时对齐）
        if (summary != null) {
            for (String pendingKey : unmatchedRowKeys(pendingRowKeys(pendingRows), cachedEntryIds(entries))) {
                focusItems.add(buildMissingCacheItem(rowByEntry.get(pendingKey), pendingKey,
                        rowNoByEntry.getOrDefault(pendingKey, 0),
                        rawEntryMap.getOrDefault(pendingKey, RawEntry.empty())));
            }
        }

        sortFocusItems(focusItems);
        normalItems.sort(Comparator.comparingInt(it -> (Integer) it.get("rowNo")));

        // 块1：计数以实际渲染的体检单条目重算，保证 DONE/PARTIAL_DONE 态恒满足
        // totalEntries == green + yellow + red == focusItems.size() + normalItems.size()
        int greenCount = 0;
        int yellowCount = 0;
        int redCount = 0;
        int totalEntries = job == null ? 0 : intOrZero(job.getTotalEntries());
        if (summary != null) {
            ColorTally tally = tallyColors(focusItems, normalItems);
            greenCount = tally.green();
            yellowCount = tally.yellow();
            redCount = tally.red();
            totalEntries = tally.total();
        }
        // 详情口径可信判定：有红黄绿计数或已载入条目缓存行；历史「终态完成但汇总全 0 且无条目」不可信
        boolean summaryUsable = summary != null && (coloredCount(summary) > 0 || !entries.isEmpty());

        // 渐进亮灯（3A）：尚未出整单 summary 时（RUNNING / FAILED 且 doneEntries > 0），
        // 从条目缓存按 ledgerId 拉回本轮已落库的结果，让右侧文件列表逐条渐进亮灯（绝不阻塞或伪造）
        List<Map<String, Object>> partialItems = collectPartialEntries(
                task, job, summaryUsable, rowByEntry, rowNoByEntry, rawEntryMap, lightColorByEntry);

        // 角色拟办分流：PM 逐条判定口径 vs 部门/领导总意见口径
        String overallAction = "";
        String overallOpinion = "";
        if (summary != null) {
            boolean pm = gates != null && gates.pmOpinion();
            if (pm) {
                boolean anyFail = focusItems.stream().anyMatch(it -> Boolean.FALSE.equals(it.get("defaultPass")))
                        || normalItems.stream().anyMatch(it -> Boolean.FALSE.equals(it.get("defaultPass")));
                overallAction = anyFail ? ACTION_PARTIAL : ACTION_APPROVE;
                overallOpinion = anyFail ? "部分通过。" : "通过。";
            } else if (redCount > 0) {
                overallAction = ACTION_REJECT;
                overallOpinion = rejectOpinion(redCount, redRowNos);
            } else {
                overallAction = ACTION_APPROVE;
                overallOpinion = "通过。";
            }
        }

        // 特殊流程末位推荐下级审批人：预审未完成或改判通过时也提供推荐人选，确保纯人工直审可直接选人
        List<Map<String, Object>> recommendedApprovers = new ArrayList<>();
        String projectId = header == null ? "" : header.path("projectId").asText("");
        String phaseId = header == null ? "" : header.path("phaseId").asText("");
        if (lastInNode && task.isSpecial() && !projectId.isBlank() && !phaseId.isBlank()) {
            recommendedApprovers = recommendApprovers(projectId, phaseId, token, tenant);
        }

        String status = detailStatus(job, summaryUsable, enqueued);
        Map<String, Object> precheck = new LinkedHashMap<>();
        precheck.put("status", status);
        if (STATUS_FAILED.equals(status) && job != null) {
            precheck.put("errorMessage", sanitizeErrorMessage(job.getErrorMessage()));
        }
        precheck.put("doneEntries", job == null ? 0 : intOrZero(job.getDoneEntries()));
        precheck.put("totalEntries", totalEntries);
        precheck.put("greenCount", greenCount);
        precheck.put("yellowCount", yellowCount);
        precheck.put("redCount", redCount);
        precheck.put("degradedCount", degradedCount);
        precheck.put("defaultOverallAction", overallAction);
        precheck.put("defaultOverallOpinion", overallOpinion);
        precheck.put("recommendedApprovers", recommendedApprovers);
        // 部门清单仅完成态需要（选人抽屉）；排队/执行中改由前端按需直调 /api/review/coaudit/depts，避免轮询重拉
        precheck.put("depts", summary == null ? List.of() : loadDepts(token, tenant));
        precheck.put("focusItems", focusItems);
        precheck.put("normalItems", normalItems);
        precheck.put("partialItems", partialItems);
        return new DetailView(precheck, lightColorByEntry);
    }

    /** 给既有 {@code nodes[].items[]} 按 entryId 注入灯色；无缓存条目不注入（保持 v1 结构不新增空字段） */
    public void injectNodeLightColors(List<Map<String, Object>> nodes, DetailView view) {
        if (nodes == null || view == null || view.lightColorByEntry().isEmpty()) {
            return;
        }
        for (Map<String, Object> node : nodes) {
            Object rawItems = node.get("items");
            if (!(rawItems instanceof List<?> items)) {
                continue;
            }
            for (Object raw : items) {
                if (raw instanceof Map<?, ?> item) {
                    String entryId = String.valueOf(item.get("entryId"));
                    String color = view.lightColorByEntry().get(entryId);
                    if (color != null && !color.isBlank()) {
                        @SuppressWarnings("unchecked")
                        Map<String, Object> mutable = (Map<String, Object>) item;
                        mutable.put("lightColor", color);
                    }
                }
            }
        }
    }

    // ────────────────────────── 详情内部 ──────────────────────────

    /**
     * 详情状态口径（防伪 DONE，块 1）：summary 可信（有红黄绿计数或已载入条目缓存行）才允许
     * DONE / PARTIAL_DONE；summary 缺失或「历史 Job 终态完成但汇总全 0 且无条目」一律降级 NONE
     * （活跃 Job 仍透出 QUEUED / RUNNING 真实进度）。
     */
    private String detailStatus(PrecheckJob job, boolean summaryUsable, boolean enqueued) {
        if (summaryUsable) {
            // 有可信汇总即完成态；部分降级任务保留 PARTIAL_DONE 供前端提示
            return job != null && STATUS_PARTIAL_DONE.equals(job.getStatus()) ? STATUS_PARTIAL_DONE : STATUS_DONE;
        }
        if (job != null) {
            String status = nullToEmpty(job.getStatus());
            if (STATUS_QUEUED.equals(status) || STATUS_RUNNING.equals(status)
                    || STATUS_FAILED.equals(status) || STATUS_CANCELLED.equals(status)) {
                return status;
            }
        }
        if (enqueued) {
            return STATUS_QUEUED;
        }
        return "NONE";
    }

    /**
     * 预审进行中/失败时的渐进式条目透出（3A）：仅在 {@code doneEntries > 0} 时按 ledgerId 读取
     * 已落库的最新条目缓存，并用 {@code job.createdAt - 2s} 水位线过滤历史旧轮次数据，避免重提误亮旧灯。
     */
    private List<Map<String, Object>> collectPartialEntries(ReviewSupport.ReviewTaskRef task,
                                                            PrecheckJob job,
                                                            boolean summaryUsable,
                                                            Map<String, JsonNode> rowByEntry,
                                                            Map<String, Integer> rowNoByEntry,
                                                            Map<String, RawEntry> rawEntryMap,
                                                            Map<String, String> lightColorByEntry) {
        if (summaryUsable || job == null || intOrZero(job.getDoneEntries()) <= 0) {
            return List.of();
        }
        String status = nullToEmpty(job.getStatus());
        if (!STATUS_RUNNING.equals(status) && !STATUS_FAILED.equals(status)) {
            return List.of();
        }
        List<Map<String, Object>> partialItems = new ArrayList<>();
        try {
            List<PrecheckEntryResult> liveEntries = cacheStore.findLatestEntriesByLedger(task.ledgerId());
            LocalDateTime threshold = job.getCreatedAt() == null ? null : job.getCreatedAt().minusSeconds(2);
            for (PrecheckEntryResult entry : liveEntries) {
                String entryId = nullToEmpty(entry.getEntryId());
                JsonNode row = rowByEntry.get(entryId);
                if (row == null) {
                    continue;
                }
                if (threshold != null && entry.getCreatedAt() != null && entry.getCreatedAt().isBefore(threshold)) {
                    continue;
                }
                String color = upper(entry.getLightColor());
                boolean returned = isReturned(row);
                int notApplicable = intOrElse(ReviewSupport.intOrNull(row.path("notApplicable")),
                        isVacant(entry) ? 1 : 0);
                int rowNo = rowNoByEntry.getOrDefault(entryId, 0);
                if (!color.isEmpty()) {
                    lightColorByEntry.put(entryId, color);
                }
                partialItems.add(buildPrecheckItem(entry, row, rawEntryMap.get(entryId),
                        rowNo, color, returned, notApplicable));
            }
            partialItems.sort(Comparator.comparingInt(it -> (Integer) it.getOrDefault("rowNo", 0)));
        } catch (Exception e) {
            log.warn("[review-precheck] 渐进条目缓存读取失败（降级为空） task={} err={}", task.taskId(), e.getMessage());
            return List.of();
        }
        return partialItems;
    }

    /** 清洗预审失败错误提示（严禁向前端透出 Java 异常类名或堆栈片段） */
    private static String sanitizeErrorMessage(String raw) {
        if (raw == null || raw.isBlank()) {
            return "后台核验未完成，请人工核对或重试";
        }
        String lower = raw.toLowerCase();
        if (lower.contains("timeout") || raw.contains("超时")) {
            return "附件解析或核验超时";
        }
        if (lower.contains("connect") || lower.contains("refused") || lower.contains("502") || lower.contains("503")) {
            return "后台核验服务暂不可用";
        }
        // 包含全限定类名（如 java.lang.IllegalStateException）时兜底友好中文
        if (raw.matches("(?s)^[a-zA-Z0-9_.]+(Exception|Error|Throwable).*")) {
            return "后台核验出现异常，可直接人工审核或重试";
        }
        String oneLine = raw.replaceAll("\\s+", " ").trim();
        return oneLine.length() > 60 ? oneLine.substring(0, 57) + "…" : oneLine;
    }

    private static boolean isActive(PrecheckJob job) {
        return job != null && (STATUS_QUEUED.equals(job.getStatus()) || STATUS_RUNNING.equals(job.getStatus()));
    }

    /** entryId → 待审行（entryId 优先，其次 id，最后 类别|文件名 组合，与 GetReviewDetailTool 同口径） */
    private Map<String, JsonNode> indexPendingRows(List<JsonNode> pendingRows) {
        Map<String, JsonNode> byEntry = new LinkedHashMap<>();
        if (pendingRows == null) {
            return byEntry;
        }
        for (JsonNode row : pendingRows) {
            String key = entryKey(row);
            if (!key.isBlank()) {
                byEntry.putIfAbsent(key, row);
            }
        }
        return byEntry;
    }

    /** entryId → 台账展示序（1-based，与 pm-opinion/list 行序一致） */
    private Map<String, Integer> rowNos(List<JsonNode> pendingRows) {
        Map<String, Integer> rowNos = new LinkedHashMap<>();
        if (pendingRows == null) {
            return rowNos;
        }
        int index = 0;
        for (JsonNode row : pendingRows) {
            index++;
            String key = entryKey(row);
            if (!key.isBlank()) {
                rowNos.putIfAbsent(key, index);
            }
        }
        return rowNos;
    }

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

    private static boolean isReturned(JsonNode row) {
        if (row == null) {
            return false;
        }
        // auditStatus=2 为退回（数值/字符串均兼容，与 GetReviewDetailTool 的 asInt 口径一致）
        return "2".equals(row.path("auditStatus").asText("")) || row.path("returned").asBoolean(false);
    }

    private static boolean isVacant(PrecheckEntryResult entry) {
        String mode = nullToEmpty(entry.getDocMode()).toUpperCase();
        return "VACANT".equals(mode) || "VACANT_WITH_PROOF".equals(mode);
    }

    /** 空缺是否附佐证：VACANT_WITH_PROOF / 有佐证解析切片 / 依据明确提到佐证或受理回执（无佐证话术优先判定） */
    private static boolean hasVacantProof(PrecheckEntryResult entry) {
        String mode = nullToEmpty(entry.getDocMode()).toUpperCase();
        if ("VACANT_WITH_PROOF".equals(mode)) {
            return true;
        }
        String evidence = nullToEmpty(entry.getEvidenceSummary());
        if (evidence.contains("未附佐证") || evidence.contains("无佐证")) {
            return false;
        }
        return !nullToEmpty(entry.getParsedPagesJson()).isBlank()
                || evidence.contains("佐证材料：")
                || evidence.contains("受理回执");
    }

    /** 涉密标记：docMode=CONFIDENTIAL / 台账行 isConfidential=1 / seal_result_json 显式标记（无则 false） */
    private boolean isConfidential(PrecheckEntryResult entry, JsonNode row) {
        if ("CONFIDENTIAL".equalsIgnoreCase(nullToEmpty(entry.getDocMode()))) {
            return true;
        }
        if (row != null && intOrZero(ReviewSupport.intOrNull(row.path("isConfidential"))) == 1) {
            return true;
        }
        JsonNode seal = parseTree(entry.getSealResultJson());
        return seal != null && seal.path("confidential").asBoolean(false);
    }

    /** 印章降级标记：seal_result_json.degraded（无该标记恒 false，不伪造） */
    private boolean isSealDegraded(PrecheckEntryResult entry) {
        JsonNode seal = parseTree(entry.getSealResultJson());
        return seal != null && seal.path("degraded").asBoolean(false);
    }

    /** 行内标签（单条最多一个）：上次退回 &gt; 涉密短路 &gt; 空缺 */
    private Tag resolveTag(PrecheckEntryResult entry, String color, boolean returned,
                           boolean confidential, int notApplicable) {
        if (returned) {
            if (COLOR_GREEN.equals(color)) {
                return new Tag("上次退回 · 二次重提已补正", "green");
            }
            return new Tag("上次退回 · 待人工复核", COLOR_RED.equals(color) ? "red" : "yellow");
        }
        if (confidential) {
            return new Tag("涉密短路 · 待人工抽查", "yellow");
        }
        if (notApplicable == 1) { // 仅 statusLabel「空缺」出标签（不涉及/待上传不套用空缺话术）
            return hasVacantProof(entry)
                    ? new Tag("空缺 · 附受理回执", "yellow")
                    : new Tag("空缺 · 无佐证材料", "red");
        }
        return null;
    }

    private record Tag(String text, String level) {
    }

    /** 置顶排序：returned 优先 &gt; RED &gt; YELLOW &gt; GREEN，同级按行号升序 */
    private static void sortFocusItems(List<Map<String, Object>> focusItems) {
        focusItems.sort(Comparator
                .comparingInt(ReviewPrecheckViewAssembler::focusRank)
                .thenComparingInt(it -> (Integer) it.getOrDefault("rowNo", 0)));
    }

    private static int focusRank(Map<String, Object> item) {
        if (Boolean.TRUE.equals(item.get("returned"))) {
            return 0;
        }
        return switch (String.valueOf(item.get("lightColor"))) {
            case COLOR_RED -> 1;
            case COLOR_YELLOW -> 2;
            case COLOR_GREEN -> 3;
            default -> 4;
        };
    }

    private static String rejectOpinion(int redCount, List<Integer> redRowNos) {
        if (redRowNos.isEmpty()) {
            return "存在" + redCount + "项资料异常，退回发起人补正。";
        }
        List<Integer> ordered = new ArrayList<>(redRowNos);
        ordered.sort(Integer::compareTo);
        StringBuilder rows = new StringBuilder();
        for (Integer no : ordered) {
            if (rows.length() > 0) {
                rows.append("、");
            }
            rows.append(no);
        }
        return "存在" + redCount + "项资料异常（第" + rows + "项），退回发起人补正。";
    }

    private List<Map<String, Object>> recommendApprovers(String projectId, String phaseId,
                                                         String token, Long tenant) {
        List<Map<String, Object>> out = new ArrayList<>();
        try {
            List<ObjectNode> assignees = fillSupport.recommendAssignees(projectId, phaseId, token, tenant);
            for (ObjectNode node : assignees) {
                if (out.size() >= RECOMMEND_CAP) {
                    break;
                }
                Map<String, Object> item = new LinkedHashMap<>();
                item.put("userId", node.path("userId").asText(""));
                item.put("nickname", node.path("nickname").asText(""));
                item.put("deptName", node.path("deptName").asText(""));
                out.add(item);
            }
        } catch (Exception e) {
            // 推荐人失败绝不影响体检单返回
            log.debug("[review-precheck] 推荐审批人查询失败（降级为空列表）: {}", e.getMessage());
            return List.of();
        }
        return out;
    }

    private List<Map<String, Object>> loadDepts(String token, Long tenant) {
        List<Map<String, Object>> depts = new ArrayList<>();
        try {
            RestActionClient.ActionResult r = restActionClient.get("/system/dept/simple-list", null, token, tenant);
            if (!r.success() || r.data() == null || !r.data().isArray()) {
                return depts;
            }
            for (JsonNode d : r.data()) {
                if (depts.size() >= DEPT_CAP) {
                    break;
                }
                Map<String, Object> item = new LinkedHashMap<>();
                item.put("deptId", d.path("id").asText(""));
                item.put("name", d.path("name").asText(""));
                depts.add(item);
            }
        } catch (Exception e) {
            log.debug("[review-precheck] 部门清单查询失败（降级为空列表）: {}", e.getMessage());
            return List.of();
        }
        return depts;
    }

    // ────────────────────────── 块 1：假 DONE 判定 / 枚举清洗 / 计数守恒 ──────────────────────────

    /**
     * 汇总可信判定（待办批量口径）：有红黄绿计数，或 {@code entryCacheIdsJson} 含有效条目 ID。
     * 二者皆无即历史「假 DONE」残缺态，任何状态位都不得再回显 DONE。
     */
    public static boolean hasReliableSummary(PrecheckSummaryRecord summary) {
        if (summary == null) {
            return false;
        }
        return coloredCount(summary) > 0 || hasEntryCacheIds(summary.getEntryCacheIdsJson());
    }

    /** 红黄绿计数之和（不采信 job 状态，只看汇总自身；负值按 0 计） */
    public static int coloredCount(PrecheckSummaryRecord summary) {
        if (summary == null) {
            return 0;
        }
        return Math.max(summary.getGreenCount(), 0)
                + Math.max(summary.getYellowCount(), 0)
                + Math.max(summary.getRedCount(), 0);
    }

    /** entryCacheIdsJson 是否含至少一个有效条目 ID（"[]" / 空串 / null → false） */
    public static boolean hasEntryCacheIds(String entryCacheIdsJson) {
        if (entryCacheIdsJson == null) {
            return false;
        }
        String json = entryCacheIdsJson.trim();
        return !json.isEmpty() && json.chars().anyMatch(Character::isDigit);
    }

    /** 历史 coverBrief 兼容清洗：旧记录里的英文拟办枚举实时替换为中文（含无空格变体「拟办MANUAL_ONLY」） */
    public static String sanitizeCoverBrief(String coverBrief) {
        if (coverBrief == null || coverBrief.isBlank()) {
            return "";
        }
        Matcher matcher = LEGACY_ACTION_ENUM.matcher(coverBrief);
        StringBuilder sb = new StringBuilder(coverBrief.length());
        while (matcher.find()) {
            matcher.appendReplacement(sb, Matcher.quoteReplacement(
                    PrecheckSummaryAggregator.overallActionLabel(matcher.group(1))));
        }
        matcher.appendTail(sb);
        return sb.toString();
    }

    /** 待审行原始顺序的条目键（与 {@link #entryKey} 同口径，空键忽略） */
    public static List<String> pendingRowKeys(List<JsonNode> pendingRows) {
        List<String> keys = new ArrayList<>();
        if (pendingRows == null) {
            return keys;
        }
        for (JsonNode row : pendingRows) {
            String key = entryKey(row);
            if (!key.isBlank()) {
                keys.add(key);
            }
        }
        return keys;
    }

    /** 未命中预审缓存的待审行键（保持待审原序，供黄灯降级占位补齐） */
    public static List<String> unmatchedRowKeys(List<String> pendingRows, Collection<String> cachedEntryIds) {
        List<String> missing = new ArrayList<>();
        if (pendingRows == null || pendingRows.isEmpty()) {
            return missing;
        }
        Set<String> cached = cachedEntryIds == null ? Set.of() : new LinkedHashSet<>(cachedEntryIds);
        for (String key : pendingRows) {
            if (key != null && !key.isBlank() && !cached.contains(key)) {
                missing.add(key);
            }
        }
        return missing;
    }

    /** 预审缓存条目的 entryId 集合（doc_file_entry.id 字符串口径） */
    private static Set<String> cachedEntryIds(List<PrecheckEntryResult> entries) {
        Set<String> ids = new LinkedHashSet<>();
        if (entries == null) {
            return ids;
        }
        for (PrecheckEntryResult entry : entries) {
            String entryId = nullToEmpty(entry.getEntryId());
            if (!entryId.isEmpty()) {
                ids.add(entryId);
            }
        }
        return ids;
    }

    /**
     * 预审条目视图（块 3）：focusItems 与 normalItems 共用同一字段结构 —— 块 1 既有字段全保留，
     * 并统一透出最原始文件类别信息（groupName/categoryCode/fileName/fileUrl/补充附件/摘要/
     * 提供人/提供时间/备注/上次 PM 意见），前端核验卡无需再拼凑字段。
     */
    private Map<String, Object> buildPrecheckItem(PrecheckEntryResult entry, JsonNode row,
                                                  RawEntry rawEntry, int rowNo, String color,
                                                  boolean returned, int notApplicable) {
        RawEntry raw = rawEntry == null ? RawEntry.empty() : rawEntry;
        String entryId = nullToEmpty(entry.getEntryId());
        String category = row == null ? nullToEmpty(entry.getCategoryName())
                : firstNonBlank(row.path("category").asText(""), entry.getCategoryName());
        boolean confidential = isConfidential(entry, row);
        boolean defaultPass = !(COLOR_RED.equals(color) || "REJECT".equals(upper(entry.getSuggestAction())));

        Map<String, Object> item = new LinkedHashMap<>();
        item.put("rowNo", rowNo);
        item.put("entryId", entryId);
        item.put("category", category);
        item.put("categoryCode", firstNonBlank(raw.categoryCode(), nullToEmpty(entry.getCategoryCode())));
        item.put("groupName", firstNonBlank(raw.groupName(), "文件填报"));
        item.put("statusLabel", DocLabels.notApplicable(notApplicable));
        item.put("notApplicable", notApplicable);
        item.put("lightColor", color);
        item.put("docMode", nullToEmpty(entry.getDocMode()));
        item.put("returned", returned);
        item.put("isConfidential", confidential);
        item.put("sealDegraded", isSealDegraded(entry));
        item.put("fileName", raw.fileName());
        item.put("fileUrl", raw.fileUrl());
        item.put("extraAttachmentName", raw.extraAttachmentName());
        item.put("extraAttachmentUrl", raw.extraAttachmentUrl());
        item.put("summary", firstNonBlank(raw.summary(), row == null ? "" : row.path("summary").asText("")));
        item.put("provider", raw.provider());
        item.put("providerTime", raw.providerTime());
        item.put("remark", raw.remark());
        item.put("lastPmOpinion", raw.lastPmOpinion());
        Tag tag = resolveTag(entry, color, returned, confidential, notApplicable);
        if (tag != null) {
            item.put("tagText", tag.text());
            item.put("tagLevel", tag.level());
        }
        item.put("evidence", nullToEmpty(entry.getEvidenceSummary()));
        item.put("historyTips", parseStringList(entry.getHistoryTipsJson()));
        item.put("defaultPass", defaultPass);
        item.put("defaultOpinion", nullToEmpty(entry.getPrefillPmOpinion()));
        return item;
    }

    /** 未命中预审缓存的待审行兜底项（黄灯降级占位，需人工核对原件；原始字段仍按快照透出） */
    private static Map<String, Object> buildMissingCacheItem(JsonNode row, String entryId, int rowNo,
                                                            RawEntry rawEntry) {
        RawEntry raw = rawEntry == null ? RawEntry.empty() : rawEntry;
        int notApplicable = intOrElse(ReviewSupport.intOrNull(row == null ? null : row.path("notApplicable")), 0);
        Map<String, Object> item = new LinkedHashMap<>();
        item.put("rowNo", rowNo);
        item.put("entryId", entryId);
        item.put("category", row == null ? "" : row.path("category").asText(""));
        item.put("categoryCode", firstNonBlank(raw.categoryCode(),
                row == null ? "" : row.path("categoryCode").asText("")));
        item.put("groupName", firstNonBlank(raw.groupName(), "文件填报"));
        item.put("statusLabel", DocLabels.notApplicable(notApplicable));
        item.put("notApplicable", notApplicable);
        item.put("lightColor", COLOR_YELLOW);
        item.put("docMode", "");
        item.put("returned", isReturned(row));
        item.put("isConfidential",
                intOrZero(ReviewSupport.intOrNull(row == null ? null : row.path("isConfidential"))) == 1);
        item.put("sealDegraded", false);
        item.put("fileName", raw.fileName());
        item.put("fileUrl", raw.fileUrl());
        item.put("extraAttachmentName", raw.extraAttachmentName());
        item.put("extraAttachmentUrl", raw.extraAttachmentUrl());
        item.put("summary", firstNonBlank(raw.summary(), row == null ? "" : row.path("summary").asText("")));
        item.put("provider", raw.provider());
        item.put("providerTime", raw.providerTime());
        item.put("remark", raw.remark());
        item.put("lastPmOpinion", raw.lastPmOpinion());
        item.put("evidence", PRECHECK_MISSING_EVIDENCE);
        item.put("historyTips", List.of());
        item.put("defaultPass", false);
        item.put("defaultOpinion", "");
        return item;
    }

    /** 灯色计数结果：{@code total() == green + yellow + red} 恒成立 */
    public record ColorTally(int green, int yellow, int red) {
        public int total() {
            return green + yellow + red;
        }
    }

    /** 按体检单实际渲染项重算灯色计数（未知/空灯色计入黄灯，保证三项之和等于条目总数） */
    public static ColorTally tallyColors(List<Map<String, Object>> focusItems,
                                         List<Map<String, Object>> normalItems) {
        int green = 0;
        int yellow = 0;
        int red = 0;
        List<List<Map<String, Object>>> groups = List.of(
                focusItems == null ? List.of() : focusItems,
                normalItems == null ? List.of() : normalItems);
        for (List<Map<String, Object>> items : groups) {
            for (Map<String, Object> item : items) {
                String color = item == null ? "" : upper(String.valueOf(item.get("lightColor")));
                switch (color) {
                    case COLOR_GREEN -> green++;
                    case COLOR_RED -> red++;
                    default -> yellow++;
                }
            }
        }
        return new ColorTally(green, yellow, red);
    }

    // ────────────────────────── JSON / 标量工具 ──────────────────────────

    private List<Long> parseIds(String json) {
        if (json == null || json.isBlank()) {
            return List.of();
        }
        JsonNode arr = parseTree(json);
        if (arr == null || !arr.isArray()) {
            return List.of();
        }
        List<Long> ids = new ArrayList<>();
        for (JsonNode node : arr) {
            Long id = node.isNumber() ? node.asLong() : ReviewSupport.parseLong(node.asText(""));
            if (id != null && id > 0) {
                ids.add(id);
            }
        }
        return ids;
    }

    private List<String> parseStringList(String json) {
        if (json == null || json.isBlank()) {
            return List.of();
        }
        JsonNode arr = parseTree(json);
        if (arr == null || !arr.isArray()) {
            return List.of();
        }
        List<String> out = new ArrayList<>();
        for (JsonNode node : arr) {
            String text = node.isTextual() ? node.asText() : node.path("text").asText("");
            if (!text.isBlank()) {
                out.add(text.trim());
            }
        }
        return out;
    }

    private JsonNode parseTree(String json) {
        if (json == null || json.isBlank()) {
            return null;
        }
        try {
            return objectMapper.readTree(json);
        } catch (Exception e) {
            return null;
        }
    }

    private static String upper(String v) {
        return v == null ? "" : v.trim().toUpperCase();
    }

    private static int intOrZero(Integer v) {
        return v == null ? 0 : v;
    }

    private static int intOrElse(Integer v, int fallback) {
        return v == null ? fallback : v;
    }

    private static String nullToEmpty(String v) {
        return v == null ? "" : v;
    }

    private static String firstNonBlank(String a, String b) {
        return a != null && !a.isBlank() ? a : (b == null ? "" : b);
    }
}
