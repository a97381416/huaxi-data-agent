package com.llmetor.dataagent.dataagent.review.rule;

import com.llmetor.dataagent.dataagent.review.precheck.support.PrecheckTestDb;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;

import javax.sql.DataSource;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * TC-1.1 反向禁止项（真实 SQL 层）：规则读取绝不返回未发布草稿（DRAFT）或已停用（DISABLED）规则；
 * 同编码多版本时只取最大 rule_version 的已发布快照。
 */
class JdbcReviewRuleReaderTest {

    private JdbcTemplate jdbc;
    private JdbcReviewRuleReader reader;

    @BeforeEach
    void setUp() {
        DataSource ds = PrecheckTestDb.createDataSource();
        PrecheckTestDb.createAllTables(ds);
        jdbc = new JdbcTemplate(ds);
        reader = new JdbcReviewRuleReader(ds);
    }

    @Test
    @DisplayName("反向断言：未发布（DISABLED）与已停用规则不可见，仅 ENABLED 命中")
    void unpublishedAndDisabledRulesAreInvisible() {
        PrecheckTestDb.insertEnabledRule(jdbc, "DOC_LAND_APPROVAL", "用地批准书", 3);
        // 待发布的新草稿版本（对齐规则管理模型：未发布 = status DISABLED + draft_config 暂存，v4 尚未生效）
        jdbc.update("INSERT INTO agentx_review_rule (category_code, category_name, rule_version, "
                        + "check_points, seal_config, vacant_config, status) VALUES (?,?,?,?,?,?,?)",
                "DOC_LAND_APPROVAL", "用地批准书", 4, "[]", "{}", "{}", "DISABLED");
        // 已停用的旧版本行
        jdbc.update("INSERT INTO agentx_review_rule (category_code, category_name, rule_version, "
                        + "check_points, seal_config, vacant_config, status) VALUES (?,?,?,?,?,?,?)",
                "DOC_LAND_APPROVAL", "用地批准书", 2, "[]", "{}", "{}", "DISABLED");

        ReviewRuleSnapshot hit = reader.findEnabledByCategoryCode("DOC_LAND_APPROVAL");

        assertThat(hit).isNotNull();
        assertThat(hit.ruleVersion()).isEqualTo(3); // 只取已发布生效版本（草稿 v4 与停用 v2 均未命中）
    }

    @Test
    @DisplayName("同编码仅存未发布/停用 → 查不到（返回 null，交由上层降级通用底线）")
    void onlyUnpublishedOrDisabledReturnsNull() {
        jdbc.update("INSERT INTO agentx_review_rule (category_code, category_name, rule_version, "
                        + "check_points, seal_config, vacant_config, status) VALUES (?,?,?,?,?,?,?)",
                "DOC_NEW", "新类别", 1, "[]", "{}", "{}", "DISABLED"); // 仅草稿未发布

        assertThat(reader.findEnabledByCategoryCode("DOC_NEW")).isNull();
        assertThat(reader.findEnabledByCategoryCode("DOC_MISSING")).isNull();
    }

    @Test
    @DisplayName("对齐生效口径：status=ENABLED 但 active_version 为空（从未发布）→ 不可见")
    void enabledWithoutActiveVersionIsInvisible() {
        jdbc.update("INSERT INTO agentx_review_rule (category_code, category_name, rule_version, "
                        + "check_points, seal_config, vacant_config, status, active_version) VALUES (?,?,?,?,?,?,?,?)",
                "DOC_NEVER_PUBLISHED", "从未发布类别", 1, "[]", "{}", "{}", "ENABLED", null);

        assertThat(reader.findEnabledByCategoryCode("DOC_NEVER_PUBLISHED")).isNull();
    }

    @Test
    @DisplayName("versionMap：与规则管理 ReviewRuleService.versionMap() 同口径（仅 ENABLED+已发布，取 active_version）")
    void versionMapAlignedWithRuleManagement() {
        PrecheckTestDb.insertEnabledRule(jdbc, "DOC_A", "类别A", 2);
        PrecheckTestDb.insertEnabledRule(jdbc, "DOC_B", "类别B", 5);
        jdbc.update("INSERT INTO agentx_review_rule (category_code, category_name, rule_version, "
                        + "check_points, seal_config, vacant_config, status, active_version) VALUES (?,?,?,?,?,?,?,?)",
                "DOC_DISABLED", "停用类别", 1, "[]", "{}", "{}", "DISABLED", 1);

        var map = reader.findEnabledVersionMap();

        assertThat(map).containsOnlyKeys("DOC_A", "DOC_B");
        assertThat(map).containsEntry("DOC_A", 2).containsEntry("DOC_B", 5);
    }

    @Test
    @DisplayName("全局底线配置：读 agentx_review_rule_global 启用子集与默认空缺口径；表缺行/异常回退 null")
    void globalBaselineFromConfigTable() {
        PrecheckTestDb.insertGlobalBaseline(jdbc, java.util.List.of("G1", "G2", "G3"), "FORBID");

        var baseline = reader.findGlobalBaseline();

        assertThat(baseline).isNotNull();
        assertThat(baseline.enabledCodes()).containsExactly("G1", "G2", "G3");
        assertThat(baseline.defaultVacantMode()).isEqualTo("FORBID");
        // 无配置行 → null（由调用方回退内置默认）
        jdbc.update("DELETE FROM agentx_review_rule_global WHERE id = 1");
        assertThat(reader.findGlobalBaseline()).isNull();
    }

    @Test
    @DisplayName("L2 名称兜底：编码为空的自定义规则可按名称命中；同名多行取最大版本")
    void findByNameExact() {
        PrecheckTestDb.insertEnabledRule(jdbc, "", "落户证明", 1);
        PrecheckTestDb.insertEnabledRule(jdbc, "", "落户证明", 2);

        ReviewRuleSnapshot hit = reader.findEnabledByCategoryName("落户证明");

        assertThat(hit).isNotNull();
        assertThat(hit.ruleVersion()).isEqualTo(2);
        assertThat(reader.findEnabledByCategoryName("不存在的类别")).isNull();
    }
}
