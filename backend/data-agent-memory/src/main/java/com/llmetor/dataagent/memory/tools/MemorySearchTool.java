package com.llmetor.dataagent.memory.tools;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.llmetor.dataagent.memory.config.MemoryProperties;
import com.llmetor.dataagent.memory.spi.LongTermMemoryPort;
import com.llmetor.dataagent.memory.spi.MemoryAtomHit;
import com.llmetor.dataagent.memory.spi.MemoryScope;
import com.llmetor.dataagent.memory.spi.MemoryTenantResolver;
import org.springframework.ai.chat.model.ToolContext;
import org.springframework.ai.tool.ToolCallback;
import org.springframework.ai.tool.definition.ToolDefinition;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 按需混合检索 L1 原子事实便签工具（memory_search）。
 */
public class MemorySearchTool implements ToolCallback {

    private static final String INPUT_SCHEMA = """
            {
              "type": "object",
              "properties": {
                "query": {
                  "type": "string",
                  "description": "要检索的记忆关键词或问题描述，例如：项目简称、金额口径偏好、审核要求"
                },
                "includeGlobal": {
                  "type": "boolean",
                  "description": "是否同时检索全局通用偏好（默认 true）"
                }
              },
              "required": ["query"]
            }
            """;

    private final LongTermMemoryPort memoryPort;
    private final MemoryProperties properties;
    private final MemoryTenantResolver tenantResolver;
    private final MemoryToolGuard guard;
    private final ObjectMapper mapper = new ObjectMapper();
    private final ToolDefinition definition = ToolDefinition.builder()
            .name("memory_search")
            .description("检索当前用户的长期个人记忆（项目简称别名、统计口径偏好、常用工作约束）。仅作习惯参考，业务数量与状态仍须实时查库核验。")
            .inputSchema(INPUT_SCHEMA)
            .build();

    public MemorySearchTool(LongTermMemoryPort memoryPort,
                            MemoryProperties properties,
                            MemoryTenantResolver tenantResolver,
                            MemoryToolGuard guard) {
        this.memoryPort = memoryPort;
        this.properties = properties;
        this.tenantResolver = tenantResolver;
        this.guard = guard;
    }

    @Override
    public ToolDefinition getToolDefinition() {
        return definition;
    }

    @Override
    public String call(String toolInput) {
        return call(toolInput, null);
    }

    @Override
    public String call(String toolInput, ToolContext toolContext) {
        try {
            JsonNode args = mapper.readTree(toolInput == null || toolInput.isBlank() ? "{}" : toolInput);
            String query = args.path("query").asText("").trim();
            boolean includeGlobal = !args.has("includeGlobal") || args.path("includeGlobal").asBoolean(true);
            if (query.isEmpty()) {
                return "{\"hits\":[],\"message\":\"query 不能为空\"}";
            }
            if (!guard.tryAcquire(MemoryToolContextHelper.resolveTurnKey(toolContext),
                    properties.getRecall().getMaxToolCallsPerTurn())) {
                return "{\"hits\":[],\"message\":\"本轮记忆检索已达上限，请直接基于现有信息继续作答\"}";
            }
            MemoryScope scope = MemoryToolContextHelper.resolveScope(toolContext, tenantResolver, includeGlobal);
            if (!memoryPort.isEffectiveEnabled(scope.tenantId(), scope.userId())) {
                return "{\"hits\":[],\"disabled\":true,\"message\":\"长期记忆已关闭\"}";
            }
            List<MemoryAtomHit> hits = memoryPort.searchAtoms(scope, query, properties.getRecall().getAtomTopK());
            List<Map<String, Object>> items = hits.stream().map(h -> {
                Map<String, Object> m = new LinkedHashMap<>();
                m.put("id", h.id());
                m.put("scope", h.agentScope());
                m.put("type", h.atomType());
                m.put("scene", h.sceneName());
                m.put("content", h.content());
                if (h.background() != null && !h.background().isBlank()) {
                    m.put("background", h.background());
                }
                return m;
            }).toList();
            return mapper.writeValueAsString(Map.of("hits", items, "count", items.size()));
        } catch (Exception e) {
            return "{\"hits\":[],\"error\":\"记忆检索降级返回空\"}";
        }
    }
}
