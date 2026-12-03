package com.llmetor.dataagent.dataagent.controller;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.llmetor.dataagent.auth.service.HuaxiAuthService;
import com.llmetor.dataagent.common.R;
import com.llmetor.dataagent.dataagent.agent.DodoAgent;
import com.llmetor.dataagent.dataagent.dto.ChatRequest;
import com.llmetor.dataagent.dataagent.hitl.DecisionModels;
import com.llmetor.dataagent.dataagent.hitl.DecisionService;
import com.llmetor.dataagent.dataagent.model.ChatModelManager;
import com.llmetor.dataagent.dataagent.model.ChatModelOption;
import com.llmetor.dataagent.dataagent.skill.ChatSkillInfo;
import com.llmetor.dataagent.dataagent.skill.SkillInfo;
import com.llmetor.dataagent.dataagent.skill.SkillManager;
import com.llmetor.dataagent.dataagent.stream.LiveStreamRegistry;
import com.llmetor.miniagentx.model.AgentStreamEvent;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.codec.ServerSentEvent;
import org.springframework.util.StringUtils;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Sinks;

import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * 流式问答总入口（M3：事件序号 + 断线续传 + 执行/连接解耦 + Pause/Resume + takeOver）。
 *
 * <p>POST /agent/stream 的四条路径（对齐原版 AgentController）：
 * <ol>
 *   <li><b>recovery 恢复</b>：recovery=true 不新起执行，接回该会话进行中的流，
 *       从 startSeq 补发续传（属主校验：非本人流 403、无进行中流 404）</li>
 *   <li><b>takeOver 顶掉</b>：会话执行中来了新消息——打断旧回答 → 轮询 ≤3s 等流停 →
 *       丢弃旧断点快照（半截回答保留在历史里）→ 随后全新执行；停不下来返回 409</li>
 *   <li><b>resume 恢复执行</b>：存在中断快照（此前被 /agent/stop 打断）→ 不新起，
 *       从快照续跑；query 为空 = 本地工具重放，非空 = 澄清语注入由模型自决策</li>
 *   <li><b>全新执行</b>：注册进 LiveStreamRegistry 后台驱动，前端断开不影响执行</li>
 * </ol>
 */
@Slf4j
@RestController
@RequestMapping("/agent")
@RequiredArgsConstructor
public class AgentController {

    /** takeOver 等待旧流停止的轮询上限：30 × 100ms = 3s（docs/03 M3 口径） */
    private static final int TAKEOVER_POLL_TIMES = 30;
    private static final long TAKEOVER_POLL_INTERVAL_MS = 100;

    private final DodoAgent dodoAgent;
    private final HuaxiAuthService authService;
    private final LiveStreamRegistry liveStreams;
    private final SkillManager skillManager;
    private final ChatModelManager chatModelManager;
    private final ObjectMapper objectMapper;
    private final DecisionService decisionService;
    private final com.llmetor.dataagent.dataagent.session.UiBlockStore uiBlockStore;

    /** UI_BLOCK 采集缓冲：按会话暂存本轮流式业务卡，终态（COMPLETE/PAUSED）归轮到 sessionId 落库 */
    private final Map<String, List<com.llmetor.dataagent.dataagent.session.UiBlockStore.Buffered>>
            uiBlockBuffers = new java.util.concurrent.ConcurrentHashMap<>();
    /** 多 Agent 架构开关（single / multi），M-SA0 仅透出，M-SA4 起参与分流 */
    @org.springframework.beans.factory.annotation.Value("${data-agent.agent.mode:single}")
    private String agentMode;

    /**
     * 流式问答（POST SSE，事件名=类型小写，id=事件自增序号，data=事件 JSON）。
     */
    @PostMapping(value = "/stream", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    public Flux<ServerSentEvent<String>> stream(@RequestBody ChatRequest request) {
        String conversationId = StringUtils.hasText(request.conversationId())
                ? request.conversationId()
                : "dodo_conv_" + UUID.randomUUID();

        // 拦截器已校验登录，走到这里 userId 必非空；为空说明 SaTokenContext 异常，fail-fast
        Long userId = authService.getCurrentUserIdOrNull();
        if (userId == null) {
            log.error("[data-agent] 拦截器已通过但 userId 为空，SaTokenContext 异常 | convId={}", conversationId);
            throw new ResponseStatusException(HttpStatus.UNAUTHORIZED, "用户身份获取失败，请重新登录");
        }

        // ① 恢复请求：不新起执行，接回该会话进行中的流（断线续传）
        if (Boolean.TRUE.equals(request.recovery())) {
            requireActiveOwned(conversationId, userId);
            long startSeq = request.startSeq() == null ? 0 : request.startSeq();
            log.info("[data-agent] 恢复流式: convId={}, userId={}, startSeq={}", conversationId, userId, startSeq);
            Flux<ServerSentEvent<AgentStreamEvent>> attached = liveStreams.attach(conversationId, startSeq);
            if (attached == null) {
                throw new ResponseStatusException(HttpStatus.NOT_FOUND, "当前会话没有进行中的回答");
            }
            return withHeartbeat(attached.map(this::toSse));
        }

        // 表单挂起期协同：发新消息前先探测是否有活跃 FILL_FORM（若有则先释放旧 await 线程并暂缓置 SUPERSEDED）
        DecisionModels.DecisionEntity activeFillForm = (!Boolean.TRUE.equals(request.recovery())
                && !StringUtils.hasText(request.decisionId())
                && StringUtils.hasText(request.query()))
                ? decisionService.findActivePendingFillForm(conversationId, userId)
                : null;

        // ② 执行中来了新消息（对齐豆包交互）：打断旧回答、丢弃断点，随后走全新/恢复执行
        if (liveStreams.isActive(conversationId)) {
            if (activeFillForm != null) {
                decisionService.releaseWaiterForTakeOver(activeFillForm.decisionId());
            }
            takeOverActiveStream(conversationId);
        }

        // 斜杠命令指定的技能（可空）：存在且启用才放行，透传 DodoAgent 定向装配
        String skillName = resolveSkill(request);

        // 一期/二期 HITL：区分「审批卡片续跑」与「用户主动发新消息（TakeOver 取代旧待决单）」
        String effectiveQuery = request.query();
        List<AgentStreamEvent> preEvents = new java.util.ArrayList<>();
        String watchedFillFormId = null;
        boolean hitlParkedResume = StringUtils.hasText(request.decisionId())
                && dodoAgent.isHitlParkedState(conversationId);
        if (StringUtils.hasText(request.decisionId())) {
            DecisionModels.DecisionEntity dec = decisionService.findById(request.decisionId().trim());
            if (dec == null) {
                throw new ResponseStatusException(HttpStatus.NOT_FOUND, "审批单不存在");
            }
            if (dec.ownerUserId() != userId) {
                throw new ResponseStatusException(HttpStatus.FORBIDDEN, "无权操作该审批单");
            }
            if (hitlParkedResume) {
                // 二期/三期慢路径 Park & Resume：置空 query 走原地工具重放续跑（不先经过 LLM）
                effectiveQuery = null;
            } else {
                String fallbackPrompt = decisionService.buildResumePrompt(dec);
                if (StringUtils.hasText(fallbackPrompt)) {
                    effectiveQuery = fallbackPrompt;
                    if (!DecisionModels.STATUS_APPROVED.equals(dec.status())
                            || DecisionModels.TYPE_PLAN_CONFIRM.equals(dec.type())) {
                        preEvents.add(AgentStreamEvent.hitlResolved(
                                dec.decisionId(), dec.type(), decisionService.toCardPayload(dec, null)));
                    }
                } else if (!StringUtils.hasText(effectiveQuery)) {
                    throw new ResponseStatusException(HttpStatus.CONFLICT,
                            "审批单当前状态不支持续跑: " + dec.status());
                }
            }
        } else if (StringUtils.hasText(effectiveQuery)) {
            List<DecisionModels.HitlCardPayload> superseded =
                    decisionService.markSupersededExceptFillForm(conversationId, userId);
            for (DecisionModels.HitlCardPayload card : superseded) {
                preEvents.add(AgentStreamEvent.hitlWithdrawn(card.decisionId(), card.type(), card));
            }
            if (activeFillForm != null) {
                watchedFillFormId = activeFillForm.decisionId();
                decisionService.beginTurnPrefillWatch(watchedFillFormId);
            }
        }

        Flux<AgentStreamEvent> source;
        // ③ 存在中断快照且本次为「纯恢复（无新 query，如空发送续跑 / HITL 原地重放）」才走 resumeStream；
        // 若用户带新消息提问（如点停止后另起「第二条」），视同新轮次：丢弃旧断点快照、开启新提问独立落库
        if (dodoAgent.hasInterruptedState(conversationId) && !StringUtils.hasText(effectiveQuery)) {
            source = dodoAgent.resumeStream(conversationId, userId, null,
                    request.fileIds(), isOnline(request), skillName, resolveModelCode(request),
                    request.thinking(), request.agentMode());
        } else {
            if (dodoAgent.hasInterruptedState(conversationId)) {
                dodoAgent.discardInterruptedState(conversationId);
            }
            // ④ 全新执行
            if (!StringUtils.hasText(effectiveQuery)) {
                throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "query 不能为空");
            }
            log.info("[data-agent] 收到查询: convId={}, userId={}, query={}, fileIds={}, online={}, skill={}, model={}, mode={}",
                    conversationId, userId, effectiveQuery,
                    request.fileIds() == null ? 0 : request.fileIds().size(), isOnline(request), skillName,
                    resolveModelCode(request), request.agentMode());
            source = dodoAgent.stream(effectiveQuery, conversationId, userId,
                    request.fileIds(), isOnline(request), skillName, resolveModelCode(request),
                    !Boolean.FALSE.equals(request.thinking()), request.agentMode());
        }
        if (!preEvents.isEmpty()) {
            source = Flux.concat(Flux.fromIterable(preEvents), source);
        }

        // 表单挂起期协同收尾：若本轮未调用 prefill_fill_form，说明用户已换话题/放弃，按原 TakeOver 置 SUPERSEDED
        if (watchedFillFormId != null) {
            final String watchId = watchedFillFormId;
            source = source.concatMap(evt -> {
                if (evt.getType() == AgentStreamEvent.Type.COMPLETE
                        || evt.getType() == AgentStreamEvent.Type.PAUSED) {
                    boolean hit = decisionService.finishTurnPrefillWatch(watchId);
                    if (!hit) {
                        DecisionModels.HitlCardPayload withdrawn =
                                decisionService.markDecisionSuperseded(watchId, userId);
                        if (withdrawn != null) {
                            return Flux.just(
                                    AgentStreamEvent.hitlWithdrawn(withdrawn.decisionId(), withdrawn.type(), withdrawn),
                                    evt);
                        }
                    }
                }
                return Flux.just(evt);
            }).doFinally(sig -> decisionService.finishTurnPrefillWatch(watchId));
        }

        // 流级兜底：内核异常转 ERROR + COMPLETE 事件（注册表 doFinally 会按流终止摘除）
        final String convId = conversationId;
        source = source.onErrorResume(e -> {
            log.error("[data-agent] 流执行异常 convId={}", convId, e);
            return Flux.just(
                    AgentStreamEvent.error("STREAM_ERROR", safeMessage(e), null),
                    AgentStreamEvent.complete(0, 0, convId, ""));
        });

        // UI_BLOCK 采集：流前清残余缓冲，流内非阻塞业务卡在终态去重裁剪后按 sessionId 归轮落库（历史回放不重查主后端）
        uiBlockBuffers.remove(convId);
        source = source.doOnNext(evt -> captureUiBlock(convId, evt));

        // 注册并后台驱动：返回给前端的和重连拿到的是同一个可重放流
        Flux<ServerSentEvent<AgentStreamEvent>> registered = liveStreams.register(conversationId, userId, source);
        return withHeartbeat(registered.map(this::toSse));
    }

    /**
     * 二期 HITL 慢路径恢复入口（Park & Resume）：与 /stream 共用恢复通道。
     */
    @PostMapping(value = "/resume", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    public Flux<ServerSentEvent<String>> resume(@RequestBody ChatRequest request) {
        return stream(request);
    }

    /**
     * 查询指定会话是否有进行中的流（前端进页面时探测，决定是否发恢复请求）。
     */
    @GetMapping("/stream/status")
    public R<Map<String, Object>> streamStatus(@RequestParam String conversationId) {
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("active", liveStreams.isActive(conversationId));
        return R.ok(data);
    }

    /**
     * Agent 能力探测（M6：联网开关置灰依据；M7 增补三层装配速览）。
     * onlineAvailable=false 说明后端未配置 tavily.api-key，开了开关也不会注入联网工具。
     * toolLayers：resident=首轮即带的常驻工具（含 tool_search/context_reload）、
     * deferred=延迟层工具（LLM 经 tool_search 发现后可用）。
     */
    @GetMapping("/capabilities")
    public R<Map<String, Object>> capabilities() {
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("onlineAvailable", dodoAgent.isOnlineAvailable());
        data.put("toolLayers", dodoAgent.toolLayers());
        data.put("agentMode", agentMode);
        return R.ok(data);
    }

    /**
     * 聊天侧技能清单（斜杠命令选择技能用；登录即可，非 admin——
     * 管理端 /api/skills 含存储路径，此处仅暴露 name/description 最小字段）。
     */
    @GetMapping("/skills")
    public R<List<ChatSkillInfo>> chatSkills() {
        List<ChatSkillInfo> skills = skillManager.list().stream()
                .filter(SkillInfo::enabled)
                .map(s -> new ChatSkillInfo(s.name(), s.description()))
                .toList();
        return R.ok(skills);
    }

    /**
     * 聊天侧模型清单（对话页模型选择器用；登录即可，非 admin——
     * 管理端 /api/models 含 api-key 脱敏值等管理字段，此处仅暴露选择所需最小字段）。
     */
    @GetMapping("/models")
    public R<List<ChatModelOption>> chatModels() {
        return R.ok(chatModelManager.listEnabledOptions());
    }

    /**
     * 中断指定会话的流式输出（持久化快照到 agentx_pause_state，支持后续 resume 继续）。
     */
    @GetMapping("/stop")
    public R<Map<String, Object>> stop(@RequestParam String conversationId) {
        Long userId = authService.getCurrentUserIdOrNull();
        boolean interrupted = dodoAgent.interrupt(conversationId, "用户请求中断");
        List<DecisionModels.HitlCardPayload> withdrawn = userId != null
                ? decisionService.markSuperseded(conversationId, userId)
                : List.of();
        boolean hasState = dodoAgent.hasInterruptedState(conversationId);
        log.info("[data-agent] 中断流式: convId={}, interrupted={}, hasState={}, withdrawnHitl={}",
                conversationId, interrupted, hasState, withdrawn.size());
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("stopped", interrupted);
        data.put("hasInterruptState", hasState);
        data.put("withdrawnCount", withdrawn.size());
        return R.ok(data);
    }

    /**
     * 新消息顶掉进行中的回答：打断旧执行，等旧流真正停下后删除打断产生的快照
     * （断点已被新请求取代，半截回答保留在历史时间线里），随后走全新/恢复执行。
     * 极端情况旧执行没在超时内停下，返回 409 拒绝，防止同会话并行执行。
     */
    private void takeOverActiveStream(String convId) {
        boolean interrupted = dodoAgent.interrupt(convId, "新消息顶掉旧回答");
        // 等待旧流真正停止（快照落库、注册表摘除），最多 3 秒
        for (int i = 0; i < TAKEOVER_POLL_TIMES && liveStreams.isActive(convId); i++) {
            try {
                Thread.sleep(TAKEOVER_POLL_INTERVAL_MS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                break;
            }
        }
        if (liveStreams.isActive(convId)) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "当前会话回答尚未停止，请稍后重试");
        }
        dodoAgent.discardInterruptedState(convId);
        log.info("[data-agent] 新消息顶掉进行中的回答: convId={}, interrupted={}", convId, interrupted);
    }

    /**
     * 恢复请求的前置校验：流存在、且当前用户是属主。
     */
    private void requireActiveOwned(String convId, Long userId) {
        if (!liveStreams.isActive(convId)) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "当前会话没有进行中的回答");
        }
        Long owner = liveStreams.ownerOf(convId);
        if (owner != null && !owner.equals(userId)) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, "无权访问该会话的流");
        }
    }

    /** 联网开关（M6）：请求未带时默认 false */
    private static boolean isOnline(ChatRequest request) {
        return Boolean.TRUE.equals(request.online());
    }

    /**
     * 斜杠命令指定的技能名（trim 规范化，空返回 null）；
     * 指定了但不存在/已停用 → 400（技能可能在选择后被管理端停用）。
     */
    private String resolveSkill(ChatRequest request) {
        if (!StringUtils.hasText(request.skill())) {
            return null;
        }
        String skill = request.skill().trim();
        if (!skillManager.isEnabled(skill)) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "技能不存在或已停用: " + skill);
        }
        return skill;
    }

    /**
     * 用户选择的对话模型 code（trim 规范化，空返回 null）。
     * 与技能不同<b>不做 400 校验</b>：模型可能在选择后被停用/删除，
     * 失效时由 ChatModelManager 回退默认模型（体验优先，不打断提问）。
     */
    private static String resolveModelCode(ChatRequest request) {
        return StringUtils.hasText(request.model()) ? request.model().trim() : null;
    }

    /**
     * UI_BLOCK 采集：流内业务卡暂存，终态事件（COMPLETE/PAUSED）携带 sessionId 时统一落库。
     * 终态 sessionId 缺失（异常兜底 COMPLETE）时回退用最近一张卡自带的 sessionId。
     */
    private void captureUiBlock(String conversationId, AgentStreamEvent evt) {
        if (evt == null) {
            return;
        }
        if (evt.getType() == AgentStreamEvent.Type.UI_BLOCK) {
            if (evt.getBlockType() == null || evt.getBlockPayload() == null) {
                return;
            }
            uiBlockBuffers.computeIfAbsent(conversationId, k -> java.util.Collections.synchronizedList(
                    new java.util.ArrayList<>())).add(
                    new com.llmetor.dataagent.dataagent.session.UiBlockStore.Buffered(
                            evt.getBlockType(), evt.getBlockPayload(), evt.getToolName(),
                            evt.getToolCallId(), evt.getSessionId()));
            return;
        }
        if (evt.getType() != AgentStreamEvent.Type.COMPLETE
                && evt.getType() != AgentStreamEvent.Type.PAUSED) {
            return;
        }
        List<com.llmetor.dataagent.dataagent.session.UiBlockStore.Buffered> blocks =
                uiBlockBuffers.remove(conversationId);
        if (blocks == null || blocks.isEmpty()) {
            return;
        }
        String sessionId = evt.getSessionId();
        if (!StringUtils.hasText(sessionId) && !blocks.isEmpty()) {
            sessionId = blocks.get(blocks.size() - 1).sessionId();
        }
        List<com.llmetor.dataagent.dataagent.session.UiBlockStore.Buffered> compacted = compactUiBlocks(blocks);
        if (!compacted.isEmpty()) {
            uiBlockStore.saveAll(conversationId, sessionId, compacted);
        }
    }

    /**
     * 同轮 UI_BLOCK 去重与主次裁剪：
     * 1) 同类型列表卡（REVIEW_TODO_LIST）或同任务详情卡（REVIEW_DETAIL）仅保留最后一次；
     * 2) 同轮已产出详情卡（REVIEW_DETAIL）时，抑制中间查找 taskId 产生的列表卡（REVIEW_TODO_LIST）。
     */
    static List<com.llmetor.dataagent.dataagent.session.UiBlockStore.Buffered> compactUiBlocks(
            List<com.llmetor.dataagent.dataagent.session.UiBlockStore.Buffered> raw) {
        if (raw == null || raw.isEmpty()) {
            return List.of();
        }
        Map<String, com.llmetor.dataagent.dataagent.session.UiBlockStore.Buffered> deduped = new LinkedHashMap<>();
        boolean hasDetail = false;
        int idx = 0;
        for (var b : raw) {
            if (b == null || b.blockType() == null) {
                continue;
            }
            String key = switch (b.blockType()) {
                case "REVIEW_TODO_LIST" -> "REVIEW_TODO_LIST";
                case "REVIEW_DETAIL" -> {
                    hasDetail = true;
                    String taskId = b.blockPayload() instanceof Map<?, ?> m && m.get("taskId") != null
                            ? String.valueOf(m.get("taskId")) : "";
                    yield taskId.isEmpty() ? "REVIEW_DETAIL" : "REVIEW_DETAIL:" + taskId;
                }
                default -> StringUtils.hasText(b.toolCallId())
                        ? b.blockType() + ":" + b.toolCallId()
                        : b.blockType() + "#" + idx;
            };
            // remove + put 保证后者在有序 Map 中位于最终触发顺序
            deduped.remove(key);
            deduped.put(key, b);
            idx++;
        }
        if (hasDetail) {
            deduped.remove("REVIEW_TODO_LIST");
        }
        return new java.util.ArrayList<>(deduped.values());
    }

    /** 为长周期 SSE 流附加 25s 注释心跳（仅作用于当前 HTTP 连接，不进入 LiveStreamRegistry 回放缓存） */
    private Flux<ServerSentEvent<String>> withHeartbeat(Flux<ServerSentEvent<String>> sseFlux) {
        Sinks.Empty<Void> done = Sinks.empty();
        Flux<ServerSentEvent<String>> tracked = sseFlux.doFinally(sig -> done.tryEmitEmpty());
        Flux<ServerSentEvent<String>> heartbeat = Flux.interval(Duration.ofSeconds(25))
                .map(i -> ServerSentEvent.<String>builder().comment("keepalive").build())
                .takeUntilOther(done.asMono());
        return Flux.merge(tracked, heartbeat);
    }

    private ServerSentEvent<String> toSse(ServerSentEvent<AgentStreamEvent> sse) {
        AgentStreamEvent event = sse.data();
        try {
            ServerSentEvent.Builder<String> builder = ServerSentEvent
                    .builder(objectMapper.writeValueAsString(event))
                    .event(event.getType().name().toLowerCase());
            if (sse.id() != null) {
                builder.id(sse.id());
            }
            return builder.build();
        } catch (Exception e) {
            return ServerSentEvent.builder("{\"type\":\"ERROR\",\"message\":\"事件序列化失败\"}")
                    .event("error")
                    .build();
        }
    }

    private static String safeMessage(Throwable e) {
        return e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage();
    }
}
