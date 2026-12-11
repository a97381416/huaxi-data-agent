package com.llmetor.dataagent.dataagent.review.precheck.poll;

import com.llmetor.dataagent.dataagent.review.precheck.support.PrecheckTestDb;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;

import javax.sql.DataSource;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 华西共享库只读仓库 SQL 口径：活跃待审台账三表 JOIN / 水位线 / 会签去重 / 驳回意见识别。
 */
class HuaxiTaskReadRepositoryTest {

    private static final LocalDateTime BASE = LocalDateTime.of(2026, 2, 1, 9, 0);

    private JdbcTemplate jdbc;
    private HuaxiTaskReadRepository repository;

    @BeforeEach
    void setUp() {
        DataSource ds = PrecheckTestDb.createDataSource();
        PrecheckTestDb.createAllTables(ds);
        jdbc = new JdbcTemplate(ds);
        repository = new HuaxiTaskReadRepository(ds);
    }

    @Test
    @DisplayName("水位线过滤：仅返回 update_time >= 水位线的活跃待审台账")
    void watermarkFilter() {
        PrecheckTestDb.insertActiveLedger(jdbc, 1L, 11L, 21L, 31L, BASE.minusHours(2));
        PrecheckTestDb.insertActiveLedger(jdbc, 2L, 12L, 22L, 32L, BASE.plusMinutes(1));

        List<ActiveLedgerRow> rows = repository.findActiveLedgers(BASE);

        assertThat(rows).hasSize(1);
        assertThat(rows.get(0).ledgerId()).isEqualTo("32");
        assertThat(rows.get(0).taskId()).isEqualTo("2");
        assertThat(rows.get(0).instanceId()).isEqualTo("22");
    }

    @Test
    @DisplayName("JOIN 口径：node_type 非 approval 的运行任务（如填报节点）不视为待审")
    void onlyApprovalNodesCount() {
        // 台账 41 挂在 running 但 node_type='fill' 的节点上
        jdbc.update("INSERT INTO ru_task_node (id, instance_id, node_type, status) VALUES (1111, 2111, 'fill', 'running')");
        jdbc.update("INSERT INTO ru_task (id, instance_id, node_id, status, update_time) VALUES (41, 2111, 1111, 'running', ?)", BASE.plusMinutes(1));
        jdbc.update("INSERT INTO doc_ledger (id, status, current_instance_id, update_time) VALUES (41, 1, 2111, ?)", BASE.plusMinutes(1));
        // 台账 42 状态非审批中（status=3 已驳回）不返回
        PrecheckTestDb.insertActiveLedger(jdbc, 42L, 1142L, 2142L, 4242L, BASE.plusMinutes(1));
        jdbc.update("UPDATE doc_ledger SET status = 3 WHERE id = 4242");

        List<ActiveLedgerRow> rows = repository.findActiveLedgers(BASE);

        assertThat(rows).isEmpty();
    }

    @Test
    @DisplayName("会签去重：同一台账多个并行审批任务只入队一次")
    void coSignTasksDeduplicatedByLedger() {
        long ledger = 51L;
        long instance = 2151L;
        jdbc.update("INSERT INTO ru_task_node (id, instance_id, node_type, status) VALUES (1151, ?, 'approval', 'running')", instance);
        jdbc.update("INSERT INTO ru_task_node (id, instance_id, node_type, status) VALUES (1152, ?, 'approval', 'running')", instance);
        jdbc.update("INSERT INTO ru_task (id, instance_id, node_id, status, update_time) VALUES (51, ?, 1151, 'running', ?)", instance, BASE.plusMinutes(1));
        jdbc.update("INSERT INTO ru_task (id, instance_id, node_id, status, update_time) VALUES (52, ?, 1152, 'running', ?)", instance, BASE.plusMinutes(2));
        jdbc.update("INSERT INTO doc_ledger (id, status, current_instance_id, update_time) VALUES (?, 1, ?, ?)", ledger, instance, BASE.plusMinutes(1));

        List<ActiveLedgerRow> rows = repository.findActiveLedgers(BASE);

        assertThat(rows).hasSize(1);
        assertThat(rows.get(0).taskId()).isEqualTo("51"); // 保留最早任务
    }

    @Test
    @DisplayName("批量明细查询：按台账分组返回且排序稳定")
    void entriesGroupedByLedger() {
        PrecheckTestDb.insertEntry(jdbc, 601L, 61L, "DOC_A", "类别A", "u1", BASE);
        PrecheckTestDb.insertEntry(jdbc, 602L, 61L, "DOC_B", "类别B", "u2", BASE);
        PrecheckTestDb.insertEntry(jdbc, 603L, 62L, "DOC_A", "类别A", "u3", BASE);

        Map<String, List<LedgerEntryRow>> grouped = repository.findEntriesByLedgers(List.of("61", "62"));

        assertThat(grouped).containsOnlyKeys("61", "62");
        assertThat(grouped.get("61")).extracting(LedgerEntryRow::id).containsExactly(601L, 602L);
        assertThat(grouped.get("62")).hasSize(1);
        assertThat(grouped.get("61").get(0).categoryCode()).isEqualTo("DOC_A");
    }

    @Test
    @DisplayName("G1 上次退回意见：仅识别同任务 approve_status='2'（驳回）的 opinion，通过意见不误报")
    void lastRejectionOnlyFromRejectedTasks() {
        // 任务 71：驳回（approve_status=2）
        jdbc.update("INSERT INTO hi_task_variable (instance_id, task_id, var_key, var_value) VALUES (210, 71, 'approve_status', '2')");
        jdbc.update("INSERT INTO hi_task_variable (instance_id, task_id, var_key, var_value) VALUES (210, 71, 'opinion', '附件模糊，退回')");
        // 任务 72：通过（approve_status=1，意见不是驳回理由）
        jdbc.update("INSERT INTO hi_task_variable (instance_id, task_id, var_key, var_value) VALUES (210, 72, 'approve_status', '1')");
        jdbc.update("INSERT INTO hi_task_variable (instance_id, task_id, var_key, var_value) VALUES (210, 72, 'opinion', '同意，注意后续补录')");

        String opinion = repository.findLastRejectionOpinion("210");

        assertThat(opinion).isEqualTo("附件模糊，退回");
        assertThat(repository.findLastRejectionOpinion("999")).isNull(); // 无历史
        assertThat(repository.findLastRejectionOpinion(null)).isNull(); // 防御
    }

    @Test
    @DisplayName("第三层轻提示：同类（category_code）他台账近 3 条驳回意见，排除自身且按最近优先截断")
    void recentCategoryTipsLimitedAndExcludingSelf() {
        // 当前台账 81（DOC_X）：其台账行由下方 insertRejected(自身旧驳回) 创建，仅作自身排除项
        PrecheckTestDb.insertEntry(jdbc, 701L, 81L, "DOC_X", "类别X", "u", BASE);
        insertRejected(220, 82L, "DOC_X", "提示1：文号不一致");
        insertRejected(221, 83L, "DOC_X", "提示2：面积不符");
        insertRejected(222, 84L, "DOC_X", "提示3：缺红线图");
        insertRejected(223, 85L, "DOC_X", "提示4：有效期过期（超限截断）");
        // 自身 ledger 81 的历史驳回 → 排除
        insertRejected(224, 81L, "DOC_X", "自身旧驳回（应排除）");
        // 异类 DOC_Y 台账 → 不命中
        insertRejected(225, 86L, "DOC_Y", "异类驳回（不应命中）");

        List<String> tips = repository.findRecentCategoryRejectionTips("DOC_X", "81", 3);

        assertThat(tips).hasSize(3);
        assertThat(tips).doesNotContain("自身旧驳回（应排除）", "异类驳回（不应命中）");
        assertThat(tips).contains("提示3：缺红线图"); // 最近优先：截断保留最新的 3 条之一
    }

    @Test
    @DisplayName("按 taskId + assignee 精准定位：待办/已办命中，他人任务返回 null")
    void findUserTaskByIdAndCountApprovalTodos() {
        jdbc.update("INSERT INTO system_users (id, nickname) VALUES (900, '发起人甲')");
        jdbc.update("INSERT INTO ru_task_node (id, instance_id, node_name, node_type, status) VALUES (501, 601, '项目经理审核', 'approval', 'running')");
        jdbc.update("INSERT INTO ru_task (id, instance_id, node_id, instance_title, node_name, category, category_label, business_id, priority, assignee_id, initiator_id, status, create_time, tenant_id) "
                        + "VALUES (701, 601, 501, '待办任务A', '项目经理审核', 'doc_collect', '资料备案', '801', 2, 1001, 900, 'running', ?, 1)",
                LocalDateTime.now().minusDays(2));
        jdbc.update("INSERT INTO ru_task_variable (instance_id, task_id, var_key, var_value) VALUES (601, 701, 'partial_flag', '1')");

        jdbc.update("INSERT INTO hi_task_node (id, instance_id, node_name, node_type, status) VALUES (502, 602, '部门审核', 'approval', 'completed')");
        jdbc.update("INSERT INTO hi_task (id, instance_id, node_id, instance_title, node_name, category, category_label, business_id, priority, assignee_id, initiator_id, status, create_time, end_time, tenant_id) "
                        + "VALUES (702, 602, 502, '已办任务B', '部门审核', 'doc_collect', '资料备案', '802', 3, 1001, 900, 'completed', ?, ?, 1)",
                LocalDateTime.now().minusDays(5), LocalDateTime.now().minusDays(1));
        jdbc.update("INSERT INTO hi_task_variable (instance_id, task_id, var_key, var_value) VALUES (602, 702, 'opinion', '审核通过')");

        HuaxiTaskReadRepository.UserTaskRow todoHit = repository.findUserTaskById(1001L, 1L, "701");
        assertThat(todoHit).isNotNull();
        assertThat(todoHit.todo()).isTrue();
        assertThat(todoHit.partialFlag()).isTrue();
        assertThat(todoHit.initiatorName()).isEqualTo("发起人甲");
        assertThat(todoHit.businessId()).isEqualTo("801");

        HuaxiTaskReadRepository.UserTaskRow doneHit = repository.findUserTaskById(1001L, 1L, "702");
        assertThat(doneHit).isNotNull();
        assertThat(doneHit.todo()).isFalse();
        assertThat(doneHit.opinion()).isEqualTo("审核通过");

        // 他人任务严格隔离
        assertThat(repository.findUserTaskById(2002L, 1L, "701")).isNull();
        assertThat(repository.countUserApprovalTodos(1001L, 1L)).isEqualTo(1);
        assertThat(repository.countUserApprovalTodos(2002L, 1L)).isEqualTo(0);
    }

    @Test
    @DisplayName("方案A全量 6 维 facets 统计与跨页筛选排序真分页")
    void computeTodoStatsAndQueryFilteredPage() {
        jdbc.update("INSERT INTO system_users (id, nickname) VALUES (901, '张申报')");
        jdbc.update("INSERT INTO doc_project (id, name, code) VALUES (301, '南三高速公路项目', 'XM-001')");
        jdbc.update("INSERT INTO doc_ledger (id, project_id, doc_number, status, is_special, current_instance_id, update_time) VALUES (811, 301, 'DOC-SP-01', 1, 1, 611, ?)", LocalDateTime.now());
        jdbc.update("INSERT INTO doc_ledger (id, project_id, doc_number, status, is_special, current_instance_id, update_time) VALUES (812, 301, 'DOC-NM-02', 1, 0, 612, ?)", LocalDateTime.now());

        jdbc.update("INSERT INTO ru_task_node (id, instance_id, node_name, node_type, status) VALUES (511, 611, 'PM审核', 'approval', 'running')");
        jdbc.update("INSERT INTO ru_task_node (id, instance_id, node_name, node_type, status) VALUES (512, 612, 'PM审核', 'approval', 'running')");
        jdbc.update("INSERT INTO ru_task (id, instance_id, node_id, instance_title, node_name, category_label, business_id, assignee_id, initiator_id, status, create_time, tenant_id) "
                        + "VALUES (711, 611, 511, '特殊超期任务', 'PM审核', '资料备案', '811', 1001, 901, 'running', ?, 1)",
                LocalDateTime.now().minusDays(10));
        jdbc.update("INSERT INTO ru_task (id, instance_id, node_id, instance_title, node_name, category_label, business_id, assignee_id, initiator_id, status, create_time, tenant_id) "
                        + "VALUES (712, 612, 512, '常规新任务', 'PM审核', '资料备案', '812', 1001, 901, 'running', ?, 1)",
                LocalDateTime.now().minusDays(1));
        jdbc.update("INSERT INTO agentx_review_precheck_summary (task_id, ledger_id, job_id, bucket_code, tags_json, cover_brief, green_count, yellow_count, red_count, overall_action, entry_cache_ids_json, rule_bundle_hash) "
                        + "VALUES ('711', '811', 1, 'P2_OVERDUE', '[\"超期\",\"特殊流程\"]', '存在缺章', 1, 0, 1, 'PARTIAL_APPROVE', '[]', 'h1')");

        HuaxiTaskReadRepository.TodoFacetStats stats = repository.computeUserTodoStats(1001L, 1L);
        assertThat(stats.facets())
                .containsEntry("all", 2)
                .containsEntry("risk", 1)
                .containsEntry("overdue", 1)
                .containsEntry("special", 1)
                .containsEntry("unprechecked", 1);

        HuaxiTaskReadRepository.FilteredTodoPage specialPage =
                repository.queryFilteredTodoPage(1001L, 1L, "special", "", "priority", 1, 1);
        assertThat(specialPage.matchedTotal()).isEqualTo(1);
        assertThat(specialPage.rows()).extracting(HuaxiTaskReadRepository.UserTaskRow::taskId).containsExactly("711");

        HuaxiTaskReadRepository.FilteredTodoPage kwPage =
                repository.queryFilteredTodoPage(1001L, 1L, "all", "DOC-NM-02", "newest", 1, 10);
        assertThat(kwPage.matchedTotal()).isEqualTo(1);
        assertThat(kwPage.rows()).extracting(HuaxiTaskReadRepository.UserTaskRow::taskId).containsExactly("712");
    }

    /** 造一个「曾因 opinion 被驳回」的历史台账：ledger + 同类明细 + approve_status=2/opinion 变量 */
    private void insertRejected(int seq, long ledgerId, String categoryCode, String opinion) {
        long instance = 3000L + seq;
        long task = 4000L + seq;
        jdbc.update("INSERT INTO doc_ledger (id, status, current_instance_id, update_time) VALUES (?, 3, ?, ?)",
                ledgerId, instance, BASE.minusDays(1));
        PrecheckTestDb.insertEntry(jdbc, 8000L + seq, ledgerId, categoryCode, "类别" + categoryCode, "u", BASE.minusDays(1));
        jdbc.update("INSERT INTO hi_task_variable (id, instance_id, task_id, var_key, var_value) VALUES (?, ?, ?, 'approve_status', '2')",
                5000L + seq, instance, task);
        jdbc.update("INSERT INTO hi_task_variable (id, instance_id, task_id, var_key, var_value) VALUES (?, ?, ?, 'opinion', ?)",
                6000L + seq, instance, task, opinion);
    }
}
