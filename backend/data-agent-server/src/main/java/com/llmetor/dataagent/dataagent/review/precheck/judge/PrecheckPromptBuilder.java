package com.llmetor.dataagent.dataagent.review.precheck.judge;

import com.llmetor.dataagent.dataagent.review.rule.EntryRulePlan;
import com.llmetor.dataagent.dataagent.review.rule.GenericBaselineRules;

import java.util.List;

/**
 * 预审裁判 Prompt 组装器（系统角色 + 结构化输出契约 + 三层规则 + 硬红线不可覆盖指令）。
 *
 * <p>合规红线注入（TC-604 人工抽查项）：视觉验章的硬裁决结论（黑白件黄灯 / 物理反幻觉 / 缺章红灯）
 * 以「不可覆盖指令」写入系统消息，明令文本模型不得擅自把灯色改回绿灯、也不得擅自改判红灯。</p>
 */
public final class PrecheckPromptBuilder {

    private PrecheckPromptBuilder() {
    }

    public static final String OUTPUT_FORMAT = """
            {
              "light_color": "GREEN|YELLOW|RED",
              "suggest_action": "APPROVE|REJECT|MANUAL_REVIEW",
              "evidence_summary": "简明核验依据，引用关键页码（如 [第X页]）与台账摘要比对结论",
              "prefill_pm_opinion": "供审核员微调后直接使用的审核意见草稿（通过/退回/转人工皆需给出）"
            }""";

    /** 裁判系统角色：独立高速模型、关思考、严格 JSON、验章硬红线不可覆盖 */
    public static String buildSystemPrompt() {
        return """
                你是华西工程项目申报材料的异步预审裁判（独立部署，与在线对话物理隔离）。请基于给定的
                台账摘要、生效核验规则、附件带页码正文、视觉验章结论与历史退回意见，对单份文件材料
                输出预审结论。

                硬性要求：
                1. 只输出严格合法的 JSON，结构如下，不要输出任何多余解释或 Markdown 围栏：
                %s
                2. 视觉验章结论（seal_verdict）为 HSV 物理初筛 × VLM 识别的代码硬裁决：
                   - status=WARNING（黑白件/无红像素/低置信度/视觉服务异常）→ light_color 严禁判 GREEN；
                   - status=MISSING（明确缺章）→ 必须维持 RED（或按规则 missingLevel）且 suggest_action=REJECT；
                   - status=PASSED 仅代表验章通过，文本合规性仍需你按规则独立判断。
                3. evidence_summary 必须引用具体页码锚点（[第X页]）或明确写「未发现异常」；禁止编造文中不存在的文号、金额与日期。
                4. prefill_pm_opinion 使用华西审核员日常口吻，简洁专业，可直接采纳微调。
                """.formatted(OUTPUT_FORMAT);
    }

    /**
     * 组装单条目裁判用户消息。
     *
     * @param ledgerBrief     台账级上下文（项目名/申报单位等摘要，可为空）
     * @param plan            本条目执行清单（规则快照 + G1~G5 + 空缺策略）
     * @param entryBrief      条目填报摘要（doc_file_entry.summary）
     * @param pageAnchoredText 带页码锚点的正文（已做预算裁剪）
     * @param sealVerdictJson  验章融合裁决 JSON（无视觉分支时为跳过说明）
     * @param lastRejection   上次退回意见（G1 闭环最高优先级，可为空）
     * @param historyTips     同类历史高频坑（≤3 条）
     */
    public static String buildUserPrompt(String ledgerBrief,
                                         EntryRulePlan plan,
                                         String entryBrief,
                                         String pageAnchoredText,
                                         String sealVerdictJson,
                                         String lastRejection,
                                         List<String> historyTips) {
        StringBuilder sb = new StringBuilder();
        sb.append("## 一、台账上下文\n").append(blankToDash(ledgerBrief)).append('\n');
        sb.append("\n## 二、本条目填报信息\n文件类别：")
                .append(plan.categoryCode().isEmpty() ? plan.categoryName() + "（自定义，无编码）" : plan.categoryCode() + " / " + plan.categoryName())
                .append('\n');
        if (entryBrief != null && !entryBrief.isBlank()) {
            sb.append("填报摘要：").append(truncate(entryBrief, 800)).append('\n');
        }

        sb.append("\n## 三、生效核验规则（版本 v").append(plan.ruleVersion()).append("，匹配层级 ")
                .append(plan.matchLevel()).append("）\n");
        if (plan.rule() != null && plan.rule().checkPointsJson() != null && !plan.rule().checkPointsJson().isBlank()) {
            sb.append("专属核查要点：").append(plan.rule().checkPointsJson()).append('\n');
        }
        sb.append("通用底线（叠加执行）：\n");
        for (String code : plan.genericRuleCodes()) {
            GenericBaselineRules.GenericRule rule = findByCode(code);
            if (rule != null) {
                sb.append("- ").append(rule.code()).append(' ').append(rule.name())
                        .append("：").append(rule.desc()).append("（未通过灯色 ").append(rule.level()).append("）\n");
            }
        }
        sb.append("空缺策略：").append(plan.vacantMode()).append('\n');

        if (lastRejection != null && !lastRejection.isBlank()) {
            sb.append("\n## 四、上次退回意见（G1 最高优先级，必须逐项核查是否已整改）\n")
                    .append(truncate(lastRejection, 1000)).append('\n');
        }
        if (historyTips != null && !historyTips.isEmpty()) {
            sb.append("\n## 五、同类历史高频坑（轻提示，仅作参考）\n");
            for (int i = 0; i < historyTips.size(); i++) {
                sb.append(i + 1).append(". ").append(truncate(historyTips.get(i), 300)).append('\n');
            }
        }

        sb.append("\n## 六、视觉验章结论（代码硬裁决，不可覆盖）\n")
                .append(sealVerdictJson == null || sealVerdictJson.isBlank() ? "未触发视觉分支" : sealVerdictJson).append('\n');

        sb.append("\n## 七、附件正文（[第X页] 锚点，可能经预算裁剪）\n")
                .append(pageAnchoredText == null || pageAnchoredText.isBlank() ? "（未能提取正文，请按形态与规则降级处理）" : truncate(pageAnchoredText, 18000))
                .append('\n');

        sb.append("\n请输出 JSON 预审结论。");
        return sb.toString();
    }

    private static GenericBaselineRules.GenericRule findByCode(String code) {
        for (GenericBaselineRules.GenericRule r : GenericBaselineRules.ALL) {
            if (r.code().equals(code)) {
                return r;
            }
        }
        return null;
    }

    private static String truncate(String s, int max) {
        if (s == null) {
            return "";
        }
        return s.length() > max ? s.substring(0, max) + "…(已截断)" : s;
    }

    private static String blankToDash(String s) {
        return s == null || s.isBlank() ? "-" : s;
    }
}
