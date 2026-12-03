package com.llmetor.dataagent.dataagent.action.fill;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.llmetor.dataagent.dataagent.action.ActionAuditLogger;
import com.llmetor.dataagent.dataagent.action.FunctionPermissionChecker;
import com.llmetor.dataagent.dataagent.action.RestActionClient;
import com.llmetor.dataagent.dataagent.action.UnknownOutcomeException;
import com.llmetor.dataagent.dataagent.hitl.DecisionModels.DecideResponse;
import com.llmetor.dataagent.dataagent.hitl.DecisionService;
import lombok.extern.slf4j.Slf4j;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.util.StringUtils;
import org.springframework.web.server.ResponseStatusException;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 资料填报向导核心业务服务：
 * <ul>
 *   <li>三步定位纯读数据源（项目与草稿 / 大阶段 / 子阶段）；</li>
 *   <li>节点进度聚合与单节点表单视图组装；</li>
 *   <li>表单直写入库（复用 {@link FillPatchMerger} 合并校验 + 主后端创建/更新 + {@link ActionAuditLogger} + HITL 决策完成）。</li>
 * </ul>
 */
@Slf4j
@Service
public class FillWizardService {

    static final String SUBMIT_TOOL_NAME = "fillFormSubmit";

    private final RestActionClient restActionClient;
    private final FillContextSupport contextSupport;
    private final FillPatchMerger patchMerger;
    private final FillPanelSupport panelSupport;
    private final FunctionPermissionChecker permissionChecker;
    private final ActionAuditLogger auditLogger;
    private final DecisionService decisionService;
    /** 按 decisionId 串行化提交，防止并发重复请求穿透 commandId 幂等判断 */
    private final ConcurrentHashMap<String, Object> submitLocks = new ConcurrentHashMap<>();

    public FillWizardService(RestActionClient restActionClient,
                             FillContextSupport contextSupport,
                             FillPatchMerger patchMerger,
                             FillPanelSupport panelSupport,
                             FunctionPermissionChecker permissionChecker,
                             ActionAuditLogger auditLogger,
                             DecisionService decisionService) {
        this.restActionClient = restActionClient;
        this.contextSupport = contextSupport;
        this.patchMerger = patchMerger;
        this.panelSupport = panelSupport;
        this.permissionChecker = permissionChecker;
        this.auditLogger = auditLogger;
        this.decisionService = decisionService;
    }

    /** 表单直写提交请求体 */
    public record SubmitFormRequest(
            String decisionId,
            String commandId,
            Integer revision,
            String projectId,
            String subStageId,
            String nodeId,
            List<Map<String, Object>> entries
    ) {
    }

    /** 校验功能权限（未授权直接抛出 403） */
    public void requireFillPermission(long userId) {
        String denied = permissionChecker.checkPermission(userId, ListFillNodesTool.PERMISSION);
        if (denied != null) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, denied);
        }
    }

    /** 场景 1 第 1 步：获取名下进行中项目列表与草稿列表 */
    public Map<String, Object> listLocatorProjects(String token, Long tenantId, boolean includeDrafts) {
        RestActionClient.ActionResult r = restActionClient.get(
                "/doc/workbench/my-projects", FillContextSupport.query("pageSize", "99"), token, tenantId);
        contextSupport.requireOk(r, "查询我的项目");

        List<Map<String, Object>> projects = new ArrayList<>();
        List<FillContextSupport.ProjectRef> refs = new ArrayList<>();
        for (JsonNode p : r.data().path("list")) {
            if (!(p instanceof ObjectNode o)) {
                continue;
            }
            String pid = o.path("projectId").asText("");
            if (pid.isEmpty()) {
                continue;
            }
            int uploaded = 0;
            int total = 0;
            for (JsonNode ph : o.path("phases")) {
                uploaded += ph.path("uploadedCount").asInt(0);
                total += ph.path("entryTotal").asInt(0);
            }
            int pct = total > 0 ? Math.min(100, Math.round(uploaded * 100f / total)) : 0;
            boolean locked = o.path("locked").asBoolean(false)
                    || (o.has("canFill") && !o.path("canFill").asBoolean(true));

            Map<String, Object> item = new LinkedHashMap<>();
            item.put("projectId", pid);
            item.put("projectName", o.path("projectName").asText(""));
            item.put("projectCode", o.path("projectCode").asText(""));
            item.put("type", o.path("type").asText(""));
            item.put("hasWarning", o.path("hasWarning").asBoolean(false));
            item.put("uploadedCount", uploaded);
            item.put("entryTotal", total);
            item.put("progressPercent", pct);
            item.put("locked", locked);
            item.put("lockReason", o.path("lockReason").asText(locked ? "前置未完成" : ""));
            projects.add(item);
            refs.add(new FillContextSupport.ProjectRef(
                    pid, o.path("projectName").asText(""), o.path("projectCode").asText(""),
                    o.path("type").asText(""), o.path("hasWarning").asBoolean(false), o.deepCopy()));
        }

        List<Map<String, Object>> drafts = includeDrafts ? scanDrafts(refs, token, tenantId) : List.of();
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("projects", projects);
        out.put("drafts", drafts);
        return out;
    }

    private List<Map<String, Object>> scanDrafts(List<FillContextSupport.ProjectRef> projects,
                                                 String token, Long tenantId) {
        List<Map<String, Object>> drafts = new ArrayList<>();
        for (FillContextSupport.ProjectRef project : projects) {
            RestActionClient.ActionResult detail = restActionClient.get(
                    "/doc/project/detail",
                    FillContextSupport.query("projectId", project.projectId()), token, tenantId);
            if (!detail.success()) {
                continue;
            }
            for (JsonNode major : detail.data().path("majorPhases")) {
                String majorId = major.path("phaseId").asText("");
                String majorName = major.path("phaseName").asText("");
                RestActionClient.ActionResult cr = restActionClient.get(
                        "/doc/project/phase-children",
                        FillContextSupport.query("projectId", project.projectId(), "majorPhaseId", majorId),
                        token, tenantId);
                if (!cr.success()) {
                    continue;
                }
                for (JsonNode sub : cr.data().path("list")) {
                    String subId = sub.path("id").asText("");
                    if (subId.isEmpty()) {
                        continue;
                    }
                    String draftLedgerId = contextSupport.findDraftLedgerId(subId, project.projectId(), token, tenantId);
                    if (draftLedgerId == null) {
                        continue;
                    }
                    FillContextSupport.LedgerView ledger = contextSupport.loadLedgerDetail(draftLedgerId, token, tenantId);
                    if (ledger.status() != 0) {
                        continue;
                    }
                    int total = ledger.rows().size();
                    int filled = (int) ledger.rows().stream().filter(FillWizardService::isRowCompleted).count();
                    Map<String, Object> d = new LinkedHashMap<>();
                    d.put("ledgerId", ledger.ledgerId());
                    d.put("docNumber", ledger.docNumber());
                    d.put("projectId", project.projectId());
                    d.put("projectName", project.projectName());
                    d.put("projectCode", project.projectCode());
                    d.put("majorPhaseId", majorId);
                    d.put("majorPhaseName", majorName);
                    d.put("phaseId", subId);
                    d.put("subStageId", subId);
                    d.put("phaseName", sub.path("name").asText(""));
                    d.put("phaseCode", sub.path("code").asText(""));
                    d.put("filledCount", filled);
                    d.put("totalCount", total);
                    d.put("createdAt", ledger.header().path("createTime").asText(""));
                    drafts.add(d);
                }
            }
        }
        return drafts;
    }

    /** 场景 1 第 2 步：获取项目下的一级大阶段列表 */
    public List<Map<String, Object>> listLocatorPhases(String projectId, String token, Long tenantId) {
        if (!StringUtils.hasText(projectId)) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "缺少 projectId");
        }
        RestActionClient.ActionResult r = restActionClient.get(
                "/doc/project/detail", FillContextSupport.query("projectId", projectId.trim()), token, tenantId);
        contextSupport.requireOk(r, "查询项目阶段");

        List<Map<String, Object>> phases = new ArrayList<>();
        for (JsonNode major : r.data().path("majorPhases")) {
            String phaseId = major.path("phaseId").asText("");
            if (phaseId.isEmpty()) {
                continue;
            }
            int uploaded = major.path("uploadedCount").asInt(0);
            int total = major.path("entryTotal").asInt(0);
            boolean locked = major.path("locked").asBoolean(false)
                    || (major.has("canFill") && !major.path("canFill").asBoolean(true));
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("phaseId", phaseId);
            item.put("phaseName", major.path("phaseName").asText(""));
            item.put("phaseCode", major.path("phaseCode").asText(""));
            item.put("uploadedCount", uploaded);
            item.put("entryTotal", total);
            item.put("missingCount", major.path("missingCount").asInt(0));
            item.put("notInvolvedCount", major.path("notInvolvedCount").asInt(0));
            item.put("progressPercent", total > 0 ? Math.min(100, Math.round(uploaded * 100f / total)) : 0);
            item.put("locked", locked);
            item.put("lockReason", major.path("lockReason").asText(locked ? "前置阶段未完成" : ""));
            phases.add(item);
        }
        return phases;
    }

    /** 场景 1 第 3 步：获取大阶段下的二级子阶段列表 */
    public List<Map<String, Object>> listLocatorSubStages(String projectId, String phaseId,
                                                          String token, Long tenantId) {
        if (!StringUtils.hasText(projectId) || !StringUtils.hasText(phaseId)) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "缺少 projectId 或 phaseId");
        }
        RestActionClient.ActionResult cr = restActionClient.get(
                "/doc/project/phase-children",
                FillContextSupport.query("projectId", projectId.trim(), "majorPhaseId", phaseId.trim()),
                token, tenantId);
        contextSupport.requireOk(cr, "查询子阶段");

        List<Map<String, Object>> list = new ArrayList<>();
        for (JsonNode sub : cr.data().path("list")) {
            String subId = sub.path("id").asText("");
            if (subId.isEmpty()) {
                continue;
            }
            int uploaded = sub.path("uploadedCount").asInt(0);
            int total = sub.path("entryTotal").asInt(0);
            String draftId = contextSupport.findDraftLedgerId(subId, projectId.trim(), token, tenantId);
            boolean locked = sub.path("locked").asBoolean(false)
                    || (sub.has("canFill") && !sub.path("canFill").asBoolean(true));
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("subStageId", subId);
            item.put("phaseId", subId);
            item.put("phaseName", sub.path("name").asText(""));
            item.put("phaseCode", sub.path("code").asText(""));
            item.put("uploadedCount", uploaded);
            item.put("entryTotal", total);
            item.put("missingCount", sub.path("missingCount").asInt(0));
            item.put("notInvolvedCount", sub.path("notInvolvedCount").asInt(0));
            item.put("progressPercent", total > 0 ? Math.min(100, Math.round(uploaded * 100f / total)) : 0);
            item.put("hasDraft", draftId != null);
            item.put("draftLedgerId", draftId);
            item.put("locked", locked);
            item.put("lockReason", sub.path("lockReason").asText(locked ? "前置子阶段未完成" : ""));
            list.add(item);
        }
        return list;
    }

    /** 加载填报完整上下文（支持 ID 或名称/编码兜底，并补全大阶段名称） */
    public FillContextSupport.FillContext loadFillContext(String projectIdOrName, String subStageIdOrNameOrCode,
                                                          String token, Long tenantId) {
        FillContextSupport.ProjectRef project = contextSupport.findProject(projectIdOrName, token, tenantId);
        FillContextSupport.PhaseTarget phase = contextSupport.resolvePhase(project, subStageIdOrNameOrCode, token, tenantId);
        if (!StringUtils.hasText(phase.majorPhaseName())) {
            phase = enrichMajorPhaseName(project, phase, token, tenantId);
        }
        List<ObjectNode> nodes = contextSupport.loadNodeConfigs(phase.phaseId(), token, tenantId);
        String draftLedgerId = contextSupport.findDraftLedgerId(phase.phaseId(), project.projectId(), token, tenantId);
        FillContextSupport.LedgerView ledger = draftLedgerId != null
                ? contextSupport.loadLedgerDetail(draftLedgerId, token, tenantId) : null;
        return new FillContextSupport.FillContext(project, phase, nodes, draftLedgerId, ledger);
    }

    private FillContextSupport.PhaseTarget enrichMajorPhaseName(FillContextSupport.ProjectRef project,
                                                              FillContextSupport.PhaseTarget phase,
                                                              String token, Long tenantId) {
        RestActionClient.ActionResult detail = restActionClient.get(
                "/doc/project/detail", FillContextSupport.query("projectId", project.projectId()), token, tenantId);
        if (!detail.success()) {
            return phase;
        }
        for (JsonNode major : detail.data().path("majorPhases")) {
            String majorId = major.path("phaseId").asText("");
            String majorName = major.path("phaseName").asText("");
            RestActionClient.ActionResult cr = restActionClient.get(
                    "/doc/project/phase-children",
                    FillContextSupport.query("projectId", project.projectId(), "majorPhaseId", majorId),
                    token, tenantId);
            if (!cr.success()) {
                continue;
            }
            for (JsonNode sub : cr.data().path("list")) {
                if (phase.phaseId().equals(sub.path("id").asText(""))) {
                    return new FillContextSupport.PhaseTarget(
                            phase.projectId(), phase.phaseId(),
                            sub.path("code").asText(phase.phaseCode()),
                            sub.path("name").asText(phase.phaseName()),
                            majorName);
                }
            }
        }
        return phase;
    }

    /** 场景 2：构建持久节点选择卡数据（分组、进度、推荐下一节点、是否可提审） */
    public Map<String, Object> buildNodeCardData(FillContextSupport.FillContext ctx) {
        FillContextSupport.LedgerView ledger = ctx.ledger();
        int ledgerStatus = ledger == null ? -1 : ledger.status();
        boolean blocked = ledger != null && ledgerStatus != 0;
        String blockReason = blocked ? buildBlockedReason(ledger, ledgerStatus) : null;

        List<ObjectNode> rows = ledger != null ? ledger.rows()
                : FillContextSupport.seedRowsFromNodes(ctx.nodes());

        return buildNodeCardDataFromRows(ctx.project(), ctx.phase(), ctx.nodes(), rows,
                ctx.hasDraft(), ctx.draftLedgerId(), ledger != null ? ledger.docNumber() : "",
                ledgerStatus, blocked, blockReason);
    }

    /** 纯计算构建节点汇总数据（可供单元测试直接校验状态机） */
    public static Map<String, Object> buildNodeCardDataFromRows(
            FillContextSupport.ProjectRef project,
            FillContextSupport.PhaseTarget phase,
            List<ObjectNode> nodes,
            List<ObjectNode> rows,
            boolean hasDraft,
            String draftLedgerId,
            String docNumber,
            int ledgerStatus,
            boolean blocked,
            String blockReason) {

        List<Map<String, Object>> nodeItems = new ArrayList<>();
        int requiredTotal = 0;
        int requiredDone = 0;
        int optionalTotal = 0;
        int optionalDone = 0;
        int totalDone = 0;
        String firstIncompleteRequiredId = null;
        String firstIncompleteOptionalId = null;

        for (ObjectNode node : nodes) {
            String nodeId = node.path("nodeId").asText("");
            String nodeCode = node.path("nodeCode").asText("");
            String nodeName = node.path("nodeName").asText("");
            boolean required = node.path("required").asBoolean(false);

            List<ObjectNode> nodeRows = new ArrayList<>();
            for (ObjectNode r : rows) {
                if (nodeId.equals(r.path("nodeId").asText(""))) {
                    nodeRows.add(r);
                }
            }

            int catCount = nodeRows.size();
            int doneCount = 0;
            int missingFileCount = 0;
            int pendingCount = 0;
            for (ObjectNode r : nodeRows) {
                if (isRowCompleted(r)) {
                    doneCount++;
                } else {
                    int st = r.path("notApplicable").asInt(-1);
                    if (st == -1) {
                        pendingCount++;
                    } else if (st == 0 && r.path("fileUrl").asText("").isBlank()) {
                        missingFileCount++;
                    }
                }
            }
            totalDone += doneCount;

            int incompleteCount = Math.max(0, catCount - doneCount);
            boolean nodeSatisfied = catCount == 0 || doneCount == catCount;
            String nodeStatus = catCount > 0 && doneCount == catCount
                    ? "completed" : (doneCount > 0 ? "partial" : "empty");

            if (required) {
                requiredTotal++;
                if (nodeSatisfied) {
                    requiredDone++;
                } else if (firstIncompleteRequiredId == null) {
                    firstIncompleteRequiredId = nodeId;
                }
            } else {
                optionalTotal++;
                if (nodeSatisfied) {
                    optionalDone++;
                } else if (firstIncompleteOptionalId == null) {
                    firstIncompleteOptionalId = nodeId;
                }
            }

            Map<String, Object> item = new LinkedHashMap<>();
            item.put("nodeId", nodeId);
            item.put("nodeCode", nodeCode);
            item.put("nodeName", nodeName);
            item.put("required", required);
            item.put("categoryCount", catCount);
            item.put("doneCount", doneCount);
            item.put("incompleteCount", incompleteCount);
            item.put("pendingCount", pendingCount);
            item.put("missingFileCount", missingFileCount);
            item.put("status", nodeStatus);
            item.put("recommended", false);
            nodeItems.add(item);
        }

        String recommendedNodeId = firstIncompleteRequiredId != null
                ? firstIncompleteRequiredId : firstIncompleteOptionalId;
        if (recommendedNodeId != null) {
            for (Map<String, Object> item : nodeItems) {
                if (recommendedNodeId.equals(item.get("nodeId"))) {
                    item.put("recommended", true);
                    break;
                }
            }
        }

        // 放宽提审入口：只需未阻塞且至少完成一个节点/类别的填报即可提审，不必强制填完所有必填节点
        boolean canSubmitReview = !blocked && totalDone > 0;
        int totalAllNodes = requiredTotal + optionalTotal;
        int doneAllNodes = requiredDone + optionalDone;
        int progressPercent = totalAllNodes > 0 ? Math.min(100, Math.round(doneAllNodes * 100f / totalAllNodes)) : 0;

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("projectId", project.projectId());
        out.put("projectName", project.projectName());
        out.put("projectCode", project.projectCode());
        out.put("majorPhaseName", phase.majorPhaseName());
        out.put("subStageId", phase.phaseId());
        out.put("subStageName", phase.phaseName());
        out.put("subStageCode", phase.phaseCode());
        out.put("hasDraft", hasDraft);
        out.put("draftLedgerId", draftLedgerId);
        out.put("docNumber", docNumber);
        out.put("ledgerStatus", ledgerStatus);
        out.put("ledgerStatusLabel", ledgerStatus >= 0 ? FillLabels.ledgerStatus(ledgerStatus) : "未建账");
        out.put("blocked", blocked);
        out.put("blockReason", blockReason);
        out.put("requiredDone", requiredDone);
        out.put("requiredTotal", requiredTotal);
        out.put("optionalDone", optionalDone);
        out.put("optionalTotal", optionalTotal);
        out.put("progressPercent", progressPercent);
        out.put("canSubmitReview", canSubmitReview);
        out.put("recommendedNodeId", recommendedNodeId);
        out.put("nodes", nodeItems);
        return out;
    }

    /** 场景 3：构建单节点类别表单卡数据（不包含保密字段） */
    public Map<String, Object> buildFormCardData(FillContextSupport.FillContext ctx, ObjectNode node) {
        FillContextSupport.LedgerView ledger = ctx.ledger();
        int ledgerStatus = ledger == null ? -1 : ledger.status();
        boolean blocked = ledger != null && ledgerStatus != 0;
        String blockReason = blocked ? buildBlockedReason(ledger, ledgerStatus) : null;

        List<ObjectNode> rows = ledger != null ? ledger.rows()
                : FillContextSupport.seedRowsFromNodes(ctx.nodes());
        String targetNodeId = node.path("nodeId").asText("");

        List<Map<String, Object>> entries = new ArrayList<>();
        int completedCount = 0;
        for (ObjectNode row : rows) {
            if (!targetNodeId.equals(row.path("nodeId").asText(""))) {
                continue;
            }
            String id = row.path("id").asText("");
            String category = row.path("category").asText("");
            String categoryCode = row.path("categoryCode").asText("");
            String entryKey = !id.isEmpty() ? id : targetNodeId + "|" + categoryCode + "|" + category;
            int auditStatus = row.path("auditStatus").asInt(0);
            boolean locked = auditStatus == 2;
            boolean completed = isRowCompleted(row);
            if (completed) {
                completedCount++;
            }

            Map<String, Object> entry = new LinkedHashMap<>();
            entry.put("entryKey", entryKey);
            entry.put("id", id.isEmpty() ? null : id);
            entry.put("nodeId", targetNodeId);
            entry.put("nodeCode", row.path("nodeCode").asText(node.path("nodeCode").asText("")));
            entry.put("category", category);
            entry.put("categoryCode", categoryCode);
            entry.put("source", row.path("source").asInt(0));
            entry.put("sort", row.path("sort").asInt(entries.size()));
            entry.put("notApplicable", row.path("notApplicable").asInt(-1));
            entry.put("fileUrl", row.path("fileUrl").asText(""));
            entry.put("fileName", row.path("fileName").asText(""));
            entry.put("attachmentUrl", row.path("attachmentUrl").asText(""));
            entry.put("attachmentName", row.path("attachmentName").asText(""));
            entry.put("summary", row.path("summary").asText(""));
            entry.put("description", row.path("description").asText(""));
            entry.put("provider", row.path("provider").asText(""));
            entry.put("providerTime", row.path("providerTime").asText(""));
            entry.put("auditStatus", auditStatus);
            entry.put("locked", locked);
            entry.put("pmOpinion", row.path("pmOpinion").asText(""));
            entries.add(entry);
        }

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("projectId", ctx.project().projectId());
        out.put("projectName", ctx.project().projectName());
        out.put("projectCode", ctx.project().projectCode());
        out.put("majorPhaseName", ctx.phase().majorPhaseName());
        out.put("subStageId", ctx.phase().phaseId());
        out.put("subStageName", ctx.phase().phaseName());
        out.put("subStageCode", ctx.phase().phaseCode());
        out.put("nodeId", targetNodeId);
        out.put("nodeCode", node.path("nodeCode").asText(""));
        out.put("nodeName", node.path("nodeName").asText(""));
        out.put("required", node.path("required").asBoolean(false));
        out.put("hasDraft", ctx.hasDraft());
        out.put("draftLedgerId", ctx.draftLedgerId());
        out.put("docNumber", ledger != null ? ledger.docNumber() : "");
        out.put("ledgerStatus", ledgerStatus);
        out.put("ledgerStatusLabel", ledgerStatus >= 0 ? FillLabels.ledgerStatus(ledgerStatus) : "未建账");
        out.put("blocked", blocked);
        out.put("blockReason", blockReason);
        out.put("completedCount", completedCount);
        out.put("totalCount", entries.size());
        out.put("entries", entries);
        return out;
    }

    /**
     * 场景 3 表单直写入库：权限校验 → commandId 幂等 → 合并校验 → 主后端 create/update → 审计 → 唤醒决策单。
     */
    public DecideResponse submitForm(long userId, String userName, String clientIp,
                                     String token, Long tenantId, SubmitFormRequest req) {
        if (req == null || !StringUtils.hasText(req.decisionId())) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "缺少 decisionId");
        }
        String decisionId = req.decisionId().trim();
        Object lock = submitLocks.computeIfAbsent(decisionId, k -> new Object());
        synchronized (lock) {
            try {
                // 1. 权限校验与决策单前置校验（含 commandId 幂等短路，不重复写主后端）
                requireFillPermission(userId);
                DecisionService.FillFormPrecheck precheck = decisionService.precheckFillFormSubmit(
                        decisionId, userId, req.commandId(), req.revision());
                if (precheck.idempotentHit()) {
                    log.info("[fill-wizard] 命中 commandId 幂等重放，不重复写主后端: decisionId={}, commandId={}",
                            decisionId, req.commandId());
                    return precheck.idempotentResponse();
                }

                // 2. 拉取最新上下文与非草稿守卫
                FillContextSupport.FillContext ctx = loadFillContext(req.projectId(), req.subStageId(), token, tenantId);
                FillContextSupport.LedgerView ledger = ctx.ledger();
                if (ctx.hasDraft() && ledger.status() != 0) {
                    throw new ResponseStatusException(HttpStatus.CONFLICT, buildBlockedReason(ledger, ledger.status()));
                }

                List<ObjectNode> baseRows = ledger != null ? ledger.rows()
                        : FillContextSupport.seedRowsFromNodes(ctx.nodes());
                Set<String> lockedIds = new HashSet<>();
                if (ledger != null) {
                    for (ObjectNode row : ledger.rows()) {
                        if (row.path("auditStatus").asInt(0) == 2) {
                            lockedIds.add(row.path("id").asText(""));
                        }
                    }
                }

                List<FillPatchMerger.FormEntryInput> inputs = toFormEntryInputs(req.entries());
                FillPatchMerger.FormMergeResult merged = patchMerger.mergeFormEntries(
                        req.nodeId(), inputs, baseRows, lockedIds);
                if (!merged.ok()) {
                    throw new ResponseStatusException(HttpStatus.BAD_REQUEST, String.join("；", merged.rejections()));
                }

                // 3. 过滤待上传预设行并设置 uploader（对齐 FillFileEntryTool 口径）
                List<ObjectNode> payload = new ArrayList<>();
                for (ObjectNode row : merged.fullRows()) {
                    if (FillPanelSupport.isPresetPending(row)) {
                        continue;
                    }
                    row.put("uploader", String.valueOf(userId));
                    payload.add(row);
                }
                List<String> warnings = panelSupport.softWarnings(payload);

                // 4. 调用主后端直接入库（超时结果未知时严禁重试、不唤醒决策单、记失败审计）
                String bizObj = ctx.hasDraft() ? ledger.docNumber()
                        : ctx.project().projectName() + "/" + ctx.phase().phaseName();
                String savedLedgerId;
                try {
                    savedLedgerId = saveDraftRemote(ctx, payload, token, tenantId);
                } catch (UnknownOutcomeException uoe) {
                    auditLogger.log(ActionAuditLogger.entry()
                            .conversationId(precheck.entity().conversationId())
                            .userId(userId)
                            .tool(SUBMIT_TOOL_NAME)
                            .action("stage-draft")
                            .businessObject(bizObj)
                            .decisionId(decisionId)
                            .success(false)
                            .errorMessage("主平台响应超时（结果未知）: " + uoe.getErrorSummary())
                            .build());
                    throw new ResponseStatusException(HttpStatus.GATEWAY_TIMEOUT,
                            "主平台响应超时（结果未知），请勿盲目重复提交，请刷新页面或前往主平台核对后再试");
                } catch (FillContextSupport.TaskFlowException tfe) {
                    auditLogger.log(ActionAuditLogger.entry()
                            .conversationId(precheck.entity().conversationId())
                            .userId(userId)
                            .tool(SUBMIT_TOOL_NAME)
                            .action("stage-draft")
                            .businessObject(bizObj)
                            .decisionId(decisionId)
                            .success(false)
                            .errorMessage(tfe.getMessage())
                            .build());
                    throw new ResponseStatusException(HttpStatus.BAD_GATEWAY, tfe.getMessage());
                }

                // 5. 重拉草稿取权威批次号 + 记成功审计 + 唤醒决策单
                FillContextSupport.LedgerView fresh = contextSupport.loadLedgerDetail(savedLedgerId, token, tenantId);
                String docNumber = StringUtils.hasText(fresh.docNumber()) ? fresh.docNumber() : savedLedgerId;
                ObjectNode targetNode = FillContextSupport.resolveNode(ctx.nodes(), req.nodeId());

                auditLogger.log(ActionAuditLogger.entry()
                        .conversationId(precheck.entity().conversationId())
                        .userId(userId)
                        .tool(SUBMIT_TOOL_NAME)
                        .action("stage-draft")
                        .businessObject(docNumber)
                        .decisionId(decisionId)
                        .success(true)
                        .detail("node=" + targetNode.path("nodeName").asText("")
                                + ", changed=" + merged.changedCount()
                                + ", rows=" + payload.size()
                                + (ctx.hasDraft() ? ", update" : ", create"))
                        .build());

                Map<String, Object> submitResult = new LinkedHashMap<>();
                submitResult.put("ledgerId", savedLedgerId);
                submitResult.put("docNumber", docNumber);
                submitResult.put("projectId", ctx.project().projectId());
                submitResult.put("projectName", ctx.project().projectName());
                submitResult.put("subStageId", ctx.phase().phaseId());
                submitResult.put("subStageName", ctx.phase().phaseName());
                submitResult.put("nodeId", targetNode.path("nodeId").asText(""));
                submitResult.put("nodeName", targetNode.path("nodeName").asText(""));
                submitResult.put("changedCount", merged.changedCount());
                submitResult.put("savedRowCount", payload.size());
                submitResult.put("warnings", warnings);

                return decisionService.completeFillForm(
                        decisionId, userId, userName, clientIp, req.commandId(), req.revision(), submitResult);
            } finally {
                submitLocks.remove(decisionId, lock);
            }
        }
    }

    private String saveDraftRemote(FillContextSupport.FillContext ctx, List<ObjectNode> payload,
                                   String token, Long tenant) {
        ObjectNode body = contextSupport.mapper().createObjectNode();
        body.put("phaseId", FillContextSupport.parseLong(ctx.phase().phaseId()));
        body.put("projectId", FillContextSupport.parseLong(ctx.project().projectId()));
        body.put("isSpecial", 0);
        ArrayNode arr = body.putArray("fileEntries");
        payload.forEach(arr::add);

        if (ctx.hasDraft()) {
            String ledgerId = ctx.draftLedgerId();
            body.put("id", Long.parseLong(ledgerId));
            RestActionClient.ActionResult r = restActionClient.put("/doc/ledger/update", body, token, tenant);
            contextSupport.requireOk(r, "更新台账草稿");
            return ledgerId;
        }
        RestActionClient.ActionResult r = restActionClient.post("/doc/ledger/create", body, token, tenant);
        contextSupport.requireOk(r, "创建台账草稿");
        return r.data().asText("");
    }

    private static List<FillPatchMerger.FormEntryInput> toFormEntryInputs(List<Map<String, Object>> rawEntries) {
        if (rawEntries == null) {
            return List.of();
        }
        Set<String> knownKeys = Set.of(
                "entryKey", "id", "nodeId", "nodeCode", "category", "categoryCode",
                "notApplicable", "fileUrl", "fileName", "attachmentUrl", "attachmentName",
                "summary", "description", "provider", "providerTime"
        );
        List<FillPatchMerger.FormEntryInput> out = new ArrayList<>(rawEntries.size());
        for (Map<String, Object> m : rawEntries) {
            if (m == null) {
                continue;
            }
            Map<String, Object> extra = new LinkedHashMap<>();
            for (Map.Entry<String, Object> kv : m.entrySet()) {
                if (!knownKeys.contains(kv.getKey())) {
                    extra.put(kv.getKey(), kv.getValue());
                }
            }
            out.add(new FillPatchMerger.FormEntryInput(
                    strVal(m.get("entryKey")),
                    strVal(m.get("id")),
                    strVal(m.get("nodeId")),
                    strVal(m.get("category")),
                    intVal(m.get("notApplicable")),
                    strVal(m.get("fileUrl")),
                    strVal(m.get("fileName")),
                    strVal(m.get("attachmentUrl")),
                    strVal(m.get("attachmentName")),
                    strVal(m.get("summary")),
                    strVal(m.get("description")),
                    strVal(m.get("provider")),
                    strVal(m.get("providerTime")),
                    extra.isEmpty() ? null : extra
            ));
        }
        return out;
    }

    /** 判定单条填报记录是否达标（与提审硬校验、TC-2.1 保持同口径） */
    public static boolean isRowCompleted(ObjectNode row) {
        if (row.path("auditStatus").asInt(0) == 2) {
            return true;
        }
        int st = row.path("notApplicable").asInt(-1);
        if (st == 0) {
            return !row.path("fileUrl").asText("").isBlank() && !row.path("summary").asText("").isBlank();
        }
        if (st >= 1) {
            return !row.path("summary").asText("").isBlank();
        }
        return false;
    }

    private static String buildBlockedReason(FillContextSupport.LedgerView ledger, int status) {
        String label = FillLabels.ledgerStatus(status);
        String suffix = switch (status) {
            case 1 -> "正在审批中，不可填报或暂存修改。";
            case 2 -> "已全部通过，当前为只读状态。";
            case 3, 4 -> "处于驳回/部分通过状态，请前往驳回重提流程办理。";
            default -> "当前状态不支持在本入口修改。";
        };
        return "台账 " + ledger.docNumber() + " 当前状态为「" + label + "」，" + suffix;
    }

    private static String strVal(Object v) {
        return v == null ? null : String.valueOf(v);
    }

    private static Integer intVal(Object v) {
        if (v instanceof Number n) {
            return n.intValue();
        }
        if (v instanceof String s && !s.isBlank()) {
            try {
                return Integer.parseInt(s.trim());
            } catch (NumberFormatException ignored) {
                return null;
            }
        }
        return null;
    }
}
