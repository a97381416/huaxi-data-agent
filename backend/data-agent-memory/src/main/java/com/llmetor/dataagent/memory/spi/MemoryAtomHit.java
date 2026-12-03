package com.llmetor.dataagent.memory.spi;

import java.time.LocalDateTime;

/**
 * L1 原子事实便签检索命中结果。
 */
public record MemoryAtomHit(
        String id,
        String agentScope,
        String atomType,
        String sceneName,
        String content,
        String background,
        int priority,
        double score,
        String sourceConvId,
        String sourceSessionId,
        LocalDateTime updatedAt
) {
}
