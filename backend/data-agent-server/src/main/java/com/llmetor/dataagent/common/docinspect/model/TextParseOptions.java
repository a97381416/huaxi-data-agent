package com.llmetor.dataagent.common.docinspect.model;

import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.util.List;

/**
 * V1 文本解析与预算裁剪配置项。
 */
@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class TextParseOptions {

    public static final long DEFAULT_MAX_FILE_SIZE_BYTES = 50L * 1024 * 1024;
    public static final int DEFAULT_MAX_PDF_PAGES = 200;
    public static final int DEFAULT_MAX_TOTAL_CHARS = 18_000;
    public static final int DEFAULT_HEAD_PAGES = 3;
    public static final int DEFAULT_TAIL_PAGES = 3;
    public static final int DEFAULT_SCAN_PAGE_CHAR_THRESHOLD = 30;
    public static final double DEFAULT_SCAN_DOC_RATIO_THRESHOLD = 0.5d;

    public static final List<String> DEFAULT_KEY_PAGE_KEYWORDS = List.of(
            "总投资", "批复", "特此批复", "此复", "建设规模", "资金来源",
            "有效期", "甲方", "乙方", "签章", "法定代表人", "盖章",
            "验收", "金额", "工期", "文号", "核准", "备案"
    );

    /** 单文件大小硬上限（默认 50MB） */
    @Builder.Default
    private long maxFileSizeBytes = DEFAULT_MAX_FILE_SIZE_BYTES;

    /** 单 PDF 页数硬上限（默认 200 页） */
    @Builder.Default
    private int maxPdfPages = DEFAULT_MAX_PDF_PAGES;

    /** 合并输出正文总字符预算（超出时启用关键页裁剪） */
    @Builder.Default
    private int maxTotalChars = DEFAULT_MAX_TOTAL_CHARS;

    /** 超长文裁剪强制保留的首页数量（默认前 3 页） */
    @Builder.Default
    private int headPages = DEFAULT_HEAD_PAGES;

    /** 超长文裁剪强制保留的尾页数量（默认末 3 页） */
    @Builder.Default
    private int tailPages = DEFAULT_TAIL_PAGES;

    /** 判定单页为扫描页的有效字符阈值（默认 < 30 字符且含图像） */
    @Builder.Default
    private int scanPageCharThreshold = DEFAULT_SCAN_PAGE_CHAR_THRESHOLD;

    /** 判定整份 PDF 为扫描件的扫描页占比阈值（默认 > 50%） */
    @Builder.Default
    private double scanDocRatioThreshold = DEFAULT_SCAN_DOC_RATIO_THRESHOLD;

    /** 超长文裁剪时的关键页命中词列表 */
    @Builder.Default
    private List<String> keyPageKeywords = DEFAULT_KEY_PAGE_KEYWORDS;

    public static TextParseOptions defaults() {
        return TextParseOptions.builder().build();
    }
}
