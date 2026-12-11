package com.llmetor.dataagent.common.docinspect;

import com.llmetor.dataagent.common.docinspect.model.DocInspectOptions;
import com.llmetor.dataagent.common.docinspect.model.DocInspectResult;
import com.llmetor.dataagent.common.docinspect.model.DocMode;
import com.llmetor.dataagent.common.docinspect.model.DocSource;
import com.llmetor.dataagent.common.docinspect.model.SealInspectOptions;
import com.llmetor.dataagent.common.docinspect.model.SealStatus;
import com.llmetor.dataagent.common.docinspect.vision.VisionModelClient;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * DocInspector 门面双条件分支与异常隔离端到端单元测试。
 */
class DocInspectorTest {

    @Test
    void electronicPdfWithoutSealTriggerMakesZeroVlmCalls() throws Exception {
        byte[] pdf = DocTestFixtures.createElectronicPdf(List.of(
                "Page 1 Electronic Feasibility Report Content with enough text to be electronic.",
                "Page 2 Summary Budget Details and Construction Scope."
        ));

        AtomicInteger vlmCalls = new AtomicInteger(0);
        VisionModelClient spyVlm = (images, prompt, temp) -> {
            vlmCalls.incrementAndGet();
            return "{}";
        };

        DocInspector inspector = new DocInspector(spyVlm);
        DocInspectResult result = inspector.inspect(
                DocSource.of("report.pdf", pdf),
                DocInspectOptions.defaults());

        assertEquals(DocMode.ELECTRONIC, result.getDocMode());
        assertEquals(0, vlmCalls.get(), "无需验章的电子 PDF 必须 0 次 VLM 调用");
        assertEquals(SealStatus.SKIPPED, result.getSealResult().getStatus());
        assertFalse(result.isDegraded());
        assertTrue(result.getMergedTextWithPageAnchors().contains("[第1页]"));
        assertTrue(result.getMergedTextWithPageAnchors().contains("[第2页]"));
        assertNotNull(result.getContentMd5());
        assertEquals(32, result.getContentMd5().length());
    }

    @Test
    void electronicPdfTriggeredByHintTextPreservesElectronicTextEvenWhenVlmFails() throws Exception {
        byte[] pdf = DocTestFixtures.createElectronicPdf(List.of(
                "Page 1 Electronic Approval Content Document Number 2026-418.",
                "Page 2 Footer Content Ready for Seal Check."
        ));

        AtomicInteger vlmCalls = new AtomicInteger(0);
        VisionModelClient failingVlm = (images, prompt, temp) -> {
            vlmCalls.incrementAndGet();
            throw new RuntimeException("503 Service Unavailable");
        };

        DocInspector inspector = new DocInspector(failingVlm);
        DocInspectOptions opts = DocInspectOptions.builder()
                .sealOptions(SealInspectOptions.builder().enabled(false).build())
                .extraTriggerText("上次意见：第 2 页缺公章，请补盖")
                .build();

        DocInspectResult result = inspector.inspect(DocSource.of("approval.pdf", pdf), opts);

        // 虽然规则未显式开启，但 extraTriggerText 命中“公章”关键词应自动触发纯验章
        assertEquals(1, vlmCalls.get());
        assertEquals(DocMode.ELECTRONIC, result.getDocMode());
        // TC-3.5：VLM 失败单条降级黄灯，且完整保留电子正文结果
        assertEquals(SealStatus.WARNING, result.getSealResult().getStatus());
        assertEquals("VLM_ERROR", result.getSealResult().getDegradedReason());
        assertTrue(result.isDegraded());
        assertTrue(result.getMergedTextWithPageAnchors().contains("2026-418"),
                "VLM 失败时必须保留电子正文提取结果");
    }

    @Test
    void scannedPdfMergesVlmOcrTextIntoFinalMergedAnchors() throws Exception {
        byte[] scanPdf = DocTestFixtures.createScannedPdf(3, 3);

        VisionModelClient mockVlm = (images, prompt, temp) -> """
                {
                  "pageTexts": [
                    {"pageNo": 1, "keyText": "四川省发改委批复文号：川发改〔2026〕88号"},
                    {"pageNo": 3, "keyText": "特此批复。2026年11月20日"}
                  ],
                  "sealCheck": {
                    "hasSeal": true,
                    "isRedSeal": true,
                    "seals": [{"unitName": "四川省发改委", "pageNo": 3, "color": "RED", "clarity": "HIGH", "position": "BOTTOM_RIGHT"}],
                    "matchesExpectedTarget": true,
                    "missingTargets": [],
                    "confidence": "HIGH",
                    "evidence": "第3页红章清晰"
                  }
                }
                """;

        DocInspector inspector = new DocInspector(mockVlm);
        DocInspectResult result = inspector.inspect(
                DocSource.of("scanned-approval.pdf", scanPdf),
                DocInspectOptions.defaults());

        assertEquals(DocMode.SCAN, result.getDocMode());
        assertEquals(SealStatus.PASSED, result.getSealResult().getStatus());
        assertFalse(result.isDegraded());
        assertTrue(result.getMergedTextWithPageAnchors().contains("[第1页]"));
        assertTrue(result.getMergedTextWithPageAnchors().contains("川发改〔2026〕88号"));
        assertTrue(result.getMergedTextWithPageAnchors().contains("[第3页]"));
        assertTrue(result.getMergedTextWithPageAnchors().contains("特此批复"));
    }
}
