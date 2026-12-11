package com.llmetor.dataagent.dataagent.review.rule;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatNoException;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * TC-1.1 / TC-1.2：RuleCodeMatcher 三层匹配（L1 code → L2 name → L3 G1~G5）与历史轻提示装配。
 */
class RuleCodeMatcherTest {

    private ReviewRuleReader ruleReader;
    private PrecheckHistoryReader historyReader;
    private RuleCodeMatcher matcher;

    private static final ReviewRuleSnapshot LAND_RULE_V2 = new ReviewRuleSnapshot(
            11L, "DOC_LAND_APPROVAL", "用地批准书", "GLOBAL", "*", 2,
            "[{\"text\":\"发文单位必须为省/市级自然资源主管部门\",\"level\":\"RED\",\"needPage\":true}]",
            "{\"enabled\":true,\"sealTarget\":\"自然资源部门红色公章\"}",
            "{\"mode\":\"CONDITIONAL\",\"evidenceHint\":\"受理回执\"}");

    @BeforeEach
    void setUp() {
        ruleReader = mock(ReviewRuleReader.class);
        historyReader = mock(PrecheckHistoryReader.class);
        matcher = new RuleCodeMatcher(ruleReader, historyReader);
    }

    @Test
    @DisplayName("TC-1.1 正向：category_code 精确命中已发布规则（L1_CODE，版本号透传，G1~G5 叠加）")
    void tc11_matchByCodeExact() {
        when(ruleReader.findEnabledByCategoryCode("DOC_LAND_APPROVAL")).thenReturn(LAND_RULE_V2);
        when(historyReader.findLastRejectionOpinion("9001")).thenReturn("上次退回：批准文号与面积不符");
        when(historyReader.findRecentCategoryRejectionTips("DOC_LAND_APPROVAL", "2001", 3))
                .thenReturn(List.of("驳回点1：缺红线图", "驳回点2：有效期过期"));

        EntryRulePlan plan = matcher.resolve(101L, "DOC_LAND_APPROVAL", "用地批准书", "9001", "2001");

        assertThat(plan.matchLevel()).isEqualTo(EntryRulePlan.MATCH_L1_CODE);
        assertThat(plan.ruleVersion()).isEqualTo(2);
        assertThat(plan.rule()).isSameAs(LAND_RULE_V2);
        assertThat(plan.genericRuleCodes()).containsExactly("G1", "G2", "G3", "G4", "G5");
        assertThat(plan.vacantMode()).isEqualTo("CONDITIONAL");
        assertThat(plan.lastRejectionOpinion()).isEqualTo("上次退回：批准文号与面积不符");
        assertThat(plan.historyTips()).hasSize(2);
    }

    @Test
    @DisplayName("TC-1.1 正向：华西侧类别中文名微调后仍命中同一规则（匹配只依赖编码，不漂移）")
    void tc11_renamedCategoryStillMatchesByCode() {
        when(ruleReader.findEnabledByCategoryCode("DOC_LAND_APPROVAL")).thenReturn(LAND_RULE_V2);

        EntryRulePlan plan = matcher.resolve(101L, "DOC_LAND_APPROVAL", "建设用地批准书（更名后）", "9001", "2001");

        assertThat(plan.matchLevel()).isEqualTo(EntryRulePlan.MATCH_L1_CODE);
        assertThat(plan.rule()).isSameAs(LAND_RULE_V2);
        // 关键反向：L1 命中后绝不依赖名称兜底查询（防止改名规则误命中）
        verify(ruleReader, never()).findEnabledByCategoryName(anyString());
    }

    @Test
    @DisplayName("TC-1.1 反向：编码未配置专属规则 → 直接降级 L3 通用底线（不查名称）")
    void tc11_codeWithoutRuleFallsToGeneric() {
        when(ruleReader.findEnabledByCategoryCode("DOC_UNKNOWN")).thenReturn(null);

        EntryRulePlan plan = matcher.resolve(102L, "DOC_UNKNOWN", "未知类别", "9001", "2001");

        assertThat(plan.matchLevel()).isEqualTo(EntryRulePlan.MATCH_L3_GENERIC);
        assertThat(plan.ruleVersion()).isZero();
        assertThat(plan.rule()).isNull();
        assertThat(plan.vacantMode()).isEqualTo(GenericBaselineRules.DEFAULT_VACANT_MODE);
        verify(ruleReader, never()).findEnabledByCategoryName(anyString());
    }

    @Test
    @DisplayName("TC-1.2 正向：source=1 自定义条目（category_code 空）先走名称兜底（L2_NAME）")
    void tc12_customEntryFallsBackToName() {
        ReviewRuleSnapshot custom = new ReviewRuleSnapshot(21L, "", "落户证明", "GLOBAL", "*", 1,
                "[]", "{}", "{\"mode\":\"ALLOW\"}");
        when(ruleReader.findEnabledByCategoryName("落户证明")).thenReturn(custom);

        EntryRulePlan plan = matcher.resolve(103L, "  ", "落户证明", "9001", "2001");

        assertThat(plan.matchLevel()).isEqualTo(EntryRulePlan.MATCH_L2_NAME);
        assertThat(plan.ruleVersion()).isEqualTo(1);
        assertThat(plan.rule()).isSameAs(custom);
        assertThat(plan.vacantMode()).isEqualTo("ALLOW");
        verify(ruleReader, never()).findEnabledByCategoryCode(anyString());
    }

    @Test
    @DisplayName("TC-1.2 降级：名称兜底未命中 → rule_version=0 通用底线 G1~G5，无 NPE")
    void tc12_nameMissDegradesToGenericWithoutNpe() {
        when(ruleReader.findEnabledByCategoryName("自造类别")).thenReturn(null);

        EntryRulePlan plan = matcher.resolve(104L, "", "自造类别", null, "2001");

        assertThat(plan.matchLevel()).isEqualTo(EntryRulePlan.MATCH_L3_GENERIC);
        assertThat(plan.ruleVersion()).isZero();
        assertThat(plan.genericRuleCodes()).containsExactly("G1", "G2", "G3", "G4", "G5");
        assertThat(plan.lastRejectionOpinion()).isNull(); // instanceId=null 时历史查询安全短路
        assertThat(plan.historyTips()).isEmpty();        // 空编码不查同类提示
    }

    @Test
    @DisplayName("TC-1.2 防御：编码/名称/实例 ID 全空的极端入参不抛 NPE，稳定走通用底线")
    void tc12_allBlankInputSafe() {
        assertThatNoException().isThrownBy(() -> {
            EntryRulePlan plan = matcher.resolve(null, null, null, null, null);
            assertThat(plan.matchLevel()).isEqualTo(EntryRulePlan.MATCH_L3_GENERIC);
            assertThat(plan.ruleVersion()).isZero();
            assertThat(plan.entryId()).isNull();
        });
    }

    @Test
    @DisplayName("历史上下文查询异常时降级为空，绝不阻断装配")
    void historyFailureDegradesGracefully() {
        when(ruleReader.findEnabledByCategoryCode("DOC_LAND_APPROVAL")).thenReturn(LAND_RULE_V2);
        when(historyReader.findLastRejectionOpinion("9001")).thenThrow(new RuntimeException("华西库抖动"));
        when(historyReader.findRecentCategoryRejectionTips("DOC_LAND_APPROVAL", "2001", 3))
                .thenThrow(new RuntimeException("华西库抖动"));

        EntryRulePlan plan = matcher.resolve(105L, "DOC_LAND_APPROVAL", "用地批准书", "9001", "2001");

        assertThat(plan.matchLevel()).isEqualTo(EntryRulePlan.MATCH_L1_CODE);
        assertThat(plan.lastRejectionOpinion()).isNull();
        assertThat(plan.historyTips()).isEmpty();
    }

    @Test
    @DisplayName("resolveRuleVersion / matchKey：轮询器指纹组合依赖的轻量解析")
    void resolveRuleVersionAndMatchKey() {
        when(ruleReader.findEnabledByCategoryCode("DOC_LAND_APPROVAL")).thenReturn(LAND_RULE_V2);
        assertThat(matcher.resolveRuleVersion("DOC_LAND_APPROVAL", "用地批准书")).isEqualTo(2);
        assertThat(matcher.resolveRuleVersion("", "落户证明")).isZero();
        assertThat(RuleCodeMatcher.matchKey("", "用地批准书")).isEqualTo("name:用地批准书");
        assertThat(RuleCodeMatcher.matchKey("DOC_LAND_APPROVAL", "用地批准书")).isEqualTo("DOC_LAND_APPROVAL");
    }

    @Test
    @DisplayName("对齐规则管理：全局底线配置生效（启用的 G 子集 + 管理员默认空缺口径），G1 强制保留")
    void globalBaselineConfigHonored() {
        when(ruleReader.findGlobalBaseline())
                .thenReturn(new GlobalBaselineConfig(List.of("G2", "G3"), "FORBID")); // 管理员关闭了 G4/G5，甚至未配 G1

        EntryRulePlan plan = matcher.resolve(201L, "", "自造类别", null, "2001");

        assertThat(plan.genericRuleCodes()).containsExactly("G1", "G2", "G3"); // G1 locked 强制保留
        assertThat(plan.vacantMode()).isEqualTo("FORBID");                     // 未配专属 → 管理员默认口径
    }

    @Test
    @DisplayName("专属规则的 vacant mode 优先于全局默认口径")
    void ruleVacantModeOverridesGlobalDefault() {
        when(ruleReader.findEnabledByCategoryCode("DOC_LAND_APPROVAL")).thenReturn(LAND_RULE_V2); // mode=CONDITIONAL
        when(ruleReader.findGlobalBaseline())
                .thenReturn(new GlobalBaselineConfig(GenericBaselineRules.ALL_CODES, "FORBID"));

        EntryRulePlan plan = matcher.resolve(202L, "DOC_LAND_APPROVAL", "用地批准书", "9001", "2001");

        assertThat(plan.vacantMode()).isEqualTo("CONDITIONAL"); // 专属优先
        assertThat(plan.genericRuleCodes()).containsExactly("G1", "G2", "G3", "G4", "G5");
    }

    @Test
    @DisplayName("全局底线读取异常/返回 null → 回退内置默认（G1~G5 全量 + CONDITIONAL），不抛异常")
    void baselineFallbackToBuiltins() {
        when(ruleReader.findGlobalBaseline()).thenThrow(new RuntimeException("全局配置表尚未初始化"));

        EntryRulePlan plan = matcher.resolve(203L, "", "自造类别", null, "2001");

        assertThat(plan.genericRuleCodes()).containsExactly("G1", "G2", "G3", "G4", "G5");
        assertThat(plan.vacantMode()).isEqualTo(GenericBaselineRules.DEFAULT_VACANT_MODE);
    }

    @Test
    @DisplayName("enabledVersionMap：轮询器整轮一次查询的版本映射（对齐规则管理 versionMap 口径）")
    void enabledVersionMapDelegated() {
        when(ruleReader.findEnabledVersionMap()).thenReturn(java.util.Map.of("DOC_A", 3));
        assertThat(matcher.enabledVersionMap()).containsEntry("DOC_A", 3);
        when(ruleReader.findEnabledVersionMap()).thenThrow(new RuntimeException("规则库抖动"));
        assertThat(matcher.enabledVersionMap()).isEmpty(); // 失败降级为全 0
    }
}
