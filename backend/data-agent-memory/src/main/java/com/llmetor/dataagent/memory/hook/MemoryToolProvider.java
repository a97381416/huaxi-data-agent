package com.llmetor.dataagent.memory.hook;

import com.llmetor.dataagent.memory.config.MemoryProperties;
import com.llmetor.dataagent.memory.spi.LongTermMemoryPort;
import com.llmetor.dataagent.memory.spi.MemoryTenantResolver;
import com.llmetor.dataagent.memory.tools.MemoryReadSceneTool;
import com.llmetor.dataagent.memory.tools.MemorySaveTool;
import com.llmetor.dataagent.memory.tools.MemorySearchHistoryTool;
import com.llmetor.dataagent.memory.tools.MemorySearchTool;
import com.llmetor.dataagent.memory.tools.MemoryToolGuard;
import org.springframework.ai.tool.ToolCallback;

import java.util.List;

/**
 * 挂点 2：按需检索工具包提供者（记忆关闭时返回空列表，不占任何 Tool Schema Token）。
 */
public class MemoryToolProvider {

    private final LongTermMemoryPort memoryPort;
    private final MemoryProperties properties;
    private final List<ToolCallback> tools;

    public MemoryToolProvider(LongTermMemoryPort memoryPort,
                              MemoryProperties properties,
                              MemoryTenantResolver tenantResolver) {
        this.memoryPort = memoryPort;
        this.properties = properties;
        MemoryToolGuard guard = new MemoryToolGuard();
        this.tools = List.of(
                new MemorySearchTool(memoryPort, properties, tenantResolver, guard),
                new MemoryReadSceneTool(memoryPort, properties, tenantResolver, guard),
                new MemorySearchHistoryTool(memoryPort, properties, tenantResolver, guard),
                new MemorySaveTool(memoryPort, properties, tenantResolver, guard));
    }

    public List<ToolCallback> toolsFor(String tenantId, String userId, String agentCode) {
        if (!memoryPort.isEffectiveEnabled(tenantId, userId)) {
            return List.of();
        }
        MemoryProperties.AgentMemoryPolicy policy = properties.policyFor(agentCode);
        if (!policy.isMountTools()) {
            return List.of();
        }
        return tools;
    }
}
