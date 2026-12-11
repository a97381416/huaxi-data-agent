package com.llmetor.dataagent.common.docinspect.parser;

import com.llmetor.dataagent.common.docinspect.DocTestFixtures;
import com.llmetor.dataagent.common.docinspect.model.DocMode;
import com.llmetor.dataagent.common.docinspect.model.DocSource;
import com.llmetor.dataagent.common.docinspect.model.DocTextResult;
import com.llmetor.dataagent.common.docinspect.model.PageText;
import com.llmetor.dataagent.common.docinspect.model.TextParseOptions;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * TC-2.1：公用包 V1 分层解析器与超长文预算裁剪器单元测试。
 */
class LayeredDocParserTest {

    private final LayeredDocParser parser = new LayeredDocParser();
    private final PageTextBudgetTrimmer trimmer = new PageTextBudgetTrimmer();

    @Test
    void electronic10PagePdfProducesExactPageAnchors() throws Exception {
        List<String> pages = new ArrayList<>();
        for (int i = 1; i <= 10; i++) {
            pages.add("Page " + i + " Electronic Document Body Content with sufficient characters for verification " + i);
        }
        byte[] pdfBytes = DocTestFixtures.createElectronicPdf(pages);

        DocTextResult result = parser.parse(DocSource.of("approval-10p.pdf", pdfBytes), TextParseOptions.defaults());

        assertFalse(result.isDegraded());
        assertEquals(DocMode.ELECTRONIC, result.getDocMode());
        assertEquals(10, result.getTotalPages());
        assertEquals(0, result.getScanPageCount());
        assertFalse(result.isTrimmed());
        assertEquals(10, result.getPages().size());
        for (int i = 1; i <= 10; i++) {
            assertTrue(result.getMergedTextWithPageAnchors().contains("[第" + i + "页]"),
                    "缺少页码锚点 [第" + i + "页]");
        }
    }

    @Test
    void long100PagePdfTrimsToHeadKeyPagesAndTail() throws Exception {
        // 构造 100 页超长文档：第 45 页含“总投资”，第 60 页含“批复”，其余中间页为普通填充正文
        List<PageText> pages = new ArrayList<>(100);
        String filler = "常规技术说明与附件明细条款内容重复段落。".repeat(25);
        for (int i = 1; i <= 100; i++) {
            String text;
            if (i == 45) {
                text = "核心概算表：本项目估算总投资 12.40 亿元，资金来源为财政预算与自筹。" + filler;
            } else if (i == 60) {
                text = "经研究同意可研报告，特此批复。建设规模按方案一实施。" + filler;
            } else {
                text = "第" + i + "页普通正文：" + filler;
            }
            pages.add(PageText.builder()
                    .pageNo(i)
                    .text(text)
                    .scanPage(false)
                    .charCount(text.length())
                    .build());
        }

        TextParseOptions opts = TextParseOptions.builder()
                .maxTotalChars(4000)
                .headPages(3)
                .tailPages(3)
                .build();

        PageTextBudgetTrimmer.TrimResult trimmed = trimmer.trim(pages, opts);

        assertTrue(trimmed.trimmed(), "100 页超长文应触发预算裁剪");
        assertTrue(trimmed.mergedText().length() <= opts.getMaxTotalChars(),
                "裁剪后总字数应不超过 maxTotalChars 预算");

        List<Integer> keptNos = trimmed.keptPages().stream().map(PageText::getPageNo).toList();
        // 前 3 页必留
        assertTrue(keptNos.containsAll(List.of(1, 2, 3)), "前 3 页必须保留: " + keptNos);
        // 含“总投资 / 批复”关键页必留
        assertTrue(keptNos.contains(45), "含总投资关键词的第 45 页必须保留: " + keptNos);
        assertTrue(keptNos.contains(60), "含批复关键词的第 60 页必须保留: " + keptNos);
        // 末 3 页必留
        assertTrue(keptNos.containsAll(List.of(98, 99, 100)), "末 3 页必须保留: " + keptNos);
        // 省略提示存在
        assertTrue(trimmed.mergedText().contains("已省略第"), "非连续页之间应有省略提示");
        assertTrue(trimmed.mergedText().contains("[第45页]"));
        assertTrue(trimmed.mergedText().contains("[第60页]"));
    }

    @Test
    void encryptedAndCorruptedPdfDegradeGracefullyWithoutCrash() throws Exception {
        byte[] encryptedBytes = DocTestFixtures.createEncryptedPdf("secret123");
        DocTextResult encryptedRes = parser.parse(DocSource.of("locked.pdf", encryptedBytes), TextParseOptions.defaults());

        assertTrue(encryptedRes.isDegraded());
        assertEquals(DocMode.CORRUPTED, encryptedRes.getDocMode());
        assertEquals("PDF_ENCRYPTED", encryptedRes.getDegradedReason());

        byte[] corruptedBytes = "%PDF-1.7\nGARBAGE_BROKEN_STREAM_DATA_!@#$".getBytes(StandardCharsets.UTF_8);
        DocTextResult corruptedRes = parser.parse(DocSource.of("broken.pdf", corruptedBytes), TextParseOptions.defaults());

        assertTrue(corruptedRes.isDegraded());
        assertEquals(DocMode.CORRUPTED, corruptedRes.getDocMode());
        assertNotNull(corruptedRes.getDegradedReason());
        assertEquals("FILE_CORRUPTED", corruptedRes.getDegradedReason());
    }

    @Test
    void scannedPdfAndHardLimitsAndOfficeAreDetectedAccurately() throws Exception {
        // 扫描件 PDF 判定
        byte[] scannedBytes = DocTestFixtures.createScannedPdf(4, 4);
        DocTextResult scanRes = parser.parse(DocSource.of("scan-4p.pdf", scannedBytes), TextParseOptions.defaults());
        assertFalse(scanRes.isDegraded());
        assertEquals(DocMode.SCAN, scanRes.getDocMode());
        assertTrue(scanRes.isScanDocument());
        assertEquals(4, scanRes.getScanPageCount());

        // PDF 页数超限降级
        TextParseOptions strictPages = TextParseOptions.builder().maxPdfPages(2).build();
        DocTextResult overPageRes = parser.parse(DocSource.of("scan-4p.pdf", scannedBytes), strictPages);
        assertTrue(overPageRes.isDegraded());
        assertEquals("PDF_EXCEEDS_MAX_PAGES", overPageRes.getDegradedReason());

        // 单文件大小超限降级
        TextParseOptions strictSize = TextParseOptions.builder().maxFileSizeBytes(128).build();
        DocTextResult overSizeRes = parser.parse(DocSource.of("scan-4p.pdf", scannedBytes), strictSize);
        assertTrue(overSizeRes.isDegraded());
        assertEquals("FILE_SIZE_EXCEEDED", overSizeRes.getDegradedReason());

        // Office / 纯文本通过 Tika 抽文
        byte[] txtBytes = "项目名称：测试工程\n批复文号：川发改〔2026〕1号".getBytes(StandardCharsets.UTF_8);
        DocTextResult officeRes = parser.parse(DocSource.of("memo.txt", txtBytes), TextParseOptions.defaults());
        assertFalse(officeRes.isDegraded());
        assertEquals(DocMode.OFFICE, officeRes.getDocMode());
        assertTrue(officeRes.getMergedTextWithPageAnchors().contains("川发改〔2026〕1号"));

        // 图片形态识别
        DocTextResult imgRes = parser.parse(DocSource.of("photo.jpg", new byte[]{1, 2, 3, 4}), TextParseOptions.defaults());
        assertFalse(imgRes.isDegraded());
        assertEquals(DocMode.IMAGE, imgRes.getDocMode());
        assertTrue(imgRes.isScanDocument());
    }

    @Test
    void unsupportedBinaryFormatsDegradeSafelyWithoutGarbageText() {
        // TC-504 样本 D：把 .zip / .ofd 改名上传 → 单条 UNSUPPORTED_FORMAT 安全降级，
        // 绝不送 Tika 抽出垃圾文本、绝不抛未捕获异常
        byte[] zipBytes = "PK\u0003\u0004fake-zip-binary-junk".getBytes(StandardCharsets.UTF_8);
        DocTextResult zipRes = parser.parse(DocSource.of("materials.zip", zipBytes), TextParseOptions.defaults());
        assertTrue(zipRes.isDegraded());
        assertEquals("UNSUPPORTED_FORMAT", zipRes.getDegradedReason());
        assertEquals(DocMode.CORRUPTED, zipRes.getDocMode());

        DocTextResult ofdRes = parser.parse(DocSource.of("batch.ofd", zipBytes), TextParseOptions.defaults());
        assertTrue(ofdRes.isDegraded());
        assertEquals("UNSUPPORTED_FORMAT", ofdRes.getDegradedReason());
    }
}
