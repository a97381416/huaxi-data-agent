package com.llmetor.dataagent.dataagent.review.precheck.poll;

import java.time.LocalDateTime;

/**
 * 华西台账文件明细只读行（doc_file_entry 单行）。
 *
 * <p>字段集与阶段 1 的指纹计算、规则匹配、阶段 2 的前置短路闸门全部对齐；
 * 来源标记沿用华西：source=0 系统预设（category_code 非空），source=1 用户自定义（category_code 为空）。</p>
 *
 * @param id             华西 doc_file_entry.id
 * @param categoryCode   文件类别编码（自定义条目可能为空串）
 * @param categoryName   文件类别名称（doc_file_entry.category 列）
 * @param source         来源：0-系统预设 1-用户自定义
 * @param fileUrl        电子档 URL（逗号分隔多值）
 * @param attachmentUrl  附件组 URL（逗号分隔多值）
 * @param notApplicable  文件状态：0-已获取 1-未获取 2-不涉及 3-其他
 * @param summary        文件摘要
 * @param isConfidential 是否涉密：0-否 1-是（D3 红线字段）
 * @param pmOpinion      项目经理意见（审核通过时对空缺/不涉及条目的说明）
 * @param updateTime     行更新时间（指纹组成项）
 */
public record LedgerEntryRow(
        Long id,
        String categoryCode,
        String categoryName,
        Integer source,
        String fileUrl,
        String attachmentUrl,
        Integer notApplicable,
        String summary,
        Integer isConfidential,
        String pmOpinion,
        LocalDateTime updateTime) {
}
