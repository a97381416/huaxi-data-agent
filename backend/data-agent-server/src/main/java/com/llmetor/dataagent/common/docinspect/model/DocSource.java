package com.llmetor.dataagent.common.docinspect.model;

import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;

/**
 * 通用待核验文档输入源（零业务耦合，仅承载文件名、原始字节流、MIME 与内容摘要）。
 */
@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class DocSource {

    /** 原始文件名（含扩展名，用于格式推断与日志标识） */
    private String fileName;

    /** 文档原始字节内容 */
    private byte[] bytes;

    /** 可选 MIME 类型 */
    private String mimeType;

    /** 可选内容 MD5（未提供时可按需计算） */
    private String contentMd5;

    public static DocSource of(String fileName, byte[] bytes) {
        return DocSource.builder()
                .fileName(fileName)
                .bytes(bytes)
                .build();
    }

    public static DocSource of(String fileName, byte[] bytes, String mimeType, String contentMd5) {
        return DocSource.builder()
                .fileName(fileName)
                .bytes(bytes)
                .mimeType(mimeType)
                .contentMd5(contentMd5)
                .build();
    }

    /**
     * 获取小写扩展名（不含点号），无扩展名返回空字符串。
     */
    public String extension() {
        if (fileName == null || fileName.isBlank()) {
            return "";
        }
        int dot = fileName.lastIndexOf('.');
        if (dot < 0 || dot == fileName.length() - 1) {
            return "";
        }
        return fileName.substring(dot + 1).trim().toLowerCase();
    }

    /**
     * 文件字节大小。
     */
    public long sizeBytes() {
        return bytes == null ? 0L : bytes.length;
    }

    /**
     * 返回内容 MD5；若未预填则基于当前字节流实时计算并缓存。
     */
    public String resolveContentMd5() {
        if (contentMd5 != null && !contentMd5.isBlank()) {
            return contentMd5;
        }
        if (bytes == null || bytes.length == 0) {
            return "";
        }
        try {
            MessageDigest md = MessageDigest.getInstance("MD5");
            this.contentMd5 = HexFormat.of().formatHex(md.digest(bytes));
            return this.contentMd5;
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("MD5 算法不可用", e);
        }
    }
}
