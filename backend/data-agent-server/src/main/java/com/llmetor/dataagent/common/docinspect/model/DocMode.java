package com.llmetor.dataagent.common.docinspect.model;

/**
 * 文档物理形态分类。
 */
public enum DocMode {
    /** 电子版 PDF（可提取文本，扫描页占比 ≤ 阈值） */
    ELECTRONIC,
    /** 扫描件 PDF（扫描页占比 > 阈值） */
    SCAN,
    /** Office / 纯文本 / HTML 等非 PDF 文档（Tika 解析） */
    OFFICE,
    /** 单张图片文件（jpg/png/bmp/webp/gif/tiff） */
    IMAGE,
    /** 加密、损坏、空文件或超限导致无法正常解析 */
    CORRUPTED
}
