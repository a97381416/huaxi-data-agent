package com.llmetor.dataagent.dataagent.action.fill;

import com.fasterxml.jackson.databind.node.ObjectNode;
import com.llmetor.dataagent.auth.HuaxiAuthContext;
import com.llmetor.dataagent.dataagent.action.FunctionPermissionChecker;
import com.llmetor.dataagent.dataagent.hitl.DecisionAwaitRegistry;
import com.llmetor.dataagent.dataagent.hitl.DecisionModels.*;
import com.llmetor.dataagent.dataagent.hitl.DecisionService;
import com.llmetor.dataagent.dataagent.hitl.HitlToolHelper;
import com.llmetor.miniagentx.agent.ToolExecutionContext;
import com.llmetor.miniagentx.interrupt.HitlParkException;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.ai.tool.annotation.Tool;
import org.springframework.ai.tool.annotation.ToolParam;
import org.springframework.stereotype.Component;
import org.springframework.util.StringUtils;

import java.util.List;
import java.util.Map;

import static com.llmetor.dataagent.dataagent.hitl.DecisionModels.*;

/**
 * 资料填报向导工具 2：节点选择卡（{@code FILL_NODE}）与类别表单卡（{@code FILL_FORM}）统一入口。
 *
 * <ul>
 *   <li>不传 {@code nodeId}：挂起 {@code FILL_NODE} 持久节点卡（分组单选/进度展示/推荐下一节点/去提交审核）；</li>
 *   <li>传入 {@code nodeId}：挂起 {@code FILL_FORM} 类别表单卡（字段联动/上传匹配/直写入库）。</li>
 * </ul>
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class OpenFillFormTool {

    public static final String TOOL_NAME = "open_fill_form";

    private final FunctionPermissionChecker permissionChecker;
    private final FillWizardService fillWizardService;
    private final FillNodeSelectionCache nodeSelectionCache;
    private final DecisionService decisionService;

    @Tool(name = TOOL_NAME,
            description = "打开资料填报节点卡或单节点类别表单卡。" +
                    "不传 nodeId → 弹出持久节点选择卡（展示必填/选填/已完成分组与推荐下一节点）；" +
                    "传入 nodeId（或节点名称/编码）→ 弹出该节点的类别填报表单卡（用户填写/上传后直接点击暂存落库）。" +
                    "注意：表单暂存完成后必须再次不传 nodeId 调用本工具刷新节点卡进度。")
    public String openFillForm(
            @ToolParam(description = "项目 ID（或名称/编码，优先传 19 位 ID）", required = true) String projectId,
            @ToolParam(description = "二级子阶段 ID（或名称/编码，优先传 19 位 ID）", required = true) String subStageId,
            @ToolParam(description = "可选：文件节点 ID（或名称/编码）；不传=打开节点选择卡，传=打开该节点的类别表单卡", required = false) String nodeId,
            @ToolParam(description = "用户身份标识，由框架自动注入真实值", required = false) String userId,
            @ToolParam(description = "访问令牌，由框架自动注入真实值", required = false) String token,
            @ToolParam(description = "租户标识，由框架自动注入真实值", required = false) String tenantId,
            @ToolParam(description = "会话标识，由框架自动注入真实值", required = false) String conversationId) {

        Long uid = FillContextSupport.parseUserId(userId);
        if (uid == null) {
            uid = HuaxiAuthContext.getCurrentUserIdOrNull();
        }
        if (uid == null) {
            return "❌ 未获取到当前用户身份，请让用户重新登录后再试。";
        }
        Long tenant = FillContextSupport.parseLong(tenantId);

        String denied = permissionChecker.checkPermission(uid, ListFillNodesTool.PERMISSION);
        if (denied != null) {
            return denied;
        }

        // 慢路径恢复重放短路
        String resumeDecId = ToolExecutionContext.currentResumeDecisionId();
        DecisionEntity existingResume = StringUtils.hasText(resumeDecId) ? decisionService.findById(resumeDecId) : null;
        if (existingResume != null && existingResume.ownerUserId() == uid
                && (TYPE_FILL_NODE.equals(existingResume.type()) || TYPE_FILL_FORM.equals(existingResume.type()))) {
            return handleResumedEntity(existingResume);
        }

        try {
            FillContextSupport.FillContext ctx = fillWizardService.loadFillContext(projectId, subStageId, token, tenant);
            FillContextSupport.LedgerView ledger = ctx.ledger();
            if (ledger != null && ledger.status() != 0) {
                return blockedMessage(ctx, ledger.status());
            }

            decisionService.supersedePendingFillWizard(conversationId, uid);

            boolean openFormMode = StringUtils.hasText(nodeId);
            if (!openFormMode) {
                return runNodeCard(ctx, uid, conversationId);
            }
            ObjectNode targetNode = FillContextSupport.resolveNode(ctx.nodes(), nodeId.trim());
            nodeSelectionCache.put(conversationId, ctx.project().projectId(), ctx.phase().phaseId(),
                    targetNode.path("nodeId").asText(""), targetNode.path("nodeName").asText(""));
            return runFormCard(ctx, targetNode, uid, conversationId);
        } catch (FillContextSupport.TaskFlowException e) {
            return e.getMessage();
        }
    }

    private String runNodeCard(FillContextSupport.FillContext ctx, long uid, String conversationId) {
        Map<String, Object> payload = fillWizardService.buildNodeCardData(ctx);
        String summary = ctx.project().projectName() + " · " + ctx.phase().phaseName() + "（请选择填报节点）";
        String hash = decisionService.payloadHash(payload);

        CreateResult created = decisionService.createOrAutoApprove(new CreateDecisionRequest(
                conversationId, conversationId, null, null, uid,
                TYPE_FILL_NODE, TOOL_NAME, null, null, false,
                "选择填报节点", ctx.phase().phaseName(),
                List.of(HitlToolHelper.kp("项目", ctx.project().projectName()),
                        HitlToolHelper.kp("子阶段", ctx.phase().phaseName())),
                summary, payload, hash, null));

        DecisionEntity entity = created.entity();
        if (!STATUS_PENDING.equals(entity.status())) {
            return handleResumedEntity(entity);
        }

        String decId = entity.decisionId();
        DecisionAwaitRegistry.AwaitResult res = decisionService.awaitDecision(decId, true);
        return switch (res.state()) {
            case ANSWERED -> {
                DecisionEntity updated = decisionService.findById(decId);
                decisionService.emitResolved(updated != null ? updated : entity);
                yield formatNodeAnswered(updated != null ? updated : entity);
            }
            case ABORTED -> {
                DecisionEntity updated = decisionService.findById(decId);
                decisionService.emitResolved(updated != null ? updated : entity);
                yield "⏹️ 用户在节点卡点击了「先到这里」，请简短总结当前填报情况并告知随时可继续。";
            }
            case PARKED -> throw new HitlParkException(decId, "等待用户在节点卡选择操作超时，已转入后台挂起");
            case EXPIRED, SUPERSEDED -> {
                DecisionEntity updated = decisionService.findById(decId);
                decisionService.emitWithdrawn(updated != null ? updated : entity);
                yield "⏹️ 该节点选择卡已过期或被新对话取代。";
            }
            default -> "⏹️ 节点选择卡状态已变更。";
        };
    }

    private String runFormCard(FillContextSupport.FillContext ctx, ObjectNode targetNode,
                               long uid, String conversationId) {
        Map<String, Object> payload = fillWizardService.buildFormCardData(ctx, targetNode);
        String nodeName = targetNode.path("nodeName").asText("");
        String summary = "填报「" + nodeName + "」（" + ctx.project().projectName() + " / " + ctx.phase().phaseName() + "）";
        String hash = decisionService.payloadHash(payload);

        CreateResult created = decisionService.createOrAutoApprove(new CreateDecisionRequest(
                conversationId, conversationId, null, null, uid,
                TYPE_FILL_FORM, TOOL_NAME, null, null, false,
                "资料节点填报", nodeName,
                List.of(HitlToolHelper.kp("项目", ctx.project().projectName()),
                        HitlToolHelper.kp("子阶段", ctx.phase().phaseName()),
                        HitlToolHelper.kp("节点", nodeName)),
                summary, payload, hash, null));

        DecisionEntity entity = created.entity();
        if (!STATUS_PENDING.equals(entity.status())) {
            return handleResumedEntity(entity);
        }

        String decId = entity.decisionId();
        DecisionAwaitRegistry.AwaitResult res = decisionService.awaitDecision(decId, true);
        return switch (res.state()) {
            case ANSWERED -> {
                DecisionEntity updated = decisionService.findById(decId);
                decisionService.emitResolved(updated != null ? updated : entity);
                yield formatFormSubmitted(updated != null ? updated : entity);
            }
            case ABORTED -> {
                DecisionEntity updated = decisionService.findById(decId);
                decisionService.emitResolved(updated != null ? updated : entity);
                yield formatFormCancelled(ctx);
            }
            case PARKED -> throw new HitlParkException(decId, "等待用户在表单卡完成填报超时，已转入后台挂起");
            case EXPIRED, SUPERSEDED -> {
                DecisionEntity updated = decisionService.findById(decId);
                decisionService.emitWithdrawn(updated != null ? updated : entity);
                yield "⏹️ 该填报表单卡已过期或被新对话取代。";
            }
            default -> "⏹️ 填报表单卡状态已变更。";
        };
    }

    private String handleResumedEntity(DecisionEntity entity) {
        if (STATUS_ANSWERED.equals(entity.status())) {
            decisionService.emitResolved(entity);
            return TYPE_FILL_NODE.equals(entity.type())
                    ? formatNodeAnswered(entity)
                    : formatFormSubmitted(entity);
        }
        if (STATUS_ABORTED.equals(entity.status())) {
            decisionService.emitResolved(entity);
            return TYPE_FILL_NODE.equals(entity.type())
                    ? "⏹️ 用户在节点卡点击了「先到这里」，请简短总结当前填报情况并告知随时可继续。"
                    : "⏹️ 用户取消了当前节点表单填报，请简短回应并调用 open_fill_form 返回节点选择卡（不要传 nodeId）。";
        }
        if (STATUS_EXPIRED.equals(entity.status()) || STATUS_SUPERSEDED.equals(entity.status())) {
            decisionService.emitWithdrawn(entity);
            return "⏹️ 该填报卡片已过期或被新对话取代。";
        }
        throw new HitlParkException(entity.decisionId(), "等待用户完成填报操作");
    }

    private static String formatNodeAnswered(DecisionEntity entity) {
        String opt = entity.decisionOption();
        if (OPTION_CHANGE_LOCATOR.equals(opt)) {
            return "🔄 用户点击了「更换项目/阶段」。请立即调用 open_fill_locator() 重新定位项目与阶段。";
        }
        if (OPTION_SUBMIT_REVIEW_INTENT.equals(opt)) {
            return "🚀 用户已点击「去提交审核」：\n" + safeJson(entity.answerJson())
                    + "\n请按第 7 步提审流程调用 listReviewOptions 查询审核人并收集提交说明。";
        }
        return "✅ 用户在节点卡选定了节点：\n" + safeJson(entity.answerJson())
                + "\n请立即调用 open_fill_form(projectId=..., subStageId=..., nodeId=...) 打开该节点的表单卡。";
    }

    private static String formatFormSubmitted(DecisionEntity entity) {
        return "✅ 用户已在表单卡完成暂存并直接入库：\n" + safeJson(entity.answerJson())
                + "\n请向用户输出简短暂存小结（包含批次号、暂存概况与任何 warnings 提醒），"
                + "然后立即调用 open_fill_form(projectId=..., subStageId=...) 刷新节点选择卡（不要传 nodeId）。";
    }

    private static String formatFormCancelled(FillContextSupport.FillContext ctx) {
        return "⏹️ 用户取消了当前节点表单填报。请简短回应并立即调用 open_fill_form(projectId=\""
                + ctx.project().projectId() + "\", subStageId=\"" + ctx.phase().phaseId()
                + "\") 返回节点选择卡（不要传 nodeId）。";
    }

    private static String blockedMessage(FillContextSupport.FillContext ctx, int status) {
        FillContextSupport.LedgerView ledger = ctx.ledger();
        StringBuilder sb = new StringBuilder("⚠️ 台账 ").append(ledger.docNumber())
                .append("（").append(ctx.phase().phaseName()).append("）当前状态为「")
                .append(FillLabels.ledgerStatus(status)).append("」，");
        switch (status) {
            case 1 -> sb.append("正在审批中，不能填报或修改。");
            case 2 -> sb.append("已全部通过，仅可只读查看。");
            case 3, 4 -> sb.append("处于驳回/部分通过状态，请引导用户切换至驳回重提流程（declarant-workflow）办理。");
            default -> sb.append("暂不支持在本入口操作。");
        }
        return sb.toString();
    }

    private static String safeJson(String json) {
        return StringUtils.hasText(json) ? json : "{}";
    }
}
