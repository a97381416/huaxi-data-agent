package com.llmetor.dataagent.common.docinspect.model;

/**
 * 视觉验章融合裁决状态（合规红线输出口径）。
 */
public enum SealStatus {
    /** 验章通过（彩色件 + 物理红像素簇特征 + VLM 高置信度匹配目标） */
    PASSED,
    /** 明确缺章 / 多主体缺一方章（彩色件 + VLM 高置信度判定未满足预期目标） */
    MISSING,
    /** 存疑 / 强制降级预警（黑白件、无红像素反幻觉冲突、中低置信度、VLM 异常或不可用） */
    WARNING,
    /** 未执行视觉验章（如电子件无需验章、文档损坏短路） */
    SKIPPED
}
