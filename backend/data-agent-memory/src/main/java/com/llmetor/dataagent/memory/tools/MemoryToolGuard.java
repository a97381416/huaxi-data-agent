package com.llmetor.dataagent.memory.tools;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * 单轮记忆工具调用次数护栏（默认每轮最多 3 次，防 AI 陷入反复检索死循环）。
 */
public class MemoryToolGuard {

    private record Bucket(AtomicInteger count, long createdAtMs) {
    }

    private static final long BUCKET_TTL_MS = 10 * 60_000L;
    private final Map<String, Bucket> buckets = new ConcurrentHashMap<>();

    public boolean tryAcquire(String turnKey, int maxCalls) {
        if (maxCalls <= 0) {
            return false;
        }
        long now = System.currentTimeMillis();
        if (buckets.size() > 512) {
            buckets.entrySet().removeIf(e -> now - e.getValue().createdAtMs() > BUCKET_TTL_MS);
        }
        Bucket bucket = buckets.compute(turnKey, (k, existing) -> {
            if (existing == null || now - existing.createdAtMs() > BUCKET_TTL_MS) {
                return new Bucket(new AtomicInteger(0), now);
            }
            return existing;
        });
        return bucket.count().incrementAndGet() <= maxCalls;
    }
}
