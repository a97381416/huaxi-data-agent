package com.llmetor.dataagent.common.docinspect;

import com.llmetor.dataagent.common.docinspect.model.DocInspectOptions;
import com.llmetor.dataagent.common.docinspect.model.DocInspectResult;
import com.llmetor.dataagent.common.docinspect.model.DocMode;
import com.llmetor.dataagent.common.docinspect.model.DocSource;
import com.llmetor.dataagent.common.docinspect.model.DocTextResult;
import com.llmetor.dataagent.common.docinspect.model.PageText;
import com.llmetor.dataagent.common.docinspect.model.SealInspectOptions;
import com.llmetor.dataagent.common.docinspect.model.SealStatus;
import com.llmetor.dataagent.common.docinspect.model.SealVerifyResult;
import com.llmetor.dataagent.common.docinspect.model.TextParseOptions;
import com.llmetor.dataagent.common.docinspect.model.ConfidenceLevel;
import com.llmetor.dataagent.common.docinspect.parser.LayeredDocParser;
import com.llmetor.dataagent.common.docinspect.parser.PageTextBudgetTrimmer;
import com.llmetor.dataagent.common.docinspect.vision.KeyPageSelector;
import com.llmetor.dataagent.common.docinspect.vision.SealAndOcrEngine;
import com.llmetor.dataagent.common.docinspect.vision.VisionModelClient;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 通用文档核验统一门面（零业务耦合，公用包唯一对外入口）。
 *
 * <p>提供三大能力：
 * <ol>
 *     <li>{@link #inspect(DocSource, DocInspectOptions)}：全流程编排（V1 抽文与形态识别 → 双条件视觉分支 → OCR 正文合并 + 合规红线验章）；</li>
 *     <li>{@link #extractTextOnly(DocSource, TextParseOptions)}：仅 V1 文本解析与扫描页判定（0 次 VLM 调用）；</li>
 *     <li>{@link #verifySealOnly(DocSource, SealInspectOptions)}：仅 V2 视觉验章（纯验章模式，≤ 4 页预算）。</li>
 * </ol>
 */
public class DocInspector {

    private final LayeredDocParser layeredDocParser;
    private final PageTextBudgetTrimmer trimmer;
    private final SealAndOcrEngine sealAndOcrEngine;

    public DocInspector(VisionModelClient visionModelClient) {
        this(new LayeredDocParser(), new PageTextBudgetTrimmer(), new SealAndOcrEngine(visionModelClient));
    }

    public DocInspector(LayeredDocParser layeredDocParser,
                        PageTextBudgetTrimmer trimmer,
                        SealAndOcrEngine sealAndOcrEngine) {
        this.layeredDocParser = layeredDocParser;
        this.trimmer = trimmer;
        this.sealAndOcrEngine = sealAndOcrEngine;
    }

    /**
     * 综合核验文档（文本解析 + 按需视觉 OCR/验章二合一或纯验章）。
     */
    public DocInspectResult inspect(DocSource source, DocInspectOptions options) {
        long startMs = System.currentTimeMillis();
        DocInspectOptions opts = options != null ? options : DocInspectOptions.defaults();
        TextParseOptions textOpts = opts.getTextOptions() != null ? opts.getTextOptions() : TextParseOptions.defaults();

        String fileName = source != null ? source.getFileName() : null;
        String contentMd5 = source != null ? source.resolveContentMd5() : "";

        // 1. V1 分层文本解析与电子/扫描形态识别
        DocTextResult textResult = layeredDocParser.parse(source, textOpts);
        if (textResult.isDegraded()) {
            return DocInspectResult.builder()
                    .fileName(fileName)
                    .contentMd5(contentMd5)
                    .docMode(textResult.getDocMode())
                    .totalPages(textResult.getTotalPages())
                    .scanPageCount(textResult.getScanPageCount())
                    .pages(textResult.getPages())
                    .trimmedPages(textResult.getTrimmedPages())
                    .mergedTextWithPageAnchors(textResult.getMergedTextWithPageAnchors())
                    .trimmed(textResult.isTrimmed())
                    .sealResult(SealVerifyResult.skipped("文档解析降级跳过视觉核验: " + textResult.getDegradedReason()))
                    .degraded(true)
                    .degradedReason(textResult.getDegradedReason())
                    .totalCostMs(elapsed(startMs))
                    .build();
        }

        SealInspectOptions effectiveSealOpts = buildEffectiveSealOptions(opts);
        List<PageText> finalPages = textResult.getPages();
        List<PageText> finalTrimmedPages = textResult.getTrimmedPages();
        String finalMergedText = textResult.getMergedTextWithPageAnchors();
        boolean finalTrimmed = textResult.isTrimmed();
        SealVerifyResult sealResult;

        // 2. 双条件视觉分支分流
        if (textResult.isScanDocument() && opts.isEnableVisionForScan()) {
            // 分支 A：扫描件 PDF / 图片 → VLM 二合一（OCR + 验章，上限 ≤ 8 页）
            SealAndOcrEngine.VisionInspectOutput visionOut = sealAndOcrEngine.inspectScanWithOcrAndSeal(
                    source,
                    textResult.getDocMode(),
                    textResult.getTotalPages(),
                    textResult.getPages(),
                    effectiveSealOpts);
            sealResult = visionOut.sealResult();

            if (visionOut.ocrPages() != null && !visionOut.ocrPages().isEmpty()) {
                finalPages = mergeOcrPages(textResult.getPages(), visionOut.ocrPages());
                PageTextBudgetTrimmer.TrimResult reTrim = trimmer.trim(finalPages, textOpts);
                finalTrimmedPages = reTrim.keptPages();
                finalMergedText = reTrim.mergedText();
                finalTrimmed = reTrim.trimmed();
            }
        } else if (textResult.getDocMode() == DocMode.ELECTRONIC
                && shouldTriggerElectronicSealCheck(effectiveSealOpts)) {
            // 分支 B：电子 PDF 且需验章（规则开启 OR 外部提示命中验章关键词）→ 纯验章模式（上限 ≤ 4 页）
            sealResult = sealAndOcrEngine.verifySealOnly(
                    source,
                    textResult.getDocMode(),
                    textResult.getTotalPages(),
                    textResult.getPages(),
                    effectiveSealOpts);
        } else {
            // 分支 C：电子件无需验章 / Office 文档 / 扫描件关闭视觉 → 0 次 VLM 调用
            sealResult = SealVerifyResult.skipped("当前文档无需执行视觉验章");
        }

        boolean degraded = sealResult != null && sealResult.isDegraded();
        String degradedReason = degraded ? sealResult.getDegradedReason() : null;

        return DocInspectResult.builder()
                .fileName(fileName)
                .contentMd5(contentMd5)
                .docMode(textResult.getDocMode())
                .totalPages(textResult.getTotalPages())
                .scanPageCount(textResult.getScanPageCount())
                .pages(finalPages)
                .trimmedPages(finalTrimmedPages)
                .mergedTextWithPageAnchors(finalMergedText)
                .trimmed(finalTrimmed)
                .sealResult(sealResult)
                .degraded(degraded)
                .degradedReason(degradedReason)
                .totalCostMs(elapsed(startMs))
                .build();
    }

    /**
     * 仅执行 V1 文本解析与扫描页判定（0 次 VLM 调用）。
     */
    public DocTextResult extractTextOnly(DocSource source, TextParseOptions options) {
        return layeredDocParser.parse(source, options != null ? options : TextParseOptions.defaults());
    }

    /**
     * 仅执行 V2 视觉验章（电子 PDF 纯验章上限 ≤ 4 页；图片直接核验）。
     */
    public SealVerifyResult verifySealOnly(DocSource source, SealInspectOptions options) {
        long startMs = System.currentTimeMillis();
        SealInspectOptions opts = options != null ? options : SealInspectOptions.defaults();
        DocTextResult textResult = layeredDocParser.parse(source, TextParseOptions.defaults());

        if (textResult.isDegraded()) {
            return SealVerifyResult.builder()
                    .status(SealStatus.WARNING)
                    .confidence(ConfidenceLevel.LOW)
                    .degraded(true)
                    .degradedReason(textResult.getDegradedReason())
                    .warningMessage("⚠️ 文档解析异常（" + textResult.getDegradedReason() + "），无法执行视觉验章，请人工核对")
                    .evidence(textResult.getDegradedReason())
                    .costMs(elapsed(startMs))
                    .build();
        }
        if (textResult.getDocMode() == DocMode.OFFICE) {
            return SealVerifyResult.skipped("非 PDF/图片文档，跳过视觉验章");
        }
        return sealAndOcrEngine.verifySealOnly(
                source,
                textResult.getDocMode(),
                textResult.getTotalPages(),
                textResult.getPages(),
                opts);
    }

    private boolean shouldTriggerElectronicSealCheck(SealInspectOptions sealOpts) {
        return sealOpts.isEnabled()
                || KeyPageSelector.shouldCheckSealByHintText(sealOpts.getHintTextForPageExtraction());
    }

    private SealInspectOptions buildEffectiveSealOptions(DocInspectOptions opts) {
        SealInspectOptions base = opts.getSealOptions() != null ? opts.getSealOptions() : SealInspectOptions.defaults();
        String combinedHint = combineHintText(base.getHintTextForPageExtraction(), opts.getExtraTriggerText());
        return SealInspectOptions.builder()
                .enabled(base.isEnabled())
                .expectedTargets(base.getExpectedTargets() != null ? new ArrayList<>(base.getExpectedTargets()) : List.of())
                .expectedTargetDescription(base.getExpectedTargetDescription())
                .pagesHint(base.getPagesHint())
                .mustCheckPages(base.getMustCheckPages() != null ? new ArrayList<>(base.getMustCheckPages()) : List.of())
                .hintTextForPageExtraction(combinedHint)
                .maxElectronicSealPages(base.getMaxElectronicSealPages())
                .maxScanOcrSealPages(base.getMaxScanOcrSealPages())
                .batchSize(base.getBatchSize())
                .renderDpi(base.getRenderDpi())
                .maxImageLongEdgePx(base.getMaxImageLongEdgePx())
                .jpegQuality(base.getJpegQuality())
                .requireRedSeal(base.isRequireRedSeal())
                .checkHandwrittenSign(base.isCheckHandwrittenSign())
                .build();
    }

    private String combineHintText(String a, String b) {
        boolean hasA = a != null && !a.isBlank();
        boolean hasB = b != null && !b.isBlank();
        if (hasA && hasB) {
            return a.trim() + "\n" + b.trim();
        }
        if (hasA) return a.trim();
        if (hasB) return b.trim();
        return null;
    }

    private List<PageText> mergeOcrPages(List<PageText> basePages, List<PageText> ocrPages) {
        Map<Integer, PageText> merged = new LinkedHashMap<>();
        if (basePages != null) {
            for (PageText p : basePages) {
                merged.put(p.getPageNo(), p);
            }
        }
        for (PageText ocr : ocrPages) {
            PageText existing = merged.get(ocr.getPageNo());
            if (existing == null || existing.isScanPage() || existing.getCharCount() < ocr.getCharCount()) {
                merged.put(ocr.getPageNo(), ocr);
            }
        }
        return merged.values().stream()
                .sorted((p1, p2) -> Integer.compare(p1.getPageNo(), p2.getPageNo()))
                .toList();
    }

    private long elapsed(long startMs) {
        return Math.max(0L, System.currentTimeMillis() - startMs);
    }
}
