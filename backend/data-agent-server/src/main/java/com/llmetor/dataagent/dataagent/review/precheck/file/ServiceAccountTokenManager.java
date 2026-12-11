package com.llmetor.dataagent.dataagent.review.precheck.file;

import com.llmetor.dataagent.auth.service.HuaxiAuthService;
import lombok.extern.slf4j.Slf4j;

import java.time.LocalDateTime;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Supplier;

/**
 * 服务账号 Token 管理器（阶段 2 D1）。
 *
 * <p>复用 {@link HuaxiAuthService} 同库签发长效 Token（默认 30 天），两级防护：</p>
 * <ul>
 *   <li><b>单飞加锁（SingleFlight）</b>：10 线程并发遇 401 时仅在锁内真实重登 1 次，
 *       其余线程在 3s 去抖窗口内直接搭便车复用新 Token（TC-303：登录次数严格 == 1）；</li>
 *   <li><b>认证熔断（GAP-14）</b>：连续 3 次重登失败（账号密码被改/账号禁用）→ 熔断 60s
 *       快速失败并告警，防止 15s 轮询反复触发重登把账号锁死。</li>
 * </ul>
 */
@Slf4j
public class ServiceAccountTokenManager {

    /** 有效期安全边际：临近过期提前换新，避免临界 401 */
    private static final long TOKEN_SAFETY_MARGIN_SECONDS = 60;
    /** 单飞去抖窗口：该窗口内的 refresh 直接复用刚刷新的 Token */
    private static final long REFRESH_DEBOUNCE_MILLIS = 3_000;
    /** 连续重登失败熔断阈值 */
    private static final int CIRCUIT_FAILURE_THRESHOLD = 3;
    /** 熔断冷却时长（秒） */
    private static final long CIRCUIT_COOLDOWN_SECONDS = 60;

    private final Supplier<String> tokenSupplier;
    private final long tokenValidSeconds;

    private String cachedToken;
    private LocalDateTime cachedExpireAt;
    /** 最近一次「401 触发的单飞重登」时间戳（仅 refresh 路径写入，与常规登录互不影响） */
    private volatile long lastUnauthorizedRefreshMillis;
    private final AtomicInteger consecutiveFailures = new AtomicInteger();
    private volatile LocalDateTime circuitOpenUntil;

    /** 生产构造：包装 HuaxiAuthService 自动登录（tokenValidDays 与签发口径一致） */
    public ServiceAccountTokenManager(HuaxiAuthService authService, String username, String password, int tokenValidDays) {
        this(() -> authService.login(username, password).getToken(),
                tokenValidDays * 24L * 3600L);
    }

    /** 测试缝：直接注入 Token 供给器（可统计登录次数） */
    public ServiceAccountTokenManager(Supplier<String> tokenSupplier, long tokenValidSeconds) {
        this.tokenSupplier = tokenSupplier;
        this.tokenValidSeconds = tokenValidSeconds;
    }

    /** 获取可用 Token：缓存未过期直接复用，否则登录换新 */
    public synchronized String getValidToken() {
        if (isCircuitOpen()) {
            throw new HuaxiFileFetchException(HuaxiFileFetchException.AUTH_CIRCUIT_OPEN,
                    "服务账号连续重登失败已熔断（冷却至 " + circuitOpenUntil + "）");
        }
        if (cachedToken != null && cachedExpireAt != null
                && cachedExpireAt.minusSeconds(TOKEN_SAFETY_MARGIN_SECONDS).isAfter(LocalDateTime.now())) {
            return cachedToken;
        }
        return doLogin();
    }

    /**
     * 401 单飞加锁重登：同一时刻仅 1 个线程真实登录；去抖窗口内的并发 401 线程复用刚刷新的 Token。
     *
     * @throws HuaxiFileFetchException 熔断开启（AUTH_CIRCUIT_OPEN）或登录失败
     */
    public synchronized String refreshWithSingleFlightLock() {
        if (isCircuitOpen()) {
            throw new HuaxiFileFetchException(HuaxiFileFetchException.AUTH_CIRCUIT_OPEN,
                    "服务账号连续重登失败已熔断（冷却至 " + circuitOpenUntil + "）");
        }
        long sinceLast = System.currentTimeMillis() - lastUnauthorizedRefreshMillis;
        if (cachedToken != null && sinceLast >= 0 && sinceLast < REFRESH_DEBOUNCE_MILLIS) {
            // 其他线程刚刚完成 401 重登：直接搭便车（保证并发 401 场景登录次数严格为 1）
            return cachedToken;
        }
        String token = doLogin();
        lastUnauthorizedRefreshMillis = System.currentTimeMillis();
        return token;
    }

    /** 熔断是否开启（运维自检用） */
    public boolean isCircuitOpen() {
        LocalDateTime openUntil = circuitOpenUntil;
        return openUntil != null && openUntil.isAfter(LocalDateTime.now());
    }

    private String doLogin() {
        try {
            String token = tokenSupplier.get();
            if (token == null || token.isBlank()) {
                throw new HuaxiFileFetchException(HuaxiFileFetchException.UNAUTHORIZED, "登录返回空 Token");
            }
            cachedToken = token;
            cachedExpireAt = LocalDateTime.now().plusSeconds(tokenValidSeconds);
            consecutiveFailures.set(0);
            log.info("[precheck-fetch] 服务账号登录成功并缓存 Token（有效期 {}s）", tokenValidSeconds);
            return token;
        } catch (HuaxiFileFetchException e) {
            throw afterFailure(e);
        } catch (RuntimeException e) {
            throw afterFailure(new HuaxiFileFetchException(HuaxiFileFetchException.UNAUTHORIZED,
                    "服务账号登录失败: " + e.getMessage(), e));
        }
    }

    private HuaxiFileFetchException afterFailure(HuaxiFileFetchException e) {
        int failures = consecutiveFailures.incrementAndGet();
        if (failures >= CIRCUIT_FAILURE_THRESHOLD) {
            circuitOpenUntil = LocalDateTime.now().plusSeconds(CIRCUIT_COOLDOWN_SECONDS);
            log.error("[precheck-fetch] ⚠️ 服务账号连续 {} 次重登失败，触发认证熔断 {}s（请检查账号密码是否被修改/禁用）",
                    failures, CIRCUIT_COOLDOWN_SECONDS);
        } else {
            log.warn("[precheck-fetch] 服务账号登录失败（{}/{}）: {}", failures, CIRCUIT_FAILURE_THRESHOLD, e.getMessage());
        }
        return e;
    }
}
