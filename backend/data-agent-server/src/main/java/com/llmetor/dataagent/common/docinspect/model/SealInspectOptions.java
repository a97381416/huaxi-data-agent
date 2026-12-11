package com.llmetor.dataagent.common.docinspect.model;

import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.util.ArrayList;
import java.util.List;

/**
 * V2 视觉验章与扫描件二合一核验配置项。
 */
@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class SealInspectOptions {

    public static final int DEFAULT_MAX_ELECTRONIC_SEAL_PAGES = 4;
    public static final int DEFAULT_MAX_SCAN_OCR_SEAL_PAGES = 8;
    public static final int DEFAULT_VLM_BATCH_SIZE = 4;
    public static final float DEFAULT_RENDER_DPI = 180f;
    public static final int DEFAULT_MAX_IMAGE_LONG_EDGE_PX = 1600;
    public static final float DEFAULT_JPEG_QUALITY = 0.85f;

    /** 是否启用电子件视觉验章（扫描件默认在二合一流程中同步核验） */
    @Builder.Default
    private boolean enabled = false;

    /** 期望核验的印章主体名称列表（可为空，表示仅核验是否存在有效红章） */
    @Builder.Default
    private List<String> expectedTargets = new ArrayList<>();

    /** 期望印章要求的自然语言补充说明 */
    private String expectedTargetDescription;

    /** 基准选页策略（默认首页 + 末 2 页） */
    @Builder.Default
    private PagesHint pagesHint = PagesHint.FIRST_AND_LAST_2;

    /** 最高优先级必查页码（1-based） */
    @Builder.Default
    private List<Integer> mustCheckPages = new ArrayList<>();

    /** 可选外部提示文本（用于正则提取“第X页/PX”必查页及触发关键词） */
    private String hintTextForPageExtraction;

    /** 电子 PDF 纯验章选页上限（默认 4 页） */
    @Builder.Default
    private int maxElectronicSealPages = DEFAULT_MAX_ELECTRONIC_SEAL_PAGES;

    /** 扫描件 PDF / 图片二合一选页上限（默认 8 页） */
    @Builder.Default
    private int maxScanOcrSealPages = DEFAULT_MAX_SCAN_OCR_SEAL_PAGES;

    /** 单次 VLM 请求最多携带图片数（默认 4 张） */
    @Builder.Default
    private int batchSize = DEFAULT_VLM_BATCH_SIZE;

    /** PDF 渲染 DPI（默认 180） */
    @Builder.Default
    private float renderDpi = DEFAULT_RENDER_DPI;

    /** 渲染后长边等比缩放上限像素（默认 1600px） */
    @Builder.Default
    private int maxImageLongEdgePx = DEFAULT_MAX_IMAGE_LONG_EDGE_PX;

    /** JPEG 压缩质量（默认 0.85） */
    @Builder.Default
    private float jpegQuality = DEFAULT_JPEG_QUALITY;

    /** 是否要求为红色公章（默认 true，受 HSV 物理防幻觉硬约束） */
    @Builder.Default
    private boolean requireRedSeal = true;

    /** 是否同时关注手写签字 */
    @Builder.Default
    private boolean checkHandwrittenSign = false;

    public static SealInspectOptions defaults() {
        return SealInspectOptions.builder().build();
    }
}
