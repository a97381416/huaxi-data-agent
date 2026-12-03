package com.llmetor.dataagent.memory.tools;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.llmetor.dataagent.memory.config.MemoryProperties;
import com.llmetor.dataagent.memory.spi.BootstrapContext;
import com.llmetor.dataagent.memory.spi.ClearReport;
import com.llmetor.dataagent.memory.spi.ConversationSnippet;
import com.llmetor.dataagent.memory.spi.LongTermMemoryPort;
import com.llmetor.dataagent.memory.spi.MemoryAtomHit;
import com.llmetor.dataagent.memory.spi.MemoryScope;
import com.llmetor.dataagent.memory.spi.SaveAtomRequest;
import com.llmetor.dataagent.memory.spi.SaveAtomResult;
import com.llmetor.dataagent.memory.spi.TurnRecord;
import com.llmetor.miniagentx.model.RunnableParams;
import org.junit.jupiter.api.Test;
import org.springframework.ai.chat.model.ToolContext;
import org.springframework.ai.tool.ToolCallback;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class MemorySaveToolTest {

    private final ObjectMapper mapper = new ObjectMapper();

    /** 手写桩端口：记录 saveAtom 调用并可控开关/异常 */
    static class StubPort implements LongTermMemoryPort {
        boolean enabled = true;
        RuntimeException throwOnSave = null;
        final List<MemoryScope> savedScopes = new ArrayList<>();
        final List<SaveAtomRequest> savedRequests = new ArrayList<>();
        SaveAtomResult resultToReturn = new SaveAtomResult(
                true, "store", "atc_x", "global", "instruction", "通用偏好", "c", "已记住，归类在【通用偏好】");

        @Override
        public boolean isEffectiveEnabled(String tenantId, String userId) {
            return enabled;
        }

        @Override
        public BootstrapContext loadBootstrap(MemoryScope scope, int maxScenes, int maxPersonaChars) {
            return BootstrapContext.EMPTY;
        }

        @Override
        public List<MemoryAtomHit> searchAtoms(MemoryScope scope, String query, int topK) {
            return List.of();
        }

        @Override
        public Optional<String> readScene(MemoryScope scope, String sceneName) {
            return Optional.empty();
        }

        @Override
        public List<ConversationSnippet> searchHistory(MemoryScope scope, String query, int topK) {
            return List.of();
        }

        @Override
        public void onTurnCompleted(TurnRecord turn) {
            // noop
        }

        @Override
        public SaveAtomResult saveAtom(MemoryScope scope, SaveAtomRequest request) {
            if (throwOnSave != null) {
                throw throwOnSave;
            }
            savedScopes.add(scope);
            savedRequests.add(request);
            return resultToReturn;
        }

        @Override
        public ClearReport clearUserMemory(String tenantId, String userId) {
            return ClearReport.ZERO;
        }
    }

    private static ToolContext toolContext() {
        RunnableParams rp = RunnableParams.builder().conversationId("c2").userId("200")
                .toolParams(Map.of("tenantId", "0")).agentCode("router").build();
        return new ToolContext(Map.of("runnableParams", rp, "userId", "200", "conversationId", "c2"));
    }

    @Test
    void savePersistsWithReceiptFromTrustedContext() throws Exception {
        StubPort port = new StubPort();
        MemorySaveTool tool = new MemorySaveTool(port, new MemoryProperties(), u -> "0", new MemoryToolGuard());

        String res = tool.call(
                "{\"content\":\"老王一号就是南三高速\",\"atomType\":\"episodic\",\"sceneName\":\"项目简称映射\",\"background\":\"口头简称\"}",
                toolContext());

        JsonNode node = mapper.readTree(res);
        assertTrue(node.path("saved").asBoolean());
        assertEquals("store", node.path("action").asText());
        assertEquals(1, port.savedRequests.size());
        // 身份源自可信上下文而非 LLM 传参
        assertEquals("200", port.savedScopes.get(0).userId());
        assertEquals("0", port.savedScopes.get(0).tenantId());
        // 默认 global=true → 写入 global 域
        assertEquals("global", port.savedScopes.get(0).effectiveAgentScope());
        assertEquals("explicit_tool", port.savedRequests.get(0).source());
        assertEquals("episodic", port.savedRequests.get(0).atomType());
        assertEquals("项目简称映射", port.savedRequests.get(0).sceneName());
    }

    @Test
    void independentRateLimitFromSearchQuota() throws Exception {
        StubPort port = new StubPort();
        MemoryProperties props = new MemoryProperties();
        MemoryToolGuard guard = new MemoryToolGuard();
        MemorySaveTool saveTool = new MemorySaveTool(port, props, u -> "0", guard);
        MemorySearchTool searchTool = new MemorySearchTool(port, props, u -> "0", guard);

        // memory_save 独立配额 2：第 3 次被拦
        assertTrue(mapper.readTree(saveTool.call("{\"content\":\"记住口径一\"}", toolContext())).path("saved").asBoolean());
        assertTrue(mapper.readTree(saveTool.call("{\"content\":\"记住口径二\"}", toolContext())).path("saved").asBoolean());
        JsonNode third = mapper.readTree(saveTool.call("{\"content\":\"记住口径三\"}", toolContext()));
        assertFalse(third.path("saved").asBoolean());
        assertTrue(third.path("message").asText().contains("已达上限"));
        assertEquals(2, port.savedRequests.size());

        // 已用满 save 配额后，memory_search 的 3 次检索配额仍完整可用（互不抢占）
        for (int i = 0; i < 3; i++) {
            String res = searchTool.call("{\"query\":\"口径\"}", toolContext());
            assertFalse(res.contains("已达上限"), "检索配额不应被 save 挤占");
        }
        assertTrue(searchTool.call("{\"query\":\"口径\"}", toolContext()).contains("已达上限"));
    }

    @Test
    void qualityFilterRejectsMaskedTrivialAndShortContent() throws Exception {
        StubPort port = new StubPort();
        MemorySaveTool tool = new MemorySaveTool(port, new MemoryProperties(), u -> "0", new MemoryToolGuard());

        assertFalse(mapper.readTree(tool.call("{\"content\":\"我的密码是 ******** 备份\"}", toolContext())).path("saved").asBoolean());
        assertFalse(mapper.readTree(tool.call("{\"content\":\"好的\"}", toolContext())).path("saved").asBoolean());
        assertFalse(mapper.readTree(tool.call("{\"content\":\"ab\"}", toolContext())).path("saved").asBoolean());
        assertFalse(mapper.readTree(tool.call("{\"content\":\"  \"}", toolContext())).path("saved").asBoolean());
        assertFalse(mapper.readTree(tool.call("{}", toolContext())).path("saved").asBoolean());
        // 全部被质量门拦截，未触达落库端口
        assertTrue(port.savedRequests.isEmpty());
    }

    @Test
    void disabledWhenHotSwitchOff() throws Exception {
        StubPort port = new StubPort();
        port.enabled = false;
        MemorySaveTool tool = new MemorySaveTool(port, new MemoryProperties(), u -> "0", new MemoryToolGuard());

        JsonNode node = mapper.readTree(tool.call("{\"content\":\"记住万元口径偏好\"}", toolContext()));
        assertFalse(node.path("saved").asBoolean());
        assertTrue(node.path("disabled").asBoolean());
        assertTrue(port.savedRequests.isEmpty());
    }

    @Test
    void failOpenOnPortError() throws Exception {
        StubPort port = new StubPort();
        port.throwOnSave = new RuntimeException("db down");
        MemorySaveTool tool = new MemorySaveTool(port, new MemoryProperties(), u -> "0", new MemoryToolGuard());

        String res = tool.call("{\"content\":\"记住万元口径偏好\"}", toolContext());
        JsonNode node = mapper.readTree(res);
        assertFalse(node.path("saved").asBoolean());
        assertTrue(node.has("error"));
    }
}
