package com.llmetor.dataagent.memory.spi;

/**
 * 强制隔离的长期记忆作用域（绝不由 LLM 传参构造，全部源自可信鉴权上下文与运行参数）。
 */
public record MemoryScope(
        String tenantId,
        String userId,
        String agentCode,
        String conversationId,
        boolean includeGlobal
) {
    public MemoryScope {
        tenantId = (tenantId == null || tenantId.isBlank()) ? "0" : tenantId.trim();
        userId = userId == null ? "" : userId.trim();
        agentCode = (agentCode == null || agentCode.isBlank()) ? "global" : agentCode.trim();
        conversationId = conversationId == null ? "" : conversationId.trim();
    }

    /** 写入归属域：主路由/单 Agent 归为 global，垂类子 Agent 归为各自 agentCode */
    public String effectiveAgentScope() {
        if ("router".equals(agentCode) || "single".equals(agentCode) || "global".equals(agentCode)) {
            return "global";
        }
        return agentCode;
    }
}
