package com.llmetor.dataagent.common.docinspect.vision;

import java.util.List;

/**
 * 视觉多模态模型 SPI 接口（零框架强绑定、零业务耦合）。
 *
 * <p>公用包仅依赖本接口，宿主应用可注入基于 {@code MultimodalService} 或其他私有 VLM 的适配器实现。
 */
public interface VisionModelClient {

    /**
     * 送检单张图片封装。
     *
     * @param pageNo   原文档 1-based 页码
     * @param bytes    压缩后的图片字节流
     * @param mimeType 图片 MIME 类型（如 image/jpeg）
     */
    record ImagePart(int pageNo, byte[] bytes, String mimeType) {
    }

    /**
     * 发送多张图片与结构化提示词，返回模型原始文本输出（期望 JSON）。
     *
     * @param images      本批次图片列表（建议 ≤ 4 张）
     * @param prompt      结构化推理提示词
     * @param temperature 采样温度（建议 0.0~0.1 保证确定性）
     * @return 模型原始响应文本
     */
    String callMultiImageJson(List<ImagePart> images, String prompt, double temperature);

    /**
     * 当前视觉客户端是否可用（默认 true；未配置密钥或降级开关关闭时可返回 false）。
     */
    default boolean isAvailable() {
        return true;
    }
}
