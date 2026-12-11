package com.llmetor.dataagent.common.docinspect.model;

import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

/**
 * 识别到的单个印章明细。
 */
@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class SealItem {

    /** 印章上的单位名称 */
    private String unitName;

    /** 所在 1-based 页码 */
    private int pageNo;

    /** 印章颜色（RED / BLUE / BLACK / UNKNOWN） */
    private String color;

    /** 印章清晰度（HIGH / MEDIUM / LOW） */
    private String clarity;

    /** 印章位置（BOTTOM_RIGHT / BOTTOM_LEFT / CENTER / TOP 等） */
    private String position;
}
