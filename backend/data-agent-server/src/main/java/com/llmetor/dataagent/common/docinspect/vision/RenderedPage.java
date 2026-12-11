package com.llmetor.dataagent.common.docinspect.vision;

import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.awt.image.BufferedImage;

/**
 * 渲染压缩后的单页视觉图像对象（同时持有 JPEG 字节流与内存 RGB 图像，避免 HSV 二次解码）。
 */
@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class RenderedPage {

    /** 1-based 原文档页码 */
    private int pageNo;

    /** 压缩后的 JPEG 字节数组（直接送往 VLM） */
    private byte[] jpegBytes;

    /** 缩放后的 RGB 位图（供 10ms HSV 物理初筛直接使用） */
    private BufferedImage rgbImage;

    /** 输出图像宽度（像素） */
    private int width;

    /** 输出图像高度（像素） */
    private int height;

    /** MIME 类型（固定 image/jpeg） */
    @Builder.Default
    private String mimeType = "image/jpeg";
}
