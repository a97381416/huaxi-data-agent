package com.llmetor.dataagent.dataagent.review.rule;

import java.util.List;

/**
 * 通用底线规则 G1~G5（系统内置核心底盘，rule_version = 0）。
 *
 * <p>对齐《规则管理/review-rule-config-prototype.html》通用底线页签：所有「已上传附件」的文件默认执行
 * 这 5 条底线；未配置专属规则的冷门文件靠这 5 条实现 0 配置冷启动。配置了专属规则时同名核查项以
 * 专属规则优先覆盖，但 G1（二次重提闭环）永远保留且不可关闭（合规最高优先级）。</p>
 */
public final class GenericBaselineRules {

    private GenericBaselineRules() {
    }

    /** 通用底线版本号（专属规则版本号恒 > 0） */
    public static final int GENERIC_RULE_VERSION = 0;

    /** 全局默认空缺兜底策略（对齐原型「空缺默认策略」页签推荐默认：V2 有条件放行） */
    public static final String DEFAULT_VACANT_MODE = "CONDITIONAL";

    /**
     * 单条通用底线规则定义。
     *
     * @param code   编号（G1~G5）
     * @param name   规则名称
     * @param desc   大白话核查标准
     * @param level  未通过灯色（RED / YELLOW）
     * @param locked 是否锁定不可关闭
     */
    public record GenericRule(String code, String name, String desc, String level, boolean locked) {
    }

    public static final List<GenericRule> ALL = List.of(
            new GenericRule("G1", "二次重提闭环",
                    "若存在上次退回意见，优先核查附件是否更新（MD5 变化）且已彻底整改上次退回点（最高优先级，永远置顶）",
                    "RED", true),
            new GenericRule("G2", "文实相符",
                    "附件标题与正文主题须与所报「文件类别」一致，严防传错文件或以会议纪要/草稿充数",
                    "RED", false),
            new GenericRule("G3", "关键摘要一致",
                    "附件载明的项目名称、批复文号、总投资金额、落款日期须与台账填报摘要一致",
                    "RED", false),
            new GenericRule("G4", "完整性与清晰度",
                    "文件可读非空白、无明显缺页断档或「征求意见稿/待补」字样，文字清晰可辨",
                    "YELLOW", false),
            new GenericRule("G5", "时效性检查",
                    "若批文明确载明有效期，已过期直接亮红灯退回；距到期不足 30 天亮黄灯提前预警",
                    "YELLOW", false));

    /** G1~G5 编号集合（按序） */
    public static final List<String> ALL_CODES = ALL.stream().map(GenericRule::code).toList();
}
