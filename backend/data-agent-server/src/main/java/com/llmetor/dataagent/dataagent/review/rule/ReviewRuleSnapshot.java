package com.llmetor.dataagent.dataagent.review.rule;

/**
 * 已发布规则快照（agentx_review_rule 单行只读视图）。
 *
 * <p>仅承载匹配与装配「执行清单」所需字段；规则内容三段 JSONB 原文透传给阶段 2 的解析裁决链路，
 * 本阶段不做结构化展开。快照只能来自 status = ENABLED 的已发布行（草稿/停用一律不可见）。</p>
 *
 * @param id              规则行 ID
 * @param categoryCode    文件类别编码（与华西 doc_file_category.code 对齐）
 * @param categoryName    文件类别名称
 * @param scopeType       作用域类型（P1 固定 GLOBAL）
 * @param scopeValue      作用域值（P1 固定 *）
 * @param ruleVersion     已发布规则版本号（每次发布自增）
 * @param checkPointsJson 必核要点数组 JSON：[{"text":"...","level":"RED|YELLOW","needPage":true}]
 * @param sealConfigJson  验章配置 JSON
 * @param vacantConfigJson 空缺策略 JSON
 */
public record ReviewRuleSnapshot(
        Long id,
        String categoryCode,
        String categoryName,
        String scopeType,
        String scopeValue,
        int ruleVersion,
        String checkPointsJson,
        String sealConfigJson,
        String vacantConfigJson) {
}
