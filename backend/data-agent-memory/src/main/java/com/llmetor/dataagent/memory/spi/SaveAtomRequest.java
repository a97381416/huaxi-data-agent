package com.llmetor.dataagent.memory.spi;

/**
 * 用户显式主动存档请求（memory_save 工具 / 管理页手动新增共用）。
 *
 * <p>compact 构造器内做防御性规范化：截断、默认值与权重夹取，调用方无需重复校验格式。
 */
public record SaveAtomRequest(
        String content,
        String atomType,
        String sceneName,
        String background,
        int priority,
        boolean runConflictCheck,
        String source,
        String sourceConvId,
        String sourceSessionId
) {

    private static final int CONTENT_MAX = 500;
    private static final int SCENE_MAX = 80;
    private static final int BACKGROUND_MAX = 300;

    public SaveAtomRequest {
        content = truncate(content == null ? "" : content.trim(), CONTENT_MAX);
        atomType = normalizeAtomType(atomType);
        sceneName = sceneName == null || sceneName.isBlank() ? "通用偏好" : truncate(sceneName.trim(), SCENE_MAX);
        background = background == null ? "" : truncate(background.trim(), BACKGROUND_MAX);
        priority = Math.max(1, Math.min(100, priority));
        source = source == null || source.isBlank() ? "explicit_tool" : source.trim();
        sourceConvId = sourceConvId == null ? "" : sourceConvId.trim();
        sourceSessionId = sourceSessionId == null ? "" : sourceSessionId.trim();
    }

    private static String normalizeAtomType(String raw) {
        String lower = raw == null ? "" : raw.trim().toLowerCase();
        return switch (lower) {
            case "persona", "instruction", "episodic" -> lower;
            default -> "instruction";
        };
    }

    private static String truncate(String s, int maxChars) {
        if (s.length() <= maxChars) {
            return s;
        }
        int end = maxChars;
        if (end > 0 && Character.isHighSurrogate(s.charAt(end - 1))) {
            end--;
        }
        return s.substring(0, end);
    }
}
