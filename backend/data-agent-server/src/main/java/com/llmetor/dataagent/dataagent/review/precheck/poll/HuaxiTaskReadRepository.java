package com.llmetor.dataagent.dataagent.review.precheck.poll;

import com.llmetor.dataagent.dataagent.review.precheck.PrecheckSummaryAggregator;
import com.llmetor.dataagent.dataagent.review.rule.PrecheckHistoryReader;
import lombok.extern.slf4j.Slf4j;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

import javax.sql.DataSource;
import java.sql.Timestamp;
import java.time.Duration;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * 华西主业务平台共享 PG 只读仓库（零侵入红线：对华西业务表仅执行 SELECT）。
 *
 * <p>主库即华西共享库（同库同 schema，见 UPSTREAM 约定），直接走主 DataSource。
 * 关联口径（已对齐主平台源码 zrkj-aigov-huaxi）：</p>
 * <ul>
 *   <li>活跃待审台账：doc_ledger.status=1（审批中）× ru_task.status='running'
 *       × ru_task_node.node_type='approval'（ru_task.node_id → ru_task_node.id），
 *       按水位线过滤 doc_ledger.update_time；</li>
 *   <li>驳回意见：hi_task_variable.var_key='opinion' 为审核意见，
 *       同任务 var_key='approve_status' = '2'（ApproveStatus.REJECTED）标记该意见为驳回理由。</li>
 * </ul>
 */
@Slf4j
@Component
public class HuaxiTaskReadRepository implements PrecheckHistoryReader {

    private final JdbcTemplate jdbc;

    public HuaxiTaskReadRepository(DataSource dataSource) {
        this.jdbc = new JdbcTemplate(dataSource);
    }

    /**
     * 查询水位线之后的全部活跃待审台账（多审批人并行任务按台账去重，保留最早任务）。
     */
    public List<ActiveLedgerRow> findActiveLedgers(LocalDateTime since) {
        String sql = "SELECT CAST(t.id AS VARCHAR(64)) AS task_id, "
                + "CAST(l.id AS VARCHAR(64)) AS ledger_id, "
                + "CAST(l.current_instance_id AS VARCHAR(64)) AS instance_id, "
                + "l.is_special AS is_special "
                + "FROM doc_ledger l "
                + "JOIN ru_task t ON t.instance_id = l.current_instance_id AND t.status = 'running' "
                + "JOIN ru_task_node n ON n.id = t.node_id AND n.node_type = 'approval' "
                + "WHERE l.status = 1 AND l.update_time >= ? "
                + "ORDER BY l.update_time ASC, l.id ASC";
        // 同一台账存在多个并行审批任务（会签）时按台账去重，保留首行（最早任务）
        Map<String, ActiveLedgerRow> dedup = new LinkedHashMap<>();
        jdbc.query(sql, rs -> {
            String ledgerId = rs.getString("ledger_id");
            if (!dedup.containsKey(ledgerId)) {
                dedup.put(ledgerId, new ActiveLedgerRow(
                        rs.getString("task_id"), ledgerId,
                        rs.getString("instance_id"), rs.getObject("is_special", Integer.class)));
            }
        }, Timestamp.valueOf(since));
        return new ArrayList<>(dedup.values());
    }

    /**
     * 批量查询台账明细并按台账分组（一次 IN 查询替代 N+1）。
     */
    public Map<String, List<LedgerEntryRow>> findEntriesByLedgers(List<String> ledgerIds) {
        Map<String, List<LedgerEntryRow>> grouped = new LinkedHashMap<>();
        List<Long> ids = new ArrayList<>();
        for (String id : ledgerIds) {
            try {
                ids.add(Long.valueOf(id.trim()));
            } catch (NumberFormatException e) {
                log.warn("[precheck] 非法台账 ID，跳过明细查询：{}", id);
            }
        }
        if (ids.isEmpty()) {
            return grouped;
        }
        StringBuilder in = new StringBuilder();
        for (int i = 0; i < ids.size(); i++) {
            in.append(i > 0 ? ",?" : "?");
        }
        String sql = "SELECT id, ledger_id, category_code, category, source, file_url, attachment_url, "
                + "not_applicable, summary, is_confidential, pm_opinion, update_time "
                + "FROM doc_file_entry WHERE ledger_id IN (" + in + ") ORDER BY id ASC";
        jdbc.query(sql, rs -> {
            LocalDateTime updateTime = rs.getObject("update_time", LocalDateTime.class);
            LedgerEntryRow row = new LedgerEntryRow(
                    rs.getLong("id"),
                    rs.getString("category_code"),
                    rs.getString("category"),
                    rs.getObject("source", Integer.class),
                    rs.getString("file_url"),
                    rs.getString("attachment_url"),
                    rs.getObject("not_applicable", Integer.class),
                    rs.getString("summary"),
                    rs.getObject("is_confidential", Integer.class),
                    rs.getString("pm_opinion"),
                    updateTime);
            grouped.computeIfAbsent(String.valueOf(rs.getLong("ledger_id")), k -> new ArrayList<>()).add(row);
        }, ids.toArray());
        return grouped;
    }

    @Override
    public String findLastRejectionOpinion(String instanceId) {
        Long instance = parseId(instanceId);
        if (instance == null) {
            return null;
        }
        // approve_status = '2' 即 ApproveStatus.REJECTED：确保取到的是「驳回」理由而非通过/撤回意见
        List<String> rows = jdbc.queryForList("SELECT v.var_value FROM hi_task_variable v "
                + "WHERE v.instance_id = ? AND v.var_key = 'opinion' "
                + "AND EXISTS (SELECT 1 FROM hi_task_variable s "
                + "  WHERE s.instance_id = v.instance_id AND s.task_id = v.task_id "
                + "  AND s.var_key = 'approve_status' AND s.var_value = '2') "
                + "ORDER BY v.id DESC LIMIT 1", String.class, instance);
        return rows.isEmpty() ? null : rows.get(0);
    }

    @Override
    public List<String> findRecentCategoryRejectionTips(String categoryCode, String excludeLedgerId, int limit) {
        String code = categoryCode == null ? "" : categoryCode.trim();
        if (code.isEmpty()) {
            return List.of();
        }
        Long exclude = parseId(excludeLedgerId);
        // GROUP BY 去重相同意见文案，MAX(v.id) 保证按最近发生优先截断（同类近 N 条）
        return jdbc.queryForList("SELECT v.var_value FROM hi_task_variable v "
                + "JOIN doc_ledger l ON l.current_instance_id = v.instance_id "
                + "WHERE v.var_key = 'opinion' "
                + "AND l.id <> ? "
                + "AND EXISTS (SELECT 1 FROM hi_task_variable s "
                + "  WHERE s.instance_id = v.instance_id AND s.task_id = v.task_id "
                + "  AND s.var_key = 'approve_status' AND s.var_value = '2') "
                + "AND EXISTS (SELECT 1 FROM doc_file_entry e "
                + "  WHERE e.ledger_id = l.id AND e.category_code = ?) "
                + "GROUP BY v.var_value ORDER BY MAX(v.id) DESC LIMIT ?", String.class,
                exclude == null ? -1L : exclude, code, limit);
    }

    /**
     * 写 summary 前最后一刻的任务漂移复查（TC-703 防脏写）：
     * 仅当 ru_task.status 仍为 running（任务行存在）才允许落整单汇总；
     * 任务行已消失视同已撤回，返回 false。
     */
    public boolean isTaskStillRunning(String taskId) {
        Long id = parseId(taskId);
        if (id == null) {
            return true; // 非法 taskId 无法判定，保守放行（不因数据问题丢弃已算好的结果）
        }
        List<String> rows = jdbc.queryForList(
                "SELECT status FROM ru_task WHERE id = ?", String.class, id);
        return !rows.isEmpty() && "running".equalsIgnoreCase(rows.get(0));
    }

    /**
     * 台账元数据快照（特殊流程标记 + 更新时间，供四桶 P2 超期 / P3 特殊判定）。
     */
    public LedgerMeta findLedgerMeta(String ledgerId) {
        Long id = parseId(ledgerId);
        if (id == null) {
            return null;
        }
        List<LedgerMeta> rows = jdbc.query(
                "SELECT is_special, update_time FROM doc_ledger WHERE id = ?",
                (rs, i) -> new LedgerMeta(rs.getObject("is_special", Integer.class),
                        rs.getTimestamp("update_time").toLocalDateTime()), id);
        return rows.isEmpty() ? null : rows.get(0);
    }

    /** 台账元数据（四桶判定用只读快照） */
    public record LedgerMeta(Integer isSpecial, LocalDateTime updateTime) {
    }

    // ── 任务分页与精准定位只读支撑（替代 100/200 条大页盲扫） ─────────────────────

    private static final DateTimeFormatter TS_FMT = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss");
    private static final long OVERDUE_DAYS = 7L;
    private static final Set<String> KNOWN_BUCKETS = Set.of(
            PrecheckSummaryAggregator.BUCKET_P1_RESUBMIT,
            PrecheckSummaryAggregator.BUCKET_P2_OVERDUE,
            PrecheckSummaryAggregator.BUCKET_P3_SPECIAL,
            PrecheckSummaryAggregator.BUCKET_P4_NORMAL);

    /** 当前用户单条任务只读投影（对齐 /task-center/task/todo-page 与 done-page 字段口径） */
    public record UserTaskRow(String taskId, String instanceId, String businessId, String nodeType,
                              String title, String category, String categoryLabel,
                              Integer approveStatus, boolean partialFlag, String priority,
                              String initiatorName, String createTime, String endTime,
                              String opinion, String nodeName, boolean todo) {
    }

    /** 当前用户全量待办统计（6 维非互斥 facets + 4 桶互斥 buckets + 总量） */
    public record TodoFacetStats(Map<String, Integer> facets, Map<String, Integer> buckets, int total) {
    }

    /** 跨页筛选/搜索分页结果（只返回当页行 + 命中总数，供后续仅对当页做台账富化） */
    public record FilteredTodoPage(List<UserTaskRow> rows, long matchedTotal, TodoFacetStats stats) {
    }

    /**
     * 按任务 ID + 当前处理人精准定位单条任务（优先运行中 ru_task，兜底历史已办 hi_task）。
     *
     * <p>严格按 {@code assignee_id} 归属过滤（越权或不存在均返回 null），避免按 taskId 定位时
     * 拉取 todo-page/done-page 200 条大页全扫。</p>
     */
    public UserTaskRow findUserTaskById(Long assigneeId, Long tenantId, String taskId) {
        Long tid = parseId(taskId);
        if (assigneeId == null || tid == null) {
            return null;
        }
        UserTaskRow running = querySingleRunningTask(assigneeId, tenantId, tid);
        if (running != null) {
            return running;
        }
        return querySingleHistoryTask(assigneeId, tenantId, tid);
    }

    private UserTaskRow querySingleRunningTask(Long assigneeId, Long tenantId, Long taskId) {
        StringBuilder sql = new StringBuilder(
                "SELECT CAST(t.id AS VARCHAR(64)) AS task_id, "
                        + "CAST(t.instance_id AS VARCHAR(64)) AS instance_id, "
                        + "COALESCE(t.business_id, '') AS business_id, "
                        + "COALESCE(n.node_type, '') AS node_type, "
                        + "COALESCE(t.instance_title, t.name, '') AS title, "
                        + "COALESCE(t.category, '') AS category, "
                        + "COALESCE(t.category_label, '') AS category_label, "
                        + "t.priority AS priority, "
                        + "COALESCE(u.nickname, '') AS initiator_name, "
                        + "t.create_time AS create_time, "
                        + "COALESCE(t.node_name, n.node_name, '') AS node_name, "
                        + "(SELECT v.var_value FROM ru_task_variable v WHERE v.task_id = t.id AND v.var_key = 'approve_status' AND v.deleted = 0 ORDER BY v.id DESC LIMIT 1) AS approve_status, "
                        + "(SELECT v.var_value FROM ru_task_variable v WHERE v.task_id = t.id AND v.var_key = 'partial_flag' AND v.deleted = 0 ORDER BY v.id DESC LIMIT 1) AS partial_flag "
                        + "FROM ru_task t "
                        + "LEFT JOIN ru_task_node n ON n.id = t.node_id AND n.deleted = 0 "
                        + "LEFT JOIN system_users u ON u.id = t.initiator_id "
                        + "WHERE t.id = ? AND t.assignee_id = ? AND t.status = 'running' AND t.deleted = 0");
        List<Object> args = new ArrayList<>();
        args.add(taskId);
        args.add(assigneeId);
        if (tenantId != null) {
            // 主平台历史任务 tenant_id 落 0（写入未填租户），读侧放宽为本租户或 0；归属仍由 assignee_id 严格保证
            sql.append(" AND (t.tenant_id = ? OR t.tenant_id = 0)");
            args.add(tenantId);
        }
        sql.append(" LIMIT 1");
        List<UserTaskRow> rows = jdbc.query(sql.toString(), (rs, i) -> new UserTaskRow(
                rs.getString("task_id"),
                nullToEmpty(rs.getString("instance_id")),
                nullToEmpty(rs.getString("business_id")),
                nullToEmpty(rs.getString("node_type")),
                nullToEmpty(rs.getString("title")),
                nullToEmpty(rs.getString("category")),
                nullToEmpty(rs.getString("category_label")),
                parseIntegerOrNull(rs.getString("approve_status")),
                isTruthyFlag(rs.getString("partial_flag")),
                mapPriority(rs.getObject("priority")),
                nullToEmpty(rs.getString("initiator_name")),
                formatTimestamp(rs.getTimestamp("create_time")),
                "",
                "",
                nullToEmpty(rs.getString("node_name")),
                true), args.toArray());
        return rows.isEmpty() ? null : rows.get(0);
    }

    private UserTaskRow querySingleHistoryTask(Long assigneeId, Long tenantId, Long taskId) {
        StringBuilder sql = new StringBuilder(
                "SELECT CAST(t.id AS VARCHAR(64)) AS task_id, "
                        + "CAST(t.instance_id AS VARCHAR(64)) AS instance_id, "
                        + "COALESCE(t.business_id, '') AS business_id, "
                        + "COALESCE(n.node_type, '') AS node_type, "
                        + "COALESCE(t.instance_title, t.name, '') AS title, "
                        + "COALESCE(t.category, '') AS category, "
                        + "COALESCE(t.category_label, '') AS category_label, "
                        + "t.priority AS priority, "
                        + "COALESCE(u.nickname, '') AS initiator_name, "
                        + "t.create_time AS create_time, "
                        + "t.end_time AS end_time, "
                        + "COALESCE(t.node_name, n.node_name, '') AS node_name, "
                        + "(SELECT v.var_value FROM hi_task_variable v WHERE v.task_id = t.id AND v.var_key = 'approve_status' AND v.deleted = 0 ORDER BY v.id DESC LIMIT 1) AS approve_status, "
                        + "(SELECT v.var_value FROM hi_task_variable v WHERE v.task_id = t.id AND v.var_key = 'partial_flag' AND v.deleted = 0 ORDER BY v.id DESC LIMIT 1) AS partial_flag, "
                        + "(SELECT v.var_value FROM hi_task_variable v WHERE v.task_id = t.id AND v.var_key = 'opinion' AND v.deleted = 0 ORDER BY v.id DESC LIMIT 1) AS opinion "
                        + "FROM hi_task t "
                        + "LEFT JOIN hi_task_node n ON n.id = t.node_id AND n.deleted = 0 "
                        + "LEFT JOIN system_users u ON u.id = t.initiator_id "
                        + "WHERE t.id = ? AND t.assignee_id = ? AND t.status = 'completed' AND t.deleted = 0");
        List<Object> args = new ArrayList<>();
        args.add(taskId);
        args.add(assigneeId);
        if (tenantId != null) {
            // 主平台历史任务 tenant_id 落 0（写入未填租户），读侧放宽为本租户或 0；归属仍由 assignee_id 严格保证
            sql.append(" AND (t.tenant_id = ? OR t.tenant_id = 0)");
            args.add(tenantId);
        }
        sql.append(" LIMIT 1");
        List<UserTaskRow> rows = jdbc.query(sql.toString(), (rs, i) -> new UserTaskRow(
                rs.getString("task_id"),
                nullToEmpty(rs.getString("instance_id")),
                nullToEmpty(rs.getString("business_id")),
                nullToEmpty(rs.getString("node_type")),
                nullToEmpty(rs.getString("title")),
                nullToEmpty(rs.getString("category")),
                nullToEmpty(rs.getString("category_label")),
                parseIntegerOrNull(rs.getString("approve_status")),
                isTruthyFlag(rs.getString("partial_flag")),
                mapPriority(rs.getObject("priority")),
                nullToEmpty(rs.getString("initiator_name")),
                formatTimestamp(rs.getTimestamp("create_time")),
                formatTimestamp(rs.getTimestamp("end_time")),
                nullToEmpty(rs.getString("opinion")),
                nullToEmpty(rs.getString("node_name")),
                false), args.toArray());
        return rows.isEmpty() ? null : rows.get(0);
    }

    /**
     * 统计当前用户名下活跃审核待办数（node_type='approval'），替代 todo-page?pageSize=100 内存遍历计数。
     */
    public Integer countUserApprovalTodos(Long assigneeId, Long tenantId) {
        if (assigneeId == null) {
            return null;
        }
        StringBuilder sql = new StringBuilder(
                "SELECT COUNT(1) FROM ru_task t "
                        + "JOIN ru_task_node n ON n.id = t.node_id AND n.deleted = 0 "
                        + "WHERE t.assignee_id = ? AND t.status = 'running' AND t.deleted = 0 "
                        + "AND n.node_type = 'approval'");
        List<Object> args = new ArrayList<>();
        args.add(assigneeId);
        if (tenantId != null) {
            // 主平台历史任务 tenant_id 落 0（写入未填租户），读侧放宽为本租户或 0；归属仍由 assignee_id 严格保证
            sql.append(" AND (t.tenant_id = ? OR t.tenant_id = 0)");
            args.add(tenantId);
        }
        return jdbc.queryForObject(sql.toString(), Integer.class, args.toArray());
    }

    /**
     * 计算当前用户全量待办的 6 维 facets 与 4 桶 buckets（方案 A：单次轻量 SQL，不依赖 pageSize=100）。
     */
    public TodoFacetStats computeUserTodoStats(Long assigneeId, Long tenantId) {
        List<TodoProjection> all = loadUserTodoProjections(assigneeId, tenantId);
        return aggregateStats(all);
    }

    /**
     * 方案 A 跨页筛选/搜索/排序分页查询：先用单次轻量 SQL 加载投影并计算全量 facets，
     * 再按 filter/keyword/sort 精准过滤排序并切出当页行（后续调用方仅对当页行并发富化）。
     */
    public FilteredTodoPage queryFilteredTodoPage(Long assigneeId, Long tenantId,
                                                  String filter, String keyword, String sort,
                                                  int pageNo, int pageSize) {
        List<TodoProjection> all = loadUserTodoProjections(assigneeId, tenantId);
        TodoFacetStats stats = aggregateStats(all);

        String effectiveFilter = filter == null ? "all" : filter.trim().toLowerCase(Locale.ROOT);
        String kw = keyword == null ? "" : keyword.trim().toLowerCase(Locale.ROOT);
        String effectiveSort = sort == null ? "" : sort.trim();

        List<TodoProjection> matched = new ArrayList<>();
        for (TodoProjection p : all) {
            if (!matchesProjectionFilter(p, effectiveFilter)) {
                continue;
            }
            if (!matchesProjectionKeyword(p, kw)) {
                continue;
            }
            matched.add(p);
        }

        sortProjections(matched, effectiveSort);

        int safePage = Math.max(1, pageNo);
        int safeSize = Math.max(1, pageSize);
        int from = (safePage - 1) * safeSize;
        if (from >= matched.size()) {
            return new FilteredTodoPage(List.of(), matched.size(), stats);
        }
        int to = Math.min(from + safeSize, matched.size());
        List<UserTaskRow> pageRows = new ArrayList<>(to - from);
        for (int i = from; i < to; i++) {
            pageRows.add(matched.get(i).row());
        }
        return new FilteredTodoPage(List.copyOf(pageRows), matched.size(), stats);
    }

    private record TodoProjection(UserTaskRow row, long waitingDays, boolean special,
                                  boolean hasRisk, boolean precheckDone, boolean resubmit,
                                  String summaryBucket, String projectName, String docNumber,
                                  String coverBrief) {
    }

    private List<TodoProjection> loadUserTodoProjections(Long assigneeId, Long tenantId) {
        if (assigneeId == null) {
            return List.of();
        }
        StringBuilder sql = new StringBuilder(
                "SELECT CAST(t.id AS VARCHAR(64)) AS task_id, "
                        + "CAST(t.instance_id AS VARCHAR(64)) AS instance_id, "
                        + "COALESCE(t.business_id, '') AS business_id, "
                        + "COALESCE(n.node_type, 'approval') AS node_type, "
                        + "COALESCE(t.instance_title, t.name, '') AS title, "
                        + "COALESCE(t.category, '') AS category, "
                        + "COALESCE(t.category_label, '') AS category_label, "
                        + "t.priority AS priority, "
                        + "COALESCE(u.nickname, '') AS initiator_name, "
                        + "t.create_time AS create_time, "
                        + "COALESCE(t.node_name, n.node_name, '') AS node_name, "
                        + "COALESCE(l.is_special, 0) AS is_special, "
                        + "COALESCE(l.doc_number, '') AS doc_number, "
                        + "COALESCE(p.name, '') AS project_name, "
                        + "s.bucket_code AS summary_bucket, "
                        + "s.tags_json AS summary_tags, "
                        + "s.yellow_count AS yellow_count, "
                        + "s.red_count AS red_count, "
                        + "COALESCE(s.cover_brief, '') AS cover_brief, "
                        + "(SELECT v.var_value FROM ru_task_variable v WHERE v.task_id = t.id AND v.var_key = 'approve_status' AND v.deleted = 0 ORDER BY v.id DESC LIMIT 1) AS approve_status, "
                        + "(SELECT v.var_value FROM ru_task_variable v WHERE v.task_id = t.id AND v.var_key = 'partial_flag' AND v.deleted = 0 ORDER BY v.id DESC LIMIT 1) AS partial_flag "
                        + "FROM ru_task t "
                        + "LEFT JOIN ru_task_node n ON n.id = t.node_id AND n.deleted = 0 "
                        + "LEFT JOIN system_users u ON u.id = t.initiator_id "
                        + "LEFT JOIN doc_ledger l ON CAST(l.id AS VARCHAR(64)) = t.business_id AND l.deleted = 0 "
                        + "LEFT JOIN doc_project p ON p.id = l.project_id AND p.deleted = 0 "
                        + "LEFT JOIN agentx_review_precheck_summary s ON s.task_id = CAST(t.id AS VARCHAR(64)) "
                        + "WHERE t.assignee_id = ? AND t.status = 'running' AND t.deleted = 0");
        List<Object> args = new ArrayList<>();
        args.add(assigneeId);
        if (tenantId != null) {
            // 主平台历史任务 tenant_id 落 0（写入未填租户），读侧放宽为本租户或 0；归属仍由 assignee_id 严格保证
            sql.append(" AND (t.tenant_id = ? OR t.tenant_id = 0)");
            args.add(tenantId);
        }
        sql.append(" ORDER BY t.create_time DESC, t.id DESC");

        LocalDateTime now = LocalDateTime.now();
        return jdbc.query(sql.toString(), (rs, i) -> {
            Timestamp ts = rs.getTimestamp("create_time");
            long waitingDays = 0L;
            if (ts != null) {
                Duration d = Duration.between(ts.toLocalDateTime(), now);
                waitingDays = d.isNegative() ? 0L : d.toDays();
            }
            boolean partialFlag = isTruthyFlag(rs.getString("partial_flag"));
            String summaryBucket = rs.getString("summary_bucket");
            boolean precheckDone = summaryBucket != null;
            int yellow = rs.getObject("yellow_count") == null ? 0 : rs.getInt("yellow_count");
            int red = rs.getObject("red_count") == null ? 0 : rs.getInt("red_count");
            boolean hasRisk = precheckDone && (yellow + red) > 0;
            String summaryTags = nullToEmpty(rs.getString("summary_tags"));
            boolean resubmit = partialFlag || summaryTags.contains("二次重提");
            boolean special = rs.getInt("is_special") == 1;

            UserTaskRow row = new UserTaskRow(
                    rs.getString("task_id"),
                    nullToEmpty(rs.getString("instance_id")),
                    nullToEmpty(rs.getString("business_id")),
                    nullToEmpty(rs.getString("node_type")),
                    nullToEmpty(rs.getString("title")),
                    nullToEmpty(rs.getString("category")),
                    nullToEmpty(rs.getString("category_label")),
                    parseIntegerOrNull(rs.getString("approve_status")),
                    partialFlag,
                    mapPriority(rs.getObject("priority")),
                    nullToEmpty(rs.getString("initiator_name")),
                    formatTimestamp(ts),
                    "",
                    "",
                    nullToEmpty(rs.getString("node_name")),
                    true);
            return new TodoProjection(row, waitingDays, special, hasRisk, precheckDone, resubmit,
                    nullToEmpty(summaryBucket), nullToEmpty(rs.getString("project_name")),
                    nullToEmpty(rs.getString("doc_number")), nullToEmpty(rs.getString("cover_brief")));
        }, args.toArray());
    }

    private static TodoFacetStats aggregateStats(List<TodoProjection> all) {
        int risk = 0;
        int resubmit = 0;
        int overdue = 0;
        int special = 0;
        int unprechecked = 0;

        Map<String, Integer> buckets = new LinkedHashMap<>();
        buckets.put(PrecheckSummaryAggregator.BUCKET_P1_RESUBMIT, 0);
        buckets.put(PrecheckSummaryAggregator.BUCKET_P2_OVERDUE, 0);
        buckets.put(PrecheckSummaryAggregator.BUCKET_P3_SPECIAL, 0);
        buckets.put(PrecheckSummaryAggregator.BUCKET_P4_NORMAL, 0);

        for (TodoProjection p : all) {
            if (p.hasRisk()) {
                risk++;
            }
            if (p.resubmit()) {
                resubmit++;
            }
            if (p.waitingDays() >= OVERDUE_DAYS) {
                overdue++;
            }
            if (p.special()) {
                special++;
            }
            if (!p.precheckDone()) {
                unprechecked++;
            }
            String bucket = resolveProjectionBucket(p);
            buckets.merge(bucket, 1, Integer::sum);
        }

        Map<String, Integer> facets = new LinkedHashMap<>();
        facets.put("all", all.size());
        facets.put("risk", risk);
        facets.put("resubmit", resubmit);
        facets.put("overdue", overdue);
        facets.put("special", special);
        facets.put("unprechecked", unprechecked);
        return new TodoFacetStats(facets, buckets, all.size());
    }

    private static String resolveProjectionBucket(TodoProjection p) {
        if (KNOWN_BUCKETS.contains(p.summaryBucket())) {
            return p.summaryBucket();
        }
        if (p.row().partialFlag()) {
            return PrecheckSummaryAggregator.BUCKET_P1_RESUBMIT;
        }
        if (p.waitingDays() >= OVERDUE_DAYS) {
            return PrecheckSummaryAggregator.BUCKET_P2_OVERDUE;
        }
        if (p.special()) {
            return PrecheckSummaryAggregator.BUCKET_P3_SPECIAL;
        }
        return PrecheckSummaryAggregator.BUCKET_P4_NORMAL;
    }

    private static boolean matchesProjectionFilter(TodoProjection p, String filter) {
        return switch (filter) {
            case "risk" -> p.hasRisk();
            case "resubmit" -> p.resubmit();
            case "overdue" -> p.waitingDays() >= OVERDUE_DAYS;
            case "special" -> p.special();
            case "unprechecked" -> !p.precheckDone();
            default -> true;
        };
    }

    private static boolean matchesProjectionKeyword(TodoProjection p, String kw) {
        if (kw.isEmpty()) {
            return true;
        }
        UserTaskRow r = p.row();
        return r.title().toLowerCase(Locale.ROOT).contains(kw)
                || p.projectName().toLowerCase(Locale.ROOT).contains(kw)
                || p.docNumber().toLowerCase(Locale.ROOT).contains(kw)
                || r.initiatorName().toLowerCase(Locale.ROOT).contains(kw)
                || r.categoryLabel().toLowerCase(Locale.ROOT).contains(kw)
                || p.coverBrief().toLowerCase(Locale.ROOT).contains(kw);
    }

    private static void sortProjections(List<TodoProjection> list, String sort) {
        if ("newest".equalsIgnoreCase(sort)) {
            list.sort((a, b) -> b.row().createTime().compareTo(a.row().createTime()));
            return;
        }
        if ("priority".equalsIgnoreCase(sort)) {
            list.sort(Comparator.comparingLong((TodoProjection p) ->
                    (p.resubmit() ? 1000L : 0L)
                            + (p.hasRisk() ? 500L : 0L)
                            + (p.special() ? 200L : 0L)
                            + p.waitingDays()).reversed());
            return;
        }
        // 默认 waitDesc：等待时长倒序（与原有 ListReviewTasksTool 排序口径一致）
        list.sort(Comparator.comparingLong(TodoProjection::waitingDays).reversed());
    }

    private static String formatTimestamp(Timestamp ts) {
        return ts == null ? "" : ts.toLocalDateTime().format(TS_FMT);
    }

    private static String nullToEmpty(String s) {
        return s == null ? "" : s;
    }

    private static Integer parseIntegerOrNull(String v) {
        if (v == null || v.isBlank()) {
            return null;
        }
        try {
            return Integer.valueOf(v.trim());
        } catch (NumberFormatException e) {
            return null;
        }
    }

    private static boolean isTruthyFlag(String v) {
        if (v == null || v.isBlank()) {
            return false;
        }
        String s = v.trim();
        return "1".equals(s) || "true".equalsIgnoreCase(s);
    }

    private static String mapPriority(Object raw) {
        if (raw == null) {
            return "";
        }
        String s = String.valueOf(raw).trim();
        return switch (s) {
            case "1" -> "LOW";
            case "2" -> "NORMAL";
            case "3" -> "HIGH";
            case "4" -> "URGENT";
            default -> s;
        };
    }

    private static Long parseId(String id) {
        if (id == null || id.isBlank()) {
            return null;
        }
        try {
            return Long.valueOf(id.trim());
        } catch (NumberFormatException e) {
            return null;
        }
    }
}
