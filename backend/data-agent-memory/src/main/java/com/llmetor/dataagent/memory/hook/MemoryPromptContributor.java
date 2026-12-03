package com.llmetor.dataagent.memory.hook;

import com.llmetor.dataagent.memory.config.MemoryProperties;
import com.llmetor.dataagent.memory.service.MemoryPromptTemplates;
import com.llmetor.dataagent.memory.spi.BootstrapContext;
import com.llmetor.dataagent.memory.spi.LongTermMemoryPort;
import com.llmetor.dataagent.memory.spi.MemoryBootstrapCache;
import com.llmetor.dataagent.memory.spi.MemoryScope;

import java.util.Optional;

/**
 * 挂点 1：开机预热提示词贡献器（同一会话固定缓存快照，保住 Prompt Cache）。
 */
public class MemoryPromptContributor {

    private final LongTermMemoryPort memoryPort;
    private final MemoryProperties properties;
    private final MemoryBootstrapCache bootstrapCache;

    public MemoryPromptContributor(LongTermMemoryPort memoryPort,
                                   MemoryProperties properties,
                                   MemoryBootstrapCache bootstrapCache) {
        this.memoryPort = memoryPort;
        this.properties = properties;
        this.bootstrapCache = bootstrapCache;
    }

    public String build(String tenantId, String userId, String conversationId, String agentCode) {
        if (userId == null || userId.isBlank()) {
            return "";
        }
        String tid = (tenantId == null || tenantId.isBlank()) ? "0" : tenantId.trim();
        if (!memoryPort.isEffectiveEnabled(tid, userId)) {
            return "";
        }
        MemoryProperties.AgentMemoryPolicy policy = properties.policyFor(agentCode);
        if (!policy.isInjectBootstrap()) {
            return "";
        }

        String effScope = ("router".equals(agentCode) || "single".equals(agentCode) || agentCode == null || agentCode.isBlank())
                ? "global" : agentCode.trim();
        String cacheKey = "mem:init:" + tid + ":" + userId.trim() + ":"
                + (conversationId == null ? "" : conversationId.trim()) + ":" + effScope;

        Optional<String> cached = bootstrapCache.get(cacheKey);
        if (cached.isPresent()) {
            return cached.get();
        }

        MemoryScope scope = new MemoryScope(tid, userId, agentCode, conversationId, !"global".equals(effScope));
        BootstrapContext ctx = memoryPort.loadBootstrap(
                scope,
                properties.getRecall().getMaxSceneNavItems(),
                properties.getRecall().getMaxPersonaChars());
        String formatted = MemoryPromptTemplates.formatBootstrapBlock(
                ctx,
                agentCode,
                policy.isMountTools(),
                properties.getRecall().getMaxPersonaChars(),
                properties.getRecall().getMaxSceneSummaryChars());

        if (conversationId != null && !conversationId.isBlank() && !formatted.isBlank()) {
            bootstrapCache.put(cacheKey, formatted, properties.getRecall().getSessionCacheTtlMinutes());
        }
        return formatted;
    }
}
