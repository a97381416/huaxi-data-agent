package com.llmetor.dataagent.dataagent.file;

import com.llmetor.dataagent.common.docinspect.vision.VisionModelClient;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyDouble;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * TC-3.5 补充：MultimodalVisionClientAdapter 指数退避重试（429/5xx，最多重试 2 次）与全局并发信号量门禁测试。
 */
class MultimodalVisionClientAdapterTest {

    private static final List<VisionModelClient.ImagePart> SAMPLE_IMAGES =
            List.of(new VisionModelClient.ImagePart(1, new byte[]{1, 2, 3}, "image/jpeg"));

    @Test
    void retriesTwiceWithExponentialBackoffOn429AndSucceedsOnThirdAttempt() {
        MultimodalService mockService = Mockito.mock(MultimodalService.class);
        when(mockService.callMultiImage(any(), anyString(), anyDouble()))
                .thenThrow(new RuntimeException("HTTP 429 Too Many Requests"))
                .thenThrow(new RuntimeException("503 Service Unavailable"))
                .thenReturn("{\"sealCheck\":{\"hasSeal\":true}}");

        List<Long> recordedDelays = new ArrayList<>();
        MultimodalVisionClientAdapter adapter = new MultimodalVisionClientAdapter(
                mockService, 3, new long[]{2000L, 5000L}, recordedDelays::add);

        String resp = adapter.callMultiImageJson(SAMPLE_IMAGES, "check seal", 0.1d);

        assertEquals("{\"sealCheck\":{\"hasSeal\":true}}", resp);
        assertEquals(List.of(2000L, 5000L), recordedDelays, "遇 429/503 应按 2s → 5s 退避重试 2 次");
        verify(mockService, times(3)).callMultiImage(any(), anyString(), anyDouble());
    }

    @Test
    void stopsAfterTwoRetriesWhen429Persists() {
        MultimodalService mockService = Mockito.mock(MultimodalService.class);
        when(mockService.callMultiImage(any(), anyString(), anyDouble()))
                .thenThrow(new RuntimeException("HTTP 429 Too Many Requests"));

        List<Long> recordedDelays = new ArrayList<>();
        MultimodalVisionClientAdapter adapter = new MultimodalVisionClientAdapter(
                mockService, 3, new long[]{2000L, 5000L}, recordedDelays::add);

        assertThrows(RuntimeException.class,
                () -> adapter.callMultiImageJson(SAMPLE_IMAGES, "check seal", 0.1d));

        assertEquals(List.of(2000L, 5000L), recordedDelays);
        verify(mockService, times(3)).callMultiImage(any(), anyString(), anyDouble());
    }

    @Test
    void enforcesGlobalConcurrencySemaphoreLimit() throws Exception {
        int maxConcurrency = 3;
        AtomicInteger active = new AtomicInteger(0);
        AtomicInteger peakActive = new AtomicInteger(0);

        MultimodalService slowService = Mockito.mock(MultimodalService.class);
        when(slowService.callMultiImage(any(), anyString(), anyDouble())).thenAnswer(inv -> {
            int cur = active.incrementAndGet();
            peakActive.accumulateAndGet(cur, Math::max);
            Thread.sleep(60);
            active.decrementAndGet();
            return "{}";
        });

        MultimodalVisionClientAdapter adapter = new MultimodalVisionClientAdapter(
                slowService, maxConcurrency, new long[]{10L}, ms -> {});

        int workers = 6;
        ExecutorService pool = Executors.newFixedThreadPool(workers);
        CountDownLatch startGate = new CountDownLatch(1);
        List<Future<String>> futures = new ArrayList<>();
        try {
            for (int i = 0; i < workers; i++) {
                futures.add(pool.submit(() -> {
                    startGate.await();
                    return adapter.callMultiImageJson(SAMPLE_IMAGES, "prompt", 0.1d);
                }));
            }
            startGate.countDown();
            for (Future<String> f : futures) {
                assertEquals("{}", f.get());
            }
        } finally {
            pool.shutdownNow();
        }

        assertTrue(peakActive.get() <= maxConcurrency,
                "并发数不得超过全局信号量上限 " + maxConcurrency + "，实际峰值=" + peakActive.get());
        assertEquals(0, active.get());
    }
}
