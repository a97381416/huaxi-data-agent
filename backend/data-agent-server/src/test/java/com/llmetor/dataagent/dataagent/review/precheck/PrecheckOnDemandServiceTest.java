package com.llmetor.dataagent.dataagent.review.precheck;

import com.llmetor.dataagent.dataagent.review.precheck.cache.PrecheckCacheStore;
import com.llmetor.dataagent.dataagent.review.precheck.cache.PrecheckSummaryRecord;
import com.llmetor.dataagent.dataagent.review.precheck.poll.HuaxiTaskReadRepository;
import com.llmetor.dataagent.dataagent.review.precheck.queue.PrecheckJob;
import com.llmetor.dataagent.dataagent.review.precheck.queue.PrecheckJobStore;
import com.llmetor.dataagent.dataagent.review.precheck.support.PrecheckTestDb;
import com.llmetor.dataagent.dataagent.review.rule.JdbcReviewRuleReader;
import com.llmetor.dataagent.dataagent.review.rule.RuleCodeMatcher;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;

import javax.sql.DataSource;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * ON_DEMAND 按需预审入队单测（H2 内存库，手动 new 各 Store 构造）。
 *
 * <p>覆盖计划块 1 判定顺序：无缓存无 Job → 入队；已有 summary → 跳过；
 * 已有活跃 Job → 复用；连续两次调用幂等（不重复插单）；台账无条目 → 不入队。</p>
 */
class PrecheckOnDemandServiceTest {

    private static final long LEDGER = 8800123L;
    private static final String LEDGER_ID = String.valueOf(LEDGER);
    private static final String TASK_ID = "1908812001";
    private static final String INSTANCE_ID = "7700123";

    private JdbcTemplate jdbc;
    private PrecheckCacheStore cacheStore;
    private PrecheckJobStore jobStore;
    private PrecheckOnDemandService service;

    @BeforeEach
    void setUp() {
        DataSource ds = PrecheckTestDb.createDataSource();
        PrecheckTestDb.createAllTables(ds);
        jdbc = new JdbcTemplate(ds);
        HuaxiTaskReadRepository repository = new HuaxiTaskReadRepository(ds);
        cacheStore = new PrecheckCacheStore(ds);
        jobStore = new PrecheckJobStore(ds);
        RuleCodeMatcher matcher = new RuleCodeMatcher(new JdbcReviewRuleReader(ds), repository);
        service = new PrecheckOnDemandService(cacheStore, jobStore, repository, matcher);
    }

    @Test
    @DisplayName("块1-a：无 summary 无 Job → 入队 ON_DEMAND/priority=90/QUEUED/totalEntries=条目数")
    void enqueuesWhenNoSummaryAndNoActiveJob() {
        insertEntries(3);

        Optional<PrecheckJob> result = service.ensureEnqueued(TASK_ID, LEDGER_ID, INSTANCE_ID);

        assertThat(result).isPresent();
        PrecheckJob job = result.orElseThrow();
        assertThat(job.getId()).isNotNull();
        assertThat(job.getTaskId()).isEqualTo(TASK_ID);
        assertThat(job.getLedgerId()).isEqualTo(LEDGER_ID);
        assertThat(job.getInstanceId()).isEqualTo(INSTANCE_ID);
        assertThat(job.getTriggerType()).isEqualTo(PrecheckJob.TRIGGER_ON_DEMAND);
        assertThat(job.getPriority()).isEqualTo(90);
        assertThat(job.getStatus()).isEqualTo(PrecheckJob.STATUS_QUEUED);
        assertThat(job.getTotalEntries()).isEqualTo(3);
        assertThat(job.getLedgerFingerprint()).hasSize(64); // SHA-256 十六进制
        assertThat(job.getRuleBundleHash()).hasSize(64);
        assertThat(jobStore.countByStatus(PrecheckJob.STATUS_QUEUED)).isEqualTo(1);
    }

    @Test
    @DisplayName("块1-b：已有 DONE summary → 返回 empty 且不插单")
    void skipsWhenSummaryAlreadyCached() {
        insertEntries(2);
        assertThat(cacheStore.upsertSummary(summary())).isTrue();

        assertThat(service.ensureEnqueued(TASK_ID, LEDGER_ID, INSTANCE_ID)).isEmpty();
        assertThat(jobStore.countByStatus(PrecheckJob.STATUS_QUEUED)).isZero();
    }

    @Test
    @DisplayName("块1-c：已有 QUEUED Job → 直接复用该 Job，不插新单")
    void reusesActiveQueuedJob() {
        insertEntries(2);
        jobStore.insert(existingJob(PrecheckJob.TRIGGER_SUBMIT, 50, 2));
        PrecheckJob existing = jobStore.findLatestByTaskIds(List.of(TASK_ID)).get(TASK_ID);
        assertThat(existing).isNotNull();

        Optional<PrecheckJob> result = service.ensureEnqueued(TASK_ID, LEDGER_ID, INSTANCE_ID);

        assertThat(result).isPresent();
        assertThat(result.orElseThrow().getId()).isEqualTo(existing.getId());
        assertThat(result.orElseThrow().getTriggerType()).isEqualTo(PrecheckJob.TRIGGER_SUBMIT);
        assertThat(jobStore.countByStatus(PrecheckJob.STATUS_QUEUED)).isEqualTo(1);
    }

    @Test
    @DisplayName("块1-d：连续两次 ensureEnqueued → 第二次复用首单（幂等，不重复插单）")
    void idempotentOnRepeatedCalls() {
        insertEntries(4);

        PrecheckJob first = service.ensureEnqueued(TASK_ID, LEDGER_ID, INSTANCE_ID).orElseThrow();
        PrecheckJob second = service.ensureEnqueued(TASK_ID, LEDGER_ID, INSTANCE_ID).orElseThrow();

        assertThat(second.getId()).isEqualTo(first.getId());
        assertThat(second.getTriggerType()).isEqualTo(PrecheckJob.TRIGGER_ON_DEMAND);
        assertThat(jobStore.countByStatus(PrecheckJob.STATUS_QUEUED)).isEqualTo(1);
    }

    @Test
    @DisplayName("块1-e：台账无有效条目 → 不入队返回 empty")
    void skipsWhenNoEntries() {
        // 不写 doc_file_entry：台账无条目
        assertThat(service.ensureEnqueued(TASK_ID, LEDGER_ID, INSTANCE_ID)).isEmpty();
        assertThat(jobStore.countByStatus(PrecheckJob.STATUS_QUEUED)).isZero();
    }

    @Test
    @DisplayName("块1-f：summary 缺失 + 最新 Job=DONE → 旧 Job 标 CANCELLED(SUMMARY_MISSING_SELF_HEAL) 并重入队 ON_DEMAND")
    void selfHealsStaleDoneJobWhenSummaryMissing() {
        insertEntries(2);
        PrecheckJob stale = staleTerminalJob(PrecheckJob.STATUS_DONE);

        Optional<PrecheckJob> result = service.ensureEnqueued(TASK_ID, LEDGER_ID, INSTANCE_ID);

        assertThat(result).isPresent();
        PrecheckJob fresh = result.orElseThrow();
        assertThat(fresh.getId()).isNotEqualTo(stale.getId());
        assertThat(fresh.getTriggerType()).isEqualTo(PrecheckJob.TRIGGER_ON_DEMAND);
        assertThat(fresh.getPriority()).isEqualTo(90);
        assertThat(fresh.getStatus()).isEqualTo(PrecheckJob.STATUS_QUEUED);
        // 旧终态被作废（解除部分唯一索引 uk_precheck_job_active_dedup 占用）并留痕原因
        assertThat(jobStatus(stale.getId())).isEqualTo(PrecheckJob.STATUS_CANCELLED);
        assertThat(jobErrorMessage(stale.getId()))
                .isEqualTo(PrecheckOnDemandService.REASON_SUMMARY_MISSING_SELF_HEAL);
        assertThat(jobStore.countByStatus(PrecheckJob.STATUS_QUEUED)).isEqualTo(1);
        assertThat(jobStore.countByStatus(PrecheckJob.STATUS_DONE)).isZero();
    }

    @Test
    @DisplayName("块1-g：summary 缺失 + 最新 Job=PARTIAL_DONE → 同样自愈作废并重入队")
    void selfHealsStalePartialDoneJobWhenSummaryMissing() {
        insertEntries(3);
        PrecheckJob stale = staleTerminalJob(PrecheckJob.STATUS_PARTIAL_DONE);

        Optional<PrecheckJob> result = service.ensureEnqueued(TASK_ID, LEDGER_ID, INSTANCE_ID);

        assertThat(result).isPresent();
        assertThat(result.orElseThrow().getTriggerType()).isEqualTo(PrecheckJob.TRIGGER_ON_DEMAND);
        assertThat(jobStatus(stale.getId())).isEqualTo(PrecheckJob.STATUS_CANCELLED);
        assertThat(jobErrorMessage(stale.getId()))
                .isEqualTo(PrecheckOnDemandService.REASON_SUMMARY_MISSING_SELF_HEAL);
        assertThat(jobStore.countByStatus(PrecheckJob.STATUS_QUEUED)).isEqualTo(1);
    }

    @Test
    @DisplayName("块1-h：summary 已存在时终态 Job 不被误伤（不取消、不重入队）")
    void doesNotInvalidateTerminalJobWhenSummaryExists() {
        insertEntries(2);
        PrecheckJob stale = staleTerminalJob(PrecheckJob.STATUS_DONE);
        assertThat(cacheStore.upsertSummary(summary())).isTrue();

        assertThat(service.ensureEnqueued(TASK_ID, LEDGER_ID, INSTANCE_ID)).isEmpty();

        assertThat(jobStatus(stale.getId())).isEqualTo(PrecheckJob.STATUS_DONE);
        assertThat(jobStore.countByStatus(PrecheckJob.STATUS_CANCELLED)).isZero();
        assertThat(jobStore.countByStatus(PrecheckJob.STATUS_QUEUED)).isZero();
    }

    // ────────────────────────── 夹具 ──────────────────────────

    /** 插入一条 Job 并把它改成历史终态（DONE / PARTIAL_DONE），返回该行 */
    private PrecheckJob staleTerminalJob(String terminalStatus) {
        jobStore.insert(existingJob(PrecheckJob.TRIGGER_SUBMIT, 50, 2));
        PrecheckJob stale = jobStore.findLatestByTaskIds(List.of(TASK_ID)).get(TASK_ID);
        assertThat(stale).isNotNull();
        jdbc.update("UPDATE agentx_review_precheck_job SET status = ? WHERE id = ?",
                terminalStatus, stale.getId());
        return stale;
    }

    private String jobStatus(long jobId) {
        return jdbc.queryForObject(
                "SELECT status FROM agentx_review_precheck_job WHERE id = ?", String.class, jobId);
    }

    private String jobErrorMessage(long jobId) {
        return jdbc.queryForObject(
                "SELECT error_message FROM agentx_review_precheck_job WHERE id = ?", String.class, jobId);
    }

    private void insertEntries(int count) {
        for (int i = 1; i <= count; i++) {
            PrecheckTestDb.insertEntry(jdbc, 9000L + i, LEDGER, "DOC_FEASIBILITY", "可研批复",
                    "https://huaxi.test/e" + i + ".pdf", LocalDateTime.now());
        }
    }

    private PrecheckJob existingJob(String trigger, int priority, int totalEntries) {
        return PrecheckJob.builder()
                .taskId(TASK_ID).ledgerId(LEDGER_ID).instanceId(INSTANCE_ID)
                .triggerType(trigger).priority(priority)
                .ledgerFingerprint("fp-existing").ruleBundleHash("rb-existing")
                .totalEntries(totalEntries).build();
    }

    private PrecheckSummaryRecord summary() {
        return PrecheckSummaryRecord.builder()
                .taskId(TASK_ID).ledgerId(LEDGER_ID).jobId(1L)
                .bucketCode("P4_NORMAL").tagsJson("[]").coverBrief("共 2 份：🟢2 🟡0 🔴0")
                .greenCount(2).yellowCount(0).redCount(0)
                .overallAction("APPROVE").recommendedApproversJson("[]")
                .entryCacheIdsJson("[]").ruleBundleHash("RB-EXISTING").build();
    }
}
