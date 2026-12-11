package com.llmetor.dataagent.dataagent.review.rule;

import java.util.List;

/**
 * 单条文件明细的《本条目执行清单》（阶段 1 RuleCodeMatcher 的装配产物）。
 *
 * <p>阶段 1 仅装配并落结构化日志；阶段 2 起由解析/裁决链路按清单逐项执行。</p>
 *
 * @param entryId          华西 doc_file_entry.id
 * @param categoryCode     文件类别编码（自定义条目为空串）
 * @param categoryName     文件类别名称
 * @param ruleVersion      生效规则版本号：0=通用底线 G1~G5，&gt;0=专属规则快照版本
 * @param matchLevel       匹配层级：L1_CODE / L2_NAME / L3_GENERIC
 * @param rule             命中的专属规则快照；走通用底线时为 null
 * @param genericRuleCodes 叠加生效的通用底线编号（G1~G5 子集，同名核查项以专属规则优先）
 * @param vacantMode       生效空缺策略：专属 vacant_config.mode，未配置时回退全局默认
 * @param lastRejectionOpinion 上次退回意见原文（G1 重提闭环依据；无驳回为 null）
 * @param historyTips      同类近 N 条历史驳回意见（第三层 💡 轻提示）
 */
public record EntryRulePlan(
        Long entryId,
        String categoryCode,
        String categoryName,
        int ruleVersion,
        String matchLevel,
        ReviewRuleSnapshot rule,
        List<String> genericRuleCodes,
        String vacantMode,
        String lastRejectionOpinion,
        List<String> historyTips) {

    public static final String MATCH_L1_CODE = "L1_CODE";
    public static final String MATCH_L2_NAME = "L2_NAME";
    public static final String MATCH_L3_GENERIC = "L3_GENERIC";
}
