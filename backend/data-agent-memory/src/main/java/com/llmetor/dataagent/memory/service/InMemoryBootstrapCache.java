package com.llmetor.dataagent.memory.service;

import com.llmetor.dataagent.memory.spi.MemoryBootstrapCache;

import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 内存级会话预热缓存（无 Redis 依赖时的默认兜底实现，单测也直接复用）。
 */
public class InMemoryBootstrapCache implements MemoryBootstrapCache {

    private record Entry(String value, long expiresAtMillis) {
    }

    private final Map<String, Entry> store = new ConcurrentHashMap<>();

    @Override
    public Optional<String> get(String cacheKey) {
        if (cacheKey == null) {
            return Optional.empty();
        }
        Entry entry = store.get(cacheKey);
        if (entry == null) {
            return Optional.empty();
        }
        if (System.currentTimeMillis() > entry.expiresAtMillis()) {
            store.remove(cacheKey);
            return Optional.empty();
        }
        return Optional.ofNullable(entry.value());
    }

    @Override
    public void put(String cacheKey, String formattedPrompt, long ttlMinutes) {
        if (cacheKey == null || formattedPrompt == null) {
            return;
        }
        long expiresAt = System.currentTimeMillis() + Math.max(1L, ttlMinutes) * 60_000L;
        store.put(cacheKey, new Entry(formattedPrompt, expiresAt));
    }

    @Override
    public void evictByUser(String tenantId, String userId) {
        String marker = ":" + (tenantId == null ? "0" : tenantId) + ":" + (userId == null ? "" : userId) + ":";
        store.keySet().removeIf(k -> k.contains(marker));
    }

    @Override
    public void evictAll() {
        store.clear();
    }
}
