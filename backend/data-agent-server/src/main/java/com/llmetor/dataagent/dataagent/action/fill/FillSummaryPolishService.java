package com.llmetor.dataagent.dataagent.action.fill;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.llmetor.dataagent.dataagent.file.FileParserService;
import com.llmetor.dataagent.dataagent.file.MultimodalService;
import com.llmetor.dataagent.dataagent.model.AgentxChatModel;
import com.llmetor.dataagent.dataagent.model.ChatModelManager;
import lombok.extern.slf4j.Slf4j;
import org.springframework.ai.chat.messages.SystemMessage;
import org.springframework.ai.chat.messages.UserMessage;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.chat.prompt.ChatOptions;
import org.springframework.ai.chat.prompt.Prompt;
import org.springframework.ai.openai.OpenAiChatOptions;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.stereotype.Service;
import org.springframework.util.StringUtils;
import org.springframework.web.multipart.MultipartFile;

import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * 资料填报文件摘要自动提取与润色服务（前端直调，不走 LLM Agent 循环，不污染 trace）。
 *
 * <p>流程：文件类型路由（Apache Tika 文档解析 / 多模态图片识别）→ 截断核心上下文 →
 * 结合类别名称与模板句式调默认 {@link ChatModel} 润色（关思考、低温度防编造）→ 失败优雅降级兜底摘要。
 */
@Slf4j
@Service
public class FillSummaryPolishService {

    private static final int MAX_EXTRACT_CHARS = 6000;
    private static final int MAX_SUMMARY_CHARS = 500;
    private static final Pattern THINK_BLOCK = Pattern.compile("(?is)<think>.*?</think>");
    private static final Pattern UNCLOSED_THINK = Pattern.compile("(?is)<think>.*$");
    private static final Pattern PLACEHOLDER_PATTERN = Pattern.compile("X{2,}|×{2,}|_{2,}");

    private static final Set<String> TEXT_EXTS = Set.of(
            "pdf", "doc", "docx", "xls", "xlsx", "ppt", "pptx",
            "txt", "md", "csv", "json", "html", "htm", "xml",
            "rtf", "odt", "ods", "odp", "eml", "msg", "log", "yml", "yaml"
    );
    private static final Set<String> IMAGE_EXTS = Set.of(
            "jpg", "jpeg", "png", "gif", "bmp", "webp"
    );

    private static final String SYSTEM_PROMPT = """
            你是工程项目资料台账整理助手。请根据用户上传的文件内容（或图片识别描述）和文件名，为指定的资料类别生成一段规范、精炼的台账摘要。
            严格遵守以下规则：
            1. 优先参照「参考模板句式」的表达风格，将模板中的 XXXX/XX 占位符替换为文件中提取到的真实信息（如日期、编制或批复单位、文号、投资金额、主要内容结论）。
            2. 严禁编造：文件中未出现的日期、文号、金额、单位一律不要杜撰，也绝对不能在最终结果中保留 XX / XXXX / ___ 等占位符。
            3. 若文件正文为空或仅提取到少量信息（如纯扫描件未识出文本），请结合项目名、节点名、类别名与文件名写出一句客观、完整、通顺的中文陈述。
            4. 输出控制在 40~180 字以内，只输出最终摘要纯文本，不要输出 Markdown 标题、引号、前缀说明或思考过程。
            """;

    private final FileParserService fileParserService;
    private final ObjectProvider<MultimodalService> multimodalProvider;
    private final ChatModelManager chatModelManager;
    private final ObjectProvider<ChatModel> fallbackChatModelProvider;
    private final ObjectMapper objectMapper;

    public record PolishResult(String summary, String source, int extractedChars) {
    }

    public FillSummaryPolishService(FileParserService fileParserService,
                                    ObjectProvider<MultimodalService> multimodalProvider,
                                    ChatModelManager chatModelManager,
                                    ObjectProvider<ChatModel> fallbackChatModelProvider,
                                    ObjectMapper objectMapper) {
        this.fileParserService = fileParserService;
        this.multimodalProvider = multimodalProvider;
        this.chatModelManager = chatModelManager;
        this.fallbackChatModelProvider = fallbackChatModelProvider;
        this.objectMapper = objectMapper;
    }

    /**
     * 解析文件内容并润色生成单条资料摘要；任何解析或模型异常均自动降级为可用兜底摘要，绝不阻断上传。
     */
    public PolishResult polish(MultipartFile file, String category, String nodeName,
                               String projectName, String templateSummary) {
        String fileName = file != null && StringUtils.hasText(file.getOriginalFilename())
                ? file.getOriginalFilename().trim() : "未命名文件";
        String safeCategory = StringUtils.hasText(category) ? category.trim() : "项目资料";

        String extracted = extractFileContent(file, fileName);
        int extractedLen = extracted.length();
        String clipped = extractedLen > MAX_EXTRACT_CHARS
                ? extracted.substring(0, MAX_EXTRACT_CHARS) + "\n...(后续内容已省略)"
                : extracted;

        ChatModel model = resolveChatModel();
        if (model == null) {
            log.warn("[fill-polish] 无可用 ChatModel，走规则兜底摘要: file={}", fileName);
            return new PolishResult(buildFallbackSummary(safeCategory, fileName, clipped), "fallback", extractedLen);
        }

        try {
            String userPrompt = buildUserPrompt(safeCategory, nodeName, projectName, fileName, templateSummary, clipped);
            ChatOptions options = buildChatOptions();
            Prompt prompt = new Prompt(List.of(
                    new SystemMessage(SYSTEM_PROMPT),
                    new UserMessage(userPrompt)
            ), options);

            String raw = model.call(prompt).getResult().getOutput().getText();
            String cleaned = cleanModelSummary(raw);
            if (!StringUtils.hasText(cleaned) || PLACEHOLDER_PATTERN.matcher(cleaned).find()) {
                log.warn("[fill-polish] 模型摘要为空或仍含占位符，走兜底摘要: file={}", fileName);
                return new PolishResult(buildFallbackSummary(safeCategory, fileName, clipped), "fallback", extractedLen);
            }
            log.info("[fill-polish] 摘要润色完成: category={}, file={}, extractedChars={}, summaryChars={}",
                    safeCategory, fileName, extractedLen, cleaned.length());
            return new PolishResult(cleaned, "llm", extractedLen);
        } catch (Exception e) {
            log.warn("[fill-polish] 调用大模型润色失败，走兜底摘要: file={}, err={}", fileName, e.getMessage());
            return new PolishResult(buildFallbackSummary(safeCategory, fileName, clipped), "fallback", extractedLen);
        }
    }

    private String extractFileContent(MultipartFile file, String fileName) {
        if (file == null || file.isEmpty()) {
            return "";
        }
        String ext = extractExt(fileName);
        try {
            if (TEXT_EXTS.contains(ext)) {
                FileParserService.ParseResult parsed = fileParserService.parse(file);
                return parsed != null && StringUtils.hasText(parsed.getFullText())
                        ? parsed.getFullText().trim() : "";
            }
            if (IMAGE_EXTS.contains(ext)) {
                MultimodalService multimodal = multimodalProvider != null ? multimodalProvider.getIfAvailable() : null;
                if (multimodal != null) {
                    String desc = multimodal.imageToText(file.getBytes(), fileName);
                    return StringUtils.hasText(desc) ? desc.trim() : "";
                }
                log.debug("[fill-polish] 图片文件未启用多模态识别，将结合文件名润色: {}", fileName);
                return "";
            }
            // 其他未知扩展名尝试 Tika 解析，失败静默忽略
            FileParserService.ParseResult parsed = fileParserService.parse(file);
            return parsed != null && StringUtils.hasText(parsed.getFullText())
                    ? parsed.getFullText().trim() : "";
        } catch (Exception e) {
            log.warn("[fill-polish] 文件文本抽取失败（忽略继续润色）: file={}, err={}", fileName, e.getMessage());
            return "";
        }
    }

    private ChatModel resolveChatModel() {
        ChatModel fallback = fallbackChatModelProvider != null ? fallbackChatModelProvider.getIfAvailable() : null;
        if (chatModelManager == null) {
            return fallback;
        }
        try {
            return chatModelManager.resolve(null, fallback);
        } catch (Exception e) {
            log.warn("[fill-polish] 解析默认对话模型失败: {}", e.getMessage());
            return fallback;
        }
    }

    private ChatOptions buildChatOptions() {
        Map<String, Object> extraBody = resolveThinkingOffBody();
        if (extraBody != null) {
            return OpenAiChatOptions.builder()
                    .temperature(0.2)
                    .extraBody(extraBody)
                    .build();
        }
        return ChatOptions.builder()
                .temperature(0.2)
                .build();
    }

    private Map<String, Object> resolveThinkingOffBody() {
        if (chatModelManager == null) {
            return null;
        }
        try {
            AgentxChatModel picked = chatModelManager.pickRow(null);
            if (picked == null || !StringUtils.hasText(picked.getThinkingOffParam())) {
                return null;
            }
            Map<String, Object> parsed = objectMapper.readValue(
                    picked.getThinkingOffParam(), new TypeReference<Map<String, Object>>() { });
            return parsed == null || parsed.isEmpty() ? null : parsed;
        } catch (Exception e) {
            log.debug("[fill-polish] 解析 thinkingOffParam 失败，忽略: {}", e.getMessage());
            return null;
        }
    }

    static String buildUserPrompt(String category, String nodeName, String projectName,
                                  String fileName, String templateSummary, String extractedContent) {
        StringBuilder sb = new StringBuilder();
        if (StringUtils.hasText(projectName)) {
            sb.append("项目名称：").append(projectName.trim()).append('\n');
        }
        if (StringUtils.hasText(nodeName)) {
            sb.append("所属节点：").append(nodeName.trim()).append('\n');
        }
        sb.append("资料类别：").append(category).append('\n');
        sb.append("上传文件名：").append(fileName).append('\n');
        if (StringUtils.hasText(templateSummary)) {
            sb.append("参考模板句式：").append(templateSummary.trim()).append('\n');
        }
        sb.append("\n文件提取内容：\n");
        if (StringUtils.hasText(extractedContent)) {
            sb.append(extractedContent);
        } else {
            sb.append("（未能抽取到正文文本，可能为纯图片或扫描件，请依据上述项目、类别及文件名生成客观摘要）");
        }
        return sb.toString();
    }

    static String cleanModelSummary(String raw) {
        if (!StringUtils.hasText(raw)) {
            return "";
        }
        String text = THINK_BLOCK.matcher(raw).replaceAll("");
        text = UNCLOSED_THINK.matcher(text).replaceAll("");
        text = text.replaceAll("\\s+", " ").trim();
        if ((text.startsWith("“") && text.endsWith("”"))
                || (text.startsWith("\"") && text.endsWith("\""))) {
            text = text.substring(1, text.length() - 1).trim();
        }
        if (text.length() > MAX_SUMMARY_CHARS) {
            text = text.substring(0, MAX_SUMMARY_CHARS);
        }
        return text;
    }

    static String buildFallbackSummary(String category, String fileName, String extracted) {
        String baseName = stripExtension(fileName);
        if (StringUtils.hasText(extracted)) {
            String oneLine = extracted.replaceAll("\\s+", " ").trim();
            String preview = oneLine.length() > 90 ? oneLine.substring(0, 90) + "…" : oneLine;
            return "已上传《" + category + "》资料（文件：" + baseName + "），核心内容：" + preview;
        }
        return "已取得并上传《" + category + "》文件（" + fileName + "），反映本项目该项前期/过程资料落实情况。";
    }

    private static String extractExt(String fileName) {
        int dot = fileName.lastIndexOf('.');
        if (dot < 0 || dot == fileName.length() - 1) {
            return "";
        }
        return fileName.substring(dot + 1).toLowerCase(Locale.ROOT);
    }

    private static String stripExtension(String fileName) {
        int dot = fileName.lastIndexOf('.');
        return dot > 0 ? fileName.substring(0, dot) : fileName;
    }
}
