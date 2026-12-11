package com.llmetor.dataagent.dataagent.review.rule;

import java.util.List;

/**
 * 全局底线配置（agentx_review_rule_global 单行，规则管理后台可编辑）。
 *
 * <p>对齐规则管理模块 ReviewRuleService.getGenericConfig() 的语义：管理员可关闭 G2~G5
 * 并调整默认空缺口径；G1 二次重提闭环 locked=true 系统强制启用。</p>
 *
 * @param enabledCodes     当前启用的通用底线编号（G1~G5 子集）
 * @param defaultVacantMode 未配置专属空缺策略时的全局默认口径（FORBID / CONDITIONAL / ALLOW）
 */
public record GlobalBaselineConfig(List<String> enabledCodes, String defaultVacantMode) {
}
