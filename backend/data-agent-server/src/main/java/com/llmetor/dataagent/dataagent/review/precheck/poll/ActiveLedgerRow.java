package com.llmetor.dataagent.dataagent.review.precheck.poll;

/**
 * 华西「活跃待审台账」只读行（ru_task running × ru_task_node approval × doc_ledger status=1）。
 *
 * @param taskId     华西 ru_task.id（当前运行中的审批任务）
 * @param ledgerId   华西 doc_ledger.id（台账批次）
 * @param instanceId 流程实例 ID（doc_ledger.current_instance_id）
 * @param isSpecial  是否特殊文件（0-常规 1-特殊）
 */
public record ActiveLedgerRow(String taskId, String ledgerId, String instanceId, Integer isSpecial) {
}
