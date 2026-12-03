package com.llmetor.dataagent.memory.adapter.pgnative;

import com.llmetor.dataagent.memory.config.MemoryProperties;
import com.llmetor.dataagent.memory.hook.MemoryCaptureCollector;
import com.llmetor.dataagent.memory.hook.MemoryPromptContributor;
import com.llmetor.dataagent.memory.hook.MemoryToolProvider;
import com.llmetor.dataagent.memory.service.InMemoryBootstrapCache;
import com.llmetor.dataagent.memory.service.MemoryResilientChatExecutor;
import com.llmetor.dataagent.memory.service.MemoryToggleService;
import com.llmetor.dataagent.memory.spi.BootstrapContext;
import com.llmetor.dataagent.memory.spi.ClearReport;
import com.llmetor.dataagent.memory.spi.DistillModelProvider;
import com.llmetor.dataagent.memory.spi.MemoryAtomHit;
import com.llmetor.dataagent.memory.spi.MemoryScope;
import com.llmetor.dataagent.memory.spi.SaveAtomRequest;
import com.llmetor.dataagent.memory.spi.SaveAtomResult;
import com.llmetor.miniagentx.memory.AgentxSessionStore;
import com.llmetor.miniagentx.model.RunnableParams;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.UserMessage;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.model.Generation;
import org.springframework.ai.chat.model.ToolContext;
import org.springframework.ai.chat.prompt.Prompt;
import org.springframework.ai.tool.ToolCallback;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;

import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;

class PgNativeMemoryIntegrationH2Test {

    private DriverManagerDataSource ds;
    private JdbcTemplate jdbc;
    private MemoryProperties props;
    private InMemoryBootstrapCache cache;
    private MemoryToggleService toggleService;
    private PgNativeLongTermMemory memoryPort;
    private PgMemoryManagementService managementService;

    @BeforeEach
    void setUp() {
        String dbName = "mem_test_" + UUID.randomUUID().toString().replace("-", "");
        ds = new DriverManagerDataSource(
                "jdbc:h2:mem:" + dbName + ";MODE=PostgreSQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1",
                "sa", "");
        jdbc = new JdbcTemplate(ds);
        new AgentxSessionStore(ds); // 建好 L0 会话表

        props = new MemoryProperties();
        props.getDistill().setL3BootstrapMinAtoms(1);
        props.getDistill().setL2MaxScenes(4);
        props.getDistill().setL2WarnOrange(3);

        MemorySchemaInitializer schema = new MemorySchemaInitializer(ds, props);
        schema.initSchema();

        cache = new InMemoryBootstrapCache();
        toggleService = new MemoryToggleService(jdbc, props, cache);
        memoryPort = new PgNativeLongTermMemory(jdbc, props, toggleService, null, cache, false);
        managementService = new PgMemoryManagementService(jdbc, props, toggleService, memoryPort, cache, null, false);
    }

    @Test
    void distillConflictUpdateMergeL2BudgetAndL3Persona() {
        AgentxSessionStore sessionStore = new AgentxSessionStore(ds);

        // 对话 1：初设规则（必须双签）+ 问数偏好（万元）
        String conv1 = "conv_1";
        sessionStore.initConversation(1L, conv1, "sess_1", "100", "看产值用万元");
        sessionStore.persistTerminal(conv1, "sess_1", "completed",
                List.of(
                        new UserMessage("以后看产值都用万元口径，安全交底必须双签"),
                        new AssistantMessage("好的，已记住万元口径和安全交底双签规则")
                ),
                List.of(), 0);

        ChatModel stage1And2Model = new ChatModel() {
            @Override
            public ChatResponse call(Prompt prompt) {
                String text = prompt.getContents();
                if (text.contains("长期记忆提炼器")) {
                    if (text.contains("单签即可")) {
                        return resp("""
                                [{"atomType":"instruction","sceneName":"安全交底规范","content":"安全交底只要电子签章单签即可，不再要求双签","background":"新制度替代旧双签","priority":90}]
                                """);
                    }
                    return resp("""
                            [
                              {"atomType":"persona","sceneName":"问数口径偏好","content":"查询产值默认使用万元单位","background":"领导问数习惯","priority":85},
                              {"atomType":"instruction","sceneName":"安全交底规范","content":"安全交底必须监理与施工方双签","background":"初审规范","priority":80}
                            ]
                            """);
                }
                if (text.contains("冲突与去重仲裁器")) {
                    // 找出旧双签便签 ID
                    String targetId = text.lines()
                            .filter(l -> l.startsWith("- id=") && l.contains("双签"))
                            .map(l -> l.substring(l.indexOf("id=") + 3, l.indexOf(" |")))
                            .findFirst().orElse("");
                    return resp("""
                            {"action":"update","targetId":"%s","mergedContent":"安全交底只要电子签章单签即可","mergedBackground":"替代旧双签规范","sceneName":"安全交底规范","reason":"新规推翻旧规"}
                            """.formatted(targetId));
                }
                if (text.contains("聚合整理为一份精炼的 L2 场景档案")) {
                    return resp("{\"summary\":\"规范摘要\",\"contentMd\":\"### 规范\\n- 最新要求\"}");
                }
                if (text.contains("用户长期画像（L3）")) {
                    return resp("## 用户画像\n- 偏好万元单位\n- 安全交底支持单签");
                }
                return resp("{}");
            }
        };

        DistillModelProvider modelProvider = code -> Optional.of(
                new DistillModelProvider.ResolvedDistillModel("glm-5.3-flash", "GLM-5.3-Flash", stage1And2Model, null));
        MemoryResilientChatExecutor exec = new MemoryResilientChatExecutor(modelProvider, props);
        MemoryDistillPipeline pipeline = new MemoryDistillPipeline(
                jdbc, props, toggleService, exec, null, memoryPort, cache, false);

        pipeline.processTurn(new com.llmetor.dataagent.memory.spi.TurnRecord(
                "0", "100", "router", conv1, conv1, "sess_1", "completed", "q1", "a1"));

        List<MemoryAtomHit> hits1 = memoryPort.searchAtoms(
                new MemoryScope("0", "100", "router", conv1, true), "万元", 5);
        assertEquals(1, hits1.size());
        assertTrue(hits1.get(0).content().contains("万元"));

        // 用户 101 隔离验证：查不到用户 100 的记忆
        assertTrue(memoryPort.searchAtoms(
                new MemoryScope("0", "101", "router", conv1, true), "万元", 5).isEmpty());

        // 对话 2：改口单签即可 → 触发 update 废止旧便签
        String conv2 = "conv_2";
        sessionStore.initConversation(2L, conv2, "sess_2", "100", "改单签");
        sessionStore.persistTerminal(conv2, "sess_2", "completed",
                List.of(
                        new UserMessage("新制度下来了，安全交底只要电子签章单签即可"),
                        new AssistantMessage("明白，已更新为电子签章单签")
                ),
                List.of(), 0);
        pipeline.processTurn(new com.llmetor.dataagent.memory.spi.TurnRecord(
                "0", "100", "router", conv2, conv2, "sess_2", "completed", "q2", "a2"));

        List<PgMemoryManagementService.AtomVO> allAtoms = managementService.listAtoms("0", "100", null, null, "all", null);
        long activeCount = allAtoms.stream().filter(a -> "active".equals(a.status())).count();
        long supersededCount = allAtoms.stream().filter(a -> "superseded".equals(a.status())).count();
        assertEquals(2, activeCount);
        assertEquals(1, supersededCount);

        // L3 画像与 L2 场景验证
        BootstrapContext boot = memoryPort.loadBootstrap(new MemoryScope("0", "100", "router", "conv_3", true), 3, 2000);
        assertTrue(boot.personaMd().contains("万元"));
        assertFalse(boot.sceneNavItems().isEmpty());
        assertTrue(memoryPort.readScene(new MemoryScope("0", "100", "router", "conv_3", true), "安全交底规范").isPresent());

        // L0 历史原话回溯验证
        assertFalse(memoryPort.searchHistory(new MemoryScope("0", "100", "router", "conv_3", true), "单签", 5).isEmpty());
    }

    @Test
    void runtimeHotSwitchOptionCAndToolsGuard() {
        managementService.savePersona("0", "200", "## 习惯\n- 重点盯建安二公司");
        MemoryPromptContributor contributor = new MemoryPromptContributor(memoryPort, props, cache);
        MemoryToolProvider toolProvider = new MemoryToolProvider(memoryPort, props, u -> "0");

        String prompt = contributor.build("0", "200", "c1", "router");
        assertTrue(prompt.contains("建安二公司"));
        assertEquals(4, toolProvider.toolsFor("0", "200", "router").size());

        // 关闭用户个人开关 → 立即停用，但不影响用户 201
        toggleService.setUserEnabled("0", "200", false, "200");
        assertEquals("", contributor.build("0", "200", "c1", "router"));
        assertTrue(toolProvider.toolsFor("0", "200", "router").isEmpty());
        assertTrue(memoryPort.isEffectiveEnabled("0", "201"));

        // 重开个人开关 + 关闭全局开关 → 全部关闭
        toggleService.setUserEnabled("0", "200", true, "200");
        toggleService.setGlobalEnabled(false, "admin");
        assertFalse(memoryPort.isEffectiveEnabled("0", "200"));
        assertFalse(memoryPort.isEffectiveEnabled("0", "201"));

        // 重开全局开关 → 立即恢复
        toggleService.setGlobalEnabled(true, "admin");
        assertTrue(contributor.build("0", "200", "c2", "router").contains("建安二公司"));

        // 工具护栏：单轮最多 3 次调用
        List<ToolCallback> tools = toolProvider.toolsFor("0", "200", "router");
        ToolCallback searchTool = tools.stream().filter(t -> "memory_search".equals(t.getToolDefinition().name())).findFirst().orElseThrow();
        RunnableParams rp = RunnableParams.builder().conversationId("c2").userId("200")
                .toolParams(Map.of("tenantId", "0")).agentCode("router").build();
        ToolContext tc = new ToolContext(Map.of("runnableParams", rp, "userId", "200", "conversationId", "c2"));
        for (int i = 0; i < 3; i++) {
            String res = searchTool.call("{\"query\":\"建安\"}", tc);
            assertFalse(res.contains("已达上限"));
        }
        assertTrue(searchTool.call("{\"query\":\"建安\"}", tc).contains("已达上限"));

        // 一键清空
        ClearReport report = managementService.clearMyMemory("0", "200");
        assertEquals(1, report.personaDeleted());
        assertNull(managementService.getPersona("0", "200"));
    }

    @Test
    void captureCollectorMapsSubAgentConversationIdCorrectly() {
        List<com.llmetor.dataagent.memory.spi.TurnRecord> captured = new java.util.ArrayList<>();
        com.llmetor.dataagent.memory.spi.LongTermMemoryPort stubPort = new com.llmetor.dataagent.memory.adapter.noop.NoopLongTermMemory() {
            @Override
            public void onTurnCompleted(com.llmetor.dataagent.memory.spi.TurnRecord turn) {
                captured.add(turn);
            }
        };
        MemoryCaptureCollector collector = new MemoryCaptureCollector(stubPort, u -> "7", jdbc);

        collector.openSession("s_sub", "root_1", "100", "查数", "data-analysis", "s_parent", "tc_1");
        collector.closeSession("s_sub", "root_1", "interrupted", null);
        assertTrue(captured.isEmpty()); // interrupted 不投递

        collector.openSession("s_sub2", "root_1", "100", "查数", "data-analysis", "s_parent", "tc_2");
        collector.closeSession("s_sub2", "root_1", "completed", "ok");
        assertEquals(1, captured.size());
        assertEquals("root_1::data-analysis", captured.get(0).conversationId());
        assertEquals("7", captured.get(0).tenantId());
    }

    @Test
    void deleteAtomExcludedFromAllFilterAndL2MergePreservesBothScenesAndScope() {
        // 1. P0-4：删除便签后 status='all' 不再返回已删除记录
        jdbc.update("""
                INSERT INTO agentx_mem_atom (id, tenant_id, user_id, agent_scope, atom_type, scene_name, content, status, version)
                VALUES ('a1', '0', '300', 'global', 'persona', '场景A', '偏好使用万元统计口径', 'active', 1),
                       ('a2', '0', '300', 'global', 'persona', '场景B', '偏好表格置顶显示', 'active', 1),
                       ('a3', '0', '300', 'global', 'persona', '场景C', '结论不超过3条', 'active', 1),
                       ('a4', '0', '300', 'data-analysis', 'episodic', '场景D', '垂类专属偏好测试', 'active', 1)
                """);
        assertTrue(managementService.deleteAtom("0", "300", "a4"));
        List<PgMemoryManagementService.AtomVO> remaining = managementService.listAtoms("0", "300", null, null, "all", null);
        assertEquals(3, remaining.size());
        assertTrue(remaining.stream().noneMatch(a -> "a4".equals(a.id())));

        // 2. P0-3：L2 超限合并同域场景，LLM 返回与第三场景重名时安全回退，且迁移 A+B 两个场景的 L1 便签
        props.getDistill().setL2WarnOrange(4);
        jdbc.update("""
                INSERT INTO agentx_mem_scene (id, tenant_id, user_id, agent_scope, scene_name, summary, content_md, heat)
                VALUES ('s1', '0', '300', 'global', '场景A', 'sA', 'cA', 1),
                       ('s2', '0', '300', 'global', '场景B', 'sB', 'cB', 2),
                       ('s3', '0', '300', 'global', '场景C', 'sC', 'cC', 5),
                       ('s4', '0', '300', 'data-analysis', '场景D', 'sD', 'cD', 1)
                """);
        ChatModel collidingMergeModel = prompt -> resp(
                "{\"sceneName\":\"场景C\",\"summary\":\"合并摘要\",\"contentMd\":\"### 合并\"}");
        DistillModelProvider mp = code -> Optional.of(
                new DistillModelProvider.ResolvedDistillModel("glm-5.3-flash", "GLM", collidingMergeModel, null));
        MemoryDistillPipeline pipeline = new MemoryDistillPipeline(
                jdbc, props, toggleService, new MemoryResilientChatExecutor(mp, props), null, memoryPort, cache, false);

        pipeline.enforceL2SceneBudget("0", "300");

        // s1 被合入 s2（名称因与 s3 冲突回退为 场景B），s4 跨领域保留不被合并
        List<PgMemoryManagementService.SceneVO> scenesAfter = managementService.listScenes("0", "300", null);
        assertEquals(3, scenesAfter.size());
        assertTrue(scenesAfter.stream().anyMatch(s -> "data-analysis".equals(s.agentScope()) && "场景D".equals(s.sceneName())));
        // a1 原属 场景A，a2 原属 场景B，合并后两者都应在 场景B 下（无孤儿便签）
        List<PgMemoryManagementService.AtomVO> globalAtoms = managementService.listAtoms("0", "300", "global", null, "active", null);
        long sceneBCount = globalAtoms.stream().filter(a -> "场景B".equals(a.sceneName())).count();
        assertEquals(2, sceneBCount);
    }

    @Test
    void batchSlicingFiltersToolResponsesBeforeWindowing() {
        AgentxSessionStore sessionStore = new AgentxSessionStore(ds);
        String conv = "conv_tool_flood";
        sessionStore.initConversation(10L, conv, "sess_tf", "400", "偏好多工具");
        // 首条是 UserMessage，后面跟 12 条 ToolResponseMessage，再跟 1 条 AssistantMessage（共 14 条 > batchWindowMessages=10）
        java.util.List<org.springframework.ai.chat.messages.Message> msgs = new java.util.ArrayList<>();
        msgs.add(new UserMessage("以后我的项目汇报全部按万元展示并附核心结论"));
        for (int i = 0; i < 12; i++) {
            msgs.add(org.springframework.ai.chat.messages.ToolResponseMessage.builder()
                    .responses(List.of(new org.springframework.ai.chat.messages.ToolResponseMessage.ToolResponse(
                            "c" + i, "executeSql", "{\"rows\":[]}")))
                    .build());
        }
        msgs.add(new AssistantMessage("好的，后续汇报全部按万元展示。"));
        sessionStore.persistTerminal(conv, "sess_tf", "completed", msgs, List.of(), 0);

        java.util.List<String> seenPrompts = new java.util.ArrayList<>();
        ChatModel captureModel = prompt -> {
            String content = prompt.getContents();
            seenPrompts.add(content);
            if (content.contains("长期记忆提炼器")) {
                return resp("[{\"atomType\":\"persona\",\"sceneName\":\"汇报偏好\",\"content\":\"汇报金额统一用万元\",\"priority\":80}]");
            }
            return resp("{\"summary\":\"汇报偏好\",\"contentMd\":\"### 汇报偏好\\n- 万元\"}");
        };
        DistillModelProvider mp = code -> Optional.of(
                new DistillModelProvider.ResolvedDistillModel("glm-5.3-flash", "GLM", captureModel, null));
        MemoryDistillPipeline pipeline = new MemoryDistillPipeline(
                jdbc, props, toggleService, new MemoryResilientChatExecutor(mp, props), null, memoryPort, cache, false);

        pipeline.processTurn(new com.llmetor.dataagent.memory.spi.TurnRecord(
                "0", "400", "router", conv, conv, "sess_tf", "completed", "q", "a"));

        assertTrue(seenPrompts.stream().anyMatch(p -> p.contains("以后我的项目汇报全部按万元展示")));
        assertEquals(1, managementService.listAtoms("0", "400", null, null, "active", null).size());
    }

    @Test
    void warmupThresholdsTriggerAtCumulativeTurnsOneTwoAndFour() {
        AgentxSessionStore sessionStore = new AgentxSessionStore(ds);
        String conv = "conv_warmup";
        sessionStore.initConversation(11L, conv, "sess_w1", "500", "暖启动验证");

        ChatModel model = prompt -> {
            String c = prompt.getContents();
            if (c.contains("长期记忆提炼器")) {
                if (c.contains("单签")) {
                    return resp("[{\"atomType\":\"instruction\",\"sceneName\":\"交底\",\"content\":\"安全交底支持单签即可\",\"priority\":85}]");
                }
                if (c.contains("第四轮")) {
                    return resp("[{\"atomType\":\"persona\",\"sceneName\":\"阶段\",\"content\":\"优先主体施工阶段\",\"priority\":70}]");
                }
                return resp("[{\"atomType\":\"instruction\",\"sceneName\":\"交底\",\"content\":\"安全交底要求双签才能通过\",\"priority\":80}]");
            }
            if (c.contains("冲突与去重仲裁器")) {
                String targetId = c.lines().filter(l -> l.startsWith("- id=") && l.contains("双签"))
                        .map(l -> l.substring(l.indexOf("id=") + 3, l.indexOf(" |"))).findFirst().orElse("");
                if (targetId.isEmpty()) {
                    return resp("{\"action\":\"store\",\"targetId\":null,\"sceneName\":\"阶段\",\"reason\":\"不重叠\"}");
                }
                return resp("{\"action\":\"update\",\"targetId\":\"" + targetId + "\",\"mergedContent\":\"安全交底支持单签即可\",\"sceneName\":\"交底\",\"reason\":\"改口\"}");
            }
            return resp("{\"summary\":\"交底规范\",\"contentMd\":\"### 交底规范\"}");
        };
        DistillModelProvider mp = code -> Optional.of(
                new DistillModelProvider.ResolvedDistillModel("glm-5.3-flash", "GLM", model, null));
        MemoryDistillPipeline pipeline = new MemoryDistillPipeline(
                jdbc, props, toggleService, new MemoryResilientChatExecutor(mp, props), null, memoryPort, cache, false);

        // 第 1 轮触发
        sessionStore.persistTerminal(conv, "sess_w1", "completed",
                List.of(new UserMessage("以后安全交底必须双签才能通过"), new AssistantMessage("好的")), List.of(), 0);
        pipeline.processTurn(new com.llmetor.dataagent.memory.spi.TurnRecord("0", "500", "router", conv, conv, "sess_w1", "completed", "q1", "a1"));
        assertEquals(1, managementService.listAtoms("0", "500", null, null, "active", null).size());

        // 第 2 轮（同会话改口）应立即触发并 update
        sessionStore.persistTerminal(conv, "sess_w2", "completed",
                List.of(new UserMessage("新制度只要单签即可不用双签"), new AssistantMessage("好的")), List.of(), 0);
        pipeline.processTurn(new com.llmetor.dataagent.memory.spi.TurnRecord("0", "500", "router", conv, conv, "sess_w2", "completed", "q2", "a2"));
        List<PgMemoryManagementService.AtomVO> afterTurn2 = managementService.listAtoms("0", "500", null, null, "all", null);
        assertEquals(1, afterTurn2.stream().filter(a -> "active".equals(a.status())).count());
        assertEquals(1, afterTurn2.stream().filter(a -> "superseded".equals(a.status())).count());

        // 第 3 轮不触发，第 4 轮触发
        sessionStore.persistTerminal(conv, "sess_w3", "completed",
                List.of(new UserMessage("第三轮先随便聊聊偏好"), new AssistantMessage("好的")), List.of(), 0);
        pipeline.processTurn(new com.llmetor.dataagent.memory.spi.TurnRecord("0", "500", "router", conv, conv, "sess_w3", "completed", "q3", "a3"));
        assertEquals(1, managementService.listAtoms("0", "500", null, null, "active", null).size());

        sessionStore.persistTerminal(conv, "sess_w4", "completed",
                List.of(new UserMessage("第四轮以后填报优先看主体施工阶段"), new AssistantMessage("好的")), List.of(), 0);
        pipeline.processTurn(new com.llmetor.dataagent.memory.spi.TurnRecord("0", "500", "router", conv, conv, "sess_w4", "completed", "q4", "a4"));
        assertEquals(2, managementService.listAtoms("0", "500", null, null, "active", null).size());
    }

    @Test
    void saveAtomExplicitArchiveStoreSkipUpdateAndMaintenance() {
        // 冲突仲裁模型：候选含「二期」时返回 update 旧便签，否则 skip 命中的旧便签
        ChatModel conflictModel = prompt -> {
            String c = prompt.getContents();
            if (c.contains("冲突与去重仲裁器")) {
                String targetId = c.lines()
                        .filter(l -> l.startsWith("- id=") && l.contains("南三高速"))
                        .map(l -> l.substring(l.indexOf("id=") + 3, l.indexOf(" |")))
                        .findFirst().orElse("");
                if (c.contains("二期") && !targetId.isEmpty()) {
                    return resp("{\"action\":\"update\",\"targetId\":\"" + targetId
                            + "\",\"mergedContent\":\"老王一号统一指代南三高速公路二期项目\",\"sceneName\":\"项目简称映射\",\"reason\":\"用户改口\"}");
                }
                return resp("{\"action\":\"skip\",\"targetId\":\"" + targetId + "\",\"reason\":\"内容重复\"}");
            }
            if (c.contains("聚合整理为一份精炼的 L2 场景档案")) {
                return resp("{\"summary\":\"简称映射摘要\",\"contentMd\":\"### 项目简称映射\\n- 老王一号=南三高速\"}");
            }
            if (c.contains("用户长期画像")) {
                return resp("## 用户画像\n- 老王一号=南三高速");
            }
            return resp("{}");
        };
        DistillModelProvider mp = code -> Optional.of(
                new DistillModelProvider.ResolvedDistillModel("glm-5.3-flash", "GLM", conflictModel, null));
        MemoryDistillPipeline pipeline = new MemoryDistillPipeline(
                jdbc, props, toggleService, new MemoryResilientChatExecutor(mp, props), null, memoryPort, cache, false);
        memoryPort.setDistillPipeline(pipeline);

        MemoryScope scope = new MemoryScope("0", "600", "router", "conv_explicit", true);

        // 1. 首次显式存档：无相似旧便签 → store（无需冲突模型调用）
        SaveAtomResult r1 = memoryPort.saveAtom(scope, new SaveAtomRequest(
                "老王一号就是南三高速公路项目的简称", "episodic", "项目简称映射", "用户口头简称", 85, true, "explicit_tool", "conv_explicit", null));
        assertTrue(r1.saved());
        assertEquals("store", r1.action());
        assertNotNull(r1.atomId());
        assertTrue(r1.message().contains("已记住"));
        List<PgMemoryManagementService.AtomVO> active1 = managementService.listAtoms("0", "600", null, null, "active", null);
        assertEquals(1, active1.size());
        assertEquals("项目简称映射", active1.get(0).sceneName());
        // op_log 审计记录
        assertFalse(managementService.listOpLogs("0", "600", false, 50).isEmpty());

        // 2. 重复存档相同内容 → 冲突模型 skip，命中旧便签 ID，不产生新便签
        SaveAtomResult r2 = memoryPort.saveAtom(scope, new SaveAtomRequest(
                "老王一号就是南三高速公路项目的简称", "episodic", "项目简称映射", "", 85, true, "explicit_tool", "conv_explicit", null));
        assertTrue(r2.saved());
        assertEquals("skip", r2.action());
        assertEquals(r1.atomId(), r2.atomId());
        assertEquals(1, managementService.listAtoms("0", "600", null, null, "active", null).size());

        // 3. 改口存档 → 冲突模型 update，旧便签废止，新便签生效
        SaveAtomResult r3 = memoryPort.saveAtom(scope, new SaveAtomRequest(
                "老王一号现在统一指代南三高速二期项目", "episodic", "项目简称映射", "新口径", 85, true, "explicit_tool", "conv_explicit", null));
        assertTrue(r3.saved());
        assertEquals("update", r3.action());
        List<PgMemoryManagementService.AtomVO> all3 = managementService.listAtoms("0", "600", null, null, "all", null);
        assertEquals(2, all3.size());
        assertEquals(1, all3.stream().filter(a -> "active".equals(a.status())).count());
        assertEquals(1, all3.stream().filter(a -> "superseded".equals(a.status())).count());

        // 4. runConflictCheck=false 直接落库（不调用冲突模型）
        SaveAtomResult r4 = memoryPort.saveAtom(scope, new SaveAtomRequest(
                "汇报表格一律置顶且结论不超过三条", "instruction", "汇报偏好", "", 85, false, "manual_ui", null, null));
        assertEquals("store", r4.action());
        assertEquals(2, managementService.listAtoms("0", "600", null, null, "active", null).size());

        // 5. maintainSceneAndPersona 同步验证（模拟异步维护逻辑）：生成 L2 场景档案
        pipeline.maintainSceneAndPersona("0", "600", "global", "项目简称映射");
        assertTrue(memoryPort.readScene(new MemoryScope("0", "600", "router", "conv_other", true), "项目简称映射").isPresent());

        // 6. 热开关关闭 → disabled 且不落库
        toggleService.setUserEnabled("0", "600", false, "600");
        SaveAtomResult r5 = memoryPort.saveAtom(scope, new SaveAtomRequest(
                "关闭后再存一条偏好", "instruction", "通用偏好", "", 85, true, "explicit_tool", "conv_explicit", null));
        assertFalse(r5.saved());
        assertEquals("disabled", r5.action());
        assertEquals(3, managementService.listAtoms("0", "600", null, null, "all", null).size());
    }

    private static ChatResponse resp(String content) {
        return new ChatResponse(List.of(new Generation(new AssistantMessage(content))));
    }
}
