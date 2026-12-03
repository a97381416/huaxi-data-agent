package com.llmetor.dataagent.dataagent.controller;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.llmetor.dataagent.auth.service.HuaxiAuthService;
import com.llmetor.dataagent.dataagent.agent.DodoAgent;
import com.llmetor.dataagent.dataagent.dto.ChatRequest;
import com.llmetor.dataagent.dataagent.hitl.DecisionService;
import com.llmetor.dataagent.dataagent.model.ChatModelManager;
import com.llmetor.dataagent.dataagent.session.UiBlockStore;
import com.llmetor.dataagent.dataagent.skill.SkillManager;
import com.llmetor.dataagent.dataagent.stream.LiveStreamRegistry;
import com.llmetor.miniagentx.model.AgentStreamEvent;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import reactor.core.publisher.Flux;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 覆盖两项修复回归：
 * 1) compactUiBlocks 对同轮重复待审列表卡去重、同轮出现详情卡时抑制中间列表卡；
 * 2) 手动中断后用户发非空新消息走全新 stream 并丢弃旧快照，仅空发送才走 resumeStream。
 */
class AgentControllerUiBlockAndResumeTest {

    private DodoAgent dodoAgent;
    private HuaxiAuthService authService;
    private LiveStreamRegistry liveStreams;
    private DecisionService decisionService;
    private UiBlockStore uiBlockStore;
    private AgentController controller;

    @BeforeEach
    void setUp() {
        dodoAgent = mock(DodoAgent.class);
        authService = mock(HuaxiAuthService.class);
        liveStreams = mock(LiveStreamRegistry.class);
        SkillManager skillManager = mock(SkillManager.class);
        ChatModelManager chatModelManager = mock(ChatModelManager.class);
        decisionService = mock(DecisionService.class);
        uiBlockStore = mock(UiBlockStore.class);

        when(authService.getCurrentUserIdOrNull()).thenReturn(1L);
        when(liveStreams.isActive("conv-1")).thenReturn(false);
        when(liveStreams.register(eq("conv-1"), eq(1L), any())).thenReturn(Flux.empty());

        controller = new AgentController(
                dodoAgent, authService, liveStreams, skillManager, chatModelManager,
                new ObjectMapper(), decisionService, uiBlockStore);
    }

    @Test
    void compactUiBlocks_dedupesTodoListAndSuppressesWhenDetailExists() {
        var todo1 = new UiBlockStore.Buffered("REVIEW_TODO_LIST", Map.of("n", 1), "listReviewTasks", "c1", "s1");
        var todo2 = new UiBlockStore.Buffered("REVIEW_TODO_LIST", Map.of("n", 2), "listReviewTasks", "c2", "s1");
        var onlyTodo = AgentController.compactUiBlocks(List.of(todo1, todo2));
        assertEquals(1, onlyTodo.size());
        assertEquals("c2", onlyTodo.get(0).toolCallId());

        var detail1 = new UiBlockStore.Buffered("REVIEW_DETAIL", Map.of("taskId", "1001", "v", 1), "getReviewDetail", "c3", "s1");
        var detail2 = new UiBlockStore.Buffered("REVIEW_DETAIL", Map.of("taskId", "1001", "v", 2), "getReviewDetail", "c4", "s1");
        var withDetail = AgentController.compactUiBlocks(List.of(todo1, todo2, detail1, detail2));
        assertEquals(1, withDetail.size());
        assertEquals("REVIEW_DETAIL", withDetail.get(0).blockType());
        assertEquals("c4", withDetail.get(0).toolCallId());
    }

    @Test
    void stream_nonEmptyQueryAfterInterruptStartsNewRoundAndDiscardsSnapshot() {
        when(dodoAgent.hasInterruptedState("conv-1")).thenReturn(true);
        when(dodoAgent.stream(eq("第二条"), eq("conv-1"), eq(1L), isNull(), anyBoolean(), isNull(), isNull(), anyBoolean(), isNull()))
                .thenReturn(Flux.just(AgentStreamEvent.complete(0, 0, "conv-1", "s-new")));

        ChatRequest req = new ChatRequest("第二条", "conv-1", false, null, null, false, null, null, true, null, null);
        controller.stream(req).collectList().block();

        verify(dodoAgent).discardInterruptedState("conv-1");
        verify(dodoAgent).stream(eq("第二条"), eq("conv-1"), eq(1L), isNull(), eq(false), isNull(), isNull(), eq(true), isNull());
        verify(dodoAgent, never()).resumeStream(any(), any(), any(), any(), anyBoolean(), any(), any(), any(), any());
    }

    @Test
    void stream_emptyQueryAfterInterruptResumesFromSnapshot() {
        when(dodoAgent.hasInterruptedState("conv-1")).thenReturn(true);
        when(dodoAgent.resumeStream(eq("conv-1"), eq(1L), isNull(), isNull(), anyBoolean(), isNull(), isNull(), any(), isNull()))
                .thenReturn(Flux.just(AgentStreamEvent.complete(0, 0, "conv-1", "s-old")));

        ChatRequest req = new ChatRequest("", "conv-1", false, null, null, false, null, null, true, null, null);
        controller.stream(req).collectList().block();

        verify(dodoAgent, never()).discardInterruptedState("conv-1");
        verify(dodoAgent).resumeStream(eq("conv-1"), eq(1L), isNull(), isNull(), eq(false), isNull(), isNull(), eq(true), isNull());
    }
}
