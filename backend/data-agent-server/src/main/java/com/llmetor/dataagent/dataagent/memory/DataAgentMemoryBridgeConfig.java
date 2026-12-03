package com.llmetor.dataagent.dataagent.memory;

import com.llmetor.dataagent.auth.HuaxiAuthContext;
import com.llmetor.dataagent.dataagent.model.AgentxChatModel;
import com.llmetor.dataagent.dataagent.model.ChatModelManager;
import com.llmetor.dataagent.memory.service.MemoryResilientChatExecutor;
import com.llmetor.dataagent.memory.spi.DistillModelProvider;
import com.llmetor.dataagent.memory.spi.MemoryEmbeddingProvider;
import com.llmetor.dataagent.memory.spi.MemoryTenantResolver;
import lombok.extern.slf4j.Slf4j;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.embedding.EmbeddingModel;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.SmartInitializingSingleton;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.jdbc.core.JdbcTemplate;

import javax.sql.DataSource;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;

/**
 * data-agent-server 与 data-agent-memory 模块的薄桥接配置：
 * 复用 ChatModelManager（默认 glm-5.3-flash，不可用回退默认模型）、EmbeddingModel（text-embedding-v3）与 HuaxiAuthContext。
 */
@Slf4j
@Configuration
public class DataAgentMemoryBridgeConfig {

    @Bean
    public SmartInitializingSingleton memoryModelCacheResetRegistrar(
            ChatModelManager chatModelManager,
            ObjectProvider<MemoryResilientChatExecutor> resilientExecutorProvider) {
        return () -> {
            MemoryResilientChatExecutor exec = resilientExecutorProvider.getIfAvailable();
            if (exec != null) {
                chatModelManager.addInvalidateListener(exec::resetCapabilityCache);
            }
        };
    }

    @Bean
    public DistillModelProvider distillModelProvider(ChatModelManager chatModelManager,
                                                     ObjectProvider<ChatModel> fallbackChatModelProvider) {
        return preferredModelCode -> {
            ChatModel fallback = fallbackChatModelProvider.getIfAvailable();
            AgentxChatModel picked = chatModelManager.pickRow(preferredModelCode);
            if (picked == null) {
                if (fallback == null) {
                    return Optional.empty();
                }
                return Optional.of(new DistillModelProvider.ResolvedDistillModel(
                        "yml-fallback", "yml-fallback", fallback, null));
            }
            ChatModel resolved = chatModelManager.resolve(picked.getCode(), fallback);
            if (resolved == null) {
                return Optional.empty();
            }
            return Optional.of(new DistillModelProvider.ResolvedDistillModel(
                    picked.getCode(),
                    picked.getModel(),
                    resolved,
                    picked.getThinkingOffParam()));
        };
    }

    @Bean
    public MemoryEmbeddingProvider memoryEmbeddingProvider(
            @Qualifier("embeddingModel") ObjectProvider<EmbeddingModel> primaryProvider,
            Map<String, EmbeddingModel> allEmbeddingModels) {
        EmbeddingModel resolved = null;
        try {
            resolved = primaryProvider.getIfAvailable();
        } catch (Exception ignored) {
        }
        if (resolved == null && allEmbeddingModels != null && !allEmbeddingModels.isEmpty()) {
            resolved = allEmbeddingModels.getOrDefault("embeddingModel",
                    allEmbeddingModels.values().iterator().next());
        }
        final EmbeddingModel embeddingModel = resolved;
        return new MemoryEmbeddingProvider() {
            @Override
            public boolean isAvailable() {
                return embeddingModel != null;
            }

            @Override
            public float[] embed(String text) {
                if (embeddingModel == null || text == null || text.isBlank()) {
                    return null;
                }
                try {
                    return embeddingModel.embed(text);
                } catch (Exception e) {
                    log.debug("[memory-bridge] Embedding 计算失败（降级无向量）: {}", e.getMessage());
                    return null;
                }
            }
        };
    }

    @Bean
    public MemoryTenantResolver memoryTenantResolver(DataSource dataSource) {
        JdbcTemplate jdbc = new JdbcTemplate(dataSource);
        record CachedTenant(String tenantId, long expiresAtMs) {}
        final long ttlMs = 5 * 60_000L;
        Map<String, CachedTenant> cache = new ConcurrentHashMap<>();
        return userId -> {
            long now = System.currentTimeMillis();
            Long ctxTenant = HuaxiAuthContext.getTenantIdOrNull();
            if (ctxTenant != null) {
                String tid = ctxTenant.toString();
                if (userId != null && !userId.isBlank()) {
                    if (cache.size() > 10_000) {
                        cache.clear();
                    }
                    cache.put(userId.trim(), new CachedTenant(tid, now + ttlMs));
                }
                return tid;
            }
            if (userId == null || userId.isBlank()) {
                return "0";
            }
            String uid = userId.trim();
            CachedTenant cached = cache.get(uid);
            if (cached != null && now < cached.expiresAtMs()) {
                return cached.tenantId();
            }
            try {
                long idNum = Long.parseLong(uid);
                List<Long> rows = jdbc.query(
                        "SELECT tenant_id FROM system_users WHERE id = ? AND deleted = 0",
                        (rs, i) -> rs.getLong(1), idNum);
                if (rows.isEmpty()) {
                    // 未查到有效用户时不写永久缓存，短兜底返回 "0"
                    return "0";
                }
                String tid = String.valueOf(rows.get(0));
                if (cache.size() > 10_000) {
                    cache.clear();
                }
                cache.put(uid, new CachedTenant(tid, now + ttlMs));
                return tid;
            } catch (Exception e) {
                log.warn("[memory-bridge] 解析用户租户失败（不缓存降级 0）: userId={}, err={}", uid, e.getMessage());
                return "0";
            }
        };
    }
}
