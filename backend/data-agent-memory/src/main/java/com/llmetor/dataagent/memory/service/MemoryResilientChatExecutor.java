package com.llmetor.dataagent.memory.service;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.llmetor.dataagent.memory.config.MemoryProperties;
import com.llmetor.dataagent.memory.spi.DistillModelProvider;
import lombok.extern.slf4j.Slf4j;
import org.springframework.ai.chat.messages.UserMessage;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.prompt.Prompt;
import org.springframework.ai.openai.OpenAiChatOptions;

import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.regex.Pattern;

/**
 * 蒸馏模型弹性调用器：
 * <ul>
 *   <li>通过 {@link DistillModelProvider} 从数据库读取配置模型（默认 {@code glm-5.3-flash}，不可用时回退默认模型）；</li>
 *   <li>优先注入关思考参数；若端点不支持关思考或调用报错，自动降级为开启思考重调，仅对参数不支持类错误缓存能力标记；</li>
 *   <li>自动剥离响应中的 {@code <think>...</think>} 与 Markdown 代码块围栏，方便下游 JSON 解析。</li>
 * </ul>
 */
@Slf4j
public class MemoryResilientChatExecutor {

    private static final Pattern THINK_BLOCK_RE = Pattern.compile("(?is)<think>.*?</think>");
    private static final Pattern CODE_FENCE_RE = Pattern.compile("(?is)^```(?:json|markdown|md)?\\s*|\\s*```$");
    private static final long REJECT_CACHE_TTL_MS = 6L * 3600_000L;

    private final DistillModelProvider modelProvider;
    private final MemoryProperties properties;
    private final ObjectMapper objectMapper = new ObjectMapper();

    /** 记录已验证不支持 thinkingOffParam 的模型键（code|param -> 过期时间戳） */
    private final Map<String, Long> thinkingOffRejected = new ConcurrentHashMap<>();

    public MemoryResilientChatExecutor(DistillModelProvider modelProvider, MemoryProperties properties) {
        this.modelProvider = modelProvider;
        this.properties = properties;
    }

    public Optional<String> callText(String promptText) {
        if (promptText == null || promptText.isBlank()) {
            return Optional.empty();
        }
        Optional<DistillModelProvider.ResolvedDistillModel> resolvedOpt =
                modelProvider.resolve(properties.getDistillModelCode());
        if (resolvedOpt.isEmpty()) {
            log.warn("[memory-distill] 未找到可用蒸馏模型: preferred={}", properties.getDistillModelCode());
            return Optional.empty();
        }
        DistillModelProvider.ResolvedDistillModel resolved = resolvedOpt.get();
        ChatModel chatModel = resolved.chatModel();
        String offParam = resolved.thinkingOffParam();
        String capKey = resolved.code() + "|" + (offParam == null ? "" : offParam);

        boolean tryThinkingOff = offParam != null && !offParam.isBlank() && !isRejectedCached(capKey);

        if (tryThinkingOff) {
            Map<String, Object> extraBody = parseExtraBody(offParam);
            if (extraBody != null) {
                try {
                    Prompt prompt = new Prompt(
                            new UserMessage(promptText),
                            OpenAiChatOptions.builder().extraBody(extraBody).build());
                    String reply = extractText(chatModel.call(prompt));
                    if (reply != null && !reply.isBlank()) {
                        return Optional.of(cleanReply(reply));
                    }
                    log.warn("[memory-distill] 关思考调用返回空响应，降级为开启思考重调: model={}", resolved.code());
                    markRejected(capKey);
                } catch (Exception e) {
                    log.warn("[memory-distill] 关思考调用失败，自动降级为开启思考重调: model={}, err={}",
                            resolved.code(), e.getMessage());
                    if (isUnsupportedThinkingOffError(e)) {
                        markRejected(capKey);
                    }
                }
            }
        }

        try {
            String reply = extractText(chatModel.call(new Prompt(new UserMessage(promptText))));
            if (reply == null || reply.isBlank()) {
                return Optional.empty();
            }
            return Optional.of(cleanReply(reply));
        } catch (Exception e) {
            log.warn("[memory-distill] 蒸馏模型调用失败: model={}, err={}", resolved.code(), e.getMessage());
            return Optional.empty();
        }
    }

    public Optional<String> callJson(String promptText) {
        return callText(promptText).map(s -> CODE_FENCE_RE.matcher(s.trim()).replaceAll("").trim());
    }

    /** 允许测试或模型更新时清理能力缓存 */
    public void resetCapabilityCache() {
        thinkingOffRejected.clear();
    }

    private boolean isRejectedCached(String capKey) {
        Long expiresAt = thinkingOffRejected.get(capKey);
        if (expiresAt == null) {
            return false;
        }
        if (System.currentTimeMillis() > expiresAt) {
            thinkingOffRejected.remove(capKey);
            return false;
        }
        return true;
    }

    private void markRejected(String capKey) {
        thinkingOffRejected.put(capKey, System.currentTimeMillis() + REJECT_CACHE_TTL_MS);
    }

    private static boolean isUnsupportedThinkingOffError(Throwable error) {
        Throwable cur = error;
        while (cur != null) {
            String msg = cur.getMessage();
            if (msg != null) {
                String lower = msg.toLowerCase(Locale.ROOT);
                if (lower.contains("400") || lower.contains("422")
                        || lower.contains("unsupported") || lower.contains("not supported")
                        || lower.contains("unknown parameter") || lower.contains("extra_body")
                        || lower.contains("enable_thinking") || lower.contains("invalid")) {
                    return true;
                }
            }
            cur = cur.getCause();
        }
        return false;
    }

    private Map<String, Object> parseExtraBody(String json) {
        try {
            return objectMapper.readValue(json, new TypeReference<>() {});
        } catch (Exception e) {
            log.warn("[memory-distill] thinkingOffParam 非法 JSON，忽略关思考: {}", json);
            return null;
        }
    }

    private static String extractText(ChatResponse resp) {
        if (resp == null || resp.getResult() == null || resp.getResult().getOutput() == null) {
            return null;
        }
        return resp.getResult().getOutput().getText();
    }

    private static String cleanReply(String raw) {
        String noThink = THINK_BLOCK_RE.matcher(raw).replaceAll("").trim();
        return noThink;
    }
}
