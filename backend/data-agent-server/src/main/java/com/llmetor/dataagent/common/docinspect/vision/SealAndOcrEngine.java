package com.llmetor.dataagent.common.docinspect.vision;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.llmetor.dataagent.common.docinspect.model.ConfidenceLevel;
import com.llmetor.dataagent.common.docinspect.model.DocMode;
import com.llmetor.dataagent.common.docinspect.model.DocSource;
import com.llmetor.dataagent.common.docinspect.model.HsvPageMetrics;
import com.llmetor.dataagent.common.docinspect.model.PageText;
import com.llmetor.dataagent.common.docinspect.model.SealInspectOptions;
import com.llmetor.dataagent.common.docinspect.model.SealItem;
import com.llmetor.dataagent.common.docinspect.model.SealStatus;
import com.llmetor.dataagent.common.docinspect.model.SealVerifyResult;
import com.llmetor.miniagentx.utils.JsonRepairUtil;
import lombok.extern.slf4j.Slf4j;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.stream.Collectors;

/**
 * V2 扫描件 OCR + 视觉验章编排引擎（内置 HSV × VLM 合规红线硬融合裁决）。
 *
 * <p>核心硬约束（代码强兜底，不可绕过）：
 * <ol>
 *     <li>电子 PDF 纯验章选页严格 ≤ 4 页；扫描件 PDF / 图片二合一选页严格 ≤ 8 页，每批 ≤ 4 张图调 VLM；</li>
 *     <li>黑白/灰度扫描件：无论 VLM 输出何种结论，强制覆写 {@code confidence = LOW} + {@link SealStatus#WARNING}；</li>
 *     <li>物理零红像素冲突：全选页无红章像素簇特征而 VLM 宣称红章时，物理否决降级 {@link SealStatus#WARNING}；</li>
 *     <li>中/低置信度或 VLM 超时/异常：一律降级 {@link SealStatus#WARNING}，绝不自动标绿，绝不盲目判缺章误杀。</li>
 * </ol>
 */
@Slf4j
public class SealAndOcrEngine {

    private static final double VLM_TEMPERATURE = 0.1d;
    private static final int HARD_MAX_IMAGES_PER_BATCH = 4;

    private final KeyPageSelector keyPageSelector;
    private final PdfPageRenderer pageRenderer;
    private final HsvSealPreFilter hsvPreFilter;
    private final VisionModelClient visionModelClient;
    private final ObjectMapper objectMapper;

    /**
     * 视觉处理总输出：包含扫描件 OCR 提取的逐页正文（纯验章模式为空）与融合裁决后的验章结果。
     */
    public record VisionInspectOutput(List<PageText> ocrPages, SealVerifyResult sealResult) {
    }

    public SealAndOcrEngine(VisionModelClient visionModelClient) {
        this(new KeyPageSelector(), new PdfPageRenderer(), new HsvSealPreFilter(),
                visionModelClient, new ObjectMapper());
    }

    public SealAndOcrEngine(KeyPageSelector keyPageSelector,
                            PdfPageRenderer pageRenderer,
                            HsvSealPreFilter hsvPreFilter,
                            VisionModelClient visionModelClient,
                            ObjectMapper objectMapper) {
        this.keyPageSelector = keyPageSelector;
        this.pageRenderer = pageRenderer;
        this.hsvPreFilter = hsvPreFilter;
        this.visionModelClient = visionModelClient;
        this.objectMapper = objectMapper != null ? objectMapper : new ObjectMapper();
    }

    /**
     * 电子 PDF / 图片纯验章模式（不提取 OCR 正文，默认选页上限 4 页）。
     */
    public SealVerifyResult verifySealOnly(DocSource source,
                                           DocMode docMode,
                                           int totalPages,
                                           List<PageText> parsedPages,
                                           SealInspectOptions options) {
        return executeVisionFlow(source, docMode, totalPages, parsedPages, options, false).sealResult();
    }

    /**
     * 扫描件 PDF / 图片二合一模式（单次 VLM 调用同页提取关键文字 + 验章 JSON，默认选页上限 8 页）。
     */
    public VisionInspectOutput inspectScanWithOcrAndSeal(DocSource source,
                                                         DocMode docMode,
                                                         int totalPages,
                                                         List<PageText> parsedPages,
                                                         SealInspectOptions options) {
        return executeVisionFlow(source, docMode, totalPages, parsedPages, options, true);
    }

    private VisionInspectOutput executeVisionFlow(DocSource source,
                                                  DocMode docMode,
                                                  int totalPages,
                                                  List<PageText> parsedPages,
                                                  SealInspectOptions options,
                                                  boolean comboOcrMode) {
        long startMs = System.currentTimeMillis();
        SealInspectOptions opts = options != null ? options : SealInspectOptions.defaults();

        if (source == null || source.getBytes() == null || source.getBytes().length == 0) {
            return new VisionInspectOutput(List.of(), degradedWarning(
                    List.of(), List.of(), "EMPTY_FILE",
                    "⚠️ 文档内容为空，无法执行视觉验章，请人工核对", 0, elapsed(startMs)));
        }

        // 1. 智能选页 + 180DPI 压缩渲染（仅渲染选中页，绝不转全量）
        List<Integer> selectedPages;
        List<RenderedPage> renderedPages;
        try {
            if (docMode == DocMode.IMAGE) {
                selectedPages = List.of(1);
                renderedPages = List.of(pageRenderer.renderSingleImage(
                        source.getBytes(), opts.getMaxImageLongEdgePx(), opts.getJpegQuality()));
            } else {
                selectedPages = keyPageSelector.selectPages(totalPages, parsedPages, opts, comboOcrMode);
                if (selectedPages.isEmpty()) {
                    return new VisionInspectOutput(List.of(), SealVerifyResult.skipped("无可送检页码"));
                }
                renderedPages = pageRenderer.renderPdfPages(
                        source.getBytes(),
                        selectedPages,
                        opts.getRenderDpi(),
                        opts.getMaxImageLongEdgePx(),
                        opts.getJpegQuality());
            }
        } catch (Exception e) {
            log.warn("[docinspect] 文档转图渲染失败: file={}, err={}", source.getFileName(), e.getMessage());
            return new VisionInspectOutput(List.of(), degradedWarning(
                    List.of(), List.of(), "RENDER_ERROR",
                    "⚠️ 文档图像渲染失败，已降级待人工预览核对", 0, elapsed(startMs)));
        }

        if (renderedPages.isEmpty()) {
            return new VisionInspectOutput(List.of(), degradedWarning(
                    selectedPages, List.of(), "RENDER_EMPTY",
                    "⚠️ 未能渲染有效送检页面，请人工核对", 0, elapsed(startMs)));
        }

        List<Integer> checkedPages = renderedPages.stream().map(RenderedPage::getPageNo).toList();

        // 2. 10ms 纯 Java HSV 物理初筛
        List<HsvPageMetrics> hsvMetrics = new ArrayList<>(renderedPages.size());
        for (RenderedPage page : renderedPages) {
            hsvMetrics.add(hsvPreFilter.analyze(page.getPageNo(), page.getRgbImage()));
        }

        // 3. 检查 VLM SPI 可用性
        if (visionModelClient == null || !visionModelClient.isAvailable()) {
            log.warn("[docinspect] VisionModelClient 不可用，降级待人工核验: file={}", source.getFileName());
            return new VisionInspectOutput(List.of(), degradedWarning(
                    checkedPages, hsvMetrics, "VLM_UNAVAILABLE",
                    "⚠️ 视觉模型服务未启用，已降级待人工预览第 " + formatPages(checkedPages) + " 页核对",
                    0, elapsed(startMs)));
        }

        // 4. 分批调用 VLM（硬约束每批 ≤ 4 张图）
        int batchSize = Math.min(HARD_MAX_IMAGES_PER_BATCH, Math.max(1, opts.getBatchSize()));
        Map<Integer, PageText> mergedOcrPages = new LinkedHashMap<>();
        List<BatchSealRaw> batchSealRaws = new ArrayList<>();
        int vlmCallCount = 0;
        boolean vlmCallError = false;
        boolean jsonParseError = false;
        String lastErrorMessage = null;

        for (int start = 0; start < renderedPages.size(); start += batchSize) {
            int end = Math.min(start + batchSize, renderedPages.size());
            List<RenderedPage> batch = renderedPages.subList(start, end);

            List<VisionModelClient.ImagePart> imageParts = batch.stream()
                    .map(p -> new VisionModelClient.ImagePart(p.getPageNo(), p.getJpegBytes(), p.getMimeType()))
                    .toList();
            String prompt = comboOcrMode
                    ? buildComboOcrAndSealPrompt(batch, opts)
                    : buildPureSealPrompt(batch, opts);

            vlmCallCount++;
            try {
                String rawResp = visionModelClient.callMultiImageJson(imageParts, prompt, VLM_TEMPERATURE);
                BatchParseResult parsed = parseBatchResponse(rawResp, comboOcrMode);
                if (!parsed.valid()) {
                    jsonParseError = true;
                    lastErrorMessage = parsed.error();
                    log.warn("[docinspect] VLM 返回非预期结构化 JSON: pages={}, err={}",
                            batch.stream().map(RenderedPage::getPageNo).toList(), parsed.error());
                    continue;
                }
                for (PageText ocrPage : parsed.ocrPages()) {
                    mergedOcrPages.put(ocrPage.getPageNo(), ocrPage);
                }
                if (parsed.sealRaw() != null) {
                    batchSealRaws.add(parsed.sealRaw());
                }
            } catch (Exception e) {
                vlmCallError = true;
                lastErrorMessage = e.getMessage() != null ? e.getMessage() : e.getClass().getSimpleName();
                log.warn("[docinspect] VLM 视觉调用异常（单条降级）: file={}, pages={}, err={}",
                        source.getFileName(),
                        batch.stream().map(RenderedPage::getPageNo).toList(),
                        lastErrorMessage);
            }
        }

        List<PageText> ocrPagesList = mergedOcrPages.values().stream()
                .sorted(Comparator.comparingInt(PageText::getPageNo))
                .toList();

        // 5. 任一批次调用失败或 JSON 解析失败 → 触发合规红线降级黄灯（但保留已成功批次的 OCR 正文）
        if (vlmCallError || jsonParseError || batchSealRaws.isEmpty()) {
            String reason = vlmCallError ? "VLM_ERROR" : "VLM_JSON_PARSE_ERROR";
            String msg = vlmCallError
                    ? "⚠️ 视觉模型调用超时或异常（" + safeBrief(lastErrorMessage) + "），已降级待人工预览第 "
                    + formatPages(checkedPages) + " 页核对"
                    : "⚠️ 视觉模型返回结果无法解析，已降级待人工预览第 " + formatPages(checkedPages) + " 页核对";
            return new VisionInspectOutput(ocrPagesList, degradedWarning(
                    checkedPages, hsvMetrics, reason, msg, vlmCallCount, elapsed(startMs)));
        }

        // 6. 合并多批次 VLM 原始验章结论
        BatchSealRaw mergedRaw = mergeBatchSeals(batchSealRaws, opts);

        // 7. 执行「HSV 物理指标 × VLM 置信度」合规红线硬融合裁决
        SealVerifyResult fused = fuseDecision(
                mergedRaw, hsvMetrics, checkedPages, opts, vlmCallCount, elapsed(startMs));

        return new VisionInspectOutput(ocrPagesList, fused);
    }

    /**
     * HSV 物理指标 × VLM 识别结果合规红线融合裁决矩阵（核心安全门禁，公开给同包单元测试直测）。
     */
    SealVerifyResult fuseDecision(BatchSealRaw vlmRaw,
                                  List<HsvPageMetrics> hsvMetrics,
                                  List<Integer> checkedPages,
                                  SealInspectOptions opts,
                                  int vlmCallCount,
                                  long costMs) {
        Map<Integer, HsvPageMetrics> hsvByPage = new LinkedHashMap<>();
        for (HsvPageMetrics m : hsvMetrics) {
            hsvByPage.put(m.getPageNo(), m);
        }

        boolean allGrayscale = !hsvMetrics.isEmpty()
                && hsvMetrics.stream().allMatch(HsvPageMetrics::isGrayscale);
        boolean anyRedFeature = hsvMetrics.stream().anyMatch(HsvPageMetrics::isHasRedSealFeature);

        List<SealItem> seals = vlmRaw.seals() != null ? vlmRaw.seals() : List.of();
        boolean vlmClaimsRed = vlmRaw.isRedSeal()
                || seals.stream().anyMatch(s -> "RED".equalsIgnoreCase(s.getColor()));

        boolean claimedRedSealOnGrayscale = vlmClaimsRed && seals.stream()
                .filter(s -> "RED".equalsIgnoreCase(s.getColor()) || vlmRaw.isRedSeal())
                .map(s -> hsvByPage.get(s.getPageNo()))
                .filter(Objects::nonNull)
                .anyMatch(HsvPageMetrics::isGrayscale);

        Integer primarySealPage = resolvePrimarySealPage(seals, hsvMetrics, checkedPages);
        String displayPages = primarySealPage != null ? String.valueOf(primarySealPage) : formatPages(checkedPages);

        // 红线 1：黑白/灰度扫描件 → 无论 VLM 说有章还是无章，强制覆写 confidence=LOW + 黄灯预警
        if (allGrayscale || claimedRedSealOnGrayscale) {
            return SealVerifyResult.builder()
                    .status(SealStatus.WARNING)
                    .hasSeal(vlmRaw.hasSeal())
                    .isRedSeal(false)
                    .seals(seals)
                    .hasHandwrittenSign(vlmRaw.hasHandwrittenSign())
                    .signDate(vlmRaw.signDate())
                    .matchesExpectedTarget(false)
                    .missingTargets(vlmRaw.missingTargets())
                    .confidence(ConfidenceLevel.LOW)
                    .sealPageNo(primarySealPage)
                    .checkedPages(checkedPages)
                    .hsvMetrics(hsvMetrics)
                    .evidence(vlmRaw.evidence())
                    .warningMessage("⚠️ 黑白/灰度扫描件，无法核验红章真伪，请人工预览第 " + displayPages + " 页核对")
                    .degraded(true)
                    .degradedReason("GRAYSCALE_SCAN")
                    .vlmCallCount(vlmCallCount)
                    .costMs(costMs)
                    .build();
        }

        // 红线 2：全选页无红像素簇特征，而 VLM 幻觉宣称有红章 → 物理否决，强制降级 LOW + 黄灯预警
        boolean claimedRedPagesAllLackRed = vlmClaimsRed && !seals.isEmpty() && seals.stream()
                .filter(s -> "RED".equalsIgnoreCase(s.getColor()) || vlmRaw.isRedSeal())
                .map(s -> hsvByPage.get(s.getPageNo()))
                .filter(Objects::nonNull)
                .noneMatch(HsvPageMetrics::isHasRedSealFeature);

        if (vlmClaimsRed && (!anyRedFeature || claimedRedPagesAllLackRed)) {
            return SealVerifyResult.builder()
                    .status(SealStatus.WARNING)
                    .hasSeal(vlmRaw.hasSeal())
                    .isRedSeal(false)
                    .seals(seals)
                    .hasHandwrittenSign(vlmRaw.hasHandwrittenSign())
                    .signDate(vlmRaw.signDate())
                    .matchesExpectedTarget(false)
                    .missingTargets(vlmRaw.missingTargets())
                    .confidence(ConfidenceLevel.LOW)
                    .sealPageNo(primarySealPage)
                    .checkedPages(checkedPages)
                    .hsvMetrics(hsvMetrics)
                    .evidence(vlmRaw.evidence())
                    .warningMessage("⚠️ 未检测到红色印章像素特征，请人工预览第 " + displayPages + " 页复核")
                    .degraded(true)
                    .degradedReason("NO_RED_PIXEL_CONFLICT")
                    .vlmCallCount(vlmCallCount)
                    .costMs(costMs)
                    .build();
        }

        ConfidenceLevel confidence = vlmRaw.confidence() != null ? vlmRaw.confidence() : ConfidenceLevel.LOW;

        // 红线 3：彩色件但 VLM 置信度非 HIGH（模糊/遮挡/半截章）→ 存疑降级黄灯，绝不标绿也不误杀标红
        if (confidence != ConfidenceLevel.HIGH) {
            return SealVerifyResult.builder()
                    .status(SealStatus.WARNING)
                    .hasSeal(vlmRaw.hasSeal())
                    .isRedSeal(vlmRaw.isRedSeal() && anyRedFeature)
                    .seals(seals)
                    .hasHandwrittenSign(vlmRaw.hasHandwrittenSign())
                    .signDate(vlmRaw.signDate())
                    .matchesExpectedTarget(vlmRaw.matchesExpectedTarget())
                    .missingTargets(vlmRaw.missingTargets())
                    .confidence(confidence)
                    .sealPageNo(primarySealPage)
                    .checkedPages(checkedPages)
                    .hsvMetrics(hsvMetrics)
                    .evidence(vlmRaw.evidence())
                    .warningMessage("⚠️ 印章核验置信度不足（" + confidence + "），可能存在模糊或遮挡，请人工预览第 " + displayPages + " 页复核")
                    .degraded(true)
                    .degradedReason("LOW_CONFIDENCE")
                    .vlmCallCount(vlmCallCount)
                    .costMs(costMs)
                    .build();
        }

        // 规则 4：彩色件 + HIGH 置信度 + 明确不满足预期印章目标（缺章 / 多主体缺一方章）→ MISSING（红灯）
        if (!vlmRaw.matchesExpectedTarget()) {
            String missingMsg = buildMissingMessage(vlmRaw.missingTargets(), checkedPages);
            return SealVerifyResult.builder()
                    .status(SealStatus.MISSING)
                    .hasSeal(vlmRaw.hasSeal())
                    .isRedSeal(vlmRaw.isRedSeal() && anyRedFeature)
                    .seals(seals)
                    .hasHandwrittenSign(vlmRaw.hasHandwrittenSign())
                    .signDate(vlmRaw.signDate())
                    .matchesExpectedTarget(false)
                    .missingTargets(vlmRaw.missingTargets())
                    .confidence(ConfidenceLevel.HIGH)
                    .sealPageNo(primarySealPage)
                    .checkedPages(checkedPages)
                    .hsvMetrics(hsvMetrics)
                    .evidence(vlmRaw.evidence())
                    .warningMessage(missingMsg)
                    .degraded(false)
                    .vlmCallCount(vlmCallCount)
                    .costMs(costMs)
                    .build();
        }

        // 规则 5：要求红章但非红章或缺乏物理红章特征 → 保守降级黄灯（绝不自动标绿）
        if (opts.isRequireRedSeal() && (!vlmRaw.isRedSeal() || !anyRedFeature)) {
            return SealVerifyResult.builder()
                    .status(SealStatus.WARNING)
                    .hasSeal(vlmRaw.hasSeal())
                    .isRedSeal(false)
                    .seals(seals)
                    .hasHandwrittenSign(vlmRaw.hasHandwrittenSign())
                    .signDate(vlmRaw.signDate())
                    .matchesExpectedTarget(false)
                    .missingTargets(vlmRaw.missingTargets())
                    .confidence(ConfidenceLevel.LOW)
                    .sealPageNo(primarySealPage)
                    .checkedPages(checkedPages)
                    .hsvMetrics(hsvMetrics)
                    .evidence(vlmRaw.evidence())
                    .warningMessage("⚠️ 未确认有效红色公章特征，请人工预览第 " + displayPages + " 页复核")
                    .degraded(true)
                    .degradedReason("RED_SEAL_UNCONFIRMED")
                    .vlmCallCount(vlmCallCount)
                    .costMs(costMs)
                    .build();
        }

        // 规则 6：彩色件 + 红像素簇确认 + matchesExpectedTarget=true + HIGH 置信度 → 验章通过（PASSED）
        String unitSummary = seals.stream()
                .map(SealItem::getUnitName)
                .filter(u -> u != null && !u.isBlank())
                .distinct()
                .collect(Collectors.joining("、"));
        String passMsg = "AI 已核验第 " + displayPages + " 页清晰红章"
                + (unitSummary.isBlank() ? "" : "（" + unitSummary + "）");

        return SealVerifyResult.builder()
                .status(SealStatus.PASSED)
                .hasSeal(true)
                .isRedSeal(vlmRaw.isRedSeal() && anyRedFeature)
                .seals(seals)
                .hasHandwrittenSign(vlmRaw.hasHandwrittenSign())
                .signDate(vlmRaw.signDate())
                .matchesExpectedTarget(true)
                .missingTargets(List.of())
                .confidence(ConfidenceLevel.HIGH)
                .sealPageNo(primarySealPage)
                .checkedPages(checkedPages)
                .hsvMetrics(hsvMetrics)
                .evidence(vlmRaw.evidence())
                .warningMessage(passMsg)
                .degraded(false)
                .vlmCallCount(vlmCallCount)
                .costMs(costMs)
                .build();
    }

    BatchSealRaw mergeBatchSeals(List<BatchSealRaw> batches, SealInspectOptions opts) {
        if (batches.size() == 1) {
            return batches.get(0);
        }
        Map<String, SealItem> sealDedup = new LinkedHashMap<>();
        boolean hasSeal = false;
        boolean isRedSeal = false;
        boolean hasHandwrittenSign = false;
        String signDate = null;
        List<String> evidences = new ArrayList<>();

        for (BatchSealRaw b : batches) {
            hasSeal |= b.hasSeal();
            isRedSeal |= b.isRedSeal();
            hasHandwrittenSign |= b.hasHandwrittenSign();
            if ((signDate == null || signDate.isBlank()) && b.signDate() != null && !b.signDate().isBlank()) {
                signDate = b.signDate();
            }
            if (b.evidence() != null && !b.evidence().isBlank()) {
                evidences.add(b.evidence());
            }
            if (b.seals() != null) {
                for (SealItem item : b.seals()) {
                    String key = item.getPageNo() + "|" + (item.getUnitName() == null ? "" : item.getUnitName().trim());
                    sealDedup.putIfAbsent(key, item);
                }
            }
        }
        List<SealItem> mergedSeals = new ArrayList<>(sealDedup.values());

        // 多批次目标匹配汇总：单批次完整匹配，或显式期望目标跨批次全部覆盖
        boolean anyBatchFullMatch = batches.stream().anyMatch(BatchSealRaw::matchesExpectedTarget);
        boolean matchesExpected;
        List<String> finalMissing = new ArrayList<>();

        if (anyBatchFullMatch) {
            matchesExpected = true;
        } else if (opts.getExpectedTargets() != null && !opts.getExpectedTargets().isEmpty()
                && allTargetsCoveredBySeals(opts.getExpectedTargets(), mergedSeals)) {
            matchesExpected = true;
        } else {
            // 所有批次均未完整匹配且未能证明全部目标已覆盖：绝不因 missingTargets 为空而翻转为通过
            matchesExpected = false;
            LinkedHashSet<String> missingSet = new LinkedHashSet<>();
            if (opts.getExpectedTargets() != null) {
                for (String target : opts.getExpectedTargets()) {
                    if (target != null && !target.isBlank() && !isTargetCoveredBySeals(target, mergedSeals)) {
                        missingSet.add(target.trim());
                    }
                }
            }
            for (BatchSealRaw b : batches) {
                if (b.missingTargets() != null) {
                    for (String m : b.missingTargets()) {
                        if (m != null && !m.isBlank() && !isTargetCoveredBySeals(m, mergedSeals)) {
                            missingSet.add(m.trim());
                        }
                    }
                }
            }
            finalMissing.addAll(missingSet);
        }

        // 置信度汇总：
        // - 单批次独立匹配：取匹配批次自身的最高置信度（防另一批无章/无关印章拉高或拉低）
        // - 跨批次拼凑匹配：必须取所有贡献印章批次的最低置信度（绝不允许 HIGH + LOW → HIGH 放行）
        // - 未匹配：取全部批次最低置信度（保守防误杀）
        ConfidenceLevel mergedConfidence;
        if (anyBatchFullMatch) {
            mergedConfidence = batches.stream()
                    .filter(BatchSealRaw::matchesExpectedTarget)
                    .map(BatchSealRaw::confidence)
                    .filter(Objects::nonNull)
                    .min(Comparator.comparingInt(Enum::ordinal)) // HIGH(0) < MEDIUM(1) < LOW(2)
                    .orElse(ConfidenceLevel.LOW);
        } else if (matchesExpected) {
            mergedConfidence = batches.stream()
                    .filter(b -> b.seals() != null && !b.seals().isEmpty())
                    .map(BatchSealRaw::confidence)
                    .filter(Objects::nonNull)
                    .max(Comparator.comparingInt(Enum::ordinal)) // 跨批合并取最保守（LOW 优先）
                    .orElse(ConfidenceLevel.LOW);
        } else {
            mergedConfidence = batches.stream()
                    .map(BatchSealRaw::confidence)
                    .filter(Objects::nonNull)
                    .max(Comparator.comparingInt(Enum::ordinal))
                    .orElse(ConfidenceLevel.LOW);
        }

        return new BatchSealRaw(
                hasSeal,
                isRedSeal,
                mergedSeals,
                hasHandwrittenSign,
                signDate,
                matchesExpected,
                finalMissing,
                mergedConfidence,
                String.join("；", evidences)
        );
    }

    private boolean allTargetsCoveredBySeals(List<String> expectedTargets, List<SealItem> seals) {
        for (String target : expectedTargets) {
            if (!isTargetCoveredBySeals(target, seals)) {
                return false;
            }
        }
        return true;
    }

    private boolean isTargetCoveredBySeals(String target, List<SealItem> seals) {
        if (target == null || target.isBlank()) {
            return true;
        }
        String normTarget = target.trim();
        for (SealItem seal : seals) {
            if (seal.getUnitName() != null && !seal.getUnitName().isBlank()) {
                String unit = seal.getUnitName().trim();
                if (unit.contains(normTarget) || normTarget.contains(unit)) {
                    return true;
                }
            }
        }
        return false;
    }

    private BatchParseResult parseBatchResponse(String rawResponse, boolean comboOcrMode) {
        if (rawResponse == null || rawResponse.isBlank()) {
            return BatchParseResult.invalid("VLM 返回空响应");
        }
        String repaired = JsonRepairUtil.fixJson(rawResponse);
        try {
            JsonNode root = objectMapper.readTree(repaired);
            if (!root.isObject()) {
                return BatchParseResult.invalid("JSON 根节点非对象");
            }
            // JsonRepairUtil 兜底格式 {"content":"..."} 且不含业务字段，视为解析失败
            if (root.has("content") && !root.has("sealCheck") && !root.has("hasSeal") && !root.has("pageTexts")) {
                return BatchParseResult.invalid("JSON 修复退化为纯文本 content");
            }

            List<PageText> ocrPages = new ArrayList<>();
            if (comboOcrMode && root.has("pageTexts") && root.get("pageTexts").isArray()) {
                for (JsonNode ptNode : root.get("pageTexts")) {
                    int pageNo = ptNode.path("pageNo").asInt(0);
                    String keyText = ptNode.path("keyText").asText("").trim();
                    if (pageNo > 0) {
                        ocrPages.add(PageText.builder()
                                .pageNo(pageNo)
                                .text(keyText)
                                .scanPage(true)
                                .charCount(countEffectiveChars(keyText))
                                .fromVisionOcr(true)
                                .build());
                    }
                }
            }

            JsonNode sealNode = root.has("sealCheck") && root.get("sealCheck").isObject()
                    ? root.get("sealCheck")
                    : (root.has("hasSeal") ? root : null);

            if (sealNode == null) {
                return BatchParseResult.invalid("缺少 sealCheck 结构字段");
            }

            List<SealItem> seals = new ArrayList<>();
            if (sealNode.has("seals") && sealNode.get("seals").isArray()) {
                for (JsonNode sNode : sealNode.get("seals")) {
                    seals.add(SealItem.builder()
                            .unitName(sNode.path("unitName").asText(""))
                            .pageNo(sNode.path("pageNo").asInt(0))
                            .color(sNode.path("color").asText("UNKNOWN").toUpperCase())
                            .clarity(sNode.path("clarity").asText("LOW").toUpperCase())
                            .position(sNode.path("position").asText("UNKNOWN").toUpperCase())
                            .build());
                }
            }

            List<String> missingTargets = new ArrayList<>();
            if (sealNode.has("missingTargets") && sealNode.get("missingTargets").isArray()) {
                for (JsonNode mNode : sealNode.get("missingTargets")) {
                    String t = mNode.asText("").trim();
                    if (!t.isEmpty()) {
                        missingTargets.add(t);
                    }
                }
            }

            BatchSealRaw sealRaw = new BatchSealRaw(
                    sealNode.path("hasSeal").asBoolean(false),
                    sealNode.path("isRedSeal").asBoolean(false),
                    seals,
                    sealNode.path("hasHandwrittenSign").asBoolean(false),
                    sealNode.path("signDate").isNull() ? null : sealNode.path("signDate").asText(null),
                    sealNode.path("matchesExpectedTarget").asBoolean(false),
                    missingTargets,
                    ConfidenceLevel.parseSafe(sealNode.path("confidence").asText("LOW")),
                    sealNode.path("evidence").asText("")
            );

            return new BatchParseResult(true, ocrPages, sealRaw, null);
        } catch (Exception e) {
            return BatchParseResult.invalid("JSON 反序列化异常: " + e.getMessage());
        }
    }

    private String buildComboOcrAndSealPrompt(List<RenderedPage> batch, SealInspectOptions opts) {
        StringBuilder sb = new StringBuilder();
        sb.append("你是严谨的文档视觉核验助手。请对以下 ").append(batch.size())
                .append(" 张文档页面图片同时完成「关键文字提取」和「公章/签章视觉核验」，只输出严格合法的 JSON，不要输出任何额外说明或 Markdown 围栏。\n");
        sb.append("图片与原文档页码对应关系：");
        for (int i = 0; i < batch.size(); i++) {
            if (i > 0) sb.append("；");
            sb.append("第").append(i + 1).append("张图=原文第").append(batch.get(i).getPageNo()).append("页");
        }
        sb.append("。\n");
        appendTargetHint(sb, opts);
        sb.append("请严格按以下 JSON 结构输出：\n")
                .append("{\n")
                .append("  \"pageTexts\": [{\"pageNo\": 页码整数, \"keyText\": \"该页核心文字（保留发文机关、文号、金额、建设规模、有效期、落款日期等关键信息）\"}],\n")
                .append("  \"sealCheck\": {\n")
                .append("    \"hasSeal\": true/false,\n")
                .append("    \"isRedSeal\": true/false,\n")
                .append("    \"seals\": [{\"unitName\": \"印章单位名\", \"pageNo\": 页码整数, \"color\": \"RED/BLUE/BLACK/UNKNOWN\", \"clarity\": \"HIGH/MEDIUM/LOW\", \"position\": \"BOTTOM_RIGHT/BOTTOM_LEFT/CENTER/OTHER\"}],\n")
                .append("    \"hasHandwrittenSign\": true/false,\n")
                .append("    \"signDate\": \"YYYY-MM-DD或原文，无则为null\",\n")
                .append("    \"matchesExpectedTarget\": true/false,\n")
                .append("    \"missingTargets\": [\"缺失的目标印章主体\"],\n")
                .append("    \"confidence\": \"HIGH/MEDIUM/LOW\",\n")
                .append("    \"evidence\": \"简明核验依据（指明页码、印章颜色与清晰度）\"\n")
                .append("  }\n")
                .append("}\n")
                .append("严格要求：所有字符串值（evidence/unitName 等）内不得出现英文双引号，引用名称一律用中文引号「」；")
                .append("若图像模糊、遮挡、仅半截章或无法辨认印章文字，confidence 必须填 MEDIUM 或 LOW，绝不可虚构。");
        return sb.toString();
    }

    private String buildPureSealPrompt(List<RenderedPage> batch, SealInspectOptions opts) {
        StringBuilder sb = new StringBuilder();
        sb.append("你是严谨的文档公章视觉核验助手。请仅对以下 ").append(batch.size())
                .append(" 张文档页面图片执行「公章与落款签章核验」，只输出严格合法的 JSON，不要输出正文抄录或多余解释。\n");
        sb.append("图片与原文档页码对应关系：");
        for (int i = 0; i < batch.size(); i++) {
            if (i > 0) sb.append("；");
            sb.append("第").append(i + 1).append("张图=原文第").append(batch.get(i).getPageNo()).append("页");
        }
        sb.append("。\n");
        appendTargetHint(sb, opts);
        sb.append("请严格按以下 JSON 结构输出：\n")
                .append("{\n")
                .append("  \"sealCheck\": {\n")
                .append("    \"hasSeal\": true/false,\n")
                .append("    \"isRedSeal\": true/false,\n")
                .append("    \"seals\": [{\"unitName\": \"印章单位名\", \"pageNo\": 页码整数, \"color\": \"RED/BLUE/BLACK/UNKNOWN\", \"clarity\": \"HIGH/MEDIUM/LOW\", \"position\": \"BOTTOM_RIGHT/BOTTOM_LEFT/CENTER/OTHER\"}],\n")
                .append("    \"hasHandwrittenSign\": true/false,\n")
                .append("    \"signDate\": \"YYYY-MM-DD或原文，无则为null\",\n")
                .append("    \"matchesExpectedTarget\": true/false,\n")
                .append("    \"missingTargets\": [\"缺失的目标印章主体\"],\n")
                .append("    \"confidence\": \"HIGH/MEDIUM/LOW\",\n")
                .append("    \"evidence\": \"简明核验依据（指明页码、印章颜色与清晰度）\"\n")
                .append("  }\n")
                .append("}\n")
                .append("严格要求：所有字符串值（evidence/unitName 等）内不得出现英文双引号，引用名称一律用中文引号「」；")
                .append("若图像模糊、遮挡、仅半截章或无法辨认印章文字，confidence 必须填 MEDIUM 或 LOW，绝不可虚构。");
        return sb.toString();
    }

    private void appendTargetHint(StringBuilder sb, SealInspectOptions opts) {
        if (opts.getExpectedTargets() != null && !opts.getExpectedTargets().isEmpty()) {
            sb.append("期望核验的印章主体：").append(String.join("、", opts.getExpectedTargets())).append("。\n");
        }
        if (opts.getExpectedTargetDescription() != null && !opts.getExpectedTargetDescription().isBlank()) {
            sb.append("印章核验补充要求：").append(opts.getExpectedTargetDescription().trim()).append("。\n");
        }
        if (opts.isCheckHandwrittenSign()) {
            sb.append("请同时重点关注是否存在手写签字。\n");
        }
    }

    private Integer resolvePrimarySealPage(List<SealItem> seals,
                                           List<HsvPageMetrics> hsvMetrics,
                                           List<Integer> checkedPages) {
        for (SealItem seal : seals) {
            if ("RED".equalsIgnoreCase(seal.getColor()) && seal.getPageNo() > 0) {
                return seal.getPageNo();
            }
        }
        for (SealItem seal : seals) {
            if (seal.getPageNo() > 0) {
                return seal.getPageNo();
            }
        }
        for (HsvPageMetrics m : hsvMetrics) {
            if (m.isHasRedSealFeature()) {
                return m.getPageNo();
            }
        }
        return checkedPages.isEmpty() ? null : checkedPages.get(0);
    }

    private String buildMissingMessage(List<String> missingTargets, List<Integer> checkedPages) {
        String pagesStr = formatPages(checkedPages);
        if (missingTargets != null && !missingTargets.isEmpty()) {
            return "已核验第 " + pagesStr + " 页，缺失预期公章：" + String.join("、", missingTargets);
        }
        return "已核验第 " + pagesStr + " 页，未见符合要求的有效公章";
    }

    private SealVerifyResult degradedWarning(List<Integer> checkedPages,
                                             List<HsvPageMetrics> hsvMetrics,
                                             String degradedReason,
                                             String warningMessage,
                                             int vlmCallCount,
                                             long costMs) {
        return SealVerifyResult.builder()
                .status(SealStatus.WARNING)
                .hasSeal(false)
                .isRedSeal(false)
                .seals(List.of())
                .matchesExpectedTarget(false)
                .missingTargets(List.of())
                .confidence(ConfidenceLevel.LOW)
                .sealPageNo(checkedPages.isEmpty() ? null : checkedPages.get(0))
                .checkedPages(checkedPages)
                .hsvMetrics(hsvMetrics)
                .evidence(warningMessage)
                .warningMessage(warningMessage)
                .degraded(true)
                .degradedReason(degradedReason)
                .vlmCallCount(vlmCallCount)
                .costMs(costMs)
                .build();
    }

    private int countEffectiveChars(String text) {
        if (text == null || text.isEmpty()) {
            return 0;
        }
        int c = 0;
        for (int i = 0; i < text.length(); i++) {
            char ch = text.charAt(i);
            if (!Character.isWhitespace(ch) && !Character.isISOControl(ch)) {
                c++;
            }
        }
        return c;
    }

    private String formatPages(List<Integer> pages) {
        if (pages == null || pages.isEmpty()) {
            return "1";
        }
        return pages.stream().map(String::valueOf).collect(Collectors.joining("、"));
    }

    private String safeBrief(String msg) {
        if (msg == null || msg.isBlank()) {
            return "未知异常";
        }
        return msg.length() > 80 ? msg.substring(0, 80) + "..." : msg;
    }

    private long elapsed(long startMs) {
        return Math.max(0L, System.currentTimeMillis() - startMs);
    }

    /**
     * VLM 单批/合并后的原始验章数据（供融合矩阵输入）。
     */
    record BatchSealRaw(
            boolean hasSeal,
            boolean isRedSeal,
            List<SealItem> seals,
            boolean hasHandwrittenSign,
            String signDate,
            boolean matchesExpectedTarget,
            List<String> missingTargets,
            ConfidenceLevel confidence,
            String evidence
    ) {
    }

    private record BatchParseResult(boolean valid, List<PageText> ocrPages, BatchSealRaw sealRaw, String error) {
        static BatchParseResult invalid(String error) {
            return new BatchParseResult(false, List.of(), null, error);
        }
    }
}
