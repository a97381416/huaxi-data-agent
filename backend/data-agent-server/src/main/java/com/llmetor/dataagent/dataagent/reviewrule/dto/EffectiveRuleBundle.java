package com.llmetor.dataagent.dataagent.reviewrule.dto;

import lombok.Data;

import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;

/**
 * 预审引擎一次拉取的三层规则包（通用底线 + 默认空缺口径 + 各类别专属规则）。
 */
@Data
public class EffectiveRuleBundle {

    private List<GenericRule> genericRules = new ArrayList<>();

    private String defaultVacantMode;

    private List<EffectiveRuleView> rules = new ArrayList<>();

    private LocalDateTime generatedAt = LocalDateTime.now();
}
