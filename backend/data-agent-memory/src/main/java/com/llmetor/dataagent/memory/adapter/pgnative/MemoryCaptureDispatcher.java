package com.llmetor.dataagent.memory.adapter.pgnative;

import com.llmetor.dataagent.memory.config.MemoryProperties;
import com.llmetor.dataagent.memory.spi.TurnRecord;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.DisposableBean;

import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;

/**
 * 终态异步蒸馏派发器（复刻 DetectDispatcher 范式）：
 * 有界队列 + 守护线程 + 自吞异常 0ms 不阻塞主对话；队列满时静默丢弃交由 MemorySweepJob 兜底。
 */
@Slf4j
public class MemoryCaptureDispatcher implements DisposableBean {

    private final MemoryDistillPipeline pipeline;
    private final ThreadPoolExecutor executor;

    public MemoryCaptureDispatcher(MemoryDistillPipeline pipeline, MemoryProperties properties) {
        this.pipeline = pipeline;
        int capacity = Math.max(10, properties.getDistill().getQueueCapacity());
        this.executor = new ThreadPoolExecutor(
                1, 2, 60L, TimeUnit.SECONDS,
                new ArrayBlockingQueue<>(capacity),
                r -> {
                    Thread t = new Thread(r, "memory-distill");
                    t.setDaemon(true);
                    return t;
                },
                (r, pool) -> log.warn("[memory-distill] 异步蒸馏队列已满，丢弃本次投递（SweepJob 将兜底）"));
    }

    public void submit(TurnRecord turn) {
        if (turn == null) {
            return;
        }
        try {
            executor.execute(() -> {
                try {
                    pipeline.processTurn(turn);
                } catch (Exception e) {
                    log.warn("[memory-distill] 异步蒸馏执行异常（不影响主对话）: convId={}, err={}",
                            turn.conversationId(), e.getMessage());
                }
            });
        } catch (RejectedExecutionException ignored) {
            // 已在 RejectedExecutionHandler 打印 warn
        }
    }

    /** 显式主动存档（memory_save / 手动新增）后的 0ms 异步 L2/L3 维护投递，异常自吞不影响主对话 */
    public void submitSceneMaintenance(String tenantId, String userId, String agentScope, String sceneName) {
        if (userId == null || userId.isBlank()) {
            return;
        }
        try {
            executor.execute(() -> {
                try {
                    pipeline.maintainSceneAndPersona(tenantId, userId, agentScope, sceneName);
                } catch (Exception e) {
                    log.warn("[memory-distill] 显式存档后异步 L2/L3 维护异常（不影响主对话）: userId={}, scene={}, err={}",
                            userId, sceneName, e.getMessage());
                }
            });
        } catch (RejectedExecutionException ignored) {
            // 队列满时静默丢弃：L1 已落库，仅延迟 L2/L3 维护，后续蒸馏/SweepJob 会补齐
        }
    }

    @Override
    public void destroy() {
        executor.shutdown();
    }
}
