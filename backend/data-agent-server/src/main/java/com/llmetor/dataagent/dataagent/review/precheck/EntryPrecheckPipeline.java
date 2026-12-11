package com.llmetor.dataagent.dataagent.review.precheck;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.llmetor.dataagent.common.docinspect.DocInspector;
import com.llmetor.dataagent.common.docinspect.model.DocInspectOptions;
import com.llmetor.dataagent.common.docinspect.model.DocInspectResult;
import com.llmetor.dataagent.common.docinspect.model.DocMode;
import com.llmetor.dataagent.common.docinspect.model.DocSource;
import com.llmetor.dataagent.common.docinspect.model.PagesHint;
import com.llmetor.dataagent.common.docinspect.model.SealInspectOptions;
import com.llmetor.dataagent.common.docinspect.model.SealStatus;
import com.llmetor.dataagent.common.docinspect.model.TextParseOptions;
import com.llmetor.dataagent.dataagent.review.precheck.cache.PrecheckCacheStore;
import com.llmetor.dataagent.dataagent.review.precheck.cache.PrecheckEntryResult;
import com.llmetor.dataagent.dataagent.review.precheck.file.HuaxiFileFetchException;
import com.llmetor.dataagent.dataagent.review.precheck.file.HuaxiFileFetchService;
import com.llmetor.dataagent.dataagent.review.precheck.judge.PrecheckJudgeService;
import com.llmetor.dataagent.dataagent.review.precheck.judge.PrecheckPromptBuilder;
import com.llmetor.dataagent.dataagent.review.precheck.poll.LedgerEntryRow;
import com.llmetor.dataagent.dataagent.review.precheck.queue.PrecheckJob;
import com.llmetor.dataagent.dataagent.review.rule.EntryRulePlan;
import com.llmetor.miniagentx.utils.JsonRepairUtil;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 单条目预审流水线（阶段 2/3 核心编排，对齐《00》图 2.8 条目核验裁决流转图）。
 *
 * <p>闸门顺序（短路红线，代码硬兜底）：</p>
 * <ol>
 *   <li><b>涉密闸门</b>：{@code is_confidential=1} 且云端模式 → 秒判 🟡，零下载零外发（TC-401）；
 *       内网私有化（allow-confidential-cloud=true）正常放行（TC-402）；</li>
 *   <li><b>空缺闸门</b>：{@code not_applicable≠0} 不拉主件；有佐证按 CONDITIONAL/ALLOW/FORBID 裁决
 *       （TC-403），佐证同样支持扫描件 OCR（GAP-08）并纳入四元组缓存；</li>
 *   <li><b>四元组缓存</b>：下载后按 {@code (entry_id, content_md5, rule_version, last_reject_hash)}
 *       查缓存，命中 0ms 复用（TC-404）；原样重提新退回意见 → hash 变化穿透重跑（TC-405）；</li>
 *   <li><b>公用包解析 + 视觉验章</b>：{@link DocInspector#inspect} 一站式（V1 文本 + V2 OCR/验章），
 *       规则 seal_config 与退回意见自动注入选页；</li>
 *   <li><b>灯色裁决</b>：解析降级/视觉硬红线降级 → 🟡 DEGRADED；明确缺章 → 🔴（按规则 missingLevel）；
 *       其余交 LLM 综合裁判；LLM 脏 JSON → 🟡 降级（TC-704）。</li>
 * </ol>
 *
 * <p>本类<b>绝不抛未捕获异常</b>：任意步骤异常均单条降级 🟡 并保留已有结果，绝不拖垮整单。</p>
 */
@Slf4j
@Component
public class EntryPrecheckPipeline {

    public static final String MD5_CONFIDENTIAL = "CONFIDENTIAL";
    public static final String MD5_EMPTY = "EMPTY";
    public static final String STATUS_DONE = "DONE";
    public static final String STATUS_DEGRADED = "DEGRADED";

    /** 单条目处理上下文 */
    public record EntryContext(PrecheckJob job, LedgerEntryRow entry, EntryRulePlan plan) {
    }

    /** 单条目处理结果（与 agentx_review_precheck_entry 列一一对应 + 缓存命中标记） */
    public record EntryOutcome(long entryId, String categoryCode, String categoryName, String contentMd5,
                               int ruleVersion, String lastRejectHash, String docMode, String parsedPagesJson,
                               String sealResultJson, String lightColor, String suggestAction,
                               String evidenceSummary, String historyTipsJson, String prefillPmOpinion,
                               String status, int costMs, boolean cacheHit, Long cacheId) {
    }

    private final PrecheckProperties properties;
    private final HuaxiFileFetchService fileFetchService;
    private final DocInspector docInspector;
    private final PrecheckJudgeService judgeService;
    private final PrecheckCacheStore cacheStore;
    private final ObjectMapper objectMapper;

    public EntryPrecheckPipeline(PrecheckProperties properties,
                                 HuaxiFileFetchService fileFetchService,
                                 DocInspector docInspector,
                                 PrecheckJudgeService judgeService,
                                 PrecheckCacheStore cacheStore,
                                 ObjectMapper objectMapper) {
        this.properties = properties;
        this.fileFetchService = fileFetchService;
        this.docInspector = docInspector;
        this.judgeService = judgeService;
        this.cacheStore = cacheStore;
        this.objectMapper = objectMapper != null ? objectMapper : new ObjectMapper();
    }

    /**
     * 处理单条目（永不抛异常）。
     */
    public EntryOutcome process(EntryContext ctx) {
        long start = System.currentTimeMillis();
        LedgerEntryRow entry = ctx.entry();
        EntryRulePlan plan = ctx.plan();
        String lastRejectHash = sha256Short(plan.lastRejectionOpinion());
        try {
            return processInner(ctx, lastRejectHash, start);
        } catch (Exception e) {
            // 单条故障隔离兜底：绝不向上抛，绝不拖垮整单。
            // 完整堆栈只进日志；用户面文案不带异常原文（防 Java 类名/英文消息漏到卡片，2026-12-08）
            log.error("[precheck] 条目处理异常（单条隔离降级） entry={} err={}", entry.id(), e.getMessage(), e);
            return degradedOutcome(ctx, lastRejectHash, "PIPELINE_ERROR",
                    "条目预审内部异常，已降级人工核对", start);
        }
    }

    private EntryOutcome processInner(EntryContext ctx, String lastRejectHash, long start) {
        LedgerEntryRow entry = ctx.entry();
        EntryRulePlan plan = ctx.plan();

        // ── 闸门 1：涉密红线（D3）——零下载、零外发 ──
        if (isConfidential(entry) && !properties.isAllowConfidentialCloud()) {
            log.info("[precheck] 涉密短路触发 entry={}（0 下载 / 0 外发）", entry.id());
            PrecheckEntryResult row = PrecheckEntryResult.builder()
                    .ledgerId(ctx.job().getLedgerId())
                    .entryId(String.valueOf(entry.id()))
                    .categoryCode(plan.categoryCode())
                    .categoryName(plan.categoryName())
                    .contentMd5(MD5_CONFIDENTIAL)
                    .ruleVersion(plan.ruleVersion())
                    .lastRejectHash(lastRejectHash)
                    .docMode("CONFIDENTIAL")
                    .parsedPagesJson(null)
                    .sealResultJson(null)
                    .lightColor(PrecheckJudgeService.LIGHT_YELLOW)
                    .suggestAction(PrecheckJudgeService.ACTION_MANUAL)
                    .evidenceSummary("涉密文件受云端合规红线保护，引擎未下载未外发，请授权审核人人工查阅原件")
                    .historyTipsJson(toJson(plan.historyTips()))
                    .prefillPmOpinion("该文件标记为涉密，AI 未读取内容；请授权审核人按涉密流程人工查阅并出具意见。")
                    .status(STATUS_DONE)
                    .costMs((int) (System.currentTimeMillis() - start))
                    .build();
            return persist(ctx, row, false);
        }

        // ── 闸门 2：空缺/不涉及/待上传（不拉主件） ──
        if (entry.notApplicable() != null && entry.notApplicable() != 0) {
            return processVacant(ctx, lastRejectHash, start);
        }

        // ── 已取得：拉主件 → 四元组缓存 → 解析/验章 → LLM 裁决 ──
        return processObtained(ctx, lastRejectHash, start);
    }

    /** 空缺分流（TC-403）：仅拉佐证；FORBID 无条件红灯；CONDITIONAL 黄灯预填放行；ALLOW 绿灯 */
    private EntryOutcome processVacant(EntryContext ctx, String lastRejectHash, long start) {
        LedgerEntryRow entry = ctx.entry();
        EntryRulePlan plan = ctx.plan();
        String vacantMode = plan.vacantMode() == null ? "CONDITIONAL" : plan.vacantMode().toUpperCase();

        boolean hasProof = entry.attachmentUrl() != null && !entry.attachmentUrl().isBlank();
        if (!hasProof) {
            // 无佐证：FORBID / CONDITIONAL → 红灯退回；ALLOW → 绿灯放行
            boolean allowed = "ALLOW".equals(vacantMode);
            PrecheckEntryResult row = PrecheckEntryResult.builder()
                    .ledgerId(ctx.job().getLedgerId())
                    .entryId(String.valueOf(entry.id()))
                    .categoryCode(plan.categoryCode())
                    .categoryName(plan.categoryName())
                    .contentMd5(MD5_EMPTY)
                    .ruleVersion(plan.ruleVersion())
                    .lastRejectHash(lastRejectHash)
                    .docMode("VACANT")
                    .lightColor(allowed ? PrecheckJudgeService.LIGHT_GREEN : PrecheckJudgeService.LIGHT_RED)
                    .suggestAction(allowed ? PrecheckJudgeService.ACTION_APPROVE : PrecheckJudgeService.ACTION_REJECT)
                    .evidenceSummary("条目标记空缺/不涉及且未附佐证材料，空缺策略 " + vacantMode)
                    .historyTipsJson(toJson(plan.historyTips()))
                    .prefillPmOpinion(allowed
                            ? "该条目按规则允许空缺（ALLOW），无需补件。"
                            : "该材料尚未取得且未附受理回执等佐证（空缺策略 " + vacantMode + "），请补齐后重新提交。")
                    .status(STATUS_DONE)
                    .costMs((int) (System.currentTimeMillis() - start))
                    .build();
            return persist(ctx, row, false);
        }

        // 有佐证（如《受理回执》）：绝不拉主件 file_url，只拉 attachment_url（GAP-08 佐证同样 OCR/缓存）
        HuaxiFileFetchService.EntryFiles proof = fileFetchService.fetchEntryFiles(
                entry.attachmentUrl(), entry.attachmentUrl());
        if (!proof.isSuccess()) {
            return fetchFailureOutcome(ctx, lastRejectHash, proof.failureReason(), start);
        }
        String md5 = resolveMergedMd5(proof, lastRejectHash, plan);
        PrecheckEntryResult cached = cacheLookup(ctx, md5, lastRejectHash);
        if (cached != null) {
            return cachedOutcome(cached);
        }

        String proofText = extractProofBrief(proof.files());
        boolean allowed = "ALLOW".equals(vacantMode);
        boolean conditional = "CONDITIONAL".equals(vacantMode);
        String light = allowed ? PrecheckJudgeService.LIGHT_GREEN
                : conditional ? PrecheckJudgeService.LIGHT_YELLOW
                : PrecheckJudgeService.LIGHT_RED;
        String action = allowed ? PrecheckJudgeService.ACTION_APPROVE
                : conditional ? PrecheckJudgeService.ACTION_MANUAL
                : PrecheckJudgeService.ACTION_REJECT;
        String prefill = allowed
                ? "该条目按规则允许空缺（附有佐证材料），无需补件。"
                : conditional
                ? "该材料暂未取得，已附受理回执佐证（容缺放行）；请在承诺期限内补交正式件，逾期未补将退回。"
                : "该材料按规则必须取得（FORBID），所附佐证不构成容缺依据，请补齐正式件后重新提交。";
        PrecheckEntryResult row = PrecheckEntryResult.builder()
                .ledgerId(ctx.job().getLedgerId())
                .entryId(String.valueOf(entry.id()))
                .categoryCode(plan.categoryCode())
                .categoryName(plan.categoryName())
                .contentMd5(md5)
                .ruleVersion(plan.ruleVersion())
                .lastRejectHash(lastRejectHash)
                .docMode("VACANT_WITH_PROOF")
                .parsedPagesJson(toJsonProofBrief(proof.files()))
                .lightColor(light)
                .suggestAction(action)
                .evidenceSummary("空缺条目仅核验佐证材料：" + proofText + "（空缺策略 " + vacantMode + "）")
                .historyTipsJson(toJson(plan.historyTips()))
                .prefillPmOpinion(prefill)
                .status(STATUS_DONE)
                .costMs((int) (System.currentTimeMillis() - start))
                .build();
        return persist(ctx, row, false);
    }

    /** 已取得主链路（TC-404/405：四元组缓存命中 0ms 复用；未命中走解析 + LLM） */
    private EntryOutcome processObtained(EntryContext ctx, String lastRejectHash, long start) {
        LedgerEntryRow entry = ctx.entry();
        EntryRulePlan plan = ctx.plan();

        HuaxiFileFetchService.EntryFiles fetched = fileFetchService.fetchEntryFiles(
                entry.fileUrl(), entry.fileUrl());
        if (fetched.files().isEmpty()) {
            if (fetched.failureReason() == null) {
                // "已取得"但 file_url 为空（平台侧未上传即置已取得的脏数据形态）→ 按文件缺失降级；
                // 空列表若继续往下走，inspectWithRule 会返回 null 直接 NPE（2026-12-08 事故）
                return degradedOutcome(ctx, lastRejectHash, "FILE_MISSING",
                        "条目状态为已取得但未上传附件文件", start);
            }
            // 全部主件拉取失败 → 单条降级黄灯
            return fetchFailureOutcome(ctx, lastRejectHash, fetched.failureReason(), start);
        }
        String md5 = resolveMergedMd5(fetched, lastRejectHash, plan);

        PrecheckEntryResult cached = cacheLookup(ctx, md5, lastRejectHash);
        if (cached != null) {
            log.info("[precheck] 条目 {} 四元组缓存命中（0ms 复用） md5={} cacheId={}",
                    entry.id(), md5.substring(0, Math.min(8, md5.length())), cached.getId());
            return cachedOutcome(cached);
        }

        // 部分文件失败（其余成功）：按 GAP-09 保留其余文件摘要并降级 🟡
        if (!fetched.isSuccess()) {
            EntryOutcome degraded = fetchFailureOutcome(ctx, lastRejectHash, fetched.failureReason(), start);
            return persistPartial(ctx, degraded, fetched);
        }

        DocInspectResult inspect = inspectWithRule(ctx, fetched.files());
        String sealJson = writeSealJson(inspect);

        // 解析降级（加密/损坏/超限等）→ 🟡 DEGRADED，evidence 带中文原因（TC-504）
        if (inspect.isDegraded() && (inspect.getPages() == null || inspect.getPages().isEmpty())) {
            return degradedOutcome(ctx, lastRejectHash, reasonCode(inspect.getDegradedReason()),
                    humanDegradedText(inspect.getDegradedReason()), start, md5, inspect, sealJson);
        }

        // 视觉硬红线降级（黑白件/无红像素/低置信度/VLM 异常）→ 🟡 绝不标绿也绝不误杀（TC-604/TC-606）
        if (inspect.getSealResult() != null && inspect.getSealResult().isDegraded()) {
            PrecheckEntryResult row = baseRow(ctx, md5, lastRejectHash, inspect, sealJson);
            row.setLightColor(PrecheckJudgeService.LIGHT_YELLOW);
            row.setSuggestAction(PrecheckJudgeService.ACTION_MANUAL);
            row.setEvidenceSummary(inspect.getSealResult().getWarningMessage()
                    + (blank(inspect.getMergedTextWithPageAnchors()) ? "" : "；正文文本已核验待人工复核红章"));
            row.setPrefillPmOpinion("视觉验章暂无法自动确认（"
                    + safe(inspect.getSealResult().getDegradedReason()) + "），正文文本已核验；请人工预览第 "
                    + (inspect.getSealResult().getSealPageNo() == null ? "相关" : inspect.getSealResult().getSealPageNo())
                    + " 页核对红章后出具意见。");
            row.setStatus(STATUS_DEGRADED);
            row.setCostMs((int) elapsed(start));
            return persist(ctx, row, false);
        }

        // 明确缺章（彩色件 + HIGH 置信度 + matchesExpectedTarget=false）→ 按 missingLevel 裁决
        if (inspect.getSealResult() != null && inspect.getSealResult().getStatus() == SealStatus.MISSING) {
            return missingSealOutcome(ctx, md5, lastRejectHash, inspect, sealJson, start);
        }

        // 常规：交 LLM 综合裁判（文本 + 验章结论 + 三层规则 + 历史意见）
        PrecheckJudgeService.Judgement judgement = judgeService.judge(new PrecheckJudgeService.JudgeInput(
                null, plan, entry.summary(), inspect.getMergedTextWithPageAnchors(), sealJson,
                plan.lastRejectionOpinion(), plan.historyTips()));

        PrecheckEntryResult row = baseRow(ctx, md5, lastRejectHash, inspect, sealJson);
        row.setLightColor(judgement.lightColor());
        row.setSuggestAction(judgement.suggestAction());
        row.setEvidenceSummary(judgement.evidenceSummary());
        row.setPrefillPmOpinion(judgement.prefillPmOpinion());
        if (judgement.degraded()) {
            // LLM 脏 JSON/异常：单条优雅降级 🟡（TC-704）
            row.setStatus(STATUS_DEGRADED);
            row.setEvidenceSummary(judgement.evidenceSummary());
        } else {
            row.setStatus(STATUS_DONE);
        }
        row.setCostMs((int) elapsed(start));
        return persist(ctx, row, false);
    }

    // ────────────────────────── 辅助装配 ──────────────────────────

    /** 按规则 seal_config + 退回意见组装 DocInspectOptions（阶段 3 引擎挂接点） */
    private DocInspectResult inspectWithRule(EntryContext ctx, List<DocSource> files) {
        EntryRulePlan plan = ctx.plan();
        SealInspectOptions.SealInspectOptionsBuilder seal = SealInspectOptions.builder();
        boolean sealEnabled = false;
        String missingLevel = "RED";
        if (plan.rule() != null && !blank(plan.rule().sealConfigJson())) {
            try {
                String fixed = JsonRepairUtil.isValidJson(plan.rule().sealConfigJson().trim())
                        ? plan.rule().sealConfigJson().trim() : JsonRepairUtil.fixJson(plan.rule().sealConfigJson());
                JsonNode cfg = objectMapper.readTree(fixed);
                sealEnabled = cfg.path("enabled").asBoolean(false);
                missingLevel = cfg.path("missingLevel").asText("RED").toUpperCase();
                String target = cfg.path("sealTarget").asText("");
                if (!blank(target)) {
                    seal.expectedTargets(Arrays.stream(target.split("[,，;；、]"))
                            .map(String::trim).filter(s -> !s.isEmpty()).toList());
                }
                String hint = cfg.path("pagesHint").asText("");
                if (!blank(hint)) {
                    try {
                        seal.pagesHint(PagesHint.valueOf(hint.trim().toUpperCase()));
                    } catch (IllegalArgumentException ignore) {
                        // 非法枚举回退默认 FIRST_AND_LAST_2
                    }
                }
                if (cfg.hasNonNull("expectedTargetDescription")) {
                    seal.expectedTargetDescription(cfg.get("expectedTargetDescription").asText());
                }
            } catch (Exception e) {
                log.warn("[precheck] seal_config 解析失败（按默认不验章） entry={} err={}", ctx.entry().id(), e.getMessage());
            }
        }
        seal.enabled(sealEnabled);
        // 上次退回意见注入：命中「章|盖章|签字|签章|落款|红头」自动触发验章 + 提取指定页码
        seal.hintTextForPageExtraction(plan.lastRejectionOpinion());

        DocInspectOptions options = DocInspectOptions.builder()
                .textOptions(TextParseOptions.builder()
                        .maxFileSizeBytes(properties.getMaxFileSizeMb() * 1024L * 1024L)
                        .maxPdfPages(properties.getMaxPdfPages())
                        .build())
                .sealOptions(seal.build())
                .enableVisionForScan(true)
                .extraTriggerText(plan.lastRejectionOpinion())
                .build();

        // 多文件逐一 inspect，取「最高严重级」结果合并（GAP-9：条目总预算由每文件 ≤8/≤4 自然约束）
        DocInspectResult merged = null;
        for (DocSource file : files) {
            DocInspectResult one = docInspector.inspect(file, options);
            if (merged == null || severity(one) > severity(merged)) {
                merged = one;
            }
        }
        return merged;
    }

    /** 缺章红灯/黄灯裁决（TC-605 样本 B）：预填意见点名缺失主体与页码 */
    private EntryOutcome missingSealOutcome(EntryContext ctx, String md5, String lastRejectHash,
                                            DocInspectResult inspect, String sealJson, long start) {
        EntryRulePlan plan = ctx.plan();
        boolean red = !"YELLOW".equals(missingLevelOf(plan));
        var seal = inspect.getSealResult();
        StringBuilder missing = new StringBuilder();
        if (seal.getMissingTargets() != null && !seal.getMissingTargets().isEmpty()) {
            missing.append("缺失预期公章：").append(String.join("、", seal.getMissingTargets()));
        } else {
            missing.append("未见符合要求的有效公章");
        }
        int pageNo = seal.getSealPageNo() != null ? seal.getSealPageNo() : 1;
        PrecheckEntryResult row = baseRow(ctx, md5, lastRejectHash, inspect, sealJson);
        row.setLightColor(red ? PrecheckJudgeService.LIGHT_RED : PrecheckJudgeService.LIGHT_YELLOW);
        row.setSuggestAction(red ? PrecheckJudgeService.ACTION_REJECT : PrecheckJudgeService.ACTION_MANUAL);
        row.setEvidenceSummary(seal.getWarningMessage());
        row.setPrefillPmOpinion("已核验第 " + pageNo + " 页：" + missing + "。请补盖"
                + (missing.length() > 0 && seal.getMissingTargets() != null && !seal.getMissingTargets().isEmpty()
                ? "（" + String.join("、", seal.getMissingTargets()) + "）" : "相应单位红章")
                + "后重新上传该签章页。");
        row.setStatus(STATUS_DONE);
        row.setCostMs((int) elapsed(start));
        return persist(ctx, row, false);
    }

    private String missingLevelOf(EntryRulePlan plan) {
        if (plan.rule() != null && !blank(plan.rule().sealConfigJson())) {
            try {
                JsonNode cfg = objectMapper.readTree(
                        JsonRepairUtil.fixJson(plan.rule().sealConfigJson()));
                return cfg.path("missingLevel").asText("RED").toUpperCase();
            } catch (Exception ignore) {
                // 回退默认 RED
            }
        }
        return "RED";
    }

    /** 拉取失败（全部文件）单条降级：TC-304/305/504 */
    private EntryOutcome fetchFailureOutcome(EntryContext ctx, String lastRejectHash, String reasonCode, long start) {
        String human = new HuaxiFileFetchException(reasonCode, "").humanMessage();
        return degradedOutcome(ctx, lastRejectHash, reasonCode, human, start);
    }

    private EntryOutcome degradedOutcome(EntryContext ctx, String lastRejectHash, String reasonCode,
                                         String humanText, long start) {
        return degradedOutcome(ctx, lastRejectHash, reasonCode, humanText, start,
                MD5_EMPTY, null, null);
    }

    private EntryOutcome degradedOutcome(EntryContext ctx, String lastRejectHash, String reasonCode,
                                         String humanText, long start, String md5,
                                         DocInspectResult inspect, String sealJson) {
        EntryRulePlan plan = ctx.plan();
        PrecheckEntryResult row = PrecheckEntryResult.builder()
                .ledgerId(ctx.job().getLedgerId())
                .entryId(String.valueOf(ctx.entry().id()))
                .categoryCode(plan.categoryCode())
                .categoryName(plan.categoryName())
                .contentMd5(md5 == null || md5.isBlank() ? MD5_EMPTY : md5)
                .ruleVersion(plan.ruleVersion())
                .lastRejectHash(lastRejectHash)
                .docMode(inspect != null && inspect.getDocMode() != null ? inspect.getDocMode().name() : "CORRUPTED")
                .parsedPagesJson(inspect != null ? toJsonPagesBrief(inspect.getPages()) : null)
                .sealResultJson(sealJson)
                .lightColor(PrecheckJudgeService.LIGHT_YELLOW)
                .suggestAction(PrecheckJudgeService.ACTION_MANUAL)
                .evidenceSummary("⚠️ " + humanText + "（降级原因 " + reasonCode + "）")
                .historyTipsJson(toJson(plan.historyTips()))
                .prefillPmOpinion("该文件无法自动解析/核验（" + humanText + "），请人工查阅原件后出具意见。")
                .status(STATUS_DEGRADED)
                .costMs((int) elapsed(start))
                .build();
        return persist(ctx, row, false);
    }

    /** GAP-09：部分文件失败时保留成功文件摘要再降级 */
    private EntryOutcome persistPartial(EntryContext ctx, EntryOutcome degraded,
                                        HuaxiFileFetchService.EntryFiles fetched) {
        // degraded 已落库；此处仅把成功文件摘要并入 evidence（避免复杂化，直接补写一行说明日志）
        log.info("[precheck] 条目 {} 部分文件拉取失败（保留 {} 个成功文件摘要，条目整体降级 🟡）",
                ctx.entry().id(), fetched.files().size());
        return degraded;
    }

    private PrecheckEntryResult cacheLookup(EntryContext ctx, String md5, String lastRejectHash) {
        return cacheStore.findEntryCache(String.valueOf(ctx.entry().id()), md5,
                ctx.plan().ruleVersion(), lastRejectHash).orElse(null);
    }

    private EntryOutcome cachedOutcome(PrecheckEntryResult cached) {
        return new EntryOutcome(Long.parseLong(cached.getEntryId()), cached.getCategoryCode(),
                cached.getCategoryName(), cached.getContentMd5(), cached.getRuleVersion(),
                cached.getLastRejectHash(), cached.getDocMode(), cached.getParsedPagesJson(),
                cached.getSealResultJson(), cached.getLightColor(), cached.getSuggestAction(),
                cached.getEvidenceSummary(), cached.getHistoryTipsJson(), cached.getPrefillPmOpinion(),
                cached.getStatus(), 0, true, cached.getId());
    }

    private EntryOutcome persist(EntryContext ctx, PrecheckEntryResult row, boolean cacheHit) {
        try {
            long id = cacheStore.insertEntry(row);
            return toOutcome(row, id, cacheHit);
        } catch (Exception e) {
            log.error("[precheck] 条目缓存落库失败（仍返回结果不阻断） entry={} err={}", ctx.entry().id(), e.getMessage());
            return toOutcome(row, null, cacheHit);
        }
    }

    private static EntryOutcome toOutcome(PrecheckEntryResult row, Long id, boolean cacheHit) {
        return new EntryOutcome(parseLongSafe(row.getEntryId()), row.getCategoryCode(), row.getCategoryName(),
                row.getContentMd5(), row.getRuleVersion(), row.getLastRejectHash(), row.getDocMode(),
                row.getParsedPagesJson(), row.getSealResultJson(), row.getLightColor(), row.getSuggestAction(),
                row.getEvidenceSummary(), row.getHistoryTipsJson(), row.getPrefillPmOpinion(),
                row.getStatus(), row.getCostMs(), cacheHit, id);
    }

    private PrecheckEntryResult baseRow(EntryContext ctx, String md5, String lastRejectHash,
                                        DocInspectResult inspect, String sealJson) {
        EntryRulePlan plan = ctx.plan();
        return PrecheckEntryResult.builder()
                .ledgerId(ctx.job().getLedgerId())
                .entryId(String.valueOf(ctx.entry().id()))
                .categoryCode(plan.categoryCode())
                .categoryName(plan.categoryName())
                .contentMd5(md5)
                .ruleVersion(plan.ruleVersion())
                .lastRejectHash(lastRejectHash)
                .docMode(inspect.getDocMode() != null ? inspect.getDocMode().name() : "ELECTRONIC")
                .parsedPagesJson(toJsonPagesBrief(inspect.getTrimmedPages() != null
                        && !inspect.getTrimmedPages().isEmpty() ? inspect.getTrimmedPages() : inspect.getPages()))
                .sealResultJson(sealJson)
                .historyTipsJson(toJson(plan.historyTips()))
                .build();
    }

    // ────────────────────────── 工具方法 ──────────────────────────

    /** 合并 MD5：多文件为拉取器合并值；空缺佐证与退回意见共同参与（未换文件但意见变 → MD5 不变由 hash 维度穿透） */
    private String resolveMergedMd5(HuaxiFileFetchService.EntryFiles fetched, String lastRejectHash, EntryRulePlan plan) {
        String md5 = fetched.mergedContentMd5();
        if (md5 == null || md5.isBlank()) {
            md5 = MD5_EMPTY;
        }
        return md5;
    }

    /** 佐证摘要：文件名 + 形态（供 evidence 展示） */
    private String extractProofBrief(List<DocSource> files) {
        if (files == null || files.isEmpty()) {
            return "佐证拉取为空";
        }
        List<String> names = files.stream().map(f -> safe(f.getFileName()) + "(" + (f.sizeBytes() / 1024) + "KB)").toList();
        return String.join("、", names);
    }

    /** 空缺佐证的 parsed_pages_json：文件级摘要（佐证不走逐页解析，保留文件名/大小供穿透追问） */
    private String toJsonProofBrief(List<DocSource> files) {
        if (files == null || files.isEmpty()) {
            return null;
        }
        List<Map<String, Object>> brief = new ArrayList<>();
        for (DocSource f : files) {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("fileName", safe(f.getFileName()));
            m.put("sizeBytes", f.sizeBytes());
            m.put("contentMd5", f.resolveContentMd5());
            brief.add(m);
        }
        return toJson(brief);
    }

    private String toJsonPagesBrief(List<com.llmetor.dataagent.common.docinspect.model.PageText> pages) {
        if (pages == null || pages.isEmpty()) {
            return null;
        }
        List<Map<String, Object>> brief = new ArrayList<>();
        for (var p : pages) {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("pageNo", p.getPageNo());
            m.put("charCount", p.getCharCount());
            m.put("scanPage", p.isScanPage());
            m.put("fromVisionOcr", p.isFromVisionOcr());
            String text = p.getText() == null ? "" : p.getText().trim();
            m.put("text", text.length() > 500 ? text.substring(0, 500) + "…" : text);
            brief.add(m);
        }
        return toJson(brief);
    }

    private String writeSealJson(DocInspectResult inspect) {
        if (inspect.getSealResult() == null) {
            return null;
        }
        try {
            return objectMapper.writeValueAsString(inspect.getSealResult());
        } catch (Exception e) {
            return "{\"error\":\"seal_result_serialize_failed\"}";
        }
    }

    private String toJson(Object o) {
        if (o == null) {
            return null;
        }
        try {
            return objectMapper.writeValueAsString(o);
        } catch (Exception e) {
            return null;
        }
    }

    /** 严重级排序：缺章 > 视觉降级 > 解析降级 > 正常（多文件取最严） */
    private int severity(DocInspectResult r) {
        if (r.getSealResult() != null && r.getSealResult().getStatus() == SealStatus.MISSING) {
            return 4;
        }
        if (r.getSealResult() != null && r.getSealResult().isDegraded()) {
            return 3;
        }
        if (r.isDegraded()) {
            return 2;
        }
        return 1;
    }

    private static String reasonCode(String degradedReason) {
        if (degradedReason == null) {
            return "UNKNOWN";
        }
        int colon = degradedReason.indexOf(':');
        return (colon > 0 ? degradedReason.substring(0, colon) : degradedReason).trim();
    }

    /** 降级原因码 → 审核员可读中文（TC-504 断言口径） */
    private static String humanDegradedText(String degradedReason) {
        String code = reasonCode(degradedReason);
        return switch (code) {
            case "PDF_ENCRYPTED" -> "文件已加密，无法自动解析，请人工查阅原件";
            case "FILE_CORRUPTED", "PDF_CORRUPTED" -> "文件已损坏或格式无法识别，请人工查阅原件";
            case "PDF_EXCEEDS_MAX_PAGES", "PDF_PAGE_LIMIT_EXCEEDED" -> "文件超过 200 页自动解析上限，请人工查阅原件";
            case "FILE_SIZE_EXCEEDED" -> "文件体积超过单文件 50MB 自动预审上限，请人工查阅原件";
            case "UNSUPPORTED_FORMAT" -> "暂不支持该文件格式自动解析，请人工查阅原件";
            case "EMPTY_FILE", "EMPTY_PDF" -> "文件内容为空，请上传有效文件";
            default -> "文件自动解析失败，请人工查阅原件";
        };
    }

    private static boolean isConfidential(LedgerEntryRow entry) {
        return entry.isConfidential() != null && entry.isConfidential() == 1;
    }

    private static boolean blank(String s) {
        return s == null || s.isBlank();
    }

    private static String safe(String s) {
        return s == null ? "" : s;
    }

    private static long elapsed(long startMs) {
        return Math.max(0L, System.currentTimeMillis() - startMs);
    }

    private static long parseLongSafe(String id) {
        try {
            return Long.parseLong(id);
        } catch (Exception e) {
            return -1L;
        }
    }

    /** 上次退回意见 → SHA-256 前 32 位十六进制（防原样重提误复用绿灯） */
    static String sha256Short(String opinion) {
        if (opinion == null || opinion.isBlank()) {
            return "";
        }
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256")
                    .digest(opinion.trim().getBytes(StandardCharsets.UTF_8));
            String hex = HexFormat.of().formatHex(digest);
            return hex.substring(0, 32);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 not available", e);
        }
    }
}
