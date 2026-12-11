package com.llmetor.dataagent.dataagent.review.precheck.cache;

import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.time.LocalDateTime;

/**
 * 条目级预审缓存（agentx_review_precheck_entry 单行）。
 *
 * <p>四元组唯一键 {@code (entry_id, content_md5, rule_version, last_reject_hash)}：
 * 二次重提未换文件且规则未变且退回意见未变 → 0ms 复用；任一变化 → 缓存穿透重跑。</p>
 */
@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class PrecheckEntryResult {

    /** 缓存行 ID（落库后回填；命中复用时为既有行 ID） */
    private Long id;

    private String ledgerId;

    /** 华西 doc_file_entry.id */
    private String entryId;

    private String categoryCode;

    private String categoryName;

    /** 条目所有附件合并内容 MD5（空缺无件='EMPTY'，涉密='CONFIDENTIAL'） */
    private String contentMd5;

    /** 0=通用底线，>0=专属规则版本号 */
    private int ruleVersion;

    /** 上次退回意见哈希（防原样重提误复用绿灯） */
    private String lastRejectHash;

    /** ELECTRONIC / SCAN / OFFICE / IMAGE / VACANT / CONFIDENTIAL */
    private String docMode;

    /** 带页码正文切片摘要 JSON（供穿透追问复用） */
    private String parsedPagesJson;

    /** HSV 初筛 + VLM 验章结构化 JSON */
    private String sealResultJson;

    /** GREEN / YELLOW / RED */
    private String lightColor;

    /** APPROVE / REJECT / MANUAL_REVIEW */
    private String suggestAction;

    /** 带页码核验依据 */
    private String evidenceSummary;

    /** 第三层历史高频坑 💡 轻提示 JSON 数组 */
    private String historyTipsJson;

    /** AI 预填 PM 意见 */
    private String prefillPmOpinion;

    /** DONE / DEGRADED / FAILED */
    private String status;

    private int costMs;

    /** 缓存落库时间（用于 RUNNING 渐进展示时隔离历史旧轮次缓存） */
    private LocalDateTime createdAt;
}
