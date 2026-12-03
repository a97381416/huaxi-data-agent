package com.llmetor.dataagent.memory.tools;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.llmetor.dataagent.memory.config.MemoryProperties;
import com.llmetor.dataagent.memory.spi.ConversationSnippet;
import com.llmetor.dataagent.memory.spi.LongTermMemoryPort;
import com.llmetor.dataagent.memory.spi.MemoryScope;
import com.llmetor.dataagent.memory.spi.MemoryTenantResolver;
import org.springframework.ai.chat.model.ToolContext;
import org.springframework.ai.tool.ToolCallback;
import org.springframework.ai.tool.definition.ToolDefinition;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 按需回溯 L0 历史原话工具（memory_search_history）。
 */
public class MemorySearchHistoryTool implements ToolCallback {

    private static final String INPUT_SCHEMA = """
            {
              "type": "object",
              "properties": {
                "query": {
                  "type": "string",
                  "description": "要回溯核对的历史原话关键词"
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
            .name("memory_search_history")
            .description("回溯检索当前用户历史会话的原始对话片段（L0），用于核对用户曾表达过的原话上下文。")
            .inputSchema(INPUT_SCHEMA)
            .build();

    public MemorySearchHistoryTool(LongTermMemoryPort memoryPort,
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
            if (query.isEmpty()) {
                return "{\"snippets\":[],\"message\":\"query 不能为空\"}";
            }
            if (!guard.tryAcquire(MemoryToolContextHelper.resolveTurnKey(toolContext),
                    properties.getRecall().getMaxToolCallsPerTurn())) {
                return "{\"snippets\":[],\"message\":\"本轮记忆工具调用已达上限\"}";
            }
            MemoryScope scope = MemoryToolContextHelper.resolveScope(toolContext, tenantResolver, true);
            List<ConversationSnippet> list = memoryPort.searchHistory(scope, query, 5);
            List<Map<String, Object>> items = list.stream().map(s -> {
                Map<String, Object> m = new LinkedHashMap<>();
                m.put("conversationId", s.conversationId());
                m.put("role", s.role());
                m.put("content", s.content());
                return m;
            }).toList();
            return mapper.writeValueAsString(Map.of("snippets", items, "count", items.size()));
        } catch (Exception e) {
            return "{\"snippets\":[],\"error\":\"历史原话检索降级返回空\"}";
        }
    }
}
