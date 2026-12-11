package com.llmetor.dataagent.dataagent.review.rule;

import java.util.List;

/**
 * 历史审核上下文只读接口（G1 重提闭环 + 第三层 💡 轻提示的数据来源）。
 *
 * <p>实现方从华西只读库查询（hi_task_variable 等），严禁任何写操作。</p>
 */
public interface PrecheckHistoryReader {

    /**
     * 查询流程实例最近一次「驳回」的审核意见（G1 二次重提闭环的最高优先级核查依据）。
     *
     * @param instanceId 华西流程实例 ID（doc_ledger.current_instance_id）
     * @return 上次退回意见原文；无驳回记录返回 null
     */
    String findLastRejectionOpinion(String instanceId);

    /**
     * 查询同类文件（category_code 相同）其他台账最近 N 条历史驳回意见（第三层轻提示）。
     *
     * @param categoryCode   文件类别编码（空编码返回空列表）
     * @param excludeLedgerId 排除的台账 ID（当前台账自己）
     * @param limit           最多返回条数
     */
    List<String> findRecentCategoryRejectionTips(String categoryCode, String excludeLedgerId, int limit);
}
