package com.llmetor.dataagent.dataagent.reviewrule.dto;

import lombok.Data;

import java.time.LocalDateTime;

/**
 * 规则列表行（表格展示用）。展示口径与原型一致：
 * 有生效版本时展示生效版本内容；未发布时展示草稿内容。
 */
@Data
public class ReviewRuleListItem {

    private Long id;

    private String categoryCode;

    private String categoryName;

    private String scopeType;

    private String scopeValue;

    /** ENABLED / DISABLED */
    private String status;

    /** 线上生效版本号；null=尚未发布 */
    private Integer activeVersion;

    /** 是否存在未发布草稿 */
    private Boolean hasDraft;

    /** 已发布版本数 */
    private Integer versionCount;

    /** 历史最大版本号（含已删除的版本号，用于计算下一个版本） */
    private Integer maxVersion;

    /** 当前展示配置的必核要点数 */
    private Integer checkPointCount;

    /** 当前展示配置是否开启 VLM 验章 */
    private Boolean sealEnabled;

    private String sealPagesHint;

    /** 当前展示配置的空缺策略 */
    private String vacantMode;

    /** 首条必核要点（列表副标题） */
    private String firstCheckPoint;

    private String updatedBy;

    private String updatedByName;

    private LocalDateTime createdAt;

    private LocalDateTime updatedAt;
}
