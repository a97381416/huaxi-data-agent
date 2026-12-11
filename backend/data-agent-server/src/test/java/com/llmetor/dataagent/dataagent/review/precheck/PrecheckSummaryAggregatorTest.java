package com.llmetor.dataagent.dataagent.review.precheck;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.llmetor.dataagent.dataagent.action.RestActionClient;
import com.llmetor.dataagent.dataagent.action.review.ReviewPrecheckViewAssembler;
import com.llmetor.dataagent.dataagent.action.review.ReviewSupport;
import com.llmetor.dataagent.dataagent.review.precheck.EntryPrecheckPipeline.EntryOutcome;
import com.llmetor.dataagent.dataagent.review.precheck.cache.PrecheckCacheStore;
import com.llmetor.dataagent.dataagent.review.precheck.cache.PrecheckEntryResult;
import com.llmetor.dataagent.dataagent.review.precheck.cache.PrecheckSummaryRecord;
import com.llmetor.dataagent.dataagent.review.precheck.poll.HuaxiTaskReadRepository;
import com.llmetor.dataagent.dataagent.review.precheck.queue.PrecheckJob;
import com.llmetor.dataagent.dataagent.review.precheck.queue.PrecheckJobStore;
import com.llmetor.dataagent.dataagent.review.precheck.support.PrecheckTestDb;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;
import org.springframework.jdbc.core.JdbcTemplate;

import javax.sql.DataSource;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 整单汇总聚合器单测（对齐文档 04：TC-702 四桶/多标签/拟办动作 + TC-703 防脏写）。
 *
 * <p>块 1 增补：cover_brief 拟办枚举中文化、历史 cover_brief 兼容清洗、
 * 假 DONE 降级 NONE（待办行与详情双侧）、未命中缓存的待审行黄灯补齐后计数守恒。</p>
 */
class PrecheckSummaryAggregatorTest {

    private JdbcTemplate jdbc;
    private PrecheckCacheStore cacheStore;
    private PrecheckJobStore jobStore;
    private PrecheckSummaryAggregator aggregator;
    private final ObjectMapper mapper = new ObjectMapper();

    @BeforeEach
    void setUp() {
        DataSource ds = PrecheckTestDb.createDataSource();
        PrecheckTestDb.createAllTables(ds);
        jdbc = new JdbcTemplate(ds);
        cacheStore = new PrecheckCacheStore(ds);
        jobStore = new PrecheckJobStore(ds);
        aggregator = new PrecheckSummaryAggregator(
                cacheStore, new HuaxiTaskReadRepository(ds), new PrecheckProperties(), mapper);
    }

    private PrecheckJob job(String taskId, String ledgerId, String triggerType) {
        return PrecheckJob.builder()
                .id(1L).taskId(taskId).ledgerId(ledgerId).instanceId("9701")
                .triggerType(triggerType).ledgerFingerprint("fp").ruleBundleHash("RB_V1")
                .totalEntries(4).build();
    }

    @SuppressWarnings("SameParameterValue")
    private EntryOutcome outcome(long entryId, String light, String status) {
        return new EntryOutcome(entryId, "DOC_X", "测试类别", "M", 0, "", "ELECTRONIC",
                null, null, light, "APPROVE", "[第1页] 一致", "[]", "同意", status, 10, false, entryId);
    }

    /** 写入活跃任务（doc_ledger 可配 is_special 与 update_time） */
    private void activeTask(String taskId, long ledgerId, int isSpecial, LocalDateTime ledgerUpdateTime) {
        jdbc.update("INSERT INTO ru_task_node (id, instance_id, node_type, status) VALUES (?,?,?,?)",
                9600L + ledgerId, 9700L + ledgerId, "approval", "running");
        jdbc.update("INSERT INTO ru_task (id, instance_id, node_id, status, update_time) VALUES (?,?,?,?,?)",
                Long.parseLong(taskId), 9700L + ledgerId, 9600L + ledgerId, "running", LocalDateTime.now());
        jdbc.update("INSERT INTO doc_ledger (id, project_id, status, is_special, current_instance_id, update_time) "
                        + "VALUES (?,?,?,?,?,?)",
                ledgerId, 1L, 1, isSpecial, 9700L + ledgerId, ledgerUpdateTime);
    }

    @Test
    @DisplayName("TC-702A：台账 A 全 4 绿常规单 → P4_NORMAL + APPROVE，封面速报 ≤256 且含红黄绿计数")
    void allGreenNormalGoesToP4Approve() {
        activeTask("9510", 601L, 0, LocalDateTime.now());
        PrecheckJob job = job("9510", "601", PrecheckJob.TRIGGER_SUBMIT);
        List<EntryOutcome> outcomes = List.of(
                outcome(1, "GREEN", "DONE"), outcome(2, "GREEN", "DONE"),
                outcome(3, "GREEN", "DONE"), outcome(4, "GREEN", "DONE"));

        PrecheckSummaryAggregator.SummaryWrite write = aggregator.writeSummary(job, outcomes);

        assertThat(write.written()).isTrue();
        PrecheckSummaryRecord record = write.record();
        assertThat(record.getBucketCode()).isEqualTo("P4_NORMAL");
        assertThat(record.getOverallAction()).isEqualTo("APPROVE");
        assertThat(record.getGreenCount()).isEqualTo(4);
        assertThat(record.getCoverBrief()).hasSizeLessThanOrEqualTo(256).contains("🟢4");
    }

    @Test
    @DisplayName("TC-702B：台账 B 重提+超期+3绿1黄 → P1_RESUBMIT 最高桶，多标签叠加，PARTIAL_APPROVE")
    void resubmitWithOverdueTakesHighestBucketWithStackedTags() {
        // 台账已 running 超过 overdue-days（默认 7 天）
        activeTask("9511", 602L, 0, LocalDateTime.now().minusDays(30));
        PrecheckJob job = job("9511", "602", PrecheckJob.TRIGGER_RESUBMIT);
        List<EntryOutcome> outcomes = List.of(
                outcome(1, "GREEN", "DONE"), outcome(2, "GREEN", "DONE"),
                outcome(3, "GREEN", "DONE"), outcome(4, "YELLOW", "DONE"));

        PrecheckSummaryAggregator.SummaryWrite write = aggregator.writeSummary(job, outcomes);

        PrecheckSummaryRecord record = write.record();
        assertThat(record.getBucketCode()).isEqualTo("P1_RESUBMIT"); // 最高桶优先于超期
        assertThat(record.getTagsJson()).contains("二次重提").contains("超期");
        assertThat(record.getOverallAction()).isEqualTo("PARTIAL_APPROVE");
        assertThat(com.llmetor.miniagentx.utils.JsonRepairUtil.isValidJson(record.getTagsJson())).isTrue();
    }

    @Test
    @DisplayName("TC-702C：台账 C 特殊流程含 2 红 → P3_SPECIAL + MANUAL_ONLY，推荐人选为合法 JSON 数组")
    void specialWithRedsGoesManualOnly() {
        activeTask("9512", 603L, 1, LocalDateTime.now());
        PrecheckJob job = job("9512", "603", PrecheckJob.TRIGGER_SUBMIT);
        List<EntryOutcome> outcomes = List.of(
                outcome(1, "GREEN", "DONE"), outcome(2, "GREEN", "DONE"),
                outcome(3, "RED", "DONE"), outcome(4, "RED", "DONE"));

        PrecheckSummaryAggregator.SummaryWrite write = aggregator.writeSummary(job, outcomes);

        PrecheckSummaryRecord record = write.record();
        assertThat(record.getBucketCode()).isEqualTo("P3_SPECIAL");
        assertThat(record.getOverallAction()).isEqualTo("MANUAL_ONLY");
        assertThat(record.getTagsJson()).contains("特殊流程");
        assertThat(record.getRecommendedApproversJson()).isEqualTo("[]"); // 合法 JSON 数组（人选算法待 GAP-05 拍板）
        assertThat(com.llmetor.miniagentx.utils.JsonRepairUtil.isValidJson(record.getEntryCacheIdsJson())).isTrue();
    }

    @Test
    @DisplayName("TC-703：写 summary 前任务漂移（ru_task 不再 running）→ 放弃写库返回 TASK_DRIFTED，summary 记录数为 0")
    void driftedTaskSkipsSummaryWrite() {
        activeTask("9513", 604L, 0, LocalDateTime.now());
        // 任务在华西侧已被人办结（status → completed）
        jdbc.update("UPDATE ru_task SET status = 'completed' WHERE id = 9513");
        PrecheckJob job = job("9513", "604", PrecheckJob.TRIGGER_SUBMIT);
        List<EntryOutcome> outcomes = List.of(outcome(1, "GREEN", "DONE"), outcome(2, "YELLOW", "DONE"));

        PrecheckSummaryAggregator.SummaryWrite write = aggregator.writeSummary(job, outcomes);

        assertThat(write.written()).isFalse();
        assertThat(write.skipReason()).isEqualTo("TASK_DRIFTED");
        // 反向断言：绝不落过期垃圾汇总
        assertThat(jdbc.queryForObject(
                "SELECT COUNT(*) FROM agentx_review_precheck_summary WHERE task_id = '9513'", Integer.class))
                .isZero();
    }

    @Test
    @DisplayName("全降级（无绿无红）→ MANUAL_ONLY；全黄无绿 → MANUAL_ONLY（无一条可采信绿灯）")
    void allDegradedGoesManualOnly() {
        activeTask("9514", 605L, 0, LocalDateTime.now());
        PrecheckJob job = job("9514", "605", PrecheckJob.TRIGGER_SUBMIT);
        List<EntryOutcome> outcomes = List.of(
                outcome(1, "YELLOW", "DEGRADED"), outcome(2, "YELLOW", "DEGRADED"));

        PrecheckSummaryAggregator.SummaryWrite write = aggregator.writeSummary(job, outcomes);
        assertThat(write.record().getOverallAction()).isEqualTo("MANUAL_ONLY");
    }

    // ────────────────────────── 块 1：枚举中文化 / 假 DONE 降级 / 条目对齐守恒 ──────────────────────────

    @Test
    @DisplayName("块1-1a：红灯汇总 coverBrief 拟办中文「建议人工复核」，不含 MANUAL_ONLY 英文枚举")
    void coverBriefLocalizesManualOnly() {
        activeTask("9520", 606L, 0, LocalDateTime.now());
        PrecheckJob job = job("9520", "606", PrecheckJob.TRIGGER_SUBMIT);
        List<EntryOutcome> outcomes = List.of(
                outcome(1, "GREEN", "DONE"), outcome(2, "YELLOW", "DONE"), outcome(3, "RED", "DONE"));

        PrecheckSummaryRecord record = aggregator.writeSummary(job, outcomes).record();

        // 落库 overall_action 仍为机器码枚举，仅 cover_brief 展示文案中文化
        assertThat(record.getOverallAction()).isEqualTo("MANUAL_ONLY");
        assertThat(record.getCoverBrief())
                .contains("共 3 份：🟢1 🟡1 🔴1")
                .contains("拟办 建议人工复核")
                .doesNotContain("MANUAL_ONLY", "APPROVE", "PARTIAL_APPROVE");
        assertThat(PrecheckSummaryAggregator.overallActionLabel("MANUAL_ONLY")).isEqualTo("建议人工复核");
    }

    @Test
    @DisplayName("块1-1b：全绿汇总 coverBrief 拟办中文「建议通过」，不含 APPROVE 英文枚举")
    void coverBriefLocalizesApprove() {
        activeTask("9521", 607L, 0, LocalDateTime.now());
        PrecheckJob job = job("9521", "607", PrecheckJob.TRIGGER_SUBMIT);
        List<EntryOutcome> outcomes = List.of(outcome(1, "GREEN", "DONE"), outcome(2, "GREEN", "DONE"));

        PrecheckSummaryRecord record = aggregator.writeSummary(job, outcomes).record();

        assertThat(record.getOverallAction()).isEqualTo("APPROVE");
        assertThat(record.getCoverBrief()).contains("拟办 建议通过").doesNotContain("APPROVE");
        assertThat(PrecheckSummaryAggregator.overallActionLabel("APPROVE")).isEqualTo("建议通过");
    }

    @Test
    @DisplayName("块1-1c：部分通过汇总 coverBrief 中文「建议部分通过」，不含 PARTIAL_APPROVE 英文枚举")
    void coverBriefLocalizesPartialApprove() {
        activeTask("9522", 608L, 0, LocalDateTime.now());
        PrecheckJob job = job("9522", "608", PrecheckJob.TRIGGER_SUBMIT);
        List<EntryOutcome> outcomes = List.of(
                outcome(1, "GREEN", "DONE"), outcome(2, "GREEN", "DONE"),
                outcome(3, "GREEN", "DONE"), outcome(4, "YELLOW", "DONE"));

        PrecheckSummaryRecord record = aggregator.writeSummary(job, outcomes).record();

        assertThat(record.getOverallAction()).isEqualTo("PARTIAL_APPROVE");
        assertThat(record.getCoverBrief())
                .contains("拟办 建议部分通过")
                .doesNotContain("PARTIAL_APPROVE", "APPROVE");
        assertThat(PrecheckSummaryAggregator.overallActionLabel("PARTIAL_APPROVE")).isEqualTo("建议部分通过");
    }

    @Test
    @DisplayName("块1-2：历史 coverBrief 英文枚举兼容清洗（含无空格变体，空值归一为空串）")
    void legacyCoverBriefEnumsAreSanitized() {
        assertThat(ReviewPrecheckViewAssembler.sanitizeCoverBrief("共 3 份：🟢2 🟡1 🔴0，拟办 PARTIAL_APPROVE"))
                .isEqualTo("共 3 份：🟢2 🟡1 🔴0，拟办 建议部分通过");
        assertThat(ReviewPrecheckViewAssembler.sanitizeCoverBrief("共 2 份：🟢0 🟡1 🔴1，拟办MANUAL_ONLY"))
                .isEqualTo("共 2 份：🟢0 🟡1 🔴1，拟办建议人工复核");
        assertThat(ReviewPrecheckViewAssembler.sanitizeCoverBrief("拟办 APPROVE")).isEqualTo("拟办 建议通过");
        // 已是中文/无枚举的速报原样返回
        assertThat(ReviewPrecheckViewAssembler.sanitizeCoverBrief("共 1 份：🟢1 🟡0 🔴0，拟办 建议通过"))
                .isEqualTo("共 1 份：🟢1 🟡0 🔴0，拟办 建议通过");
        assertThat(ReviewPrecheckViewAssembler.sanitizeCoverBrief(null)).isEmpty();
        assertThat(ReviewPrecheckViewAssembler.sanitizeCoverBrief("   ")).isEmpty();
    }

    @Test
    @DisplayName("块1-3：待办假 DONE 降级——Job 终态 DONE 但 summary 全 0 无条目 → NONE；可信汇总仍 DONE")
    void fakeDoneSummaryDowngradedToNoneInTodoList() {
        summary("9551", "621", "共 0 份：🟢0 🟡0 🔴0，拟办 MANUAL_ONLY", 0, 0, 0, "[]");
        summary("9552", "622", "共 2 份：🟢2 🟡0 🔴0，拟办 APPROVE", 2, 0, 0, "[]");
        terminalJob("9551");
        terminalJob("9552");

        ReviewPrecheckViewAssembler.TodoPrecheck todo = assembler(null).attachTodoPrecheck(List.of(
                new ReviewPrecheckViewAssembler.TodoRow("9551", "621", "normal", false, 3),
                new ReviewPrecheckViewAssembler.TodoRow("9552", "622", "normal", false, 2)), "tok", 1L);
        Map<String, ReviewPrecheckViewAssembler.TodoRowView> byTask = new java.util.HashMap<>();
        todo.rows().forEach(row -> byTask.put(row.taskId(), row));

        // 假 DONE：绝不回显 DONE（禁止「AI 已预审 + ✨ —」）
        assertThat(byTask.get("9551").precheckStatus()).isEqualTo("NONE");
        assertThat(byTask.get("9551").coverBrief()).contains("建议人工复核").doesNotContain("MANUAL_ONLY");
        // 可信汇总：DONE 且历史旧枚举已清洗为中文
        assertThat(byTask.get("9552").precheckStatus()).isEqualTo("DONE");
        assertThat(byTask.get("9552").coverBrief()).isEqualTo("共 2 份：🟢2 🟡0 🔴0，拟办 建议通过");
    }

    @Test
    @DisplayName("块1-4：详情条目对齐守恒——未命中预审缓存的待审行补黄灯，total==绿+黄+红==focus+normal")
    void detailAlignsUncachedPendingRowsIntoFocus() throws Exception {
        PrecheckEntryResult cached = insertEntry("631", "e1", "可研批复", "GREEN");
        summary("9561", "631", "共 2 份：🟢1 🟡1 🔴0，拟办 PARTIAL_APPROVE", 1, 0, 0,
                "[" + cached.getId() + "]");

        Map<String, Object> precheck = assembler(mockRestClient()).buildPrecheckDetail(
                taskRef("9561", "631"), null, nonPmGates(), pendingRows("e1", "e2"), false, "tok", 1L)
                .precheck();

        assertThat(precheck.get("status")).isEqualTo("DONE");
        assertThat(precheck.get("totalEntries")).isEqualTo(2);
        assertThat(precheck.get("greenCount")).isEqualTo(1);
        assertThat(precheck.get("yellowCount")).isEqualTo(1);
        assertThat(precheck.get("redCount")).isEqualTo(0);

        List<Map<String, Object>> focus = itemList(precheck.get("focusItems"));
        List<Map<String, Object>> normal = itemList(precheck.get("normalItems"));
        assertThat(focus).hasSize(1);
        assertThat(normal).hasSize(1);
        int total = intValue(precheck.get("totalEntries"));
        assertThat(total).isEqualTo(focus.size() + normal.size())
                .isEqualTo(intValue(precheck.get("greenCount"))
                        + intValue(precheck.get("yellowCount"))
                        + intValue(precheck.get("redCount")));
        // 未命中缓存的 e2 以黄灯降级占位保留在体检单中（原序行号 2）
        assertThat(focus.get(0).get("entryId")).isEqualTo("e2");
        assertThat(focus.get(0).get("rowNo")).isEqualTo(2);
        assertThat(focus.get(0).get("lightColor")).isEqualTo("YELLOW");
        assertThat(focus.get(0).get("defaultPass")).isEqualTo(false);
        assertThat(String.valueOf(focus.get(0).get("evidence")))
                .isEqualTo(ReviewPrecheckViewAssembler.PRECHECK_MISSING_EVIDENCE);
    }

    @Test
    @DisplayName("块1-5：详情假 DONE（汇总全 0 无条目 + Job 终态 DONE）→ status=NONE，待审行占位黄灯计数不再为 0")
    void fakeDoneDetailDowngradedToNoneWithYellowPlaceholder() throws Exception {
        summary("9571", "641", "共 0 份：🟢0 🟡0 🔴0，拟办 MANUAL_ONLY", 0, 0, 0, "[]");
        terminalJob("9571");

        Map<String, Object> precheck = assembler(mockRestClient()).buildPrecheckDetail(
                taskRef("9571", "641"), null, nonPmGates(), pendingRows("e1"), false, "tok", 1L)
                .precheck();

        assertThat(precheck.get("status")).isEqualTo("NONE");
        assertThat(precheck.get("totalEntries")).isEqualTo(1);
        assertThat(precheck.get("greenCount")).isEqualTo(0);
        assertThat(precheck.get("yellowCount")).isEqualTo(1);
        assertThat(precheck.get("redCount")).isEqualTo(0);
        List<Map<String, Object>> focus = itemList(precheck.get("focusItems"));
        assertThat(focus).hasSize(1);
        assertThat(focus.get(0).get("lightColor")).isEqualTo("YELLOW");
        assertThat(String.valueOf(focus.get(0).get("evidence")))
                .isEqualTo(ReviewPrecheckViewAssembler.PRECHECK_MISSING_EVIDENCE);
        assertThat(itemList(precheck.get("normalItems"))).isEmpty();
    }

    @Test
    @DisplayName("块1-6：口径工具——汇总可信判定 / 未命中行筛选 / 灯色计数守恒")
    void conservationHelpersBehave() {
        assertThat(ReviewPrecheckViewAssembler.hasReliableSummary(null)).isFalse();
        assertThat(ReviewPrecheckViewAssembler.hasReliableSummary(record(0, 0, 0, "[]"))).isFalse();
        assertThat(ReviewPrecheckViewAssembler.hasReliableSummary(record(0, 0, 0, "[9001]"))).isTrue();
        assertThat(ReviewPrecheckViewAssembler.hasReliableSummary(record(2, 1, 0, "[]"))).isTrue();

        assertThat(ReviewPrecheckViewAssembler.unmatchedRowKeys(List.of("e1", "e2", "e3"), Set.of("e1", "e3")))
                .containsExactly("e2");
        assertThat(ReviewPrecheckViewAssembler.unmatchedRowKeys(List.of(), Set.of())).isEmpty();
        assertThat(ReviewPrecheckViewAssembler.unmatchedRowKeys(List.of("e1"), null)).containsExactly("e1");

        ReviewPrecheckViewAssembler.ColorTally tally = ReviewPrecheckViewAssembler.tallyColors(
                List.<Map<String, Object>>of(Map.of("lightColor", "RED"), Map.of("lightColor", "YELLOW")),
                List.<Map<String, Object>>of(Map.of("lightColor", "GREEN"), Map.of()));
        assertThat(tally.green()).isEqualTo(1);
        assertThat(tally.yellow()).isEqualTo(2); // 未知/空灯色计入黄灯
        assertThat(tally.red()).isEqualTo(1);
        assertThat(tally.total()).isEqualTo(4);
    }

    // ────────────────────────── 块 1 夹具 ──────────────────────────

    /** 构造装配器：待办/详情装配只需 cacheStore + jobStore，REST 侧可空（详情用 mock depts 返回空） */
    private ReviewPrecheckViewAssembler assembler(RestActionClient rest) {
        return new ReviewPrecheckViewAssembler(cacheStore, jobStore, null, rest, null, mapper);
    }

    /** 部门清单桩：/system/dept/simple-list 恒返回空数组（详情 loadDepts 不阻断断言） */
    private RestActionClient mockRestClient() {
        RestActionClient rest = Mockito.mock(RestActionClient.class);
        Mockito.when(rest.get(Mockito.anyString(), Mockito.any(), Mockito.anyString(), Mockito.any()))
                .thenReturn(RestActionClient.ActionResult.ok(200, mapper.createArrayNode()));
        return rest;
    }

    private void summary(String taskId, String ledgerId, String coverBrief,
                         int green, int yellow, int red, String entryCacheIdsJson) {
        assertThat(cacheStore.upsertSummary(record(taskId, ledgerId, coverBrief, green, yellow, red,
                entryCacheIdsJson))).isTrue();
    }

    private static PrecheckSummaryRecord record(int green, int yellow, int red, String entryCacheIdsJson) {
        return record("t-" + green + yellow + red, "l-" + green + yellow + red, "共 0 份",
                green, yellow, red, entryCacheIdsJson);
    }

    private static PrecheckSummaryRecord record(String taskId, String ledgerId, String coverBrief,
                                                int green, int yellow, int red, String entryCacheIdsJson) {
        return PrecheckSummaryRecord.builder()
                .taskId(taskId).ledgerId(ledgerId).jobId(1L)
                .bucketCode("P4_NORMAL").tagsJson("[]").coverBrief(coverBrief)
                .greenCount(green).yellowCount(yellow).redCount(red)
                .overallAction("MANUAL_ONLY").recommendedApproversJson("[]")
                .entryCacheIdsJson(entryCacheIdsJson).ruleBundleHash("RB").build();
    }

    /** 历史脏终态 Job：status 直接置 DONE（summary 缺失/全 0 但有终态完成单） */
    private void terminalJob(String taskId) {
        jobStore.insert(PrecheckJob.builder()
                .taskId(taskId).ledgerId("L-" + taskId).instanceId("I-" + taskId)
                .triggerType(PrecheckJob.TRIGGER_SUBMIT).priority(50)
                .ledgerFingerprint("fp-" + taskId).ruleBundleHash("rb-" + taskId)
                .totalEntries(0).build());
        jdbc.update("UPDATE agentx_review_precheck_job SET status = ? WHERE task_id = ?",
                PrecheckJob.STATUS_DONE, taskId);
    }

    private PrecheckEntryResult insertEntry(String ledgerId, String entryId, String category, String lightColor) {
        PrecheckEntryResult row = PrecheckEntryResult.builder()
                .ledgerId(ledgerId).entryId(entryId)
                .categoryCode("DOC_" + entryId).categoryName(category)
                .contentMd5("md5-" + entryId).ruleVersion(0).lastRejectHash("")
                .docMode("ELECTRONIC").lightColor(lightColor).suggestAction("APPROVE")
                .evidenceSummary("[第1页] 与申报一致").historyTipsJson("[]")
                .prefillPmOpinion("通过。").status("DONE").costMs(10).build();
        cacheStore.insertEntry(row);
        return row;
    }

    private ReviewSupport.ReviewTaskRef taskRef(String taskId, String ledgerId) {
        return new ReviewSupport.ReviewTaskRef(taskId, "9701", ledgerId, "approval",
                "预审任务_" + taskId, "资料备案", "资料备案", 1, false, "",
                "张三", "2026-12-01 10:00:00", true, true, null);
    }

    /** 非 PM 角色门控（部门/领导总意见口径） */
    private static ReviewSupport.RoleGates nonPmGates() {
        return new ReviewSupport.RoleGates(false, true, Set.of("staff_role"), Set.of(), Set.of(), "");
    }

    private List<JsonNode> pendingRows(String... entryIds) {
        List<JsonNode> rows = new java.util.ArrayList<>();
        for (String entryId : entryIds) {
            rows.add(mapper.createObjectNode()
                    .put("entryId", entryId)
                    .put("category", "类别-" + entryId)
                    .put("notApplicable", 0)
                    .put("summary", "已取得-" + entryId));
        }
        return rows;
    }

    @SuppressWarnings("unchecked")
    private static List<Map<String, Object>> itemList(Object raw) {
        return raw == null ? List.of() : (List<Map<String, Object>>) raw;
    }

    private static int intValue(Object raw) {
        return raw instanceof Number num ? num.intValue() : 0;
    }
}
