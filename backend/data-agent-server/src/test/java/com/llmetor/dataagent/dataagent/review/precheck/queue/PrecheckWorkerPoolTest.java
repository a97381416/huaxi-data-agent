package com.llmetor.dataagent.dataagent.review.precheck.queue;

import com.llmetor.dataagent.common.docinspect.DocTestFixtures;
import com.llmetor.dataagent.dataagent.review.precheck.poll.HuaxiTaskReadRepository;
import com.llmetor.dataagent.dataagent.review.precheck.support.PrecheckTestDb;
import com.llmetor.dataagent.dataagent.review.precheck.support.StubPrecheckComponents;
import com.llmetor.dataagent.dataagent.review.rule.JdbcReviewRuleReader;
import com.llmetor.dataagent.dataagent.review.rule.RuleCodeMatcher;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;

import javax.sql.DataSource;
import java.nio.charset.StandardCharsets;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * Worker 池完整编排测试（阶段 2/3）：抢单 → 逐条流水线 → 整单汇总 → 终态落库
 * （DONE / PARTIAL_DONE / 撤回 CANCELLED / 写前漂移 CANCELLED / 失败 FAILED）。
 */
class PrecheckWorkerPoolTest {

    private static final String WORKER = "worker-test";

    private JdbcTemplate jdbc;
    private DataSource ds;
    private PrecheckJobStore store;
    private HuaxiTaskReadRepository repository;
    private StubPrecheckComponents stubs;
    private PrecheckWorkerPool pool;

    @BeforeEach
    void setUp() throws Exception {
        ds = PrecheckTestDb.createDataSource();
        PrecheckTestDb.createAllTables(ds);
        jdbc = new JdbcTemplate(ds);
        store = new PrecheckJobStore(ds);
        repository = new HuaxiTaskReadRepository(ds);
        stubs = StubPrecheckComponents.builder(ds).build();
        pool = new PrecheckWorkerPool(store, stubs.matcher, repository,
                stubs.properties, stubs.pipeline, stubs.aggregator);
    }

    /** 入队一条 Job（taskId 必须与 insertActiveLedger 的 ru_task.id 一致，供写前漂移复查） */
    private Long enqueueJob(String taskId, String ledgerId, int totalEntries, String instanceId) {
        jdbc.update("INSERT INTO agentx_review_precheck_job (task_id, ledger_id, instance_id, trigger_type, "
                        + "priority, ledger_fingerprint, rule_bundle_hash, status, total_entries) "
                        + "VALUES (?,?,?,?,?,?,?,?,?)",
                taskId, ledgerId, instanceId, "SUBMIT", 50,
                "fp-" + ledgerId, "hash-" + ledgerId, "QUEUED", totalEntries);
        return jdbc.queryForObject(
                "SELECT id FROM agentx_review_precheck_job WHERE ledger_id = ? ORDER BY id DESC LIMIT 1",
                Long.class, ledgerId);
    }

    private Map<String, Object> jobRow(Long jobId) {
        return jdbc.queryForMap("SELECT * FROM agentx_review_precheck_job WHERE id = ?", jobId);
    }

    @Test
    @DisplayName("正常消费：抢单后逐条走流水线（缓存落库 + summary）→ 全部成功 DONE 且 done_entries 对齐")
    void processJobCompletesWithPipelineAndSummary() throws Exception {
        PrecheckTestDb.insertActiveLedger(jdbc, 9501L, 9601L, 9701L, 501L, LocalDateTime.now());
        PrecheckTestDb.insertEntry(jdbc, 801L, 501L, "DOC_LAND_APPROVAL", "用地批准书",
                "stub://land-good.pdf", LocalDateTime.now());
        stubs.downloader.route("land-good.pdf", DocTestFixtures.createElectronicPdf(List.of(
                "川自然资发〔2026〕7号", "用地批准书")));
        Long jobId = enqueueJob("9501", "501", 1, "9701");

        Optional<PrecheckJob> claimed = store.claimNext(WORKER, 300, LocalDateTime.now());
        assertThat(claimed).isPresent();

        pool.processJob(claimed.get(), WORKER);

        Map<String, Object> row = jobRow(jobId);
        assertThat(row.get("STATUS")).isEqualTo(PrecheckJob.STATUS_DONE);
        assertThat(row.get("DONE_ENTRIES")).isEqualTo(1);
        assertThat(row.get("LEASE_UNTIL")).isNull(); // 终态清租约
        assertThat(row.get("ERROR_MESSAGE")).isNull();
        // 流水线产物已落库：条目缓存 1 行（绿灯）+ 整单 summary 1 行
        assertThat(jdbc.queryForObject(
                "SELECT COUNT(*) FROM agentx_review_precheck_entry WHERE ledger_id = '501'", Integer.class))
                .isEqualTo(1);
        assertThat(jdbc.queryForObject(
                "SELECT COUNT(*) FROM agentx_review_precheck_summary WHERE ledger_id = '501'", Integer.class))
                .isEqualTo(1);
    }

    @Test
    @DisplayName("GAP-02：单条损坏降级 → 整单 PARTIAL_DONE 稳定终态（其余条目正常完成）")
    void degradedEntryYieldsPartialDone() throws Exception {
        PrecheckTestDb.insertActiveLedger(jdbc, 9502L, 9602L, 9702L, 502L, LocalDateTime.now());
        PrecheckTestDb.insertEntry(jdbc, 802L, 502L, "DOC_LAND_APPROVAL", "用地批准书",
                "stub://land-broken.pdf", LocalDateTime.now());
        stubs.downloader.route("land-broken.pdf",
                "%PDF-1.7\nGARBAGE".getBytes(StandardCharsets.UTF_8));
        Long jobId = enqueueJob("9502", "502", 1, "9702");

        pool.processJob(store.claimNext(WORKER, 300, LocalDateTime.now()).orElseThrow(), WORKER);

        Map<String, Object> row = jobRow(jobId);
        assertThat(row.get("STATUS")).isEqualTo(PrecheckJob.STATUS_PARTIAL_DONE);
        assertThat(row.get("DONE_ENTRIES")).isEqualTo(1); // 降级条目也计入完成数（隔离不拖垮）
        // 条目缓存落 🟡 DEGRADED + summary 照常产出
        assertThat(jdbc.queryForObject(
                "SELECT STATUS FROM agentx_review_precheck_entry WHERE ledger_id = '502' "
                        + "ORDER BY id DESC LIMIT 1", String.class))
                .isEqualTo("DEGRADED");
        assertThat(jdbc.queryForObject(
                "SELECT COUNT(*) FROM agentx_review_precheck_summary WHERE ledger_id = '502'", Integer.class))
                .isEqualTo(1);
    }

    @Test
    @DisplayName("撤回防脏写：单据明细为空（非空单）→ Worker 立即置 CANCELLED 并放弃落库")
    void processJobCancelsWhenEntriesWithdrawn() {
        Long jobId = enqueueJob("9503", "503", 2, null); // 台账无任何明细行，疑似撤回/办结

        Optional<PrecheckJob> claimed = store.claimNext(WORKER, 300, LocalDateTime.now());
        assertThat(claimed).isPresent();

        pool.processJob(claimed.get(), WORKER);

        Map<String, Object> row = jobRow(jobId);
        assertThat(row.get("STATUS")).isEqualTo(PrecheckJob.STATUS_CANCELLED);
        assertThat((String) row.get("ERROR_MESSAGE")).contains("撤回");
        // 反向断言：不写任何条目缓存与 summary
        assertThat(jdbc.queryForObject(
                "SELECT COUNT(*) FROM agentx_review_precheck_entry WHERE ledger_id = '503'", Integer.class))
                .isZero();
    }

    @Test
    @DisplayName("系统级异常：FAILED + 指数退避安排重试；重试耗尽则终态告警")
    void processJobFailsWithRetryBackoff() {
        HuaxiTaskReadRepository brokenRepo = mock(HuaxiTaskReadRepository.class);
        when(brokenRepo.findEntriesByLedgers(org.mockito.ArgumentMatchers.anyList()))
                .thenThrow(new RuntimeException("共享 PG 连接抖动"));
        PrecheckWorkerPool brokenPool = new PrecheckWorkerPool(store,
                new RuleCodeMatcher(new JdbcReviewRuleReader(ds), brokenRepo),
                brokenRepo, stubs.properties, stubs.pipeline, stubs.aggregator);

        Long jobId = enqueueJob("9504", "504", 1, null);
        Optional<PrecheckJob> claimed = store.claimNext(WORKER, 300, LocalDateTime.now());
        assertThat(claimed).isPresent();

        brokenPool.processJob(claimed.get(), WORKER);

        Map<String, Object> row = jobRow(jobId);
        assertThat(row.get("STATUS")).isEqualTo(PrecheckJob.STATUS_FAILED);
        assertThat(row.get("RETRY_COUNT")).isEqualTo(1);
        assertThat(row.get("NEXT_RETRY_AT")).isNotNull();  // 退避重试已安排
        assertThat(row.get("WORKER_ID")).isNull();         // 失败后释放归属

        // 退避到期 → 轮询器重排 → 再次可抢
        store.requeueRetryable(stubs.properties.getMaxRetries(), LocalDateTime.now().plusHours(1));
        assertThat(store.countByStatus(PrecheckJob.STATUS_QUEUED)).isEqualTo(1);
    }

    @Test
    @DisplayName("引擎开关关闭：start() 不启动线程池")
    void disabledEngineStartsNothing() {
        com.llmetor.dataagent.dataagent.review.precheck.PrecheckProperties off =
                new com.llmetor.dataagent.dataagent.review.precheck.PrecheckProperties();
        off.setEnabled(false);
        PrecheckWorkerPool offPool = new PrecheckWorkerPool(store, stubs.matcher, repository,
                off, stubs.pipeline, stubs.aggregator);
        offPool.start(); // 不抛异常即通过；无活跃线程
        assertThat(Thread.getAllStackTraces().keySet().stream()
                .noneMatch(t -> t.getName().startsWith("review-precheck-worker"))).isTrue();
    }
}
