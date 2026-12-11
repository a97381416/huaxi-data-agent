package com.llmetor.dataagent.dataagent.review.rule;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * 规则编码匹配器（三层叠加装配《本条目执行清单》）。
 *
 * <p>匹配层级（对齐《01-阶段1》场景 1.1 时序图）：</p>
 * <ul>
 *   <li><b>L1_CODE</b>：category_code 非空 → 按 agentx_review_rule.category_code 精确查已发布规则；
 *       未配置专属规则时直接降级通用底线（不做名称兜底，防止改名规则误命中）；</li>
 *   <li><b>L2_NAME</b>：category_code 为空（source=1 用户自定义或历史老数据）→ 按名称精确兜底；</li>
 *   <li><b>L3_GENERIC</b>：未命中 → 通用底线 G1~G5 + 全局默认空缺策略（rule_version = 0）。</li>
 * </ul>
 *
 * <p>专属规则与通用底线三层叠加：专属规则命中时仍叠加 G1~G5，同名核查项以专属规则优先；
 * G1（二次重提闭环）永远保留。历史上下文（上次退回意见 + 同类近 3 条历史驳回）来自
 * {@link PrecheckHistoryReader}，查询失败只降级不阻断。</p>
 */
@Slf4j
@Component
public class RuleCodeMatcher {

    private static final ObjectMapper JSON = new ObjectMapper();

    private static final int HISTORY_TIP_LIMIT = 3;

    private final ReviewRuleReader ruleReader;
    private final PrecheckHistoryReader historyReader;

    public RuleCodeMatcher(ReviewRuleReader ruleReader, PrecheckHistoryReader historyReader) {
        this.ruleReader = ruleReader;
        this.historyReader = historyReader;
    }

    /**
     * 装配单条明细的执行清单（永不抛异常、永不返回 null；最差结果为 L3 通用底线空历史）。
     */
    public EntryRulePlan resolve(Long entryId, String categoryCode, String categoryName,
                                 String instanceId, String excludeLedgerId) {
        String code = normalize(categoryCode);
        String name = normalize(categoryName);

        ReviewRuleSnapshot rule = null;
        String matchLevel;
        if (!code.isEmpty()) {
            rule = ruleReader.findEnabledByCategoryCode(code);
            matchLevel = rule != null ? EntryRulePlan.MATCH_L1_CODE : EntryRulePlan.MATCH_L3_GENERIC;
        } else if (!name.isEmpty()) {
            rule = ruleReader.findEnabledByCategoryName(name);
            matchLevel = rule != null ? EntryRulePlan.MATCH_L2_NAME : EntryRulePlan.MATCH_L3_GENERIC;
        } else {
            matchLevel = EntryRulePlan.MATCH_L3_GENERIC;
        }

        int ruleVersion = rule != null ? rule.ruleVersion() : GenericBaselineRules.GENERIC_RULE_VERSION;

        // 历史上下文：G1 上次退回意见 + 同类近 3 条历史驳回轻提示（查询失败降级为空，不阻断）
        String lastRejection = safeLastRejection(instanceId);
        List<String> tips = safeHistoryTips(code, excludeLedgerId);

        GlobalBaselineConfig baseline = safeGlobalBaseline();
        return new EntryRulePlan(entryId, code, name, ruleVersion, matchLevel, rule,
                effectiveGenericCodes(baseline), effectiveVacantMode(rule, baseline),
                lastRejection, tips);
    }

    /**
     * 只解析生效规则版本号（单条轻量路径，不查历史上下文）。
     * 批量场景请优先用 {@link #enabledVersionMap()}（与规则管理 versionMap() 同口径，一次查询）。
     */
    public int resolveRuleVersion(String categoryCode, String categoryName) {
        ReviewRuleSnapshot rule = findRule(normalize(categoryCode), normalize(categoryName));
        return rule != null ? rule.ruleVersion() : GenericBaselineRules.GENERIC_RULE_VERSION;
    }

    /**
     * category_code → 生效版本号映射（轮询器计算 rule_bundle_hash 用，单次查询）。
     * 与规则管理 ReviewRuleService.versionMap() 同口径；查询失败返回空 Map（全部按 0 处理）。
     * 注意：Map 按编码索引，无编码的自定义条目仍需 {@link #resolveRuleVersion} 走 L2 名称解析。
     */
    public Map<String, Integer> enabledVersionMap() {
        try {
            Map<String, Integer> map = ruleReader.findEnabledVersionMap();
            return map == null ? Map.of() : map;
        } catch (Exception e) {
            log.warn("[precheck] 读取规则版本映射失败（全部按通用底线 0 处理）：{}", e.getMessage());
            return Map.of();
        }
    }

    /**
     * 全局底线配置（管理员编辑的启用 G1~G5 与默认空缺口径）。
     * G1 二次重提闭环 locked=true 强制保留；读取失败回退内置默认（全部启用 + CONDITIONAL）。
     */
    public GlobalBaselineConfig globalBaseline() {
        return safeGlobalBaseline();
    }

    private GlobalBaselineConfig safeGlobalBaseline() {
        try {
            return ruleReader.findGlobalBaseline();
        } catch (Exception e) {
            log.warn("[precheck] 读取全局底线配置失败（回退内置默认）：{}", e.getMessage());
            return null;
        }
    }

    /** 生效通用底线编号：配置行启用的子集 + G1 强制保留；无配置时回退内置全量 */
    private List<String> effectiveGenericCodes(GlobalBaselineConfig baseline) {
        if (baseline == null || baseline.enabledCodes() == null || baseline.enabledCodes().isEmpty()) {
            return GenericBaselineRules.ALL_CODES;
        }
        List<String> codes = new ArrayList<>();
        for (GenericBaselineRules.GenericRule builtin : GenericBaselineRules.ALL) {
            if ("G1".equals(builtin.code()) || baseline.enabledCodes().contains(builtin.code())) {
                codes.add(builtin.code());
            }
        }
        return codes;
    }

    /** 空缺策略：专属规则配置优先，未配置回退全局默认（管理员可改），兜底内置 CONDITIONAL */
    private String effectiveVacantMode(ReviewRuleSnapshot rule, GlobalBaselineConfig baseline) {
        if (rule != null) {
            try {
                JsonNode node = JSON.readTree(rule.vacantConfigJson());
                if (node.hasNonNull("mode")) {
                    return node.get("mode").asText();
                }
            } catch (Exception e) {
                log.warn("[precheck] 解析 vacant_config.mode 失败，回退全局默认 ruleId={}", rule.id(), e);
            }
        }
        if (baseline != null && baseline.defaultVacantMode() != null && !baseline.defaultVacantMode().isBlank()) {
            return baseline.defaultVacantMode();
        }
        return GenericBaselineRules.DEFAULT_VACANT_MODE;
    }

    /**
     * 条目的规则匹配键：编码优先；无编码的自定义条目回退名称键（前缀 name: 防碰撞）。
     */
    public static String matchKey(String categoryCode, String categoryName) {
        String code = normalize(categoryCode);
        return !code.isEmpty() ? code : "name:" + normalize(categoryName);
    }

    private ReviewRuleSnapshot findRule(String code, String name) {
        if (!code.isEmpty()) {
            return ruleReader.findEnabledByCategoryCode(code);
        }
        if (!name.isEmpty()) {
            return ruleReader.findEnabledByCategoryName(name);
        }
        return null;
    }

    private String safeLastRejection(String instanceId) {
        if (instanceId == null || instanceId.isEmpty()) {
            return null;
        }
        try {
            return historyReader.findLastRejectionOpinion(instanceId);
        } catch (Exception e) {
            log.warn("[precheck] 查询上次退回意见失败（降级为空） instanceId={}", instanceId, e);
            return null;
        }
    }

    private List<String> safeHistoryTips(String categoryCode, String excludeLedgerId) {
        List<String> tips = new ArrayList<>();
        if (categoryCode.isEmpty()) {
            return tips;
        }
        try {
            tips.addAll(historyReader.findRecentCategoryRejectionTips(categoryCode, excludeLedgerId, HISTORY_TIP_LIMIT));
        } catch (Exception e) {
            log.warn("[precheck] 查询同类历史驳回轻提示失败（降级为空） categoryCode={}", categoryCode, e);
        }
        return tips;
    }

    private static String normalize(String value) {
        return value == null ? "" : value.trim();
    }
}
