package com.llmetor.dataagent.dataagent.file;

import jakarta.annotation.PostConstruct;
import lombok.extern.slf4j.Slf4j;
import org.springframework.ai.chat.messages.UserMessage;
import org.springframework.ai.chat.prompt.Prompt;
import org.springframework.ai.content.Media;
import org.springframework.ai.model.SimpleApiKey;
import org.springframework.ai.openai.OpenAiChatModel;
import org.springframework.ai.openai.OpenAiChatOptions;
import org.springframework.ai.openai.api.OpenAiApi;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.core.io.ByteArrayResource;
import org.springframework.http.client.SimpleClientHttpRequestFactory;
import org.springframework.stereotype.Service;
import org.springframework.util.MimeType;
import org.springframework.util.MimeTypeUtils;
import org.springframework.web.client.RestClient;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;

/**
 * 多模态识别服务（M5，图片 → 文本描述）。
 *
 * <p>独立 OpenAiChatModel（OpenAI 兼容端点，原 DashScope qwen VL 系，现智谱 GLM-5.3-Flash），与主模型 MiniMax 分离。
 * 刻意用 JDK HttpURLConnection（SimpleClientHttpRequestFactory）实现——规避 Reactor Netty
 * 出站 buffer 对大 base64 图片 body 的卡死问题（原版同款决策）。
 * Bean 只在配置了 multimodal.api-key 时创建；AnalyzeFileTool 对 Bean 缺失有降级提示。
 */
@Slf4j
@Service
@ConditionalOnProperty(name = "data-agent.multimodal.api-key")
public class MultimodalService {

    private static final String IMAGE_PROMPT =
            "请精简且全面的描述这张图片的内容，包括场景、对象、布局、颜色、文字信息，"
                    + "直接输出纯文本描述，不要多余解释和说明，不要使用换行符或特殊符号";

    @Value("${data-agent.multimodal.base-url}")
    private String baseUrl;

    @Value("${data-agent.multimodal.api-key}")
    private String apiKey;

    @Value("${data-agent.multimodal.model:qwen-vl-max}")
    private String model;

    /** chat/completions 路径（智谱 v4 等非标准端点需覆盖，默认 OpenAI 标准 /v1/chat/completions） */
    @Value("${data-agent.multimodal.completions-path:/v1/chat/completions}")
    private String completionsPath;

    @Value("${data-agent.multimodal.temperature:0.2}")
    private double temperature;

    /** HTTP 总超时（连接 + 读取），默认 60s */
    @Value("${data-agent.multimodal.timeout-seconds:60}")
    private long timeoutSeconds;

    private OpenAiChatModel multimodalChatModel;

    @PostConstruct
    void init() {
        SimpleClientHttpRequestFactory factory = new SimpleClientHttpRequestFactory();
        factory.setConnectTimeout(Duration.ofSeconds(10));
        factory.setReadTimeout(Duration.ofSeconds(timeoutSeconds));

        multimodalChatModel = OpenAiChatModel.builder()
                .openAiApi(OpenAiApi.builder()
                        .restClientBuilder(RestClient.builder().requestFactory(factory))
                        .baseUrl(baseUrl)
                        .apiKey(new SimpleApiKey(apiKey))
                        .completionsPath(completionsPath)
                        .build())
                .defaultOptions(OpenAiChatOptions.builder()
                        .model(model)
                        .temperature(temperature)
                        .build())
                .build();
        log.info("[file] 多模态模型初始化完成: {} @ {} | timeout={}s", model, baseUrl, timeoutSeconds);
    }

    /**
     * 调多模态模型识别图片字节流，输出纯文本描述。
     *
     * @param bytes    图片字节（来自 MinIO 下载）
     * @param fileName 原始文件名（MIME 推断）
     */
    public String imageToText(byte[] bytes, String fileName) {
        if (bytes == null || bytes.length == 0) {
            return "[图片内容为空]";
        }
        try {
            ByteArrayResource resource = new ByteArrayResource(bytes);
            UserMessage userMessage = UserMessage.builder()
                    .text(IMAGE_PROMPT)
                    .media(List.of(new Media(detectMimeType(fileName), resource)))
                    .build();
            String resp = multimodalChatModel.call(new Prompt(List.of(userMessage)))
                    .getResult().getOutput().getText();
            if (resp == null || resp.trim().isEmpty()) {
                return "[无法识别图片内容]";
            }
            log.info("[file] 图片识别完成: {} | 描述长度={}", fileName, resp.length());
            return resp.trim();
        } catch (Exception e) {
            throw new RuntimeException("图片识别失败: " + e.getMessage(), e);
        }
    }

    /**
     * 多图结构化推理入参封装。
     */
    public record ImagePayload(byte[] bytes, String mimeType) {
    }

    /**
     * 一次请求发送多张图片 + 自定义结构化提示词（沿用 SimpleClientHttpRequestFactory 规避大 base64 卡死）。
     *
     * @param images      图片列表（建议每批 ≤ 4 张）
     * @param promptText  结构化推理提示词
     * @param temperature 采样温度（为 null 时使用默认配置）
     * @return 模型原始响应文本
     */
    public String callMultiImage(List<ImagePayload> images, String promptText, Double temperature) {
        if (images == null || images.isEmpty()) {
            throw new IllegalArgumentException("多图识别图片列表不能为空");
        }
        List<Media> mediaList = new ArrayList<>(images.size());
        for (ImagePayload img : images) {
            if (img == null || img.bytes() == null || img.bytes().length == 0) {
                continue;
            }
            MimeType mime = (img.mimeType() != null && !img.mimeType().isBlank())
                    ? MimeType.valueOf(img.mimeType())
                    : MimeTypeUtils.IMAGE_JPEG;
            mediaList.add(new Media(mime, new ByteArrayResource(img.bytes())));
        }
        if (mediaList.isEmpty()) {
            throw new IllegalArgumentException("有效图片字节不能为空");
        }

        UserMessage userMessage = UserMessage.builder()
                .text(promptText != null ? promptText : IMAGE_PROMPT)
                .media(mediaList)
                .build();

        OpenAiChatOptions callOptions = OpenAiChatOptions.builder()
                .model(model)
                .temperature(temperature != null ? temperature : this.temperature)
                .build();

        String resp = multimodalChatModel.call(new Prompt(List.of(userMessage), callOptions))
                .getResult().getOutput().getText();
        log.info("[file] 多图视觉推理完成: imageCount={} | 响应长度={}",
                mediaList.size(), resp == null ? 0 : resp.length());
        return resp == null ? "" : resp.trim();
    }

    private MimeType detectMimeType(String fileName) {
        if (fileName != null) {
            String lower = fileName.toLowerCase();
            if (lower.endsWith(".png")) return MimeTypeUtils.IMAGE_PNG;
            if (lower.endsWith(".jpg") || lower.endsWith(".jpeg")) return MimeTypeUtils.IMAGE_JPEG;
            if (lower.endsWith(".gif")) return MimeTypeUtils.IMAGE_GIF;
            if (lower.endsWith(".bmp")) return MimeType.valueOf("image/bmp");
            if (lower.endsWith(".webp")) return MimeType.valueOf("image/webp");
        }
        return MimeTypeUtils.IMAGE_JPEG;
    }
}
