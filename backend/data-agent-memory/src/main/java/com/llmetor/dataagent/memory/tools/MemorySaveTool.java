package com.llmetor.dataagent.memory.tools;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.llmetor.dataagent.memory.config.MemoryProperties;
import com.llmetor.dataagent.memory.service.MemoryQualityFilter;
import com.llmetor.dataagent.memory.spi.LongTermMemoryPort;
import com.llmetor.dataagent.memory.spi.MemoryScope;
import com.llmetor.dataagent.memory.spi.MemoryTenantResolver;
import com.llmetor.dataagent.memory.spi.SaveAtomRequest;
import com.llmetor.dataagent.memory.spi.SaveAtomResult;
import org.springframework.ai.chat.model.ToolContext;
import org.springframework.ai.tool.ToolCallback;
import org.springframework.ai.tool.definition.ToolDefinition;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 用户显式主动存档工具（memory_save）：
 * 仅在用户明确要求「记住/以后都/帮我存下」时同步落库 L1，并当场返回可读回执；
 * 严禁保存实时业务数值、合同金额、待办数量或他人隐私明细。
 */
public class MemorySaveTool implements ToolCallback {

    private static final String INPUT_SCHEMA = """
            {
              "type": "object",
              "properties": {
                "content": {
                  "type": "string",
                  "description": "要记住的内容：一句话自包含的偏好、统计口径、项目简称映射或工作约束（4~500字）"
                },
                "atomType": {
                  "type": "string",
                  "enum": ["persona", "instruction", "episodic"],
                  "description": "记忆类型：persona=画像偏好，instruction=行为指令，episodic=事实别名（默认 instruction）"
                },
                "sceneName": {
                  "type": "string",
                  "description": "归属场景名（可选，默认 通用偏好，≤80字）"
                },
                "background": {
                  "type": "string",
                  "description": "补充上下文说明（可选，≤300字）"
                },
                "global": {
                  "type": "boolean",
                  "description": "是否存入全局通用域（默认 true；false 时存入当前垂类子Agent专属域）"
                }
              },
              "required": ["content"]
            }
            """;

    private final LongTermMemoryPort memoryPort;
    private final MemoryProperties properties;
    private final MemoryTenantResolver tenantResolver;
    private final MemoryToolGuard guard;
    private final ObjectMapper mapper = new ObjectMapper();
    private final ToolDefinition definition = ToolDefinition.builder()
            .name("memory_save")
            .description("将用户明确要求记住的个人偏好、统计口径、项目简称别名或工作约束立即存入长期记忆。"
                    + "仅在用户明确表达「记住/以后都按/帮我存下/改一下习惯」时调用；"
                    + "严禁保存实时业务数值、合同金额、待办数量或他人隐私明细。")
            .inputSchema(INPUT_SCHEMA)
            .build();

    public MemorySaveTool(LongTermMemoryPort memoryPort,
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
            String content = args.path("content").asText("").trim();
            if (content.isEmpty()) {
                return "{\"saved\":false,\"message\":\"content 不能为空\"}";
            }
            if (!MemoryQualityFilter.isValidAtomCandidate(content)) {
                return "{\"saved\":false,\"message\":\"内容不合规（需4~2000字且不含脱敏/注入文本），已拒绝保存\"}";
            }
            // 身份字段全部源自可信上下文，绝不信任 LLM 传参
            MemoryScope resolved = MemoryToolContextHelper.resolveScope(toolContext, tenantResolver, true);
            if (!memoryPort.isEffectiveEnabled(resolved.tenantId(), resolved.userId())) {
                return "{\"saved\":false,\"disabled\":true,\"message\":\"长期记忆已关闭\"}";
            }
            if (!guard.tryAcquire("save:" + MemoryToolContextHelper.resolveTurnKey(toolContext),
                    properties.getRecall().getMaxSaveCallsPerTurn())) {
                return "{\"saved\":false,\"message\":\"本轮记忆保存次数已达上限\"}";
            }
            boolean global = !args.has("global") || args.path("global").asBoolean(true);
            MemoryScope scope = global
                    ? new MemoryScope(resolved.tenantId(), resolved.userId(), "global", resolved.conversationId(), true)
                    : resolved;
            SaveAtomRequest request = new SaveAtomRequest(
                    content,
                    args.path("atomType").asText("instruction"),
                    args.path("sceneName").asText("通用偏好"),
                    args.path("background").asText(""),
                    85,
                    true,
                    "explicit_tool",
                    scope.conversationId(),
                    null);
            SaveAtomResult result = memoryPort.saveAtom(scope, request);
            Map<String, Object> resp = new LinkedHashMap<>();
            resp.put("saved", result.saved());
            resp.put("action", result.action());
            if (result.atomId() != null && !result.atomId().isBlank()) {
                resp.put("atomId", result.atomId());
            }
            resp.put("sceneName", result.sceneName());
            resp.put("message", result.message());
            return mapper.writeValueAsString(resp);
        } catch (Exception e) {
            return "{\"saved\":false,\"error\":\"记忆保存降级失败\"}";
        }
    }
}
