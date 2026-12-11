package com.llmetor.dataagent.common.docinspect.model;

import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.util.ArrayList;
import java.util.List;

/**
 * DocInspector 综合文档核验总输出（融合 V1 逐页正文 + V2 扫描件 OCR 文本 + 合规红线验章结果）。
 */
@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class DocInspectResult {

    /** 原始文件名 */
    private String fileName;

    /** 内容 MD5 */
    private String contentMd5;

    /** 文档形态分类 */
    private DocMode docMode;

    /** 文档总页数 */
    private int totalPages;

    /** 原始扫描页数 */
    private int scanPageCount;

    /** 最终逐页文本（扫描件模式下已合并 VLM OCR 产出的关键页文本） */
    @Builder.Default
    private List<PageText> pages = new ArrayList<>();

    /** 预算裁剪后的页面列表 */
    @Builder.Default
    private List<PageText> trimmedPages = new ArrayList<>();

    /** 带 [第X页] 锚点的合并正文 */
    private String mergedTextWithPageAnchors;

    /** 是否触发正文预算裁剪 */
    private boolean trimmed;

    /** 视觉验章融合裁决结果 */
    private SealVerifyResult sealResult;

    /** 整体是否发生降级（解析降级或视觉验章降级） */
    private boolean degraded;

    /** 降级原因摘要 */
    private String degradedReason;

    /** 全流程总耗时（毫秒） */
    private long totalCostMs;
}
