package com.llmetor.dataagent.memory.spi;

import java.util.Optional;

/**
 * 会话级开机预热快照缓存（同一会话内复用同一份 L3+L2 注入文本，100% 保住 Prompt Cache）。
 */
public interface MemoryBootstrapCache {

    Optional<String> get(String cacheKey);

    void put(String cacheKey, String formattedPrompt, long ttlMinutes);

    void evictByUser(String tenantId, String userId);

    void evictAll();
}
