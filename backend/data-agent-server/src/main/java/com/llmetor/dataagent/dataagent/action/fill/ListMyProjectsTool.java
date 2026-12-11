package com.llmetor.dataagent.dataagent.action.fill;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.llmetor.dataagent.dataagent.action.ActionAuditLogger;
import com.llmetor.dataagent.dataagent.action.RestActionClient;
import lombok.extern.slf4j.Slf4j;
import org.springframework.ai.tool.annotation.Tool;
import org.springframework.ai.tool.annotation.ToolParam;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * 我的项目列表工具（M-E2，读）：填报第 1 步「选项目」的数据源（支持服务端真分页）。
 *
 * <p>透传 {@code pageNo}/{@code pageSize}（默认 10、上限 30）至 {@code GET /doc/workbench/my-projects}
 * （数据权限自动按角色过滤），返回带页码与总数的文本清单，避免一次拉取 99 条污染上下文。</p>
 */
@Slf4j
@Component
public class ListMyProjectsTool {

    public static final int DEFAULT_PAGE_SIZE = 10;
    public static final int MAX_PAGE_SIZE = 30;
    /** 关键字小页早停扫描参数（主后端暂仅用分页参数时避免一次拉 99 条） */
    private static final int KEYWORD_SCAN_PAGE_SIZE = 20;
    private static final int KEYWORD_MAX_SCAN_PAGES = 3;

    private final RestActionClient restActionClient;
    private final ActionAuditLogger auditLogger;

    public ListMyProjectsTool(RestActionClient restActionClient,
                              ActionAuditLogger auditLogger) {
        this.restActionClient = restActionClient;
        this.auditLogger = auditLogger;
    }

    @Tool(name = "listMyProjects",
            description = "列出我名下进行中的项目（含文件备案完整度、预警、当前大阶段），用于资料填报第一步选项目，支持服务端真分页。" +
                    "分页参数：pageNo（页码，从 1 开始，默认 1）、pageSize（每页条数，默认 10，最大 30），keyword 可选（按项目名/编码过滤）。" +
                    "返回带序号、页码与总数的清单；用户可说「第N个」「下一页」或点名项目。")
    public String listMyProjects(
            @ToolParam(description = "可选关键词，按项目名称/编码模糊过滤", required = false)
            String keyword,
            @ToolParam(description = "可选：页码，从 1 开始（默认 1）；用户要看下一页时递增", required = false)
            Integer pageNo,
            @ToolParam(description = "可选：每页条数（默认 10，最大 30）", required = false)
            Integer pageSize,
            @ToolParam(description = "用户身份标识，由框架自动注入真实值", required = false) String userId,
            @ToolParam(description = "访问令牌，由框架自动注入真实值", required = false) String token,
            @ToolParam(description = "租户标识，由框架自动注入真实值", required = false) String tenantId,
            @ToolParam(description = "会话标识，由框架自动注入真实值", required = false) String conversationId) {

        Long uid = FillContextSupport.parseUserId(userId);
        if (uid == null) {
            return "❌ 未获取到当前用户身份，请让用户重新登录后再试。";
        }
        Long tenant = FillContextSupport.parseLong(tenantId);
        int safePageNo = (pageNo == null || pageNo < 1) ? 1 : pageNo;
        int safePageSize = (pageSize == null || pageSize <= 0) ? DEFAULT_PAGE_SIZE : Math.min(pageSize, MAX_PAGE_SIZE);
        String kwRaw = keyword == null ? "" : keyword.trim();
        String kw = kwRaw.toLowerCase(Locale.ROOT);

        try {
            List<ObjectNode> visible;
            long serverTotal;
            long matchedTotal;
            boolean scannedLimited = false;

            if (kw.isEmpty()) {
                RestActionClient.ActionResult r = restActionClient.get(
                        "/doc/workbench/my-projects",
                        FillContextSupport.query("pageNo", String.valueOf(safePageNo),
                                "pageSize", String.valueOf(safePageSize)), token, tenant);
                requireOk(r, "查询我的项目");

                visible = new ArrayList<>();
                for (JsonNode p : r.data().path("list")) {
                    if (p instanceof ObjectNode o) {
                        visible.add(o);
                    }
                }
                serverTotal = r.data().path("total").asLong(visible.size());
                matchedTotal = serverTotal;
            } else {
                int needUpTo = safePageNo * safePageSize;
                List<ObjectNode> matched = new ArrayList<>();
                serverTotal = 0L;
                int scanned = 0;

                for (int scanPage = 1; scanPage <= KEYWORD_MAX_SCAN_PAGES; scanPage++) {
                    RestActionClient.ActionResult r = restActionClient.get(
                            "/doc/workbench/my-projects",
                            FillContextSupport.query("pageNo", String.valueOf(scanPage),
                                    "pageSize", String.valueOf(KEYWORD_SCAN_PAGE_SIZE)), token, tenant);
                    requireOk(r, "查询我的项目");

                    List<ObjectNode> batch = new ArrayList<>();
                    for (JsonNode p : r.data().path("list")) {
                        if (p instanceof ObjectNode o) {
                            batch.add(o);
                        }
                    }
                    serverTotal = r.data().path("total").asLong(scanned + batch.size());
                    if (batch.isEmpty()) {
                        break;
                    }
                    scanned += batch.size();
                    for (ObjectNode o : batch) {
                        String name = o.path("projectName").asText("");
                        String code = o.path("projectCode").asText("");
                        if (name.toLowerCase(Locale.ROOT).contains(kw)
                                || code.toLowerCase(Locale.ROOT).contains(kw)) {
                            matched.add(o);
                        }
                    }
                    if (matched.size() >= needUpTo || scanned >= serverTotal || batch.size() < KEYWORD_SCAN_PAGE_SIZE) {
                        break;
                    }
                    if (scanPage == KEYWORD_MAX_SCAN_PAGES && scanned < serverTotal) {
                        scannedLimited = true;
                    }
                }
                matchedTotal = matched.size();
                int from = (safePageNo - 1) * safePageSize;
                visible = from >= matched.size()
                        ? List.of()
                        : matched.subList(from, Math.min(from + safePageSize, matched.size()));
            }

            int totalPages = matchedTotal <= 0 ? 1 : (int) Math.max(1L, (matchedTotal + safePageSize - 1) / safePageSize);
            boolean hasMore = safePageNo < totalPages;

            auditLogger.log(ActionAuditLogger.entry()
                    .conversationId(conversationId).userId(uid)
                    .tool("listMyProjects").action("list")
                    .businessObject("my-projects")
                    .success(true)
                    .detail("keyword=" + kwRaw + ", page=" + safePageNo + "/" + totalPages
                            + ", pageSize=" + safePageSize + ", total=" + serverTotal + ", returned=" + visible.size())
                    .build());

            if (visible.isEmpty()) {
                if (serverTotal == 0) {
                    return "未在您的数据范围内找到进行中的项目，无法填报资料。";
                }
                if (safePageNo > 1 && matchedTotal > 0) {
                    return "您名下共有 " + matchedTotal + " 个匹配项目，第 " + safePageNo + " 页已无更多数据（共 " + totalPages + " 页）。";
                }
                return "未在您的进行中项目中找到匹配「" + kwRaw + "」的项目（共 " + serverTotal + " 个项目）。";
            }

            StringBuilder sb = new StringBuilder("## 我的项目（进行中，共 ").append(serverTotal).append(" 个");
            if (!kw.isEmpty()) {
                sb.append("，关键字「").append(kwRaw).append("」匹配 ").append(matchedTotal).append(" 个");
                if (scannedLimited) {
                    sb.append("，已扫描前 ").append(KEYWORD_SCAN_PAGE_SIZE * KEYWORD_MAX_SCAN_PAGES).append(" 个");
                }
            }
            sb.append("｜第 ").append(safePageNo).append("/").append(totalPages).append(" 页）\n");

            int startSeq = (safePageNo - 1) * safePageSize;
            for (int i = 0; i < visible.size(); i++) {
                ObjectNode o = visible.get(i);
                String name = o.path("projectName").asText("");
                int uploaded = 0;
                int total = 0;
                for (JsonNode ph : o.path("phases")) {
                    uploaded += ph.path("uploadedCount").asInt(0);
                    total += ph.path("entryTotal").asInt(0);
                }

                sb.append(startSeq + i + 1).append(". **").append(name).append("**（编码 ")
                        .append(o.path("projectCode").asText(""));
                String type = o.path("type").asText("");
                if (!type.isBlank()) {
                    sb.append("，").append(type);
                }
                if (total > 0) {
                    sb.append("，备案 ").append(uploaded).append("/").append(total);
                }
                if (o.path("hasWarning").asBoolean(false)) {
                    sb.append("，⚠ 有预警");
                }
                sb.append("）\n");
            }

            if (hasMore) {
                sb.append("\n分页提示：当前第 ").append(safePageNo).append("/").append(totalPages)
                        .append(" 页，还有更多项目；用户要看下一页时请传 pageNo=").append(safePageNo + 1)
                        .append("、pageSize=").append(safePageSize).append("。");
            }
            sb.append("\n请选择要填报的项目（说「第N个」或点名项目名/编码均可）。");
            return sb.toString();
        } catch (FillContextSupport.TaskFlowException e) {
            return e.getMessage();
        }
    }

    /** 兼容既有 5 参调用（无 @Tool 注解） */
    public String listMyProjects(String keyword, String userId, String token, String tenantId, String conversationId) {
        return listMyProjects(keyword, null, null, userId, token, tenantId, conversationId);
    }

    private void requireOk(RestActionClient.ActionResult r, String context) {
        if (!r.success()) {
            throw new FillContextSupport.TaskFlowException("❌ " + context + "失败：" + r.msg());
        }
    }
}
