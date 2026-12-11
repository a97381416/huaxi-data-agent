package com.llmetor.dataagent.dataagent.reviewrule.dto;

import lombok.Data;

import java.util.ArrayList;
import java.util.List;

/**
 * 单个文件类别的专属预审规则配置（对应 agentx_review_rule_version.config_json）。
 *
 * <p>结构对齐《规则管理》拆分方案与 review-rule-config-prototype.html：
 * 必核要点数组 + 多模态验章配置 + 空缺容忍策略。所有字段在服务层做兜底与合法性校验，
 * 前端提交空对象也不会落出不可执行的规则。
 */
@Data
public class ReviewRuleConfig {

    /** 必核内容要点（管理员用大白话描述，AI 按条核对） */
    private List<CheckPoint> checkPoints = new ArrayList<>();

    /** 多模态视觉验章配置 */
    private SealConfig seal = new SealConfig();

    /** 空缺场景容忍策略 */
    private VacantConfig vacant = new VacantConfig();

    @Data
    public static class CheckPoint {
        /** 核查要点（写给 AI 看的大白话） */
        private String text;
        /** 未通过级别：RED=红灯建议退回 / YELLOW=黄灯提醒人工复核 */
        private String level = "RED";
        /** 是否要求 AI 在依据中报出页码 */
        private Boolean needPage = Boolean.TRUE;
    }

    @Data
    public static class SealConfig {
        /** 是否开启 VLM 视觉验章（按需开启，控制模型成本） */
        private Boolean enabled = Boolean.FALSE;
        /** 抽页策略：FIRST_AND_LAST_2 / LAST_2 / FIRST_AND_LAST_1 / CUSTOM */
        private String pagesHint = "FIRST_AND_LAST_2";
        /** 验章目标描述（写给 VLM 看，如：自然资源部门红色圆形公章） */
        private String sealTarget = "";
        /** 未检出目标印章时的级别：RED / YELLOW */
        private String missingLevel = "RED";
    }

    @Data
    public static class VacantConfig {
        /** 空缺策略：FORBID=严禁空缺 / CONDITIONAL=有条件放行 / ALLOW=允许暂缺 */
        private String mode = "FORBID";
        /** 有条件放行时要求附带的佐证材料说明 */
        private String evidenceHint = "";
        /** 命中放行时的预填参考意见模板 */
        private String template = "";
    }
}
