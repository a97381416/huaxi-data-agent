package com.llmetor.dataagent.dataagent.action.review;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.llmetor.dataagent.dataagent.action.RestActionClient;
import com.llmetor.dataagent.dataagent.review.precheck.cache.PrecheckCacheStore;
import com.llmetor.dataagent.dataagent.review.precheck.cache.PrecheckEntryResult;
import com.llmetor.dataagent.dataagent.review.precheck.cache.PrecheckSummaryRecord;
import com.llmetor.dataagent.dataagent.review.precheck.support.PrecheckTestDb;
import com.llmetor.dataagent.dataagent.review.rule.PrecheckHistoryReader;
import com.llmetor.miniagentx.agent.ToolExecutionContext;
import com.llmetor.miniagentx.model.AgentStreamEvent;
import com.llmetor.miniagentx.model.RunnableParams;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.http.MediaType;
import org.springframework.test.web.client.MockRestServiceServer;
import org.springframework.test.web.client.RequestMatcher;
import org.springframework.web.client.RestClient;

import javax.sql.DataSource;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.requestTo;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withSuccess;

/**
 * 预审对话微调与穿透追问工具单测（块 4）：
 * {@code patchPrecheckDraft} 的事件载荷/部分成功/选人解析/归属校验，
 * {@code queryPrecheckEvidence} 的页码引用/历史提示/queryType 分流。
 *
 * <p>风格对齐 {@code ReviewUiBlockToolsTest}：MockRestServiceServer 桩主平台 REST，
 * H2 内存库（{@link PrecheckTestDb}）承载预审缓存，{@link ToolExecutionContext} 捕获 SSE 事件。</p>
 */
@DisplayName("预审对话微调与穿透追问")
class ReviewPrecheckChatToolsTest {

    private static final String BASE = "http://mock-backend/admin-api";
    private static final String CONV = "conv_chat_tools_test";
    private static final ObjectMapper MAPPER = new ObjectMapper();

    private MockRestServiceServer server;
    private RestActionClient client;
    private ReviewSupport support;
    private DataSource ds;
    private PrecheckCacheStore cacheStore;
    private PrecheckHistoryReader historyReader;
    private final List<AgentStreamEvent> events = new ArrayList<>();

    @BeforeEach
    void setUp() {
        RestClient.Builder builder = RestClient.builder();
        server = MockRestServiceServer.bindTo(builder).ignoreExpectOrder(true).build();
        client = new RestActionClient(builder, BASE, 0);
        support = new ReviewSupport(client);

        ds = PrecheckTestDb.createDataSource();
        PrecheckTestDb.createAllTables(ds);
        cacheStore = new PrecheckCacheStore(ds);
        historyReader = new StubHistoryReader();

        events.clear();
        RunnableParams params = RunnableParams.builder()
                .conversationId(CONV)
                .userId("1001")
                .build();
        ToolExecutionContext.set(params, CONV, "call_chat_test", "patchPrecheckDraft",
                events::add, null, null, null, null, "sess_chat_test");
    }

    @AfterEach
    void tearDown() {
        ToolExecutionContext.clear();
    }

    // ────────────────────────── patch_precheck_draft ──────────────────────────

    @Test
    @DisplayName("1 逐行补丁全部命中：载荷规范化、action 未传保持不变、正文含行号")
    void patchAppliesAllRowsAndKeepsActionUnset() {
        expectTaskLocation("t1", "9001");
        stubPendingRows("9001");
        seedCache("t1", "9001");

        PatchPrecheckDraftTool tool = new PatchPrecheckDraftTool(client, support, cacheStore);
        String text = tool.patchPrecheckDraft("t1", null, null,
                List.of(new PatchPrecheckDraftTool.RowPatch(1, null, true, "资料已复核，通过"),
                        new PatchPrecheckDraftTool.RowPatch(2, null, false, "请补充省厅正式用地批准书，或明确下发节点后再行申报。")),
                null, null, null, "1001", "tok", "1", CONV);

        assertThat(text).contains("已原地更新体检单草稿").contains("第 1、2 项")
                .contains("无需重复罗列").contains("严禁替用户提交终签");

        AgentStreamEvent event = onlyPatchEvent();
        assertThat(event.getType()).isEqualTo(AgentStreamEvent.Type.PRECHECK_DRAFT_PATCH);
        @SuppressWarnings("unchecked")
        Map<String, Object> payload = (Map<String, Object>) event.getPatchPayload();
        assertThat(payload.get("taskId")).isEqualTo("t1");
        assertThat(payload.containsKey("action")).isTrue();
        assertThat(payload.get("action")).isNull();
        assertThat(payload.get("overallOpinion")).isNull();
        assertThat(((List<?>) payload.get("selectedApprovers"))).isEmpty();
        assertThat(((List<?>) payload.get("approverCandidates"))).isEmpty();
        assertThat(String.valueOf(payload.get("note"))).contains("已更新 #1、#2");

        @SuppressWarnings("unchecked")
        List<Map<String, Object>> patches = (List<Map<String, Object>>) payload.get("rowPatches");
        assertThat(patches).hasSize(2);
        assertThat(patches.get(0)).containsEntry("rowNo", 1).containsEntry("category", "可研批复")
                .containsEntry("pass", true).containsEntry("opinion", "资料已复核，通过");
        assertThat(patches.get(1)).containsEntry("rowNo", 2).containsEntry("category", "用地批准书")
                .containsEntry("pass", false);

        // 序列化契约：type + 载荷拍平到事件顶层，且不出现 patchPayload 包裹字段
        JsonNode json = MAPPER.valueToTree(event);
        assertThat(json.get("type").asText()).isEqualTo("PRECHECK_DRAFT_PATCH");
        assertThat(json.get("taskId").asText()).isEqualTo("t1");
        assertThat(json.get("rowPatches").isArray()).isTrue();
        assertThat(json.has("selectedApprovers")).isTrue();
        assertThat(json.has("approverCandidates")).isTrue();
        assertThat(json.has("note")).isTrue();
        assertThat(json.has("patchPayload")).isFalse();
        server.verify();
    }

    @Test
    @DisplayName("2 退回行意见为同意话术：该行拒绝并写 note，其余行仍生效")
    void patchRejectsReturnWithoutConcreteReason() {
        expectTaskLocation("t1", "9001");
        stubPendingRows("9001");
        seedCache("t1", "9001");

        PatchPrecheckDraftTool tool = new PatchPrecheckDraftTool(client, support, cacheStore);
        String text = tool.patchPrecheckDraft("t1", null, null,
                List.of(new PatchPrecheckDraftTool.RowPatch(1, null, false, "同意。"),
                        new PatchPrecheckDraftTool.RowPatch(2, null, false, "请补充省厅正式用地批准书")),
                null, null, null, "1001", "tok", "1", CONV);

        assertThat(text).contains("退回未给具体原因").contains("第 2 项");
        @SuppressWarnings("unchecked")
        Map<String, Object> payload = (Map<String, Object>) onlyPatchEvent().getPatchPayload();
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> patches = (List<Map<String, Object>>) payload.get("rowPatches");
        assertThat(patches).hasSize(1);
        assertThat(patches.get(0)).containsEntry("rowNo", 2).containsEntry("pass", false);
        assertThat(String.valueOf(payload.get("note"))).contains("#1 退回需具体原因");
        server.verify();
    }

    @Test
    @DisplayName("3 行号未命中：跳过该行、其余行生效，note 说明未命中行")
    void patchSkipsUnknownRowNo() {
        expectTaskLocation("t1", "9001");
        stubPendingRows("9001");
        seedCache("t1", "9001");

        PatchPrecheckDraftTool tool = new PatchPrecheckDraftTool(client, support, cacheStore);
        String text = tool.patchPrecheckDraft("t1", null, null,
                List.of(new PatchPrecheckDraftTool.RowPatch(9, null, true, "已核对"),
                        new PatchPrecheckDraftTool.RowPatch(2, null, true, "已核对原件")),
                null, null, null, "1001", "tok", "1", CONV);

        assertThat(text).contains("第 9 项 未在本节点待审行中命中");
        @SuppressWarnings("unchecked")
        Map<String, Object> payload = (Map<String, Object>) onlyPatchEvent().getPatchPayload();
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> patches = (List<Map<String, Object>>) payload.get("rowPatches");
        assertThat(patches).hasSize(1);
        assertThat(patches.get(0)).containsEntry("rowNo", 2);
        assertThat(String.valueOf(payload.get("note"))).contains("#9 未命中待审行");
        server.verify();
    }

    @Test
    @DisplayName("4 审批人：唯一命中进 selectedApprovers，重名进 approverCandidates 不强猜")
    void patchResolvesApproversWithoutGuessing() {
        expectTaskLocation("t1", "9001");
        stubPendingRows("9001");
        seedCache("t1", "9001");
        stubUserSearch("王总", """
                {"code":0,"data":{"list":[{"id":"101","nickname":"王建国","deptName":"分管副总"}]}}
                """);
        stubUserSearch("李经理", """
                {"code":0,"data":{"list":[
                  {"id":"102","nickname":"李法务","deptName":"法务部"},
                  {"id":"103","nickname":"李经理","deptName":"工程部"}
                ]}}
                """);

        PatchPrecheckDraftTool tool = new PatchPrecheckDraftTool(client, support, cacheStore);
        String text = tool.patchPrecheckDraft("t1", "partial", "部分通过。", null,
                List.of("王总", "李经理"), null, null, "1001", "tok", "1", CONV);

        assertThat(text).contains("王建国（分管副总）").contains("「李经理」命中多人");
        @SuppressWarnings("unchecked")
        Map<String, Object> payload = (Map<String, Object>) onlyPatchEvent().getPatchPayload();
        assertThat(payload.get("action")).isEqualTo("partial");
        assertThat(payload.get("overallOpinion")).isEqualTo("部分通过。");

        @SuppressWarnings("unchecked")
        List<Map<String, Object>> selected = (List<Map<String, Object>>) payload.get("selectedApprovers");
        assertThat(selected).hasSize(1);
        assertThat(selected.get(0)).containsEntry("userId", "101").containsEntry("nickname", "王建国")
                .containsEntry("deptName", "分管副总");

        @SuppressWarnings("unchecked")
        List<Map<String, Object>> candidates = (List<Map<String, Object>>) payload.get("approverCandidates");
        assertThat(candidates).hasSize(1);
        assertThat(candidates.get(0).get("keyword")).isEqualTo("李经理");
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> hits = (List<Map<String, Object>>) candidates.get(0).get("candidates");
        assertThat(hits).hasSize(2);
        // 重名的两人均不得进入已选审批人
        assertThat(selected).noneMatch(a -> "102".equals(a.get("userId")) || "103".equals(a.get("userId")));
        server.verify();
    }

    @Test
    @DisplayName("5 无预审汇总：返回提示且不发事件")
    void patchWithoutSummaryDoesNotEmit() {
        expectTaskLocation("t1", "9001");

        PatchPrecheckDraftTool tool = new PatchPrecheckDraftTool(client, support, cacheStore);
        String text = tool.patchPrecheckDraft("t1", "approve", "通过。", null, null, null, null,
                "1001", "tok", "1", CONV);

        assertThat(text).contains("尚未完成 AI 预审");
        assertThat(events).isEmpty();
        server.verify();
    }

    @Test
    @DisplayName("6 任务不在本人待办：返回 ❌ 且不发事件")
    void patchRejectsForeignTask() {
        server.expect(requestTo(BASE + "/task-center/task/todo-page?pageNo=1&pageSize=20"))
                .andRespond(withSuccess("{\"code\":0,\"data\":{\"total\":0,\"list\":[]}}", MediaType.APPLICATION_JSON));
        server.expect(requestTo(BASE + "/task-center/task/done-page?pageNo=1&pageSize=20"))
                .andRespond(withSuccess("{\"code\":0,\"data\":{\"total\":0,\"list\":[]}}", MediaType.APPLICATION_JSON));

        PatchPrecheckDraftTool tool = new PatchPrecheckDraftTool(client, support, cacheStore);
        String text = tool.patchPrecheckDraft("t404", "approve", "通过。", null, null, null, null,
                "1001", "tok", "1", CONV);

        assertThat(text).contains("未在您的待办/已办中找到该任务");
        assertThat(events).isEmpty();
        server.verify();
    }

    @Test
    @DisplayName("7 整体驳回：缺 overallOpinion 提示且不发事件；补齐后忽略逐行补丁")
    void patchRejectRequiresOverallOpinion() {
        expectTaskLocation("t1", "9001");
        stubPendingRows("9001");
        seedCache("t1", "9001");

        PatchPrecheckDraftTool tool = new PatchPrecheckDraftTool(client, support, cacheStore);
        String missing = tool.patchPrecheckDraft("t1", "reject", null,
                List.of(new PatchPrecheckDraftTool.RowPatch(1, null, true, "已核对")),
                null, null, null, "1001", "tok", "1", CONV);
        assertThat(missing).contains("必须提供 overallOpinion");
        assertThat(events).isEmpty();

        String text = tool.patchPrecheckDraft("t1", "reject", "存在1项资料异常，退回发起人补正。",
                List.of(new PatchPrecheckDraftTool.RowPatch(1, null, true, "已核对")),
                null, null, null, "1001", "tok", "1", CONV);
        assertThat(text).contains("整体驳回");
        @SuppressWarnings("unchecked")
        Map<String, Object> payload = (Map<String, Object>) onlyPatchEvent().getPatchPayload();
        assertThat(payload.get("action")).isEqualTo("reject");
        assertThat((List<?>) payload.get("rowPatches")).isEmpty();
        server.verify();
    }

    @Test
    @DisplayName("7b 仅有一条退回且未给原因：直接提示补原因且不发空补丁")
    void patchRejectsBlankReasonOnlyWithoutEmitting() {
        expectTaskLocation("t1", "9001");
        stubPendingRows("9001");
        seedCache("t1", "9001");

        PatchPrecheckDraftTool tool = new PatchPrecheckDraftTool(client, support, cacheStore);
        String text = tool.patchPrecheckDraft("t1", null, null,
                List.of(new PatchPrecheckDraftTool.RowPatch(1, null, false, "   ")),
                null, null, null, "1001", "tok", "1", CONV);

        assertThat(text).contains("第 1 项 退回需要具体原因");
        assertThat(events).isEmpty();
        server.verify();
    }

    @Test
    @DisplayName("12 finishFlow：true/false 显式写入载荷，null 不输出该键（旧载荷结构不变）")
    void patchCarriesFinishFlowOnlyWhenExplicit() {
        for (int i = 0; i < 3; i++) { // 三次调用各自消费一组定位/待审行桩
            expectTaskLocation("t1", "9001");
            stubPendingRows("9001");
        }
        seedCache("t1", "9001");

        PatchPrecheckDraftTool tool = new PatchPrecheckDraftTool(client, support, cacheStore);

        // true：特殊流程「直接办结定稿，不用往下传」
        String text = tool.patchPrecheckDraft("t1", "approve", "通过。", null, null, null, true,
                "1001", "tok", "1", CONV);
        assertThat(text).contains("已标记「直接办结定稿」");
        @SuppressWarnings("unchecked")
        Map<String, Object> confirmed = (Map<String, Object>) onlyPatchEvent().getPatchPayload();
        assertThat(confirmed.get("finishFlow")).isEqualTo(true);
        assertThat(String.valueOf(confirmed.get("note"))).contains("已标记直接办结定稿");
        // SSE 序列化契约：载荷拍平到事件顶层
        assertThat(MAPPER.valueToTree(onlyPatchEvent()).path("finishFlow").asBoolean()).isTrue();
        events.clear();

        // false：显式取消直接办结（仅 finishFlow 也应产生补丁，不被 no-op 拦截）
        String cancelText = tool.patchPrecheckDraft("t1", null, null, null, null, null, false,
                "1001", "tok", "1", CONV);
        assertThat(cancelText).contains("已取消「直接办结定稿」");
        @SuppressWarnings("unchecked")
        Map<String, Object> cancelled = (Map<String, Object>) onlyPatchEvent().getPatchPayload();
        assertThat(cancelled.get("finishFlow")).isEqualTo(false);
        assertThat(String.valueOf(cancelled.get("note"))).contains("已取消直接办结定稿");
        events.clear();

        // null：不输出该键（保持旧 PRECHECK_DRAFT_PATCH 结构不变）
        tool.patchPrecheckDraft("t1", "approve", "通过。", null, null, null, null,
                "1001", "tok", "1", CONV);
        @SuppressWarnings("unchecked")
        Map<String, Object> legacy = (Map<String, Object>) onlyPatchEvent().getPatchPayload();
        assertThat(legacy).doesNotContainKey("finishFlow");
        assertThat(MAPPER.valueToTree(onlyPatchEvent()).has("finishFlow")).isFalse();
        server.verify();
    }

    // ────────────────────────── query_precheck_evidence ──────────────────────────

    @Test
    @DisplayName("8 原文追问：解析 parsedPagesJson 并按页码引用回答")
    void evidenceAnswersWithPageReference() {
        expectTaskLocation("t1", "9001");
        stubPendingRows("9001");
        seedCacheWithParsedPages("t1", "9001");

        QueryPrecheckEvidenceTool tool = new QueryPrecheckEvidenceTool(client, support, cacheStore, historyReader);
        String text = tool.queryPrecheckEvidence("t1", 1, null, "evidence", "1001", "tok", "1", CONV);

        assertThat(text).contains("第1项 可研批复").contains("第3页载明").contains("12.40亿元");
        assertThat(text).doesNotContain("历史");
        server.verify();
    }

    @Test
    @DisplayName("9 历史追问：返回上次驳回与同类历史提示")
    void historyAnswersWithRejectionTips() {
        expectTaskLocation("t1", "9001");
        stubPendingRows("9001");
        seedCacheWithParsedPages("t1", "9001");

        QueryPrecheckEvidenceTool tool = new QueryPrecheckEvidenceTool(client, support, cacheStore, historyReader);
        String text = tool.queryPrecheckEvidence("t1", 2, null, "history", "1001", "tok", "1", CONV);

        assertThat(text).contains("历史").contains("上次驳回").contains("请补充省厅正式用地批准书")
                .contains("同类历史").contains("文号与批复不一致");
        assertThat(text).doesNotContain("第3页载明");
        server.verify();
    }

    @Test
    @DisplayName("10 queryType=both：原文与历史同时给出；类别关键词也能定位条目")
    void evidenceBothMergesSections() {
        expectTaskLocation("t1", "9001");
        stubPendingRows("9001");
        seedCacheWithParsedPages("t1", "9001");

        QueryPrecheckEvidenceTool tool = new QueryPrecheckEvidenceTool(client, support, cacheStore, historyReader);
        String text = tool.queryPrecheckEvidence("t1", null, "可研批复", null, "1001", "tok", "1", CONV);

        assertThat(text).contains("可研批复").contains("第3页载明").contains("历史").contains("上次驳回");
        server.verify();
    }

    @Test
    @DisplayName("11 穿透追问归属校验：任务不在本人待办 → ❌ 且不动缓存")
    void evidenceRejectsForeignTask() {
        server.expect(requestTo(BASE + "/task-center/task/todo-page?pageNo=1&pageSize=20"))
                .andRespond(withSuccess("{\"code\":0,\"data\":{\"total\":0,\"list\":[]}}", MediaType.APPLICATION_JSON));
        server.expect(requestTo(BASE + "/task-center/task/done-page?pageNo=1&pageSize=20"))
                .andRespond(withSuccess("{\"code\":0,\"data\":{\"total\":0,\"list\":[]}}", MediaType.APPLICATION_JSON));

        QueryPrecheckEvidenceTool tool = new QueryPrecheckEvidenceTool(client, support, cacheStore, historyReader);
        String text = tool.queryPrecheckEvidence("t404", 1, null, "both", "1001", "tok", "1", CONV);

        assertThat(text).contains("未在您的待办/已办中找到该任务");
        assertThat(events).isEmpty();
        server.verify();
    }

    // ────────────────────────── 桩与数据 ──────────────────────────

    /** 任务定位桩：todo-page 单条 + 台账头（status=1 审批中） */
    private void expectTaskLocation(String taskId, String ledgerId) {
        server.expect(requestTo(BASE + "/task-center/task/todo-page?pageNo=1&pageSize=20"))
                .andRespond(withSuccess("""
                        {"code":0,"data":{"total":1,"list":[
                          {"id":"%s","instanceId":"inst-1","title":"预审任务_%s","categoryLabel":"资料备案",
                           "businessId":"%s","createTime":"2026-12-01 10:00:00","initiatorName":"张三",
                           "nodeType":"approval","approveStatus":1}
                        ]}}
                        """.formatted(taskId, taskId, ledgerId), MediaType.APPLICATION_JSON));
        server.expect(requestTo(BASE + "/doc/ledger/get?id=" + ledgerId))
                .andRespond(withSuccess("{\"code\":0,\"data\":{\"id\":" + ledgerId
                        + ",\"status\":1,\"isSpecial\":false}}", MediaType.APPLICATION_JSON));
    }

    /** 本节点待审行（rowNo 严格按此顺序 1-based） */
    private void stubPendingRows(String ledgerId) {
        server.expect(requestTo(BASE + "/doc/ledger-process/pm-opinion/list?ledgerId=" + ledgerId))
                .andRespond(withSuccess("""
                        {"code":0,"data":{"stats":{"obtained":3,"vacant":0,"notInvolved":0},"rows":[
                          {"entryId":"e1","category":"可研批复","notApplicable":0,"summary":"已取得批文"},
                          {"entryId":"e2","category":"用地批准书","notApplicable":0,"summary":"已取得批文"},
                          {"entryId":"e3","category":"环评批复","notApplicable":0,"summary":"已取得批文"}
                        ]}}
                        """, MediaType.APPLICATION_JSON));
    }

    /** 按昵称查人桩：解码后的 query 含 nickname=关键字 即命中（规避 URL 编码差异） */
    private void stubUserSearch(String keyword, String json) {
        RequestMatcher matcher = request -> {
            String rawQuery = request.getURI().getQuery();
            String query = rawQuery == null ? "" : URLDecoder.decode(rawQuery, StandardCharsets.UTF_8);
            assertThat(request.getURI().getPath()).endsWith("/system/user/page-for-ignore-auth");
            assertThat(query).contains("nickname=" + keyword);
        };
        server.expect(matcher).andRespond(withSuccess(json, MediaType.APPLICATION_JSON));
    }

    /** 写 3 条条目缓存 + 汇总（无原文切片） */
    private void seedCache(String taskId, String ledgerId) {
        PrecheckEntryResult e1 = insertEntry(ledgerId, "e1", "可研批复", "CODE_E1", "GREEN",
                "批复文号与摘要一致", "资料已复核，通过。", null);
        PrecheckEntryResult e2 = insertEntry(ledgerId, "e2", "用地批准书", "CODE_E2", "RED",
                "批文缺省厅盖章", "请补充省厅正式用地批准书后重提。", null);
        PrecheckEntryResult e3 = insertEntry(ledgerId, "e3", "环评批复", "CODE_E3", "GREEN",
                "文号一致", "资料已复核，通过。", null);
        cacheStore.upsertSummary(summary(taskId, ledgerId, List.of(e1.getId(), e2.getId(), e3.getId())));
    }

    /** 写 3 条条目缓存 + 汇总（含可研批复第 3 页原文切片） */
    private void seedCacheWithParsedPages(String taskId, String ledgerId) {
        PrecheckEntryResult e1 = insertEntry(ledgerId, "e1", "可研批复", "CODE_E1", "GREEN",
                "批复文号川发改基础〔2026〕418号一致，总投资 12.40 亿元",
                "资料已复核，通过。",
                "[{\"pageNo\":3,\"charCount\":41,\"scanPage\":false,\"fromVisionOcr\":false,"
                        + "\"text\":\"项目总投资12.40亿元，建设工期36个月。批复文号川发改基础〔2026〕418号。\"}]");
        PrecheckEntryResult e2 = insertEntry(ledgerId, "e2", "用地批准书", "CODE_E2", "RED",
                "批文缺省厅盖章", "请补充省厅正式用地批准书后重提。", null);
        PrecheckEntryResult e3 = insertEntry(ledgerId, "e3", "环评批复", "CODE_E3", "GREEN",
                "文号一致", "资料已复核，通过。", null);
        cacheStore.upsertSummary(summary(taskId, ledgerId, List.of(e1.getId(), e2.getId(), e3.getId())));
    }

    private PrecheckEntryResult insertEntry(String ledgerId, String entryId, String category,
                                            String categoryCode, String lightColor, String evidence,
                                            String prefill, String parsedPagesJson) {
        PrecheckEntryResult row = PrecheckEntryResult.builder()
                .ledgerId(ledgerId)
                .entryId(entryId)
                .categoryCode(categoryCode)
                .categoryName(category)
                .contentMd5("MD5_" + entryId)
                .ruleVersion(0)
                .lastRejectHash("")
                .docMode("ELECTRONIC")
                .lightColor(lightColor)
                .suggestAction("RED".equals(lightColor) ? "REJECT" : "APPROVE")
                .evidenceSummary(evidence)
                .historyTipsJson("[]")
                .prefillPmOpinion(prefill)
                .parsedPagesJson(parsedPagesJson)
                .status("DONE")
                .costMs(10)
                .build();
        cacheStore.insertEntry(row);
        return row;
    }

    private static PrecheckSummaryRecord summary(String taskId, String ledgerId, List<Long> entryIds) {
        StringBuilder ids = new StringBuilder("[");
        for (int i = 0; i < entryIds.size(); i++) {
            ids.append(i > 0 ? "," : "").append(entryIds.get(i));
        }
        ids.append(']');
        return PrecheckSummaryRecord.builder()
                .taskId(taskId)
                .ledgerId(ledgerId)
                .jobId(1L)
                .bucketCode("P4_NORMAL")
                .tagsJson("[]")
                .coverBrief("共 3 份：🟢2 🟡0 🔴1")
                .greenCount(2)
                .yellowCount(0)
                .redCount(1)
                .overallAction("PARTIAL_APPROVE")
                .recommendedApproversJson("[]")
                .entryCacheIdsJson(ids.toString())
                .ruleBundleHash("hash")
                .build();
    }

    private AgentStreamEvent onlyPatchEvent() {
        List<AgentStreamEvent> patches = events.stream()
                .filter(e -> e.getType() == AgentStreamEvent.Type.PRECHECK_DRAFT_PATCH)
                .toList();
        assertThat(patches).as("应恰好发射 1 个 PRECHECK_DRAFT_PATCH 事件").hasSize(1);
        return patches.get(0);
    }

    /** 历史上下文桩：上次驳回意见 + 同类历史提示 */
    private static final class StubHistoryReader implements PrecheckHistoryReader {
        @Override
        public String findLastRejectionOpinion(String instanceId) {
            return "inst-1".equals(instanceId) ? "请补充省厅正式用地批准书" : null;
        }

        @Override
        public List<String> findRecentCategoryRejectionTips(String categoryCode, String excludeLedgerId, int limit) {
            return List.of("文号与批复不一致", "缺红章", "附件与摘要不符");
        }
    }
}
