package com.llmetor.dataagent.dataagent.action.fill;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.llmetor.dataagent.dataagent.action.ConfirmTokenService;
import com.llmetor.dataagent.dataagent.action.FunctionPermissionChecker;
import com.llmetor.dataagent.dataagent.hitl.DecisionAwaitRegistry;
import com.llmetor.dataagent.dataagent.hitl.DecisionModels.*;
import com.llmetor.dataagent.dataagent.hitl.DecisionService;
import com.llmetor.dataagent.dataagent.hitl.HitlProperties;
import com.llmetor.miniagentx.agent.ToolExecutionContext;
import com.llmetor.miniagentx.interrupt.HitlParkException;
import com.llmetor.miniagentx.model.AgentStreamEvent;
import com.llmetor.miniagentx.model.RunnableParams;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static com.llmetor.dataagent.dataagent.hitl.DecisionModels.*;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowable;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * 回归：表单挂起期对话协同轮次内，AI 回复再次调用填报工具（open_fill_locator / open_fill_form）
 * 不得把用户正在填写的 FILL_FORM 待决单顶成 SUPERSEDED（与 TakeOver 的
 * markSupersededExceptFillForm 保活语义对齐）。
 *
 * <p>修复前：openFillForm 内部的 supersedePendingFillWizard 会把 watched FILL_FORM 一并置
 * SUPERSEDED，本用例第一条断言即失败；修复后该单保持 PENDING。</p>
 */
class OpenFillFormPrefillProtectionTest {

    private static final String CONV = "conv-collab-1";
    private static final long UID = 1001L;

    private final ObjectMapper mapper = new ObjectMapper();
    private JdbcTemplate jdbc;
    private DecisionService decisionService;
    private FillWizardService fillWizardService;
    private OpenFillFormTool openFillFormTool;
    private final List<AgentStreamEvent> emitted = new ArrayList<>();

    @BeforeEach
    void setUp() {
        DriverManagerDataSource ds = new DriverManagerDataSource();
        ds.setDriverClassName("org.h2.Driver");
        ds.setUrl("jdbc:h2:mem:fill_watch_" + System.nanoTime() + ";MODE=PostgreSQL;DB_CLOSE_DELAY=-1");
        jdbc = new JdbcTemplate(ds);

        HitlProperties props = new HitlProperties();
        // 工具内联等待压缩到 1s（registerAndAwait 最小粒度即 1s），避免用例长时间阻塞
        props.setInlineAwaitSeconds(1);
        DecisionAwaitRegistry registry = new DecisionAwaitRegistry();
        registry.start();
        decisionService = new DecisionService(ds, mapper, new ConfirmTokenService(300), props, registry);

        FunctionPermissionChecker permissionChecker = mock(FunctionPermissionChecker.class);
        when(permissionChecker.checkPermission(anyLong(), anyString())).thenReturn(null);
        fillWizardService = mock(FillWizardService.class);
        when(fillWizardService.buildNodeCardData(any())).thenReturn(Map.of("nodes", List.of()));
        openFillFormTool = new OpenFillFormTool(permissionChecker, fillWizardService,
                new FillNodeSelectionCache(7200L), decisionService);

        ToolExecutionContext.set(RunnableParams.builder().conversationId(CONV).build(),
                CONV, "tc-collab", emitted::add);
    }

    @AfterEach
    void tearDown() {
        ToolExecutionContext.clear();
    }

    @Test
    @DisplayName("协同轮次再次 open_fill_form：watch 保护的挂起 FILL_FORM 保持 PENDING，不被顶成 SUPERSEDED")
    void collabTurnReopenFillWizard_keepsWatchedPendingFillForm() {
        String watchedId = createPendingFillForm(CONV, "过程性资料", "h-watch");

        // 模拟 AgentController：带新消息的协同轮次探测到活跃 FILL_FORM → 开启本轮 prefill watch
        decisionService.beginTurnPrefillWatch(watchedId);

        // 模拟 AI 协同回复内再次执行填报向导动作（节点卡模式，无需 nodeId）
        stubFillContext();
        Throwable thrown = catchThrowable(() -> openFillFormTool.openFillForm(
                "P1", "S1", null, String.valueOf(UID), "tok", null, CONV));

        // 修复前：watched FILL_FORM 被 supersedePendingFillWizard 置 SUPERSEDED，此处失败
        assertThat(decisionService.findById(watchedId).status()).isEqualTo(STATUS_PENDING);
        assertThat(thrown).isInstanceOf(HitlParkException.class);
        HitlParkException parked = (HitlParkException) thrown;
        // 新开的向导卡照常建单挂起，且不得向 watched 单推送 HITL_WITHDRAWN
        assertThat(parked.getDecisionId()).isNotEqualTo(watchedId);
        assertThat(decisionService.findById(parked.getDecisionId()).status()).isEqualTo(STATUS_PENDING);
        assertThat(emitted).noneMatch(evt -> evt.getType() == AgentStreamEvent.Type.HITL_WITHDRAWN
                && watchedId.equals(evt.getDecisionId()));

        // 非协同轮次：watch 结束后（finishTurnPrefillWatch）残留清理行为保持不变
        decisionService.finishTurnPrefillWatch(watchedId);
        List<HitlCardPayload> superseded = decisionService.supersedePendingFillWizard(CONV, UID);
        assertThat(superseded).extracting(HitlCardPayload::decisionId)
                .containsExactlyInAnyOrder(watchedId, parked.getDecisionId());
        assertThat(decisionService.findById(watchedId).status()).isEqualTo(STATUS_SUPERSEDED);
        assertThat(decisionService.findById(parked.getDecisionId()).status()).isEqualTo(STATUS_SUPERSEDED);
    }

    @Test
    @DisplayName("watch 保护只作用于被 watch 的单：同会话其他残留 FILL_FORM 仍被清理并推送撤回")
    void watchProtectsOnlyWatchedDecision() {
        String watchedId = createPendingFillForm(CONV, "过程性资料", "h-k1");
        String staleId = createPendingFillForm(CONV, "补充说明", "h-k2");

        decisionService.beginTurnPrefillWatch(watchedId);
        List<HitlCardPayload> superseded = decisionService.supersedePendingFillWizard(CONV, UID);

        assertThat(superseded).extracting(HitlCardPayload::decisionId).containsExactly(staleId);
        assertThat(decisionService.findById(watchedId).status()).isEqualTo(STATUS_PENDING);
        assertThat(decisionService.findById(staleId).status()).isEqualTo(STATUS_SUPERSEDED);
        assertThat(emitted).anyMatch(evt -> evt.getType() == AgentStreamEvent.Type.HITL_WITHDRAWN
                && staleId.equals(evt.getDecisionId()));

        // 摘除 watch 后恢复正常清理
        decisionService.finishTurnPrefillWatch(watchedId);
        assertThat(decisionService.supersedePendingFillWizard(CONV, UID))
                .extracting(HitlCardPayload::decisionId).containsExactly(watchedId);
        assertThat(decisionService.findById(watchedId).status()).isEqualTo(STATUS_SUPERSEDED);
    }

    // ── 辅助方法 ──────────────────────────────────────────────────────────────

    private String createPendingFillForm(String conversationId, String nodeName, String hash) {
        CreateResult created = decisionService.createOrAutoApprove(new CreateDecisionRequest(
                conversationId, conversationId, "tc-init", "declarant-fill", UID,
                TYPE_FILL_FORM, OpenFillFormTool.TOOL_NAME, null, null, false,
                "资料节点填报", nodeName, List.of(), "填报" + nodeName,
                java.util.Map.of("nodeName", nodeName, "entries", List.of()), hash, null));
        return created.entity().decisionId();
    }

    private void stubFillContext() {
        FillContextSupport.FillContext ctx = new FillContextSupport.FillContext(
                new FillContextSupport.ProjectRef("P1", "华西科研中心", "HX-007", "房建", null, null),
                new FillContextSupport.PhaseTarget("P1", "S1", "100001", "外部结算", "竣工结算"),
                List.of(), null, null);
        when(fillWizardService.loadFillContext(any(), any(), any(), any())).thenReturn(ctx);
    }
}
