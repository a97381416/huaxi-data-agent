package com.llmetor.dataagent.memory.tools;

import com.llmetor.dataagent.memory.spi.MemoryScope;
import com.llmetor.dataagent.memory.spi.MemoryTenantResolver;
import com.llmetor.miniagentx.model.RunnableParams;
import org.springframework.ai.chat.model.ToolContext;

import java.util.Map;

/**
 * 记忆工具可信上下文提取器：强绑内核 RunnableParams，绝不信任 LLM 传入的身份参数。
 */
final class MemoryToolContextHelper {

    private MemoryToolContextHelper() {
    }

    static MemoryScope resolveScope(ToolContext toolContext,
                                    MemoryTenantResolver tenantResolver,
                                    boolean includeGlobal) {
        if (toolContext == null || toolContext.getContext() == null) {
            return new MemoryScope("0", "", "global", "", includeGlobal);
        }
        Map<String, Object> ctx = toolContext.getContext();
        RunnableParams params = ctx.get("runnableParams") instanceof RunnableParams rp ? rp : null;
        String userId = params != null && params.getUserId() != null
                ? params.getUserId()
                : String.valueOf(ctx.getOrDefault("userId", ""));
        String tenantId = null;
        if (params != null && params.getToolParams() != null && params.getToolParams().get("tenantId") != null) {
            tenantId = String.valueOf(params.getToolParams().get("tenantId"));
        }
        if ((tenantId == null || tenantId.isBlank()) && tenantResolver != null && !userId.isBlank()) {
            tenantId = tenantResolver.resolveTenantId(userId);
        }
        String agentCode = params != null && params.getAgentCode() != null ? params.getAgentCode() : "global";
        String convId = params != null ? params.effectiveRootConversationId()
                : String.valueOf(ctx.getOrDefault("conversationId", ""));
        return new MemoryScope(tenantId, userId, agentCode, convId, includeGlobal);
    }

    static String resolveTurnKey(ToolContext toolContext) {
        if (toolContext == null || toolContext.getContext() == null) {
            return "default";
        }
        Map<String, Object> ctx = toolContext.getContext();
        Object parentSessionId = ctx.get("parentSessionId");
        Object convId = ctx.get("conversationId");
        Object userId = ctx.get("userId");
        return String.valueOf(userId) + "|" + String.valueOf(convId) + "|" + String.valueOf(parentSessionId);
    }
}
