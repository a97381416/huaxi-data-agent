package com.llmetor.dataagent.memory.service;

import com.llmetor.dataagent.memory.config.MemoryProperties;
import com.llmetor.dataagent.memory.spi.DistillModelProvider;
import org.junit.jupiter.api.Test;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.model.Generation;
import org.springframework.ai.chat.prompt.Prompt;
import org.springframework.ai.openai.OpenAiChatOptions;

import java.util.List;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

class MemoryResilientChatExecutorTest {

    @Test
    void fallsBackToThinkingEnabledWhenThinkingOffFailsAndCachesCapability() {
        AtomicInteger calls = new AtomicInteger();
        ChatModel mockModel = new ChatModel() {
            @Override
            public ChatResponse call(Prompt prompt) {
                calls.incrementAndGet();
                if (prompt.getOptions() instanceof OpenAiChatOptions opts
                        && opts.getExtraBody() != null
                        && !opts.getExtraBody().isEmpty()) {
                    throw new RuntimeException("400 extra_body enable_thinking not supported");
                }
                return new ChatResponse(List.of(new Generation(
                        new AssistantMessage("<think>internal</think>```json\n{\"ok\":true}\n```"))));
            }
        };

        MemoryProperties props = new MemoryProperties();
        props.setDistillModelCode("glm-5.3-flash");
        DistillModelProvider provider = code -> Optional.of(new DistillModelProvider.ResolvedDistillModel(
                "glm-5.3-flash", "GLM-5.3-Flash", mockModel, "{\"enable_thinking\":false}"));

        MemoryResilientChatExecutor executor = new MemoryResilientChatExecutor(provider, props);

        Optional<String> first = executor.callJson("extract");
        assertTrue(first.isPresent());
        assertEquals("{\"ok\":true}", first.get());
        assertEquals(2, calls.get()); // 第 1 次尝试关思考失败 + 第 2 次开启思考成功

        Optional<String> second = executor.callJson("extract2");
        assertTrue(second.isPresent());
        assertEquals(3, calls.get()); // 已缓存不支持关思考，直接开启思考调用 1 次成功
    }

    @Test
    void doesNotCacheTransientErrorAsUnsupportedThinkingOff() {
        AtomicInteger calls = new AtomicInteger();
        ChatModel mockModel = new ChatModel() {
            @Override
            public ChatResponse call(Prompt prompt) {
                int c = calls.incrementAndGet();
                if (c == 1) {
                    throw new RuntimeException("502 Bad Gateway timeout");
                }
                return new ChatResponse(List.of(new Generation(new AssistantMessage("{\"ok\":true}"))));
            }
        };

        MemoryProperties props = new MemoryProperties();
        props.setDistillModelCode("glm-5.3-flash");
        DistillModelProvider provider = code -> Optional.of(new DistillModelProvider.ResolvedDistillModel(
                "glm-5.3-flash", "GLM-5.3-Flash", mockModel, "{\"enable_thinking\":false}"));

        MemoryResilientChatExecutor executor = new MemoryResilientChatExecutor(provider, props);

        // 第 1 次偶发 502 后降级开启思考成功（调用 2 次）
        assertTrue(executor.callJson("extract1").isPresent());
        // 第 2 次应仍尝试关思考并直接成功（仅增加 1 次调用）
        assertTrue(executor.callJson("extract2").isPresent());
        assertEquals(3, calls.get());
    }
}
