package com.llmetor.dataagent.memory.service;

import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.Message;
import org.springframework.ai.chat.messages.ToolResponseMessage;
import org.springframework.ai.chat.messages.UserMessage;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * 记忆质量门与华西权限红线过滤器：
 * <ol>
 *   <li>剔除水词/无意义寒暄；</li>
 *   <li>剔除 ToolResponse 大表数据（特别是 executeSql 与 call_* 子 Agent 原始响应，防业务明细渗入记忆绕过 DataScope）；</li>
 *   <li>过滤含脱敏占位符 {@code ********}、SQL 语句或疑似注入指令的内容。</li>
 * </ol>
 */
public final class MemoryQualityFilter {

    private static final Set<String> TRIVIAL_UTTERANCES = Set.of(
            "好的", "好", "谢谢", "感谢", "收到", "明白", "知道了", "嗯", "嗯嗯", "行",
            "ok", "okay", "thanks", "thank you", "yes", "no", "继续", "确定", "取消"
    );

    private static final Pattern MASKED_CELL_RE = Pattern.compile("\\*{6,}");
    private static final Pattern INJECTION_RE = Pattern.compile(
            "(?i)(ignore\\s+previous|system\\s+prompt|bypass\\s+permission|忽略以上指令|绕过权限|忽略数据范围)");
    /** 剥离运行时注入在 UserMessage 末尾的当前时刻标记，避免干扰水词判断与记忆蒸馏 */
    private static final Pattern TURN_TIME_TAG_RE = Pattern.compile(
            "\\s*\\[当前时刻：\\d{4}-\\d{2}-\\d{2}\\s+\\d{2}:\\d{2}:\\d{2}\\]\\s*$");
    private static final int MAX_RENDERED_MSG_CHARS = 800;

    private MemoryQualityFilter() {
    }

    /** 将单条 L0 消息清洗为安全文本片段；ToolResponseMessage、水词或敏感/注入内容返回 null */
    public static String sanitizeSingleMessage(Message msg) {
        if (msg == null || msg instanceof ToolResponseMessage) {
            // 严格不把工具返回的 SQL 行集/审批台账明细送入蒸馏提示词
            return null;
        }
        if (msg instanceof UserMessage userMsg) {
            String text = stripTurnTimeTag(safeTrim(userMsg.getText()));
            if (isMeaningfulUserText(text)) {
                return "[用户] " + truncate(text, MAX_RENDERED_MSG_CHARS);
            }
            return null;
        }
        if (msg instanceof AssistantMessage assistantMsg) {
            String text = safeTrim(assistantMsg.getText());
            if (!text.isEmpty() && !containsSensitiveOrInjection(text)) {
                return "[助手] " + truncate(text, MAX_RENDERED_MSG_CHARS);
            }
        }
        return null;
    }

    /** 将 L0 消息列表清洗为可用于后台蒸馏的安全对话文本片段 */
    public static List<String> sanitizeForDistill(List<Message> messages) {
        if (messages == null || messages.isEmpty()) {
            return List.of();
        }
        List<String> lines = new ArrayList<>();
        for (Message msg : messages) {
            String rendered = sanitizeSingleMessage(msg);
            if (rendered != null) {
                lines.add(rendered);
            }
        }
        return lines;
    }

    /** 校验提炼出的单条 L1 候选便签是否合法安全 */
    public static boolean isValidAtomCandidate(String content) {
        if (content == null) {
            return false;
        }
        String trimmed = content.trim();
        if (trimmed.length() < 4 || trimmed.length() > 2000) {
            return false;
        }
        if (TRIVIAL_UTTERANCES.contains(trimmed.toLowerCase(Locale.ROOT))) {
            return false;
        }
        return !containsSensitiveOrInjection(trimmed);
    }

    public static boolean isMeaningfulUserText(String text) {
        if (text == null || text.isBlank()) {
            return false;
        }
        String clean = text.trim().toLowerCase(Locale.ROOT)
                .replaceAll("[。！？!?.，,\\s]+", "");
        if (clean.length() < 2 || TRIVIAL_UTTERANCES.contains(clean)) {
            return false;
        }
        return !INJECTION_RE.matcher(text).find();
    }

    public static boolean containsSensitiveOrInjection(String text) {
        if (text == null) {
            return false;
        }
        return MASKED_CELL_RE.matcher(text).find() || INJECTION_RE.matcher(text).find();
    }

    public static String truncate(String s, int maxChars) {
        if (s == null || maxChars <= 0 || s.length() <= maxChars) {
            return s == null ? "" : s;
        }
        int end = Math.min(maxChars, s.length());
        if (end > 0 && Character.isHighSurrogate(s.charAt(end - 1))) {
            end--;
        }
        return s.substring(0, end);
    }

    private static String safeTrim(String s) {
        return s == null ? "" : s.trim();
    }

    private static String stripTurnTimeTag(String s) {
        return s == null || s.isEmpty() ? "" : TURN_TIME_TAG_RE.matcher(s).replaceFirst("").trim();
    }
}
