package com.llmetor.dataagent.memory.spi;

import java.time.LocalDateTime;

/**
 * L0 历史原话回溯片段（来自 agentx_session.original_messages）。
 */
public record ConversationSnippet(
        String conversationId,
        String sessionId,
        int itemIndex,
        String role,
        String content,
        LocalDateTime createdAt
) {
}
