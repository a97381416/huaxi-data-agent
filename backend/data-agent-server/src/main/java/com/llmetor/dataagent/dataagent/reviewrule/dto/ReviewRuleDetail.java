package com.llmetor.dataagent.dataagent.reviewrule.dto;

import lombok.Data;

import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;

/**
 * 规则详情（编辑抽屉 + 版本管理抽屉数据源）。
 */
@Data
public class ReviewRuleDetail {

    private Long id;

    private String categoryCode;

    private String categoryName;

    private String scopeType;

    private String scopeValue;

    private String status;

    private Integer activeVersion;

    /** 历史最高已分配版本号（单调递增，删除历史版本不回退） */
    private Integer latestVersion;

    private Boolean hasDraft;

    /** 未发布草稿（编辑抽屉优先加载；null 表示无草稿） */
    private ReviewRuleConfig draftConfig;

    /** 当前生效版本配置（无草稿时作为编辑初值） */
    private ReviewRuleConfig activeConfig;

    /** 已发布版本（按版本号倒序） */
    private List<ReviewRuleVersionView> versions = new ArrayList<>();

    private String createdBy;

    private String updatedBy;

    private String updatedByName;

    private LocalDateTime createdAt;

    private LocalDateTime updatedAt;
}
