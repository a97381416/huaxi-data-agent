package com.llmetor.dataagent.dataagent.review.precheck;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.llmetor.dataagent.dataagent.review.precheck.cache.PrecheckCacheStore;
import com.llmetor.dataagent.dataagent.review.precheck.cache.PrecheckSummaryRecord;
import com.llmetor.dataagent.dataagent.review.precheck.poll.HuaxiTaskReadRepository;
import com.llmetor.dataagent.dataagent.review.precheck.queue.PrecheckJob;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;

/**
 * 整单预审汇总聚合器（阶段 2，对齐 TC-702/703）。
 *
 * <p>四桶判定（按队列优先级口径 P1 &gt; P2 &gt; P3 &gt; P4）：</p>
 * <ul>
 *   <li><b>P1_RESUBMIT</b>：Job 触发类型为 RESUBMIT（二次重提，最高桶）；</li>
 *   <li><b>P2_OVERDUE</b>：台账在 running 状态停留超过 {@code overdue-days}（默认 7 天）；</li>
 *   <li><b>P3_SPECIAL</b>：{@code doc_ledger.is_special = 1}（特殊审批流程）；</li>
 *   <li><b>P4_NORMAL</b>：常规新提交。</li>
 * </ul>
 *
 * <p>拟办动作真值表（GAP-05 拍板）：</p>
 * <ul>
 *   <li>全绿（且无一条降级）→ APPROVE；</li>
 *   <li>存在红灯 → MANUAL_ONLY；</li>
 *   <li>有绿有黄（无红）→ PARTIAL_APPROVE；</li>
 *   <li>无红但全黄/全降级（没有一条可采信的绿灯）→ MANUAL_ONLY。</li>
 * </ul>
 *
 * <p>防脏写（TC-703）：写 summary 前最后一刻复查 {@code ru_task.status}，任务漂移立即放弃写库
 * （由 Worker 置 CANCELLED），绝不落过期垃圾汇总。</p>
 */
@Slf4j
@Component
public class PrecheckSummaryAggregator {

    public static final String BUCKET_P1_RESUBMIT = "P1_RESUBMIT";
    public static final String BUCKET_P2_OVERDUE = "P2_OVERDUE";
    public static final String BUCKET_P3_SPECIAL = "P3_SPECIAL";
    public static final String BUCKET_P4_NORMAL = "P4_NORMAL";

    public static final String ACTION_APPROVE = "APPROVE";
    public static final String ACTION_PARTIAL = "PARTIAL_APPROVE";
    public static final String ACTION_MANUAL_ONLY = "MANUAL_ONLY";

    /**
     * 拟办动作枚举 → 中文标签（对外展示文案统一中文，严禁把英文枚举写进 {@code cover_brief}
     * 等展示字段；历史旧缓存读取侧的兼容清洗也复用本方法）。
     *
     * <p>非枚举取值（已是中文/空串）原样返回，不吞历史数据。</p>
     */
    public static String overallActionLabel(String overall) {
        String code = overall == null ? "" : overall.trim();
        return switch (code) {
            case ACTION_APPROVE -> "建议通过";
            case ACTION_PARTIAL -> "建议部分通过";
            case ACTION_MANUAL_ONLY -> "建议人工复核";
            default -> code;
        };
    }

    /** 写库前的任务漂移复查结果 */
    public record SummaryWrite(boolean written, String skipReason, PrecheckSummaryRecord record) {
    }

    private final PrecheckCacheStore cacheStore;
    private final HuaxiTaskReadRepository huaxiRepository;
    private final PrecheckProperties properties;
    private final ObjectMapper objectMapper;

    public PrecheckSummaryAggregator(PrecheckCacheStore cacheStore,
                                     HuaxiTaskReadRepository huaxiRepository,
                                     PrecheckProperties properties,
                                     ObjectMapper objectMapper) {
        this.cacheStore = cacheStore;
        this.huaxiRepository = huaxiRepository;
        this.properties = properties;
        this.objectMapper = objectMapper != null ? objectMapper : new ObjectMapper();
    }

    /**
     * 汇总并落库整单 summary（防脏写复查 → 四桶/标签/拟办 → UPSERT）。
     */
    public SummaryWrite writeSummary(PrecheckJob job, List<EntryPrecheckPipeline.EntryOutcome> outcomes) {
        // ── 写前复查：任务已在华西侧撤回/办结 → 放弃写 summary（防业务漂移脏写）──
        if (!huaxiRepository.isTaskStillRunning(job.getTaskId())) {
            log.warn("[precheck] Task drifted before summary write (status≠running), cancelling jobId={} task={}",
                    job.getId(), job.getTaskId());
            return new SummaryWrite(false, "TASK_DRIFTED", null);
        }

        int total = outcomes.size();
        int green = 0;
        int yellow = 0;
        int red = 0;
        int degraded = 0;
        String firstBlocker = null;
        for (EntryPrecheckPipeline.EntryOutcome o : outcomes) {
            switch (o.lightColor() == null ? "" : o.lightColor()) {
                case "GREEN" -> green++;
                case "YELLOW" -> yellow++;
                case "RED" -> red++;
                default -> { /* 未知灯色不计 */ }
            }
            if ("DEGRADED".equals(o.status())) {
                degraded++;
            }
            if (firstBlocker == null && ("RED".equals(o.lightColor()) || "YELLOW".equals(o.lightColor()))) {
                firstBlocker = "[" + safeName(o) + "] " + brief(o.evidenceSummary(), 60);
            }
        }

        String bucket = resolveBucket(job);
        List<String> tags = resolveTags(job, red);
        String overall = resolveOverall(green, yellow, red, degraded, total);
        String coverBrief = buildCoverBrief(total, green, yellow, red, overall, firstBlocker);

        PrecheckSummaryRecord record = PrecheckSummaryRecord.builder()
                .taskId(job.getTaskId())
                .ledgerId(job.getLedgerId())
                .jobId(job.getId() != null ? job.getId() : -1L)
                .bucketCode(bucket)
                .tagsJson(toJson(tags))
                .coverBrief(coverBrief)
                .greenCount(green)
                .yellowCount(yellow)
                .redCount(red)
                .overallAction(overall)
                .recommendedApproversJson("[]") // 推荐人选算法待 GAP-05 后续拍板，快照占位
                .entryCacheIdsJson(toJsonIds(outcomes.stream().map(EntryPrecheckPipeline.EntryOutcome::cacheId)
                        .filter(id -> id != null && id > 0).toList()))
                .ruleBundleHash(job.getRuleBundleHash())
                .build();

        boolean written = cacheStore.upsertSummary(record);
        log.info("[precheck] 整单汇总落库 task={} bucket={} 动作={} 🟢{} 🟡{} 🔴{} 降级{} written={}",
                job.getTaskId(), bucket, overall, green, yellow, red, degraded, written);
        return new SummaryWrite(written, written ? null : "JOB_ID_STALE", record);
    }

    private String resolveBucket(PrecheckJob job) {
        if (PrecheckJob.TRIGGER_RESUBMIT.equals(job.getTriggerType())) {
            return BUCKET_P1_RESUBMIT;
        }
        try {
            var meta = huaxiRepository.findLedgerMeta(job.getLedgerId());
            if (meta != null) {
                if (meta.updateTime() != null
                        && meta.updateTime().isBefore(LocalDateTime.now().minusDays(properties.getOverdueDays()))) {
                    return BUCKET_P2_OVERDUE;
                }
                if (meta.isSpecial() != null && meta.isSpecial() == 1) {
                    return BUCKET_P3_SPECIAL;
                }
            }
        } catch (Exception e) {
            log.warn("[precheck] 读取台账元数据失败（按常规桶处理） ledger={} err={}", job.getLedgerId(), e.getMessage());
        }
        return BUCKET_P4_NORMAL;
    }

    private List<String> resolveTags(PrecheckJob job, int redCount) {
        List<String> tags = new ArrayList<>();
        if (PrecheckJob.TRIGGER_RESUBMIT.equals(job.getTriggerType())) {
            tags.add("二次重提");
            if (redCount > 0) {
                tags.add("上次退回项未补齐");
            }
        }
        try {
            var meta = huaxiRepository.findLedgerMeta(job.getLedgerId());
            if (meta != null) {
                if (meta.updateTime() != null
                        && meta.updateTime().isBefore(LocalDateTime.now().minusDays(properties.getOverdueDays()))) {
                    tags.add("超期");
                }
                if (meta.isSpecial() != null && meta.isSpecial() == 1) {
                    tags.add("特殊流程");
                }
            }
        } catch (Exception ignore) {
            // 标签缺失不影响主流程
        }
        return tags;
    }

    private String resolveOverall(int green, int yellow, int red, int degraded, int total) {
        if (red > 0) {
            return ACTION_MANUAL_ONLY;
        }
        if (total > 0 && green == total && degraded == 0) {
            return ACTION_APPROVE;
        }
        if (green > 0) {
            return ACTION_PARTIAL;
        }
        return ACTION_MANUAL_ONLY;
    }

    /** 封面速报：一句话让审核员 3 秒抓到重点（红灯/黄灯卡点优先；拟办一律中文标签） */
    private String buildCoverBrief(int total, int green, int yellow, int red, String overall, String firstBlocker) {
        StringBuilder sb = new StringBuilder();
        sb.append("共 ").append(total).append(" 份：🟢").append(green)
                .append(" 🟡").append(yellow).append(" 🔴").append(red)
                .append("，拟办 ").append(overallActionLabel(overall));
        if (firstBlocker != null) {
            sb.append("；最需关注：").append(firstBlocker);
        }
        String brief = sb.toString();
        return brief.length() > 256 ? brief.substring(0, 253) + "…" : brief;
    }

    private String toJson(List<String> list) {
        try {
            return objectMapper.writeValueAsString(list == null ? List.of() : list);
        } catch (Exception e) {
            return "[]";
        }
    }

    private String toJsonIds(List<Long> ids) {
        try {
            return objectMapper.writeValueAsString(ids == null ? List.of() : ids);
        } catch (Exception e) {
            return "[]";
        }
    }

    private static String safeName(EntryPrecheckPipeline.EntryOutcome o) {
        String name = o.categoryName() == null || o.categoryName().isBlank() ? o.categoryCode() : o.categoryName();
        return name == null || name.isBlank() ? "条目#" + o.entryId() : name;
    }

    private static String brief(String s, int max) {
        if (s == null || s.isBlank()) {
            return "";
        }
        String oneLine = s.replaceAll("\\s+", " ").trim();
        return oneLine.length() > max ? oneLine.substring(0, max) + "…" : oneLine;
    }
}
