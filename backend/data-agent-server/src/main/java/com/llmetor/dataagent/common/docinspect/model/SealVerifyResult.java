package com.llmetor.dataagent.common.docinspect.model;

import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.util.ArrayList;
import java.util.List;

/**
 * 视觉验章（HSV 物理初筛 × VLM 识别）融合裁决结果。
 */
@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class SealVerifyResult {

    /** 融合裁决后的最终验章状态 */
    @Builder.Default
    private SealStatus status = SealStatus.SKIPPED;

    /** 是否检测到印章 */
    private boolean hasSeal;

    /** 是否为有效红色公章（经 HSV 物理反幻觉校验） */
    private boolean isRedSeal;

    /** 识别到的印章明细列表 */
    @Builder.Default
    private List<SealItem> seals = new ArrayList<>();

    /** 是否存在手写签字 */
    private boolean hasHandwrittenSign;

    /** 识别到的落款日期（YYYY-MM-DD 或原文） */
    private String signDate;

    /** 是否满足预期印章主体要求 */
    private boolean matchesExpectedTarget;

    /** 缺失的目标印章主体列表 */
    @Builder.Default
    private List<String> missingTargets = new ArrayList<>();

    /** 裁决后的最终置信度（经合规红线覆写） */
    @Builder.Default
    private ConfidenceLevel confidence = ConfidenceLevel.LOW;

    /** 主核验印章页码（供上层跳页预览定位） */
    private Integer sealPageNo;

    /** 本次实际送检的 1-based 页码列表 */
    @Builder.Default
    private List<Integer> checkedPages = new ArrayList<>();

    /** 各送检页的 HSV 物理初筛指标 */
    @Builder.Default
    private List<HsvPageMetrics> hsvMetrics = new ArrayList<>();

    /** 视觉核验依据说明 */
    private String evidence;

    /** 面向人工复核或展示的结论/预警提示话术 */
    private String warningMessage;

    /** 是否触发了合规红线或故障降级 */
    private boolean degraded;

    /** 降级原因码（GRAYSCALE_SCAN / NO_RED_PIXEL_CONFLICT / LOW_CONFIDENCE / VLM_UNAVAILABLE / VLM_ERROR 等） */
    private String degradedReason;

    /** 本次验章实际发生的 VLM 调用次数 */
    private int vlmCallCount;

    /** 视觉核验总耗时（毫秒） */
    private long costMs;

    public static SealVerifyResult skipped(String reason) {
        return SealVerifyResult.builder()
                .status(SealStatus.SKIPPED)
                .confidence(ConfidenceLevel.HIGH)
                .evidence(reason)
                .build();
    }
}
