package com.llmetor.dataagent.memory.spi;

/**
 * 显式主动存档回执：action 取值 store / update / merge / skip / disabled / rejected / error。
 *
 * <p>{@code saved} 表示是否完成有效写入或已有覆盖性命中（skip 亦视为 true，仅 disabled/rejected/error 为 false）；
 * {@code atomId} 在 skip 时为被命中的旧便签 ID。
 */
public record SaveAtomResult(
        boolean saved,
        String action,
        String atomId,
        String agentScope,
        String atomType,
        String sceneName,
        String content,
        String message
) {

    public static SaveAtomResult disabled() {
        return new SaveAtomResult(false, "disabled", null, null, null, null, null, "长期记忆已关闭");
    }

    public static SaveAtomResult rejected(String message) {
        return new SaveAtomResult(false, "rejected", null, null, null, null, null, message);
    }

    public static SaveAtomResult error(String message) {
        return new SaveAtomResult(false, "error", null, null, null, null, null, message);
    }
}
