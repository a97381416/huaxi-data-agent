package com.llmetor.dataagent.dataagent.reviewrule.dto;

import lombok.Data;

import java.util.ArrayList;
import java.util.List;

/**
 * 人工 / 离线聚类任务写入待采纳规则建议的请求体。
 */
@Data
public class CreateSuggestionRequest {

    private String categoryCode;

    private String categoryName;

    private String patternSummary;

    private ReviewRuleConfig.CheckPoint suggestedPoint;

    private Integer hitCount;

    private List<String> sampleAuditIds = new ArrayList<>();
}
