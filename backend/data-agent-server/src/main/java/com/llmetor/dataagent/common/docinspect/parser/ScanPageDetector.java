package com.llmetor.dataagent.common.docinspect.parser;

import lombok.extern.slf4j.Slf4j;
import org.apache.pdfbox.cos.COSBase;
import org.apache.pdfbox.cos.COSName;
import org.apache.pdfbox.pdmodel.PDPage;
import org.apache.pdfbox.pdmodel.PDResources;
import org.apache.pdfbox.pdmodel.graphics.PDXObject;
import org.apache.pdfbox.pdmodel.graphics.form.PDFormXObject;
import org.apache.pdfbox.pdmodel.graphics.image.PDImageXObject;

import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.Set;

/**
 * PDF 扫描页与扫描件文档判定器。
 *
 * <p>判定规则：
 * <ul>
 *     <li>单页扫描页：有效非空白字符数 &lt; 阈值（默认 30）且页内存在嵌入位图（{@link PDImageXObject}，含 Form XObject 嵌套）。</li>
 *     <li>整份扫描件：扫描页占比 &gt; 阈值（默认 50%）。</li>
 * </ul>
 */
@Slf4j
public class ScanPageDetector {

    /**
     * 统计文本中的有效字符数（剔除空白字符及不可见控制字符）。
     */
    public int countEffectiveChars(String text) {
        if (text == null || text.isEmpty()) {
            return 0;
        }
        int count = 0;
        for (int i = 0; i < text.length(); i++) {
            char c = text.charAt(i);
            if (!Character.isWhitespace(c) && !Character.isISOControl(c)) {
                count++;
            }
        }
        return count;
    }

    /**
     * 判断单个 PDF 页是否为扫描页。
     */
    public boolean isScanPage(PDPage page, String extractedText, int charThreshold) {
        int effectiveChars = countEffectiveChars(extractedText);
        if (effectiveChars >= charThreshold) {
            return false;
        }
        return hasEmbeddedImage(page);
    }

    /**
     * 检查 PDF 页资源中是否包含嵌入光栅图像（递归检查 FormXObject，并做环路保护）。
     */
    public boolean hasEmbeddedImage(PDPage page) {
        if (page == null) {
            return false;
        }
        Set<COSBase> visited = Collections.newSetFromMap(new IdentityHashMap<>());
        return hasEmbeddedImage(page.getResources(), visited, 0);
    }

    private boolean hasEmbeddedImage(PDResources resources, Set<COSBase> visited, int depth) {
        if (resources == null || depth > 8) {
            return false;
        }
        COSBase cosObj = resources.getCOSObject();
        if (cosObj != null && !visited.add(cosObj)) {
            return false;
        }
        Iterable<COSName> names = resources.getXObjectNames();
        if (names == null) {
            return false;
        }
        for (COSName name : names) {
            try {
                PDXObject xObject = resources.getXObject(name);
                if (xObject instanceof PDImageXObject) {
                    return true;
                }
                if (xObject instanceof PDFormXObject form) {
                    if (hasEmbeddedImage(form.getResources(), visited, depth + 1)) {
                        return true;
                    }
                }
            } catch (Exception e) {
                log.debug("[docinspect] 检查 XObject={} 图像属性异常，跳过: {}", name, e.getMessage());
            }
        }
        return false;
    }

    /**
     * 根据扫描页数量与总页数判定整份文档是否属于扫描件（默认扫描页占比 &gt; 50%）。
     */
    public boolean isScanDocument(int scanPageCount, int totalPages, double ratioThreshold) {
        if (totalPages <= 0) {
            return false;
        }
        return ((double) scanPageCount / totalPages) > ratioThreshold;
    }
}
