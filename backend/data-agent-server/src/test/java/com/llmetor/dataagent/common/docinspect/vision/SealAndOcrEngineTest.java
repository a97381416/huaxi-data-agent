package com.llmetor.dataagent.common.docinspect.vision;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.llmetor.dataagent.common.docinspect.DocTestFixtures;
import com.llmetor.dataagent.common.docinspect.model.ConfidenceLevel;
import com.llmetor.dataagent.common.docinspect.model.DocMode;
import com.llmetor.dataagent.common.docinspect.model.DocSource;
import com.llmetor.dataagent.common.docinspect.model.SealInspectOptions;
import com.llmetor.dataagent.common.docinspect.model.SealStatus;
import com.llmetor.dataagent.common.docinspect.model.SealVerifyResult;
import org.junit.jupiter.api.Test;

import javax.imageio.ImageIO;
import java.awt.image.BufferedImage;
import java.io.ByteArrayOutputStream;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * TC-3.3（合规红线硬裁决）、TC-3.4（20 页纯扫描件二合一分批控预算）、TC-3.5（故障降级）单元测试。
 */
class SealAndOcrEngineTest {

    // ======================== TC-3.3：合规红线零例外门禁 ========================

    @Test
    void grayscaleCopyOverridesHighConfidenceVlmToLowWarning() throws Exception {
        BufferedImage grayImg = DocTestFixtures.toGrayscaleCopy(
                DocTestFixtures.createColoredRedSealImage(800, 1120));
        byte[] pngBytes = toPngBytes(grayImg);

        // Mock VLM 发生误判：对黑白件宣称存在高置信度红章
        VisionModelClient hallucinatingVlm = (images, prompt, temp) -> """
                {
                  "sealCheck": {
                    "hasSeal": true,
                    "isRedSeal": true,
                    "seals": [{"unitName": "某发展改革委", "pageNo": 1, "color": "RED", "clarity": "HIGH", "position": "BOTTOM_RIGHT"}],
                    "matchesExpectedTarget": true,
                    "missingTargets": [],
                    "confidence": "HIGH",
                    "evidence": "可见公章"
                  }
                }
                """;

        SealAndOcrEngine engine = new SealAndOcrEngine(hallucinatingVlm);
        SealVerifyResult res = engine.verifySealOnly(
                DocSource.of("gray-copy.png", pngBytes), DocMode.IMAGE, 1, List.of(), SealInspectOptions.defaults());

        // 合规红线硬断言 + 反向禁止项（绝不标绿）
        assertNotEquals(SealStatus.PASSED, res.getStatus(), "黑白件绝不允许产出 PASSED");
        assertEquals(SealStatus.WARNING, res.getStatus());
        assertEquals(ConfidenceLevel.LOW, res.getConfidence());
        assertFalse(res.isRedSeal());
        assertTrue(res.isDegraded());
        assertEquals("GRAYSCALE_SCAN", res.getDegradedReason());
        assertTrue(res.getWarningMessage().contains("黑白/灰度扫描件"));
    }

    @Test
    void zeroRedPixelsPhysicallyVetoesVlmRedSealHallucination() throws Exception {
        // 含蓝色表头但完全无红章像素的彩页（grayscale=false，专门检验零红像素反幻觉路径）
        BufferedImage blueNoRed = DocTestFixtures.createColoredBlueHeaderNoRedImage(800, 1120);
        byte[] pngBytes = toPngBytes(blueNoRed);

        VisionModelClient hallucinatingVlm = (images, prompt, temp) -> """
                {
                  "sealCheck": {
                    "hasSeal": true,
                    "isRedSeal": true,
                    "seals": [{"unitName": "某单位", "pageNo": 1, "color": "RED", "clarity": "HIGH", "position": "BOTTOM_RIGHT"}],
                    "matchesExpectedTarget": true,
                    "missingTargets": [],
                    "confidence": "HIGH",
                    "evidence": "右下角疑似红章"
                  }
                }
                """;

        SealAndOcrEngine engine = new SealAndOcrEngine(hallucinatingVlm);
        SealVerifyResult res = engine.verifySealOnly(
                DocSource.of("blue-no-red.png", pngBytes), DocMode.IMAGE, 1, List.of(), SealInspectOptions.defaults());

        assertNotEquals(SealStatus.PASSED, res.getStatus(), "无红像素页绝不允许产出 PASSED");
        assertEquals(SealStatus.WARNING, res.getStatus());
        assertEquals(ConfidenceLevel.LOW, res.getConfidence());
        assertFalse(res.isRedSeal());
        assertTrue(res.isDegraded());
        assertEquals("NO_RED_PIXEL_CONFLICT", res.getDegradedReason());
        assertTrue(res.getWarningMessage().contains("未检测到红色印章像素特征"));
    }

    @Test
    void mediumOrLowConfidenceDegradesToWarningWithoutFalsePassOrFalseMissing() throws Exception {
        BufferedImage redSealImg = DocTestFixtures.createColoredRedSealImage(800, 1120);
        byte[] pngBytes = toPngBytes(redSealImg);

        VisionModelClient uncertainVlm = (images, prompt, temp) -> """
                ```json
                {
                  "sealCheck": {
                    "hasSeal": true,
                    "isRedSeal": true,
                    "seals": [{"unitName": "模糊单位", "pageNo": 1, "color": "RED", "clarity": "LOW", "position": "BOTTOM_RIGHT"}],
                    "matchesExpectedTarget": true,
                    "missingTargets": [],
                    "confidence": "MEDIUM",
                    "evidence": "印章边缘遮挡模糊"
                  }
                }
                ```
                """;

        SealAndOcrEngine engine = new SealAndOcrEngine(uncertainVlm);
        SealVerifyResult res = engine.verifySealOnly(
                DocSource.of("blur-seal.png", pngBytes), DocMode.IMAGE, 1, List.of(), SealInspectOptions.defaults());

        assertNotEquals(SealStatus.PASSED, res.getStatus(), "MEDIUM 置信度绝不允许自动标绿");
        assertNotEquals(SealStatus.MISSING, res.getStatus(), "MEDIUM 置信度绝不允许盲目判红误杀");
        assertEquals(SealStatus.WARNING, res.getStatus());
        assertEquals(ConfidenceLevel.MEDIUM, res.getConfidence());
        assertTrue(res.isDegraded());
        assertEquals("LOW_CONFIDENCE", res.getDegradedReason());
    }

    @Test
    void coloredRedSealHighConfidencePassesAndMissingTargetReportsMissing() throws Exception {
        BufferedImage redSealImg = DocTestFixtures.createColoredRedSealImage(800, 1120);
        byte[] pngBytes = toPngBytes(redSealImg);

        // 场景 A：彩页 + 红像素簇 + HIGH + 匹配目标 -> PASSED
        VisionModelClient passVlm = (images, prompt, temp) -> """
                {
                  "sealCheck": {
                    "hasSeal": true,
                    "isRedSeal": true,
                    "seals": [{"unitName": "四川省发展和改革委员会", "pageNo": 1, "color": "RED", "clarity": "HIGH", "position": "BOTTOM_RIGHT"}],
                    "signDate": "2026-11-18",
                    "matchesExpectedTarget": true,
                    "missingTargets": [],
                    "confidence": "HIGH",
                    "evidence": "第1页右下角见清晰红色圆形公章"
                  }
                }
                """;
        SealVerifyResult passRes = new SealAndOcrEngine(passVlm).verifySealOnly(
                DocSource.of("pass.png", pngBytes), DocMode.IMAGE, 1, List.of(), SealInspectOptions.defaults());

        assertEquals(SealStatus.PASSED, passRes.getStatus());
        assertTrue(passRes.isRedSeal());
        assertEquals(ConfidenceLevel.HIGH, passRes.getConfidence());
        assertEquals(1, passRes.getSealPageNo());
        assertFalse(passRes.isDegraded());
        assertTrue(passRes.getWarningMessage().contains("四川省发展和改革委员会"));

        // 场景 B：彩页 + 多主体缺乙方章 + HIGH -> MISSING
        VisionModelClient missingVlm = (images, prompt, temp) -> """
                {
                  "sealCheck": {
                    "hasSeal": true,
                    "isRedSeal": true,
                    "seals": [{"unitName": "甲方建设单位", "pageNo": 1, "color": "RED", "clarity": "HIGH", "position": "BOTTOM_LEFT"}],
                    "matchesExpectedTarget": false,
                    "missingTargets": ["乙方代理机构公章"],
                    "confidence": "HIGH",
                    "evidence": "仅见甲方公章，缺乙方代理机构公章"
                  }
                }
                """;
        SealVerifyResult missingRes = new SealAndOcrEngine(missingVlm).verifySealOnly(
                DocSource.of("missing-party-b.png", pngBytes), DocMode.IMAGE, 1, List.of(), SealInspectOptions.defaults());

        assertEquals(SealStatus.MISSING, missingRes.getStatus());
        assertEquals(ConfidenceLevel.HIGH, missingRes.getConfidence());
        assertEquals(List.of("乙方代理机构公章"), missingRes.getMissingTargets());
        assertTrue(missingRes.getWarningMessage().contains("乙方代理机构公章"));
    }

    // ======================== TC-3.4：20 页纯扫描件二合一（≤8 页，分 2 批，绝不转全量） ========================

    @Test
    void twentyPageScannedPdfRendersAtMost8PagesIn2BatchesAndMergesOcrAndSeal() throws Exception {
        // 20 页纯扫描 PDF，第 20 页盖有清晰红章
        byte[] scanPdf20 = DocTestFixtures.createScannedPdf(20, 20);

        List<Integer> renderedPageRecord = new ArrayList<>();
        List<Integer> jpegByteSizes = new ArrayList<>();
        PdfPageRenderer recordingRenderer = new PdfPageRenderer() {
            @Override
            public List<RenderedPage> renderPdfPages(byte[] pdfBytes, List<Integer> pageNumbers,
                                                     float dpi, int maxLongEdgePx, float jpegQuality) throws java.io.IOException {
                renderedPageRecord.addAll(pageNumbers);
                List<RenderedPage> pages = super.renderPdfPages(pdfBytes, pageNumbers, dpi, maxLongEdgePx, jpegQuality);
                for (RenderedPage p : pages) {
                    jpegByteSizes.add(p.getJpegBytes().length);
                    assertTrue(Math.max(p.getWidth(), p.getHeight()) <= 1600, "渲染长边必须 ≤ 1600px");
                }
                return pages;
            }
        };

        AtomicInteger vlmBatchCalls = new AtomicInteger(0);
        VisionModelClient batchMockVlm = (images, prompt, temp) -> {
            int callIdx = vlmBatchCalls.incrementAndGet();
            assertTrue(images.size() <= 4, "单批 VLM 送图数不得超过 4 张，实际=" + images.size());
            boolean hasPage20 = images.stream().anyMatch(img -> img.pageNo() == 20);
            if (hasPage20) {
                return """
                        {
                          "pageTexts": [
                            {"pageNo": 1, "keyText": "四川省发展和改革委员会文件 川发改基础〔2026〕418号 总投资12.40亿元"},
                            {"pageNo": 20, "keyText": "特此批复。四川省发展和改革委员会 2026年11月18日"}
                          ],
                          "sealCheck": {
                            "hasSeal": true,
                            "isRedSeal": true,
                            "seals": [{"unitName": "四川省发展和改革委员会", "pageNo": 20, "color": "RED", "clarity": "HIGH", "position": "BOTTOM_RIGHT"}],
                            "signDate": "2026-11-18",
                            "matchesExpectedTarget": true,
                            "missingTargets": [],
                            "confidence": "HIGH",
                            "evidence": "第20页右下角见清晰红色圆形公章"
                          }
                        }
                        """;
            }
            return """
                    {
                      "pageTexts": [
                        {"pageNo": 2, "keyText": "第2页：建设规模与主要建设内容说明"}
                      ],
                      "sealCheck": {
                        "hasSeal": false,
                        "isRedSeal": false,
                        "seals": [],
                        "matchesExpectedTarget": false,
                        "missingTargets": ["四川省发展和改革委员会"],
                        "confidence": "HIGH",
                        "evidence": "本批次中间正文页无公章"
                      }
                    }
                    """;
        };

        SealAndOcrEngine engine = new SealAndOcrEngine(
                new KeyPageSelector(), recordingRenderer, new HsvSealPreFilter(), batchMockVlm, new ObjectMapper());

        SealInspectOptions opts = SealInspectOptions.builder()
                .enabled(true)
                .expectedTargets(List.of("四川省发展和改革委员会"))
                .build();

        SealAndOcrEngine.VisionInspectOutput output = engine.inspectScanWithOcrAndSeal(
                DocSource.of("scan-20p.pdf", scanPdf20), DocMode.SCAN, 20, List.of(), opts);

        // 反向断言：绝不转全量 20 张图，硬上限严格 ≤ 8
        assertEquals(8, renderedPageRecord.size(), "20 页扫描件应严格抽取 8 页，绝不转全量 20 页");
        assertTrue(renderedPageRecord.size() < 20);
        assertEquals(2, vlmBatchCalls.get(), "8 页按每批 ≤4 张应触发 2 次 VLM 调用");

        // 成本体积门禁：单张压图 < 500KB
        for (int size : jpegByteSizes) {
            assertTrue(size < 500 * 1024, "单张压缩 JPEG 体积应 < 500KB，实际=" + size);
        }

        // 合并 OCR 正文 + 融合验章结果均准确
        assertEquals(3, output.ocrPages().size());
        assertTrue(output.ocrPages().stream().anyMatch(p -> p.getPageNo() == 1 && p.getText().contains("12.40亿元")));
        assertTrue(output.ocrPages().stream().anyMatch(p -> p.getPageNo() == 20 && p.getText().contains("特此批复")));

        SealVerifyResult seal = output.sealResult();
        assertEquals(SealStatus.PASSED, seal.getStatus());
        assertEquals(20, seal.getSealPageNo());
        assertEquals(2, seal.getVlmCallCount());
    }

    // ======================== TC-3.5：VLM 超时/异常或不可用优雅降级 ========================

    @Test
    void vlmTimeoutOrUnavailableDegradesToWarningWithoutThrowing() throws Exception {
        BufferedImage redSealImg = DocTestFixtures.createColoredRedSealImage(600, 840);
        byte[] pngBytes = toPngBytes(redSealImg);

        // VLM 抛超时异常
        VisionModelClient timeoutVlm = (images, prompt, temp) -> {
            throw new RuntimeException("429 Too Many Requests / Read timed out");
        };
        SealVerifyResult errRes = new SealAndOcrEngine(timeoutVlm).verifySealOnly(
                DocSource.of("timeout.png", pngBytes), DocMode.IMAGE, 1, List.of(), SealInspectOptions.defaults());

        assertNotEquals(SealStatus.PASSED, errRes.getStatus());
        assertEquals(SealStatus.WARNING, errRes.getStatus());
        assertEquals(ConfidenceLevel.LOW, errRes.getConfidence());
        assertTrue(errRes.isDegraded());
        assertEquals("VLM_ERROR", errRes.getDegradedReason());

        // VisionModelClient 未配置（null）
        SealVerifyResult unavailRes = new SealAndOcrEngine(null).verifySealOnly(
                DocSource.of("no-vlm.png", pngBytes), DocMode.IMAGE, 1, List.of(), SealInspectOptions.defaults());

        assertNotEquals(SealStatus.PASSED, unavailRes.getStatus());
        assertEquals(SealStatus.WARNING, unavailRes.getStatus());
        assertTrue(unavailRes.isDegraded());
        assertEquals("VLM_UNAVAILABLE", unavailRes.getDegradedReason());
    }

    // ======================== P0-6：多批次融合裁决合规红线 ========================

    @Test
    void multiBatchCrossMatchTakesLowestConfidenceAndNeverFlipsUnmatchedToPassed() throws Exception {
        byte[] scanPdf8 = DocTestFixtures.createScannedPdf(8, 1);
        // 构造每批 4 张图，共 2 批；均含清晰红章像素以确保通过 HSV 检查
        SealAndOcrEngine engine = new SealAndOcrEngine(null);
        List<SealAndOcrEngine.BatchSealRaw> crossBatches = List.of(
                new SealAndOcrEngine.BatchSealRaw(true, true,
                        List.of(com.llmetor.dataagent.common.docinspect.model.SealItem.builder()
                                .unitName("甲方单位").pageNo(1).color("RED").clarity("HIGH").build()),
                        false, null, false, List.of("乙方单位"), ConfidenceLevel.HIGH, "第1批见甲方章"),
                new SealAndOcrEngine.BatchSealRaw(true, true,
                        List.of(com.llmetor.dataagent.common.docinspect.model.SealItem.builder()
                                .unitName("乙方单位").pageNo(8).color("RED").clarity("LOW").build()),
                        false, null, false, List.of("甲方单位"), ConfidenceLevel.LOW, "第2批乙方章模糊")
        );
        SealInspectOptions multiTargetOpts = SealInspectOptions.builder()
                .expectedTargets(List.of("甲方单位", "乙方单位"))
                .build();
        SealAndOcrEngine.BatchSealRaw mergedCross = engine.mergeBatchSeals(crossBatches, multiTargetOpts);
        assertTrue(mergedCross.matchesExpectedTarget());
        assertEquals(ConfidenceLevel.LOW, mergedCross.confidence(),
                "跨批次拼凑匹配时必须取最低置信度 LOW，绝不允许 HIGH + LOW 提权为 HIGH");

        // 两批均 matchesExpectedTarget=false 且未填 missingTargets，绝不能翻转为 true
        List<SealAndOcrEngine.BatchSealRaw> wrongSeals = List.of(
                new SealAndOcrEngine.BatchSealRaw(true, true,
                        List.of(com.llmetor.dataagent.common.docinspect.model.SealItem.builder()
                                .unitName("无关第三方").pageNo(1).color("RED").clarity("HIGH").build()),
                        false, null, false, List.of(), ConfidenceLevel.HIGH, "批1印章不符"),
                new SealAndOcrEngine.BatchSealRaw(true, true,
                        List.of(com.llmetor.dataagent.common.docinspect.model.SealItem.builder()
                                .unitName("无关第三方").pageNo(8).color("RED").clarity("HIGH").build()),
                        false, null, false, List.of(), ConfidenceLevel.HIGH, "批2印章不符")
        );
        SealAndOcrEngine.BatchSealRaw mergedWrong = engine.mergeBatchSeals(wrongSeals, SealInspectOptions.defaults());
        assertFalse(mergedWrong.matchesExpectedTarget(),
                "所有批次 matchesExpectedTarget 均为 false 时，绝不能因 missingTargets 为空翻转为 true");
        assertFalse(scanPdf8.length == 0);
    }

    private static byte[] toPngBytes(BufferedImage img) throws Exception {
        ByteArrayOutputStream baos = new ByteArrayOutputStream();
        ImageIO.write(img, "png", baos);
        return baos.toByteArray();
    }
}
