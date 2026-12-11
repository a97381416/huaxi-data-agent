package com.llmetor.dataagent.dataagent.review.precheck.queue;

import lombok.extern.slf4j.Slf4j;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

import javax.sql.DataSource;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.LocalDateTime;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * 预审任务队列存储（agentx_review_precheck_job 全部读写 SQL 收口）。
 *
 * <p>三道防重锁中的两道由本类落地：</p>
 * <ul>
 *   <li><b>PG {@code FOR UPDATE SKIP LOCKED}</b> 抢单防多 Worker 重复消费；
 *       H2 单测环境不支持时自动回退「条件 UPDATE CAS」抢占（语义等价）；</li>
 *   <li><b>租约 lease_until</b> 防宕机僵死：Worker 抢单写租约，轮询器回收过期 RUNNING；
 *       部分唯一索引 {@code uk_precheck_job_active_dedup}（PG）兜底防重复入队，
 *       应用层在插入冲突时按「同指纹已活跃」静默跳过。</li>
 * </ul>
 */
@Slf4j
@Component
public class PrecheckJobStore {

    /** 抢单引用：仅含派发所需最小列 */
    public record LedgerRef(String ledgerId, String instanceId, String taskId) {
    }

    private final JdbcTemplate jdbc;
    /** H2 等环境不支持 SKIP LOCKED 时自动降级为纯 CAS 抢占（PG 生产恒为 true） */
    private volatile boolean skipLockedSupported = true;

    public PrecheckJobStore(DataSource dataSource) {
        this.jdbc = new JdbcTemplate(dataSource);
    }

    // ────────────────────────── 查询 ──────────────────────────

    /** 台账最近一条 Job（任意状态），无则 empty */
    public Optional<PrecheckJob> findLatestByLedger(String ledgerId) {
        List<PrecheckJob> rows = jdbc.query(
                "SELECT * FROM agentx_review_precheck_job WHERE ledger_id = ? ORDER BY id DESC LIMIT 1",
                (rs, i) -> mapRow(rs), ledgerId);
        return rows.isEmpty() ? Optional.empty() : Optional.of(rows.get(0));
    }

    /**
     * 按任务批量查最新一条 Job（待办卡片读取 QUEUED/RUNNING 实时进度、详情卡防重复入队）。
     *
     * <p>单条 {@code task_id IN (...)} 查询拉回这批任务的全部 Job 后，在内存按 {@code id DESC}
     * 取每个 taskId 的首行（与 {@link #findLatestByLedger} 的「最新一条」语义一致）；
     * 空集合（含全空值）返回空 Map 且不发 SQL。</p>
     */
    public Map<String, PrecheckJob> findLatestByTaskIds(Collection<String> taskIds) {
        if (taskIds == null || taskIds.isEmpty()) {
            return Map.of();
        }
        List<String> ids = taskIds.stream()
                .filter(t -> t != null && !t.isBlank())
                .map(String::trim)
                .distinct()
                .toList();
        if (ids.isEmpty()) {
            return Map.of();
        }
        StringBuilder in = new StringBuilder(ids.size() * 2);
        for (int i = 0; i < ids.size(); i++) {
            in.append(i > 0 ? ",?" : "?");
        }
        List<PrecheckJob> rows = jdbc.query(
                "SELECT * FROM agentx_review_precheck_job WHERE task_id IN (" + in + ") ORDER BY id DESC",
                (rs, i) -> mapRow(rs), ids.toArray());
        Map<String, PrecheckJob> latestByTask = new LinkedHashMap<>();
        for (PrecheckJob row : rows) { // id DESC → 首行即该任务最新 Job
            latestByTask.putIfAbsent(row.getTaskId(), row);
        }
        return latestByTask;
    }

    /** 该台账是否存在已完成的终态 Job（DONE / PARTIAL_DONE），用于 RESUBMIT 判定 */
    public boolean hasTerminalSuccess(String ledgerId) {
        Integer count = jdbc.queryForObject(
                "SELECT COUNT(*) FROM agentx_review_precheck_job "
                        + "WHERE ledger_id = ? AND status IN ('DONE','PARTIAL_DONE')",
                Integer.class, ledgerId);
        return count != null && count > 0;
    }

    /** 全部 QUEUED Job 的台账引用（供轮询器核对撤回/办结后取消遗留单） */
    public List<LedgerRef> findQueuedLedgerRefs() {
        return jdbc.query(
                "SELECT DISTINCT ledger_id, instance_id, task_id FROM agentx_review_precheck_job "
                        + "WHERE status = 'QUEUED'",
                (rs, i) -> new LedgerRef(rs.getString("ledger_id"),
                        rs.getString("instance_id"), rs.getString("task_id")));
    }

    /** 按状态计数（测试与运维自检用） */
    public int countByStatus(String status) {
        Integer count = jdbc.queryForObject(
                "SELECT COUNT(*) FROM agentx_review_precheck_job WHERE status = ?",
                Integer.class, status);
        return count == null ? 0 : count;
    }

    // ────────────────────────── 入队与取消 ──────────────────────────

    /**
     * 新任务入队。撞上 PG 部分唯一索引 uk_precheck_job_active_dedup（同 task+指纹+规则组合已有活跃 Job）
     * 时视为并发重复入队，静默跳过。
     */
    public boolean insert(PrecheckJob job) {
        try {
            jdbc.update("INSERT INTO agentx_review_precheck_job "
                            + "(task_id, ledger_id, instance_id, trigger_type, priority, ledger_fingerprint, "
                            + " rule_bundle_hash, status, total_entries, done_entries, retry_count, created_at, updated_at) "
                            + "VALUES (?,?,?,?,?,?,?,?,?,0,0,?,?)",
                    job.getTaskId(), job.getLedgerId(), job.getInstanceId(), job.getTriggerType(),
                    job.getPriority(), job.getLedgerFingerprint(), job.getRuleBundleHash(),
                    PrecheckJob.STATUS_QUEUED, job.getTotalEntries(),
                    LocalDateTime.now(), LocalDateTime.now());
            return true;
        } catch (DataIntegrityViolationException e) {
            log.warn("[precheck] 重复入队被唯一索引拦截 taskId={} ledger={} fingerprint={}",
                    job.getTaskId(), job.getLedgerId(), job.getLedgerFingerprint());
            return false;
        }
    }

    /** 取消该台账全部 QUEUED 单（指纹变化插新单前调用；任务撤回/办结时调用） */
    public int cancelQueuedByLedger(String ledgerId, String reason) {
        return jdbc.update("UPDATE agentx_review_precheck_job "
                        + "SET status = ?, error_message = ?, updated_at = ? "
                        + "WHERE ledger_id = ? AND status = ?",
                PrecheckJob.STATUS_CANCELLED, reason, LocalDateTime.now(),
                ledgerId, PrecheckJob.STATUS_QUEUED);
    }

    /**
     * 作废「终态完成但汇总缺失/为空」的陈旧 Job（残缺缓存自愈重入队前调用）。
     *
     * <p>部分唯一索引 {@code uk_precheck_job_active_dedup} 覆盖 DONE / PARTIAL_DONE，
     * 若不清掉旧终态行，同 {@code (task_id, ledger_fingerprint, rule_bundle_hash)} 的
     * ON_DEMAND 新单会被唯一索引静默拦截，单据永久卡在空预审态。</p>
     *
     * <p>并发安全：只做「DONE/PARTIAL_DONE → CANCELLED」的条件更新（CANCELLED 不在索引覆盖范围），
     * 多实例同时自愈时仍由唯一索引兜底，绝不会产生两条活跃单。</p>
     *
     * @return 是否实际作废（旧单已非终态完成态 / id 为空时返回 false）
     */
    public boolean invalidateStaleCompletedJob(Long jobId, String reason, LocalDateTime now) {
        if (jobId == null) {
            return false;
        }
        return jdbc.update("UPDATE agentx_review_precheck_job "
                        + "SET status = ?, lease_until = NULL, worker_id = NULL, error_message = ?, updated_at = ? "
                        + "WHERE id = ? AND status IN (?, ?)",
                PrecheckJob.STATUS_CANCELLED, truncate(reason), now,
                jobId, PrecheckJob.STATUS_DONE, PrecheckJob.STATUS_PARTIAL_DONE) > 0;
    }

    /**
     * 回收租约过期的僵死 RUNNING 单（lease_until < now）→ 重置回 QUEUED 等待重抢。
     */
    public int reclaimExpiredLeases(LocalDateTime now) {
        return jdbc.update("UPDATE agentx_review_precheck_job "
                        + "SET status = ?, lease_until = NULL, worker_id = NULL, updated_at = ? "
                        + "WHERE status = ? AND lease_until IS NOT NULL AND lease_until < ?",
                PrecheckJob.STATUS_QUEUED, now, PrecheckJob.STATUS_RUNNING, now);
    }

    /**
     * 把到期可重试的 FAILED 单重排回 QUEUED（retry_count &lt; maxRetries 且退避时间已到）。
     * 超限 FAILED 不在重排范围，由 {@link #findRetryExhaustedIds} 告警。
     */
    public int requeueRetryable(int maxRetries, LocalDateTime now) {
        return jdbc.update("UPDATE agentx_review_precheck_job "
                        + "SET status = ?, next_retry_at = NULL, updated_at = ? "
                        + "WHERE status = ? AND retry_count < ? "
                        + "AND next_retry_at IS NOT NULL AND next_retry_at <= ?",
                PrecheckJob.STATUS_QUEUED, now, PrecheckJob.STATUS_FAILED, maxRetries, now);
    }

    /** 重试次数耗尽的 FAILED 单 ID（轮询器每轮告警去重后输出） */
    public List<Long> findRetryExhaustedIds(int maxRetries) {
        return jdbc.queryForList("SELECT id FROM agentx_review_precheck_job "
                        + "WHERE status = ? AND retry_count >= ?",
                Long.class, PrecheckJob.STATUS_FAILED, maxRetries);
    }

    // ────────────────────────── 抢单与执行 ──────────────────────────

    /**
     * Worker 抢单：按 priority DESC + created_at ASC 锁定 1 条 QUEUED 转 RUNNING 并写租约。
     * 命中失败（无单/被并发抢占）返回 empty。
     *
     * <p>事务包裹使 FOR UPDATE SKIP LOCKED 的行级锁横跨「选单 → CAS 转 RUNNING」全程；
     * 无事务代理的环境（单测手动 new）自动退化为纯 CAS 抢占，互斥语义不变。</p>
     */
    @Transactional
    public Optional<PrecheckJob> claimNext(String workerId, int leaseSeconds, LocalDateTime now) {
        Long jobId = selectClaimCandidate(now);
        if (jobId == null) {
            return Optional.empty();
        }
        // CAS 守护：即便无行级锁（SKIP LOCKED 不可用时），并发场景也只有一个 UPDATE 能命中 QUEUED 状态
        int updated = jdbc.update("UPDATE agentx_review_precheck_job "
                        + "SET status = ?, worker_id = ?, lease_until = ?, updated_at = ? "
                        + "WHERE id = ? AND status = ?",
                PrecheckJob.STATUS_RUNNING, workerId, now.plusSeconds(leaseSeconds), now,
                jobId, PrecheckJob.STATUS_QUEUED);
        if (updated == 0) {
            return Optional.empty();
        }
        return Optional.ofNullable(getById(jobId));
    }

    /** 执行中续租（每处理完 1 条条目调用），返回 false 表示租约已被回收（本轮放弃落库） */
    public boolean renewLease(Long jobId, String workerId, int leaseSeconds, LocalDateTime now) {
        return jdbc.update("UPDATE agentx_review_precheck_job "
                        + "SET lease_until = ?, updated_at = ? "
                        + "WHERE id = ? AND worker_id = ? AND status = ?",
                now.plusSeconds(leaseSeconds), now, jobId, workerId, PrecheckJob.STATUS_RUNNING) > 0;
    }

    /** 增量进度 + 顺带续租 */
    public boolean updateProgress(Long jobId, String workerId, int doneEntries, int leaseRenewSeconds, LocalDateTime now) {
        return jdbc.update("UPDATE agentx_review_precheck_job "
                        + "SET done_entries = ?, lease_until = ?, updated_at = ? "
                        + "WHERE id = ? AND worker_id = ? AND status = ?",
                doneEntries, now.plusSeconds(leaseRenewSeconds), now,
                jobId, workerId, PrecheckJob.STATUS_RUNNING) > 0;
    }

    /** 完成：done >= total → DONE，否则 PARTIAL_DONE（均为稳定终态，清租约） */
    public boolean complete(Long jobId, String workerId, int doneEntries, LocalDateTime now) {
        return complete(jobId, workerId, doneEntries, false, now);
    }

    /**
     * 完成并区分部分降级（GAP-02）：全部条目成功处理且无降级 → DONE；
     * 任一条目降级（损坏/加密/超限等永久性失败被隔离）→ PARTIAL_DONE（稳定终态不再自动重跑）；
     * 涉密/空缺等业务预期标黄属正常处理，仍算 DONE。
     */
    public boolean complete(Long jobId, String workerId, int doneEntries, boolean hasDegraded, LocalDateTime now) {
        String status = doneEntries >= peekTotalEntries(jobId) && !hasDegraded
                ? PrecheckJob.STATUS_DONE : PrecheckJob.STATUS_PARTIAL_DONE;
        return jdbc.update("UPDATE agentx_review_precheck_job "
                        + "SET status = ?, done_entries = ?, lease_until = NULL, updated_at = ? "
                        + "WHERE id = ? AND worker_id = ? AND status = ?",
                status, doneEntries, now, jobId, workerId, PrecheckJob.STATUS_RUNNING) > 0;
    }

    /** Worker 执行中发现任务已撤回/办结 → 立即中止并放弃落库（反向禁止项） */
    public boolean markCancelledByWorker(Long jobId, String workerId, String reason, LocalDateTime now) {
        return jdbc.update("UPDATE agentx_review_precheck_job "
                        + "SET status = ?, error_message = ?, lease_until = NULL, updated_at = ? "
                        + "WHERE id = ? AND worker_id = ? AND status = ?",
                PrecheckJob.STATUS_CANCELLED, reason, now, jobId, workerId, PrecheckJob.STATUS_RUNNING) > 0;
    }

    /**
     * 执行失败：retry_count+1；未超限则按指数退避安排 next_retry_at（轮询器到点重排）；
     * 超限置 FAILED 终态（不再重排，由轮询器告警）。返回是否仍可重试。
     */
    public boolean markFailed(Long jobId, String workerId, String error, int maxRetries,
                              long backoffBaseSeconds, LocalDateTime now) {
        int newRetryCount = peekRetryCount(jobId) + 1;
        boolean retryable = newRetryCount < maxRetries;
        LocalDateTime nextRetryAt = retryable
                ? now.plusSeconds(backoffBaseSeconds * (1L << Math.min(newRetryCount, 6)))
                : null;
        int updated = jdbc.update("UPDATE agentx_review_precheck_job "
                        + "SET status = ?, retry_count = ?, error_message = ?, next_retry_at = ?, "
                        + "lease_until = NULL, worker_id = NULL, updated_at = ? "
                        + "WHERE id = ? AND worker_id = ? AND status = ?",
                PrecheckJob.STATUS_FAILED, newRetryCount, truncate(error), nextRetryAt, now,
                jobId, workerId, PrecheckJob.STATUS_RUNNING);
        return updated > 0 && retryable;
    }

    // ────────────────────────── 内部 ──────────────────────────

    /** 选出下一个待抢单 ID：先试 FOR UPDATE SKIP LOCKED（PG 行级锁防并发双读），失败降级纯 CAS */
    private Long selectClaimCandidate(LocalDateTime now) {
        if (skipLockedSupported) {
            try {
                return queryClaimCandidate(now, true);
            } catch (Exception e) {
                String msg = e.getMessage() == null ? "" : e.getMessage();
                if (msg.contains("SKIP") || msg.contains("syntax") || msg.contains("Syntax")
                        || msg.contains("expected") || msg.toLowerCase().contains("lock")) {
                    log.warn("[precheck] 当前数据库不支持 FOR UPDATE SKIP LOCKED，回退 CAS 抢占：{}", msg);
                    skipLockedSupported = false;
                } else {
                    throw e;
                }
            }
        }
        return queryClaimCandidate(now, false);
    }

    private Long queryClaimCandidate(LocalDateTime now, boolean skipLocked) {
        String sql = "SELECT id FROM agentx_review_precheck_job "
                + "WHERE status = ? AND (next_retry_at IS NULL OR next_retry_at <= ?) "
                + "ORDER BY priority DESC, created_at ASC LIMIT 1";
        if (skipLocked) {
            sql = sql + " FOR UPDATE SKIP LOCKED";
        }
        List<Long> ids = jdbc.queryForList(sql, Long.class, PrecheckJob.STATUS_QUEUED, now);
        return ids.isEmpty() ? null : ids.get(0);
    }

    private PrecheckJob getById(Long id) {
        List<PrecheckJob> rows = jdbc.query(
                "SELECT * FROM agentx_review_precheck_job WHERE id = ?",
                (rs, i) -> mapRow(rs), id);
        return rows.isEmpty() ? null : rows.get(0);
    }

    private int peekTotalEntries(Long jobId) {
        List<Integer> rows = jdbc.queryForList(
                "SELECT total_entries FROM agentx_review_precheck_job WHERE id = ?", Integer.class, jobId);
        return rows.isEmpty() ? 0 : rows.get(0);
    }

    private int peekRetryCount(Long jobId) {
        List<Integer> rows = jdbc.queryForList(
                "SELECT retry_count FROM agentx_review_precheck_job WHERE id = ?", Integer.class, jobId);
        return rows.isEmpty() ? 0 : rows.get(0);
    }

    private PrecheckJob mapRow(ResultSet rs) throws SQLException {
        return PrecheckJob.builder()
                .id(rs.getLong("id"))
                .taskId(rs.getString("task_id"))
                .ledgerId(rs.getString("ledger_id"))
                .instanceId(rs.getString("instance_id"))
                .triggerType(rs.getString("trigger_type"))
                .priority(rs.getInt("priority"))
                .ledgerFingerprint(rs.getString("ledger_fingerprint"))
                .ruleBundleHash(rs.getString("rule_bundle_hash"))
                .status(rs.getString("status"))
                .totalEntries(rs.getInt("total_entries"))
                .doneEntries(rs.getInt("done_entries"))
                .retryCount(rs.getInt("retry_count"))
                .nextRetryAt(toLocalDateTime(rs.getTimestamp("next_retry_at")))
                .leaseUntil(toLocalDateTime(rs.getTimestamp("lease_until")))
                .workerId(rs.getString("worker_id"))
                .errorMessage(rs.getString("error_message"))
                .createdAt(toLocalDateTime(rs.getTimestamp("created_at")))
                .updatedAt(toLocalDateTime(rs.getTimestamp("updated_at")))
                .build();
    }

    private static LocalDateTime toLocalDateTime(Timestamp ts) {
        return ts == null ? null : ts.toLocalDateTime();
    }

    private static String truncate(String message) {
        if (message == null) {
            return "unknown error";
        }
        return message.length() > 990 ? message.substring(0, 990) : message;
    }
}
