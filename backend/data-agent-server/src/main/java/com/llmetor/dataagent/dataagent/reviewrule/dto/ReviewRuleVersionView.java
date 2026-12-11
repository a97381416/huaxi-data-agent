package com.llmetor.dataagent.dataagent.reviewrule.dto;

import lombok.Data;

import java.time.LocalDateTime;

/**
 * 单个已发布规则版本（版本管理抽屉 / 快照查看）。
 */
@Data
public class ReviewRuleVersionView {

    private Integer version;

    private ReviewRuleConfig config;

    private String publishNote;

    private String publishedBy;

    private String publishedByName;

    private LocalDateTime publishedAt;
}
