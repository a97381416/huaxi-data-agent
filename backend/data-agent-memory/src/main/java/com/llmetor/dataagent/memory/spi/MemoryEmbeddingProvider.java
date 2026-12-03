package com.llmetor.dataagent.memory.spi;

/**
 * 向量嵌入提供端口（由业务端复用 EmbeddingModel；不可用时自动退化为纯关键词检索）。
 */
public interface MemoryEmbeddingProvider {

    boolean isAvailable();

    /** 计算文本向量；不可用或失败时返回 null（调用方安全降级） */
    float[] embed(String text);
}
