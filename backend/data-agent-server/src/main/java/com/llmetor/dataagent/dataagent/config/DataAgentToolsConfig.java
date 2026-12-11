package com.llmetor.dataagent.dataagent.config;

import com.llmetor.dataagent.dataagent.glossary.GlossaryCatalog;
import com.llmetor.dataagent.dataagent.tools.LookupGlossaryTool;
import com.llmetor.dataagent.dataagent.tools.TodoWriteTool;
import org.springframework.ai.support.ToolCallbacks;
import org.springframework.ai.tool.ToolCallback;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

/**
 * data-analysis 领域工具集装配——M7 恢复三层装配（docs/01 §1.1）：
 * <ul>
 *   <li><b>常驻层</b> {@code dataResidentTools}：高频/全局必需——lookupGlossary
 *       （data-analysis SOP 第一步）+ todoWrite（计划跟踪）。随每请求工具清单下发</li>
 *   <li><b>延迟层</b> {@code dataDeferredToolCandidates}：低频大批量——SQL 六工具
 *       （listTables/describeTables/validateSql/executeSql/calculate/currentTime）。
 *       进 DeferredToolRegistry，由 LLM 经 tool_search 按需发现，首轮不占上下文</li>
 *   <li><b>条件层</b>（DodoAgent.availableTools 内）：Skill/analyzeFile/Tavily——
 *       场景触发（有技能/有文件/开联网）才注入</li>
 * </ul>
 *
 * <p>lookupGlossary 编程式注册：description 需运行时拼入全部术语清单（YAML 加载），
 * 不能走 @Tool 注解的编译时常量，因此单独构建。
 */
@Configuration
public class DataAgentToolsConfig {

    /** 常驻层：每请求工具清单必带 */
    @Bean
    public List<ToolCallback> dataResidentTools(
            GlossaryCatalog glossaryCatalog,
            com.llmetor.dataagent.dataagent.hitl.AskUserQuestionTool askUserQuestionTool,
            com.llmetor.dataagent.dataagent.hitl.ConfirmPlanTool confirmPlanTool) {
        List<ToolCallback> tools = new ArrayList<>();
        tools.add(LookupGlossaryTool.builder().terms(glossaryCatalog.listAll()).build());
        tools.add(TodoWriteTool.create());
        tools.addAll(Arrays.asList(ToolCallbacks.from(askUserQuestionTool, confirmPlanTool)));
        return List.copyOf(tools);
    }

    /** 延迟层候选（包装类型，避免与 {@code List<ToolCallback>} 常驻 bean 撞 Spring AI 的 toolCallbackResolver 单 bean 约束） */
    public record DeferredToolCandidates(List<ToolCallback> tools) {
    }

    /** 延迟层候选：SQL 六工具 + M-E0 写通道 demo 工具（myPermissions）+ M-E1 任务处理组（5 个）+ M-E2 资料填报组（7 个，含草稿盘点 listMyDrafts）+ M-E3 审核处理组（10 个，含对话微调 patchPrecheckDraft 与穿透追问 queryPrecheckEvidence），经 tool_search 发现 */
    @Bean
    public DeferredToolCandidates dataDeferredToolCandidates(
            com.llmetor.dataagent.dataagent.tools.ListTablesTool listTablesTool,
            com.llmetor.dataagent.dataagent.tools.DescribeTablesTool describeTablesTool,
            com.llmetor.dataagent.dataagent.tools.ValidateSqlTool validateSqlTool,
            com.llmetor.dataagent.dataagent.tools.ExecuteSqlTool executeSqlTool,
            com.llmetor.dataagent.dataagent.tools.CalculateTool calculateTool,
            com.llmetor.dataagent.dataagent.tools.TimeTool timeTool,
            com.llmetor.dataagent.dataagent.action.MyPermissionsTool myPermissionsTool,
            com.llmetor.dataagent.dataagent.action.task.ListMyTasksTool listMyTasksTool,
            com.llmetor.dataagent.dataagent.action.task.GetTaskDetailTool getTaskDetailTool,
            com.llmetor.dataagent.dataagent.action.task.StageDraftTool stageDraftTool,
            com.llmetor.dataagent.dataagent.action.task.ResubmitLedgerTool resubmitLedgerTool,
            com.llmetor.dataagent.dataagent.action.task.CancelConfirmTool cancelConfirmTool,
            com.llmetor.dataagent.dataagent.action.fill.ListMyProjectsTool listMyProjectsTool,
            com.llmetor.dataagent.dataagent.action.fill.ListPhaseTreeTool listPhaseTreeTool,
            com.llmetor.dataagent.dataagent.action.fill.ListFillNodesTool listFillNodesTool,
            com.llmetor.dataagent.dataagent.action.fill.ListMyDraftsTool listMyDraftsTool,
            com.llmetor.dataagent.dataagent.action.fill.ListReviewOptionsTool listReviewOptionsTool,
            com.llmetor.dataagent.dataagent.action.fill.FillFileEntryTool fillFileEntryTool,
            com.llmetor.dataagent.dataagent.action.fill.SubmitLedgerForReviewTool submitLedgerForReviewTool,
            com.llmetor.dataagent.dataagent.action.fill.OpenFillLocatorTool openFillLocatorTool,
            com.llmetor.dataagent.dataagent.action.fill.OpenFillFormTool openFillFormTool,
            com.llmetor.dataagent.dataagent.action.fill.PrefillFillFormTool prefillFillFormTool,
            com.llmetor.dataagent.dataagent.action.review.ListReviewTasksTool listReviewTasksTool,
            com.llmetor.dataagent.dataagent.action.review.GetReviewDetailTool getReviewDetailTool,
            com.llmetor.dataagent.dataagent.action.review.ListCoauditOptionsTool listCoauditOptionsTool,
            com.llmetor.dataagent.dataagent.action.review.ApproveTaskTool approveTaskTool,
            com.llmetor.dataagent.dataagent.action.review.RejectTaskTool rejectTaskTool,
            com.llmetor.dataagent.dataagent.action.review.PartialApproveLedgerTool partialApproveLedgerTool,
            com.llmetor.dataagent.dataagent.action.review.OpenReviewWorkbenchTool openReviewWorkbenchTool,
            com.llmetor.dataagent.dataagent.action.review.PrefillReviewWorkbenchTool prefillReviewWorkbenchTool,
            com.llmetor.dataagent.dataagent.action.review.PatchPrecheckDraftTool patchPrecheckDraftTool,
            com.llmetor.dataagent.dataagent.action.review.QueryPrecheckEvidenceTool queryPrecheckEvidenceTool) {
        return new DeferredToolCandidates(List.copyOf(Arrays.asList(ToolCallbacks.from(
                listTablesTool, describeTablesTool, validateSqlTool,
                executeSqlTool, calculateTool, timeTool, myPermissionsTool,
                listMyTasksTool, getTaskDetailTool, stageDraftTool, resubmitLedgerTool, cancelConfirmTool,
                listMyProjectsTool, listPhaseTreeTool, listFillNodesTool, listMyDraftsTool,
                listReviewOptionsTool, fillFileEntryTool, submitLedgerForReviewTool,
                openFillLocatorTool, openFillFormTool, prefillFillFormTool,
                listReviewTasksTool, getReviewDetailTool, listCoauditOptionsTool,
                approveTaskTool, rejectTaskTool, partialApproveLedgerTool,
                openReviewWorkbenchTool, prefillReviewWorkbenchTool,
                patchPrecheckDraftTool, queryPrecheckEvidenceTool))));
    }

    /**
     * M-SA4：多 Agent 物理隔离工具组（4 大垂类子 Agent 各自常驻直发，根治跨业务串台并省去首轮 tool_search）。
     */
    public record SubAgentToolGroups(
            List<ToolCallback> dataAnalysisTools,
            List<ToolCallback> declarantFillTools,
            List<ToolCallback> reviewerWorkflowTools,
            List<ToolCallback> declarantWorkflowTools,
            ToolCallback cancelConfirmTool,
            ToolCallback todoWriteTool,
            ToolCallback askUserQuestionTool,
            ToolCallback confirmPlanTool) {
    }

    @Bean
    public SubAgentToolGroups subAgentToolGroups(
            GlossaryCatalog glossaryCatalog,
            com.llmetor.dataagent.dataagent.hitl.AskUserQuestionTool askUserQuestionTool,
            com.llmetor.dataagent.dataagent.hitl.ConfirmPlanTool confirmPlanTool,
            com.llmetor.dataagent.dataagent.tools.ListTablesTool listTablesTool,
            com.llmetor.dataagent.dataagent.tools.DescribeTablesTool describeTablesTool,
            com.llmetor.dataagent.dataagent.tools.ValidateSqlTool validateSqlTool,
            com.llmetor.dataagent.dataagent.tools.ExecuteSqlTool executeSqlTool,
            com.llmetor.dataagent.dataagent.tools.CalculateTool calculateTool,
            com.llmetor.dataagent.dataagent.tools.TimeTool timeTool,
            com.llmetor.dataagent.dataagent.action.MyPermissionsTool myPermissionsTool,
            com.llmetor.dataagent.dataagent.action.task.ListMyTasksTool listMyTasksTool,
            com.llmetor.dataagent.dataagent.action.task.GetTaskDetailTool getTaskDetailTool,
            com.llmetor.dataagent.dataagent.action.task.StageDraftTool stageDraftTool,
            com.llmetor.dataagent.dataagent.action.task.ResubmitLedgerTool resubmitLedgerTool,
            com.llmetor.dataagent.dataagent.action.task.CancelConfirmTool cancelConfirmTool,
            com.llmetor.dataagent.dataagent.action.fill.ListMyProjectsTool listMyProjectsTool,
            com.llmetor.dataagent.dataagent.action.fill.ListPhaseTreeTool listPhaseTreeTool,
            com.llmetor.dataagent.dataagent.action.fill.ListFillNodesTool listFillNodesTool,
            com.llmetor.dataagent.dataagent.action.fill.ListMyDraftsTool listMyDraftsTool,
            com.llmetor.dataagent.dataagent.action.fill.ListReviewOptionsTool listReviewOptionsTool,
            com.llmetor.dataagent.dataagent.action.fill.FillFileEntryTool fillFileEntryTool,
            com.llmetor.dataagent.dataagent.action.fill.SubmitLedgerForReviewTool submitLedgerForReviewTool,
            com.llmetor.dataagent.dataagent.action.fill.OpenFillLocatorTool openFillLocatorTool,
            com.llmetor.dataagent.dataagent.action.fill.OpenFillFormTool openFillFormTool,
            com.llmetor.dataagent.dataagent.action.fill.PrefillFillFormTool prefillFillFormTool,
            com.llmetor.dataagent.dataagent.action.review.ListReviewTasksTool listReviewTasksTool,
            com.llmetor.dataagent.dataagent.action.review.GetReviewDetailTool getReviewDetailTool,
            com.llmetor.dataagent.dataagent.action.review.ListCoauditOptionsTool listCoauditOptionsTool,
            com.llmetor.dataagent.dataagent.action.review.ApproveTaskTool approveTaskTool,
            com.llmetor.dataagent.dataagent.action.review.RejectTaskTool rejectTaskTool,
            com.llmetor.dataagent.dataagent.action.review.PartialApproveLedgerTool partialApproveLedgerTool,
            com.llmetor.dataagent.dataagent.action.review.OpenReviewWorkbenchTool openReviewWorkbenchTool,
            com.llmetor.dataagent.dataagent.action.review.PrefillReviewWorkbenchTool prefillReviewWorkbenchTool,
            com.llmetor.dataagent.dataagent.action.review.PatchPrecheckDraftTool patchPrecheckDraftTool,
            com.llmetor.dataagent.dataagent.action.review.QueryPrecheckEvidenceTool queryPrecheckEvidenceTool) {

        ToolCallback lookupGlossary = LookupGlossaryTool.builder().terms(glossaryCatalog.listAll()).build();
        ToolCallback todoWrite = TodoWriteTool.create();
        ToolCallback cancelConfirm = ToolCallbacks.from(cancelConfirmTool)[0];
        ToolCallback askUserQuestion = ToolCallbacks.from(askUserQuestionTool)[0];
        ToolCallback confirmPlan = ToolCallbacks.from(confirmPlanTool)[0];

        List<ToolCallback> dataAnalysis = new ArrayList<>();
        dataAnalysis.add(lookupGlossary);
        dataAnalysis.addAll(Arrays.asList(ToolCallbacks.from(
                listTablesTool, describeTablesTool, validateSqlTool,
                executeSqlTool, calculateTool, timeTool, myPermissionsTool)));
        dataAnalysis.add(todoWrite);
        dataAnalysis.add(askUserQuestion);
        dataAnalysis.add(confirmPlan);

        List<ToolCallback> declarantFill = new ArrayList<>(Arrays.asList(ToolCallbacks.from(
                listMyProjectsTool, listPhaseTreeTool, listFillNodesTool, listMyDraftsTool,
                listReviewOptionsTool, fillFileEntryTool, submitLedgerForReviewTool,
                openFillLocatorTool, openFillFormTool, prefillFillFormTool)));
        declarantFill.add(cancelConfirm);
        declarantFill.add(todoWrite);
        declarantFill.add(askUserQuestion);
        declarantFill.add(confirmPlan);

        List<ToolCallback> reviewerWorkflow = new ArrayList<>(Arrays.asList(ToolCallbacks.from(
                listReviewTasksTool, getReviewDetailTool, listCoauditOptionsTool,
                approveTaskTool, rejectTaskTool, partialApproveLedgerTool,
                openReviewWorkbenchTool, prefillReviewWorkbenchTool,
                patchPrecheckDraftTool, queryPrecheckEvidenceTool)));
        reviewerWorkflow.add(cancelConfirm);
        reviewerWorkflow.add(todoWrite);
        reviewerWorkflow.add(askUserQuestion);
        reviewerWorkflow.add(confirmPlan);

        List<ToolCallback> declarantWorkflow = new ArrayList<>(Arrays.asList(ToolCallbacks.from(
                listMyTasksTool, getTaskDetailTool, stageDraftTool, resubmitLedgerTool)));
        declarantWorkflow.add(cancelConfirm);
        declarantWorkflow.add(todoWrite);
        declarantWorkflow.add(askUserQuestion);
        declarantWorkflow.add(confirmPlan);

        return new SubAgentToolGroups(
                List.copyOf(dataAnalysis),
                List.copyOf(declarantFill),
                List.copyOf(reviewerWorkflow),
                List.copyOf(declarantWorkflow),
                cancelConfirm,
                todoWrite,
                askUserQuestion,
                confirmPlan);
    }
}
