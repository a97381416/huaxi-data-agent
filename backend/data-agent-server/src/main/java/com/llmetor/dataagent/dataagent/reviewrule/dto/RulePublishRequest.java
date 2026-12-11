package com.llmetor.dataagent.dataagent.reviewrule.dto;

import lombok.Data;

/**
 * 发布规则新版本的请求体。
 */
@Data
public class RulePublishRequest {

    /** 版本发布说明（选填，便于审计与回退识别） */
    private String note;
}
