package com.llmetor.dataagent.dataagent.review.precheck.poll;

import com.llmetor.dataagent.dataagent.review.precheck.PrecheckFingerprints;
import com.llmetor.dataagent.dataagent.review.precheck.PrecheckProperties;
import com.llmetor.dataagent.dataagent.review.precheck.queue.PrecheckJob;
import com.llmetor.dataagent.dataagent.review.precheck.queue.PrecheckJobStore;
import com.llmetor.dataagent.dataagent.review.rule.RuleCodeMatcher;
import lombok.extern.slf4j.Slf4j;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.stream.Collectors;

/**
 * 15 秒增量轮询调度器（零侵入：对华西业务表只读 SELECT，一行代码不改主平台）。
 *
 * <p>单轮流程（对齐《01-阶段1》场景 1.2 时序图）：</p>
 * <ol>
 *   <li>Redis SETNX 分布式锁（TTL 12s）防多实例重复扫库，拿不到锁本轮直接跳过；</li>
 *   <li>按 {@code poll-start-time} 水位线只读查询活跃待审台账（ru_task running × approval 节点 × doc_ledger status=1）；</li>
 *   <li>逐台账计算内容指纹 {@code ledger_fingerprint} 与规则版本组合哈希 {@code rule_bundle_hash}，
 *       与队列比对：同指纹跳过 / 指纹变化取消旧 QUEUED 插新单 / 撤回办结取消遗留单；</li>
 *   <li>顺带回收租约过期的僵死 RUNNING 单、重排到期的退避 FAILED 单并告警重试耗尽单。</li>
 * </ol>
 */
@Slf4j
@Component
public class PrecheckPollScheduler {

    /** 常规新任务优先级 */
    private static final int PRIORITY_NORMAL = 50;
    /** P1 二次重提插队优先级 */
    private static final int PRIORITY_RESUBMIT = 100;
    /** 规则发版自动重审优先级（对齐特殊=60 档） */
    private static final int PRIORITY_RULE_UPDATE = 60;

    private final PrecheckProperties properties;
    private final PrecheckPollLock pollLock;
    private final HuaxiTaskReadRepository huaxiRepository;
    private final PrecheckJobStore jobStore;
    private final RuleCodeMatcher ruleCodeMatcher;

    /** 重试耗尽告警去重集合（进程内，防每 15s 重复刷屏） */
    private final Set<Long> alertedRetryExhausted = new HashSet<>();

    public PrecheckPollScheduler(PrecheckProperties properties,
                                 PrecheckPollLock pollLock,
                                 HuaxiTaskReadRepository huaxiRepository,
                                 PrecheckJobStore jobStore,
                                 RuleCodeMatcher ruleCodeMatcher) {
        this.properties = properties;
        this.pollLock = pollLock;
        this.huaxiRepository = huaxiRepository;
        this.jobStore = jobStore;
        this.ruleCodeMatcher = ruleCodeMatcher;
    }

    /**
     * 增量轮询入口。fixedDelay 防执行重叠；引擎关闭时静默返回。
     */
    @Scheduled(fixedDelayString = "${data-agent.review.precheck.poll-interval-ms:15000}",
            initialDelayString = "${data-agent.review.precheck.poll-interval-ms:15000}")
    public void poll() {
        if (!properties.isEnabled()) {
            return;
        }
        if (!pollLock.tryAcquire()) {
            return;
        }
        try {
            doPoll();
        } catch (Exception e) {
            log.error("[precheck] 本轮轮询异常（下一轮自动恢复）", e);
        }
    }

    void doPoll() {
        LocalDateTime watermark = properties.resolvePollStartTime();
        List<ActiveLedgerRow> activeLedgers = huaxiRepository.findActiveLedgers(watermark);
        List<String> ledgerIds = activeLedgers.stream().map(ActiveLedgerRow::ledgerId).toList();
        Map<String, List<LedgerEntryRow>> entriesByLedger = ledgerIds.isEmpty()
                ? Map.of() : huaxiRepository.findEntriesByLedgers(ledgerIds);

        cancelStaleQueuedJobs(ledgerIds);

        int enqueued = 0;
        // 规则版本映射整轮一次查询（对齐规则管理 ReviewRuleService.versionMap() 口径）
        Map<String, Integer> ruleVersionMap = ruleCodeMatcher.enabledVersionMap();
        for (ActiveLedgerRow ledger : activeLedgers) {
            try {
                enqueued += syncLedgerJob(ledger, entriesByLedger.getOrDefault(ledger.ledgerId(), List.of()),
                        ruleVersionMap);
            } catch (Exception e) {
                // 单台账故障隔离：绝不拖垮其余台账（总规 §六.3）
                log.error("[precheck] 台账增量比对失败（跳过） ledger={}", ledger.ledgerId(), e);
            }
        }

        recoverLeasesAndRetries();
        if (enqueued > 0 || !activeLedgers.isEmpty()) {
            log.info("[precheck] 本轮轮询完成 活跃台账={} 新入队={}", activeLedgers.size(), enqueued);
        }
    }

    /** 撤回/办结防脏写：队列中遗留 QUEUED 单的台账已不在活跃集 → 全部 CANCELLED */
    private void cancelStaleQueuedJobs(List<String> activeLedgerIds) {
        Set<String> activeSet = new HashSet<>(activeLedgerIds);
        for (PrecheckJobStore.LedgerRef ref : jobStore.findQueuedLedgerRefs()) {
            if (!activeSet.contains(ref.ledgerId())) {
                int cancelled = jobStore.cancelQueuedByLedger(ref.ledgerId(), "任务已撤回或人工办结，取消预审");
                if (cancelled > 0) {
                    log.info("[precheck] 遗留 QUEUED Job 已取消 ledger={} count={}", ref.ledgerId(), cancelled);
                }
            }
        }
    }

    /**
     * 单台账增量同步，返回本次新入队条数。
     *
     * <p>判定矩阵：</p>
     * <ul>
     *   <li>无历史 Job → 入队 SUBMIT(50)；</li>
     *   <li>最新 Job 为 QUEUED/RUNNING 且指纹+规则哈希全同 → 跳过（防重复入队）；</li>
     *   <li>最新 Job 为 QUEUED 且指纹或哈希变化 → 取消旧单，按变化类型入新单；</li>
     *   <li>最新 Job 为 DONE/PARTIAL_DONE（稳定终态）且全同 → 跳过；变化 → 重审新单
     *       （内容变化 RESUBMIT(100) / 仅规则发版 RULE_UPDATE(60)）；</li>
     *   <li>最新 Job 为 CANCELLED（历史撤回）且台账重新活跃 → 再次入队 RESUBMIT(100)。</li>
     *   <li>最新 Job 为 FAILED → 等待退避重排（recoverLeasesAndRetries 处理），本轮不重复入队。</li>
     * </ul>
     */
    private int syncLedgerJob(ActiveLedgerRow ledger, List<LedgerEntryRow> entries,
                              Map<String, Integer> ruleVersionMap) {
        String fingerprint = PrecheckFingerprints.ledgerFingerprint(entries);
        // 有编码的条目走 versionMap（与规则管理 versionMap() 同口径，单查询）；
        // 无编码的自定义条目仍走 L2 名称精确解析
        String bundleHash = PrecheckFingerprints.ruleBundleHash(entries.stream()
                .map(e -> PrecheckFingerprints.keyVersion(
                        e.categoryCode(), e.categoryName(),
                        resolveEntryRuleVersion(e, ruleVersionMap)))
                .collect(Collectors.toList()));

        PrecheckJob existing = jobStore.findLatestByLedger(ledger.ledgerId()).orElse(null);
        boolean sameTask = existing != null && Objects.equals(ledger.taskId(), existing.getTaskId());
        boolean sameContent = existing != null && fingerprint.equals(existing.getLedgerFingerprint());
        boolean sameRules = existing != null && bundleHash.equals(existing.getRuleBundleHash());

        if (existing != null) {
            switch (existing.getStatus()) {
                case PrecheckJob.STATUS_QUEUED -> {
                    if (sameTask && sameContent && sameRules) {
                        return 0; // 同任务同指纹防重复入队
                    }
                    jobStore.cancelQueuedByLedger(ledger.ledgerId(), "任务/指纹/规则版本变化，取消旧单重排");
                }
                case PrecheckJob.STATUS_RUNNING -> {
                    if (sameTask) {
                        return 0; // Worker 独占执行中，禁多实例并发消费；内容漂移由执行完成后的下一轮比对兜底
                    }
                }
                case PrecheckJob.STATUS_DONE, PrecheckJob.STATUS_PARTIAL_DONE -> {
                    if (sameTask && sameContent && sameRules) {
                        return 0; // 同任务同指纹稳定终态，不再入队（原样重提 taskId 变化时会穿透重算）
                    }
                }
                case PrecheckJob.STATUS_FAILED -> {
                    // 同任务且内容/规则均未变：等待退避重排或已耗尽待人工介入（禁止无限重复入队）；
                    // 一旦任务重提、附件修复或规则发版，允许新单入队解锁台账
                    if (sameTask && sameContent && sameRules) {
                        return 0;
                    }
                }
                case PrecheckJob.STATUS_CANCELLED -> {
                    // 历史撤回单：台账重新活跃 → 按二次重提重新入队（插入新单，非复活旧单）
                }
                default -> {
                    log.warn("[precheck] 未知 Job 状态 {}，跳过 ledger={}", existing.getStatus(), ledger.ledgerId());
                    return 0;
                }
            }
        }

        String trigger;
        int priority;
        if (existing != null && sameTask && sameContent && !sameRules) {
            trigger = PrecheckJob.TRIGGER_RULE_UPDATE;
            priority = PRIORITY_RULE_UPDATE;
        } else if (existing != null && (!sameTask || !sameContent)
                && (PrecheckJob.STATUS_DONE.equals(existing.getStatus())
                || PrecheckJob.STATUS_PARTIAL_DONE.equals(existing.getStatus())
                || PrecheckJob.STATUS_CANCELLED.equals(existing.getStatus())
                || jobStore.hasTerminalSuccess(ledger.ledgerId()))) {
            // 原样重提（task_id 变但内容未变）、换文件重提、历史终态/撤回后再提 → P1 二次重提插队
            trigger = PrecheckJob.TRIGGER_RESUBMIT;
            priority = PRIORITY_RESUBMIT;
        } else {
            trigger = PrecheckJob.TRIGGER_SUBMIT;
            priority = PRIORITY_NORMAL;
        }

        boolean inserted = jobStore.insert(PrecheckJob.builder()
                .taskId(ledger.taskId())
                .ledgerId(ledger.ledgerId())
                .instanceId(ledger.instanceId())
                .triggerType(trigger)
                .priority(priority)
                .ledgerFingerprint(fingerprint)
                .ruleBundleHash(bundleHash)
                .totalEntries(entries.size())
                .build());
        if (inserted) {
            log.info("[precheck] 新任务入队 ledger={} task={} trigger={} priority={} entries={} "
                            + "fingerprint={} ruleBundle={}",
                    ledger.ledgerId(), ledger.taskId(), trigger, priority, entries.size(),
                    fingerprint.substring(0, 8) + "..", bundleHash.substring(0, 8) + "..");
        }
        return inserted ? 1 : 0;
    }

    /** 单条目生效版本：有编码查 versionMap（未配置=0）；无编码的自定义条目走 L2 名称解析 */
    private int resolveEntryRuleVersion(LedgerEntryRow entry, Map<String, Integer> ruleVersionMap) {
        String code = entry.categoryCode() == null ? "" : entry.categoryCode().trim();
        if (!code.isEmpty() && ruleVersionMap.containsKey(code)) {
            return ruleVersionMap.get(code);
        }
        return ruleCodeMatcher.resolveRuleVersion(code, entry.categoryName());
    }

    /** 租约回收 + FAILED 退避重排 + 重试耗尽告警 */
    private void recoverLeasesAndRetries() {        LocalDateTime now = LocalDateTime.now();
        int reclaimed = jobStore.reclaimExpiredLeases(now);
        if (reclaimed > 0) {
            log.warn("[precheck] 回收僵死 RUNNING Job（租约过期） count={}", reclaimed);
        }
        int requeued = jobStore.requeueRetryable(properties.getMaxRetries(), now);
        if (requeued > 0) {
            log.info("[precheck] 退避到期的 FAILED Job 已重排 count={}", requeued);
        }
        List<Long> exhausted = jobStore.findRetryExhaustedIds(properties.getMaxRetries());
        for (Long jobId : exhausted) {
            if (alertedRetryExhausted.add(jobId)) {
                log.error("[precheck] ⚠️ Job {} 重试次数耗尽（{}次），待人工介入", jobId, properties.getMaxRetries());
            }
        }
        alertedRetryExhausted.retainAll(new HashSet<>(exhausted));
    }

    /** 供测试与运维自查：当前告警集合快照 */
    List<Long> snapshotAlertedJobs() {
        return new ArrayList<>(alertedRetryExhausted);
    }
}
