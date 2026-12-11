package com.llmetor.dataagent.dataagent.reviewrule.dto;

import lombok.Data;

/**
 * 新建 / 编辑文件类别规则的请求体（编辑时 categoryCode 忽略，不可修改）。
 */
@Data
public class ReviewRuleUpsertRequest {

    /** 文件类别编码，对齐华西 doc_file_category.code（主匹配键） */
    private String categoryCode;

    /** 文件类别展示名称 */
    private String categoryName;

    /** 规则内容 */
    private ReviewRuleConfig config;

    /** 作用域，P1 固定 GLOBAL */
    private String scopeType;

    /** 作用域值，P1 固定 * */
    private String scopeValue;
}
