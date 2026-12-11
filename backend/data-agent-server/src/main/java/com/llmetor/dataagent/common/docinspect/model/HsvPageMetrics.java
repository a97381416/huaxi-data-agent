package com.llmetor.dataagent.common.docinspect.model;

import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

/**
 * 单页 10ms 纯 Java HSV 物理初筛指标。
 */
@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class HsvPageMetrics {

    /** 1-based 页码 */
    private int pageNo;

    /** 是否判定为黑白/灰度件（高饱和度像素占比 < 0.08%） */
    private boolean grayscale;

    /** 16×16 网格中的最高局部印章红密度（[0.0, 1.0]），区分真实红章与细线/噪点 */
    private double redClusterScore;

    /** 全页落入印章红区间的像素总占比（[0.0, 1.0]） */
    private double redPixelRatio;

    /** 全页高饱和度像素（S > 0.25 && V > 0.15）占比（[0.0, 1.0]） */
    private double highSatRatio;

    /** 物理特征综合判断：该页是否存在有效红色印章像素簇特征 */
    private boolean hasRedSealFeature;

    /** 降采样后的有效分析尺寸 */
    private int sampleWidth;
    private int sampleHeight;

    /** 本页 HSV 计算耗时（毫秒） */
    private long costMs;
}
