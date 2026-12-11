package com.llmetor.dataagent.dataagent.action.review;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.MapperFeature;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.llmetor.dataagent.auth.HuaxiAuthContext;
import com.llmetor.dataagent.dataagent.action.ActionAuditLogger;
import com.llmetor.dataagent.dataagent.action.RestActionClient;
import com.llmetor.dataagent.dataagent.action.UnknownOutcomeException;
import com.llmetor.dataagent.dataagent.action.task.DocLabels;
import com.llmetor.dataagent.dataagent.hitl.DecisionModels;
import com.llmetor.dataagent.dataagent.hitl.DecisionModels.CreateDecisionRequest;
import com.llmetor.dataagent.dataagent.hitl.DecisionModels.CreateResult;
import com.llmetor.dataagent.dataagent.hitl.DecisionModels.DecisionEntity;
import com.llmetor.dataagent.dataagent.hitl.DecisionModels.ExecutionResult;
import com.llmetor.dataagent.dataagent.hitl.DecisionModels.HitlCardPayload;
import com.llmetor.dataagent.dataagent.hitl.DecisionModels.KeyParamItem;
import com.llmetor.dataagent.dataagent.hitl.DecisionModels.NextTask;
import com.llmetor.dataagent.dataagent.hitl.DecisionService;
import com.llmetor.dataagent.dataagent.hitl.HitlToolHelper;
import com.llmetor.dataagent.dataagent.review.precheck.cache.PrecheckCacheStore;
import com.llmetor.dataagent.dataagent.review.precheck.cache.PrecheckEntryResult;
import com.llmetor.dataagent.dataagent.review.precheck.cache.PrecheckSummaryRecord;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import org.springframework.util.StringUtils;

import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;

import static com.llmetor.dataagent.dataagent.hitl.DecisionModels.*;

/**
 * 快轨 L3 终签服务（块 3）：不经 LLM 的「体检单 → 一键终签 → 主平台落库」闭合链路。
 *
 * <p>两个入口：</p>
 * <ul>
 *   <li>{@link #prepareSubmit}：REST 直出 L3 终签卡——严格复用 {@link ReviewSupport} 做归属/现状守卫、
 *       角色门控与逐条意见防呆校验，请求体（与既有审核 Tool 逐字节同口径）落库到
 *       {@code agentx_decision.payload_json}，决策单标记 {@code resolution_mode='FAST_TRACK_DIRECT'}；</li>
 *   <li>{@link #executeApprovedDecision}：{@code DecisionController.decide} 识别快轨标记并批准
 *       {@code ALLOW_ONCE} 后同步执行主平台写——请求体一律从 payload_json 重建（绝不信任 decide 请求）；
 *       漂移不落脏写、超时未知绝不重试（拉起 VERIFY_OUTCOME 核对单）、业务失败保留已签字事实。</li>
 * </ul>
 *
 * <p>安全红线：身份/令牌/租户只取 {@link HuaxiAuthContext}，会话 ID 仅作归属记录。</p>
 */
@Slf4j
@Service
public class ReviewFastSubmitService {

    /** 业务动作（前端入参） */
    public static final String ACTION_APPROVE = "approve";
    public static final String ACTION_PARTIAL = "partial";
    public static final String ACTION_REJECT = "reject";

    /** 执行结果错误码 */
    public static final String ERROR_TASK_DRIFTED = "TASK_DRIFTED";
    public static final String ERROR_UNKNOWN_OUTCOME = "UNKNOWN_OUTCOME";
    public static final String ERROR_PLATFORM_REJECTED = "PLATFORM_REJECTED";
    public static final String ERROR_PLAN_INVALID = "PLAN_INVALID";

    /** 缺省总体意见（与 ApproveTaskTool / PartialApproveLedgerTool 同口径） */
    private static final String DEFAULT_APPROVE_OPINION = ApproveTaskTool.DEFAULT_OPINION;
    private static final String DEFAULT_PARTIAL_OPINION = PartialApproveLedgerTool.DEFAULT_OPINION;

    /** 同意话术黑名单（退回行不得复用，忽略首尾空白） */
    private static final List<String> AGREE_PHRASES = List.of(
            "通过", "通过。", "同意", "同意。", "部分通过。", "资料已复核，通过");

    private static final DateTimeFormatter PREPARED_AT_FMT = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss");

    /** 逐条判定透出上限（与 PartialApproveLedgerTool 一致，超出折叠为计数） */
    private static final int KEY_PARAM_ROW_CAP = 20;

    private static final ObjectMapper CANONICAL_MAPPER = new ObjectMapper()
            .enable(MapperFeature.SORT_PROPERTIES_ALPHABETICALLY);

    private final RestActionClient restActionClient;
    private final ReviewSupport support;
    private final DecisionService decisionService;
    private final ActionAuditLogger auditLogger;
    private final PrecheckCacheStore cacheStore;
    private final ListReviewTasksTool listReviewTasksTool;
    private final ObjectMapper objectMapper;
    private final String platformUrl;

    public ReviewFastSubmitService(RestActionClient restActionClient,
                                   ReviewSupport support,
                                   DecisionService decisionService,
                                   ActionAuditLogger auditLogger,
                                   PrecheckCacheStore cacheStore,
                                   ListReviewTasksTool listReviewTasksTool,
                                   ObjectMapper objectMapper,
                                   @Value("${data-agent.action.platform-url:http://192.168.2.77:3000}")
                                   String platformUrl) {
        this.restActionClient = restActionClient;
        this.support = support;
        this.decisionService = decisionService;
        this.auditLogger = auditLogger;
        this.cacheStore = cacheStore;
        this.listReviewTasksTool = listReviewTasksTool;
        this.objectMapper = objectMapper != null ? objectMapper : new ObjectMapper();
        this.platformUrl = platformUrl;
    }

    // ────────────────────────── 请求 / 落库 / 结果模型 ──────────────────────────

    /** 快轨直出请求体（字段全部可空，服务端做严格校验） */
    public record FastSubmitRequest(
            String conversationId,
            String taskId,
            String action,
            String overallOpinion,
            List<RowDecision> rowDecisions,
            List<String> nextApproverIds,
            Boolean finishFlow,
            String rejectTarget,
            String targetNodeName
    ) {
    }

    /** 单行判定（rowNo 优先、entryId 兜底定位） */
    public record RowDecision(Integer rowNo, String entryId, Boolean pass, String opinion) {
    }

    /** 落库执行计划（payload_json）：执行侧据此逐字节重建主平台请求体 */
    public record FastTrackStoredPlan(
            String action,
            String taskId,
            String ledgerId,
            boolean docLedger,
            String requestBodyJson,
            String outcomeNote,
            String overallOpinion,
            List<StoredRowDecision> rowDecisions,
            List<YellowWarnItem> yellowWarnItems,
            boolean fastTrack,
            String preparedAt
    ) {
    }

    /** 落库逐行判定（展示/审计用；真正执行以 requestBodyJson 为准） */
    public record StoredRowDecision(Integer rowNo, String entryId, Boolean pass, String opinion) {
    }

    /** 涉密 / 印章降级 / 解析降级条目（L3 终签卡顶部合规警示） */
    public record YellowWarnItem(Integer rowNo, String category, String reason) {
    }

    /** decide 快轨执行结果（executionResult + 可选核对单） */
    public record FastExecuteOutcome(ExecutionResult executionResult, HitlCardPayload verifyDecision) {
    }

    /** 归属或任务现状漂移（HTTP 409 TASK_DRIFTED，前端锁卡） */
    public static class TaskDriftedException extends RuntimeException {
        public TaskDriftedException(String message) {
            super(message);
        }
    }

    /** 参数/角色/逐条意见/下级人选校验失败（HTTP 400） */
    public static class ValidationException extends RuntimeException {
        public ValidationException(String message) {
            super(message);
        }
    }

    // ────────────────────────── 1. 准备提交（直出 L3 终签卡） ──────────────────────────

    /**
     * 快轨创建 L3 终签确认单（零主平台写副作用）。
     *
     * @throws TaskDriftedException 任务已不在本人待办/台账已非审批中（409）
     * @throws ValidationException  角色门控/逐条意见/下级人选校验失败（400）
     */
    public HitlCardPayload prepareSubmit(FastSubmitRequest req, long uid, String token, Long tenant) {
        if (req == null || !StringUtils.hasText(req.taskId())) {
            throw new ValidationException("taskId 不能为空");
        }
        String taskId = req.taskId().trim();
        String convId = StringUtils.hasText(req.conversationId()) ? req.conversationId().trim() : taskId;

        // 1. 归属与现状守卫：任何失败一律 TASK_DRIFTED（前端锁卡）
        ReviewSupport.ReviewTaskRef task;
        try {
            task = support.findMyReviewTask(taskId, uid, token, tenant);
            support.requireApprovalTodoTask(task);
            support.requireLedgerInReview(task);
        } catch (ReviewSupport.TaskFlowException e) {
            throw new TaskDriftedException(e.getMessage());
        }

        // 动作合法性（归属守卫之后判定：漂移优先于参数错误返回 409）
        String action = normalizeAction(req.action());
        if (ACTION_PARTIAL.equals(action) && !task.docLedger()) {
            throw new ValidationException("部分通过仅适用于资料台账任务（当前任务无关联台账）。");
        }

        // 2. 角色门控（loadRoleGates 已含 super_admin 放行）
        ReviewSupport.RoleGates gates = support.loadRoleGates(token, tenant);
        if (ACTION_PARTIAL.equals(action) && !gates.pmOpinion()) {
            throw new ValidationException("部分通过需要按文件类别逐条判定，该职责由项目经理承担"
                    + "（您的角色无需也无法逐条判定）。如需退回申报人，请改用驳回。");
        }
        if (Boolean.TRUE.equals(req.finishFlow()) && !gates.canFinish()) {
            throw new ValidationException("您的角色无权终结特殊流程（finishFlow=true 仅限配置允许的领导角色）。");
        }

        // 待审行集（doc 台账）：approve/partial 必读，reject 仅用于黄灯清单行号映射（失败不阻断）
        List<JsonNode> rows = List.of();
        if (task.docLedger()) {
            try {
                rows = loadPmOpinionRows(task, token, tenant);
            } catch (ReviewSupport.TaskFlowException e) {
                if (!ACTION_REJECT.equals(action)) {
                    throw new ValidationException(e.getMessage());
                }
                rows = List.of(); // 驳回不依赖行集，黄灯清单降级为空
            }
        }
        Map<String, Integer> rowNoByEntry = indexRowNos(rows);

        // 3. action 分流组装（请求体与既有 Tool 逐字节同口径）
        String toolName;
        ObjectNode body;
        String outcomeNote;
        String overallOpinion;
        List<StoredRowDecision> storedRows = List.of();
        List<KeyParamItem> keyParams = new ArrayList<>();
        String targetLabel = null;
        if (ACTION_APPROVE.equals(action)) {
            toolName = ApproveTaskTool.ACTION;
            overallOpinion = optionalText(req.overallOpinion(), DEFAULT_APPROVE_OPINION);
            boolean special = task.isSpecial();
            boolean lastInNode = true;
            if (special) {
                // 会签位置必须拿到确定结论（fail-closed）：主平台读失败按参数校验失败返回
                try {
                    lastInNode = requireLastInNode(task, token, tenant);
                } catch (ReviewSupport.TaskFlowException e) {
                    throw new ValidationException(e.getMessage());
                }
            }
            List<String> approverIds = normalizeApproverIds(req.nextApproverIds());
            List<ResolvedOpinion> pmOpinions = null;
            if (task.docLedger() && gates.pmOpinion()) {
                pmOpinions = resolvePmOpinions(rows, req.rowDecisions(), gates.obtainedPmOpinionDefault());
            } else if (hasRejectRow(req.rowDecisions())) {
                throw new ValidationException("审核通过不允许包含退回行（如需退回请改用部分通过或驳回）。");
            }

            boolean needNext = false;
            String approverNames = null;
            if (special && lastInNode) {
                boolean wantFinish = Boolean.TRUE.equals(req.finishFlow());
                if (wantFinish && approverIds != null) {
                    throw new ValidationException("finishFlow 与 nextApproverIds 不能同时指定（要么直接办结，要么交给下一级）。");
                }
                if (wantFinish) {
                    needNext = false;
                    outcomeNote = "用户明确终结：不再需要下级，通过后流程办结";
                } else if (approverIds != null) {
                    needNext = true;
                    Map<String, String> names = support.resolveUserDisplayNames(approverIds, token, tenant);
                    approverNames = String.join("、", approverIds.stream()
                            .map(id -> names.getOrDefault(id, "用户ID " + id)).toList());
                    outcomeNote = "推进到下一级「" + ApproveTaskTool.NODE_NAME + "」（会签）：" + approverNames;
                } else {
                    throw new ValidationException("特殊流程本节点末位审批通过前，请至少选择 1 位下级审批人，"
                            + "或由有权终结的角色选择「直接办结」（finishFlow=true）。");
                }
            } else if (special) {
                outcomeNote = "本节点还有其他审核人未审（会签）：通过后节点需等其余审核人全部通过才推进，"
                        + "下级安排由最后一位审核人决定";
            } else {
                outcomeNote = task.docLedger()
                        ? "实例办结，台账置「已通过」，发起人收到通过通知"
                        : "任务办结，流程按引擎规则推进";
            }

            body = support.mapper().createObjectNode();
            if (task.docLedger()) {
                body.put("ledgerId", Long.parseLong(task.ledgerId()));
                ObjectNode vars = body.putObject("variables");
                vars.put("opinion", overallOpinion);
                body.put("needNext", needNext);
                if (needNext) {
                    ArrayNode nextNodes = body.putArray("nextNodes");
                    ObjectNode node = nextNodes.addObject();
                    node.put("nodeName", ApproveTaskTool.NODE_NAME);
                    node.put("approvalStrategy", ApproveTaskTool.STRATEGY);
                    ArrayNode assigneeIds = node.putArray("assigneeIds");
                    approverIds.forEach(id -> assigneeIds.add(Long.parseLong(id)));
                }
                if (pmOpinions != null) {
                    ArrayNode opArr = body.putArray("pmOpinions");
                    for (ResolvedOpinion ro : pmOpinions) {
                        ObjectNode item = opArr.addObject();
                        item.put("entryId", Long.parseLong(ro.entryId()));
                        item.put("opinion", ro.opinion());
                    }
                    storedRows = toStoredRows(pmOpinions);
                }
            } else {
                body.put("taskId", Long.parseLong(task.taskId()));
                ObjectNode vars = body.putObject("variables");
                vars.put("opinion", overallOpinion);
                body.put("needNext", false);
            }
            keyParams.add(HitlToolHelper.kp("任务ID", task.taskId()));
            keyParams.add(kp("审核动作", "通过"));
            keyParams.add(kp("总体意见", overallOpinion));
            if (needNext) {
                keyParams.add(kp("下级审批人", approverNames));
                keyParams.add(kp("下级审批人ID", String.join("、", approverIds)));
            }
            keyParams.add(kp("影响", outcomeNote));
            appendPmOpinionKeyParams(keyParams, pmOpinions);
        } else if (ACTION_PARTIAL.equals(action)) {
            toolName = PartialApproveLedgerTool.ACTION;
            if (rows.isEmpty()) {
                throw new ValidationException("该台账没有待审条目（全部行已通过或待上传），无可用部分通过语义。请改用通过。");
            }
            PartialBuild built = buildPartial(rows, task.ledgerId(), req.rowDecisions(), req.overallOpinion(),
                    gates.obtainedPmOpinionDefault());
            body = built.body();
            overallOpinion = built.overallOpinion();
            outcomeNote = "通过 " + built.passCount() + " 条、退回 " + built.rejectCount()
                    + " 条；台账置「部分通过」，固定退回申报人补正（重提任务带部分通过标记），不走下一级审批";
            storedRows = built.storedRows();
            keyParams.add(kp("任务ID", task.taskId()));
            keyParams.add(kp("审核动作", "部分通过"));
            keyParams.add(kp("判定统计", "通过 " + built.passCount() + " 条、退回 " + built.rejectCount() + " 条"));
            keyParams.add(kp("总体意见", overallOpinion));
            keyParams.add(kp("影响", outcomeNote));
            appendPartialRowKeyParams(keyParams, rows, built.provided(), gates.obtainedPmOpinionDefault());
        } else {
            toolName = RejectTaskTool.ACTION;
            if (!StringUtils.hasText(req.overallOpinion())) {
                throw new ValidationException("驳回意见必填（申报人要靠它知道改什么）。");
            }
            overallOpinion = req.overallOpinion().trim();
            ReviewSupport.RejectTarget resolved;
            try {
                RestActionClient.ActionResult cr = restActionClient.get(
                        "/task-center/task/approve-chain",
                        ReviewSupport.query("taskId", task.taskId()), token, tenant);
                support.requireOk(cr, "查询审批链");
                resolved = support.resolveRejectTarget(
                        req.rejectTarget(), req.targetNodeName(), cr.data(), task.initiatorName());
            } catch (ReviewSupport.TaskFlowException e) {
                throw new ValidationException(e.getMessage());
            }
            targetLabel = resolved.targetLabel();
            body = support.mapper().createObjectNode();
            body.put("taskId", Long.parseLong(task.taskId()));
            body.put("opinion", overallOpinion);
            body.put("targetNodeId", Long.parseLong(resolved.targetNodeId()));
            if (task.docLedger()) {
                JsonNode header = task.ledgerHeader();
                ObjectNode vars = body.putObject("variables");
                String projectId = header.path("projectId").asText("");
                String phaseId = header.path("phaseId").asText("");
                if (!projectId.isEmpty()) {
                    vars.put("projectId", projectId);
                }
                if (!phaseId.isEmpty()) {
                    vars.put("phaseId", phaseId);
                }
                if (!task.ledgerId().isEmpty()) {
                    vars.put("ledgerId", task.ledgerId());
                }
            }
            outcomeNote = "驳回至 " + resolved.targetLabel()
                    + (task.docLedger() ? "；台账置「已驳回」，驳回意见随重提任务送达申报人"
                    : "；该节点之后的审批链被取消，目标处理人收到重新处理任务");
            keyParams.add(kp("任务ID", task.taskId()));
            keyParams.add(kp("审核动作", "驳回"));
            keyParams.add(kp("总体意见", overallOpinion));
            keyParams.add(kp("退回到", resolved.targetLabel()));
            keyParams.add(kp("驳回意见", overallOpinion));
            keyParams.add(kp("影响", outcomeNote));
        }

        // 4. 决策单创建 + 快轨标记（payloadHash 与慢轨同公式：toolName + taskId + canonical）
        String canonical = canonicalJson(body);
        String hash = decisionService.payloadHash(List.of(toolName, task.taskId(), canonical));
        String docNum = task.docLedger() ? task.ledgerHeader().path("docNumber").asText("") : "";
        String targetSummary = task.title() + (docNum.isBlank() ? "" : "（" + docNum + "）");
        String actionSummary = switch (action) {
            case ACTION_PARTIAL -> "台账部分通过「" + task.title() + "」（" + overallOpinion + "）";
            case ACTION_REJECT -> "审核驳回「" + task.title() + "」退回至" + targetLabel;
            default -> "审核通过「" + task.title() + "」（" + overallOpinion + "）";
        };
        FastTrackStoredPlan plan = new FastTrackStoredPlan(
                action, task.taskId(), task.ledgerId(), task.docLedger(), canonical, outcomeNote,
                overallOpinion, storedRows, loadYellowWarnItems(task.taskId(), rowNoByEntry),
                true, LocalDateTime.now().format(PREPARED_AT_FMT));
        CreateResult created = decisionService.createOrAutoApprove(new CreateDecisionRequest(
                convId, convId, null, null, uid,
                TYPE_PERMISSION, toolName, null, null, false,
                actionLabel(action), targetSummary, keyParams, actionSummary,
                plan, hash, null));
        DecisionEntity entity = created.entity();
        if (!decisionService.markFastTrackDirect(entity.decisionId())) {
            throw new IllegalStateException("快轨决策单标记失败: " + entity.decisionId());
        }
        log.info("[review-fast-track] 已直出 L3 终签单: decisionId={}, taskId={}, action={}, uid={}",
                entity.decisionId(), task.taskId(), action, uid);
        return decisionService.toCardPayload(entity, convId);
    }

    // ────────────────────────── 2. decide 批准后同步执行 ──────────────────────────

    /**
     * 快轨决策单批准后同步执行主平台写（由 {@link DecisionService#decide} 调用）。
     *
     * <p>事务边界：现状守卫 → verifyAndConsume → 主平台写全程不包数据库事务
     * （外部 HTTP 不进事务；决策单状态流转由 verifyAndConsume 的 CAS 保证）。</p>
     */
    public FastExecuteOutcome executeApprovedDecision(String decisionId, long currentUserId,
                                                      String currentUserName, String conversationId) {
        DecisionEntity entity = decisionService.findById(decisionId);
        if (entity == null) {
            return new FastExecuteOutcome(
                    ExecutionResult.fail(ERROR_PLAN_INVALID, "决策单不存在: " + decisionId), null);
        }
        FastTrackStoredPlan plan = parseStoredPlan(entity.payloadJson());
        if (plan == null || !StringUtils.hasText(plan.requestBodyJson())
                || !StringUtils.hasText(plan.taskId()) || !isKnownAction(plan.action())) {
            audit(conversationId, currentUserId, entity.toolName(), "execute-plan", decisionId,
                    false, "PLAN_INVALID", "执行计划缺失或无法解析");
            return new FastExecuteOutcome(
                    ExecutionResult.fail(ERROR_PLAN_INVALID, "快轨执行计划缺失或无法解析，请重新发起终签。"), null);
        }

        String token = HuaxiAuthContext.getTokenOrNull();
        Long tenant = HuaxiAuthContext.getTenantIdOrNull();
        String bizId = bizIdOf(plan);

        // 1. 现状守卫复审（漂移 → 绝不落脏写；决策单保持 APPROVED）
        ReviewSupport.ReviewTaskRef task;
        try {
            task = support.findMyReviewTask(plan.taskId(), currentUserId, token, tenant);
            support.requireApprovalTodoTask(task);
            support.requireLedgerInReview(task);
        } catch (ReviewSupport.TaskFlowException e) {
            audit(conversationId, currentUserId, entity.toolName(), "execute-plan", decisionId,
                    false, ERROR_TASK_DRIFTED, e.getMessage());
            return new FastExecuteOutcome(
                    ExecutionResult.fail(ERROR_TASK_DRIFTED, e.getMessage()), null);
        }

        // 2. 校验并消费（请求体只从 payload_json 重建；哈希按慢轨同公式重算防篡改）
        String hash = decisionService.payloadHash(
                List.of(entity.toolName(), plan.taskId(), plan.requestBodyJson()));
        DecisionModels.ConsumeOutcome consume =
                decisionService.verifyAndConsume(decisionId, currentUserId, entity.toolName(), hash);
        if (!consume.ok()) {
            audit(conversationId, currentUserId, entity.toolName(), "execute-plan", decisionId,
                    false, consume.status().name(), consume.message());
            return new FastExecuteOutcome(
                    ExecutionResult.fail(consume.status().name(), consume.message()), null);
        }

        // 3. 执行主平台写（唯一写路径，路径按动作 + 台账类型路由）
        String path = writePath(plan);
        JsonNode requestBody;
        try {
            requestBody = objectMapper.readTree(plan.requestBodyJson());
        } catch (Exception e) {
            decisionService.reopenAfterExecutionFailure(decisionId);
            audit(conversationId, currentUserId, entity.toolName(), "execute-plan", decisionId,
                    false, ERROR_PLAN_INVALID, "请求体重建失败: " + e.getMessage());
            return new FastExecuteOutcome(
                    ExecutionResult.fail(ERROR_PLAN_INVALID, "快轨请求体重建失败，请重新发起终签。"), null);
        }

        RestActionClient.ActionResult r;
        try {
            r = restActionClient.post(path, requestBody, token, tenant);
        } catch (UnknownOutcomeException uoe) {
            // 结果未知：严禁自动重试；决策单回到已签字态，拉起 VERIFY_OUTCOME 核对单（不 await）
            decisionService.reopenAfterExecutionFailure(decisionId);
            HitlCardPayload verifyCard = createVerifyOutcomeDecision(entity, uoe, plan, conversationId,
                    currentUserId, bizId);
            audit(conversationId, currentUserId, entity.toolName(), "execute-plan", decisionId,
                    false, ERROR_UNKNOWN_OUTCOME, uoe.getErrorSummary());
            log.warn("[review-fast-track] 主平台写结果未知（不重试）: decisionId={}, {} {} - {}",
                    decisionId, uoe.getMethod(), uoe.getPath(), uoe.getErrorSummary());
            return new FastExecuteOutcome(
                    ExecutionResult.fail(ERROR_UNKNOWN_OUTCOME,
                            "主平台写请求结果未知（" + uoe.getErrorSummary()
                                    + "），系统未自动重试，请按核对单前往主平台确认。"), verifyCard);
        }

        // 4. 主平台业务失败：已签字事实保留（CONSUMED → APPROVED），提示人工处理
        if (!r.success()) {
            decisionService.reopenAfterExecutionFailure(decisionId);
            audit(conversationId, currentUserId, entity.toolName(), "execute-plan", decisionId,
                    false, ERROR_PLATFORM_REJECTED, r.msg());
            return new FastExecuteOutcome(
                    ExecutionResult.fail(ERROR_PLATFORM_REJECTED,
                            "已签字但主平台执行未完成：" + r.msg() + "。请前往主平台核对后人工处理。"), null);
        }

        // 5. 成功：剩余待办数 + 下一条高优待审（四桶 P1>P2>P3>P4）
        TodoContext todo = loadTodoContext(token, tenant, plan.taskId());
        audit(conversationId, currentUserId, entity.toolName(), "execute", decisionId,
                true, null, "path=" + path);
        String message = "✅ 已提交华西主平台：" + plan.outcomeNote();
        log.info("[review-fast-track] 主平台写成功: decisionId={}, taskId={}, executor={}",
                decisionId, plan.taskId(), currentUserName);
        return new FastExecuteOutcome(
                ExecutionResult.ok(message, todo.remainingTodoCount(), todo.nextTask()), null);
    }

    // ────────────────────────── 3. 逐条意见 / 请求体组装 ──────────────────────────

    /** 部分通过构建结果 */
    private record PartialBuild(ObjectNode body, String overallOpinion, int passCount, int rejectCount,
                                List<StoredRowDecision> storedRows, Map<Integer, RowDecision> provided) {
    }

    /** 已解析的 PM 意见行（entryId 字符串承载，组装请求体时再转 Long） */
    private record ResolvedOpinion(String entryId, String category, String opinion) {
    }

    /**
     * 部分通过全量 decisions 组装（与 PartialApproveLedgerTool 完全一致）：
     * 未覆盖行默认通过、已取得行缺省字典文案、空缺/不涉及行意见必填、退回行意见必填且不得同意话术。
     */
    private PartialBuild buildPartial(List<JsonNode> rows, String ledgerId, List<RowDecision> decisions,
                                      String overallOpinion, String obtainedDefault) {
        if (decisions == null || decisions.isEmpty()) {
            throw new ValidationException("缺少逐行判定（rowDecisions 为空）。请把判定展开成逐条列表后再发起。");
        }
        Map<Integer, RowDecision> provided = new LinkedHashMap<>();
        List<String> errors = new ArrayList<>();
        for (RowDecision d : decisions) {
            if (d == null) {
                continue;
            }
            Integer idx = locateRow(rows, d, errors);
            if (idx == null) {
                continue;
            }
            if (d.pass() == null) {
                errors.add("第 " + idx + " 行（" + rows.get(idx - 1).path("category").asText() + "）：未指定 pass（true/false）");
                continue;
            }
            provided.put(idx, d);
        }
        boolean anyReject = provided.values().stream().anyMatch(d -> Boolean.FALSE.equals(d.pass()));
        if (!anyReject) {
            throw new ValidationException("部分通过至少需要 1 条退回行（当前全部为通过）。如确认全部通过请改用「通过」。");
        }

        ArrayNode arr = support.mapper().createArrayNode();
        List<String> missing = new ArrayList<>();
        List<StoredRowDecision> stored = new ArrayList<>();
        int passCount = 0;
        int rejectCount = 0;
        for (int i = 1; i <= rows.size(); i++) {
            JsonNode row = rows.get(i - 1);
            String category = row.path("category").asText("");
            int na = row.path("notApplicable").asInt(-1);
            RowDecision d = provided.get(i);
            boolean pass = d == null || !Boolean.FALSE.equals(d.pass());
            String rowOpinion = d == null || !StringUtils.hasText(d.opinion())
                    ? row.path("pmOpinion").asText("")
                    : d.opinion().trim();
            if (!pass) {
                // 退回行：意见必填，且不得是同意话术
                if (!StringUtils.hasText(rowOpinion) || isAgreePhrase(rowOpinion, obtainedDefault)) {
                    errors.add("第 " + i + " 行：" + category
                            + "——不通过行的意见必填，且不能用同意话术（要说清退回原因、要改什么）");
                    continue;
                }
                rejectCount++;
            } else {
                if (!StringUtils.hasText(rowOpinion)) {
                    if (na == 0) {
                        rowOpinion = obtainedDefault;
                    } else {
                        missing.add("第 " + i + " 行：" + category + "（" + DocLabels.notApplicable(na)
                                + "）按通过处理但缺 PM 意见（空缺/不涉及行必须说明）");
                        continue;
                    }
                }
                passCount++;
            }
            String entryId = row.path("entryId").asText("");
            Long entryIdLong = ReviewSupport.parseLong(entryId);
            if (entryIdLong == null) {
                errors.add("第 " + i + " 行 entryId 非法：[" + entryId + "]");
                continue;
            }
            ObjectNode item = arr.addObject();
            item.put("entryId", entryIdLong);
            item.put("pass", pass);
            item.put("opinion", rowOpinion);
            stored.add(new StoredRowDecision(i, entryId, pass, rowOpinion));
        }
        if (!errors.isEmpty() || !missing.isEmpty()) {
            throw new ValidationException(validationMessage(errors, missing));
        }

        ObjectNode body = support.mapper().createObjectNode();
        body.put("ledgerId", Long.parseLong(ledgerId));
        ObjectNode vars = body.putObject("variables");
        vars.put("opinion", optionalText(overallOpinion, DEFAULT_PARTIAL_OPINION));
        body.set("decisions", arr);
        return new PartialBuild(body, optionalText(overallOpinion, DEFAULT_PARTIAL_OPINION),
                passCount, rejectCount, List.copyOf(stored), provided);
    }

    /**
     * PM 逐条意见解析（approve 全量覆盖，与 ApproveTaskTool.resolvePmOpinions 同口径）：
     * 显式意见 &gt; 行上已有意见 &gt; 已取得行字典缺省；空缺/不涉及行必填。
     */
    private List<ResolvedOpinion> resolvePmOpinions(List<JsonNode> rows, List<RowDecision> specs,
                                                    String obtainedDefault) {
        if (hasRejectRow(specs)) {
            throw new ValidationException("审核通过不允许包含退回行（如需退回请改用部分通过或驳回）。");
        }
        Map<Integer, String> provided = new LinkedHashMap<>();
        List<String> errors = new ArrayList<>();
        if (specs != null) {
            for (RowDecision s : specs) {
                if (s == null) {
                    continue;
                }
                Integer idx = locateRow(rows, s, errors);
                if (idx == null) {
                    continue;
                }
                if (!StringUtils.hasText(s.opinion())) {
                    errors.add("第 " + idx + " 行（" + rows.get(idx - 1).path("category").asText() + "）：意见为空");
                    continue;
                }
                provided.put(idx, s.opinion().trim());
            }
        }
        List<ResolvedOpinion> out = new ArrayList<>();
        List<String> missing = new ArrayList<>();
        for (int i = 1; i <= rows.size(); i++) {
            JsonNode row = rows.get(i - 1);
            String category = row.path("category").asText("");
            int na = row.path("notApplicable").asInt(-1);
            String opinion = provided.get(i);
            if (!StringUtils.hasText(opinion)) {
                opinion = row.path("pmOpinion").asText("");
            }
            if (!StringUtils.hasText(opinion)) {
                if (na == 0) {
                    opinion = obtainedDefault;
                } else {
                    missing.add("第 " + i + " 行：" + category + "（" + DocLabels.notApplicable(na)
                            + "）缺 PM 意见");
                    continue;
                }
            }
            out.add(new ResolvedOpinion(row.path("entryId").asText(""), category, opinion));
        }
        if (!errors.isEmpty() || !missing.isEmpty()) {
            throw new ValidationException(validationMessage(errors, missing));
        }
        for (ResolvedOpinion ro : out) {
            if (ReviewSupport.parseLong(ro.entryId()) == null) {
                throw new ValidationException("待审条目 entryId 非法：[" + ro.entryId() + "]");
            }
        }
        return out;
    }

    private static String validationMessage(List<String> errors, List<String> missing) {
        StringBuilder sb = new StringBuilder("逐行判定校验未通过：\n");
        for (String e : errors) {
            sb.append("- ").append(e).append('\n');
        }
        for (String m : missing) {
            sb.append("- ").append(m).append('\n');
        }
        sb.append("请补齐后重新发起终签（rowNo 对应体检单条目表序号）。");
        return sb.toString();
    }

    // ────────────────────────── 4. 辅助 ──────────────────────────

    private String normalizeAction(String action) {
        String v = action == null ? "" : action.trim().toLowerCase(Locale.ROOT);
        if (isKnownAction(v)) {
            return v;
        }
        throw new ValidationException("action 取值不合法（仅支持 approve/partial/reject）。");
    }

    private static boolean isKnownAction(String action) {
        return ACTION_APPROVE.equals(action) || ACTION_PARTIAL.equals(action) || ACTION_REJECT.equals(action);
    }

    private static String actionLabel(String action) {
        return switch (action) {
            case ACTION_PARTIAL -> "部分通过 (" + PartialApproveLedgerTool.ACTION + ")";
            case ACTION_REJECT -> "审核驳回 (" + RejectTaskTool.ACTION + ")";
            default -> "审核通过 (" + ApproveTaskTool.ACTION + ")";
        };
    }

    private static String optionalText(String value, String fallback) {
        return StringUtils.hasText(value) ? value.trim() : fallback;
    }

    private static boolean hasRejectRow(List<RowDecision> rows) {
        return rows != null && rows.stream().anyMatch(d -> d != null && Boolean.FALSE.equals(d.pass()));
    }

    /** 同意话术判定（退回行不得复用：纯"通过/同意"及字典默认文案） */
    private static boolean isAgreePhrase(String opinion, String obtainedDefault) {
        String v = opinion == null ? "" : opinion.trim();
        if (v.isEmpty()) {
            return false;
        }
        if (obtainedDefault != null && v.equals(obtainedDefault.trim())) {
            return true;
        }
        return AGREE_PHRASES.contains(v);
    }

    /** 审核人 ID 规整：去空白、剔除空串；含非法（非数字）ID → 400（防幻觉 ID 落库） */
    private List<String> normalizeApproverIds(List<String> ids) {
        if (ids == null || ids.isEmpty()) {
            return null;
        }
        List<String> out = new ArrayList<>();
        for (String id : ids) {
            if (!StringUtils.hasText(id)) {
                continue;
            }
            String v = id.trim();
            if (ReviewSupport.parseLong(v) == null) {
                throw new ValidationException("下级审批人 ID 非法：" + v);
            }
            out.add(v);
        }
        return out.isEmpty() ? null : out;
    }

    /** 会签位置（approve-check，fail-closed：特殊流程选下级不能靠猜） */
    private boolean requireLastInNode(ReviewSupport.ReviewTaskRef task, String token, Long tenant) {
        RestActionClient.ActionResult r = restActionClient.get(
                "/task-center/task/approve-check",
                ReviewSupport.query("taskId", task.taskId()), token, tenant);
        support.requireOk(r, "审批前检查（会签位置）");
        return r.data().path("isLastInNode").asBoolean(true);
    }

    private List<JsonNode> loadPmOpinionRows(ReviewSupport.ReviewTaskRef task, String token, Long tenant) {
        RestActionClient.ActionResult r = restActionClient.get(
                "/doc/ledger-process/pm-opinion/list",
                ReviewSupport.query("ledgerId", task.ledgerId()), token, tenant);
        support.requireOk(r, "查询待审条目");
        List<JsonNode> rows = new ArrayList<>();
        r.data().path("rows").forEach(rows::add);
        return rows;
    }

    private Map<String, Integer> indexRowNos(List<JsonNode> rows) {
        Map<String, Integer> rowNos = new LinkedHashMap<>();
        int index = 0;
        for (JsonNode row : rows) {
            index++;
            String key = entryKey(row);
            if (!key.isBlank()) {
                rowNos.putIfAbsent(key, index);
            }
        }
        return rowNos;
    }

    /** rowNo（1-based）优先、entryId 兜底定位；失败写入 errors 并返回 null */
    private Integer locateRow(List<JsonNode> rows, RowDecision spec, List<String> errors) {
        if (spec.rowNo() != null) {
            int no = spec.rowNo();
            if (no < 1 || no > rows.size()) {
                errors.add("rowNo=" + no + " 超出条目范围（1~" + rows.size() + "）");
                return null;
            }
            return no;
        }
        String entryId = spec.entryId() == null ? "" : spec.entryId().trim();
        if (entryId.isEmpty()) {
            errors.add("一条判定既无 rowNo 也无 entryId，无法定位");
            return null;
        }
        for (int i = 1; i <= rows.size(); i++) {
            if (entryId.equals(entryKey(rows.get(i - 1)))) {
                return i;
            }
        }
        errors.add("entryId=" + entryId + " 不在待审条目中");
        return null;
    }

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

    /** 部分通过总体意见透出（简化版 appendRowDecisionKeyParams，超 20 行折叠） */
    private static void appendPartialRowKeyParams(List<KeyParamItem> kps, List<JsonNode> rows,
                                                  Map<Integer, RowDecision> provided, String obtainedDefault) {
        int cap = Math.min(rows.size(), KEY_PARAM_ROW_CAP);
        for (int i = 1; i <= cap; i++) {
            JsonNode row = rows.get(i - 1);
            RowDecision s = provided.get(i);
            boolean pass = s == null || !Boolean.FALSE.equals(s.pass());
            String opinion = s != null && StringUtils.hasText(s.opinion())
                    ? s.opinion().trim() : row.path("pmOpinion").asText("");
            if (!StringUtils.hasText(opinion) && pass && row.path("notApplicable").asInt(-1) == 0) {
                opinion = obtainedDefault + "（默认）";
            }
            kps.add(kp((pass ? "通过" : "退回") + "·第" + i + "行 " + row.path("category").asText(""),
                    StringUtils.hasText(opinion) ? opinion : "—"));
        }
        if (rows.size() > cap) {
            kps.add(kp("其余行", "另有 " + (rows.size() - cap) + " 行按通过处理"));
        }
    }

    /** PM 意见透出（简化版 appendPmOpinionKeyParams，超 20 行折叠） */
    private static void appendPmOpinionKeyParams(List<KeyParamItem> kps, List<ResolvedOpinion> opinions) {
        if (opinions == null || opinions.isEmpty()) {
            return;
        }
        int cap = Math.min(opinions.size(), KEY_PARAM_ROW_CAP);
        for (int i = 0; i < cap; i++) {
            ResolvedOpinion ro = opinions.get(i);
            kps.add(kp("PM意见·第" + (i + 1) + "行 " + ro.category(), ro.opinion()));
        }
        if (opinions.size() > cap) {
            kps.add(kp("PM意见（其余）", "另有 " + (opinions.size() - cap) + " 行按默认文案通过"));
        }
    }

    private static List<StoredRowDecision> toStoredRows(List<ResolvedOpinion> opinions) {
        List<StoredRowDecision> out = new ArrayList<>(opinions.size());
        for (int i = 0; i < opinions.size(); i++) {
            ResolvedOpinion ro = opinions.get(i);
            out.add(new StoredRowDecision(i + 1, ro.entryId(), true, ro.opinion()));
        }
        return List.copyOf(out);
    }

    /** 黄灯合规清单：涉密 / 印章降级 / 解析降级（status=DEGRADED）；读取失败静默空数组 */
    private List<YellowWarnItem> loadYellowWarnItems(String taskId, Map<String, Integer> rowNoByEntry) {
        try {
            Optional<PrecheckSummaryRecord> summary = cacheStore.findSummary(taskId);
            if (summary.isEmpty()) {
                return List.of();
            }
            List<Long> ids = parseIds(summary.get().getEntryCacheIdsJson());
            if (ids.isEmpty()) {
                return List.of();
            }
            List<PrecheckEntryResult> entries = cacheStore.findEntriesByIds(ids);
            List<YellowWarnItem> items = new ArrayList<>();
            for (PrecheckEntryResult entry : entries) {
                List<String> reasons = new ArrayList<>();
                JsonNode seal = parseTree(entry.getSealResultJson());
                boolean confidential = "CONFIDENTIAL".equalsIgnoreCase(entry.getDocMode() == null ? "" : entry.getDocMode())
                        || (seal != null && seal.path("confidential").asBoolean(false));
                if (confidential) {
                    reasons.add("涉密条目（需人工抽查）");
                }
                if (seal != null && seal.path("degraded").asBoolean(false)) {
                    reasons.add("印章识别降级");
                }
                if ("DEGRADED".equalsIgnoreCase(entry.getStatus() == null ? "" : entry.getStatus())) {
                    reasons.add("原件解析降级（解析失败，需人工核对）");
                }
                if (reasons.isEmpty()) {
                    continue;
                }
                String entryId = entry.getEntryId() == null ? "" : entry.getEntryId();
                items.add(new YellowWarnItem(rowNoByEntry.getOrDefault(entryId, 0),
                        entry.getCategoryName() == null ? "" : entry.getCategoryName(),
                        String.join("；", reasons)));
            }
            return List.copyOf(items);
        } catch (Exception e) {
            log.debug("[review-fast-track] 黄灯条目读取失败（降级为空）: taskId={}, err={}", taskId, e.getMessage());
            return List.of();
        }
    }

    private List<Long> parseIds(String json) {
        if (!StringUtils.hasText(json)) {
            return List.of();
        }
        JsonNode arr = parseTree(json);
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
    }

    private JsonNode parseTree(String json) {
        if (!StringUtils.hasText(json)) {
            return null;
        }
        try {
            return objectMapper.readTree(json);
        } catch (Exception e) {
            return null;
        }
    }

    private String canonicalJson(ObjectNode body) {
        try {
            return CANONICAL_MAPPER.writeValueAsString(body);
        } catch (Exception e) {
            return body.toString();
        }
    }

    private FastTrackStoredPlan parseStoredPlan(String payloadJson) {
        if (!StringUtils.hasText(payloadJson)) {
            return null;
        }
        try {
            return objectMapper.readValue(payloadJson, FastTrackStoredPlan.class);
        } catch (Exception e) {
            log.warn("[review-fast-track] 执行计划反序列化失败: {}", e.getMessage());
            return null;
        }
    }

    /** 写路径路由：与既有 Tool 的 docLedger 分流完全一致 */
    private static String writePath(FastTrackStoredPlan plan) {
        return switch (plan.action()) {
            case ACTION_PARTIAL -> "/doc/ledger-process/partial-approve";
            case ACTION_REJECT -> "/task-center/task/reject";
            default -> plan.docLedger() ? "/doc/ledger-process/approve" : "/task-center/task/approve";
        };
    }

    private static String bizIdOf(FastTrackStoredPlan plan) {
        String title = plan.ledgerId() == null ? "" : plan.ledgerId();
        return plan.docLedger() && !title.isBlank() ? "台账" + title : "task:" + plan.taskId();
    }

    /** 剩余待办数 + 下一条高优待审（P1&gt;P2&gt;P3&gt;P4；采集失败降级为 null/0） */
    private record TodoContext(int remainingTodoCount, NextTask nextTask) {
    }

    private TodoContext loadTodoContext(String token, Long tenant, String excludeTaskId) {
        try {
            ListReviewTasksTool.TodoSnapshot snapshot = listReviewTasksTool.collectTodoSnapshot("", token, tenant);
            List<String> order = List.of("P1_RESUBMIT", "P2_OVERDUE", "P3_SPECIAL", "P4_NORMAL");
            List<ListReviewTasksTool.TodoItemBrief> candidates = snapshot.items().stream()
                    .filter(it -> "approval".equals(it.nodeType()))
                    .filter(it -> !it.taskId().equals(excludeTaskId))
                    .toList();
            NextTask next = null;
            for (String bucket : order) {
                Optional<ListReviewTasksTool.TodoItemBrief> hit = candidates.stream()
                        .filter(it -> bucket.equals(it.bucketCode()))
                        .findFirst();
                if (hit.isPresent()) {
                    ListReviewTasksTool.TodoItemBrief it = hit.get();
                    next = new NextTask(it.taskId(), it.title(), it.coverBrief());
                    break;
                }
            }
            return new TodoContext(candidates.size(), next);
        } catch (Exception e) {
            log.debug("[review-fast-track] 剩余待办采集失败（降级为空）: {}", e.getMessage());
            return new TodoContext(0, null);
        }
    }

    /** 结果未知核对单（结构对齐 HitlToolHelper.executeWithVerifyOutcome，但不 await） */
    private HitlCardPayload createVerifyOutcomeDecision(DecisionEntity origin, UnknownOutcomeException uoe,
                                                        FastTrackStoredPlan plan, String conversationId,
                                                        long uid, String bizId) {
        String actionLabel = actionLabel(plan.action());
        Map<String, Object> rawPayload = new LinkedHashMap<>();
        rawPayload.put("bizId", bizId);
        rawPayload.put("actionLabel", actionLabel);
        rawPayload.put("requestTime", uoe.getRequestTime());
        rawPayload.put("errorSummary", uoe.getErrorSummary());
        rawPayload.put("platformUrl", platformUrl);
        rawPayload.put("method", uoe.getMethod());
        rawPayload.put("path", uoe.getPath());
        List<KeyParamItem> kps = List.of(
                HitlToolHelper.kp("业务单号", bizId),
                HitlToolHelper.kp("请求时间", uoe.getRequestTime()),
                HitlToolHelper.kp("错误摘要", uoe.getErrorSummary()));
        String hash = decisionService.payloadHash(rawPayload);
        CreateResult created = decisionService.createOrAutoApprove(new CreateDecisionRequest(
                conversationId, conversationId, null, null, uid,
                TYPE_VERIFY_OUTCOME, origin.toolName(), null, null, false,
                actionLabel, bizId, kps,
                "「" + actionLabel + "」网络超时结果未知，请前往主平台核对（" + bizId + "）",
                rawPayload, hash, null));
        return decisionService.toCardPayload(created.entity(), conversationId);
    }

    private void audit(String conversationId, Long uid, String toolName, String action,
                       String decisionId, boolean success, String error, String detail) {
        auditLogger.log(ActionAuditLogger.entry()
                .conversationId(conversationId).userId(uid)
                .tool("fast-track:" + toolName).action(action)
                .businessObject("decision:" + decisionId)
                .decisionId(decisionId)
                .success(success)
                .errorMessage(success ? null : error)
                .detail(success ? detail : null)
                .build());
    }

    private static KeyParamItem kp(String label, String value) {
        return HitlToolHelper.kp(label, value);
    }
}
