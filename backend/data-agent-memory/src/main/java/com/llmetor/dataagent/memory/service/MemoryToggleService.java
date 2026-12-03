package com.llmetor.dataagent.memory.service;

import com.llmetor.dataagent.memory.config.MemoryProperties;
import com.llmetor.dataagent.memory.spi.MemoryBootstrapCache;
import com.llmetor.miniagentx.utils.SnowflakeIdGenerator;
import lombok.extern.slf4j.Slf4j;
import org.springframework.jdbc.core.JdbcTemplate;

import java.sql.Timestamp;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 运行期记忆热开关管理器（支持 C 模式：全局总开关 + 用户个人开关，落库 PG + 短 TTL 内存缓存即时热生效）。
 */
@Slf4j
public class MemoryToggleService {

    public static final String GLOBAL_SCOPE_KEY = "global";
    private static final long LOCAL_CACHE_TTL_MS = 2_000L;

    private record CachedFlag(boolean enabled, long fetchedAtMs) {
    }

    private final JdbcTemplate jdbc;
    private final MemoryProperties properties;
    private final MemoryBootstrapCache bootstrapCache;
    private final Map<String, CachedFlag> cache = new ConcurrentHashMap<>();

    public MemoryToggleService(JdbcTemplate jdbc,
                               MemoryProperties properties,
                               MemoryBootstrapCache bootstrapCache) {
        this.jdbc = jdbc;
        this.properties = properties;
        this.bootstrapCache = bootstrapCache;
    }

    /** 最终生效状态 = 模块装配开启 && 全局热开关开启 && 用户个人开关开启 */
    public boolean isEffectiveEnabled(String tenantId, String userId) {
        if (!properties.isEnabled()) {
            return false;
        }
        if (!isGlobalEnabled()) {
            return false;
        }
        if (userId == null || userId.isBlank()) {
            return true;
        }
        return isUserEnabled(tenantId, userId);
    }

    public boolean isGlobalEnabled() {
        if (!properties.isEnabled()) {
            return false;
        }
        return readFlag(GLOBAL_SCOPE_KEY, properties.isDefaultRuntimeEnabled());
    }

    public boolean isUserEnabled(String tenantId, String userId) {
        if (userId == null || userId.isBlank()) {
            return true;
        }
        return readFlag(userScopeKey(tenantId, userId), true);
    }

    public boolean setGlobalEnabled(boolean enabled, String operator) {
        return setGlobalEnabled("0", enabled, operator);
    }

    public boolean setGlobalEnabled(String operatorTenantId, boolean enabled, String operator) {
        upsertSetting(GLOBAL_SCOPE_KEY, "0", "", enabled, operator);
        cache.clear();
        bootstrapCache.evictAll();
        writeToggleLog(normTenant(operatorTenantId), operator == null ? "admin" : operator, GLOBAL_SCOPE_KEY, enabled);
        log.info("[memory-toggle] 全局长期记忆热开关变更: enabled={}, operator={}", enabled, operator);
        return enabled;
    }

    public boolean setUserEnabled(String tenantId, String userId, boolean enabled, String operator) {
        String tid = normTenant(tenantId);
        String uid = userId == null ? "" : userId.trim();
        if (uid.isEmpty()) {
            throw new IllegalArgumentException("userId 不能为空");
        }
        String key = userScopeKey(tid, uid);
        upsertSetting(key, tid, uid, enabled, operator == null ? uid : operator);
        cache.remove(key);
        bootstrapCache.evictByUser(tid, uid);
        writeToggleLog(tid, uid, key, enabled);
        log.info("[memory-toggle] 用户长期记忆热开关变更: tenantId={}, userId={}, enabled={}", tid, uid, enabled);
        return enabled;
    }

    private boolean readFlag(String scopeKey, boolean defaultValue) {
        CachedFlag hit = cache.get(scopeKey);
        long now = System.currentTimeMillis();
        if (hit != null && now - hit.fetchedAtMs() < LOCAL_CACHE_TTL_MS) {
            return hit.enabled();
        }
        try {
            List<Boolean> rows = jdbc.query(
                    "SELECT enabled FROM agentx_mem_setting WHERE scope_key = ?",
                    (rs, i) -> rs.getBoolean(1), scopeKey);
            boolean val = rows.isEmpty() ? defaultValue : Boolean.TRUE.equals(rows.get(0));
            cache.put(scopeKey, new CachedFlag(val, now));
            return val;
        } catch (Exception e) {
            log.warn("[memory-toggle] 读取开关失败，降级使用默认值: scopeKey={}, default={}, err={}",
                    scopeKey, defaultValue, e.getMessage());
            return defaultValue;
        }
    }

    private void upsertSetting(String scopeKey, String tenantId, String userId, boolean enabled, String operator) {
        Timestamp now = Timestamp.from(Instant.now());
        int updated = jdbc.update(
                "UPDATE agentx_mem_setting SET enabled = ?, updated_by = ?, updated_at = ? WHERE scope_key = ?",
                enabled, operator, now, scopeKey);
        if (updated == 0) {
            jdbc.update(
                    "INSERT INTO agentx_mem_setting (scope_key, tenant_id, user_id, enabled, updated_by, updated_at) "
                            + "VALUES (?, ?, ?, ?, ?, ?)",
                    scopeKey, tenantId, userId, enabled, operator, now);
        }
    }

    private void writeToggleLog(String tenantId, String userId, String targetId, boolean enabled) {
        try {
            jdbc.update(
                    "INSERT INTO agentx_mem_op_log (id, tenant_id, user_id, layer, op, target_id, after_json, reason, created_at) "
                            + "VALUES (?, ?, ?, 'setting', 'toggle', ?, ?, ?, ?)",
                    SnowflakeIdGenerator.nextId(),
                    tenantId,
                    userId,
                    targetId,
                    "{\"enabled\":" + enabled + "}",
                    enabled ? "热开关开启长期记忆" : "热开关关闭长期记忆",
                    Timestamp.from(Instant.now()));
        } catch (Exception e) {
            log.debug("[memory-toggle] 记录开关审计日志失败（忽略）: {}", e.getMessage());
        }
    }

    public static String userScopeKey(String tenantId, String userId) {
        return "user:" + normTenant(tenantId) + ":" + (userId == null ? "" : userId.trim());
    }

    private static String normTenant(String tenantId) {
        return (tenantId == null || tenantId.isBlank()) ? "0" : tenantId.trim();
    }
}
