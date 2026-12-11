package com.llmetor.dataagent.dataagent.review.precheck.cache;

import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

/**
 * 整单预审汇总（agentx_review_precheck_summary 单行，task_id 唯一键 UPSERT）。
 */
@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class PrecheckSummaryRecord {

    private Long id;

    /** 华西 ru_task.id（唯一键） */
    private String taskId;

    private String ledgerId;

    /** 产生本汇总的预审 Job ID（UPSERT 单调递增校验，防旧 Worker 覆写新结果） */
    private long jobId;

    /** P1_RESUBMIT / P2_OVERDUE / P3_SPECIAL / P4_NORMAL */
    private String bucketCode;

    /** 行内多标签叠加 JSON 数组 */
    private String tagsJson;

    /** 封面速报一句话（≤256 字符） */
    private String coverBrief;

    private int greenCount;

    private int yellowCount;

    private int redCount;

    /** APPROVE / PARTIAL_APPROVE / MANUAL_ONLY */
    private String overallAction;

    /** 推荐下级审批人快照 JSON 数组 */
    private String recommendedApproversJson;

    /** 关联的条目缓存 ID 列表 JSON 数组 */
    private String entryCacheIdsJson;

    private String ruleBundleHash;
}
