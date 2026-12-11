package com.llmetor.dataagent.dataagent.review.precheck.queue;

import lombok.Builder;
import lombok.Data;

import java.time.LocalDateTime;

/**
 * 异步预审任务（agentx_review_precheck_job 单行）。
 *
 * <p>状态机（唯一枚举，状态互斥见《01-阶段1》§二.2）：
 * QUEUED / RUNNING / PARTIAL_DONE / DONE / FAILED / CANCELLED。</p>
 */
@Data
@Builder
public class PrecheckJob {

    public static final String STATUS_QUEUED = "QUEUED";
    public static final String STATUS_RUNNING = "RUNNING";
    public static final String STATUS_PARTIAL_DONE = "PARTIAL_DONE";
    public static final String STATUS_DONE = "DONE";
    public static final String STATUS_FAILED = "FAILED";
    public static final String STATUS_CANCELLED = "CANCELLED";

    public static final String TRIGGER_SUBMIT = "SUBMIT";          // 首次提交，常规优先级 50
    public static final String TRIGGER_RESUBMIT = "RESUBMIT";      // 二次重提（P1 插队，优先级 100）
    public static final String TRIGGER_RULE_UPDATE = "RULE_UPDATE"; // 规则发版自动重审，优先级 60
    public static final String TRIGGER_ON_DEMAND = "ON_DEMAND";    // 点开按需触发（阶段 2 使用，优先级 90）
    public static final String TRIGGER_BACKFILL = "BACKFILL";      // 历史存量补跑（优先级 10）

    private Long id;
    private String taskId;
    private String ledgerId;
    private String instanceId;
    private String triggerType;
    private Integer priority;
    private String ledgerFingerprint;
    private String ruleBundleHash;
    private String status;
    private Integer totalEntries;
    private Integer doneEntries;
    private Integer retryCount;
    private LocalDateTime nextRetryAt;
    private LocalDateTime leaseUntil;
    private String workerId;
    private String errorMessage;
    private LocalDateTime createdAt;
    private LocalDateTime updatedAt;
}
