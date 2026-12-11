package com.llmetor.dataagent.common.docinspect.model;

/**
 * 视觉核验置信度等级。
 */
public enum ConfidenceLevel {
    HIGH,
    MEDIUM,
    LOW;

    /**
     * 宽松解析 VLM 返回的置信度字符串，异常或未知值一律保守降级为 LOW。
     */
    public static ConfidenceLevel parseSafe(String raw) {
        if (raw == null || raw.isBlank()) {
            return LOW;
        }
        return switch (raw.trim().toUpperCase()) {
            case "HIGH" -> HIGH;
            case "MEDIUM", "MID" -> MEDIUM;
            default -> LOW;
        };
    }
}
