package com.llmetor.dataagent.dataagent.reviewrule.dto;

import lombok.Data;

/**
 * 预审引擎视角的单类别生效规则。
 *
 * <p>matched=false 表示该类别未配置已启用的专属规则，引擎应降级执行通用底线
 * （ruleVersion=0，config=null）。
 */
@Data
public class EffectiveRuleView {

    private String categoryCode;

    private String categoryName;

    /** 0=通用底线兜底；>0=专属规则版本号（联动预审缓存键） */
    private int ruleVersion;

    /** 是否命中已启用的专属规则 */
    private boolean matched;

    /** ENABLED / DISABLED / MISSING */
    private String status;

    private ReviewRuleConfig config;
}
