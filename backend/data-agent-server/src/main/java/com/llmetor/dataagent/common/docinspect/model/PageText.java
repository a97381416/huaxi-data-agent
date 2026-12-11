package com.llmetor.dataagent.common.docinspect.model;

import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

/**
 * 单页文档文本与扫描属性。
 */
@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class PageText {

    /** 1-based 页码 */
    private int pageNo;

    /** 本页提取的正文文本 */
    private String text;

    /** 是否判定为扫描页（电子正文有效字符稀少且含嵌入图像） */
    private boolean scanPage;

    /** 本页有效非空白字符数 */
    private int charCount;

    /** 本页文本是否由视觉模型 OCR 补充生成 */
    private boolean fromVisionOcr;

    /**
     * 按统一锚点格式输出本页正文：[第X页]\n...
     */
    public String formattedWithAnchor() {
        String safeText = text == null ? "" : text.trim();
        return "[第" + pageNo + "页]\n" + safeText;
    }
}
