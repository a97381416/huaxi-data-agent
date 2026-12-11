package com.llmetor.dataagent.dataagent.reviewrule.dto;

import lombok.Data;

/**
 * 第一层通用底线规则（G1~G5，所有文件默认生效）。
 *
 * <p>G1「二次重提闭环」为合规最高优先级：locked=true 且系统强制启用，后台不可关闭。
 */
@Data
public class GenericRule {

    /** 规则编号：G1~G5 */
    private String code;

    /** 规则名称，如「文实相符」 */
    private String name;

    /** 大白话核查标准 */
    private String desc;

    /** 执行通道（展示用，如：Tika/OCR + LLM） */
    private String channel;

    /** 未通过灯色：RED / YELLOW */
    private String level;

    /** 是否锁定（仅 G1 为 true，前端禁用开关） */
    private Boolean locked = Boolean.FALSE;

    /** 是否启用（G1 恒为 true） */
    private Boolean enabled = Boolean.TRUE;
}
