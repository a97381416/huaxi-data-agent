package com.llmetor.dataagent.dataagent.review.precheck.judge;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.llmetor.dataagent.dataagent.model.ChatModelManager;
import com.llmetor.dataagent.dataagent.review.precheck.PrecheckProperties;
import com.llmetor.dataagent.dataagent.review.rule.EntryRulePlan;
import com.llmetor.miniagentx.utils.JsonRepairUtil;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.ai.chat.messages.SystemMessage;
import org.springframework.ai.chat.messages.UserMessage;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.chat.prompt.Prompt;
import org.springframework.stereotype.Component;

import java.util.List;
import java.util.Set;
import java.util.concurrent.Semaphore;

/**
 * 预审 LLM 综合裁判服务（阶段 2）。
 *
 * <p>流量隔离三件套（TC-705）：</p>
 * <ul>
 *   <li>独立全局并发信号量（{@code llm-max-concurrency = 6}），与白天在线对话物理隔离；</li>
 *   <li>专用高速模型（{@code judge-model-code}，经 {@link ChatModelManager} 解析），不占主对话模型配额；</li>
 *   <li>独立 Worker 线程池调用（线程名 review-precheck-worker-*），绝不挤占 Web 容器线程。</li>
 * </ul>
 *
 * <p>脏 JSON 三级兜底（TC-704 / GAP-14）：JsonRepairUtil 修复 → 非法枚举/解析失败重试 1 次
 * → 仍失败单条优雅降级 YELLOW + MANUAL_REVIEW（绝不抛未捕获异常拖垮整单，绝不写脏枚举入库）。</p>
 */
@Slf4j
@Component
public class PrecheckJudgeService {

    public static final String LIGHT_GREEN = "GREEN";
    public static final String LIGHT_YELLOW = "YELLOW";
    public static final String LIGHT_RED = "RED";
    public static final String ACTION_APPROVE = "APPROVE";
    public static final String ACTION_REJECT = "REJECT";
    public static final String ACTION_MANUAL = "MANUAL_REVIEW";

    private static final Set<String> VALID_COLORS = Set.of(LIGHT_GREEN, LIGHT_YELLOW, LIGHT_RED);
    private static final Set<String> VALID_ACTIONS = Set.of(ACTION_APPROVE, ACTION_REJECT, ACTION_MANUAL);
    private static final int MAX_ATTEMPTS = 2;

    /** 裁判输入（全部为已装配好的只读快照） */
    public record JudgeInput(String ledgerBrief,
                             EntryRulePlan plan,
                             String entryBrief,
                             String pageAnchoredText,
                             String sealVerdictJson,
                             String lastRejection,
                             List<String> historyTips) {
    }

    /** 裁决输出；degraded=true 表示模型输出不可信，上层强制单条降级 */
    public record Judgement(String lightColor, String suggestAction, String evidenceSummary,
                            String prefillPmOpinion, boolean degraded, String degradedReason, long costMs) {
    }

    private final ChatModelManager chatModelManager;
    private final PrecheckProperties properties;
    private final ObjectMapper objectMapper;
    /** 测试缝：非空时跳过 ChatModelManager 直接使用打桩模型 */
    private final ChatModel stubChatModel;
    private final Semaphore concurrencySemaphore;

    /** 生产构造：经 ChatModelManager 解析专用高速模型，信号量按 llm-max-concurrency 初始化 */
    @Autowired
    public PrecheckJudgeService(ChatModelManager chatModelManager, PrecheckProperties properties, ObjectMapper objectMapper) {
        this.chatModelManager = chatModelManager;
        this.properties = properties;
        this.objectMapper = objectMapper != null ? objectMapper : new ObjectMapper();
        this.stubChatModel = null;
        this.concurrencySemaphore = new Semaphore(Math.max(1, properties.getLlmMaxConcurrency()));
    }

    /** 测试缝构造：注入打桩 ChatModel 与自定义并发信号量 */
    public PrecheckJudgeService(ChatModel stubChatModel, Semaphore concurrencySemaphore, ObjectMapper objectMapper) {
        this.chatModelManager = null;
        this.properties = new PrecheckProperties();
        this.objectMapper = objectMapper != null ? objectMapper : new ObjectMapper();
        this.stubChatModel = stubChatModel;
        this.concurrencySemaphore = concurrencySemaphore != null ? concurrencySemaphore : new Semaphore(6);
    }

    public Judgement judge(JudgeInput input) {
        long start = System.currentTimeMillis();
        ChatModel model = stubChatModel != null ? stubChatModel : resolveChatModel();
        if (model == null) {
            log.warn("[precheck-judge] 裁判模型 {} 未配置，单条降级人工核对", properties.getJudgeModelCode());
            return degraded("LLM_UNAVAILABLE", start);
        }
        String systemPrompt = PrecheckPromptBuilder.buildSystemPrompt();
        String userPrompt = PrecheckPromptBuilder.buildUserPrompt(input.ledgerBrief(), input.plan(),
                input.entryBrief(), input.pageAnchoredText(), input.sealVerdictJson(),
                input.lastRejection(), input.historyTips());

        String lastRaw = null;
        String lastError = null;
        for (int attempt = 1; attempt <= MAX_ATTEMPTS; attempt++) {
            boolean acquired = false;
            try {
                concurrencySemaphore.acquire();
                acquired = true;
                lastRaw = model.call(new Prompt(List.of(
                        new SystemMessage(systemPrompt),
                        new UserMessage(userPrompt)))).getResult().getOutput().getText();
                Judgement parsed = parse(lastRaw);
                if (parsed != null) {
                    log.info("[precheck-judge] entry={} 灯色={} 动作={} 耗时={}ms attempt={}",
                            input.plan().entryId(), parsed.lightColor(), parsed.suggestAction(),
                            System.currentTimeMillis() - start, attempt);
                    return parsed;
                }
                lastError = "LLM_JSON_INVALID";
                log.warn("[precheck-judge] 第 {}/{} 次输出不可解析，准备重试 raw={}",
                        attempt, MAX_ATTEMPTS, brief(lastRaw));
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return degraded("LLM_INTERRUPTED", start);
            } catch (Exception e) {
                lastError = "LLM_ERROR";
                log.warn("[precheck-judge] 第 {}/{} 次调用异常: {}", attempt, MAX_ATTEMPTS, e.getMessage());
            } finally {
                if (acquired) {
                    concurrencySemaphore.release();
                }
            }
        }
        // 重试仍失败：单条优雅降级黄灯（绝不抛出、绝不写脏枚举）
        log.warn("[precheck-judge] entry={} 裁决降级 reason={} lastRaw={}",
                input.plan().entryId(), lastError, brief(lastRaw));
        return degraded(lastError, start);
    }

    /** 解析并校验枚举；非法视为解析失败（返回 null 触发重试），绝不透传脏枚举 */
    private Judgement parse(String raw) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        try {
            String fixed = JsonRepairUtil.isValidJson(raw.trim()) ? raw.trim() : JsonRepairUtil.fixJson(raw);
            JsonNode root = objectMapper.readTree(fixed);
            String color = root.path("light_color").asText("").trim().toUpperCase();
            String action = root.path("suggest_action").asText("").trim().toUpperCase();
            if (!VALID_COLORS.contains(color) || !VALID_ACTIONS.contains(action)) {
                return null;
            }
            return new Judgement(color, action,
                    root.path("evidence_summary").asText(""),
                    root.path("prefill_pm_opinion").asText(""),
                    false, null, 0L);
        } catch (Exception e) {
            return null;
        }
    }

    private static Judgement degraded(String reason, long start) {
        return new Judgement(LIGHT_YELLOW, ACTION_MANUAL,
                "AI 预审结果解析异常（" + reason + "），已降级人工核对，请人工查阅原件",
                "AI 预审服务暂时不可用，请人工核对原件后出具意见。",
                true, reason, System.currentTimeMillis() - start);
    }

    private ChatModel resolveChatModel() {
        return chatModelManager.resolve(properties.getJudgeModelCode(), null);
    }

    private static String brief(String raw) {
        if (raw == null) {
            return "null";
        }
        String oneLine = raw.replaceAll("\\s+", " ");
        return oneLine.length() > 200 ? oneLine.substring(0, 200) + "..." : oneLine;
    }
}
