package com.llmetor.dataagent.dataagent.reviewrule.dto;

import lombok.Data;

import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;

/**
 * 全局通用底线规则与空缺默认兜底策略（agentx_review_rule_global 单行配置）。
 */
@Data
public class GenericRuleConfig {

    /** 5 项通用底线规则 */
    private List<GenericRule> genericRules = new ArrayList<>();

    /** 未配置专属空缺策略的文件，空缺时默认口径：FORBID / CONDITIONAL / ALLOW */
    private String defaultVacantMode = "CONDITIONAL";

    private String updatedBy;

    private LocalDateTime updatedAt;
}
