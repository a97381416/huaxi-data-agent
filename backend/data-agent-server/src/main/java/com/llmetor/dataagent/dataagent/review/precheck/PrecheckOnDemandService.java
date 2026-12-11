package com.llmetor.dataagent.dataagent.review.precheck;

import com.llmetor.dataagent.dataagent.review.precheck.cache.PrecheckCacheStore;
import com.llmetor.dataagent.dataagent.review.precheck.poll.HuaxiTaskReadRepository;
import com.llmetor.dataagent.dataagent.review.precheck.poll.LedgerEntryRow;
import com.llmetor.dataagent.dataagent.review.precheck.queue.PrecheckJob;
import com.llmetor.dataagent.dataagent.review.precheck.queue.PrecheckJobStore;
import com.llmetor.dataagent.dataagent.review.rule.RuleCodeMatcher;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.stream.Collectors;

/**
 * ON_DEMAND 按需预审入队服务（详情卡点开尚未预审的任务时自动补跑）。
 *
 * <p>判定顺序（严格，见计划块 1）：</p>
 * <ol>
 *   <li>已有整单 summary（{@code agentx_review_precheck_summary}）→ 缓存已就绪，返回 empty；</li>
 *   <li>该任务最新 Job 为 QUEUED / RUNNING → 活跃中，直接复用 Job 防重复入队；</li>
 *   <li>否则读台账条目、算内容指纹 {@code ledger_fingerprint} 与规则组合哈希 {@code rule_bundle_hash}；</li>
 *   <li><b>残缺缓存自愈</b>：summary 缺失但最新 Job 已是 DONE / PARTIAL_DONE 脏终态（历史全 0 汇总丢失），
 *       先把旧终态置 CANCELLED（原因 {@code SUMMARY_MISSING_SELF_HEAL}）解除
 *       {@code uk_precheck_job_active_dedup} 占用；</li>
 *   <li>插入 {@code trigger_type='ON_DEMAND'}、{@code priority=90} 的 Job；</li>
 *   <li>撞部分唯一索引（并发重复入队）→ 静默幂等复用现有 Job；</li>
 *   <li>台账无有效条目 → 不入队并记日志；</li>
 *   <li>任何异常只记 error 并返回 empty，绝不向上抛（详情卡的返回不能被入队失败阻断）。</li>
 * </ol>
 *
 * <p>指纹与规则哈希口径与 {@code PrecheckPollScheduler.syncLedgerJob} 完全一致，
 * 保证按需入队与轮询入队共用同一防重键（同任务同内容同规则绝不会重复消费）。</p>
 */
@Slf4j
@Component
public class PrecheckOnDemandService {

    /** 点开按需优先级：P1 重提 100 &gt; 按需 90 &gt; 特殊流程/RULE_UPDATE 60 &gt; 常规 50 &gt; 补跑 10 */
    private static final int PRIORITY_ON_DEMAND = 90;

    /** 残缺缓存自愈时旧终态 Job 的作废原因（写 error_message，便于运维排查） */
    static final String REASON_SUMMARY_MISSING_SELF_HEAL = "SUMMARY_MISSING_SELF_HEAL";

    private final PrecheckCacheStore cacheStore;
    private final PrecheckJobStore jobStore;
    private final HuaxiTaskReadRepository huaxiRepository;
    private final RuleCodeMatcher ruleCodeMatcher;

    public PrecheckOnDemandService(PrecheckCacheStore cacheStore,
                                   PrecheckJobStore jobStore,
                                   HuaxiTaskReadRepository huaxiRepository,
                                   RuleCodeMatcher ruleCodeMatcher) {
        this.cacheStore = cacheStore;
        this.jobStore = jobStore;
        this.huaxiRepository = huaxiRepository;
        this.ruleCodeMatcher = ruleCodeMatcher;
    }

    /**
     * 确保该任务已有预审缓存或活跃 Job；两者皆无则补一条 ON_DEMAND Job。
     *
     * @param taskId     华西 ru_task.id
     * @param ledgerId   华西 doc_ledger.id
     * @param instanceId 流程实例 ID（写入 Job 供 Worker 查历史退回意见）
     * @return 活跃（或本次刚入队 / 并发占位）的 Job；已有缓存、无条目或异常时返回 empty
     */
    public Optional<PrecheckJob> ensureEnqueued(String taskId, String ledgerId, String instanceId) {
        String task = taskId == null ? "" : taskId.trim();
        String ledger = ledgerId == null ? "" : ledgerId.trim();
        try {
            if (task.isEmpty() || ledger.isEmpty()) {
                log.warn("[precheck] 按需预审参数缺失，跳过 task={} ledger={}", taskId, ledgerId);
                return Optional.empty();
            }
            // 1. 已有整单缓存：无需预审
            if (cacheStore.findSummary(task).isPresent()) {
                return Optional.empty();
            }
            // 2. 已有活跃 Job（QUEUED / RUNNING）：复用，防重复入队
            Optional<PrecheckJob> active = findLatest(task).filter(PrecheckOnDemandService::isActive);
            if (active.isPresent()) {
                log.debug("[precheck] 按需预审命中活跃 Job，复用 task={} job={} status={}",
                        task, active.get().getId(), active.get().getStatus());
                return active;
            }
            // 3. 读台账条目：无有效条目（或无电子件/全不涉及）不入队
            List<LedgerEntryRow> entries = huaxiRepository.findEntriesByLedgers(List.of(ledger))
                    .getOrDefault(ledger, List.of());
            if (entries.isEmpty()) {
                log.info("[precheck] 按需预审跳过：台账无有效条目 task={} ledger={}", task, ledger);
                return Optional.empty();
            }
            String fingerprint = PrecheckFingerprints.ledgerFingerprint(entries);
            Map<String, Integer> ruleVersionMap = ruleCodeMatcher.enabledVersionMap();
            String bundleHash = PrecheckFingerprints.ruleBundleHash(entries.stream()
                    .map(e -> PrecheckFingerprints.keyVersion(e.categoryCode(), e.categoryName(),
                            resolveEntryRuleVersion(e, ruleVersionMap)))
                    .collect(Collectors.toList()));

            // 4. 残缺缓存自愈：summary 缺失 + 最新 Job 为 DONE/PARTIAL_DONE 脏终态（历史全 0 汇总丢失）
            //    → 先作废旧终态解除部分唯一索引占用，否则本次重入队会被静默拦截、单据永久卡死空预审态
            selfHealStaleCompletedJob(task);

            // 5. 入队 ON_DEMAND（priority=90），其余字段与轮询器入队口径一致
            PrecheckJob job = PrecheckJob.builder()
                    .taskId(task)
                    .ledgerId(ledger)
                    .instanceId(instanceId)
                    .triggerType(PrecheckJob.TRIGGER_ON_DEMAND)
                    .priority(PRIORITY_ON_DEMAND)
                    .ledgerFingerprint(fingerprint)
                    .ruleBundleHash(bundleHash)
                    .totalEntries(entries.size())
                    .build();
            boolean inserted = jobStore.insert(job);
            // 6. insert 不回填 ID：统一回查最新 Job。撞唯一索引时回查结果即现有 Job（静默幂等）；
            //    唯一索引覆盖 DONE/PARTIAL_DONE，故回查结果也可能是「已完成但 summary 尚未落库」的极短窗口 Job
            Optional<PrecheckJob> latest = findLatest(task);
            if (inserted) {
                log.info("[precheck] 按需预审入队 task={} ledger={} entries={} priority={} fingerprint={} hash={}",
                        task, ledger, entries.size(), PRIORITY_ON_DEMAND,
                        fingerprint.substring(0, 8) + "..", bundleHash.substring(0, 8) + "..");
                return latest.isPresent() ? latest : Optional.of(job);
            }
            log.info("[precheck] 按需预审重复入队被唯一索引拦截，复用现有 Job task={} ledger={}", task, ledger);
            return latest;
        } catch (Exception e) {
            // 异常隔离：入队失败绝不影响详情卡返回（调用方 GetReviewDetailTool 按无预审降级展示）
            log.error("[precheck] 按需预审入队异常（降级为不入队） task={} ledger={}", taskId, ledgerId, e);
            return Optional.empty();
        }
    }

    /** 该任务最新一条 Job（任意状态） */
    private Optional<PrecheckJob> findLatest(String taskId) {
        return Optional.ofNullable(jobStore.findLatestByTaskIds(List.of(taskId)).get(taskId));
    }

    /**
     * 残缺缓存自愈：summary 缺失场景下，把仍占着部分唯一索引的 DONE / PARTIAL_DONE 脏终态 Job 作废。
     *
     * <p>{@code uk_precheck_job_active_dedup} 的过滤条件是
     * {@code status IN ('QUEUED','RUNNING','DONE','PARTIAL_DONE')}，历史脏数据（终态完成但
     * summary 丢失/全 0）会让同指纹新单被唯一索引静默拦截；这里只做条件更新（CANCELLED 不在索引范围），
     * 并发自愈仍由唯一索引兜底，不会产生两条活跃单。</p>
     */
    private void selfHealStaleCompletedJob(String taskId) {
        Optional<PrecheckJob> latest = findLatest(taskId);
        if (latest.isEmpty()) {
            return;
        }
        PrecheckJob stale = latest.get();
        String status = stale.getStatus() == null ? "" : stale.getStatus().trim();
        if (!PrecheckJob.STATUS_DONE.equals(status) && !PrecheckJob.STATUS_PARTIAL_DONE.equals(status)) {
            return;
        }
        boolean invalidated = jobStore.invalidateStaleCompletedJob(
                stale.getId(), REASON_SUMMARY_MISSING_SELF_HEAL, LocalDateTime.now());
        if (invalidated) {
            log.warn("[precheck] 残缺缓存自愈：作废旧终态 Job task={} job={} status={} reason={}",
                    taskId, stale.getId(), status, REASON_SUMMARY_MISSING_SELF_HEAL);
        }
    }

    /** 活跃 = 排队中或执行中（终态/撤回/失败均视为不活跃） */
    private static boolean isActive(PrecheckJob job) {
        return PrecheckJob.STATUS_QUEUED.equals(job.getStatus())
                || PrecheckJob.STATUS_RUNNING.equals(job.getStatus());
    }

    /** 单条目生效版本：有编码查 versionMap（未配置走 L2 名称解析）；口径与轮询器完全一致 */
    private int resolveEntryRuleVersion(LedgerEntryRow entry, Map<String, Integer> ruleVersionMap) {
        String code = entry.categoryCode() == null ? "" : entry.categoryCode().trim();
        if (!code.isEmpty() && ruleVersionMap.containsKey(code)) {
            return ruleVersionMap.get(code);
        }
        return ruleCodeMatcher.resolveRuleVersion(code, entry.categoryName());
    }
}
