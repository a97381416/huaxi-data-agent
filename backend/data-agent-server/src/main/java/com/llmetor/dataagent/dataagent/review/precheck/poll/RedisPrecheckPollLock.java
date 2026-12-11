package com.llmetor.dataagent.dataagent.review.precheck.poll;

import lombok.extern.slf4j.Slf4j;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.util.UUID;

/**
 * Redis SETNX 分布式轮询锁。
 *
 * <p>拍板参数：TTL 12s（小于 15s 轮询间隔，进程崩溃后锁自动过期自愈）；
 * 拿锁失败即放弃本轮，不释放锁（由 TTL 自然过期）。本机 Redis 与华西共用实例，
 * 按 application-local.yml 约定加 {@code huaxi-data-agent:} 前缀防 key 冲突。</p>
 */
@Slf4j
@Component
public class RedisPrecheckPollLock implements PrecheckPollLock {

    static final String LOCK_KEY = "huaxi-data-agent:review:precheck:poll";
    static final Duration LOCK_TTL = Duration.ofSeconds(12);

    private final StringRedisTemplate redis;
    /** 实例标识（持锁人），便于排查是哪个实例在扫库 */
    private final String holder;

    public RedisPrecheckPollLock(StringRedisTemplate redis) {
        this.redis = redis;
        this.holder = UUID.randomUUID().toString().substring(0, 8);
    }

    @Override
    public boolean tryAcquire() {
        try {
            Boolean ok = redis.opsForValue().setIfAbsent(LOCK_KEY, holder, LOCK_TTL);
            return Boolean.TRUE.equals(ok);
        } catch (Exception e) {
            // Redis 不可用时降级放行单实例语义（多实例重复扫描由 PG 层 uk_precheck_job_active_dedup + SKIP LOCKED 兜底）
            log.warn("[precheck] 轮询锁获取失败（Redis 异常，本轮降级放行）：{}", e.getMessage());
            return true;
        }
    }
}
