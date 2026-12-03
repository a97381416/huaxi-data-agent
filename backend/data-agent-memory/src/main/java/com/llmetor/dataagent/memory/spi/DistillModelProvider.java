package com.llmetor.dataagent.memory.spi;

import org.springframework.ai.chat.model.ChatModel;

import java.util.Optional;

/**
 * 蒸馏模型解析端口（由业务端接管，如从 agentx_chat_model 表按 code 解析 glm-5.3-flash）。
 */
public interface DistillModelProvider {

    Optional<ResolvedDistillModel> resolve(String preferredModelCode);

    record ResolvedDistillModel(
            String code,
            String modelName,
            ChatModel chatModel,
            String thinkingOffParam
    ) {
    }
}
