package com.llmetor.dataagent.dataagent.review.precheck.queue;

import com.llmetor.dataagent.dataagent.review.precheck.EntryPrecheckPipeline;
import com.llmetor.dataagent.dataagent.review.precheck.PrecheckProperties;
import com.llmetor.dataagent.dataagent.review.precheck.PrecheckSummaryAggregator;
import com.llmetor.dataagent.dataagent.review.precheck.poll.HuaxiTaskReadRepository;
import com.llmetor.dataagent.dataagent.review.precheck.poll.LedgerEntryRow;
import com.llmetor.dataagent.dataagent.review.rule.EntryRulePlan;
import com.llmetor.dataagent.dataagent.review.rule.RuleCodeMatcher;
import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

import java.net.InetAddress;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * 预审 Worker 消费池（阶段 2/3 完整编排：抢单 → 逐条流水线 → 整单汇总 → 终态落库）。
 *
 * <p>反向禁止项（状态互斥表）：</p>
 * <ul>
 *   <li>禁止同一 Job 被多个 Worker 并发消费（SKIP LOCKED + CAS 抢单守护）；</li>
 *   <li>任务已撤回/办结（明细为空 / 写汇总前复查漂移）→ 立即 CANCELLED，禁止写回任何业务结果；</li>
 *   <li>系统级异常 → FAILED + 指数退避重排，禁止无限死循环重试；</li>
 *   <li>单条目故障隔离：流水线绝不抛异常，最差单条降级 🟡，绝不拖垮整单。</li>
 * </ul>
 *
 * <p>独立线程池物理隔离，绝不抢占白天在线对话资源（总规 §六.6）。</p>
 */
@Slf4j
@Component
public class PrecheckWorkerPool {

    private static final long IDLE_SLEEP_MS = 2000;

    private final PrecheckJobStore jobStore;
    private final RuleCodeMatcher ruleCodeMatcher;
    private final HuaxiTaskReadRepository huaxiRepository;
    private final PrecheckProperties properties;
    private final EntryPrecheckPipeline pipeline;
    private final PrecheckSummaryAggregator aggregator;

    private ExecutorService executor;
    private final AtomicInteger threadSeq = new AtomicInteger();
    private volatile String hostLabel = "local";

    public PrecheckWorkerPool(PrecheckJobStore jobStore,
                              RuleCodeMatcher ruleCodeMatcher,
                              HuaxiTaskReadRepository huaxiRepository,
                              PrecheckProperties properties,
                              EntryPrecheckPipeline pipeline,
                              PrecheckSummaryAggregator aggregator) {
        this.jobStore = jobStore;
        this.ruleCodeMatcher = ruleCodeMatcher;
        this.huaxiRepository = huaxiRepository;
        this.properties = properties;
        this.pipeline = pipeline;
        this.aggregator = aggregator;
    }

    @PostConstruct
    void start() {
        if (!properties.isEnabled()) {
            log.info("[precheck] 引擎开关关闭（data-agent.review.precheck.enabled=false），Worker 池不启动");
            return;
        }
        try {
            hostLabel = InetAddress.getLocalHost().getHostName();
        } catch (Exception ignore) {
            // 保底 local
        }
        int threads = Math.max(1, properties.getWorkerThreads());
        ThreadFactory factory = r -> {
            Thread t = new Thread(r, "review-precheck-worker-" + threadSeq.incrementAndGet());
            t.setDaemon(true);
            return t;
        };
        executor = Executors.newFixedThreadPool(threads, factory);
        for (int i = 0; i < threads; i++) {
            executor.submit(this::consumeLoop);
        }
        log.info("[precheck] Worker 池已启动 threads={} lease={}s", threads, properties.getLeaseSeconds());
    }

    @PreDestroy
    void stop() {
        if (executor != null) {
            executor.shutdownNow();
            log.info("[precheck] Worker 池已关闭");
        }
    }

    private void consumeLoop() {
        String workerId = hostLabel + "-" + Thread.currentThread().getName();
        while (!Thread.currentThread().isInterrupted()) {
            try {
                Optional<PrecheckJob> claimed = jobStore.claimNext(
                        workerId, properties.getLeaseSeconds(), LocalDateTime.now());
                if (claimed.isEmpty()) {
                    sleepQuietly(IDLE_SLEEP_MS);
                    continue;
                }
                processJob(claimed.get(), workerId);
            } catch (Exception e) {
                log.error("[precheck] Worker 消费循环异常（继续下一轮）", e);
                sleepQuietly(IDLE_SLEEP_MS);
            }
        }
    }

    /**
     * 单 Job 完整处理：逐条执行预审流水线（涉密/空缺闸门 → 缓存 → 解析/验章 → LLM 裁决 → 落条目缓存），
     * 每完成 1 条续租一次；全部完成后写前复查任务漂移 → 写整单 summary → 终态落库。
     *
     * <p>public 供跨包集成测试（PrecheckEngineIntegrationTest）手工驱动。</p>
     */
    public void processJob(PrecheckJob job, String workerId) {
        long begin = System.currentTimeMillis();
        try {
            Map<String, List<LedgerEntryRow>> grouped =
                    huaxiRepository.findEntriesByLedgers(List.of(job.getLedgerId()));
            List<LedgerEntryRow> entries = grouped.getOrDefault(job.getLedgerId(), List.of());

            // 任务撤回/办结防脏写：明细已被清空（非空单）→ 立即中止放弃落库
            if (entries.isEmpty() && job.getTotalEntries() != null && job.getTotalEntries() > 0) {
                jobStore.markCancelledByWorker(job.getId(), workerId,
                        "任务已撤回或台账明细为空，放弃预审落库", LocalDateTime.now());
                log.warn("[precheck] Job {} 取消（明细为空疑似撤回）ledger={}", job.getId(), job.getLedgerId());
                return;
            }

            List<EntryPrecheckPipeline.EntryOutcome> outcomes = new ArrayList<>(entries.size());
            boolean hasDegraded = false;
            int done = 0;
            for (LedgerEntryRow entry : entries) {
                EntryRulePlan plan = ruleCodeMatcher.resolve(entry.id(), entry.categoryCode(),
                        entry.categoryName(), job.getInstanceId(), job.getLedgerId());
                EntryPrecheckPipeline.EntryOutcome outcome = pipeline.process(
                        new EntryPrecheckPipeline.EntryContext(job, entry, plan));
                outcomes.add(outcome);
                if (EntryPrecheckPipeline.STATUS_DEGRADED.equals(outcome.status())) {
                    hasDegraded = true;
                }
                done++;
                if (done < entries.size()) {
                    // 单条完成即续租，防止长单执行中被判僵死回收
                    boolean renewed = jobStore.updateProgress(job.getId(), workerId, done,
                            properties.getLeaseRenewSeconds(), LocalDateTime.now());
                    if (!renewed) {
                        // 租约已被回收（宕机自愈场景）：本轮立即中止放弃落库，防双 Worker 竞态覆写（GAP-12）
                        log.warn("[precheck] Job {} 租约已被回收，旧 Worker 中止落库（防双写覆写）", job.getId());
                        return;
                    }
                }
            }

            // 写 summary 前最后一刻复查任务漂移（TC-703）；漂移 → CANCELLED 且绝不写 summary
            PrecheckSummaryAggregator.SummaryWrite summary = aggregator.writeSummary(job, outcomes);
            if (!summary.written() && "TASK_DRIFTED".equals(summary.skipReason())) {
                jobStore.markCancelledByWorker(job.getId(), workerId,
                        "任务在汇总落库前已被撤回/办结（防脏写），放弃 summary", LocalDateTime.now());
                return;
            }

            jobStore.complete(job.getId(), workerId, done, hasDegraded, LocalDateTime.now());
            log.info("[precheck] Job {} 完成 ledger={} trigger={} {}/{} 降级={} 耗时 {}ms",
                    job.getId(), job.getLedgerId(), job.getTriggerType(),
                    done, job.getTotalEntries(), hasDegraded, System.currentTimeMillis() - begin);
        } catch (Exception e) {
            boolean retryable = jobStore.markFailed(job.getId(), workerId, e.toString(),
                    properties.getMaxRetries(), properties.getRetryBackoffBaseSeconds(), LocalDateTime.now());
            log.error("[precheck] Job {} 执行失败（{}）ledger={}",
                    job.getId(), retryable ? "安排退避重试" : "重试耗尽待人工介入", job.getLedgerId(), e);
        }
    }

    private static void sleepQuietly(long millis) {
        try {
            Thread.sleep(millis);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }
}
