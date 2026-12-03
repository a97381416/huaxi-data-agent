package com.llmetor.dataagent.dataagent.action.fill;

import com.llmetor.dataagent.auth.HuaxiAuthContext;
import com.llmetor.dataagent.dataagent.action.FunctionPermissionChecker;
import com.llmetor.dataagent.dataagent.action.fill.FillEntityResolver.Resolution;
import com.llmetor.dataagent.dataagent.action.fill.FillEntityResolver.ResolveStep;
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

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static com.llmetor.dataagent.dataagent.hitl.DecisionModels.*;

/**
 * 资料填报向导工具 1：三步联动定位卡（{@code open_fill_locator}）。
 *
 * <p>三要素全唯一命中时跳过弹卡，直接返回已定位 ID 衔接 {@code open_fill_form}；
 * 缺省或歧义时挂起 {@code FILL_LOCATOR} 卡片，由前端直调 {@code /api/fill/locator/*} 完成联动选择。
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class OpenFillLocatorTool {

    public static final String TOOL_NAME = "open_fill_locator";

    private final FunctionPermissionChecker permissionChecker;
    private final FillEntityResolver entityResolver;
    private final FillWizardService fillWizardService;
    private final DecisionService decisionService;

    @Tool(name = TOOL_NAME,
            description = "打开资料填报三步定位卡（选草稿或选项目 → 一级阶段 → 二级子阶段）。" +
                    "当用户说「我要填报资料」「继续填草稿」或项目/阶段/子阶段缺失或有歧义时调用。" +
                    "若传入的 project/phase/subStage 全部唯一命中，将跳过定位卡直接返回 ID 供 open_fill_form 使用。")
    public String openFillLocator(
            @ToolParam(description = "可选：项目名称/编码/ID", required = false) String project,
            @ToolParam(description = "可选：一级阶段名称/编码/ID", required = false) String phase,
            @ToolParam(description = "可选：二级子阶段名称/编码/ID", required = false) String subStage,
            @ToolParam(description = "可选：是否优先展示继续草稿页签（用户明确说继续草稿时传 true）", required = false) Boolean preferDrafts,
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

        // 慢路径恢复重放时跳过重复解析与建单
        String resumeDecId = ToolExecutionContext.currentResumeDecisionId();
        DecisionEntity existingResume = StringUtils.hasText(resumeDecId) ? decisionService.findById(resumeDecId) : null;
        if (existingResume != null && TYPE_FILL_LOCATOR.equals(existingResume.type())
                && existingResume.ownerUserId() == uid) {
            return handleResumedEntity(existingResume);
        }

        try {
            Resolution res = entityResolver.resolve(project, phase, subStage, token, tenant);
            if (res.step() == ResolveStep.SKIP_CARD && res.project() != null && res.subStage() != null) {
                return "✅ 三要素已唯一命中（跳过定位卡）：\n"
                        + "- 项目：" + res.project().projectName() + "（projectId=" + res.project().projectId() + "）\n"
                        + "- 阶段：" + (res.phase() != null ? res.phase().phaseName() : res.subStage().majorPhaseName()) + "\n"
                        + "- 子阶段：" + res.subStage().phaseName() + "（subStageId=" + res.subStage().subStageId() + "）\n"
                        + "请立即调用 open_fill_form(projectId=\"" + res.project().projectId()
                        + "\", subStageId=\"" + res.subStage().subStageId() + "\") 打开节点选择卡。";
            }

            decisionService.supersedePendingFillWizard(conversationId, uid);

            Map<String, Object> rawPayload = new LinkedHashMap<>();
            rawPayload.put("initialStep", res.step().name());
            boolean noProjectHint = !StringUtils.hasText(project);
            rawPayload.put("preferDrafts", Boolean.TRUE.equals(preferDrafts) || noProjectHint);
            if (StringUtils.hasText(res.hintMessage())) {
                rawPayload.put("hintMessage", res.hintMessage());
            }
            if (res.project() != null) {
                rawPayload.put("preselectedProject", res.project());
            }
            if (res.phase() != null) {
                rawPayload.put("preselectedPhase", res.phase());
            }
            if (res.projectCandidates() != null && !res.projectCandidates().isEmpty()) {
                rawPayload.put("projectCandidates", res.projectCandidates());
            }
            if (res.phaseCandidates() != null && !res.phaseCandidates().isEmpty()) {
                rawPayload.put("phaseCandidates", res.phaseCandidates());
            }
            if (res.subStageCandidates() != null && !res.subStageCandidates().isEmpty()) {
                rawPayload.put("subStageCandidates", res.subStageCandidates());
            }
            // 首步空白时预拉草稿+项目摘要供卡片首屏直接呈现（减少闪烁）
            if (noProjectHint) {
                Map<String, Object> initData = fillWizardService.listLocatorProjects(token, tenant, true);
                rawPayload.put("initialProjects", initData.get("projects"));
                rawPayload.put("initialDrafts", initData.get("drafts"));
            }

            String summary = res.project() != null
                    ? "请为「" + res.project().projectName() + "」选择填报阶段"
                    : "请选择要填报的项目、阶段与子阶段";
            String hash = decisionService.payloadHash(rawPayload);
            CreateResult created = decisionService.createOrAutoApprove(new CreateDecisionRequest(
                    conversationId, conversationId, null, null, uid,
                    TYPE_FILL_LOCATOR, TOOL_NAME, null, null, false,
                    "填报定位", summary,
                    List.of(HitlToolHelper.kp("定位步骤", res.step().name())),
                    summary, rawPayload, hash, null));

            DecisionEntity entity = created.entity();
            String decId = entity.decisionId();
            if (!STATUS_PENDING.equals(entity.status())) {
                return handleResumedEntity(entity);
            }

            DecisionAwaitRegistry.AwaitResult awaitRes = decisionService.awaitDecision(decId, true);
            return switch (awaitRes.state()) {
                case ANSWERED -> {
                    DecisionEntity updated = decisionService.findById(decId);
                    decisionService.emitResolved(updated != null ? updated : entity);
                    yield formatConfirmedResult(updated != null ? updated.answerJson() : awaitRes.answerJson());
                }
                case ABORTED -> {
                    DecisionEntity updated = decisionService.findById(decId);
                    decisionService.emitResolved(updated != null ? updated : entity);
                    yield "⏹️ 用户取消了填报定位，请简短回应并结束本轮。";
                }
                case PARKED -> throw new HitlParkException(decId, "等待用户在定位卡完成选择超时，已转入后台挂起");
                case EXPIRED, SUPERSEDED -> {
                    DecisionEntity updated = decisionService.findById(decId);
                    decisionService.emitWithdrawn(updated != null ? updated : entity);
                    yield "⏹️ 该填报定位卡已过期或被新对话取代。";
                }
                default -> "⏹️ 定位卡状态已变更。";
            };
        } catch (FillContextSupport.TaskFlowException e) {
            return e.getMessage();
        }
    }

    private String handleResumedEntity(DecisionEntity entity) {
        if (STATUS_ANSWERED.equals(entity.status())) {
            decisionService.emitResolved(entity);
            return formatConfirmedResult(entity.answerJson());
        }
        if (STATUS_ABORTED.equals(entity.status())) {
            decisionService.emitResolved(entity);
            return "⏹️ 用户取消了填报定位，请简短回应并结束本轮。";
        }
        if (STATUS_EXPIRED.equals(entity.status()) || STATUS_SUPERSEDED.equals(entity.status())) {
            decisionService.emitWithdrawn(entity);
            return "⏹️ 该填报定位卡已过期或被新对话取代。";
        }
        throw new HitlParkException(entity.decisionId(), "等待用户在定位卡完成选择");
    }

    private static String formatConfirmedResult(String answerJson) {
        return "✅ 用户已在定位卡完成选择：\n"
                + (StringUtils.hasText(answerJson) ? answerJson : "{}")
                + "\n请立即调用 open_fill_form(projectId=..., subStageId=...) 打开该子阶段的节点选择卡（不要传 nodeId）。";
    }
}
