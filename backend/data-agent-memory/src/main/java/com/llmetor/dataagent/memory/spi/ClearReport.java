package com.llmetor.dataagent.memory.spi;

/**
 * 一键清空/遗忘用户长期记忆的统计结果。
 */
public record ClearReport(
        int atomsDeleted,
        int scenesDeleted,
        int personaDeleted,
        int checkpointsDeleted
) {
    public static final ClearReport ZERO = new ClearReport(0, 0, 0, 0);
}
