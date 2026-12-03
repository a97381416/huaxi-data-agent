package com.llmetor.dataagent.dataagent.action.fill;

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

import java.time.LocalDate;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

import static com.llmetor.dataagent.dataagent.hitl.DecisionModels.*;

/**
 * 资料填报向导工具 3：表单打开期间对话协同 AI 预填（{@code prefill_fill_form}）。
 *
 * <p>仅在 {@code FILL_FORM} 决策单仍处于 {@code PENDING} 时生效：校验目标条目与字段白名单，
 * 通过 {@link AgentStreamEvent#fillFormPrefill} 推送到前端活跃表单卡并标记本轮命中预填
 * （不新建决策单、不触发旧单 {@code SUPERSEDED}、不自动落库）。
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class PrefillFillFormTool {

    public static final String TOOL_NAME = "prefill_fill_form";

    private final DecisionService decisionService;
    private final ObjectMapper objectMapper;

    public record PrefillPatch(
            @ToolParam(description = "目标类别序号（1起，如 \"4\"）或类别名称关键词或 entryKey", required = true)
            String target,
            @ToolParam(description = "字段名：notApplicable(0已取得/1空缺/2不涉及/3其他)、summary(摘要)、description(备注)、fileUrl、fileName、attachmentUrl、attachmentName、provider、providerTime(yyyy-MM-dd)", required = true)
            String field,
            @ToolParam(description = "预填值（notApplicable 可传 0/1/2/3 或 已取得/空缺/不涉及/其他）", required = true)
            String value
    ) {
    }

    @Tool(name = TOOL_NAME,
            description = "当用户正在打开某节点的填报表单卡（FILL_FORM）并在对话框口述补充字段时调用本工具，将「🤖 AI预填」直接推送到当前表单高亮展示（不会自动提交入库，也不会顶掉当前表单卡）。" +
                    "严禁在表单打开期间重复调用 open_fill_form。")
    public String prefillFillForm(
            @ToolParam(description = "当前活跃 FILL_FORM 决策单 ID（来自上下文）", required = true) String decisionId,
            @ToolParam(description = "要预填的字段变更列表", required = true) List<PrefillPatch> patches,
            @ToolParam(description = "可选：简短预填说明", required = false) String note,
            @ToolParam(description = "用户身份标识，由框架自动注入真实值", required = false) String userId,
            @ToolParam(description = "会话标识，由框架自动注入真实值", required = false) String conversationId) {

        Long uid = FillContextSupport.parseUserId(userId);
        if (uid == null) {
            uid = HuaxiAuthContext.getCurrentUserIdOrNull();
        }
        if (uid == null) {
            return "❌ 未获取到当前用户身份，无法推送表单预填。";
        }
        if (!StringUtils.hasText(decisionId)) {
            return "❌ 缺少 decisionId，无法定位当前表单。";
        }
        if (patches == null || patches.isEmpty()) {
            return "❌ patches 不能为空。";
        }

        DecisionEntity dec = decisionService.findById(decisionId.trim());
        if (dec == null || dec.ownerUserId() != uid) {
            return "❌ 未找到对应的填报表单或无权限操作。";
        }
        if (!TYPE_FILL_FORM.equals(dec.type()) || !STATUS_PENDING.equals(dec.status())) {
            return "❌ 当前表单状态已不可预填（status=" + dec.status() + "）。";
        }

        List<Map<String, Object>> entries = extractEntries(dec.payloadJson());
        if (entries.isEmpty()) {
            return "❌ 表单条目清单为空，无法匹配目标类别。";
        }

        List<Map<String, Object>> resolvedItems = new ArrayList<>();
        List<String> errors = new ArrayList<>();

        for (PrefillPatch p : patches) {
            if (p == null || !StringUtils.hasText(p.target()) || !StringUtils.hasText(p.field())) {
                errors.add("存在缺少 target 或 field 的预填项");
                continue;
            }
            String canonicalField = FillPatchMerger.canonicalField(p.field());
            if (canonicalField == null || "isConfidential".equals(canonicalField) || "visibleRoleIds".equals(canonicalField)) {
                errors.add("字段「" + p.field() + "」不支持表单预填");
                continue;
            }
            Map<String, Object> matchedEntry = matchEntry(entries, p.target().trim());
            if (matchedEntry == null) {
                errors.add("未找到匹配的类别「" + p.target() + "」");
                continue;
            }
            if (Boolean.TRUE.equals(matchedEntry.get("locked"))) {
                errors.add("类别「" + matchedEntry.get("category") + "」已通过审核锁定，不能预填修改");
                continue;
            }
            Object coercedVal;
            try {
                coercedVal = coercePrefillValue(canonicalField, p.value());
            } catch (IllegalArgumentException e) {
                errors.add("类别「" + matchedEntry.get("category") + "」" + e.getMessage());
                continue;
            }

            Map<String, Object> item = new LinkedHashMap<>();
            item.put("entryKey", String.valueOf(matchedEntry.get("entryKey")));
            item.put("category", String.valueOf(matchedEntry.get("category")));
            item.put("field", canonicalField);
            item.put("value", coercedVal);
            resolvedItems.add(item);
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

        ToolExecutionContext.emit(AgentStreamEvent.fillFormPrefill(dec.decisionId(), prefillPayload));
        decisionService.markTurnPrefillHit(dec.decisionId());

        StringBuilder sb = new StringBuilder("✅ 已向当前填报表单推送 ").append(resolvedItems.size())
                .append(" 项「🤖 AI预填」（尚未落库，需用户在卡片核对后点击「暂存」）：\n");
        for (Map<String, Object> it : resolvedItems) {
            sb.append("- ").append(it.get("category")).append(" · ")
                    .append(FillLabels.fieldLabel(String.valueOf(it.get("field")))).append(" = ")
                    .append(it.get("value")).append("\n");
        }
        if (!errors.isEmpty()) {
            sb.append("\n以下项未应用：\n- ").append(String.join("\n- ", errors));
        }
        return sb.toString();
    }

    @SuppressWarnings("unchecked")
    private List<Map<String, Object>> extractEntries(String payloadJson) {
        if (!StringUtils.hasText(payloadJson)) {
            return List.of();
        }
        try {
            Map<String, Object> root = objectMapper.readValue(payloadJson, Map.class);
            Object raw = root.get("entries");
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
            log.warn("[fill-prefill] 解析表单 payload 失败: {}", e.getMessage());
        }
        return List.of();
    }

    private static Map<String, Object> matchEntry(List<Map<String, Object>> entries, String target) {
        // 1. 1-based 序号匹配（如 "4" 或 "第4项"）
        String digits = target.replaceAll("^第\\s*|\\s*项$", "").trim();
        if (digits.matches("\\d+")) {
            int idx = Integer.parseInt(digits) - 1;
            if (idx >= 0 && idx < entries.size()) {
                return entries.get(idx);
            }
        }
        // 2. entryKey / category 精确匹配
        String lower = target.toLowerCase(Locale.ROOT);
        for (Map<String, Object> e : entries) {
            if (target.equals(String.valueOf(e.get("entryKey")))) {
                return e;
            }
            String cat = String.valueOf(e.getOrDefault("category", ""));
            if (cat.trim().toLowerCase(Locale.ROOT).equals(lower)) {
                return e;
            }
        }
        // 3. category 唯一包含匹配
        List<Map<String, Object>> hits = new ArrayList<>();
        for (Map<String, Object> e : entries) {
            String cat = String.valueOf(e.getOrDefault("category", "")).toLowerCase(Locale.ROOT);
            if (!cat.isEmpty() && cat.contains(lower)) {
                hits.add(e);
            }
        }
        return hits.size() == 1 ? hits.get(0) : null;
    }

    private static Object coercePrefillValue(String field, String raw) {
        String v = raw == null ? "" : raw.trim();
        if ("notApplicable".equals(field)) {
            return switch (v) {
                case "0", "已取得" -> 0;
                case "1", "空缺" -> 1;
                case "2", "不涉及" -> 2;
                case "3", "其他" -> 3;
                case "-1", "待上传" -> -1;
                default -> throw new IllegalArgumentException("notApplicable 仅支持 已取得(0)/空缺(1)/不涉及(2)/其他(3)");
            };
        }
        if ("providerTime".equals(field)) {
            if (v.isEmpty()) {
                return "";
            }
            try {
                return LocalDate.parse(v).toString();
            } catch (DateTimeParseException e) {
                throw new IllegalArgumentException("providerTime 需为 yyyy-MM-dd 格式");
            }
        }
        int maxLen = ("fileName".equals(field) || "attachmentName".equals(field)) ? 300
                : ("fileUrl".equals(field) || "attachmentUrl".equals(field)) ? 1000
                : "provider".equals(field) ? 100 : 2000;
        if (v.length() > maxLen) {
            throw new IllegalArgumentException("字段 " + field + " 超出最大长度 " + maxLen);
        }
        return v;
    }
}
