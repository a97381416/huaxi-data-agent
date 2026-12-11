package com.llmetor.dataagent.dataagent.action.review;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.llmetor.dataagent.dataagent.action.RestActionClient;
import com.llmetor.dataagent.dataagent.review.precheck.cache.PrecheckCacheStore;
import com.llmetor.dataagent.dataagent.review.precheck.cache.PrecheckEntryResult;
import com.llmetor.dataagent.dataagent.review.precheck.cache.PrecheckSummaryRecord;
import com.llmetor.dataagent.dataagent.review.rule.PrecheckHistoryReader;
import lombok.extern.slf4j.Slf4j;
import org.springframework.ai.tool.annotation.Tool;
import org.springframework.ai.tool.annotation.ToolParam;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * 预审穿透追问工具（{@code queryPrecheckEvidence}，块 4）：只读回答“某条附件原文写了什么”“历史同类怎么批”。
 *
 * <p>数据来源：{@code agentx_review_precheck_entry.parsed_pages_json}（带页码正文切片，空缺佐证为文件级摘要）
 * + {@link PrecheckHistoryReader}（上次驳回意见 / 同类文件历史驳回提示）。回答必须带页码引用，
 * 无切片时降级用 {@code evidence_summary}。</p>
 *
 * <p>铁律：<b>不发任何事件/UI_BLOCK、不写库（含审计）、不重置前端体检卡草稿</b>——纯只读检索。</p>
 */
@Slf4j
@Component
public class QueryPrecheckEvidenceTool {

    public static final String TOOL_NAME = "queryPrecheckEvidence";

    /** 单次回答最多展开的条目数 / 每条最多页码切片数 / 历史提示条数（与 RuleCodeMatcher.HISTORY_TIP_LIMIT=3 同口径） */
    private static final int MAX_TARGETS = 2;
    private static final int MAX_PAGE_LINES = 2;
    private static final int MAX_TIPS = 3;
    /** 原文摘录 / 核验依据 / 历史意见的单段长度上限 */
    private static final int SNIPPET_MAX = 80;
    private static final int EVIDENCE_MAX = 80;
    private static final int HISTORY_MAX = 60;

    private static final String TYPE_EVIDENCE = "evidence";
    private static final String TYPE_HISTORY = "history";

    private final RestActionClient restActionClient;
    private final ReviewSupport support;
    private final PrecheckCacheStore precheckCacheStore;
    private final PrecheckHistoryReader historyReader;
    private final ObjectMapper objectMapper = new ObjectMapper();

    public QueryPrecheckEvidenceTool(RestActionClient restActionClient,
                                     ReviewSupport support,
                                     PrecheckCacheStore precheckCacheStore,
                                     PrecheckHistoryReader historyReader) {
        this.restActionClient = restActionClient;
        this.support = support;
        this.precheckCacheStore = precheckCacheStore;
        this.historyReader = historyReader;
    }

    /** 定位到的追问目标（rowNo=0 表示未对上待审行、仅按类别命中条目缓存） */
    private record Target(int rowNo, String category, PrecheckEntryResult entry) {
    }

    @Tool(name = TOOL_NAME,
            description = "审核中途用户原地追问某条附件的原文内容（如「第 1 项可研批复总投资是多少」）或历史同类审批口径时调用。" +
                    "只读检索预审条目缓存（parsed_pages_json 原文切片）与历史驳回记录，回答带页码引用与来源；" +
                    "不发新卡片、不改动、也不清空当前体检单草稿。rowNo 为详情卡行号，category 为类别名称关键词，二者可只传其一；" +
                    "queryType 取 evidence（只看原文）/ history（只看历史口径）/ both（默认）。")
    public String queryPrecheckEvidence(
            @ToolParam(description = "审核任务ID（字符串原样传入）", required = true)
            String taskId,
            @ToolParam(description = "可选：待审行号（详情卡行号，从 1 开始）", required = false)
            Integer rowNo,
            @ToolParam(description = "可选：类别名称关键词（如「用地批准书」）", required = false)
            String category,
            @ToolParam(description = "可选：查询类型 evidence（原文）/ history（历史口径）/ both（默认）", required = false)
            String queryType,
            @ToolParam(description = "用户身份标识，由框架自动注入真实值", required = false) String userId,
            @ToolParam(description = "访问令牌，由框架自动注入真实值", required = false) String token,
            @ToolParam(description = "租户标识，由框架自动注入真实值", required = false) String tenantId,
            @ToolParam(description = "会话标识，由框架自动注入真实值", required = false) String conversationId) {

        Long uid = ReviewSupport.parseUserId(userId);
        if (uid == null) {
            return "❌ 未获取到当前用户身份，请让用户重新登录后再试。";
        }
        if (taskId == null || taskId.isBlank()) {
            return "❌ 缺少 taskId，无法定位预审条目。请先让用户打开任务详情卡。";
        }
        Long tenant = ReviewSupport.parseLong(tenantId);
        String id = taskId.trim();
        String type = normalizeQueryType(queryType);
        boolean wantEvidence = !TYPE_HISTORY.equals(type);
        boolean wantHistory = !TYPE_EVIDENCE.equals(type);

        try {
            ReviewSupport.ReviewTaskRef task = support.findMyReviewTask(id, uid, token, tenant);
            if (task == null) {
                return "❌ 未在您的待办/已办中找到该任务（任务 ID 无效、已办结或不属于您）。请先用 listReviewTasks 确认任务 ID。";
            }
            support.requireApprovalTodoTask(task);
            if (!task.docLedger()) {
                return "❌ 该任务不是资料台账类任务，没有预审条目可检索。";
            }
            PrecheckSummaryRecord summary = precheckCacheStore.findSummary(task.taskId()).orElse(null);
            if (summary == null) {
                return "❌ 该任务尚未完成 AI 预审，暂无可穿透检索的条目缓存。请先打开详情卡查看预审进度。";
            }

            String ledgerId = firstNonBlank(task.ledgerId(), summary.getLedgerId());
            List<JsonNode> pendingRows = loadPendingRows(ledgerId, token, tenant);
            List<PrecheckEntryResult> entries = loadEntries(summary);
            Map<String, PrecheckEntryResult> entryById = indexEntries(entries);

            // ── 定位目标条目 ──
            List<Target> targets = new ArrayList<>();
            String categoryKeyword = trimToNull(category);
            if (rowNo != null) {
                if (rowNo < 1) {
                    return "❌ 行号从 1 开始，" + rowNo + " 不合法。";
                }
                if (rowNo > pendingRows.size()) {
                    return "❌ 第 " + rowNo + " 项超出本节点待审行范围（本节点共 "
                            + pendingRows.size() + " 项，行号从 1 开始）。可先让用户确认详情卡行号。";
                }
                JsonNode row = pendingRows.get(rowNo - 1);
                String entryId = entryKey(row);
                PrecheckEntryResult entry = entryById.get(entryId);
                String cat = firstNonBlank(row.path("category").asText(""),
                        entry == null ? "" : entry.getCategoryName());
                targets.add(new Target(rowNo, cat, entry));
            } else if (categoryKeyword != null) {
                for (PrecheckEntryResult entry : entries) {
                    if (targets.size() >= MAX_TARGETS) {
                        break;
                    }
                    if (categoryMatches(categoryKeyword, nullToEmpty(entry.getCategoryName()))) {
                        targets.add(new Target(0, nullToEmpty(entry.getCategoryName()), entry));
                    }
                }
                if (targets.isEmpty() && wantEvidence) {
                    return "❌ 未在预审条目中找到类别含「" + categoryKeyword + "」的记录。可换类别关键词，或先让用户打开详情卡确认条目名称。";
                }
            } else {
                for (PrecheckEntryResult entry : entries) {
                    if (targets.size() >= MAX_TARGETS) {
                        break;
                    }
                    targets.add(new Target(0, nullToEmpty(entry.getCategoryName()), entry));
                }
                if (targets.isEmpty() && wantEvidence) {
                    return "❌ 该任务暂无预审条目缓存，无法检索原文。";
                }
            }

            StringBuilder sb = new StringBuilder("📄 预审穿透（只读，未改动草稿）");
            if (wantEvidence) {
                for (Target target : targets) {
                    sb.append('\n').append("- ").append(targetLabel(target)).append("：")
                            .append(String.join("；", evidenceLines(target.entry(),
                                    keywordsOf(firstNonBlank(target.category(), categoryKeyword)))));
                }
            }
            if (wantHistory) {
                sb.append('\n').append(buildHistorySection(task, targets, entries, categoryKeyword));
            }
            return sb.toString();
        } catch (ReviewSupport.TaskFlowException e) {
            return e.getMessage();
        } catch (Exception e) {
            log.warn("[review-precheck] 穿透追问失败 task={} err={}", id, e.getMessage());
            return "❌ 检索预审原文/历史记录失败，请稍后重试或打开详情卡查看附件。";
        }
    }

    // ────────────────────────── 原文切片 ──────────────────────────

    /**
     * 条目原文摘要：优先逐页切片（必须带页码），再合并 evidenceSummary；
     * parsed_pages_json 缺失/无 text 时按空缺佐证文件级摘要降级。
     */
    private List<String> evidenceLines(PrecheckEntryResult entry, List<String> keywords) {
        List<String> lines = new ArrayList<>();
        if (entry != null) {
            JsonNode pages = parseTree(entry.getParsedPagesJson());
            if (pages != null && pages.isArray()) {
                int used = 0;
                for (JsonNode page : pages) {
                    if (used >= MAX_PAGE_LINES) {
                        break;
                    }
                    String text = page.path("text").asText("").trim();
                    if (text.isEmpty()) {
                        continue;
                    }
                    String snippet = pickSnippet(text, keywords);
                    if (snippet.isEmpty()) {
                        continue;
                    }
                    int pageNo = page.path("pageNo").asInt(0);
                    lines.add((pageNo > 0 ? "第" + pageNo + "页载明：" : "原文载明：") + snippet);
                    used++;
                }
                if (lines.isEmpty()) {
                    // 空缺佐证：parsed_pages_json 为文件级摘要（fileName/sizeBytes）
                    List<String> names = new ArrayList<>();
                    for (JsonNode page : pages) {
                        String fileName = page.path("fileName").asText("");
                        if (!fileName.isBlank()) {
                            names.add(fileName);
                        }
                    }
                    if (!names.isEmpty()) {
                        lines.add("佐证附件：" + String.join("、", names));
                    }
                }
            }
            String evidence = trimToNull(entry.getEvidenceSummary());
            if (evidence != null) {
                lines.add("核验依据：" + truncate(evidence, EVIDENCE_MAX));
            }
        }
        if (lines.isEmpty()) {
            lines.add("暂无可检索的原文切片，请打开详情卡查看附件。");
        }
        return lines;
    }

    /**
     * 句级摘录：按类别关键词与金额/文号/批复特征打分，取最相关一句（都无关则取首句）。
     */
    private static String pickSnippet(String text, List<String> keywords) {
        String cleaned = text.replaceAll("\\s+", " ").trim();
        if (cleaned.isEmpty()) {
            return "";
        }
        String[] parts = cleaned.split("(?<=[。；;！!？?])");
        String best = null;
        int bestScore = -1;
        for (String raw : parts) {
            String part = raw.trim();
            if (part.isEmpty()) {
                continue;
            }
            int score = 0;
            for (String kw : keywords) {
                if (kw != null && !kw.isBlank() && part.contains(kw)) {
                    score += 2;
                }
            }
            if (part.matches(".*\\d.*")) {
                score += 1;
            }
            if (part.matches(".*(亿元|万元|总投资|批复|文号|批准|盖章|公章).*")) {
                score += 1;
            }
            if (score > bestScore) {
                bestScore = score;
                best = part;
            }
        }
        return truncate(best != null ? best : cleaned, SNIPPET_MAX);
    }

    /** 类别关键词：全称 + 分隔词片段 + 去常见后缀词根（提升原文命中率） */
    private static List<String> keywordsOf(String category) {
        List<String> keywords = new ArrayList<>();
        String cat = trimToNull(category);
        if (cat == null) {
            return keywords;
        }
        keywords.add(cat);
        for (String part : cat.split("[、/·（）()\\s]+")) {
            String p = part.trim();
            if (p.length() >= 2) {
                keywords.add(p);
            }
        }
        for (String suffix : List.of("书", "证", "批复", "报告", "材料", "文件", "表")) {
            if (cat.endsWith(suffix) && cat.length() > suffix.length() + 1) {
                keywords.add(cat.substring(0, cat.length() - suffix.length()));
                break;
            }
        }
        return keywords;
    }

    // ────────────────────────── 历史口径 ──────────────────────────

    private String buildHistorySection(ReviewSupport.ReviewTaskRef task, List<Target> targets,
                                       List<PrecheckEntryResult> entries, String categoryKeyword) {
        if (historyReader == null) {
            return "💡 历史：历史记录查询能力暂不可用。";
        }
        String categoryCode = resolveCategoryCode(targets, entries, categoryKeyword);
        List<String> parts = new ArrayList<>();
        if (task.instanceId() != null && !task.instanceId().isBlank()) {
            try {
                String last = trimToNull(historyReader.findLastRejectionOpinion(task.instanceId()));
                if (last != null) {
                    parts.add("上次驳回「" + truncate(last, HISTORY_MAX) + "」");
                }
            } catch (Exception e) {
                log.debug("[review-precheck] 上次驳回意见查询失败: {}", e.getMessage());
            }
        }
        if (categoryCode != null && !categoryCode.isBlank()) {
            try {
                List<String> tips = historyReader.findRecentCategoryRejectionTips(
                        categoryCode, task.ledgerId(), MAX_TIPS + 1);
                if (tips != null && !tips.isEmpty()) {
                    List<String> shown = new ArrayList<>();
                    for (String tip : tips) {
                        if (shown.size() >= MAX_TIPS) {
                            break;
                        }
                        String t = trimToNull(tip);
                        if (t != null) {
                            shown.add("「" + truncate(t, HISTORY_MAX) + "」");
                        }
                    }
                    if (!shown.isEmpty()) {
                        parts.add("同类历史 " + shown.size() + " 条：" + String.join("", shown));
                    }
                }
            } catch (Exception e) {
                log.debug("[review-precheck] 同类历史驳回提示查询失败: {}", e.getMessage());
            }
        }
        return "💡 历史：" + (parts.isEmpty() ? "暂无历史驳回记录。" : String.join("；", parts) + "。");
    }

    /** categoryCode 优先取条目缓存，其次类别关键词本身（历史接口按编码查询，失败降级为空） */
    private static String resolveCategoryCode(List<Target> targets, List<PrecheckEntryResult> entries,
                                              String categoryKeyword) {
        for (Target target : targets) {
            if (target.entry() != null && target.entry().getCategoryCode() != null
                    && !target.entry().getCategoryCode().isBlank()) {
                return target.entry().getCategoryCode();
            }
        }
        for (PrecheckEntryResult entry : entries) {
            if (entry.getCategoryCode() != null && !entry.getCategoryCode().isBlank()) {
                return entry.getCategoryCode();
            }
        }
        return categoryKeyword;
    }

    // ────────────────────────── 待审行 / 条目缓存 ──────────────────────────

    /** 拉一次 pm-opinion/list 建 rowNo 行序（与 getReviewDetail 卡片行号同口径） */
    private List<JsonNode> loadPendingRows(String ledgerId, String token, Long tenant) {
        List<JsonNode> rows = new ArrayList<>();
        if (ledgerId == null || ledgerId.isBlank()) {
            return rows;
        }
        RestActionClient.ActionResult r = restActionClient.get(
                "/doc/ledger-process/pm-opinion/list", Map.of("ledgerId", ledgerId), token, tenant);
        if (!r.success() || !r.data().isObject()) {
            return rows;
        }
        for (JsonNode row : r.data().path("rows")) {
            rows.add(row);
        }
        return rows;
    }

    private List<PrecheckEntryResult> loadEntries(PrecheckSummaryRecord summary) {
        try {
            return precheckCacheStore.findEntriesByIds(parseIds(summary.getEntryCacheIdsJson()));
        } catch (Exception e) {
            log.warn("[review-precheck] 条目缓存读取失败（降级为空） task={} err={}",
                    summary.getTaskId(), e.getMessage());
            return List.of();
        }
    }

    private Map<String, PrecheckEntryResult> indexEntries(List<PrecheckEntryResult> entries) {
        Map<String, PrecheckEntryResult> byId = new LinkedHashMap<>();
        for (PrecheckEntryResult entry : entries) {
            if (entry.getEntryId() != null && !entry.getEntryId().isBlank()) {
                byId.putIfAbsent(entry.getEntryId(), entry);
            }
        }
        return byId;
    }

    private List<Long> parseIds(String json) {
        if (json == null || json.isBlank()) {
            return List.of();
        }
        try {
            JsonNode arr = objectMapper.readTree(json);
            if (arr == null || !arr.isArray()) {
                return List.of();
            }
            List<Long> ids = new ArrayList<>();
            for (JsonNode node : arr) {
                Long id = node.isNumber() ? node.asLong() : ReviewSupport.parseLong(node.asText(""));
                if (id != null && id > 0) {
                    ids.add(id);
                }
            }
            return ids;
        } catch (Exception e) {
            return List.of();
        }
    }

    private JsonNode parseTree(String json) {
        if (json == null || json.isBlank()) {
            return null;
        }
        try {
            return objectMapper.readTree(json);
        } catch (Exception e) {
            return null;
        }
    }

    /** 行唯一键：entryId 优先，其次 id，最后 类别|文件名（与 GetReviewDetailTool 同口径） */
    private static String entryKey(JsonNode row) {
        String entryId = row.path("entryId").asText("");
        if (!entryId.isBlank()) {
            return entryId;
        }
        String id = row.path("id").asText("");
        if (!id.isBlank()) {
            return id;
        }
        return row.path("category").asText("") + "|" + row.path("fileName").asText("");
    }

    // ────────────────────────── 文本工具 ──────────────────────────

    private static String normalizeQueryType(String queryType) {
        String type = queryType == null ? "" : queryType.trim().toLowerCase(Locale.ROOT);
        if (TYPE_EVIDENCE.equals(type) || TYPE_HISTORY.equals(type)) {
            return type;
        }
        return "both";
    }

    private static boolean categoryMatches(String keyword, String category) {
        if (category == null || category.isBlank()) {
            return false;
        }
        return category.contains(keyword) || keyword.contains(category);
    }

    private static String targetLabel(Target target) {
        String head = target.rowNo() > 0 ? "第" + target.rowNo() + "项 " : "";
        String cat = target.category() == null || target.category().isBlank() ? "未命名条目" : target.category();
        return head + cat;
    }

    private static String truncate(String text, int max) {
        if (text == null) {
            return "";
        }
        String t = text.trim();
        return t.length() > max ? t.substring(0, max) + "…" : t;
    }

    private static String trimToNull(String v) {
        if (v == null) {
            return null;
        }
        String t = v.trim();
        return t.isEmpty() ? null : t;
    }

    private static String nullToEmpty(String v) {
        return v == null ? "" : v;
    }

    private static String firstNonBlank(String a, String b) {
        return a != null && !a.isBlank() ? a : (b == null ? "" : b);
    }
}
