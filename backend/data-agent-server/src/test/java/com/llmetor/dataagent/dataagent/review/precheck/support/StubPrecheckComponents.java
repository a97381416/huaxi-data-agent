package com.llmetor.dataagent.dataagent.review.precheck.support;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.llmetor.dataagent.common.docinspect.DocInspector;
import com.llmetor.dataagent.common.docinspect.vision.VisionModelClient;
import com.llmetor.dataagent.dataagent.review.precheck.EntryPrecheckPipeline;
import com.llmetor.dataagent.dataagent.review.precheck.PrecheckProperties;
import com.llmetor.dataagent.dataagent.review.precheck.PrecheckSummaryAggregator;
import com.llmetor.dataagent.dataagent.review.precheck.cache.PrecheckCacheStore;
import com.llmetor.dataagent.dataagent.review.precheck.file.HuaxiFileFetchException;
import com.llmetor.dataagent.dataagent.review.precheck.file.HuaxiFileFetchService;
import com.llmetor.dataagent.dataagent.review.precheck.file.ServiceAccountTokenManager;
import com.llmetor.dataagent.dataagent.review.precheck.judge.PrecheckJudgeService;
import com.llmetor.dataagent.dataagent.review.precheck.poll.HuaxiTaskReadRepository;
import com.llmetor.dataagent.dataagent.review.rule.JdbcReviewRuleReader;
import com.llmetor.dataagent.dataagent.review.rule.RuleCodeMatcher;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.model.Generation;
import org.springframework.ai.chat.prompt.Prompt;
import reactor.core.publisher.Flux;

import javax.sql.DataSource;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * 预审引擎单测打桩工厂：一根线接好「打桩下载器 + 打桩 VLM + 打桩 LLM + 真实缓存/流水线」全链路，
 * 供 Pipeline / WorkerPool / 集成联调测试复用（H2 内存库，零云端依赖）。
 */
public final class StubPrecheckComponents {

    /** 捕获 Prompt 并按队列吐出预置响应的打桩 ChatModel（默认永远返回绿灯 JSON） */
    public static class QueueChatModel implements ChatModel {
        public static final String GREEN_JSON = "{\"light_color\":\"GREEN\",\"suggest_action\":\"APPROVE\","
                + "\"evidence_summary\":\"[第1页] 文号与总投资与台账摘要一致，未见异常\",\"prefill_pm_opinion\":\"同意通过。\"}";
        public static final String RED_JSON = "{\"light_color\":\"RED\",\"suggest_action\":\"REJECT\","
                + "\"evidence_summary\":\"上次退回事项仍未整改\",\"prefill_pm_opinion\":\"请整改后重新提交。\"}";

        public final Deque<String> responses = new ArrayDeque<>(List.of(GREEN_JSON));
        public final List<String> prompts = new ArrayList<>();
        public final AtomicInteger callCount = new AtomicInteger();
        public volatile RuntimeException failureToThrow;

        public QueueChatModel(String... responses) {
            this.responses.clear();
            for (String r : responses) {
                this.responses.add(r);
            }
        }

        @Override
        public ChatResponse call(Prompt prompt) {
            callCount.incrementAndGet();
            prompts.add(prompt.getInstructions().stream()
                    .map(m -> m.getText() == null ? "" : m.getText())
                    .reduce("", (a, b) -> a + "\n---\n" + b));
            if (failureToThrow != null) {
                throw failureToThrow;
            }
            String next = responses.isEmpty() ? GREEN_JSON : responses.poll();
            return new ChatResponse(List.of(new Generation(new AssistantMessage(next))));
        }

        @Override
        public Flux<ChatResponse> stream(Prompt prompt) {
            throw new UnsupportedOperationException("预审裁判为单次 call，不走流式");
        }

        /** 全部 Prompt 拼接文本中是否包含指定片段 */
        public boolean anyPromptContains(String fragment) {
            return prompts.stream().anyMatch(p -> p.contains(fragment));
        }
    }

    /** 按 URL 关键字路由字节流的打桩下载器（未命中路由默认 404；统计调用次数） */
    public static class RouteDownloader implements HuaxiFileFetchService.ServiceFileDownloader {
        public final Map<String, byte[]> routes = new LinkedHashMap<>();
        public final AtomicInteger callCount = new AtomicInteger();

        public RouteDownloader() {
        }

        public RouteDownloader route(String urlKeyword, byte[] bytes) {
            routes.put(urlKeyword, bytes);
            return this;
        }

        @Override
        public byte[] download(String fileUrl, String accessToken) {
            callCount.incrementAndGet();
            for (Map.Entry<String, byte[]> e : routes.entrySet()) {
                if (fileUrl.contains(e.getKey())) {
                    return e.getValue();
                }
            }
            throw new HuaxiFileFetchException(HuaxiFileFetchException.NOT_FOUND,
                    "打桩下载器未命中路由: " + fileUrl);
        }
    }

    /** 打桩 VLM（返回最小合法 sealCheck；常规文本链路不触发视觉分支，仅满足装配） */
    public static class StubVisionClient implements VisionModelClient {
        @Override
        public String callMultiImageJson(List<ImagePart> images, String prompt, double temperature) {
            return "{\"sealCheck\":{\"hasSeal\":true,\"isRedSeal\":false,\"seals\":[],"
                    + "\"matchesExpectedTarget\":false,\"confidence\":\"LOW\",\"evidence\":\"stub\"}}";
        }
    }

    public final PrecheckProperties properties;
    public final QueueChatModel chatModel;
    public final RouteDownloader downloader;
    public final PrecheckCacheStore cacheStore;
    public final HuaxiFileFetchService fetchService;
    public final DocInspector docInspector;
    public final PrecheckJudgeService judgeService;
    public final PrecheckSummaryAggregator aggregator;
    public final EntryPrecheckPipeline pipeline;
    public final RuleCodeMatcher matcher;
    public final HuaxiTaskReadRepository repository;

    private StubPrecheckComponents(Builder b, DataSource ds) {
        this.properties = b.properties;
        this.chatModel = b.chatModel;
        this.downloader = b.downloader;
        this.cacheStore = new PrecheckCacheStore(ds);
        this.fetchService = new HuaxiFileFetchService(properties,
                new ServiceAccountTokenManager(() -> "stub-token", 3600), downloader,
                new com.llmetor.dataagent.dataagent.review.precheck.file.DirectStorageFileFetcher(
                        in -> { throw new HuaxiFileFetchException(
                                HuaxiFileFetchException.IO_ERROR, "单测不触达直连存储"); }, 1));
        this.docInspector = new DocInspector(new StubVisionClient());
        this.judgeService = new PrecheckJudgeService(chatModel,
                new java.util.concurrent.Semaphore(properties.getLlmMaxConcurrency()), new ObjectMapper());
        this.repository = new HuaxiTaskReadRepository(ds);
        this.aggregator = new PrecheckSummaryAggregator(cacheStore, repository, properties, new ObjectMapper());
        this.pipeline = new EntryPrecheckPipeline(properties, fetchService, docInspector,
                judgeService, cacheStore, new ObjectMapper());
        this.matcher = new RuleCodeMatcher(new JdbcReviewRuleReader(ds), repository);
    }

    public static Builder builder(DataSource ds) {
        return new Builder(ds);
    }

    public static final class Builder {
        private final DataSource ds;
        private final PrecheckProperties properties = new PrecheckProperties();
        private QueueChatModel chatModel = new QueueChatModel();
        private RouteDownloader downloader = new RouteDownloader();

        private Builder(DataSource ds) {
            this.ds = ds;
            properties.setWorkerThreads(0); // 不自动启动消费循环（测试手工 processJob）
        }

        public Builder chatModel(QueueChatModel model) {
            this.chatModel = model;
            return this;
        }

        public Builder downloader(RouteDownloader downloader) {
            this.downloader = downloader;
            return this;
        }

        public Builder allowConfidentialCloud(boolean allow) {
            properties.setAllowConfidentialCloud(allow);
            return this;
        }

        public StubPrecheckComponents build() {
            return new StubPrecheckComponents(this, ds);
        }
    }
}
