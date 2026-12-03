package com.llmetor.dataagent.memory.tools;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.llmetor.dataagent.memory.config.MemoryProperties;
import com.llmetor.dataagent.memory.spi.LongTermMemoryPort;
import com.llmetor.dataagent.memory.spi.MemoryScope;
import com.llmetor.dataagent.memory.spi.MemoryTenantResolver;
import org.springframework.ai.chat.model.ToolContext;
import org.springframework.ai.tool.ToolCallback;
import org.springframework.ai.tool.definition.ToolDefinition;

import java.util.Map;
import java.util.Optional;

/**
 * 按需展开单个 L2 场景档案正文工具（memory_read_scene）。
 */
public class MemoryReadSceneTool implements ToolCallback {

    private static final String INPUT_SCHEMA = """
            {
              "type": "object",
              "properties": {
                "sceneName": {
                  "type": "string",
                  "description": "L2 场景档案名称（见系统提示词中的场景目录）"
                }
              },
              "required": ["sceneName"]
            }
            """;

    private final LongTermMemoryPort memoryPort;
    private final MemoryProperties properties;
    private final MemoryTenantResolver tenantResolver;
    private final MemoryToolGuard guard;
    private final ObjectMapper mapper = new ObjectMapper();
    private final ToolDefinition definition = ToolDefinition.builder()
            .name("memory_read_scene")
            .description("读取指定场景档案（L2）的完整经验与偏好规范正文。")
            .inputSchema(INPUT_SCHEMA)
            .build();

    public MemoryReadSceneTool(LongTermMemoryPort memoryPort,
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
            String sceneName = args.path("sceneName").asText("").trim();
            if (sceneName.isEmpty()) {
                return "{\"found\":false,\"message\":\"sceneName 不能为空\"}";
            }
            if (!guard.tryAcquire(MemoryToolContextHelper.resolveTurnKey(toolContext),
                    properties.getRecall().getMaxToolCallsPerTurn())) {
                return "{\"found\":false,\"message\":\"本轮记忆工具调用已达上限\"}";
            }
            MemoryScope scope = MemoryToolContextHelper.resolveScope(toolContext, tenantResolver, true);
            Optional<String> content = memoryPort.readScene(scope, sceneName);
            if (content.isEmpty()) {
                return mapper.writeValueAsString(Map.of("found", false, "sceneName", sceneName));
            }
            return mapper.writeValueAsString(Map.of("found", true, "sceneName", sceneName, "content", content.get()));
        } catch (Exception e) {
            return "{\"found\":false,\"error\":\"读取场景记忆降级失败\"}";
        }
    }
}
