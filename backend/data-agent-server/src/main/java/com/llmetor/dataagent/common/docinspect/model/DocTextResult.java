package com.llmetor.dataagent.common.docinspect.model;

import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.util.ArrayList;
import java.util.List;

/**
 * V1 纯文本提取与扫描件识别结果。
 */
@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class DocTextResult {

    /** 文档形态分类 */
    private DocMode docMode;

    /** 文档总页数（Office / 单图记为 1） */
    private int totalPages;

    /** 判定为扫描页的页数 */
    private int scanPageCount;

    /** 扫描页占比（[0.0, 1.0]） */
    private double scanRatio;

    /** 全量逐页提取结果 */
    @Builder.Default
    private List<PageText> pages = new ArrayList<>();

    /** 经超长文预算裁剪后保留的页面列表 */
    @Builder.Default
    private List<PageText> trimmedPages = new ArrayList<>();

    /** 带 [第X页] 锚点的合并正文（可直接喂给下游模型） */
    private String mergedTextWithPageAnchors;

    /** 是否触发了超长文预算裁剪 */
    private boolean trimmed;

    /** 是否发生解析异常/加密/超限等降级 */
    private boolean degraded;

    /** 降级原因描述 */
    private String degradedReason;

    /** 文本解析耗时（毫秒） */
    private long costMs;

    public boolean isScanDocument() {
        return docMode == DocMode.SCAN || docMode == DocMode.IMAGE;
    }
}
