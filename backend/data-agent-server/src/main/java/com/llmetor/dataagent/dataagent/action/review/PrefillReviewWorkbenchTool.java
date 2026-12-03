package com.llmetor.dataagent.dataagent.action.review;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.llmetor.dataagent.auth.HuaxiAuthContext;
import com.llmetor.dataagent.dataagent.hitl.DecisionModels.DecisionEntity;
import com.llmetor.dataagent.dataagent.hitl.DecisionService;
import com.llmetor.miniagentx.agent.ToolExecutionContext;
import com.llmetor.miniagentx.model.AgentStreamEvent;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.ai.tool.annotation.Tool;
import org.springframework.ai.tool.annotation.ToolParam;
import org.springframework.stereotype.Component;
import org.springframework.util.StringUtils;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

import static com.llmetor.dataagent.dataagent.hitl.DecisionModels.*;

/**
 * 审核工作台对话协同工具（{@code prefill_review_workbench}）。
 *
 * <p>仅在 {@code REVIEW_WORKBENCH} 决策单仍处于 {@code PENDING} 时生效：把 AI 润色的
 * 总体/驳回意见或调整后的逐条判定推送到前端活跃工作台卡片并高亮（复用
 * {@code FILL_FORM_PREFILL} 事件通道，卡片按 decisionId 匹配消费）。
 * 不新建决策单、不触发旧单 {@code SUPERSEDED}、不替用户提交审核。
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class PrefillReviewWorkbenchTool {

    public static final String TOOL_NAME = "prefill_review_workbench";
    /** 意见/文本字段长度上限 */
    private static final int MAX_TEXT_LEN = 500;

    private final DecisionService decisionService;
    private final ObjectMapper objectMapper;

    public record WorkbenchPatch(
            @ToolParam(description = "字段名：overallOpinion(总体/驳回意见)、action(审核动作 approve/partial/reject)", required = false)
            String field,
            @ToolParam(description = "逐条判定时的目标行（rowNo 序号如 \"2\" 或类别名称关键词；field 为 overallOpinion/action 时不用传）", required = false)
            String target,
            @ToolParam(description = "逐条判定字段：pass(true/false)、rowOpinion(该行判定意见)", required = false)
            String rowField,
            @ToolParam(description = "预填值（pass 传 true/false；意见传文本；action 传 approve/partial/reject）", required = true)
            String value
    ) {
    }

    @Tool(name = TOOL_NAME,
            description = "当用户正在打开某审核任务的审核工作台卡片（REVIEW_WORKBENCH）并在对话框口述润色意见或调整判定时调用本工具，" +
                    "将「🤖 AI预填」直接推送到当前工作台高亮展示（不会自动提交审核，也不会顶掉当前卡片）。" +
                    "典型：帮用户润色驳回/通过意见、按用户口述批量调整某几行的通过/退回判定。严禁在卡片打开期间重复调用 open_review_workbench。")
    public String prefillReviewWorkbench(
            @ToolParam(description = "当前活跃 REVIEW_WORKBENCH 决策单 ID（来自上下文）", required = true) String decisionId,
            @ToolParam(description = "要预填的字段变更列表", required = true) List<WorkbenchPatch> patches,
            @ToolParam(description = "可选：简短预填说明", required = false) String note,
            @ToolParam(description = "用户身份标识，由框架自动注入真实值", required = false) String userId,
            @ToolParam(description = "会话标识，由框架自动注入真实值", required = false) String conversationId) {

        Long uid = ReviewSupport.parseUserId(userId);
        if (uid == null) {
            uid = HuaxiAuthContext.getCurrentUserIdOrNull();
        }
        if (uid == null) {
            return "❌ 未获取到当前用户身份，无法推送工作台预填。";
        }
        if (!StringUtils.hasText(decisionId)) {
            return "❌ 缺少 decisionId，无法定位当前审核工作台。";
        }
        if (patches == null || patches.isEmpty()) {
            return "❌ patches 不能为空。";
        }

        DecisionEntity dec = decisionService.findById(decisionId.trim());
        if (dec == null || dec.ownerUserId() != uid) {
            return "❌ 未找到对应的审核工作台或无权限操作。";
        }
        if (!TYPE_REVIEW_WORKBENCH.equals(dec.type()) || !STATUS_PENDING.equals(dec.status())) {
            return "❌ 当前审核工作台状态已不可预填（status=" + dec.status() + "）。";
        }

        List<Map<String, Object>> rows = extractRows(dec.payloadJson());
        List<Map<String, Object>> resolvedItems = new ArrayList<>();
        List<String> errors = new ArrayList<>();

        for (WorkbenchPatch p : patches) {
            if (p == null || !StringUtils.hasText(p.field())) {
                errors.add("存在缺少 field 的预填项");
                continue;
            }
            String field = p.field().trim().toLowerCase(Locale.ROOT);
            String value = p.value() == null ? "" : p.value().trim();
            switch (field) {
                case "overallopinion", "opinion" -> {
                    if (value.isEmpty() || value.length() > MAX_TEXT_LEN) {
                        errors.add("overallOpinion 为空或超长（≤" + MAX_TEXT_LEN + " 字）");
                        continue;
                    }
                    resolvedItems.add(item("overallOpinion", null, null, value));
                }
                case "action" -> {
                    String v = value.toLowerCase(Locale.ROOT);
                    if (!List.of("approve", "partial", "reject").contains(v)) {
                        errors.add("action 仅支持 approve/partial/reject");
                        continue;
                    }
                    resolvedItems.add(item("action", null, null, v));
                }
                case "pass", "rowopinion", "row_opinion" -> {
                    Map<String, Object> row = matchRow(rows, p.target());
                    if (row == null) {
                        errors.add("未找到匹配的待审行「" + p.target() + "」");
                        continue;
                    }
                    if ("pass".equals(field)) {
                        boolean pass = "true".equalsIgnoreCase(value) || "通过".equals(value)
                                || "是".equals(value) || "1".equals(value);
                        resolvedItems.add(item("rowPass", String.valueOf(row.get("rowNo")),
                                String.valueOf(row.get("category")), pass));
                    } else {
                        if (value.isEmpty() || value.length() > MAX_TEXT_LEN) {
                            errors.add("第 " + row.get("rowNo") + " 行意见为空或超长");
                            continue;
                        }
                        resolvedItems.add(item("rowOpinion", String.valueOf(row.get("rowNo")),
                                String.valueOf(row.get("category")), value));
                    }
                }
                default -> errors.add("字段「" + p.field() + "」不支持工作台预填（支持 overallOpinion/action/pass/rowOpinion）");
            }
        }

        if (!errors.isEmpty() && resolvedItems.isEmpty()) {
            return "❌ 预填失败：\n- " + String.join("\n- ", errors);
        }

        Map<String, Object> prefillPayload = new LinkedHashMap<>();
        prefillPayload.put("decisionId", dec.decisionId());
        prefillPayload.put("items", resolvedItems);
        if (StringUtils.hasText(note)) {
            prefillPayload.put("note", note.trim());
        }

        // 复用 FILL_FORM_PREFILL 通道：前端按 decisionId 路由到活跃卡片
        ToolExecutionContext.emit(AgentStreamEvent.fillFormPrefill(dec.decisionId(), prefillPayload));
        decisionService.markTurnPrefillHit(dec.decisionId());

        StringBuilder sb = new StringBuilder("✅ 已向当前审核工作台推送 ").append(resolvedItems.size())
                .append(" 项「🤖 AI预填」（尚未提交，需用户在卡片上核对后自行点击提交）：\n");
        for (Map<String, Object> it : resolvedItems) {
            sb.append("- ").append(describeItem(it)).append('\n');
        }
        if (!errors.isEmpty()) {
            sb.append("\n以下项未应用：\n- ").append(String.join("\n- ", errors));
        }
        return sb.toString();
    }

    private static Map<String, Object> item(String field, String rowNo, String category, Object value) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("field", field);
        if (rowNo != null) {
            m.put("rowNo", rowNo);
            m.put("category", category);
        }
        m.put("value", value);
        return m;
    }

    private static String describeItem(Map<String, Object> it) {
        String field = String.valueOf(it.get("field"));
        return switch (field) {
            case "overallOpinion" -> "总体意见 = " + it.get("value");
            case "action" -> "审核动作 = " + it.get("value");
            case "rowPass" -> "第 " + it.get("rowNo") + " 行（" + it.get("category") + "）判定 = "
                    + (Boolean.TRUE.equals(it.get("value")) ? "通过" : "退回");
            case "rowOpinion" -> "第 " + it.get("rowNo") + " 行（" + it.get("category") + "）意见 = " + it.get("value");
            default -> field + " = " + it.get("value");
        };
    }

    @SuppressWarnings("unchecked")
    private List<Map<String, Object>> extractRows(String payloadJson) {
        if (!StringUtils.hasText(payloadJson)) {
            return List.of();
        }
        try {
            Map<String, Object> root = objectMapper.readValue(payloadJson, Map.class);
            Object raw = root.get("rows");
            if (raw instanceof List<?> list) {
                List<Map<String, Object>> out = new ArrayList<>();
                for (Object item : list) {
                    if (item instanceof Map<?, ?> m) {
                        out.add((Map<String, Object>) m);
                    }
                }
                return out;
            }
        } catch (Exception e) {
            log.warn("[review-prefill] 解析工作台 payload 失败: {}", e.getMessage());
        }
        return List.of();
    }

    /** rowNo（如 "2"/"第2行"）优先，category 精确/唯一包含兜底 */
    private static Map<String, Object> matchRow(List<Map<String, Object>> rows, String target) {
        if (target == null || target.isBlank()) {
            return null;
        }
        String digits = target.replaceAll("^第\\s*|\\s*行$", "").trim();
        if (digits.matches("\\d+")) {
            int idx = Integer.parseInt(digits) - 1;
            if (idx >= 0 && idx < rows.size()) {
                return rows.get(idx);
            }
            return null;
        }
        String lower = target.toLowerCase(Locale.ROOT).trim();
        for (Map<String, Object> r : rows) {
            String cat = String.valueOf(r.getOrDefault("category", ""));
            if (cat.trim().toLowerCase(Locale.ROOT).equals(lower)) {
                return r;
            }
        }
        List<Map<String, Object>> hits = new ArrayList<>();
        for (Map<String, Object> r : rows) {
            String cat = String.valueOf(r.getOrDefault("category", "")).toLowerCase(Locale.ROOT);
            if (!cat.isEmpty() && cat.contains(lower)) {
                hits.add(r);
            }
        }
        return hits.size() == 1 ? hits.get(0) : null;
    }
}
