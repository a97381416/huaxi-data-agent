package com.llmetor.dataagent.memory.spi;

/**
 * 终态对话轮次投递事件（仅 completed 终态投递，0ms 异步入队）。
 */
public record TurnRecord(
        String tenantId,
        String userId,
        String agentCode,
        String rootConversationId,
        String conversationId,
        String sessionId,
        String status,
        String question,
        String finalAnswer
) {
}
