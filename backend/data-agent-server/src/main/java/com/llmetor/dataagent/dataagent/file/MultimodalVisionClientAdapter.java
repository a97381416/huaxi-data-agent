package com.llmetor.dataagent.dataagent.file;

import com.llmetor.dataagent.common.docinspect.vision.VisionModelClient;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnBean;
import org.springframework.stereotype.Component;
import org.springframework.web.client.HttpStatusCodeException;
import org.springframework.web.client.ResourceAccessException;

import java.net.SocketTimeoutException;
import java.util.List;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeoutException;
import java.util.function.LongConsumer;

/**
 * {@link VisionModelClient} 的默认多模态桥接适配器（接入现有 {@link MultimodalService}）。
 *
 * <p>内建生产级并发与稳定性保护：
 * <ul>
 *     <li>独立全局并发信号量（默认 {@code vlm-max-concurrency = 3}），与在线对话物理隔离；</li>
 *     <li>遇 429 / 5xx / 超时等瞬态故障按指数退避（2s → 5s）最多重试 2 次，退避等待期间释放信号量不占坑。</li>
 * </ul>
 */
@Slf4j
@Component
@ConditionalOnBean(MultimodalService.class)
public class MultimodalVisionClientAdapter implements VisionModelClient {

    private static final long[] DEFAULT_RETRY_BACKOFF_MS = {2000L, 5000L};

    private final MultimodalService multimodalService;
    private final Semaphore concurrencySemaphore;
    private final long[] retryBackoffMs;
    private final LongConsumer sleeper;

    @Autowired
    public MultimodalVisionClientAdapter(
            MultimodalService multimodalService,
            @Value("${data-agent.docinspect.vlm-max-concurrency:3}") int maxConcurrency) {
        this(multimodalService, maxConcurrency, DEFAULT_RETRY_BACKOFF_MS, MultimodalVisionClientAdapter::defaultSleep);
    }

    /**
     * 包级构造器，供单元测试注入自定义并发数与快速退避策略。
     */
    MultimodalVisionClientAdapter(MultimodalService multimodalService,
                                  int maxConcurrency,
                                  long[] retryBackoffMs,
                                  LongConsumer sleeper) {
        this.multimodalService = multimodalService;
        this.concurrencySemaphore = new Semaphore(Math.max(1, maxConcurrency), true);
        this.retryBackoffMs = retryBackoffMs != null ? retryBackoffMs.clone() : DEFAULT_RETRY_BACKOFF_MS;
        this.sleeper = sleeper != null ? sleeper : MultimodalVisionClientAdapter::defaultSleep;
    }

    @Override
    public String callMultiImageJson(List<ImagePart> images, String prompt, double temperature) {
        List<MultimodalService.ImagePayload> payloads = images.stream()
                .map(p -> new MultimodalService.ImagePayload(p.bytes(), p.mimeType()))
                .toList();

        int maxAttempts = retryBackoffMs.length + 1;
        RuntimeException lastException = null;

        for (int attempt = 1; attempt <= maxAttempts; attempt++) {
            boolean acquired = false;
            try {
                concurrencySemaphore.acquire();
                acquired = true;
                return multimodalService.callMultiImage(payloads, prompt, temperature);
            } catch (InterruptedException ie) {
                Thread.currentThread().interrupt();
                throw new RuntimeException("VLM 调用等待并发许可被中断", ie);
            } catch (RuntimeException ex) {
                lastException = ex;
                boolean canRetry = attempt < maxAttempts && isRetryable(ex);
                if (!canRetry) {
                    throw ex;
                }
                long delayMs = retryBackoffMs[attempt - 1];
                log.warn("[docinspect] VLM 调用瞬态异常，准备第 {}/{} 次重试（退避 {}ms）: {}",
                        attempt, retryBackoffMs.length, delayMs, ex.getMessage());
                // 先释放信号量再退避等待，避免占住并发槽位拖慢其他请求
                concurrencySemaphore.release();
                acquired = false;
                sleeper.accept(delayMs);
            } finally {
                if (acquired) {
                    concurrencySemaphore.release();
                }
            }
        }
        throw lastException != null ? lastException : new RuntimeException("VLM 调用失败");
    }

    @Override
    public boolean isAvailable() {
        return multimodalService != null;
    }

    boolean isRetryable(Throwable ex) {
        Throwable curr = ex;
        while (curr != null) {
            if (curr instanceof HttpStatusCodeException httpEx) {
                int code = httpEx.getStatusCode().value();
                if (code == 429 || (code >= 500 && code < 600)) {
                    return true;
                }
            }
            if (curr instanceof ResourceAccessException
                    || curr instanceof SocketTimeoutException
                    || curr instanceof TimeoutException) {
                return true;
            }
            String msg = curr.getMessage();
            if (msg != null) {
                String lower = msg.toLowerCase();
                if (lower.contains("429")
                        || lower.contains("too many requests")
                        || lower.contains("rate limit")
                        || lower.contains("timeout")
                        || lower.contains("timed out")
                        || lower.contains("500")
                        || lower.contains("502")
                        || lower.contains("503")
                        || lower.contains("504")
                        || lower.contains("service unavailable")
                        || lower.contains("bad gateway")) {
                    return true;
                }
            }
            curr = curr.getCause();
        }
        return false;
    }

    private static void defaultSleep(long ms) {
        if (ms <= 0) {
            return;
        }
        try {
            Thread.sleep(ms);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new RuntimeException("VLM 重试退避等待被中断", e);
        }
    }
}
