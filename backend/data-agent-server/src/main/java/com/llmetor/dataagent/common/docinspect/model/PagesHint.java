package com.llmetor.dataagent.common.docinspect.model;

/**
 * 智能选页基准策略提示。
 */
public enum PagesHint {
    /** 首页 + 末 2 页（默认，兼顾红头文号与尾页落款盖章） */
    FIRST_AND_LAST_2,
    /** 末 2 页（常用于落款签章页集中在末尾的文书） */
    LAST_2,
    /** 首页 + 末页 */
    FIRST_AND_LAST_1,
    /** 仅首页 */
    FIRST_1,
    /** 从第 1 页起按序取满预算上限 */
    ALL_WITHIN_LIMIT
}
