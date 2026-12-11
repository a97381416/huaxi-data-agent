package com.llmetor.dataagent.dataagent.review.precheck.poll;

import com.llmetor.dataagent.dataagent.review.precheck.PrecheckProperties;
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
import java.util.Map;
import java.util.stream.Collectors;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * TC-1.3 / TC-1.4：增量水位线防刷爆 + 指纹/规则变化取消重排 + 撤回取消遗留单 + 租约僵死回收。
 */
class PrecheckPollSchedulerTest {

    private static final LocalDateTime WATERMARK = LocalDateTime.of(2026, 1, 15, 0, 0);
    private static final String WATERMARK_TEXT = "2026-01-15 00:00:00";

    private JdbcTemplate jdbc;
    private PrecheckJobStore jobStore;
    private PrecheckPollScheduler scheduler;

    @BeforeEach
    void setUp() {
        DataSource ds = PrecheckTestDb.createDataSource();
        PrecheckTestDb.createAllTables(ds);
        jdbc = new JdbcTemplate(ds);
        jobStore = new PrecheckJobStore(ds);
        HuaxiTaskReadRepository repository = new HuaxiTaskReadRepository(ds);
        RuleCodeMatcher matcher = new RuleCodeMatcher(new JdbcReviewRuleReader(ds), repository);

        PrecheckProperties properties = new PrecheckProperties();
        properties.setPollStartTime(WATERMARK_TEXT);

        scheduler = new PrecheckPollScheduler(properties, () -> true, repository, jobStore, matcher);
    }

    private void seedActiveLedger(long ledgerId, LocalDateTime updateTime, String categoryCode, String categoryName) {
        PrecheckTestDb.insertActiveLedger(jdbc, 5000L + ledgerId, 6000L + ledgerId, 7000L + ledgerId,
                ledgerId, updateTime);
        PrecheckTestDb.insertEntry(jdbc, 8000L + ledgerId, ledgerId, categoryCode, categoryName,
                "file://" + ledgerId + ".pdf", updateTime);
    }

    private List<Map<String, Object>> allJobs() {
        return jdbc.queryForList("SELECT * FROM agentx_review_precheck_job ORDER BY id");
    }

    private Map<String, Object> singleJob() {
        List<Map<String, Object>> jobs = allJobs();
        assertThat(jobs).hasSize(1);
        return jobs.get(0);
    }

    @Test
    @DisplayName("TC-1.3：水位线前 3 条存量 + 水位线后 1 条新提交 → 仅自动入队 1 条；连扫 5 轮仍只有 1 条")
    void tc13_watermarkOnlyConsumesNewSubmissions() {
        String code = "DOC_LAND_APPROVAL";
        seedActiveLedger(1L, WATERMARK.minusHours(1), code, "用地批准书");   // 存量：早于水位线
        seedActiveLedger(2L, WATERMARK.minusDays(2), code, "用地批准书");    // 存量
        seedActiveLedger(3L, WATERMARK.minusMinutes(30), code, "用地批准书"); // 存量
        seedActiveLedger(4L, WATERMARK.plusMinutes(5), code, "用地批准书");   // 新提交：晚于水位线
        PrecheckTestDb.insertEnabledRule(jdbc, code, "用地批准书", 1);

        scheduler.doPoll();

        assertThat(jobStore.countByStatus(PrecheckJob.STATUS_QUEUED)).isEqualTo(1);
        Map<String, Object> job = singleJob();
        assertThat(job.get("LEDGER_ID")).isEqualTo("4");
        assertThat(job.get("TRIGGER_TYPE")).isEqualTo(PrecheckJob.TRIGGER_SUBMIT);
        assertThat(job.get("PRIORITY")).isEqualTo(50);

        // 连扫 5 轮：同指纹防重复入队，仍只有 1 条 Job
        for (int round = 0; round < 5; round++) {
            scheduler.doPoll();
        }
        assertThat(allJobs()).hasSize(1);
        assertThat(jobStore.countByStatus(PrecheckJob.STATUS_QUEUED)).isEqualTo(1);
    }

    @Test
    @DisplayName("TC-1.4a：修改条目 file_url（指纹变化）→ 旧 QUEUED 置 CANCELLED 并生成新指纹 Job")
    void tc14a_fingerprintChangeCancelsAndReplaces() {
        String code = "DOC_BID_AGREEMENT";
        seedActiveLedger(9L, WATERMARK.plusMinutes(1), code, "招标代理委托协议");
        PrecheckTestDb.insertEnabledRule(jdbc, code, "招标代理委托协议", 1);
        scheduler.doPoll();

        Map<String, Object> oldJob = singleJob();
        String oldFingerprint = (String) oldJob.get("LEDGER_FINGERPRINT");
        assertThat(oldJob.get("STATUS")).isEqualTo(PrecheckJob.STATUS_QUEUED);

        // 申报员替换了附件并重提
        jdbc.update("UPDATE doc_file_entry SET file_url = ?, update_time = ? WHERE ledger_id = ?",
                "file://replaced.pdf", WATERMARK.plusMinutes(10), "9");

        scheduler.doPoll();

        List<Map<String, Object>> jobs = allJobs();
        assertThat(jobs).hasSize(2);
        Map<String, Map<String, Object>> byStatus = jobs.stream()
                .collect(Collectors.toMap(j -> (String) j.get("STATUS"), j -> j, (a, b) -> a));
        assertThat(byStatus).containsKeys(PrecheckJob.STATUS_CANCELLED, PrecheckJob.STATUS_QUEUED);
        assertThat(byStatus.get(PrecheckJob.STATUS_CANCELLED).get("ID")).isEqualTo(oldJob.get("ID"));
        String newFingerprint = (String) byStatus.get(PrecheckJob.STATUS_QUEUED).get("LEDGER_FINGERPRINT");
        assertThat(newFingerprint).isNotEqualTo(oldFingerprint);
    }

    @Test
    @DisplayName("TC-1.4b：任务撤回（ru_task 不再 running）→ 遗留 QUEUED 置 CANCELLED，不再入新单")
    void tc14b_withdrawnTaskCancelsQueuedJob() {
        String code = "DOC_EIA_APPROVAL";
        seedActiveLedger(11L, WATERMARK.plusMinutes(1), code, "环境影响评价批复");
        scheduler.doPoll();
        assertThat(jobStore.countByStatus(PrecheckJob.STATUS_QUEUED)).isEqualTo(1);

        // 申报员撤回任务
        jdbc.update("UPDATE ru_task SET status = 'completed' WHERE id = ?", 5000L + 11L);

        scheduler.doPoll();

        assertThat(jobStore.countByStatus(PrecheckJob.STATUS_CANCELLED)).isEqualTo(1);
        assertThat(allJobs()).hasSize(1); // 无新单生成
    }

    @Test
    @DisplayName("TC-1.4c：规则发版（rule_version 1→2）→ 取消旧单并以 RULE_UPDATE(60) 重新入队")
    void tc14c_ruleVersionBumpTriggersRuleUpdateRequeue() {
        String code = "DOC_LAND_APPROVAL";
        seedActiveLedger(12L, WATERMARK.plusMinutes(1), code, "用地批准书");
        PrecheckTestDb.insertEnabledRule(jdbc, code, "用地批准书", 1);
        scheduler.doPoll();
        Map<String, Object> oldJob = singleJob();
        assertThat(oldJob.get("STATUS")).isEqualTo(PrecheckJob.STATUS_QUEUED);

        // 管理员发布 v2 新规则（内容未变）：active_version 与生效快照版本同步刷新（对齐规则管理发布语义）
        jdbc.update("UPDATE agentx_review_rule SET active_version = 2, rule_version = 2 WHERE category_code = ?", code);

        scheduler.doPoll();

        assertThat(jobStore.countByStatus(PrecheckJob.STATUS_CANCELLED)).isEqualTo(1);
        assertThat(jobStore.countByStatus(PrecheckJob.STATUS_QUEUED)).isEqualTo(1);
        Map<String, Object> newJob = allJobs().stream()
                .filter(j -> PrecheckJob.STATUS_QUEUED.equals(j.get("STATUS")))
                .findFirst().orElseThrow();
        assertThat(newJob.get("TRIGGER_TYPE")).isEqualTo(PrecheckJob.TRIGGER_RULE_UPDATE);
        assertThat(newJob.get("PRIORITY")).isEqualTo(60);
    }

    @Test
    @DisplayName("TC-1.4d：DONE 稳定终态不被覆盖；内容再次变化 → RESUBMIT(100) 新单而非复活旧单")
    void tc14d_doneTerminalStableThenResubmit() {
        String code = "DOC_LAND_APPROVAL";
        seedActiveLedger(13L, WATERMARK.plusMinutes(1), code, "用地批准书");
        PrecheckTestDb.insertEnabledRule(jdbc, code, "用地批准书", 1);
        scheduler.doPoll();

        // 模拟 Worker 已完成（同指纹 DONE 稳定终态）
        jdbc.update("UPDATE agentx_review_precheck_job SET status = 'DONE', done_entries = 1 WHERE ledger_id = '13'");
        scheduler.doPoll();
        assertThat(jobStore.countByStatus(PrecheckJob.STATUS_DONE)).isEqualTo(1);
        assertThat(allJobs()).hasSize(1); // 指纹未变：稳定终态绝不重复消费/覆盖

        // 二次重提（内容变化）
        jdbc.update("UPDATE doc_file_entry SET file_url = ?, update_time = ? WHERE ledger_id = ?",
                "file://resubmit.pdf", WATERMARK.plusHours(2), "13");
        scheduler.doPoll();

        Map<String, Object> newJob = allJobs().stream()
                .filter(j -> PrecheckJob.STATUS_QUEUED.equals(j.get("STATUS")))
                .findFirst().orElseThrow();
        assertThat(newJob.get("TRIGGER_TYPE")).isEqualTo(PrecheckJob.TRIGGER_RESUBMIT);
        assertThat(newJob.get("PRIORITY")).isEqualTo(100);
        // 旧 DONE 单与新单指纹必须不同（内容确实变化过）
        String oldFp = allJobs().stream()
                .filter(j -> PrecheckJob.STATUS_DONE.equals(j.get("STATUS")))
                .map(j -> (String) j.get("LEDGER_FINGERPRINT"))
                .findFirst().orElseThrow();
        assertThat((String) newJob.get("LEDGER_FINGERPRINT")).isNotEqualTo(oldFp);
    }

    @Test
    @DisplayName("租约过期 1 分钟的僵死 RUNNING Job → 轮询器自动回收重排回 QUEUED 且可重抢")
    void leaseExpiredRunningJobIsReclaimed() {
        String code = "DOC_DRAWING_APPROVAL";
        seedActiveLedger(14L, WATERMARK.plusMinutes(1), code, "施工图批复");
        scheduler.doPoll();

        // 模拟 Worker 抢单后宕机：RUNNING + 租约写在过去 1 分钟
        jdbc.update("UPDATE agentx_review_precheck_job SET status = 'RUNNING', worker_id = 'dead-worker', "
                + "lease_until = ? WHERE ledger_id = '14'", LocalDateTime.now().minusMinutes(1));

        scheduler.doPoll(); // 本轮无活跃台账（ledger 14 仍活跃——注意它仍在水位线后活跃集内）

        // 回收后重排为 QUEUED（worker/租约清空）
        Map<String, Object> job = singleJob();
        assertThat(job.get("STATUS")).isEqualTo(PrecheckJob.STATUS_QUEUED);
        assertThat(job.get("WORKER_ID")).isNull();
        assertThat(job.get("LEASE_UNTIL")).isNull();

        // 重排后可再次被新 Worker 正常抢占
        var reclaimed = jobStore.claimNext("new-worker", 300, LocalDateTime.now());
        assertThat(reclaimed).isPresent();
        assertThat(reclaimed.get().getWorkerId()).isEqualTo("new-worker");
    }

    @Test
    @DisplayName("FAILED 退避到期重排 + 重试耗尽告警一次性输出")
    void failedRetryBackoffAndExhaustedAlert() {
        // 直接造一条 FAILED 单：已重试 1 次、退避时间已过
        jdbc.update("INSERT INTO agentx_review_precheck_job (task_id, ledger_id, trigger_type, priority, "
                        + "ledger_fingerprint, rule_bundle_hash, status, total_entries, retry_count, next_retry_at) "
                        + "VALUES ('5000', '77', 'SUBMIT', 50, 'fp77', 'hash77', 'FAILED', 1, 1, ?)",
                LocalDateTime.now().minusMinutes(1));

        scheduler.doPoll();
        assertThat(jobStore.countByStatus(PrecheckJob.STATUS_QUEUED)).isEqualTo(1); // 已重排
        assertThat(jobStore.countByStatus(PrecheckJob.STATUS_FAILED)).isZero();

        // 造重试耗尽单（retry_count=3 已达上限）
        jdbc.update("UPDATE agentx_review_precheck_job SET status = 'FAILED', retry_count = 3, "
                + "next_retry_at = NULL WHERE ledger_id = '77'");
        Long jobId = jdbc.queryForObject(
                "SELECT id FROM agentx_review_precheck_job WHERE ledger_id = '77'", Long.class);
        scheduler.doPoll();
        assertThat(jobStore.countByStatus(PrecheckJob.STATUS_FAILED)).isEqualTo(1); // 超限不重排
        assertThat(scheduler.snapshotAlertedJobs()).contains(jobId);                 // 告警输出一次
        scheduler.doPoll();
        assertThat(scheduler.snapshotAlertedJobs()).hasSize(1);                      // 下一轮不重复告警
    }

    @Test
    @DisplayName("P0-5a：原样重提（task_id 变更但附件指纹与规则版本未变）→ 穿透判重并以 RESUBMIT(100) 入队")
    void p05a_resubmitWithNewTaskIdAndUnchangedContentEnqueues() {
        String code = "DOC_LAND_APPROVAL";
        seedActiveLedger(21L, WATERMARK.plusMinutes(1), code, "用地批准书");
        PrecheckTestDb.insertEnabledRule(jdbc, code, "用地批准书", 1);
        scheduler.doPoll();

        jdbc.update("UPDATE agentx_review_precheck_job SET status = 'DONE', done_entries = 1 WHERE ledger_id = '21'");
        // 华西侧退回后申报员未改文件原样重提：生成新 ru_task（id 变大），doc_file_entry 未变
        jdbc.update("UPDATE ru_task SET status = 'completed' WHERE id = ?", 5000L + 21L);
        jdbc.update("INSERT INTO ru_task (id, instance_id, node_id, status, update_time) VALUES (?,?,?,?,?)",
                99021L, 7021L, 6021L, "running", WATERMARK.plusMinutes(30));

        scheduler.doPoll();

        List<Map<String, Object>> queued = allJobs().stream()
                .filter(j -> PrecheckJob.STATUS_QUEUED.equals(j.get("STATUS")))
                .toList();
        assertThat(queued).hasSize(1);
        assertThat(queued.get(0).get("TASK_ID")).isEqualTo("99021");
        assertThat(queued.get(0).get("TRIGGER_TYPE")).isEqualTo(PrecheckJob.TRIGGER_RESUBMIT);
        assertThat(queued.get(0).get("PRIORITY")).isEqualTo(100);
    }

    @Test
    @DisplayName("P0-5b：FAILED 耗尽后同指纹不死循环；附件更新或规则升级后立即解锁入新单")
    void p05b_failedExhaustedUnlocksWhenContentOrRuleChanges() {
        String code = "DOC_LAND_APPROVAL";
        seedActiveLedger(22L, WATERMARK.plusMinutes(1), code, "用地批准书");
        PrecheckTestDb.insertEnabledRule(jdbc, code, "用地批准书", 1);
        scheduler.doPoll();

        // 模拟重试耗尽进入 FAILED 终态
        jdbc.update("UPDATE agentx_review_precheck_job SET status = 'FAILED', retry_count = 3, next_retry_at = NULL "
                + "WHERE ledger_id = '22'");
        scheduler.doPoll();
        assertThat(allJobs()).hasSize(1); // 内容未变时不死循环入队

        // 申报员重新上传修复文件 → 立即解锁入队新单
        jdbc.update("UPDATE doc_file_entry SET file_url = ?, update_time = ? WHERE ledger_id = ?",
                "file://fixed.pdf", WATERMARK.plusMinutes(20), "22");
        scheduler.doPoll();
        assertThat(allJobs()).hasSize(2);
        assertThat(jobStore.countByStatus(PrecheckJob.STATUS_QUEUED)).isEqualTo(1);
    }
}
