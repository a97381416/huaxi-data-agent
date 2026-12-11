package com.llmetor.dataagent.dataagent.action.review;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.llmetor.dataagent.dataagent.action.RestActionClient;
import com.llmetor.dataagent.dataagent.review.precheck.cache.PrecheckCacheStore;
import com.llmetor.dataagent.dataagent.review.precheck.cache.PrecheckEntryResult;
import com.llmetor.dataagent.dataagent.review.precheck.cache.PrecheckSummaryRecord;
import com.llmetor.miniagentx.agent.ToolExecutionContext;
import com.llmetor.miniagentx.model.AgentStreamEvent;
import lombok.extern.slf4j.Slf4j;
import org.springframework.ai.tool.annotation.Tool;
import org.springframework.ai.tool.annotation.ToolParam;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * 预审体检单对话微调工具（{@code patchPrecheckDraft}，块 4）。
 *
 * <p>用户在「红黄绿预审体检单」展示期间口述微调（“第 2 条也退回，第 11 条意见写委婉点”“全通过转王总”）
 * 时调用本工具：按 {@code rowNo}（与 getReviewDetail 卡片行号同口径 = pm-opinion/list 行序）校验后，
 * 组装补丁载荷并通过 {@link ToolExecutionContext#emit} 推送 {@code PRECHECK_DRAFT_PATCH} 事件，
 * 前端按 {@code taskId} 原地合并到内存草稿。</p>
 *
 * <p>边界与铁律：</p>
 * <ul>
 *   <li>只读校验 + 事件推送：<b>不发 UI_BLOCK、不创建决策单、不调主平台写接口、不改预审缓存表</b>；</li>
 *   <li>部分成功：单行未命中/退回未给原因只跳过该行，其余行照常生效，原因写进 {@code note}；</li>
 *   <li>选人：按昵称模糊查主平台通讯录，唯一命中才进 {@code selectedApprovers}，重名进
 *       {@code approverCandidates} 请用户指认，绝不强猜；</li>
 *   <li>{@code action=reject} 为整体驳回语义，忽略逐行补丁，且必须给出 {@code overallOpinion}。</li>
 *   <li>特殊流程「直接办结定稿」：{@code finishFlow} 仅在显式传参时写入事件载荷，
 *       {@code null} 时完全不输出该键（保持旧 {@code PRECHECK_DRAFT_PATCH} 结构不变）。</li>
 * </ul>
 */
@Slf4j
@Component
public class PatchPrecheckDraftTool {

    public static final String TOOL_NAME = "patchPrecheckDraft";

    /** 单条意见/总意见长度上限（超长截断，避免事件载荷膨胀） */
    private static final int MAX_TEXT_LEN = 500;

    private static final Set<String> VALID_ACTIONS = Set.of("approve", "partial", "reject");

    /** 通讯录查询单页上限（与 ListCoauditOptionsTool 同口径） */
    private static final int USER_PAGE_SIZE = 20;

    /**
     * 视同“没说原因”的同意话术（去空白与标点后比对）：
     * 与计划 4.1 列举的 通过/同意/部分通过/资料已复核，通过 及其带句号写法等价。
     */
    private static final Set<String> APPROVAL_PHRASES = Set.of("通过", "同意", "部分通过", "资料已复核通过");

    private final RestActionClient restActionClient;
    private final ReviewSupport support;
    private final PrecheckCacheStore precheckCacheStore;
    private final ObjectMapper objectMapper = new ObjectMapper();

    public PatchPrecheckDraftTool(RestActionClient restActionClient,
                                  ReviewSupport support,
                                  PrecheckCacheStore precheckCacheStore) {
        this.restActionClient = restActionClient;
        this.support = support;
        this.precheckCacheStore = precheckCacheStore;
    }

    /** 逐行补丁（rowNo 必填；category/pass/opinion 选填；pass 不传=只改意见） */
    public record RowPatch(
            @ToolParam(description = "待审行号（体检单展示序号，从 1 开始，与详情卡行号一致）", required = true)
            Integer rowNo,
            @ToolParam(description = "可选：该行类别名称（用于校验与展示）", required = false)
            String category,
            @ToolParam(description = "可选：判定 true=通过 / false=退回；只改意见时不要传", required = false)
            Boolean pass,
            @ToolParam(description = "可选：该行审核意见（退回时必须是具体原因）", required = false)
            String opinion
    ) {
    }

    @Tool(name = TOOL_NAME,
            description = "仅当用户对当前展示的「AI 预审体检单」下达明确的祈使微调指令时调用：按行号修改某几条的通过/退回判定与意见、" +
                    "切换整单动作（approve/partial/reject）、按姓名指名下一级审批人，或表达特殊流程「直接办结定稿」意图。" +
                    "特殊流程用户说「直接办结定稿 / 不用往下传了」时传 finishFlow=true（与指名下级审批人互斥；未提及不要传）；" +
                    "疑问/询问类消息（如「从哪里来」「是什么」「为什么」）或仅粘贴/引用卡片文字（含 💡 历史提示原文）严禁调用本工具，" +
                    "应按提问只读答疑（queryPrecheckEvidence）。工具只把补丁推送到前端卡片原地更新，" +
                    "不会重发详情卡、不会替用户提交终签、不会创建任何决策单。rowPatches.rowNo 用详情卡上的行号；" +
                    "整体驳回（action=reject）必须提供 overallOpinion。approverKeywords 用于「转王总/法务李经理」这类口述查人；" +
                    "查人重名时返回候选请用户指认。返回正文只需 1~2 句确认语，严禁重复罗列卡片已有内容。")
    public String patchPrecheckDraft(
            @ToolParam(description = "审核任务ID（字符串原样传入）", required = true)
            String taskId,
            @ToolParam(description = "可选：整单动作 approve（通过）/ partial（部分通过）/ reject（整体驳回）", required = false)
            String action,
            @ToolParam(description = "可选：整单总体意见（reject 时必填，作为退回原因）", required = false)
            String overallOpinion,
            @ToolParam(description = "可选：逐行调整列表（rowNo 必填，category/pass/opinion 选填）", required = false)
            List<RowPatch> rowPatches,
            @ToolParam(description = "可选：下级审批人姓名关键字列表（如 [\"王总\",\"法务李经理\"]），工具内自动解析为精确用户ID", required = false)
            List<String> approverKeywords,
            @ToolParam(description = "可选：给用户看的一句确认语（如「已按指令更新 #2 与 #11」）", required = false)
            String note,
            @ToolParam(description = "可选：用户明确要求直接办结定稿/不用往下传（特殊流程终结）时置 true；"
                    + "用户取消该意图时置 false；未提及时不要传（不传则不输出该字段）", required = false)
            Boolean finishFlow,
            @ToolParam(description = "用户身份标识，由框架自动注入真实值", required = false) String userId,
            @ToolParam(description = "访问令牌，由框架自动注入真实值", required = false) String token,
            @ToolParam(description = "租户标识，由框架自动注入真实值", required = false) String tenantId,
            @ToolParam(description = "会话标识，由框架自动注入真实值", required = false) String conversationId) {

        Long uid = ReviewSupport.parseUserId(userId);
        if (uid == null) {
            return "❌ 未获取到当前用户身份，请让用户重新登录后再试。";
        }
        if (taskId == null || taskId.isBlank()) {
            return "❌ 缺少 taskId，无法定位当前体检单。请先让用户打开任务详情卡。";
        }
        Long tenant = ReviewSupport.parseLong(tenantId);
        String id = taskId.trim();

        // 入参语义预校验（不触达任何外部系统）
        String act = null;
        if (action != null && !action.isBlank()) {
            act = action.trim().toLowerCase(Locale.ROOT);
            if (!VALID_ACTIONS.contains(act)) {
                return "❌ action 仅支持 approve / partial / reject，收到「" + action.trim() + "」。";
            }
        }
        String overall = trimToNull(overallOpinion);
        if ("reject".equals(act) && overall == null) {
            return "❌ 整体驳回（action=reject）必须提供 overallOpinion（退回原因），请先向用户确认退回理由。";
        }
        if (overall != null && overall.length() > MAX_TEXT_LEN) {
            overall = overall.substring(0, MAX_TEXT_LEN);
        }

        try {
            ReviewSupport.ReviewTaskRef task = support.findMyReviewTask(id, uid, token, tenant);
            if (task == null) {
                return "❌ 未在您的待办/已办中找到该任务（任务 ID 无效、已办结或不属于您）。请先用 listReviewTasks 确认任务 ID。";
            }
            support.requireApprovalTodoTask(task);
            if (!task.docLedger()) {
                return "❌ 该任务不是资料台账类任务，没有 AI 预审体检单草稿可调整。";
            }
            PrecheckSummaryRecord summary = precheckCacheStore.findSummary(task.taskId()).orElse(null);
            if (summary == null) {
                return "❌ 该任务尚未完成 AI 预审，请先打开详情卡（getReviewDetail）查看预审进度，完成后再口述微调。";
            }

            String ledgerId = firstNonBlank(task.ledgerId(), summary.getLedgerId());
            List<JsonNode> pendingRows = loadPendingRows(ledgerId, token, tenant);
            Map<Integer, JsonNode> rowByNo = indexByRowNo(pendingRows);
            List<PrecheckEntryResult> entries = loadEntries(summary);
            Map<String, PrecheckEntryResult> entryById = indexEntries(entries);

            List<Integer> adjustedRows = new ArrayList<>();
            List<Integer> missingRows = new ArrayList<>();
            List<Integer> blankReasonRows = new ArrayList<>();
            List<Map<String, Object>> normalizedPatches = new ArrayList<>();

            // 整体驳回：忽略逐行补丁语义（前端按 action=reject 整体切换）
            if (!"reject".equals(act) && rowPatches != null) {
                for (RowPatch patch : rowPatches) {
                    if (patch == null || patch.rowNo() == null || patch.rowNo() < 1) {
                        blankReasonRows.add(null);
                        continue;
                    }
                    JsonNode row = rowByNo.get(patch.rowNo());
                    if (row == null) {
                        missingRows.add(patch.rowNo());
                        continue;
                    }
                    String entryId = entryKey(row);
                    PrecheckEntryResult entry = entryById.get(entryId);
                    String category = firstNonBlank(trimToNull(patch.category()),
                            firstNonBlank(row.path("category").asText(""),
                                    entry == null ? "" : entry.getCategoryName()));
                    String opinion = trimToNull(patch.opinion());
                    if (opinion != null && opinion.length() > MAX_TEXT_LEN) {
                        opinion = opinion.substring(0, MAX_TEXT_LEN);
                    }
                    // 退回必须给具体原因：同意话术/空意见 → 拒绝该行（不影响其余行）
                    if (Boolean.FALSE.equals(patch.pass()) && (opinion == null || isApprovalPhrase(opinion))) {
                        blankReasonRows.add(patch.rowNo());
                        continue;
                    }
                    Map<String, Object> item = new LinkedHashMap<>();
                    item.put("rowNo", patch.rowNo());
                    item.put("category", category);
                    if (patch.pass() != null) {
                        item.put("pass", patch.pass());
                    }
                    if (opinion != null) {
                        item.put("opinion", opinion);
                    }
                    normalizedPatches.add(item);
                    adjustedRows.add(patch.rowNo());
                }
            }

            // 审批人姓名反查（唯一命中才入选，重名给候选，绝不强猜）
            List<Map<String, Object>> selectedApprovers = new ArrayList<>();
            List<Map<String, Object>> approverCandidates = new ArrayList<>();
            List<String> approverNotes = new ArrayList<>();
            resolveApprovers(approverKeywords, token, tenant, selectedApprovers, approverCandidates, approverNotes);

            boolean noOp = act == null && overall == null && normalizedPatches.isEmpty()
                    && selectedApprovers.isEmpty() && approverCandidates.isEmpty() && finishFlow == null;
            if (noOp) {
                List<Integer> blankRows = blankReasonRows.stream().filter(java.util.Objects::nonNull).toList();
                if (!blankRows.isEmpty()) {
                    return "❌ " + rowList(blankRows) + " 退回需要具体原因，请先向用户确认退回理由后再调用。";
                }
                if (!missingRows.isEmpty()) {
                    return "❌ " + rowList(missingRows) + " 未在本节点待审行中命中。可先让用户确认详情卡行号，或先打开详情卡。";
                }
                if (blankReasonRows.stream().anyMatch(java.util.Objects::isNull)) {
                    return "❌ 存在缺少行号的调整项，请让用户明确要改第几条。";
                }
                return "❌ 未识别到可应用的调整（逐行未命中、退回缺原因或未指名审批人）。请让用户明确要改第几条、改成什么。";
            }

            String mergedNote = buildNote(trimToNull(note), act, adjustedRows, blankReasonRows,
                    missingRows, approverCandidates, approverNotes, finishFlow);

            Map<String, Object> payload = new LinkedHashMap<>();
            payload.put("taskId", task.taskId());
            payload.put("action", act);
            payload.put("overallOpinion", overall);
            payload.put("rowPatches", normalizedPatches);
            payload.put("selectedApprovers", selectedApprovers);
            payload.put("approverCandidates", approverCandidates);
            payload.put("note", mergedNote);
            // 特殊流程「直接办结定稿」意图：仅非 null 时输出，null 保持旧载荷结构不变（前端判空不回落）
            if (finishFlow != null) {
                payload.put("finishFlow", finishFlow);
            }

            boolean emitted = ToolExecutionContext.emit(AgentStreamEvent.precheckDraftPatch(payload));
            if (!emitted) {
                return "❌ 当前会话不在流式输出上下文，补丁未能推送到卡片。请让用户刷新页面后重试。";
            }
            log.info("[review-precheck] PRECHECK_DRAFT_PATCH task={} action={} rows={} approvers={} candidates={} finishFlow={}",
                    task.taskId(), act, adjustedRows, selectedApprovers.size(), approverCandidates.size(), finishFlow);

            return buildReply(act, overall, adjustedRows, blankReasonRows, missingRows,
                    selectedApprovers, approverCandidates, approverNotes, finishFlow);
        } catch (ReviewSupport.TaskFlowException e) {
            return e.getMessage();
        } catch (Exception e) {
            log.warn("[review-precheck] 对话微调失败 task={} err={}", id, e.getMessage());
            return "❌ 更新体检单草稿失败，请稍后重试或前往主平台操作。";
        }
    }

    // ────────────────────────── 正文与 note ──────────────────────────

    /** 返回给 LLM 的 2~3 句确认语 + 尾注（严禁重复罗列卡片内容/替用户提交） */
    private String buildReply(String act, String overall, List<Integer> adjustedRows,
                              List<Integer> blankReasonRows, List<Integer> missingRows,
                              List<Map<String, Object>> selectedApprovers,
                              List<Map<String, Object>> approverCandidates,
                              List<String> approverNotes, Boolean finishFlow) {
        List<String> changes = new ArrayList<>();
        if (!adjustedRows.isEmpty()) {
            changes.add(rowList(adjustedRows));
        }
        if ("reject".equals(act)) {
            changes.add("整单已切换为「整体驳回」");
        } else if (act != null) {
            changes.add("整单动作已切换为「" + actionLabel(act) + "」");
        }
        if (overall != null) {
            changes.add("总意见已更新");
        }
        if (finishFlow != null) {
            changes.add(finishFlow ? "已标记「直接办结定稿」" : "已取消「直接办结定稿」");
        }
        StringBuilder sb = new StringBuilder("✅ 已原地更新体检单草稿");
        if (!changes.isEmpty()) {
            sb.append("：").append(String.join("，", changes));
        }
        sb.append("。");

        List<String> issues = new ArrayList<>();
        if (!blankReasonRows.isEmpty()) {
            List<Integer> rows = blankReasonRows.stream().filter(java.util.Objects::nonNull).toList();
            if (!rows.isEmpty()) {
                issues.add(rowList(rows) + " 退回未给具体原因，未应用");
            }
            if (blankReasonRows.stream().anyMatch(java.util.Objects::isNull)) {
                issues.add("存在缺少行号的调整项，未应用");
            }
        }
        if (!missingRows.isEmpty()) {
            issues.add(rowList(missingRows) + " 未在本节点待审行中命中，未应用");
        }
        if (!selectedApprovers.isEmpty()) {
            sb.append("审批人已解析：").append(approverNames(selectedApprovers)).append("。");
        }
        for (Map<String, Object> candidate : approverCandidates) {
            issues.add("审批人「" + candidate.get("keyword") + "」命中多人，待用户指认");
        }
        issues.addAll(approverNotes);
        if (!issues.isEmpty()) {
            sb.append("未应用/待确认：").append(String.join("；", issues)).append("。");
        }

        sb.append("\n[系统提示：体检卡已按补丁原地更新，回复正文 1~2 句确认即可，无需重复罗列卡片内容，"
                + "严禁重新调用 getReviewDetail 重发卡片，也严禁替用户提交终签。");
        if (!approverCandidates.isEmpty()) {
            sb.append("请把候选审批人原样转述给用户请其指认。");
        }
        sb.append("]");
        return sb.toString();
    }

    private String buildNote(String userNote, String act, List<Integer> adjustedRows,
                             List<Integer> blankReasonRows, List<Integer> missingRows,
                             List<Map<String, Object>> approverCandidates, List<String> approverNotes,
                             Boolean finishFlow) {
        List<String> parts = new ArrayList<>();
        if (userNote != null) {
            parts.add(userNote);
        }
        if ("reject".equals(act)) {
            parts.add("已切换为整体驳回");
        }
        if (Boolean.TRUE.equals(finishFlow)) {
            parts.add("已标记直接办结定稿");
        } else if (Boolean.FALSE.equals(finishFlow)) {
            parts.add("已取消直接办结定稿");
        }
        if (!adjustedRows.isEmpty()) {
            parts.add("已更新 " + hashList(adjustedRows) + " 项");
        }
        List<Integer> blankRows = blankReasonRows.stream().filter(java.util.Objects::nonNull).toList();
        if (!blankRows.isEmpty()) {
            parts.add(hashList(blankRows) + " 退回需具体原因，已忽略该行");
        }
        if (!missingRows.isEmpty()) {
            parts.add(hashList(missingRows) + " 未命中待审行，已忽略");
        }
        for (Map<String, Object> candidate : approverCandidates) {
            parts.add("审批人「" + candidate.get("keyword") + "」命中多人，待指认");
        }
        parts.addAll(approverNotes);
        return parts.isEmpty() ? "已按指令更新草稿" : String.join("；", parts);
    }

    // ────────────────────────── 审批人解析 ──────────────────────────

    private void resolveApprovers(List<String> keywords, String token, Long tenant,
                                  List<Map<String, Object>> selectedApprovers,
                                  List<Map<String, Object>> approverCandidates,
                                  List<String> approverNotes) {
        if (keywords == null || keywords.isEmpty()) {
            return;
        }
        Map<String, Map<String, Object>> selectedById = new LinkedHashMap<>();
        for (String raw : keywords) {
            String keyword = trimToNull(raw);
            if (keyword == null) {
                continue;
            }
            List<Map<String, Object>> hits;
            try {
                hits = searchUsers(keyword, token, tenant);
            } catch (Exception e) {
                approverNotes.add("审批人「" + keyword + "」查询失败，请稍后重试");
                continue;
            }
            if (hits.size() == 1) {
                Map<String, Object> hit = hits.get(0);
                selectedById.putIfAbsent(String.valueOf(hit.get("userId")), hit);
            } else if (hits.size() > 1) {
                Map<String, Object> candidate = new LinkedHashMap<>();
                candidate.put("keyword", keyword);
                candidate.put("candidates", hits);
                approverCandidates.add(candidate);
            } else {
                approverNotes.add("未找到姓名含「" + keyword + "」的人员");
            }
        }
        selectedApprovers.addAll(selectedById.values());
    }

    /** 主平台通讯录昵称模糊查人（page-for-ignore-auth，含 deptName），返回 [{userId,nickname,deptName}] */
    private List<Map<String, Object>> searchUsers(String keyword, String token, Long tenant) {
        Map<String, String> params = new LinkedHashMap<>();
        params.put("nickname", keyword);
        params.put("pageNo", "1");
        params.put("pageSize", String.valueOf(USER_PAGE_SIZE));
        RestActionClient.ActionResult r = restActionClient.get(
                "/system/user/page-for-ignore-auth", params, token, tenant);
        support.requireOk(r, "查询人员");
        JsonNode list = r.data().path("list");
        if (list.isMissingNode() || !list.isArray()) {
            list = r.data();
        }
        List<Map<String, Object>> out = new ArrayList<>();
        if (!list.isArray()) {
            return out;
        }
        for (JsonNode u : list) {
            String id = u.path("id").asText("");
            if (id.isBlank()) {
                continue;
            }
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("userId", id);
            item.put("nickname", u.path("nickname").asText(""));
            item.put("deptName", u.path("deptName").asText(""));
            out.add(item);
        }
        return out;
    }

    // ────────────────────────── 待审行 / 条目缓存 ──────────────────────────

    /** 拉一次 pm-opinion/list 建 rowNo 行序（与 GetReviewDetailTool.buildDetail 的 1-based 行号同口径） */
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

    private Map<Integer, JsonNode> indexByRowNo(List<JsonNode> rows) {
        Map<Integer, JsonNode> byNo = new LinkedHashMap<>();
        int index = 0;
        for (JsonNode row : rows) {
            index++;
            byNo.put(index, row);
        }
        return byNo;
    }

    /** 条目缓存读取（失败降级为空，不影响 action/approver 部分生效） */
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

    /** 同意话术判定：去空白与标点后与 APPROVAL_PHRASES 比对 */
    private static boolean isApprovalPhrase(String opinion) {
        String normalized = opinion.replaceAll("[\\s。.，,；;！!]", "");
        return APPROVAL_PHRASES.contains(normalized);
    }

    private static String actionLabel(String act) {
        return switch (act) {
            case "approve" -> "审批通过";
            case "partial" -> "部分通过";
            case "reject" -> "整体驳回";
            default -> act;
        };
    }

    private static String rowList(List<Integer> rows) {
        StringBuilder sb = new StringBuilder();
        for (Integer row : rows) {
            if (sb.length() > 0) {
                sb.append("、");
            }
            sb.append(row);
        }
        return "第 " + sb + " 项";
    }

    private static String hashList(List<Integer> rows) {
        StringBuilder sb = new StringBuilder();
        for (Integer row : rows) {
            if (sb.length() > 0) {
                sb.append("、");
            }
            sb.append('#').append(row);
        }
        return sb.toString();
    }

    private static String approverNames(List<Map<String, Object>> approvers) {
        List<String> names = new ArrayList<>();
        for (Map<String, Object> approver : approvers) {
            String nickname = String.valueOf(approver.getOrDefault("nickname", ""));
            String dept = String.valueOf(approver.getOrDefault("deptName", ""));
            names.add(dept.isBlank() ? nickname : nickname + "（" + dept + "）");
        }
        return String.join("、", names);
    }

    private static String trimToNull(String v) {
        if (v == null) {
            return null;
        }
        String t = v.trim();
        return t.isEmpty() ? null : t;
    }

    private static String firstNonBlank(String a, String b) {
        return a != null && !a.isBlank() ? a : (b == null ? "" : b);
    }
}
