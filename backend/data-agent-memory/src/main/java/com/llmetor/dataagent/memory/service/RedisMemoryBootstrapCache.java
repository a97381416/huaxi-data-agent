package com.llmetor.dataagent.memory.service;

import com.llmetor.dataagent.memory.spi.MemoryBootstrapCache;
import lombok.extern.slf4j.Slf4j;
import org.springframework.data.redis.core.StringRedisTemplate;

import java.time.Duration;
import java.util.List;
import java.util.Optional;

/**
 * Redis 版开机预热快照缓存（key 前缀对齐 huaxi-data-agent:mem:init:*）。
 *
 * <p>使用全局/用户版本号键实现 O(1) 跨节点即时失效（避免 {@code KEYS} 阻塞及多节点本地缓存漂移）；
 * Redis 不可用时静默降级返回空以保证可用性。
 */
@Slf4j
public class RedisMemoryBootstrapCache implements MemoryBootstrapCache {

    private static final String PREFIX = "huaxi-data-agent:";
    private static final String GLOBAL_VER_KEY = PREFIX + "mem:ver:global";
    private static final Duration VERSION_TTL = Duration.ofDays(30);

    private final StringRedisTemplate redis;

    public RedisMemoryBootstrapCache(StringRedisTemplate redis) {
        this.redis = redis;
    }

    @Override
    public Optional<String> get(String cacheKey) {
        if (cacheKey == null || cacheKey.isBlank()) {
            return Optional.empty();
        }
        try {
            String versionedKey = buildVersionedKey(cacheKey);
            String val = redis.opsForValue().get(versionedKey);
            return Optional.ofNullable(val);
        } catch (Exception e) {
            log.debug("[memory-cache] Redis 读取失败（降级回源）: {}", e.getMessage());
            return Optional.empty();
        }
    }

    @Override
    public void put(String cacheKey, String formattedPrompt, long ttlMinutes) {
        if (cacheKey == null || cacheKey.isBlank() || formattedPrompt == null) {
            return;
        }
        try {
            String versionedKey = buildVersionedKey(cacheKey);
            redis.opsForValue().set(versionedKey, formattedPrompt,
                    Duration.ofMinutes(Math.max(1L, ttlMinutes)));
        } catch (Exception e) {
            log.debug("[memory-cache] Redis 写入失败（忽略）: {}", e.getMessage());
        }
    }

    @Override
    public void evictByUser(String tenantId, String userId) {
        try {
            String uKey = userVerKey(tenantId, userId);
            redis.opsForValue().increment(uKey);
            redis.expire(uKey, VERSION_TTL);
        } catch (Exception e) {
            log.debug("[memory-cache] Redis 按用户清理失败（忽略）: {}", e.getMessage());
        }
    }

    @Override
    public void evictAll() {
        try {
            redis.opsForValue().increment(GLOBAL_VER_KEY);
            redis.expire(GLOBAL_VER_KEY, VERSION_TTL);
        } catch (Exception e) {
            log.debug("[memory-cache] Redis 全量清理失败（忽略）: {}", e.getMessage());
        }
    }

    private String buildVersionedKey(String cacheKey) {
        // cacheKey 形如 mem:init:{tenantId}:{userId}:{convId}:{scope}
        String uKey = extractUserVerKey(cacheKey);
        List<String> vers = redis.opsForValue().multiGet(List.of(GLOBAL_VER_KEY, uKey));
        String gVer = (vers != null && !vers.isEmpty() && vers.get(0) != null) ? vers.get(0) : "0";
        String uVer = (vers != null && vers.size() > 1 && vers.get(1) != null) ? vers.get(1) : "0";
        return PREFIX + "v" + gVer + ":" + uVer + ":" + cacheKey;
    }

    private static String extractUserVerKey(String cacheKey) {
        if (cacheKey.startsWith("mem:init:")) {
            String[] parts = cacheKey.split(":", 6);
            if (parts.length >= 4) {
                return userVerKey(parts[2], parts[3]);
            }
        }
        return userVerKey("0", "");
    }

    private static String userVerKey(String tenantId, String userId) {
        return PREFIX + "mem:ver:user:"
                + (tenantId == null || tenantId.isBlank() ? "0" : tenantId.trim())
                + ":"
                + (userId == null ? "" : userId.trim());
    }
}
