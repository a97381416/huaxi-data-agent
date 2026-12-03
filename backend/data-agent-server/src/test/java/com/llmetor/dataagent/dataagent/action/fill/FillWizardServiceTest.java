package com.llmetor.dataagent.dataagent.action.fill;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.llmetor.dataagent.auth.HuaxiAuthContext;
import com.llmetor.dataagent.auth.service.HuaxiAuthService;
import com.llmetor.dataagent.dataagent.action.ActionAuditLogger;
import com.llmetor.dataagent.dataagent.action.ConfirmTokenService;
import com.llmetor.dataagent.dataagent.action.FunctionPermissionChecker;
import com.llmetor.dataagent.dataagent.action.RestActionClient;
import com.llmetor.dataagent.dataagent.action.fill.FillEntityResolver.PhaseCandidate;
import com.llmetor.dataagent.dataagent.action.fill.FillEntityResolver.ProjectCandidate;
import com.llmetor.dataagent.dataagent.action.fill.FillEntityResolver.Resolution;
import com.llmetor.dataagent.dataagent.action.fill.FillEntityResolver.ResolveStep;
import com.llmetor.dataagent.dataagent.action.fill.FillEntityResolver.SubStageCandidate;
import com.llmetor.dataagent.dataagent.file.FileParserService;
import com.llmetor.dataagent.dataagent.hitl.DecisionAwaitRegistry;
import com.llmetor.dataagent.dataagent.hitl.DecisionModels.*;
import com.llmetor.dataagent.dataagent.hitl.DecisionService;
import com.llmetor.dataagent.dataagent.hitl.HitlProperties;
import com.llmetor.dataagent.dataagent.model.ChatModelManager;
import com.llmetor.miniagentx.agent.ToolExecutionContext;
import com.llmetor.miniagentx.model.AgentStreamEvent;
import com.llmetor.miniagentx.model.RunnableParams;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.model.Generation;
import org.springframework.ai.chat.prompt.Prompt;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.test.web.client.MockRestServiceServer;
import org.springframework.web.client.RestClient;
import org.springframework.web.server.ResponseStatusException;

import javax.sql.DataSource;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static com.llmetor.dataagent.dataagent.hitl.DecisionModels.*;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.client.ExpectedCount.once;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.method;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.requestTo;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withGatewayTimeout;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withSuccess;

/**
 * 资料填报向导 M1/M2 核心单测：覆盖 TC-1.1 / TC-2.1 / TC-3.1 / TC-4.1 及越权 403、超时不重试门禁。
 */
class FillWizardServiceTest {

    private final ObjectMapper mapper = new ObjectMapper();
    private JdbcTemplate jdbc;
    private DecisionService decisionService;
    private ActionAuditLogger auditLogger;
    private FunctionPermissionChecker permissionChecker;
    private MockRestServiceServer mockServer;
    private RestActionClient restActionClient;
    private FillWizardService wizardService;
    private FillSummaryPolishService summaryPolishService;
    private FillWizardController wizardController;
    private PrefillFillFormTool prefillTool;
    private ChatModel mockChatModel;

    @BeforeEach
    void setUp() {
        DriverManagerDataSource ds = new DriverManagerDataSource();
        ds.setDriverClassName("org.h2.Driver");
        ds.setUrl("jdbc:h2:mem:fill_wizard_" + System.nanoTime() + ";MODE=PostgreSQL;DB_CLOSE_DELAY=-1");
        jdbc = new JdbcTemplate(ds);

        HitlProperties props = new HitlProperties();
        props.setInlineAwaitSeconds(5);
        DecisionAwaitRegistry registry = new DecisionAwaitRegistry();
        registry.start();
        decisionService = new DecisionService(ds, mapper, new ConfirmTokenService(300), props, registry);
        auditLogger = new ActionAuditLogger(ds);

        permissionChecker = mock(FunctionPermissionChecker.class);
        when(permissionChecker.checkPermission(anyLong(), anyString())).thenReturn(null);

        RestClient.Builder builder = RestClient.builder();
        mockServer = MockRestServiceServer.bindTo(builder).build();
        restActionClient = new RestActionClient(builder, "http://127.0.0.1:9031/admin-api", 0);

        FillContextSupport contextSupport = new FillContextSupport(restActionClient);
        FillPatchMerger patchMerger = new FillPatchMerger();
        FillPanelSupport panelSupport = new FillPanelSupport();
        wizardService = new FillWizardService(
                restActionClient, contextSupport, patchMerger, panelSupport,
                permissionChecker, auditLogger, decisionService);
        mockChatModel = mock(ChatModel.class);
        ChatModelManager chatModelManager = mock(ChatModelManager.class);
        when(chatModelManager.resolve(any(), any())).thenReturn(mockChatModel);
        @SuppressWarnings("unchecked")
        ObjectProvider<ChatModel> chatModelProvider = mock(ObjectProvider.class);
        when(chatModelProvider.getIfAvailable()).thenReturn(mockChatModel);
        summaryPolishService = new FillSummaryPolishService(
                new FileParserService(), null, chatModelManager, chatModelProvider, mapper);
        HuaxiAuthService authService = mock(HuaxiAuthService.class);
        wizardController = new FillWizardController(wizardService, summaryPolishService, decisionService, authService);
        prefillTool = new PrefillFillFormTool(decisionService, mapper);
    }

    @AfterEach
    void tearDown() {
        HuaxiAuthContext.clear();
        ToolExecutionContext.clear();
    }

    // ── TC-1.1：FillEntityResolver 三要素解析 ──────────────────────────────────

    @Test
    @DisplayName("TC-1.1：三要素全唯一命中→SKIP_CARD；单项目→STEP_PHASE；多项目歧义→STEP_PROJECT仅列候选")
    void tc1_1_entityResolver() {
        List<ProjectCandidate> projects = List.of(
                new ProjectCandidate("P1", "华西科研中心", "HX-2024-007", "房建", 12, false),
                new ProjectCandidate("P2", "华西二期综合楼", "HX-2024-001", "房建", 45, false),
                new ProjectCandidate("P3", "机场跑道工程", "JC-2025-001", "市政", 10, false)
        );
        List<PhaseCandidate> p1Phases = List.of(
                new PhaseCandidate("PH1", "竣工结算阶段", "PH01", 1, 5, false, List.of(
                        new SubStageCandidate("S1", "外部结算", "100001", "PH1", "竣工结算阶段", 1, 5, false, false),
                        new SubStageCandidate("S2", "内部结算", "100002", "PH1", "竣工结算阶段", 0, 3, false, false)
                ))
        );

        // 1. 三要素全唯一命中 → SKIP_CARD
        Resolution skip = FillEntityResolver.resolveFromData(
                "华西科研中心", "竣工结算", "外部结算", projects, pid -> p1Phases);
        assertThat(skip.step()).isEqualTo(ResolveStep.SKIP_CARD);
        assertThat(skip.project().projectId()).isEqualTo("P1");
        assertThat(skip.subStage().subStageId()).isEqualTo("S1");

        // 2. 单项目命中未传阶段 → STEP_PHASE
        Resolution singleProject = FillEntityResolver.resolveFromData(
                "机场跑道", null, null, projects, pid -> p1Phases);
        assertThat(singleProject.step()).isEqualTo(ResolveStep.STEP_PHASE);
        assertThat(singleProject.project().projectId()).isEqualTo("P3");

        // 3. 多项目歧义 → STEP_PROJECT 且仅列命中候选（不含机场跑道工程）
        Resolution ambiguous = FillEntityResolver.resolveFromData(
                "华西", null, null, projects, pid -> p1Phases);
        assertThat(ambiguous.step()).isEqualTo(ResolveStep.STEP_PROJECT);
        assertThat(ambiguous.projectCandidates()).extracting(ProjectCandidate::projectId)
                .containsExactly("P1", "P2");
    }

    // ── TC-2.1：节点卡必填达标与 canSubmitReview 状态机 ──────────────────────

    @Test
    @DisplayName("TC-2.1：全部未填或阻塞时 canSubmitReview=false；至少完成一个节点/类别填报即可提审")
    void tc2_1_nodeCardCanSubmitReview() {
        FillContextSupport.ProjectRef proj = new FillContextSupport.ProjectRef("P1", "华西科研中心", "HX-007", "房建", false, null);
        FillContextSupport.PhaseTarget phase = new FillContextSupport.PhaseTarget("P1", "S1", "100001", "外部结算", "竣工结算");
        List<ObjectNode> nodes = List.of(
                nodeConfig("N1", "过程性资料", true, "工程结算书", "审计报告"),
                nodeConfig("N2", "选填补充", false, "补充说明")
        );

        // 情况 A：全部仍为 -1 或已取得缺主文件（totalDone == 0） → false
        List<ObjectNode> rowsEmpty = List.of(
                row("N1", "工程结算书", 0, "", "", "待补文件"),
                row("N1", "审计报告", -1, "", "", ""),
                row("N2", "补充说明", -1, "", "", "")
        );
        Map<String, Object> resA = FillWizardService.buildNodeCardDataFromRows(
                proj, phase, nodes, rowsEmpty, true, "L1", "DOC-1", 0, false, null);
        assertThat(resA.get("canSubmitReview")).isEqualTo(false);

        // 情况 B：只完成了部分节点（N1 已填 1 项，其余待填） → true
        List<ObjectNode> rowsPartial = List.of(
                row("N1", "工程结算书", 0, "/f/1.pdf", "1.pdf", "已上传结算书"),
                row("N1", "审计报告", -1, "", "", ""),
                row("N2", "补充说明", -1, "", "", "")
        );
        Map<String, Object> resB = FillWizardService.buildNodeCardDataFromRows(
                proj, phase, nodes, rowsPartial, true, "L1", "DOC-1", 0, false, null);
        assertThat(resB.get("canSubmitReview")).isEqualTo(true);

        // 情况 C：所有必填节点达标（选填未填） → true
        List<ObjectNode> rowsReady = List.of(
                row("N1", "工程结算书", 0, "/f/1.pdf", "1.pdf", "已上传结算书"),
                row("N1", "审计报告", 2, "", "", "本项目不涉及"),
                row("N2", "补充说明", -1, "", "", "")
        );
        Map<String, Object> resC = FillWizardService.buildNodeCardDataFromRows(
                proj, phase, nodes, rowsReady, true, "L1", "DOC-1", 0, false, null);
        assertThat(resC.get("canSubmitReview")).isEqualTo(true);
    }

    // ── TC-3.1：锁定行拦截 / 非白名单拦截 / 已取得缺文件带warning暂存 / commandId幂等 ──

    @Test
    @DisplayName("TC-3.1：锁定行被拒、非白名单字段被拒、已取得无文件带warning暂存、重复commandId幂等不重调主后端")
    void tc3_1_submitFormGuardsAndIdempotency() throws Exception {
        CreateResult created = decisionService.createOrAutoApprove(new CreateDecisionRequest(
                "conv-f-1", "conv-f-1", "tc-1", "declarant-fill", 1001L,
                TYPE_FILL_FORM, OpenFillFormTool.TOOL_NAME, null, null, false,
                "资料节点填报", "过程性资料", List.of(), "填报过程性资料",
                Map.of("nodeId", "N1", "entries", List.of()), "h1", null));
        String decId = created.entity().decisionId();

        // 1. 非白名单字段（auditStatus）被拒
        stubContextCalls("1001", "2001", "N1", false);
        FillWizardService.SubmitFormRequest badFieldReq = new FillWizardService.SubmitFormRequest(
                decId, "cmd-bad-field", 1, "1001", "2001", "N1",
                List.of(Map.of("entryKey", "N1|C1|工程结算书", "category", "工程结算书",
                        "notApplicable", 2, "summary", "无", "auditStatus", 2)));
        assertThatThrownBy(() -> wizardService.submitForm(1001L, "张三", "127.0.0.1", "tok", 0L, badFieldReq))
                .isInstanceOf(ResponseStatusException.class)
                .hasMessageContaining("auditStatus");
        mockServer.verify();

        // 2. 锁定行（auditStatus=2）被拒
        mockServer.reset();
        stubContextCallsWithLockedDraft("1001", "2001", "N1");
        FillWizardService.SubmitFormRequest lockedReq = new FillWizardService.SubmitFormRequest(
                decId, "cmd-locked", 1, "1001", "2001", "N1",
                List.of(Map.of("entryKey", "9001", "id", "9001", "category", "工程结算书",
                        "notApplicable", 2, "summary", "企图篡改锁定行")));
        assertThatThrownBy(() -> wizardService.submitForm(1001L, "张三", "127.0.0.1", "tok", 0L, lockedReq))
                .isInstanceOf(ResponseStatusException.class)
                .hasMessageContaining("已通过审核");
        mockServer.verify();

        // 3. notApplicable=0 无文件允许暂存并返回 warning + 写 action_log + 重复 commandId 幂等不重复调主后端
        mockServer.reset();
        stubContextCalls("1001", "2001", "N1", false);
        mockServer.expect(once(), requestTo("http://127.0.0.1:9031/admin-api/doc/ledger/create"))
                .andExpect(method(HttpMethod.POST))
                .andRespond(withSuccess("{\"code\":0,\"data\":888001}", MediaType.APPLICATION_JSON));
        mockServer.expect(once(), requestTo("http://127.0.0.1:9031/admin-api/doc/ledger/get?id=888001"))
                .andExpect(method(HttpMethod.GET))
                .andRespond(withSuccess("{\"code\":0,\"data\":{\"id\":888001,\"docNumber\":\"DOC-TEST-01\",\"status\":0,\"nodeGroups\":[]}}",
                        MediaType.APPLICATION_JSON));

        FillWizardService.SubmitFormRequest okReq = new FillWizardService.SubmitFormRequest(
                decId, "cmd-ok-1", 1, "1001", "2001", "N1",
                List.of(Map.of("entryKey", "N1|C1|工程结算书", "category", "工程结算书",
                        "notApplicable", 0, "fileUrl", "", "fileName", "", "summary", "待补扫面件")));
        DecideResponse first = wizardService.submitForm(1001L, "张三", "127.0.0.1", "tok", 0L, okReq);
        mockServer.verify();
        assertThat(first.status()).isEqualTo(STATUS_ANSWERED);

        // 验证 action_log 留痕 + decision_id 关联
        Integer logCount = jdbc.queryForObject(
                "SELECT COUNT(*) FROM agentx_action_log WHERE decision_id = ? AND tool = 'fillFormSubmit' AND success = 1",
                Integer.class, decId);
        assertThat(logCount).isEqualTo(1);
        assertThat(first.decision().answerJson().toString()).contains("已取得但尚未上传文件");

        // 重复 commandId：mockServer 已无预期请求，若重调主后端会直接抛错；断言返回相同结果
        DecideResponse replay = wizardService.submitForm(1001L, "张三", "127.0.0.1", "tok", 0L, okReq);
        assertThat(replay.decisionId()).isEqualTo(decId);
        assertThat(replay.status()).isEqualTo(STATUS_ANSWERED);
    }

    @Test
    @DisplayName("门禁：主后端暂存超时(504)严禁自动重试、记 success=0 审计、决策单保持 PENDING")
    void submitTimeout_doesNotRetry_andKeepsDecisionPending() {
        CreateResult created = decisionService.createOrAutoApprove(new CreateDecisionRequest(
                "conv-f-timeout", "conv-f-timeout", "tc-2", "declarant-fill", 1001L,
                TYPE_FILL_FORM, OpenFillFormTool.TOOL_NAME, null, null, false,
                "资料节点填报", "过程性资料", List.of(), "填报过程性资料",
                Map.of("nodeId", "N1", "entries", List.of()), "h1", null));
        String decId = created.entity().decisionId();

        stubContextCalls("1001", "2001", "N1", false);
        mockServer.expect(once(), requestTo("http://127.0.0.1:9031/admin-api/doc/ledger/create"))
                .andExpect(method(HttpMethod.POST))
                .andRespond(withGatewayTimeout());

        FillWizardService.SubmitFormRequest req = new FillWizardService.SubmitFormRequest(
                decId, "cmd-to-1", 1, "1001", "2001", "N1",
                List.of(Map.of("entryKey", "N1|C1|工程结算书", "category", "工程结算书",
                        "notApplicable", 2, "summary", "本项目不涉及")));

        assertThatThrownBy(() -> wizardService.submitForm(1001L, "张三", "127.0.0.1", "tok", 0L, req))
                .isInstanceOf(ResponseStatusException.class)
                .extracting(e -> ((ResponseStatusException) e).getStatusCode())
                .isEqualTo(HttpStatus.GATEWAY_TIMEOUT);
        mockServer.verify();

        DecisionEntity after = decisionService.findById(decId);
        assertThat(after.status()).isEqualTo(STATUS_PENDING);
        Integer failLog = jdbc.queryForObject(
                "SELECT COUNT(*) FROM agentx_action_log WHERE decision_id = ? AND success = 0",
                Integer.class, decId);
        assertThat(failLog).isEqualTo(1);
    }

    @Test
    @DisplayName("安全门禁：越权用户访问 /api/fill/* 返回 403 Forbidden")
    void unauthorizedRole_returns403() {
        when(permissionChecker.checkPermission(2002L, ListFillNodesTool.PERMISSION))
                .thenReturn("无权限：缺少 doc:project:file:fill");
        HuaxiAuthContext.set(2002L, 0L, "tok-2002");

        assertThatThrownBy(() -> wizardController.locatorProjects(true, "c1", null))
                .isInstanceOf(ResponseStatusException.class)
                .extracting(e -> ((ResponseStatusException) e).getStatusCode())
                .isEqualTo(HttpStatus.FORBIDDEN);
    }

    // ── TC-4.1：表单打开期间协同预填与 TakeOver 保护 ─────────────────────────

    @Test
    @DisplayName("TC-4.1：prefill_fill_form 推送 FILL_FORM_PREFILL 且不触发 SUPERSEDED；无关话题未命中预填才置 SUPERSEDED")
    void tc4_1_prefillAndTakeoverWatch() {
        List<Map<String, Object>> entries = List.of(
                Map.of("entryKey", "k1", "category", "工程结算书", "notApplicable", -1, "locked", false),
                Map.of("entryKey", "k2", "category", "争议处理记录", "notApplicable", -1, "locked", false)
        );
        CreateResult created = decisionService.createOrAutoApprove(new CreateDecisionRequest(
                "conv-prefill-1", "conv-prefill-1", "tc-p", "declarant-fill", 1001L,
                TYPE_FILL_FORM, OpenFillFormTool.TOOL_NAME, null, null, false,
                "资料节点填报", "过程性资料", List.of(), "填报过程性资料",
                Map.of("projectName", "华西科研中心", "subStageName", "外部结算", "nodeName", "过程性资料", "entries", entries),
                "hp1", null));
        String decId = created.entity().decisionId();

        List<AgentStreamEvent> emitted = new ArrayList<>();
        ToolExecutionContext.set(RunnableParams.builder().conversationId("conv-prefill-1").build(),
                "conv-prefill-1", "tc-p2", emitted::add);

        decisionService.beginTurnPrefillWatch(decId);
        // 仅取代非 FILL_FORM 旧单
        assertThat(decisionService.markSupersededExceptFillForm("conv-prefill-1", 1001L)).isEmpty();
        assertThat(decisionService.findById(decId).status()).isEqualTo(STATUS_PENDING);

        String out = prefillTool.prefillFillForm(
                decId,
                List.of(
                        new PrefillFillFormTool.PrefillPatch("2", "notApplicable", "不涉及"),
                        new PrefillFillFormTool.PrefillPatch("争议处理记录", "summary", "本项目无争议事项")
                ),
                "无争议", "1001", "conv-prefill-1");
        assertThat(out).contains("已向当前填报表单推送");
        assertThat(emitted).hasSize(1);
        assertThat(emitted.get(0).getType()).isEqualTo(AgentStreamEvent.Type.FILL_FORM_PREFILL);
        assertThat(decisionService.finishTurnPrefillWatch(decId)).isTrue();
        assertThat(decisionService.findById(decId).status()).isEqualTo(STATUS_PENDING);

        // 无关话题未触发 prefill → 置 SUPERSEDED
        decisionService.beginTurnPrefillWatch(decId);
        assertThat(decisionService.finishTurnPrefillWatch(decId)).isFalse();
        HitlCardPayload withdrawn = decisionService.markDecisionSuperseded(decId, 1001L);
        assertThat(withdrawn).isNotNull();
        assertThat(withdrawn.status()).isEqualTo(STATUS_SUPERSEDED);
    }

    @Test
    @DisplayName("摘要润色：解析文档并调用默认LLM替换模板占位符，自动剥离think标签；异常或含XX时降级兜底")
    void polishSummary_extractsAndPolishesWithFallback() {
        HuaxiAuthContext.set(1001L, 0L, "tok-1001");
        MockMultipartFile txtFile = new MockMultipartFile(
                "file",
                "立项批复-华西二期.txt",
                "text/plain",
                "2026年5月18日，成都市发改委（成发改审批〔2026〕88号）批复同意华西二期综合楼项目立项，估算总投资1.25亿元。".getBytes(StandardCharsets.UTF_8)
        );
        when(mockChatModel.call(any(Prompt.class))).thenReturn(new ChatResponse(List.of(
                new Generation(new AssistantMessage("<think>分析文件...</think>2026年5月18日获成都市发改委批复（成发改审批〔2026〕88号），同意华西二期综合楼项目立项，估算总投资1.25亿元。"))
        )));

        var resp = wizardController.polishSummary(
                txtFile, "立项批复", "非产业投资类项目", "华西二期综合楼",
                "X年X月X日，集团公司XX号批复同意XXX事宜。", "c1", null);
        assertThat(resp.getData()).containsEntry("source", "llm");
        assertThat(String.valueOf(resp.getData().get("summary")))
                .doesNotContain("<think>")
                .doesNotContain("XX")
                .contains("成都市发改委");

        // 2. 若模型异常，自动降级为可用兜底摘要（无 XX 占位符）
        when(mockChatModel.call(any(Prompt.class))).thenThrow(new RuntimeException("LLM timeout"));
        var fallbackResp = wizardController.polishSummary(
                txtFile, "立项批复", "非产业投资类项目", "华西二期综合楼",
                "X年X月X日，集团公司XX号批复同意XXX事宜。", "c1", null);
        assertThat(fallbackResp.getData()).containsEntry("source", "fallback");
        assertThat(String.valueOf(fallbackResp.getData().get("summary")))
                .doesNotContain("XXXX")
                .contains("立项批复");
    }

    // ── 辅助方法 ──────────────────────────────────────────────────────────────

    private ObjectNode nodeConfig(String nodeId, String name, boolean required, String... cats) {
        ObjectNode n = mapper.createObjectNode();
        n.put("nodeId", nodeId);
        n.put("nodeCode", nodeId);
        n.put("nodeName", name);
        n.put("required", required);
        ArrayNode arr = n.putArray("presetCategories");
        for (int i = 0; i < cats.length; i++) {
            ObjectNode c = arr.addObject();
            c.put("code", "C" + (i + 1));
            c.put("name", cats[i]);
            c.put("summary", "");
        }
        return n;
    }

    private ObjectNode row(String nodeId, String cat, int notApp, String fileUrl, String fileName, String summary) {
        ObjectNode r = mapper.createObjectNode();
        r.put("nodeId", nodeId);
        r.put("category", cat);
        r.put("categoryCode", "C1");
        r.put("source", 0);
        r.put("notApplicable", notApp);
        r.put("fileUrl", fileUrl);
        r.put("fileName", fileName);
        r.put("summary", summary);
        r.put("auditStatus", 0);
        return r;
    }

    private void stubContextCalls(String projectId, String phaseId, String nodeId, boolean hasDraft) {
        mockServer.expect(once(), requestTo("http://127.0.0.1:9031/admin-api/doc/workbench/my-projects?pageSize=99"))
                .andExpect(method(HttpMethod.GET))
                .andRespond(withSuccess("{\"code\":0,\"data\":{\"list\":[{\"projectId\":" + projectId
                        + ",\"projectName\":\"华西科研中心\",\"projectCode\":\"HX-007\"}]}}", MediaType.APPLICATION_JSON));
        mockServer.expect(once(), requestTo("http://127.0.0.1:9031/admin-api/doc/ledger/resolve-phase?phaseCode=" + phaseId))
                .andExpect(method(HttpMethod.GET))
                .andRespond(withSuccess("{\"code\":0,\"data\":{\"phaseId\":" + phaseId
                        + ",\"phaseCode\":\"100001\",\"phaseName\":\"外部结算\"}}", MediaType.APPLICATION_JSON));
        mockServer.expect(once(), requestTo("http://127.0.0.1:9031/admin-api/doc/project/detail?projectId=" + projectId))
                .andExpect(method(HttpMethod.GET))
                .andRespond(withSuccess("{\"code\":0,\"data\":{\"majorPhases\":[{\"phaseId\":3001,\"phaseName\":\"竣工结算\"}]}}", MediaType.APPLICATION_JSON));
        mockServer.expect(once(), requestTo("http://127.0.0.1:9031/admin-api/doc/project/phase-children?projectId=" + projectId + "&majorPhaseId=3001"))
                .andExpect(method(HttpMethod.GET))
                .andRespond(withSuccess("{\"code\":0,\"data\":{\"list\":[{\"id\":" + phaseId + ",\"code\":\"100001\",\"name\":\"外部结算\"}]}}", MediaType.APPLICATION_JSON));
        mockServer.expect(once(), requestTo("http://127.0.0.1:9031/admin-api/doc/ledger/get-nodes?phaseId=" + phaseId))
                .andExpect(method(HttpMethod.GET))
                .andRespond(withSuccess("{\"code\":0,\"data\":[{\"nodeId\":\"" + nodeId + "\",\"nodeCode\":\"" + nodeId
                        + "\",\"nodeName\":\"过程性资料\",\"required\":true,\"presetCategories\":[{\"code\":\"C1\",\"name\":\"工程结算书\",\"summary\":\"\"}]}]}",
                        MediaType.APPLICATION_JSON));
        if (!hasDraft) {
            mockServer.expect(once(), requestTo("http://127.0.0.1:9031/admin-api/doc/ledger/get-draft?phaseId=" + phaseId + "&projectId=" + projectId))
                    .andExpect(method(HttpMethod.GET))
                    .andRespond(withSuccess("{\"code\":0,\"data\":null}", MediaType.APPLICATION_JSON));
        }
    }

    private void stubContextCallsWithLockedDraft(String projectId, String phaseId, String nodeId) {
        stubContextCalls(projectId, phaseId, nodeId, true);
        mockServer.expect(once(), requestTo("http://127.0.0.1:9031/admin-api/doc/ledger/get-draft?phaseId=" + phaseId + "&projectId=" + projectId))
                .andExpect(method(HttpMethod.GET))
                .andRespond(withSuccess("{\"code\":0,\"data\":888001}", MediaType.APPLICATION_JSON));
        mockServer.expect(once(), requestTo("http://127.0.0.1:9031/admin-api/doc/ledger/get?id=888001"))
                .andExpect(method(HttpMethod.GET))
                .andRespond(withSuccess("{\"code\":0,\"data\":{\"id\":888001,\"docNumber\":\"DOC-LOCK-01\",\"status\":0,"
                        + "\"nodeGroups\":[{\"nodeId\":\"" + nodeId + "\",\"nodeName\":\"过程性资料\",\"fileEntries\":["
                        + "{\"id\":9001,\"nodeId\":\"" + nodeId + "\",\"category\":\"工程结算书\",\"categoryCode\":\"C1\","
                        + "\"notApplicable\":0,\"fileUrl\":\"/f/a.pdf\",\"fileName\":\"a.pdf\",\"summary\":\"已审\",\"auditStatus\":2}"
                        + "]}]}}", MediaType.APPLICATION_JSON));
    }
}
