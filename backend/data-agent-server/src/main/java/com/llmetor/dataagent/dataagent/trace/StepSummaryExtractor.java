package com.llmetor.dataagent.dataagent.trace;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 工具节点确定性语义摘要（零 LLM 成本，计划块 3）：为链路详情里的每个节点生成
 * 中文短名 {@code verb} 与一句话摘要 {@code summary}，前端展示时无需再调模型。
 *
 * <p>规则原则：纯正则/JSON 解析、永不抛异常；抽不出返回 null，由前端回退 toolName。
 * verb 映射与前端 {@code ChatView.vue TOOL_LABELS} 取交集并保持一致（大小写不敏感）。
 */
public final class StepSummaryExtractor {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    /** 工具名（小写）→ 中文短名（对齐前端 TOOL_LABELS） */
    private static final Map<String, String> TOOL_LABELS = Map.ofEntries(
            Map.entry("call_data_analysis", "数据分析专员"),
            Map.entry("call_declarant_fill", "资料填报专员"),
            Map.entry("call_reviewer_workflow", "审核审批专员"),
            Map.entry("call_declarant_resubmit", "驳回重提专员"),
            Map.entry("listmydrafts", "查我的草稿"),
            Map.entry("listphasetree", "查阶段树"),
            Map.entry("listfillnodes", "查填报节点"),
            Map.entry("listmyprojects", "查我的项目"),
            Map.entry("fillfileentry", "填报条目"),
            Map.entry("stagedraft", "暂存草稿"),
            Map.entry("submitledgerforreview", "发起提审"),
            Map.entry("resubmitledger", "重新提审"),
            Map.entry("partialapproveledger", "部分通过"),
            Map.entry("listreviewoptions", "查审核人"),
            Map.entry("listcoauditoptions", "查会签人"),
            Map.entry("cancelconfirm", "取消确认"),
            Map.entry("ask_user_question", "需求澄清提问"),
            Map.entry("confirm_plan", "执行计划确认"),
            Map.entry("open_fill_locator", "打开填报定位卡"),
            Map.entry("open_fill_form", "打开填报向导卡"),
            Map.entry("prefill_fill_form", "AI预填表单"),
            Map.entry("getreviewdetail", "查审核详情"),
            Map.entry("gettaskdetail", "查任务详情"),
            Map.entry("listmytasks", "查我的待办"),
            Map.entry("listreviewtasks", "查待审任务"),
            Map.entry("approvetask", "审核通过"),
            Map.entry("rejecttask", "审核驳回"),
            Map.entry("mypermissions", "查我的权限"),
            Map.entry("executesql", "执行查询"),
            Map.entry("listtables", "查表清单"),
            Map.entry("describetables", "查表结构"),
            Map.entry("validatesql", "校验 SQL"),
            Map.entry("verifysql", "验证 SQL"),
            Map.entry("calculate", "计算"),
            Map.entry("currenttime", "取当前时间"),
            Map.entry("tracefirstappear", "溯源首现"),
            Map.entry("traceoverview", "溯源总览"),
            Map.entry("traceround", "溯源单轮"),
            Map.entry("tool_search", "搜索工具"),
            Map.entry("context_reload", "取回上下文"),
            Map.entry("tavily_search", "联网搜索"),
            Map.entry("skill", "加载技能")
    );

    /** SQL 中的表名抽取（FROM / JOIN 后的标识符，排除子查询括号） */
    private static final Pattern TABLE_PATTERN =
            Pattern.compile("(?i)\\b(?:from|join)\\s+([a-zA-Z_][a-zA-Z0-9_$.]*)");
    /** SQL 结果行数（ExecuteSqlTool 输出「返回 N 行」/「共 N 行」） */
    private static final Pattern ROW_COUNT_PATTERN = Pattern.compile("(?:返回|共)\\s*(\\d+)\\s*行");
    /** 摘要最大长度 */
    private static final int SUMMARY_MAX = 80;
    /** SQL 摘要最多展示的表名个数 */
    private static final int MAX_TABLES = 3;
    /** 摘要里候选的参数字段名（按优先级） */
    private static final List<String> ARG_TEXT_FIELDS =
            List.of("question", "task", "plan", "summary", "title", "content", "keyword", "query", "text",
                    "message", "reason", "name");

    private StepSummaryExtractor() {
    }

    // ==================== verb ====================

    /** 工具名 → 中文短名；未收录返回 null（前端回退 toolName 展示） */
    public static String verb(String toolName) {
        if (toolName == null || toolName.isBlank()) {
            return null;
        }
        return TOOL_LABELS.get(toolName.trim().toLowerCase(Locale.ROOT));
    }

    // ==================== summary ====================

    /**
     * 普通工具摘要：SQL 类抽「表名 + 行数 / 报错行」，其余抽结果首行或参数摘要。
     *
     * @param toolName  工具名
     * @param arguments 调用参数 JSON 原文
     * @param result    执行结果原文（可为 null = 结果缺失）
     */
    public static String toolSummary(String toolName, String arguments, String result) {
        try {
            String unwrappedResult = unwrapJsonString(result);
            String lower = toolName == null ? "" : toolName.toLowerCase(Locale.ROOT);
            if (lower.contains("sql")) {
                return sqlSummary(arguments, unwrappedResult);
            }
            String firstLine = firstMeaningfulLine(unwrappedResult);
            if (firstLine != null) {
                return abbreviate(firstLine);
            }
            String argText = extractArgText(arguments);
            return argText == null ? null : abbreviate(argText);
        } catch (Exception e) {
            return null;
        }
    }

    /** SQL 工具摘要：表名 + 结果行数；失败时抽报错首行。 */
    public static String sqlSummary(String arguments, String result) {
        try {
            String sql = extractField(arguments, "sql");
            if (sql == null) {
                sql = extractField(arguments, "query");
            }
            List<String> tables = extractTables(sql);
            String resultText = unwrapJsonString(result);
            if (resultText == null) {
                resultText = "";
            }
            if (resultText.startsWith("❌") || resultText.startsWith("{\"error")) {
                String error = firstMeaningfulLine(resultText);
                if (error != null && error.length() > 60) {
                    error = error.substring(0, 60) + "…";
                }
                StringBuilder failed = new StringBuilder("SQL 失败");
                if (error != null) {
                    failed.append("：").append(error);
                }
                if (!tables.isEmpty()) {
                    failed.append("（表 ").append(String.join("、", tables)).append("）");
                }
                return failed.toString();
            }
            StringBuilder sb = new StringBuilder("查询");
            if (!tables.isEmpty()) {
                sb.append("表 ").append(String.join("、", tables));
            } else {
                sb.append("数据库");
            }
            Integer rows = extractRowCount(resultText);
            if (rows != null) {
                sb.append("，返回 ").append(rows).append(" 行");
            }
            return sb.toString();
        } catch (Exception e) {
            return null;
        }
    }

    /** 外部 HTTP 摘要：「GET /path → 200（共 2 次，失败 1 次）」。 */
    public static String httpSummary(String method, String shortPath, Integer httpStatus,
                                     int apiCount, int apiErrorCount) {
        StringBuilder sb = new StringBuilder();
        sb.append(method == null || method.isBlank() ? "HTTP" : method.trim());
        if (shortPath != null && !shortPath.isBlank()) {
            sb.append(' ').append(shortPath.trim());
        }
        if (httpStatus != null) {
            sb.append(" → ").append(httpStatus);
        }
        List<String> extras = new ArrayList<>();
        if (apiCount > 1) {
            extras.add("共 " + apiCount + " 次");
        }
        if (apiErrorCount > 0) {
            extras.add("失败 " + apiErrorCount + " 次");
        }
        if (!extras.isEmpty()) {
            sb.append("（").append(String.join("，", extras)).append("）");
        }
        return sb.toString();
    }

    /** 子智能体委派摘要：委派任务原文单行短语。 */
    public static String subAgentSummary(String agentCode, String task) {
        String oneLine = firstMeaningfulLine(task);
        if (oneLine == null) {
            return agentCode == null || agentCode.isBlank() ? "委派子智能体" : "委派 " + agentCode;
        }
        return "委派：" + abbreviate(oneLine);
    }

    /** HITL 摘要：优先抽提问/计划文本，抽不出按工具类型给固定话术。 */
    public static String hitlSummary(String toolName, String arguments) {
        String argText = extractArgText(arguments);
        if (argText != null) {
            return abbreviate(argText);
        }
        String lower = toolName == null ? "" : toolName.toLowerCase(Locale.ROOT);
        if (lower.startsWith("open_fill_")) {
            return "等待用户在填报卡中操作";
        }
        if (lower.startsWith("open_review_")) {
            return "等待人工评审";
        }
        if (lower.contains("confirm")) {
            return "等待用户确认执行计划";
        }
        if (lower.contains("ask")) {
            return "等待用户回答问题";
        }
        return "等待人工交互";
    }

    // ==================== 内部工具 ====================

    /** 解析 JSON 字符串字段（非 JSON/字段缺失返回 null） */
    private static String extractField(String json, String field) {
        if (json == null || json.isBlank()) {
            return null;
        }
        try {
            JsonNode node = MAPPER.readTree(json);
            JsonNode value = node.get(field);
            if (value == null || value.isNull()) {
                return null;
            }
            String text = value.isTextual() ? value.asText() : value.toString();
            return text == null || text.isBlank() ? null : text;
        } catch (Exception e) {
            return null;
        }
    }

    /** 从参数 JSON 的候选文本字段里取第一个非空值；非 JSON 参数原样返回 */
    private static String extractArgText(String arguments) {
        if (arguments == null || arguments.isBlank()) {
            return null;
        }
        for (String field : ARG_TEXT_FIELDS) {
            String value = extractField(arguments, field);
            if (value != null) {
                return value;
            }
        }
        try {
            JsonNode node = MAPPER.readTree(arguments);
            if (node != null && !node.isObject()) {
                return arguments;
            }
        } catch (Exception ignored) {
            // 非 JSON：调用方可能传纯文本
            return arguments;
        }
        return null;
    }

    /** SQL → 去重表名（最多 MAX_TABLES 个；识别失败返回空列表） */
    static List<String> extractTables(String sql) {
        if (sql == null || sql.isBlank()) {
            return List.of();
        }
        Set<String> names = new LinkedHashSet<>();
        Matcher matcher = TABLE_PATTERN.matcher(sql);
        while (matcher.find() && names.size() < MAX_TABLES) {
            String name = matcher.group(1).replace("\"", "").replace("`", "");
            int dot = name.lastIndexOf('.');
            if (dot >= 0 && dot + 1 < name.length()) {
                name = name.substring(dot + 1);
            }
            names.add(name);
        }
        return new ArrayList<>(names);
    }

    /** 结果文本 → 行数（「返回 N 行」/「共 N 行」），抽不出返回 null */
    static Integer extractRowCount(String result) {
        if (result == null || result.isBlank()) {
            return null;
        }
        Matcher matcher = ROW_COUNT_PATTERN.matcher(result);
        if (!matcher.find()) {
            return null;
        }
        try {
            return Integer.parseInt(matcher.group(1));
        } catch (NumberFormatException e) {
            return null;
        }
    }

    /** 解包 Spring AI 对工具字符串结果施加的 1~2 层 JSON 字符串编码 */
    static String unwrapJsonString(String text) {
        if (text == null || text.isBlank()) {
            return text;
        }
        String current = text;
        for (int i = 0; i < 2; i++) {
            String trimmed = current.trim();
            if (trimmed.length() < 2 || trimmed.charAt(0) != '"') {
                break;
            }
            try {
                JsonNode node = MAPPER.readTree(trimmed);
                if (node != null && node.isTextual()) {
                    current = node.asText();
                    continue;
                }
            } catch (Exception ignored) {
                // 非完整 JSON 字符串则保留当前值
            }
            break;
        }
        return current;
    }

    /** 取首个有内容行（跳过空行与代码围栏），去掉 ✅/❌ 前缀 */
    private static String firstMeaningfulLine(String text) {
        String normalized = unwrapJsonString(text);
        if (normalized == null || normalized.isBlank()) {
            return null;
        }
        for (String line : normalized.split("\\R")) {
            String t = line.trim();
            if (t.isEmpty() || t.startsWith("```")) {
                continue;
            }
            if (t.startsWith("✅") || t.startsWith("❌")) {
                t = t.substring(1).trim();
            }
            if (!t.isEmpty()) {
                return t;
            }
        }
        return null;
    }

    private static String abbreviate(String text) {
        String oneLine = text.replace("\r", " ").replace("\n", " ").trim();
        return oneLine.length() > SUMMARY_MAX ? oneLine.substring(0, SUMMARY_MAX) + "…" : oneLine;
    }
}
