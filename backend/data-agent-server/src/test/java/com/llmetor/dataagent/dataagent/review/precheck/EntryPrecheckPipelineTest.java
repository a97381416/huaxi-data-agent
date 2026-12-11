package com.llmetor.dataagent.dataagent.review.precheck;

import com.llmetor.dataagent.common.docinspect.DocTestFixtures;
import com.llmetor.dataagent.dataagent.review.precheck.EntryPrecheckPipeline.EntryContext;
import com.llmetor.dataagent.dataagent.review.precheck.EntryPrecheckPipeline.EntryOutcome;
import com.llmetor.dataagent.dataagent.review.precheck.poll.LedgerEntryRow;
import com.llmetor.dataagent.dataagent.review.precheck.queue.PrecheckJob;
import com.llmetor.dataagent.dataagent.review.precheck.support.PrecheckTestDb;
import com.llmetor.dataagent.dataagent.review.precheck.support.StubPrecheckComponents;
import com.llmetor.dataagent.dataagent.review.rule.EntryRulePlan;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;

import javax.sql.DataSource;
import java.nio.charset.StandardCharsets;
import java.time.LocalDateTime;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 单条目预审流水线单测（对齐文档 04 模块 4：TC-401 ~ TC-405 + TC-504 降级映射）。
 */
class EntryPrecheckPipelineTest {

    private static final long LEDGER = 501L;
    private static final long TASK = 9501L;

    private JdbcTemplate jdbc;
    private StubPrecheckComponents stubs;
    private byte[] goodPdf;
    private byte[] brokenPdf;

    @BeforeEach
    void setUp() throws Exception {
        DataSource ds = PrecheckTestDb.createDataSource();
        PrecheckTestDb.createAllTables(ds);
        jdbc = new JdbcTemplate(ds);
        stubs = StubPrecheckComponents.builder(ds).build();
        goodPdf = DocTestFixtures.createElectronicPdf(List.of(
                "川发改基础〔2026〕418号", "总投资 12.40 亿元", "特此批复。"));
        brokenPdf = "%PDF-1.7\nGARBAGE_BROKEN_STREAM_DATA_!@#$".getBytes(StandardCharsets.UTF_8);
    }

    // ────────────────────────── 上下文工厂 ──────────────────────────

    private PrecheckJob job() {
        return PrecheckJob.builder()
                .id(1L).taskId(String.valueOf(TASK)).ledgerId(String.valueOf(LEDGER))
                .instanceId("9701").triggerType(PrecheckJob.TRIGGER_SUBMIT)
                .ledgerFingerprint("fp").ruleBundleHash("rb").totalEntries(1).build();
    }

    private EntryRulePlan plan(long entryId, String lastRejection) {
        return new EntryRulePlan(entryId, "DOC_FEASIBILITY", "可行性研究报告批复", 0,
                EntryRulePlan.MATCH_L3_GENERIC, null,
                List.of("G1", "G2", "G3", "G4", "G5"), "CONDITIONAL", lastRejection, List.of());
    }

    private EntryContext ctx(long entryId, LedgerEntryRow row, String lastRejection) {
        return new EntryContext(job(), row, plan(entryId, lastRejection));
    }

    private LedgerEntryRow obtained(long entryId, String url, Integer confidential) {
        return new LedgerEntryRow(entryId, "DOC_FEASIBILITY", "可行性研究报告批复", 0,
                url, null, 0, "某项目可研批复", confidential, null, LocalDateTime.now());
    }

    // ────────────────────────── TC-401 / TC-402：涉密红线 ──────────────────────────

    @Test
    @DisplayName("TC-401：涉密文件云端短路——零下载零解析零模型，秒判 🟡，md5=CONFIDENTIAL")
    void confidentialShortCircuitWithZeroDownstream() {
        LedgerEntryRow secret = obtained(801L, "stub://secret.pdf", 1);
        EntryContext ctx = ctx(801L, secret, null);

        long begin = System.currentTimeMillis();
        EntryOutcome outcome = stubs.pipeline.process(ctx);
        long cost = System.currentTimeMillis() - begin;

        assertThat(outcome.lightColor()).isEqualTo("YELLOW");
        assertThat(outcome.suggestAction()).isEqualTo("MANUAL_REVIEW");
        assertThat(outcome.contentMd5()).isEqualTo("CONFIDENTIAL");
        assertThat(outcome.docMode()).isEqualTo("CONFIDENTIAL");
        assertThat(outcome.parsedPagesJson()).isNull();
        assertThat(outcome.sealResultJson()).isNull();
        assertThat(cost).isLessThan(1000); // 短路毫秒级（红线要求 <20ms 量级，放宽覆盖 CI 抖动）
        // 反向断言（硬红线）：下载器 / LLM 调用次数严格为 0
        assertThat(stubs.downloader.callCount.get()).isZero();
        assertThat(stubs.chatModel.callCount.get()).isZero();
    }

    @Test
    @DisplayName("TC-402：allow-confidential-cloud=true（内网私有化）→ 涉密文件正常放行全链路")
    void confidentialPassesThroughWhenPrivateCloudAllowed() throws Exception {
        DataSource ds = PrecheckTestDb.createDataSource();
        PrecheckTestDb.createAllTables(ds);
        StubPrecheckComponents privateStubs = StubPrecheckComponents.builder(ds)
                .allowConfidentialCloud(true)
                .build();
        privateStubs.downloader.route("secret.pdf", goodPdf);

        EntryOutcome outcome = privateStubs.pipeline.process(
                ctx(802L, obtained(802L, "stub://secret.pdf", 1), null));

        // 正常走完下载 + 解析 + LLM（模型调用 1 次），md5 为真实文件指纹
        assertThat(privateStubs.downloader.callCount.get()).isEqualTo(1);
        assertThat(privateStubs.chatModel.callCount.get()).isEqualTo(1);
        assertThat(outcome.contentMd5()).hasSize(32).isNotEqualTo("CONFIDENTIAL");
        assertThat(outcome.docMode()).isEqualTo("ELECTRONIC");
        assertThat(outcome.parsedPagesJson()).isNotBlank();
    }

    // ────────────────────────── TC-403：空缺分流 ──────────────────────────

    @Test
    @DisplayName("TC-403a：空缺无佐证（CONDITIONAL）→ 🔴 红灯；反向断言绝不拉主件")
    void vacantWithoutProofIsRedAndNeverFetchesMain() {
        LedgerEntryRow vacant = new LedgerEntryRow(803L, "DOC_FEASIBILITY", "可研批复", 0,
                "stub://stale-main.pdf", "", 1, "空缺", 0, null, LocalDateTime.now());

        EntryOutcome outcome = stubs.pipeline.process(ctx(803L, vacant, null));

        assertThat(outcome.lightColor()).isEqualTo("RED");
        assertThat(outcome.suggestAction()).isEqualTo("REJECT");
        assertThat(outcome.contentMd5()).isEqualTo("EMPTY");
        assertThat(outcome.docMode()).isEqualTo("VACANT");
        assertThat(stubs.downloader.callCount.get()).isZero(); // 反向断言：主件拉取 0 次
    }

    @Test
    @DisplayName("TC-403b：空缺附《受理回执》（CONDITIONAL）→ 仅拉佐证判 🟡 + 预填放行意见")
    void vacantWithReceiptConditionalYellow() throws Exception {
        byte[] receipt = DocTestFixtures.createElectronicPdf(List.of(
                "环评受理回执", "受理文号 HPL-2026-019", "受理日期 2026-11-20"));
        stubs.downloader.route("receipt.pdf", receipt);
        LedgerEntryRow vacant = new LedgerEntryRow(804L, "DOC_FEASIBILITY", "可研批复", 0,
                "stub://stale-main.pdf", "stub://receipt.pdf", 1, "空缺待补", 0, null, LocalDateTime.now());

        EntryOutcome outcome = stubs.pipeline.process(ctx(804L, vacant, null));

        assertThat(outcome.lightColor()).isEqualTo("YELLOW");
        assertThat(outcome.suggestAction()).isEqualTo("MANUAL_REVIEW");
        assertThat(outcome.prefillPmOpinion()).contains("受理回执", "承诺期限");
        assertThat(outcome.contentMd5()).hasSize(32);
        // 反向断言：仅下载佐证，绝不拉取主件（stale-main 未配置路由即为主件未被请求）
        assertThat(stubs.downloader.callCount.get()).isEqualTo(1);
    }

    @Test
    @DisplayName("TC-403c：FORBID 规则即使附佐证仍判 🔴；ALLOW 空缺直接 🟢")
    void vacantForbidRedAndAllowGreen() throws Exception {
        byte[] receipt = DocTestFixtures.createElectronicPdf(List.of("受理回执"));
        stubs.downloader.route("receipt.pdf", receipt);
        LedgerEntryRow forbidVacant = new LedgerEntryRow(805L, "DOC_LAND", "用地批准书", 0,
                "stub://stale.pdf", "stub://receipt.pdf", 1, "空缺", 0, null, LocalDateTime.now());
        EntryRulePlan forbidPlan = new EntryRulePlan(805L, "DOC_LAND", "用地批准书", 0,
                EntryRulePlan.MATCH_L3_GENERIC, null, List.of("G1"), "FORBID", null, List.of());
        EntryOutcome forbid = stubs.pipeline.process(new EntryContext(job(), forbidVacant, forbidPlan));
        assertThat(forbid.lightColor()).isEqualTo("RED");
        assertThat(forbid.suggestAction()).isEqualTo("REJECT");

        LedgerEntryRow allowVacant = new LedgerEntryRow(806L, "DOC_OTHER", "其他", 0,
                null, "", 1, "不涉及", 0, null, LocalDateTime.now());
        EntryRulePlan allowPlan = new EntryRulePlan(806L, "DOC_OTHER", "其他", 0,
                EntryRulePlan.MATCH_L3_GENERIC, null, List.of("G1"), "ALLOW", null, List.of());
        EntryOutcome allow = stubs.pipeline.process(new EntryContext(job(), allowVacant, allowPlan));
        assertThat(allow.lightColor()).isEqualTo("GREEN");
        assertThat(allow.suggestAction()).isEqualTo("APPROVE");
    }

    // ────────────────────────── TC-404 / TC-405：四元组缓存 ──────────────────────────

    @Test
    @DisplayName("TC-404：二次重提仅改 1 条 → 其余条目 0ms 命中缓存，仅新文件调解析与 LLM")
    void resubmitReusesCacheForUnchangedEntries() throws Exception {
        byte[] changedPdf = DocTestFixtures.createElectronicPdf(List.of(
                "川发改基础〔2026〕418号（修订版）", "总投资 13.20 亿元", "特此批复。"));
        stubs.downloader.route("e1.pdf", goodPdf)
                .route("e2.pdf", goodPdf)
                .route("e3.pdf", goodPdf)
                .route("e3-v2.pdf", changedPdf);

        // 首轮：3 条全跑
        for (long id = 1; id <= 3; id++) {
            stubs.pipeline.process(ctx(id, obtained(id, "stub://e" + id + ".pdf", 0), null));
        }
        int llmCallsAfterFirstRun = stubs.chatModel.callCount.get();
        assertThat(llmCallsAfterFirstRun).isEqualTo(3);

        // 二轮：仅第 3 条换了新文件（其余原样）
        stubs.pipeline.process(ctx(1, obtained(1, "stub://e1.pdf", 0), null));
        stubs.pipeline.process(ctx(2, obtained(2, "stub://e2.pdf", 0), null));
        EntryOutcome changed = stubs.pipeline.process(ctx(3, obtained(3, "stub://e3-v2.pdf", 0), null));

        assertThat(stubs.chatModel.callCount.get()).isEqualTo(4); // 仅第 3 条新增 1 次
        assertThat(changed.cacheHit()).isFalse();
        assertThat(changed.ruleVersion()).isZero();
    }

    @Test
    @DisplayName("TC-405：原样重提携带新退回意见 → last_reject_hash 变化缓存穿透重跑，Prompt 含退回意见全文")
    void sameFileWithNewRejectionPenetratesCache() {
        stubs.downloader.route("e1.pdf", goodPdf);
        String rejection = "请补充总投资明细附表，当前文件缺少附表";

        EntryOutcome first = stubs.pipeline.process(ctx(1, obtained(1, "stub://e1.pdf", 0), null));
        EntryOutcome second = stubs.pipeline.process(ctx(1, obtained(1, "stub://e1.pdf", 0), rejection));

        // 未命中旧缓存（反向断言：绝不复用旧 GREEN 结论）
        assertThat(second.cacheHit()).isFalse();
        assertThat(second.lastRejectHash()).isNotBlank().isNotEqualTo(first.lastRejectHash());
        // 强制重跑 LLM，且 Prompt 中包含退回意见全文
        assertThat(stubs.chatModel.callCount.get()).isEqualTo(2);
        assertThat(stubs.chatModel.anyPromptContains("请补充总投资明细附表")).isTrue();
        // 新旧行并存（审计轨迹）
        assertThat(jdbc.queryForObject(
                "SELECT COUNT(*) FROM agentx_review_precheck_entry WHERE entry_id = '1'", Integer.class))
                .isEqualTo(2);
    }

    // ────────────────────────── TC-504：解析降级映射 ──────────────────────────

    @Test
    @DisplayName("TC-504：损坏 PDF → 🟡 DEGRADED + evidence 含中文说明与 FILE_CORRUPTED；不崩溃不拖垮")
    void corruptedPdfDegradesToYellowWithHumanReason() {
        stubs.downloader.route("broken.pdf", brokenPdf);

        EntryOutcome outcome = stubs.pipeline.process(ctx(9, obtained(9, "stub://broken.pdf", 0), null));

        assertThat(outcome.lightColor()).isEqualTo("YELLOW");
        assertThat(outcome.suggestAction()).isEqualTo("MANUAL_REVIEW");
        assertThat(outcome.status()).isEqualTo("DEGRADED");
        assertThat(outcome.evidenceSummary()).contains("FILE_CORRUPTED").contains("损坏");
        assertThat(stubs.chatModel.callCount.get()).isZero(); // 降级条目不再花模型钱
    }

    @Test
    @DisplayName("TC-506：已取得但 file_url 为空（未上传脏数据）→ FILE_MISSING 黄灯降级，绝不 NPE 进解析链")
    void obtainedWithoutUrlDegradesToFileMissing() {
        EntryOutcome outcome = stubs.pipeline.process(ctx(10, obtained(10, "", 0), null));

        assertThat(outcome.lightColor()).isEqualTo("YELLOW");
        assertThat(outcome.suggestAction()).isEqualTo("MANUAL_REVIEW");
        assertThat(outcome.status()).isEqualTo("DEGRADED");
        assertThat(outcome.evidenceSummary()).contains("FILE_MISSING").contains("未上传附件文件");
        // 用户面文案不泄露内部异常原文（2026-12-08 NPE 事故回归）
        assertThat(outcome.evidenceSummary()).doesNotContain("Cannot invoke");
        assertThat(outcome.prefillPmOpinion()).doesNotContain("Cannot invoke");
        // 零下载零模型：URL 为空在 fetch 层即短路
        assertThat(stubs.downloader.callCount.get()).isZero();
        assertThat(stubs.chatModel.callCount.get()).isZero();
    }
}
