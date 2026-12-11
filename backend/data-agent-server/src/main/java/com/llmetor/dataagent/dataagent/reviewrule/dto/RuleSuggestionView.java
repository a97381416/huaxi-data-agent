package com.llmetor.dataagent.dataagent.reviewrule.dto;

import lombok.Data;

import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;

/**
 * 历史高频驳回自动聚类生成的待采纳规则建议。
 */
@Data
public class RuleSuggestionView {

    private Long id;

    private String categoryCode;

    private String categoryName;

    /** 聚类提炼的高频驳回要点摘要 */
    private String patternSummary;

    /** 建议生成的必核要点 */
    private ReviewRuleConfig.CheckPoint suggestedPoint;

    /** 近 30 天命中退回次数 */
    private Integer hitCount;

    /** 支撑该建议的历史退回记录 ID 样例 */
    private List<String> sampleAuditIds = new ArrayList<>();

    /** PENDING / ADOPTED / IGNORED */
    private String status;

    private LocalDateTime createdAt;

    private String handledBy;

    private LocalDateTime handledAt;
}
