package com.llmetor.dataagent.dataagent.review.precheck.cache;

import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.support.GeneratedKeyHolder;
import org.springframework.jdbc.support.KeyHolder;
import org.springframework.stereotype.Component;

import javax.sql.DataSource;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.sql.Timestamp;
import java.time.LocalDateTime;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;

/**
 * 预审缓存存储（agentx_review_precheck_entry / _summary 全部读写 SQL 收口）。
 *
 * <p>关键语义：</p>
 * <ul>
 *   <li><b>四元组缓存</b>：{@code (entry_id, content_md5, rule_version, last_reject_hash)} 精确命中
 *       才复用；同四元组多行（规则/意见变化的历史重跑）取最新一行，旧行保留作审计轨迹；</li>
 *   <li><b>summary UPSERT 幂等（GAP-06）</b>：按 task_id 更新，且 {@code job_id} 单调递增守护
 *       ——旧 Job 永远覆写不了新 Job 的汇总；并发插入唯一键冲突时回退条件更新重试；</li>
 *   <li><b>JSONB 方言自适应</b>：PG 写入 {@code ?::jsonb} 强制类型，H2 单测库（TEXT 列）走普通参数。</li>
 * </ul>
 */
@Slf4j
@Component
public class PrecheckCacheStore {

    private final JdbcTemplate jdbc;
    /** PG 侧 JSONB 写入需要显式 cast；H2 单测库为 TEXT 列直接传参 */
    private final String jsonCast;

    PrecheckCacheStore(DataSource dataSource, boolean forcePostgres) {
        this.jdbc = new JdbcTemplate(dataSource);
        this.jsonCast = forcePostgres ? "::jsonb" : "";
    }

    @Autowired
    public PrecheckCacheStore(DataSource dataSource) {
        this(dataSource, detectPostgres(dataSource));
    }

    // ────────────────────────── 条目四元组缓存 ──────────────────────────

    /** 四元组精确查缓存；同键多行取最新（历史重跑行保留） */
    public Optional<PrecheckEntryResult> findEntryCache(String entryId, String contentMd5,
                                                        int ruleVersion, String lastRejectHash) {
        List<PrecheckEntryResult> rows = jdbc.query(
                "SELECT * FROM agentx_review_precheck_entry "
                        + "WHERE entry_id = ? AND content_md5 = ? AND rule_version = ? AND last_reject_hash = ? "
                        + "ORDER BY id DESC LIMIT 1",
                (rs, i) -> mapEntry(rs),
                entryId, contentMd5, ruleVersion, lastRejectHash == null ? "" : lastRejectHash);
        return rows.isEmpty() ? Optional.empty() : Optional.of(rows.get(0));
    }

    /** 写入条目缓存并回填生成 ID */
    public long insertEntry(PrecheckEntryResult r) {
        String sql = buildInsertEntrySql(jsonCast);
        KeyHolder keyHolder = new GeneratedKeyHolder();
        jdbc.update(con -> {
            PreparedStatement ps = con.prepareStatement(sql, Statement.RETURN_GENERATED_KEYS);
            bindEntry(ps, r);
            return ps;
        }, keyHolder);
        r.setId(extractGeneratedId(keyHolder));
        return r.getId() != null ? r.getId() : -1L;
    }

    static String buildInsertEntrySql(String jc) {
        return "INSERT INTO agentx_review_precheck_entry "
                + "(ledger_id, entry_id, category_code, category_name, content_md5, rule_version, "
                + "last_reject_hash, doc_mode, parsed_pages_json, seal_result_json, "
                + "light_color, suggest_action, evidence_summary, history_tips_json, "
                + "prefill_pm_opinion, status, cost_ms, created_at) "
                + "VALUES (?,?,?,?,?,?,?,?," + "?" + jc + ",?" + jc + ",?,?,?,?" + jc + ",?,?,?,?)";
    }

    /**
     * 从生成的键中提取主键 ID（H2 会把 ID 与 DEFAULT 列一并返回，须按列名大小写无关精确取 ID）。
     */
    private static Long extractGeneratedId(KeyHolder keyHolder) {
        if (keyHolder.getKeyList() == null || keyHolder.getKeyList().isEmpty()) {
            return null;
        }
        Map<String, Object> keys = keyHolder.getKeyList().get(0);
        for (Map.Entry<String, Object> e : keys.entrySet()) {
            if ("id".equalsIgnoreCase(e.getKey()) && e.getValue() instanceof Number num) {
                return num.longValue();
            }
        }
        return null;
    }

    /** 按台账取条目缓存：同条目多行历史重跑时仅保留最新一行（消费侧工作台展示口径） */
    public List<PrecheckEntryResult> findLatestEntriesByLedger(String ledgerId) {
        List<PrecheckEntryResult> rows = jdbc.query(
                "SELECT * FROM agentx_review_precheck_entry WHERE ledger_id = ? ORDER BY id ASC",
                (rs, i) -> mapEntry(rs), ledgerId);
        Map<String, PrecheckEntryResult> latestByEntry = new java.util.LinkedHashMap<>();
        for (PrecheckEntryResult row : rows) { // id ASC 追加 → 后写覆盖 = 最新行
            latestByEntry.put(row.getEntryId(), row);
        }
        return List.copyOf(latestByEntry.values());
    }

    // ────────────────────────── 批量查询（驾驶舱一次性读取，避免 N+1） ──────────────────────────

    /**
     * 按任务批量查整单汇总：单条 {@code task_id IN (...)} 查询替代逐任务 N+1。
     *
     * <p>task_id 为唯一键，天然每任务至多一行；空集合（含全空值）直接返回空 Map 且不发 SQL。</p>
     */
    public Map<String, PrecheckSummaryRecord> findSummariesByTaskIds(Collection<String> taskIds) {
        List<String> ids = normalizeStrings(taskIds);
        if (ids.isEmpty()) {
            return Map.of();
        }
        List<PrecheckSummaryRecord> rows = jdbc.query(
                "SELECT * FROM agentx_review_precheck_summary WHERE task_id IN (" + placeholders(ids.size()) + ")",
                (rs, i) -> mapSummary(rs), ids.toArray());
        Map<String, PrecheckSummaryRecord> byTask = new LinkedHashMap<>();
        for (PrecheckSummaryRecord row : rows) {
            byTask.put(row.getTaskId(), row);
        }
        return byTask;
    }

    /**
     * 按主键批量查条目缓存（供 {@code summary.entry_cache_ids_json} 反查明细）。
     *
     * <p>结果按 {@code id ASC} 稳定排序；入参中不存在的 id 静默忽略（缺失行不报错），
     * 空集合（含全空值）返回空 List 且不发 SQL。</p>
     */
    public List<PrecheckEntryResult> findEntriesByIds(Collection<Long> ids) {
        if (ids == null || ids.isEmpty()) {
            return List.of();
        }
        List<Long> validIds = ids.stream().filter(Objects::nonNull).distinct().toList();
        if (validIds.isEmpty()) {
            return List.of();
        }
        return jdbc.query("SELECT * FROM agentx_review_precheck_entry WHERE id IN ("
                        + placeholders(validIds.size()) + ") ORDER BY id ASC",
                (rs, i) -> mapEntry(rs), validIds.toArray());
    }

    // ────────────────────────── 整单汇总 UPSERT ──────────────────────────

    /**
     * 幂等 UPSERT（task_id 唯一键）+ job_id 单调递增守护：
     * 先带 {@code job_id < 新值} 条件 UPDATE；0 行命中则 INSERT，并发唯一键冲突回退条件更新重试。
     *
     * @return 是否实际写入（job_id 不大于库中值时返回 false，禁止旧 Worker 覆写新结果）
     */
    public boolean upsertSummary(PrecheckSummaryRecord s) {
        int updated = updateSummary(s, "<");
        if (updated > 0) {
            return true;
        }
        try {
            insertSummary(s);
            return true;
        } catch (DataIntegrityViolationException e) {
            // 并发插入同 task_id：回退条件更新（此刻库中行 job_id 可能已推进）
            int retried = updateSummary(s, "<=");
            if (retried == 0) {
                log.warn("[precheck-cache] summary UPSERT 被更新 job_id 拦截 task={} job={}", s.getTaskId(), s.getJobId());
            }
            return retried > 0;
        }
    }

    public Optional<PrecheckSummaryRecord> findSummary(String taskId) {
        List<PrecheckSummaryRecord> rows = jdbc.query(
                "SELECT * FROM agentx_review_precheck_summary WHERE task_id = ?",
                (rs, i) -> mapSummary(rs), taskId);
        return rows.isEmpty() ? Optional.empty() : Optional.of(rows.get(0));
    }

    // ────────────────────────── 内部 ──────────────────────────

    /** op 传 "<"（首写更新路径）或 "<="（冲突回退路径，允许覆盖同 job 的旧值） */
    private int updateSummary(PrecheckSummaryRecord s, String op) {
        return jdbc.update(buildUpdateSummarySql(jsonCast, op),
                s.getLedgerId(), s.getBucketCode(), s.getTagsJson(), s.getCoverBrief(),
                s.getGreenCount(), s.getYellowCount(), s.getRedCount(), s.getOverallAction(),
                s.getRecommendedApproversJson(), s.getEntryCacheIdsJson(), s.getRuleBundleHash(),
                s.getJobId(), LocalDateTime.now(), s.getTaskId(), s.getJobId());
    }

    private void insertSummary(PrecheckSummaryRecord s) {
        jdbc.update(buildInsertSummarySql(jsonCast),
                s.getTaskId(), s.getLedgerId(), s.getJobId(), s.getBucketCode(), s.getTagsJson(),
                s.getCoverBrief(), s.getGreenCount(), s.getYellowCount(), s.getRedCount(),
                s.getOverallAction(), s.getRecommendedApproversJson(), s.getEntryCacheIdsJson(),
                s.getRuleBundleHash(), LocalDateTime.now());
    }

    static String buildUpdateSummarySql(String jc, String op) {
        return "UPDATE agentx_review_precheck_summary SET ledger_id = ?, bucket_code = ?, "
                + "tags_json = ?" + jc + ", cover_brief = ?, green_count = ?, yellow_count = ?, "
                + "red_count = ?, overall_action = ?, recommended_approvers = ?" + jc + ", "
                + "entry_cache_ids_json = ?" + jc + ", rule_bundle_hash = ?, job_id = ?, updated_at = ? "
                + "WHERE task_id = ? AND job_id " + op + " ?";
    }

    static String buildInsertSummarySql(String jc) {
        return "INSERT INTO agentx_review_precheck_summary "
                + "(task_id, ledger_id, job_id, bucket_code, tags_json, cover_brief, "
                + "green_count, yellow_count, red_count, overall_action, recommended_approvers, "
                + "entry_cache_ids_json, rule_bundle_hash, updated_at) "
                + "VALUES (?,?,?,?," + "?" + jc + ",?,?,?,?,?,?" + jc + ",?" + jc + ",?,?)";
    }

    private void bindEntry(PreparedStatement ps, PrecheckEntryResult r) throws SQLException {
        ps.setString(1, r.getLedgerId());
        ps.setString(2, r.getEntryId());
        ps.setString(3, r.getCategoryCode() == null ? "" : r.getCategoryCode());
        ps.setString(4, r.getCategoryName() == null ? "" : r.getCategoryName());
        ps.setString(5, r.getContentMd5());
        ps.setInt(6, r.getRuleVersion());
        ps.setString(7, r.getLastRejectHash() == null ? "" : r.getLastRejectHash());
        ps.setString(8, r.getDocMode());
        ps.setString(9, r.getParsedPagesJson());
        ps.setString(10, r.getSealResultJson());
        ps.setString(11, r.getLightColor());
        ps.setString(12, r.getSuggestAction());
        ps.setString(13, r.getEvidenceSummary());
        ps.setString(14, r.getHistoryTipsJson());
        ps.setString(15, r.getPrefillPmOpinion());
        ps.setString(16, r.getStatus());
        ps.setInt(17, r.getCostMs());
        ps.setTimestamp(18, Timestamp.valueOf(LocalDateTime.now()));
    }

    private PrecheckEntryResult mapEntry(ResultSet rs) throws SQLException {
        Timestamp createdTs = rs.getTimestamp("created_at");
        return PrecheckEntryResult.builder()
                .id(rs.getLong("id"))
                .ledgerId(rs.getString("ledger_id"))
                .entryId(rs.getString("entry_id"))
                .categoryCode(rs.getString("category_code"))
                .categoryName(rs.getString("category_name"))
                .contentMd5(rs.getString("content_md5"))
                .ruleVersion(rs.getInt("rule_version"))
                .lastRejectHash(rs.getString("last_reject_hash"))
                .docMode(rs.getString("doc_mode"))
                .parsedPagesJson(rs.getString("parsed_pages_json"))
                .sealResultJson(rs.getString("seal_result_json"))
                .lightColor(rs.getString("light_color"))
                .suggestAction(rs.getString("suggest_action"))
                .evidenceSummary(rs.getString("evidence_summary"))
                .historyTipsJson(rs.getString("history_tips_json"))
                .prefillPmOpinion(rs.getString("prefill_pm_opinion"))
                .status(rs.getString("status"))
                .costMs(rs.getInt("cost_ms"))
                .createdAt(createdTs == null ? null : createdTs.toLocalDateTime())
                .build();
    }

    private PrecheckSummaryRecord mapSummary(ResultSet rs) throws SQLException {
        return PrecheckSummaryRecord.builder()
                .id(rs.getLong("id"))
                .taskId(rs.getString("task_id"))
                .ledgerId(rs.getString("ledger_id"))
                .jobId(rs.getLong("job_id"))
                .bucketCode(rs.getString("bucket_code"))
                .tagsJson(rs.getString("tags_json"))
                .coverBrief(rs.getString("cover_brief"))
                .greenCount(rs.getInt("green_count"))
                .yellowCount(rs.getInt("yellow_count"))
                .redCount(rs.getInt("red_count"))
                .overallAction(rs.getString("overall_action"))
                .recommendedApproversJson(rs.getString("recommended_approvers"))
                .entryCacheIdsJson(rs.getString("entry_cache_ids_json"))
                .ruleBundleHash(rs.getString("rule_bundle_hash"))
                .build();
    }

    private static boolean detectPostgres(DataSource dataSource) {
        try (java.sql.Connection conn = dataSource.getConnection()) {
            String product = conn.getMetaData().getDatabaseProductName();
            return product != null && product.toLowerCase().contains("postgresql");
        } catch (Exception e) {
            return false;
        }
    }

    /** 生成 count 个逗号分隔的占位符（IN 批量查询用） */
    private static String placeholders(int count) {
        StringBuilder in = new StringBuilder(count * 2);
        for (int i = 0; i < count; i++) {
            in.append(i > 0 ? ",?" : "?");
        }
        return in.toString();
    }

    /** 过滤 null/空白并去重（保持入参顺序），空集合返回不可变空 List */
    private static List<String> normalizeStrings(Collection<String> values) {
        if (values == null || values.isEmpty()) {
            return List.of();
        }
        return values.stream()
                .filter(v -> v != null && !v.isBlank())
                .map(String::trim)
                .distinct()
                .toList();
    }
}
