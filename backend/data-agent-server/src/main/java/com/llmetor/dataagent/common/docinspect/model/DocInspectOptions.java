package com.llmetor.dataagent.common.docinspect.model;

import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

/**
 * DocInspector 统一文档核验选项。
 */
@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class DocInspectOptions {

    /** V1 文本解析与预算裁剪配置 */
    @Builder.Default
    private TextParseOptions textOptions = TextParseOptions.defaults();

    /** V2 视觉验章与扫描件 OCR 配置 */
    @Builder.Default
    private SealInspectOptions sealOptions = SealInspectOptions.defaults();

    /** 遇到扫描件 PDF / 图片时，是否启用 VLM 二合一（OCR + 验章） */
    @Builder.Default
    private boolean enableVisionForScan = true;

    /**
     * 可选外部关注文本（如历史意见/检查提示）：
     * 1）若命中验章触发关键词（章/盖章/签字/签章/落款/红头），即使电子件默认未开验章也会自动触发纯验章；
     * 2）正则提取其中的“第X页 / PX”作为最高优先级必查页。
     */
    private String extraTriggerText;

    public static DocInspectOptions defaults() {
        return DocInspectOptions.builder().build();
    }

    public static DocInspectOptions textOnly() {
        return DocInspectOptions.builder()
                .enableVisionForScan(false)
                .sealOptions(SealInspectOptions.builder().enabled(false).build())
                .build();
    }
}
