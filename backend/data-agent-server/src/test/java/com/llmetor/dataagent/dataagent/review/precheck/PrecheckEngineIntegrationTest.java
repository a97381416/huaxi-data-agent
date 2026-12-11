package com.llmetor.dataagent.dataagent.review.precheck;

import com.llmetor.dataagent.common.docinspect.DocTestFixtures;
import com.llmetor.dataagent.dataagent.review.precheck.cache.PrecheckEntryResult;
import com.llmetor.dataagent.dataagent.review.precheck.cache.PrecheckSummaryRecord;
import com.llmetor.dataagent.dataagent.review.precheck.queue.PrecheckJob;
import com.llmetor.dataagent.dataagent.review.precheck.queue.PrecheckJobStore;
import com.llmetor.dataagent.dataagent.review.precheck.queue.PrecheckWorkerPool;
import com.llmetor.dataagent.dataagent.review.precheck.support.PrecheckTestDb;
import com.llmetor.dataagent.dataagent.review.precheck.support.StubPrecheckComponents;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;

import javax.sql.DataSource;
import java.nio.charset.StandardCharsets;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 预审引擎端到端集成测试（H2 全链路：队列 → 规则 → 闸门/缓存 → 解析 → LLM → 条目/整单落库）。
 *
 * <p>对齐文档 04：TC-701（混合台账 6 类样本全链路与单条故障隔离）、TC-703（写前复查防脏写）、
 * TC-706（HITL 闭环：退回 → 二次重提 P1 插队 → 缓存复用 → 红转绿 + summary 幂等更新）。</p>
 */
class PrecheckEngineIntegrationTest {

    private DataSource ds;
    private JdbcTemplate jdbc;
    private PrecheckJobStore jobStore;
    private StubPrecheckComponents stubs;
    private PrecheckWorkerPool pool;
    private byte[] goodPdf;
    private byte[] brokenPdf;

    private static final long LEDGER = 701L;

    @BeforeEach
    void setUp() throws Exception {
        ds = PrecheckTestDb.createDataSource();
        PrecheckTestDb.createAllTables(ds);
        jdbc = new JdbcTemplate(ds);
        jobStore = new PrecheckJobStore(ds);
        stubs = StubPrecheckComponents.builder(ds).build();
        pool = new PrecheckWorkerPool(jobStore, stubs.matcher, stubs.repository,
                stubs.properties, stubs.pipeline, stubs.aggregator);
        goodPdf = DocTestFixtures.createElectronicPdf(List.of(
                "川发改基础〔2026〕418号", "总投资 12.40 亿元", "特此批复。"));
        brokenPdf = "%PDF-1.7\nGARBAGE_BROKEN_STREAM_DATA_!@#$".getBytes(StandardCharsets.UTF_8);
    }

    /** 写入混合台账 6 类样本条目 */
    private void insertMixedLedger() throws Exception {
        PrecheckTestDb.insertActiveLedger(jdbc, 9501L, 9601L, 9701L, LEDGER, LocalDateTime.now());
        // 1 电子可研（绿） 2 电子可研（绿） 3 空缺有回执（黄） 4 空缺无佐证（红）
        // 5 涉密（黄·CONFIDENTIAL） 6 损坏 PDF（黄·DEGRADED）
        insertEntry(1, "stub://e1-good.pdf", 0, 0);
        insertEntry(2, "stub://e2-good.pdf", 0, 0);
        insertEntryWithAttachment(3, "", "stub://receipt.pdf", 1, 0);
        insertEntryWithAttachment(4, "", "", 1, 0);
        insertEntry(5, "stub://e5-secret.pdf", 0, 1);
        insertEntry(6, "stub://e6-broken.pdf", 0, 0);

        stubs.downloader.route("e1-good.pdf", goodPdf)
                .route("e2-good.pdf", goodPdf)
                .route("receipt.pdf", DocTestFixtures.createElectronicPdf(List.of(
                        "环评受理回执", "受理文号 HPL-2026-019")))
                .route("e6-broken.pdf", brokenPdf);
    }

    private void insertEntry(long entryId, String fileUrl, int notApplicable, int confidential) {
        insertEntryWithAttachment(entryId, fileUrl, "att-" + entryId, notApplicable, confidential);
    }

    /** 当前测试用例的台账 ID（夹具写入 doc_file_entry / job 用） */
    private long currentLedger = LEDGER;

    private void insertEntryWithAttachment(long entryId, String fileUrl, String attachmentUrl,
                                           int notApplicable, int confidential) {
        jdbc.update("INSERT INTO doc_file_entry (id, ledger_id, category_code, category, source, file_url, "
                        + "attachment_url, not_applicable, summary, is_confidential, pm_opinion, update_time) "
                        + "VALUES (?,?,?,?,?,?,?,?,?,?,?,?)",
                entryId, currentLedger, "DOC_FEASIBILITY", "可研批复", 0, fileUrl, attachmentUrl,
                notApplicable, "摘要-" + entryId, confidential, null, LocalDateTime.now());
    }

    private long enqueueJob(String taskId, String triggerType, int priority, int totalEntries) {
        jdbc.update("INSERT INTO agentx_review_precheck_job (task_id, ledger_id, instance_id, trigger_type, "
                        + "priority, ledger_fingerprint, rule_bundle_hash, status, total_entries) "
                        + "VALUES (?,?,?,?,?,?,?,?,?)",
                taskId, String.valueOf(currentLedger), "9701", triggerType, priority,
                "fp-" + taskId, "rb-" + taskId, "QUEUED", totalEntries);
        return jdbc.queryForObject(
                "SELECT id FROM agentx_review_precheck_job WHERE task_id = ? ORDER BY id DESC LIMIT 1",
                Long.class, taskId);
    }

    @Test
    @DisplayName("TC-701：混合台账 6 类样本全链路——各走各的通道，损坏 1 条隔离降级 PARTIAL_DONE，summary 计数准确")
    void mixedLedgerEndToEndWithFaultIsolation() throws Exception {
        insertMixedLedger();
        long jobId = enqueueJob("9501", PrecheckJob.TRIGGER_SUBMIT, 50, 6);

        Optional<PrecheckJob> claimed = jobStore.claimNext("worker-it", 300, LocalDateTime.now());
        assertThat(claimed).isPresent();
        pool.processJob(claimed.get(), "worker-it");

        // Job：6/6 完成，含 1 条不可恢复降级 → PARTIAL_DONE（GAP-02）
        var jobRow = jdbc.queryForMap("SELECT * FROM agentx_review_precheck_job WHERE id = ?", jobId);
        assertThat(jobRow.get("STATUS")).isEqualTo(PrecheckJob.STATUS_PARTIAL_DONE);
        assertThat(jobRow.get("DONE_ENTRIES")).isEqualTo(6);

        // 条目：涉密条零下载 + CONFIDENTIAL；损坏条 DEGRADED；空缺无佐证红灯
        List<PrecheckEntryResult> entries = stubs.cacheStore.findLatestEntriesByLedger(String.valueOf(LEDGER));
        assertThat(entries).hasSize(6);
        PrecheckEntryResult confidential = entries.stream()
                .filter(e -> "5".equals(e.getEntryId())).findFirst().orElseThrow();
        assertThat(confidential.getContentMd5()).isEqualTo("CONFIDENTIAL");
        assertThat(confidential.getLightColor()).isEqualTo("YELLOW");
        PrecheckEntryResult broken = entries.stream()
                .filter(e -> "6".equals(e.getEntryId())).findFirst().orElseThrow();
        assertThat(broken.getStatus()).isEqualTo("DEGRADED");
        assertThat(broken.getEvidenceSummary()).contains("FILE_CORRUPTED");
        PrecheckEntryResult vacantNoProof = entries.stream()
                .filter(e -> "4".equals(e.getEntryId())).findFirst().orElseThrow();
        assertThat(vacantNoProof.getLightColor()).isEqualTo("RED");

        // 灯色分布：2 绿（电子）+ 3 黄（回执/涉密/损坏）+ 1 红（空缺无佐证）
        PrecheckSummaryRecord summary = stubs.cacheStore.findSummary("9501").orElseThrow();
        assertThat(summary.getGreenCount()).isEqualTo(2);
        assertThat(summary.getYellowCount()).isEqualTo(3);
        assertThat(summary.getRedCount()).isEqualTo(1);
        assertThat(summary.getEntryCacheIdsJson()).contains("1", "2", "3", "4", "5", "6");
        assertThat(summary.getCoverBrief()).isNotBlank().hasSizeLessThanOrEqualTo(256);
        assertThat(summary.getOverallAction()).isEqualTo("MANUAL_ONLY"); // 含红灯
    }

    @Test
    @DisplayName("TC-703：Worker 执行中任务被人工办结 → 写前复查漂移，Job 置 CANCELLED 且绝不写 summary")
    void taskDriftBeforeSummaryWriteCancelsJob() {
        PrecheckTestDb.insertActiveLedger(jdbc, 9502L, 9602L, 9702L, 702L, LocalDateTime.now());
        insertEntry(1, "stub://e1-good.pdf", 0, 0);
        stubs.downloader.route("e1-good.pdf", goodPdf);
        long jobId = enqueueJob("9502", PrecheckJob.TRIGGER_SUBMIT, 50, 1);

        Optional<PrecheckJob> claimed = jobStore.claimNext("worker-it", 300, LocalDateTime.now());
        assertThat(claimed).isPresent();
        // 条目流水线执行期间，审核员在华西主平台人工办结
        jdbc.update("UPDATE ru_task SET status = 'completed' WHERE id = 9502");
        pool.processJob(claimed.get(), "worker-it");

        var jobRow = jdbc.queryForMap("SELECT * FROM agentx_review_precheck_job WHERE id = ?", jobId);
        assertThat(jobRow.get("STATUS")).isEqualTo(PrecheckJob.STATUS_CANCELLED);
        assertThat((String) jobRow.get("ERROR_MESSAGE")).contains("办结");
        // 反向断言：summary 记录数严格为 0（防脏写）；条目缓存可保留供未来 MD5 复用
        assertThat(jdbc.queryForObject(
                "SELECT COUNT(*) FROM agentx_review_precheck_summary WHERE task_id = '9502'", Integer.class))
                .isZero();
    }

    @Test
    @DisplayName("TC-706：HITL 闭环——首次含红灯 → 退回重提(P1=100) → 仅换件条目重跑转绿 → summary 幂等更新红清零")
    void hitlClosedLoopResubmitTurnsRedToGreen() throws Exception {
        // ── 首次提交：2 绿 + 1 红（空缺无佐证）──
        currentLedger = 703L;
        PrecheckTestDb.insertActiveLedger(jdbc, 9503L, 9603L, 9703L, 703L, LocalDateTime.now());
        insertEntry(1, "stub://r1-good.pdf", 0, 0);
        insertEntry(2, "stub://r2-good.pdf", 0, 0);
        insertEntryWithAttachment(3, "", "", 1, 0); // 空缺无佐证 → 红
        stubs.downloader.route("r1-good.pdf", goodPdf).route("r2-good.pdf", goodPdf);
        enqueueJob("9503", PrecheckJob.TRIGGER_SUBMIT, 50, 3);
        pool.processJob(jobStore.claimNext("worker-it", 300, LocalDateTime.now()).orElseThrow(), "worker-it");

        PrecheckSummaryRecord firstSummary = stubs.cacheStore.findSummary("9503").orElseThrow();
        assertThat(firstSummary.getRedCount()).isEqualTo(1);
        assertThat(firstSummary.getGreenCount()).isEqualTo(2);
        long llmCallsAfterFirst = stubs.chatModel.callCount.get();
        assertThat(llmCallsAfterFirst).isEqualTo(2); // 空缺条不调 LLM

        // ── 申报员补件二次重提：仅第 3 条附上受理回执，其余原样（复用同一 ru_task，对齐 UPSERT 场景） ──
        jdbc.update("UPDATE doc_file_entry SET attachment_url = 'stub://r3-receipt.pdf', update_time = ? WHERE id = 3",
                LocalDateTime.now());
        stubs.downloader.route("r3-receipt.pdf", DocTestFixtures.createElectronicPdf(List.of(
                "受理回执", "受理文号 HPL-2026-033")));
        enqueueJob("9503", PrecheckJob.TRIGGER_RESUBMIT, 100, 3);
        pool.processJob(jobStore.claimNext("worker-it", 300, LocalDateTime.now()).orElseThrow(), "worker-it");

        // 未变动的 2 条 0ms 缓存命中（无新增 LLM 调用）；第 3 条凭回执转 🟡 容缺放行
        assertThat(stubs.chatModel.callCount.get()).isEqualTo(llmCallsAfterFirst); // 0 新增 LLM
        List<PrecheckEntryResult> latest = stubs.cacheStore.findLatestEntriesByLedger("703");
        PrecheckEntryResult fixed = latest.stream()
                .filter(e -> "3".equals(e.getEntryId())).findFirst().orElseThrow();
        assertThat(fixed.getLightColor()).isEqualTo("YELLOW"); // CONDITIONAL + 回执

        // summary 幂等更新（TC-706）：同 task_id 单行，红清零、桶升为 P1 重提、job_id 单调推进
        assertThat(jdbc.queryForObject(
                "SELECT COUNT(*) FROM agentx_review_precheck_summary WHERE task_id = '9503'", Integer.class))
                .isEqualTo(1);
        PrecheckSummaryRecord updated = stubs.cacheStore.findSummary("9503").orElseThrow();
        assertThat(updated.getBucketCode()).isEqualTo(PrecheckSummaryAggregator.BUCKET_P1_RESUBMIT);
        assertThat(updated.getRedCount()).isZero();
        assertThat(updated.getGreenCount()).isEqualTo(2);
        assertThat(updated.getYellowCount()).isEqualTo(1);
        assertThat(updated.getTagsJson()).contains("二次重提");
    }
}
