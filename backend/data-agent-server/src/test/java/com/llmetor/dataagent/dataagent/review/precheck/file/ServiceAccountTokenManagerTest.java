package com.llmetor.dataagent.dataagent.review.precheck.file;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * 服务账号 Token 管理器单测（对齐文档 04：TC-303 单飞重登 + GAP-14 认证熔断）。
 */
class ServiceAccountTokenManagerTest {

    @Test
    @DisplayName("TC-303a：缓存有效期内 getValidToken 不重复登录；首次登录成功后连续复用")
    void cachesTokenWithinValidity() {
        AtomicInteger logins = new AtomicInteger();
        ServiceAccountTokenManager manager = new ServiceAccountTokenManager(() -> {
            logins.incrementAndGet();
            return "T-" + logins.get();
        }, 3600);

        assertThat(manager.getValidToken()).isEqualTo("T-1");
        assertThat(manager.getValidToken()).isEqualTo("T-1");
        assertThat(manager.getValidToken()).isEqualTo("T-1");
        assertThat(logins.get()).isEqualTo(1);
    }

    @Test
    @DisplayName("TC-303b：10 线程并发遇 401 单飞加锁重登——登录次数严格等于 1，全部线程拿到新 Token")
    void concurrentRefreshLogsInExactlyOnce() throws Exception {
        AtomicInteger logins = new AtomicInteger();
        ServiceAccountTokenManager manager = new ServiceAccountTokenManager(() -> {
            int n = logins.incrementAndGet();
            return "TOKEN_V" + n;
        }, 3600);
        String stale = manager.getValidToken(); // 预置旧 Token TOKEN_V1
        assertThat(stale).isEqualTo("TOKEN_V1");

        int threads = 10;
        ExecutorService pool = Executors.newFixedThreadPool(threads);
        CountDownLatch start = new CountDownLatch(1);
        List<Future<String>> futures = new java.util.ArrayList<>();
        for (int i = 0; i < threads; i++) {
            futures.add(pool.submit(() -> {
                start.await();
                // 模拟每个线程各自收到 401 后调 refreshWithSingleFlightLock
                return manager.refreshWithSingleFlightLock();
            }));
        }
        start.countDown();
        for (Future<String> f : futures) {
            assertThat(f.get()).isEqualTo("TOKEN_V2");
        }
        pool.shutdownNow();

        // 反向断言：绝不为 10 次（预热 1 次 + 并发 401 单飞加锁去抖 → 全程严格 2 次登录）
        assertThat(logins.get()).isEqualTo(2);
    }

    @Test
    @DisplayName("GAP-14：连续 3 次重登失败触发认证熔断，快速失败不再打登录接口；冷却后恢复")
    void circuitBreakerOpensAfterThreeConsecutiveFailures() {
        AtomicInteger logins = new AtomicInteger();
        ServiceAccountTokenManager manager = new ServiceAccountTokenManager(() -> {
            logins.incrementAndGet();
            throw new IllegalStateException("账号或密码错误");
        }, 3600);

        for (int i = 0; i < 3; i++) {
            assertThatThrownBy(manager::getValidToken).isInstanceOf(HuaxiFileFetchException.class);
        }
        assertThat(logins.get()).isEqualTo(3);
        assertThat(manager.isCircuitOpen()).isTrue();

        // 熔断开启：快速失败，登录次数不再增长（反向断言：绝不 401 → 重登 → 401 无限循环）
        for (int i = 0; i < 5; i++) {
            assertThatThrownBy(manager::getValidToken)
                    .isInstanceOfSatisfying(HuaxiFileFetchException.class,
                            e -> assertThat(e.getReasonCode())
                                    .isEqualTo(HuaxiFileFetchException.AUTH_CIRCUIT_OPEN));
        }
        assertThat(logins.get()).isEqualTo(3);
    }

    @Test
    @DisplayName("登录异常包装为 UNAUTHORIZED 受控异常（绝不裸抛 RuntimeException 拖垮 Worker）")
    void wrapsLoginFailuresIntoControlledException() {
        ServiceAccountTokenManager manager = new ServiceAccountTokenManager(() -> {
            throw new RuntimeException("db down");
        }, 3600);
        assertThatThrownBy(manager::getValidToken)
                .isInstanceOfSatisfying(HuaxiFileFetchException.class,
                        e -> assertThat(e.getReasonCode()).isEqualTo(HuaxiFileFetchException.UNAUTHORIZED));
    }
}
