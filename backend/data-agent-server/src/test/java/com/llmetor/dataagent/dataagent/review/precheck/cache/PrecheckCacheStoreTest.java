package com.llmetor.dataagent.dataagent.review.precheck.cache;

import com.llmetor.dataagent.dataagent.review.precheck.queue.PrecheckJob;
import com.llmetor.dataagent.dataagent.review.precheck.queue.PrecheckJobStore;
import com.llmetor.dataagent.dataagent.review.precheck.support.PrecheckTestDb;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;

import javax.sql.DataSource;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 四元组缓存、summary UPSERT 与驾驶舱批量查询单测（对齐 TC-404 / TC-405 / GAP-06 / TC-706 幂等语义）。
 */
class PrecheckCacheStoreTest {

    private DataSource ds;
    private JdbcTemplate jdbc;
    private PrecheckCacheStore store;
    private PrecheckJobStore jobStore;

    @BeforeEach
    void setUp() {
        ds = PrecheckTestDb.createDataSource();
        PrecheckTestDb.createAllTables(ds);
        jdbc = new JdbcTemplate(ds);
        store = new PrecheckCacheStore(ds);
        jobStore = new PrecheckJobStore(ds);
    }

    private PrecheckEntryResult row(String entryId, String md5, int ruleVersion, String rejectHash, String light) {
        return PrecheckEntryResult.builder()
                .ledgerId("501")
                .entryId(entryId)
                .categoryCode("DOC_FEASIBILITY")
                .categoryName("可研批复")
                .contentMd5(md5)
                .ruleVersion(ruleVersion)
                .lastRejectHash(rejectHash)
                .docMode("ELECTRONIC")
                .lightColor(light)
                .suggestAction("APPROVE")
                .evidenceSummary("[第1页] 一致")
                .status("DONE")
                .build();
    }

    @Test
    @DisplayName("TC-404a：四元组精确命中——同 entry+md5+rule+hash 命中；任一维度变化即未命中")
    void quadCacheHitAndMiss() {
        store.insertEntry(row("801", "M1", 2, "", "GREEN"));

        assertThat(store.findEntryCache("801", "M1", 2, "")).isPresent();
        // 文件变了
        assertThat(store.findEntryCache("801", "M2", 2, "")).isEmpty();
        // 规则发版了
        assertThat(store.findEntryCache("801", "M1", 3, "")).isEmpty();
        // 退回意见变了（原样重提穿透）
        assertThat(store.findEntryCache("801", "M1", 2, "H_REJECT")).isEmpty();
    }

    @Test
    @DisplayName("TC-404b：四元组唯一约束防同键重复重跑；跨四元组历史行并存构成审计链")
    void quadUniqueConstraintAndAuditTrail() {
        store.insertEntry(row("801", "M1", 2, "", "GREEN"));
        // 同四元组重复写入被唯一约束拦截（防重跑重复缓存，对齐 V11 DDL UNIQUE）
        org.assertj.core.api.Assertions.assertThatThrownBy(
                        () -> store.insertEntry(row("801", "M1", 2, "", "YELLOW")))
                .isInstanceOf(org.springframework.dao.DuplicateKeyException.class);
        assertThat(store.findEntryCache("801", "M1", 2, "").orElseThrow().getLightColor())
                .isEqualTo("GREEN");

        // 跨四元组（退回意见变化）历史行并存：旧行不删，审计链完整（对齐 TC-405/TC-706）
        store.insertEntry(row("801", "M1", 2, "H_REJECT_01", "RED"));
        assertThat(jdbc.queryForObject(
                "SELECT COUNT(*) FROM agentx_review_precheck_entry WHERE entry_id = '801'", Integer.class))
                .isEqualTo(2);
        assertThat(store.findEntryCache("801", "M1", 2, "H_REJECT_01").orElseThrow().getLightColor())
                .isEqualTo("RED");
    }

    @Test
    @DisplayName("GAP-06/TC-706：summary UPSERT 幂等——同 task_id 重写更新而非插入；job_id 倒退被拦截")
    void summaryUpsertIdempotentWithMonotonicJobGuard() {
        PrecheckSummaryRecord v1 = PrecheckSummaryRecord.builder()
                .taskId("9501").ledgerId("501").jobId(1L)
                .bucketCode("P4_NORMAL").tagsJson("[]").coverBrief("第一版")
                .greenCount(10).yellowCount(1).redCount(1)
                .overallAction("MANUAL_ONLY").recommendedApproversJson("[]")
                .entryCacheIdsJson("[1,2]").ruleBundleHash("RB_V1").build();
        assertThat(store.upsertSummary(v1)).isTrue();

        PrecheckSummaryRecord v2 = PrecheckSummaryRecord.builder()
                .taskId("9501").ledgerId("501").jobId(2L)
                .bucketCode("P1_RESUBMIT").tagsJson("[\"二次重提\"]").coverBrief("第二版")
                .greenCount(11).yellowCount(1).redCount(0)
                .overallAction("PARTIAL_APPROVE").recommendedApproversJson("[]")
                .entryCacheIdsJson("[1,2,3]").ruleBundleHash("RB_V2").build();
        assertThat(store.upsertSummary(v2)).isTrue();

        // task_id 唯一键：仍只有 1 行；job_id 单调推进到 2
        assertThat(jdbc.queryForObject(
                "SELECT COUNT(*) FROM agentx_review_precheck_summary WHERE task_id = '9501'", Integer.class))
                .isEqualTo(1);
        PrecheckSummaryRecord current = store.findSummary("9501").orElseThrow();
        assertThat(current.getJobId()).isEqualTo(2L);
        assertThat(current.getRedCount()).isZero();
        assertThat(current.getRuleBundleHash()).isEqualTo("RB_V2");

        // 反向断言：旧 Job（id=1）永远覆写不了新 Job 的汇总
        PrecheckSummaryRecord stale = PrecheckSummaryRecord.builder()
                .taskId("9501").ledgerId("501").jobId(1L)
                .bucketCode("P4_NORMAL").tagsJson("[]").coverBrief("过期脏写")
                .greenCount(0).yellowCount(0).redCount(0)
                .overallAction("MANUAL_ONLY").recommendedApproversJson("[]")
                .entryCacheIdsJson("[]").ruleBundleHash("RB_OLD").build();
        assertThat(store.upsertSummary(stale)).isFalse();
        assertThat(store.findSummary("9501").orElseThrow().getCoverBrief()).isEqualTo("第二版");
    }

    @Test
    @DisplayName("P0-1：PG 方言 ::jsonb 仅修饰占位符 ?::jsonb，绝不出现在列名上")
    void postgresJsonbCastAttachedToPlaceholdersOnly() {
        String insertEntry = PrecheckCacheStore.buildInsertEntrySql("::jsonb");
        assertThat(insertEntry).contains("parsed_pages_json, seal_result_json,");
        assertThat(insertEntry).doesNotContain("parsed_pages_json::jsonb");
        assertThat(insertEntry).doesNotContain("seal_result_json::jsonb");
        assertThat(insertEntry).doesNotContain("history_tips_json::jsonb");
        assertThat(insertEntry).contains("?::jsonb");

        String updateSummary = PrecheckCacheStore.buildUpdateSummarySql("::jsonb", "<");
        assertThat(updateSummary).contains("tags_json = ?::jsonb");
        assertThat(updateSummary).contains("recommended_approvers = ?::jsonb");
        assertThat(updateSummary).contains("entry_cache_ids_json = ?::jsonb");
        assertThat(updateSummary).doesNotContain("tags_json::jsonb");

        String insertSummary = PrecheckCacheStore.buildInsertSummarySql("::jsonb");
        assertThat(insertSummary).contains("tags_json, cover_brief");
        assertThat(insertSummary).doesNotContain("tags_json::jsonb");
        assertThat(insertSummary).contains("?::jsonb");
    }

    @Test
    @DisplayName("块1：findSummariesByTaskIds 一次 IN 批量查回多条 summary；空集合不发 SQL 返回空 Map")
    void findSummariesByTaskIdsBatch() {
        store.upsertSummary(summary("9511", "601", 1L, "P4_NORMAL", "第一单"));
        store.upsertSummary(summary("9512", "602", 2L, "P1_RESUBMIT", "第二单"));
        store.upsertSummary(summary("9513", "603", 3L, "P2_OVERDUE", "第三单"));
        // 未被查询的任务不应混入结果（验证 IN 过滤而非全表捞）
        store.upsertSummary(summary("9514", "604", 4L, "P3_SPECIAL", "第四单"));

        Map<String, PrecheckSummaryRecord> batch = store.findSummariesByTaskIds(List.of("9511", "9512", "9513"));

        assertThat(batch).hasSize(3).containsOnlyKeys("9511", "9512", "9513");
        assertThat(batch.get("9511").getBucketCode()).isEqualTo("P4_NORMAL");
        assertThat(batch.get("9511").getLedgerId()).isEqualTo("601");
        assertThat(batch.get("9512").getCoverBrief()).isEqualTo("第二单");
        assertThat(batch.get("9513").getBucketCode()).isEqualTo("P2_OVERDUE");
        assertThat(batch.get("9513").getGreenCount()).isEqualTo(5);

        // 空集合 / null：返回空 Map 且不抛异常（不发 SQL）
        assertThat(store.findSummariesByTaskIds(List.of())).isEmpty();
        assertThat(store.findSummariesByTaskIds(null)).isEmpty();
    }

    @Test
    @DisplayName("块1：findEntriesByIds 按 id 批量查回且 ASC 排序；缺失 id 忽略；空集合返回空 List")
    void findEntriesByIdsBatchOrderedAsc() {
        long id1 = store.insertEntry(row("811", "M1", 1, "", "GREEN"));
        long id2 = store.insertEntry(row("812", "M1", 1, "", "YELLOW"));
        long id3 = store.insertEntry(row("813", "M1", 1, "", "RED"));

        List<PrecheckEntryResult> rows = store.findEntriesByIds(List.of(id3, id1, id2, 987654321L));

        assertThat(rows).extracting(PrecheckEntryResult::getId).containsExactly(id1, id2, id3);
        assertThat(rows.get(0).getEntryId()).isEqualTo("811");
        assertThat(rows.get(0).getLightColor()).isEqualTo("GREEN");
        assertThat(rows.get(2).getLightColor()).isEqualTo("RED");

        assertThat(store.findEntriesByIds(List.of())).isEmpty();
        assertThat(store.findEntriesByIds(null)).isEmpty();
    }

    @Test
    @DisplayName("块1：findLatestByTaskIds 同 taskId 取 id 最大一条；多任务一次查回；空集合空 Map")
    void findLatestJobByTaskIds() {
        jobStore.insert(job("9701", "701", PrecheckJob.TRIGGER_SUBMIT, 50, 2));
        PrecheckJob first = jobStore.findLatestByTaskIds(List.of("9701")).get("9701");
        jobStore.insert(job("9701", "701", PrecheckJob.TRIGGER_ON_DEMAND, 90, 2));
        jobStore.insert(job("9702", "702", PrecheckJob.TRIGGER_SUBMIT, 50, 1));

        Map<String, PrecheckJob> latest = jobStore.findLatestByTaskIds(List.of("9701", "9702", "9799"));

        assertThat(latest).hasSize(2).containsOnlyKeys("9701", "9702");
        assertThat(latest.get("9701").getId()).isGreaterThan(first.getId());
        assertThat(latest.get("9701").getTriggerType()).isEqualTo(PrecheckJob.TRIGGER_ON_DEMAND);
        assertThat(latest.get("9701").getPriority()).isEqualTo(90);
        assertThat(latest.get("9702").getTotalEntries()).isEqualTo(1);

        assertThat(jobStore.findLatestByTaskIds(List.of())).isEmpty();
        assertThat(jobStore.findLatestByTaskIds(null)).isEmpty();
    }

    // ────────────────────────── 夹具 ──────────────────────────

    private PrecheckSummaryRecord summary(String taskId, String ledgerId, long jobId,
                                          String bucket, String coverBrief) {
        return PrecheckSummaryRecord.builder()
                .taskId(taskId).ledgerId(ledgerId).jobId(jobId)
                .bucketCode(bucket).tagsJson("[]").coverBrief(coverBrief)
                .greenCount(5).yellowCount(1).redCount(1)
                .overallAction("APPROVE").recommendedApproversJson("[]")
                .entryCacheIdsJson("[]").ruleBundleHash("RB-" + taskId).build();
    }

    private PrecheckJob job(String taskId, String ledgerId, String trigger, int priority, int totalEntries) {
        return PrecheckJob.builder()
                .taskId(taskId).ledgerId(ledgerId).instanceId("I-" + ledgerId)
                .triggerType(trigger).priority(priority)
                .ledgerFingerprint("fp-" + taskId).ruleBundleHash("rb-" + taskId)
                .totalEntries(totalEntries).build();
    }

}
