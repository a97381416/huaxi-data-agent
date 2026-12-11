package com.llmetor.dataagent.dataagent.reviewrule.dto;

import lombok.Data;

/**
 * 一键采纳规则建议：将建议要点追加进目标规则的未发布草稿。
 *
 * <p>target 优先级：ruleId &gt; categoryCode（未命中已有规则时按 categoryCode 新建规则草稿）。
 * text/level/needPage 可在采纳前由管理员微调；为空则使用建议原值。
 */
@Data
public class AdoptSuggestionRequest {

    private Long ruleId;

    private String categoryCode;

    private String categoryName;

    private String text;

    private String level;

    private Boolean needPage;
}
