package com.llmetor.dataagent.dataagent.review.precheck;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;

import javax.sql.DataSource;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 阶段5人工核验 SQL 的自动化回归（IT，默认不随单测跑，显式 {@code -Dtest=PrecheckLedgerOutcomeIT} 执行）。
 *
 * <p>用途：把阶段5对台账 {@code 990000000000000004} 的人工核验口径固化为可重复执行的断言——
 * entry 级每个 entry 取最新一条（{@code DISTINCT ON (entry_id) ... ORDER BY entry_id, id DESC}），
 * job 与 summary 各取该台账下 id 最大的一条，覆盖灯色 / 建议动作 / 条目状态、
 * 任务完成进度、整单分桶与灯色计数。</p>
 *
 * <p>环境：内网测试库 PostgreSQL {@code 192.168.2.61:5432/zrkj-huaxi}（public schema），
 * 连接常量与 {@code TaskReadIT} 对齐；纯 JDBC（{@link JdbcTemplate} + {@link DriverManagerDataSource}），
 * 不启动 Spring 上下文。</p>
 *
 * <p>执行方式（在 {@code backend/} 目录）：
 * <pre>
 * mvn -pl data-agent-server -am test -Dtest=PrecheckLedgerOutcomeIT -DfailIfNoTests=false
 * </pre>
 * 类名以 {@code IT} 结尾，不在 surefire 默认 {@code *Test} 匹配范围内，故不会随常规单测执行。</p>
 *
 * <p><b>黄金数据说明</b>：以下预期值是「阶段5核验时点」的快照（当时 job id=184、summary id=9）。
 * 本测试只读，仅执行 SELECT，不 INSERT/UPDATE/DELETE，对库零痕迹；
 * 若预审流水线对该台账重跑导致数据演进，预期值需按新的核验结论同步更新，而不是放宽断言。
 * 注：{@code entry_id} 列存的是华西 {@code doc_file_entry.id} 全量值（…531/…532/…533）；
 * entry 的 {@code id} 列按「该 entry 的最大 id」口径校验（不绑定 35/36/37 具体值，抗历史版本清理与流水线重跑），
 * {@code doc_mode} 固定 SCAN；job 的 task_id / trigger_type 同样作为黄金值锁定。</p>
 */
@Tag("integration")
class PrecheckLedgerOutcomeIT {

    private static final String DB_URL =
            "jdbc:postgresql://192.168.2.61:5432/zrkj-huaxi?currentSchema=public";
    private static final String DB_USER = "pgvector";
    private static final String DB_PASS = "pgvector";

    /** 阶段5人工核验的黄金台账：3 个条目（1 绿 / 1 红 / 1 黄降级），整单 P1 重提 */
    private static final String LEDGER_ID = "990000000000000004";

    private JdbcTemplate jdbc;

    @BeforeEach
    void setUp() {
        DataSource ds = new DriverManagerDataSource(DB_URL, DB_USER, DB_PASS);
        jdbc = new JdbcTemplate(ds);
    }

    @Test
    @DisplayName("entry 最新版：531 绿/APPROVE/DONE、532 红/REJECT/DONE、533 黄/MANUAL_REVIEW/DEGRADED")
    void latestEntryPerEntryIdMatchesGoldenSnapshot() {
        List<Map<String, Object>> rows = jdbc.queryForList(
                "SELECT DISTINCT ON (entry_id) "
                        + "       entry_id, id, doc_mode, light_color, suggest_action, status "
                        + "FROM agentx_review_precheck_entry "
                        + "WHERE ledger_id = ? "
                        + "ORDER BY entry_id, id DESC", LEDGER_ID);
        rows.forEach(row -> System.out.println("[IT] entry 最新版: " + row));

        assertThat(rows)
                .as("ledger %s 应有 3 个 entry（531/532/533）的最新版快照，实际 %s 条", LEDGER_ID, rows.size())
                .hasSize(3);
        assertThat(rows)
                .as("entry_id 集合应为 …531/…532/…533 三个，实际 %s", rows)
                .extracting(row -> (String) row.get("entry_id"))
                .containsExactlyInAnyOrder(
                        "990000000000000531", "990000000000000532", "990000000000000533");

        // id 列口径：断言每条拿到的都是「该 entry 的最大 id」，而非绑定 35/36/37 这类具体快照值，
        // 这样历史版本被清理或流水线重跑产生新版本时，断言语义仍成立。
        Map<String, Long> maxIdByEntry = jdbc.query(
                "SELECT entry_id, MAX(id) AS max_id "
                        + "FROM agentx_review_precheck_entry "
                        + "WHERE ledger_id = ? "
                        + "GROUP BY entry_id",
                rs -> {
                    Map<String, Long> ids = new HashMap<>();
                    while (rs.next()) {
                        ids.put(rs.getString("entry_id"), rs.getLong("max_id"));
                    }
                    return ids;
                }, LEDGER_ID);

        // 531：电子件齐全 → 绿灯放行
        Map<String, Object> entry531 = rowOf(rows, "990000000000000531");
        assertThat(entry531.get("doc_mode"))
                .as("entry 531 doc_mode 应为 SCAN，实际 %s", entry531.get("doc_mode"))
                .isEqualTo("SCAN");
        assertThat(((Number) entry531.get("id")).longValue())
                .as("entry 531 应取到该 entry 的最大 id（%s），实际 %s",
                        maxIdByEntry.get("990000000000000531"), entry531.get("id"))
                .isEqualTo(maxIdByEntry.get("990000000000000531"));
        assertThat(entry531.get("light_color"))
                .as("entry 531 light_color 应为 GREEN，实际 %s", entry531.get("light_color"))
                .isEqualTo("GREEN");
        assertThat(entry531.get("suggest_action"))
                .as("entry 531 suggest_action 应为 APPROVE，实际 %s", entry531.get("suggest_action"))
                .isEqualTo("APPROVE");
        assertThat(entry531.get("status"))
                .as("entry 531 status 应为 DONE，实际 %s", entry531.get("status"))
                .isEqualTo("DONE");

        // 532：空缺且无佐证 → 红灯驳回
        Map<String, Object> entry532 = rowOf(rows, "990000000000000532");
        assertThat(entry532.get("doc_mode"))
                .as("entry 532 doc_mode 应为 SCAN，实际 %s", entry532.get("doc_mode"))
                .isEqualTo("SCAN");
        assertThat(((Number) entry532.get("id")).longValue())
                .as("entry 532 应取到该 entry 的最大 id（%s），实际 %s",
                        maxIdByEntry.get("990000000000000532"), entry532.get("id"))
                .isEqualTo(maxIdByEntry.get("990000000000000532"));
        assertThat(entry532.get("light_color"))
                .as("entry 532 light_color 应为 RED，实际 %s", entry532.get("light_color"))
                .isEqualTo("RED");
        assertThat(entry532.get("suggest_action"))
                .as("entry 532 suggest_action 应为 REJECT，实际 %s", entry532.get("suggest_action"))
                .isEqualTo("REJECT");
        assertThat(entry532.get("status"))
                .as("entry 532 status 应为 DONE，实际 %s", entry532.get("status"))
                .isEqualTo("DONE");

        // 533：解析不可恢复降级 → 黄灯转人工
        Map<String, Object> entry533 = rowOf(rows, "990000000000000533");
        assertThat(entry533.get("doc_mode"))
                .as("entry 533 doc_mode 应为 SCAN，实际 %s", entry533.get("doc_mode"))
                .isEqualTo("SCAN");
        assertThat(((Number) entry533.get("id")).longValue())
                .as("entry 533 应取到该 entry 的最大 id（%s），实际 %s",
                        maxIdByEntry.get("990000000000000533"), entry533.get("id"))
                .isEqualTo(maxIdByEntry.get("990000000000000533"));
        assertThat(entry533.get("light_color"))
                .as("entry 533 light_color 应为 YELLOW，实际 %s", entry533.get("light_color"))
                .isEqualTo("YELLOW");
        assertThat(entry533.get("suggest_action"))
                .as("entry 533 suggest_action 应为 MANUAL_REVIEW，实际 %s", entry533.get("suggest_action"))
                .isEqualTo("MANUAL_REVIEW");
        assertThat(entry533.get("status"))
                .as("entry 533 status 应为 DEGRADED，实际 %s", entry533.get("status"))
                .isEqualTo("DEGRADED");
    }

    @Test
    @DisplayName("job 最新：该台账 id 最大的一条为 PARTIAL_DONE 且 done_entries=3")
    void latestJobStatusMatchesGoldenSnapshot() {
        List<Map<String, Object>> jobs = jdbc.queryForList(
                "SELECT id, task_id, trigger_type, status, done_entries "
                        + "FROM agentx_review_precheck_job "
                        + "WHERE ledger_id = ? "
                        + "ORDER BY id DESC LIMIT 1", LEDGER_ID);
        jobs.forEach(row -> System.out.println("[IT] job 最新: " + row));

        assertThat(jobs)
                .as("ledger %s 应至少有 1 条预审 job，实际 %s 条", LEDGER_ID, jobs.size())
                .hasSize(1);
        Map<String, Object> job = jobs.get(0);

        assertThat(job.get("task_id"))
                .as("job 最新一条（id=%s）task_id 应为 990000000000000111，实际 %s",
                        job.get("id"), job.get("task_id"))
                .isEqualTo("990000000000000111");
        assertThat(job.get("trigger_type"))
                .as("job 最新一条（id=%s）trigger_type 应为 RESUBMIT，实际 %s",
                        job.get("id"), job.get("trigger_type"))
                .isEqualTo("RESUBMIT");
        assertThat(job.get("status"))
                .as("job 最新一条（id=%s）status 应为 PARTIAL_DONE，实际 %s", job.get("id"), job.get("status"))
                .isEqualTo("PARTIAL_DONE");
        int doneEntries = ((Number) job.get("done_entries")).intValue();
        assertThat(doneEntries)
                .as("job 最新一条（id=%s）done_entries 应为 3，实际 %s", job.get("id"), doneEntries)
                .isEqualTo(3);
    }

    @Test
    @DisplayName("summary 最新：P1_RESUBMIT、1 绿 1 黄 1 红、整体 MANUAL_ONLY")
    void latestSummaryMatchesGoldenSnapshot() {
        List<Map<String, Object>> summaries = jdbc.queryForList(
                "SELECT bucket_code, green_count, yellow_count, red_count, overall_action "
                        + "FROM agentx_review_precheck_summary "
                        + "WHERE ledger_id = ? "
                        + "ORDER BY id DESC LIMIT 1", LEDGER_ID);
        summaries.forEach(row -> System.out.println("[IT] summary 最新: " + row));

        assertThat(summaries)
                .as("ledger %s 应至少有 1 条预审 summary，实际 %s 条", LEDGER_ID, summaries.size())
                .hasSize(1);
        Map<String, Object> summary = summaries.get(0);

        assertThat(summary.get("bucket_code"))
                .as("summary bucket_code 应为 P1_RESUBMIT，实际 %s", summary.get("bucket_code"))
                .isEqualTo("P1_RESUBMIT");
        int green = ((Number) summary.get("green_count")).intValue();
        assertThat(green)
                .as("summary green_count 应为 1，实际 %s", green)
                .isEqualTo(1);
        int yellow = ((Number) summary.get("yellow_count")).intValue();
        assertThat(yellow)
                .as("summary yellow_count 应为 1，实际 %s", yellow)
                .isEqualTo(1);
        int red = ((Number) summary.get("red_count")).intValue();
        assertThat(red)
                .as("summary red_count 应为 1，实际 %s", red)
                .isEqualTo(1);
        assertThat(summary.get("overall_action"))
                .as("summary overall_action 应为 MANUAL_ONLY（含红灯），实际 %s", summary.get("overall_action"))
                .isEqualTo("MANUAL_ONLY");
    }

    /** 按 entry_id 取最新版行；缺失时给出可读的失败信息而非 NoSuchElementException */
    private static Map<String, Object> rowOf(List<Map<String, Object>> rows, String entryId) {
        return rows.stream()
                .filter(row -> entryId.equals(row.get("entry_id")))
                .findFirst()
                .orElseThrow(() -> new AssertionError(
                        "未找到 entry_id=" + entryId + " 的最新版记录，实际返回=" + rows));
    }
}
