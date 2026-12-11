package com.llmetor.dataagent.dataagent.action.review;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.llmetor.dataagent.auth.HuaxiAuthContext;
import com.llmetor.dataagent.common.R;
import com.llmetor.dataagent.dataagent.action.ActionAuditLogger;
import com.llmetor.dataagent.dataagent.action.RestActionClient;
import com.llmetor.dataagent.dataagent.action.fill.FillContextSupport;
import com.llmetor.dataagent.dataagent.review.precheck.PrecheckOnDemandService;
import com.llmetor.dataagent.dataagent.review.precheck.cache.PrecheckCacheStore;
import com.llmetor.dataagent.dataagent.review.precheck.cache.PrecheckEntryResult;
import com.llmetor.dataagent.dataagent.review.precheck.cache.PrecheckSummaryRecord;
import com.llmetor.dataagent.dataagent.review.precheck.poll.HuaxiTaskReadRepository;
import com.llmetor.dataagent.dataagent.review.precheck.queue.PrecheckJob;
import com.llmetor.dataagent.dataagent.review.precheck.queue.PrecheckJobStore;
import com.llmetor.dataagent.dataagent.review.precheck.support.PrecheckTestDb;
import com.llmetor.dataagent.dataagent.review.rule.JdbcReviewRuleReader;
import com.llmetor.dataagent.dataagent.review.rule.RuleCodeMatcher;
import com.llmetor.miniagentx.agent.ToolExecutionContext;
import com.llmetor.miniagentx.model.AgentStreamEvent;
import com.llmetor.miniagentx.model.RunnableParams;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.test.web.client.MockRestServiceServer;
import org.springframework.web.client.RestClient;

import javax.sql.DataSource;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.method;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.requestTo;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withSuccess;

/**
 * UI_BLOCK 业务卡契约单测（TC-1.1 / TC-2.1 + 块 2 v3 预审载荷）：
 * 待办列表卡统计与等待时长倒序、详情卡按节点分组与上次退回标记；
 * v3 非互斥 facets / 行富化字段 / filter 直达筛选（向后兼容 v1/v2 字段）、
 * 红黄绿体检单分层、角色拟办分流、按需入队与非台账 v1 兼容。
 */
@DisplayName("审核 UI_BLOCK 业务卡")
class ReviewUiBlockToolsTest {

    private static final String BASE = "http://mock-backend/admin-api";
    private static final DateTimeFormatter TS = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss");

    private MockRestServiceServer server;
    private RestActionClient client;
    private ReviewSupport support;
    private ActionAuditLogger audit;
    private final List<AgentStreamEvent> events = new ArrayList<>();

    /** 预审引擎底座（H2 内存库，每用例独立） */
    private DataSource precheckDs;
    private JdbcTemplate precheckJdbc;
    private PrecheckCacheStore cacheStore;
    private PrecheckJobStore jobStore;
    private PrecheckOnDemandService onDemandService;
    private ReviewPrecheckViewAssembler assembler;

    @BeforeEach
    void setUp() {
        RestClient.Builder builder = RestClient.builder();
        server = MockRestServiceServer.bindTo(builder).ignoreExpectOrder(true).build();
        client = new RestActionClient(builder, BASE, 0);
        support = new ReviewSupport(client);
        audit = new ActionAuditLogger(new DriverManagerDataSource(
                "jdbc:h2:mem:review_ui_block;MODE=PostgreSQL;DB_CLOSE_DELAY=-1", "sa", "")) {
            @Override
            public void log(Entry entry) {
                // 审计写库在单测中静默，避免引入额外表断言
            }
        };

        precheckDs = PrecheckTestDb.createDataSource();
        PrecheckTestDb.createAllTables(precheckDs);
        precheckJdbc = new JdbcTemplate(precheckDs);
        cacheStore = new PrecheckCacheStore(precheckDs);
        jobStore = new PrecheckJobStore(precheckDs);
        HuaxiTaskReadRepository repository = new HuaxiTaskReadRepository(precheckDs);
        RuleCodeMatcher matcher = new RuleCodeMatcher(new JdbcReviewRuleReader(precheckDs), repository);
        onDemandService = new PrecheckOnDemandService(cacheStore, jobStore, repository, matcher);
        assembler = newAssembler(cacheStore, jobStore);

        events.clear();
        RunnableParams params = RunnableParams.builder()
                .conversationId("conv_ui_block_test")
                .userId("1001")
                .build();
        ToolExecutionContext.set(params, "conv_ui_block_test", "call_test", "listReviewTasks",
                events::add, null, null, null, null, "sess_ui_block_test");
    }

    @AfterEach
    void tearDown() {
        ToolExecutionContext.clear();
    }

    @Test
    @DisplayName("TC-1.1 待办列表卡：overdueCount/specialCount 正确且按等待时长倒序")
    void listReviewTasksEmitsTodoListCard() {
        String tenDaysAgo = LocalDateTime.now().minusDays(10).format(TS);
        String oneDayAgo = LocalDateTime.now().minusDays(1).format(TS);
        server.expect(requestTo(BASE + "/task-center/task/todo-page?pageNo=1&pageSize=15"))
                .andExpect(method(org.springframework.http.HttpMethod.GET))
                .andRespond(withSuccess("""
                        {"code":0,"data":{"total":2,"list":[
                          {"id":"t1","title":"长期未审任务","categoryLabel":"资料备案","businessId":"9001",
                           "createTime":"%s","initiatorName":"张三","nodeType":"approval"},
                          {"id":"t2","title":"特殊流程任务","categoryLabel":"资料备案","businessId":"9002",
                           "createTime":"%s","initiatorName":"李四","nodeType":"approval"}
                        ]}}
                        """.formatted(tenDaysAgo, oneDayAgo), MediaType.APPLICATION_JSON));
        server.expect(requestTo(BASE + "/doc/ledger/get?id=9001"))
                .andRespond(withSuccess("{\"code\":0,\"data\":{\"id\":9001,\"status\":2,\"isSpecial\":false}}",
                        MediaType.APPLICATION_JSON));
        server.expect(requestTo(BASE + "/doc/ledger/get?id=9002"))
                .andRespond(withSuccess("{\"code\":0,\"data\":{\"id\":9002,\"status\":2,\"isSpecial\":true}}",
                        MediaType.APPLICATION_JSON));

        ListReviewTasksTool tool = new ListReviewTasksTool(client, support, audit, assembler);
        String text = tool.listReviewTasks("todo", null, null, "1001", "tok", "1", "conv_ui_block_test");

        assertThat(text).contains("共 2 条").contains("优先关注").doesNotContain("| # | 类别 |");
        AgentStreamEvent block = onlyUiBlock("REVIEW_TODO_LIST");
        @SuppressWarnings("unchecked")
        Map<String, Object> payload = (Map<String, Object>) block.getBlockPayload();
        @SuppressWarnings("unchecked")
        Map<String, Object> summary = (Map<String, Object>) payload.get("summary");
        assertThat(summary.get("total")).isEqualTo(2);
        assertThat(summary.get("overdueCount")).isEqualTo(1);
        assertThat(summary.get("specialCount")).isEqualTo(1);

        @SuppressWarnings("unchecked")
        List<Map<String, Object>> items = (List<Map<String, Object>>) payload.get("items");
        assertThat(items).hasSize(2);
        assertThat(items.get(0).get("taskId")).isEqualTo("t1"); // 等待 10 天排最前
        assertThat(items.get(0).get("overdue")).isEqualTo(true);
        assertThat(items.get(1).get("flowType")).isEqualTo("special");
        assertThat(block.getSessionId()).isEqualTo("sess_ui_block_test");
        assertThat(block.getToolName()).isEqualTo("listReviewTasks");
        server.verify();
    }

    @Test
    @DisplayName("TC-2.1 详情卡：按 nodeName 分组、合并待审行类别与上次退回标记")
    void getReviewDetailEmitsDetailCardGroupedByNode() {
        server.expect(requestTo(BASE + "/task-center/task/todo-page?pageNo=1&pageSize=20"))
                .andRespond(withSuccess("""
                        {"code":0,"data":{"total":1,"list":[
                          {"id":"t1","title":"项目A_前期_配套文件","categoryLabel":"资料备案","businessId":"9001",
                           "createTime":"2026-12-01 10:00:00","initiatorName":"张三","nodeType":"approval","approveStatus":1}
                        ]}}
                        """, MediaType.APPLICATION_JSON));
        server.expect(requestTo(BASE + "/doc/ledger/get?id=9001"))
                .andRespond(withSuccess("""
                        {"code":0,"data":{"id":9001,"docNumber":"DOC-1","projectName":"项目A",
                         "stageName":"前期","phaseName":"配套","status":2,"isSpecial":false,
                         "nodeGroups":[{"nodeId":"n1","nodeName":"立项节点","fileEntries":[
                           {"entryId":"e1","category":"项目建议书","notApplicable":1,"summary":""},
                           {"entryId":"e2","category":"用地批准书","notApplicable":0,"summary":"","fileName":""}
                         ]}]}}
                        """, MediaType.APPLICATION_JSON));
        server.expect(requestTo(BASE + "/system/auth/get-permission-info"))
                .andRespond(withSuccess("{\"code\":0,\"data\":{\"roles\":[\"pm_role\"]}}", MediaType.APPLICATION_JSON));
        server.expect(requestTo(BASE + "/system/dict-data/simple-list"))
                .andRespond(withSuccess("{\"code\":0,\"data\":[]}", MediaType.APPLICATION_JSON));
        server.expect(requestTo(BASE + "/doc/ledger-process/pm-opinion/list?ledgerId=9001"))
                .andRespond(withSuccess("""
                        {"code":0,"data":{"stats":{"obtained":1,"vacant":1,"notInvolved":0},"rows":[
                          {"entryId":"e1","category":"项目建议书","notApplicable":1,"summary":"尚在审批","pmOpinion":""},
                          {"entryId":"e2","category":"用地批准书","notApplicable":0,"summary":"已取得批文",
                           "fileName":"a.pdf","fileUrl":"http://file/a.pdf","auditStatus":2,"pmOpinion":"上次退回"}
                        ]}}
                        """, MediaType.APPLICATION_JSON));
        server.expect(requestTo(BASE + "/task-center/task/approve-check?taskId=t1"))
                .andRespond(withSuccess("{\"code\":0,\"data\":{\"isLastInNode\":true,\"approvalStrategy\":\"AND\"}}",
                        MediaType.APPLICATION_JSON));
        server.expect(requestTo(BASE + "/doc/ledger-process/audit-logs?ledgerId=9001"))
                .andRespond(withSuccess("""
                        {"code":0,"data":[{"endTime":"2026-12-01 10:00","nodeName":"部门审核",
                         "assigneeName":"后台管理员","approveStatus":2,"opinion":"请补正"}]}
                        """, MediaType.APPLICATION_JSON));
        server.expect(requestTo(BASE + "/task-center/task/approve-chain?taskId=t1"))
                .andRespond(withSuccess("""
                        {"code":0,"data":[{"nodeName":"发起人","assigneeNames":"张三","status":"completed"},
                         {"nodeName":"部门审核","assigneeNames":"后台管理员","status":"running"}]}
                        """, MediaType.APPLICATION_JSON));

        GetReviewDetailTool tool = new GetReviewDetailTool(client, support, audit, assembler);
        String text = tool.getReviewDetail("t1", "1001", "tok", "1", "conv_ui_block_test");

        assertThat(text).contains("详情卡").contains("空缺").contains("上次退回");
        AgentStreamEvent block = onlyUiBlock("REVIEW_DETAIL");
        @SuppressWarnings("unchecked")
        Map<String, Object> payload = (Map<String, Object>) block.getBlockPayload();
        assertThat(payload.get("taskId")).isEqualTo("t1");
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> nodes = (List<Map<String, Object>>) payload.get("nodes");
        assertThat(nodes).hasSize(1);
        assertThat(nodes.get(0).get("nodeName")).isEqualTo("立项节点");
        assertThat(nodes.get(0).get("defaultOpen")).isEqualTo(true); // 有空缺 → 默认展开

        @SuppressWarnings("unchecked")
        List<Map<String, Object>> items = (List<Map<String, Object>>) nodes.get(0).get("items");
        assertThat(items).hasSize(2);
        Map<String, Object> returnedRow = items.stream()
                .filter(it -> "e2".equals(it.get("entryId"))).findFirst().orElseThrow();
        // 以待审行事实为准：类别/摘要来自 pm-opinion，而非台账头空壳
        assertThat(returnedRow.get("category")).isEqualTo("用地批准书");
        assertThat(returnedRow.get("summary")).isEqualTo("已取得批文");
        assertThat(returnedRow.get("returned")).isEqualTo(true);
        assertThat(returnedRow.get("pmOpinion")).isEqualTo("上次退回");

        @SuppressWarnings("unchecked")
        List<String> risks = (List<String>) payload.get("risks");
        assertThat(risks).anyMatch(r -> r.contains("空缺"));
        assertThat(risks).anyMatch(r -> r.contains("上次退回"));
        server.verify();
    }

    @Test
    @DisplayName("TC-2.2 详情卡：特殊流程末位不再输出下级会签提示，且保留多文件节点分组")
    void getReviewDetailSpecialFlowMultiNodeOmitsNextApproverRisk() {
        server.expect(requestTo(BASE + "/task-center/task/todo-page?pageNo=1&pageSize=20"))
                .andRespond(withSuccess("""
                        {"code":0,"data":{"total":1,"list":[
                          {"id":"t2","title":"项目B_前期_立项决策","categoryLabel":"资料备案","businessId":"9002",
                           "createTime":"2026-12-01 10:00:00","initiatorName":"张三","nodeType":"approval","approveStatus":1}
                        ]}}
                        """, MediaType.APPLICATION_JSON));
        server.expect(requestTo(BASE + "/doc/ledger/get?id=9002"))
                .andRespond(withSuccess("""
                        {"code":0,"data":{"id":9002,"docNumber":"DOC-2","projectName":"项目B",
                         "stageName":"前期","phaseName":"立项决策","status":1,"isSpecial":true,
                         "nodeGroups":[
                           {"nodeId":"n1","nodeName":"立项节点","fileEntries":[
                             {"entryId":"e1","category":"项目建议书","notApplicable":0,"summary":"已上传","fileName":"a.pdf","fileUrl":"http://f/a.pdf"}
                           ]},
                           {"nodeId":"n2","nodeName":"环评节点","fileEntries":[
                             {"entryId":"e2","category":"环评批复","notApplicable":0,"summary":"已上传","fileName":"b.pdf","fileUrl":"http://f/b.pdf"}
                           ]}
                         ]}}
                        """, MediaType.APPLICATION_JSON));
        server.expect(requestTo(BASE + "/system/auth/get-permission-info"))
                .andRespond(withSuccess("{\"code\":0,\"data\":{\"roles\":[\"pm_role\"]}}", MediaType.APPLICATION_JSON));
        server.expect(requestTo(BASE + "/system/dict-data/simple-list"))
                .andRespond(withSuccess("{\"code\":0,\"data\":[]}", MediaType.APPLICATION_JSON));
        server.expect(requestTo(BASE + "/doc/ledger-process/pm-opinion/list?ledgerId=9002"))
                .andRespond(withSuccess("""
                        {"code":0,"data":{"stats":{"obtained":2,"vacant":0,"notInvolved":0},"rows":[
                          {"entryId":"e1","category":"项目建议书","notApplicable":0,"summary":"已上传","fileName":"a.pdf","fileUrl":"http://f/a.pdf","pmOpinion":""},
                          {"entryId":"e2","category":"环评批复","notApplicable":0,"summary":"已上传","fileName":"b.pdf","fileUrl":"http://f/b.pdf","pmOpinion":""}
                        ]}}
                        """, MediaType.APPLICATION_JSON));
        server.expect(requestTo(BASE + "/task-center/task/approve-check?taskId=t2"))
                .andRespond(withSuccess("{\"code\":0,\"data\":{\"isLastInNode\":true,\"approvalStrategy\":\"AND\"}}",
                        MediaType.APPLICATION_JSON));
        server.expect(requestTo(BASE + "/doc/ledger-process/audit-logs?ledgerId=9002"))
                .andRespond(withSuccess("{\"code\":0,\"data\":[]}", MediaType.APPLICATION_JSON));
        server.expect(requestTo(BASE + "/task-center/task/approve-chain?taskId=t2"))
                .andRespond(withSuccess("{\"code\":0,\"data\":[]}", MediaType.APPLICATION_JSON));

        GetReviewDetailTool tool = new GetReviewDetailTool(client, support, audit, assembler);
        tool.getReviewDetail("t2", "1001", "tok", "1", "conv_ui_block_test");

        AgentStreamEvent block = onlyUiBlock("REVIEW_DETAIL");
        @SuppressWarnings("unchecked")
        Map<String, Object> payload = (Map<String, Object>) block.getBlockPayload();
        @SuppressWarnings("unchecked")
        List<String> risks = (List<String>) payload.get("risks");
        assertThat(risks).noneMatch(r -> r.contains("通过后需指定下级会签审批人"));

        @SuppressWarnings("unchecked")
        List<Map<String, Object>> nodes = (List<Map<String, Object>>) payload.get("nodes");
        assertThat(nodes).hasSize(2);
        assertThat(nodes.get(0).get("nodeName")).isEqualTo("立项节点");
        assertThat(nodes.get(1).get("nodeName")).isEqualTo("环评节点");
        server.verify();
    }

    // ────────────────────────── 块 2：v3 待办（facets/行富化/filter）──────────────────────────

    @Test
    @DisplayName("块2-1 待办 v3：四桶互斥保留 + facets 六维 + 行内标签/速报透出，v1/v2 字段全保留")
    void listReviewTasksEmitsTodoListV2Buckets() {
        String twoDaysAgo = LocalDateTime.now().minusDays(2).format(TS);
        String threeDaysAgo = LocalDateTime.now().minusDays(3).format(TS);
        server.expect(requestTo(BASE + "/task-center/task/todo-page?pageNo=1&pageSize=15"))
                .andRespond(withSuccess("""
                        {"code":0,"data":{"total":2,"list":[
                          {"id":"t1","title":"重提任务","categoryLabel":"资料备案","businessId":"9011",
                           "createTime":"%s","initiatorName":"张三","nodeType":"approval","partialFlag":true},
                          {"id":"t2","title":"常规任务","categoryLabel":"资料备案","businessId":"9012",
                           "createTime":"%s","initiatorName":"李四","nodeType":"approval","partialFlag":false}
                        ]}}
                        """.formatted(twoDaysAgo, threeDaysAgo), MediaType.APPLICATION_JSON));
        server.expect(requestTo(BASE + "/doc/ledger/get?id=9011"))
                .andRespond(withSuccess("{\"code\":0,\"data\":{\"id\":9011,\"status\":1,\"isSpecial\":false}}",
                        MediaType.APPLICATION_JSON));
        server.expect(requestTo(BASE + "/doc/ledger/get?id=9012"))
                .andRespond(withSuccess("{\"code\":0,\"data\":{\"id\":9012,\"status\":1,\"isSpecial\":false}}",
                        MediaType.APPLICATION_JSON));
        cacheStore.upsertSummary(summary("t2", "9012", "P4_NORMAL",
                "共 3 份：🟢2 🟡1 🔴0，拟办 PARTIAL_APPROVE", 2, 1, 0, "[]", "[]"));

        ListReviewTasksTool tool = new ListReviewTasksTool(client, support, audit, assembler);
        String text = tool.listReviewTasks("todo", null, null, "1001", "tok", "1", "conv_ui_block_test");

        AgentStreamEvent block = onlyUiBlock("REVIEW_TODO_LIST");
        @SuppressWarnings("unchecked")
        Map<String, Object> payload = (Map<String, Object>) block.getBlockPayload();
        assertThat(payload.get("version")).isEqualTo(3);

        @SuppressWarnings("unchecked")
        Map<String, Object> summary = (Map<String, Object>) payload.get("summary");
        assertThat(summary.get("total")).isEqualTo(2);
        assertThat(summary.get("initialFilter")).isEqualTo("all");
        @SuppressWarnings("unchecked")
        Map<String, Object> buckets = (Map<String, Object>) summary.get("buckets");
        assertThat(buckets.get("P1_RESUBMIT")).isEqualTo(1);
        assertThat(buckets.get("P2_OVERDUE")).isEqualTo(0);
        assertThat(buckets.get("P3_SPECIAL")).isEqualTo(0);
        assertThat(buckets.get("P4_NORMAL")).isEqualTo(1);
        int bucketSum = ((Number) buckets.get("P1_RESUBMIT")).intValue()
                + ((Number) buckets.get("P2_OVERDUE")).intValue()
                + ((Number) buckets.get("P3_SPECIAL")).intValue()
                + ((Number) buckets.get("P4_NORMAL")).intValue();
        assertThat(bucketSum).isEqualTo(((Number) summary.get("total")).intValue());

        @SuppressWarnings("unchecked")
        List<Map<String, Object>> items = (List<Map<String, Object>>) payload.get("items");
        assertThat(items).hasSize(2);
        Map<String, Map<String, Object>> byTask = new LinkedHashMap<>();
        items.forEach(it -> byTask.put(String.valueOf(it.get("taskId")), it));

        // 无缓存的重提行：服务端兜底归 P1，且暂无预审进度
        Map<String, Object> resubmit = byTask.get("t1");
        assertThat(resubmit.get("bucketCode")).isEqualTo("P1_RESUBMIT");
        assertThat(resubmit.get("precheckStatus")).isEqualTo("NONE");
        @SuppressWarnings("unchecked")
        List<String> resubmitTags = (List<String>) resubmit.get("tags");
        assertThat(resubmitTags).contains("二次重提");
        assertThat(resubmit.get("doneEntries")).isEqualTo(0);
        assertThat(resubmit.get("totalEntries")).isEqualTo(0);
        assertThat(resubmit.get("ledgerId")).isEqualTo("9011");
        // v1 字段全保留
        assertThat(resubmit.get("title")).isEqualTo("重提任务");
        assertThat(resubmit.get("categoryLabel")).isEqualTo("资料备案");
        assertThat(resubmit.get("flowType")).isEqualTo("normal");
        assertThat(resubmit.get("initiatorName")).isEqualTo("张三");
        assertThat(resubmit.get("waitingDays")).isEqualTo(2L);
        assertThat(resubmit.get("overdue")).isEqualTo(false);
        assertThat(resubmit.get("nodeType")).isEqualTo("approval");
        // v3 未预审行：风险/拟办恒空，partialFlag 透出
        assertThat(resubmit.get("partialFlag")).isEqualTo(true);
        assertThat(resubmit.get("hasRisk")).isEqualTo(false);
        assertThat(resubmit.get("overallAction")).isEqualTo("");
        assertThat(resubmit.get("overallActionLabel")).isEqualTo("");

        // 有 summary 的行：bucketCode/速报/红黄绿计数透出（历史英文枚举已清洗为中文）
        Map<String, Object> cached = byTask.get("t2");
        assertThat(cached.get("bucketCode")).isEqualTo("P4_NORMAL");
        assertThat(cached.get("precheckStatus")).isEqualTo("DONE");
        assertThat(cached.get("coverBrief")).isEqualTo("共 3 份：🟢2 🟡1 🔴0，拟办 建议部分通过");
        assertThat(cached.get("greenCount")).isEqualTo(2);
        assertThat(cached.get("yellowCount")).isEqualTo(1);
        assertThat(cached.get("redCount")).isEqualTo(0);
        assertThat(cached.get("title")).isEqualTo("常规任务");
        assertThat(cached.get("initiatorName")).isEqualTo("李四");
        assertThat(cached.get("waitingDays")).isEqualTo(3L);
        // v3 完成态：风险标记 + 拟办枚举原值 + 中文标签
        assertThat(cached.get("hasRisk")).isEqualTo(true);
        assertThat(cached.get("overallAction")).isEqualTo("PARTIAL_APPROVE");
        assertThat(cached.get("overallActionLabel")).isEqualTo("建议部分通过");

        // 正文：不再复述四桶分拣，改为态势数字 + 工作台提示
        assertThat(text).contains("共 2 条").contains("检出风险 1 条").contains("待预审 1 条");
        assertThat(text).contains("已在右侧工作台展开待办队列");
        assertThat(text).doesNotContain("分拣：二次重提");
        server.verify();
    }

    @Test
    @DisplayName("块2-2 待办批量查询：summary / Job 各只查一次（无 N+1）")
    void listReviewTasksQueriesPrecheckCacheOncePerBatch() {
        CountingCacheStore countingCache = new CountingCacheStore(precheckDs);
        CountingJobStore countingJobs = new CountingJobStore(precheckDs);
        ReviewPrecheckViewAssembler countingAssembler = newAssembler(countingCache, countingJobs);

        String oneDayAgo = LocalDateTime.now().minusDays(1).format(TS);
        String twoDaysAgo = LocalDateTime.now().minusDays(2).format(TS);
        server.expect(requestTo(BASE + "/task-center/task/todo-page?pageNo=1&pageSize=15"))
                .andRespond(withSuccess("""
                        {"code":0,"data":{"total":2,"list":[
                          {"id":"t1","title":"任务一","categoryLabel":"资料备案","businessId":"9021",
                           "createTime":"%s","initiatorName":"张三","nodeType":"approval"},
                          {"id":"t2","title":"任务二","categoryLabel":"资料备案","businessId":"9022",
                           "createTime":"%s","initiatorName":"李四","nodeType":"approval"}
                        ]}}
                        """.formatted(oneDayAgo, twoDaysAgo), MediaType.APPLICATION_JSON));
        server.expect(requestTo(BASE + "/doc/ledger/get?id=9021"))
                .andRespond(withSuccess("{\"code\":0,\"data\":{\"id\":9021,\"status\":1,\"isSpecial\":false}}",
                        MediaType.APPLICATION_JSON));
        server.expect(requestTo(BASE + "/doc/ledger/get?id=9022"))
                .andRespond(withSuccess("{\"code\":0,\"data\":{\"id\":9022,\"status\":1,\"isSpecial\":false}}",
                        MediaType.APPLICATION_JSON));

        ListReviewTasksTool tool = new ListReviewTasksTool(client, support, audit, countingAssembler);
        tool.listReviewTasks("todo", null, null, "1001", "tok", "1", "conv_ui_block_test");

        assertThat(countingCache.summaryBatchCalls).isEqualTo(1);
        assertThat(countingJobs.latestBatchCalls).isEqualTo(1);
        server.verify();
    }

    @Test
    @DisplayName("块2-9 待办 v3：非互斥 facets（同一任务既超期又特殊两项均计数）+ 行富化字段 + 中文拟办")
    void listReviewTasksEmitsTodoListV3NonExclusiveFacetsAndEnrichedFields() {
        String tenDaysAgo = LocalDateTime.now().minusDays(10).format(TS);
        String twoDaysAgo = LocalDateTime.now().minusDays(2).format(TS);
        String oneDayAgo = LocalDateTime.now().minusDays(1).format(TS);
        server.expect(requestTo(BASE + "/task-center/task/todo-page?pageNo=1&pageSize=15"))
                .andRespond(withSuccess("""
                        {"code":0,"data":{"total":3,"list":[
                          {"id":"t1","title":"锦江医院二期_施工准备","categoryLabel":"资料备案","businessId":"9031",
                           "createTime":"%s","initiatorName":"王五","nodeType":"approval","nodeName":"部门审核","partialFlag":true},
                          {"id":"t2","title":"锦江医院三期_配套","categoryLabel":"资料备案","businessId":"9032",
                           "createTime":"%s","initiatorName":"李四","nodeType":"approval","nodeName":"PM审核","partialFlag":false},
                          {"id":"t3","title":"项目C_立项","categoryLabel":"资料备案","businessId":"9033",
                           "createTime":"%s","initiatorName":"赵六","nodeType":"approval","partialFlag":false}
                        ]}}
                        """.formatted(tenDaysAgo, twoDaysAgo, oneDayAgo), MediaType.APPLICATION_JSON));
        server.expect(requestTo(BASE + "/doc/ledger/get?id=9031"))
                .andRespond(withSuccess("""
                        {"code":0,"data":{"id":9031,"projectName":"锦江医院二期工程",
                         "docNumber":"DOC-XM20260915-1031-002","stageName":"施工准备","phaseName":"开工前报审",
                         "status":1,"isSpecial":true}}
                        """, MediaType.APPLICATION_JSON));
        server.expect(requestTo(BASE + "/doc/ledger/get?id=9032"))
                .andRespond(withSuccess("""
                        {"code":0,"data":{"id":9032,"projectName":"锦江医院三期工程",
                         "docNumber":"DOC-XM20260915-1032-002","stageName":"","phaseName":"配套",
                         "status":1,"isSpecial":false}}
                        """, MediaType.APPLICATION_JSON));
        server.expect(requestTo(BASE + "/doc/ledger/get?id=9033"))
                .andRespond(withSuccess("""
                        {"code":0,"data":{"id":9033,"projectName":"项目C","docNumber":"DOC-C",
                         "stageName":"","phaseName":"","status":1,"isSpecial":false}}
                        """, MediaType.APPLICATION_JSON));
        // t2 已完成预审且含黄灯风险；历史速报旧英文枚举应被清洗
        cacheStore.upsertSummary(summary("t2", "9032", "P4_NORMAL",
                "共 2 份：🟢1 🟡1 🔴0，拟办 PARTIAL_APPROVE", 1, 1, 0, "[]", "[]"));

        ListReviewTasksTool tool = new ListReviewTasksTool(client, support, audit, assembler);
        String text = tool.listReviewTasks("todo", null, null, "1001", "tok", "1", "conv_ui_block_test");

        AgentStreamEvent block = onlyUiBlock("REVIEW_TODO_LIST");
        @SuppressWarnings("unchecked")
        Map<String, Object> payload = (Map<String, Object>) block.getBlockPayload();
        assertThat(payload.get("version")).isEqualTo(3);

        @SuppressWarnings("unchecked")
        Map<String, Object> summary = (Map<String, Object>) payload.get("summary");
        assertThat(summary.get("total")).isEqualTo(3);
        assertThat(summary.get("initialFilter")).isEqualTo("all");
        // 兼容字段与 facets 同源：全量口径
        assertThat(summary.get("overdueCount")).isEqualTo(1);
        assertThat(summary.get("specialCount")).isEqualTo(1);

        @SuppressWarnings("unchecked")
        Map<String, Object> facets = (Map<String, Object>) summary.get("facets");
        assertThat(facets.get("all")).isEqualTo(3);
        assertThat(facets.get("risk")).isEqualTo(1);        // t2 黄灯 1
        assertThat(facets.get("resubmit")).isEqualTo(1);    // t1 partialFlag
        // 非互斥：同一任务（t1）既超期又特殊，两个维度各自计入（互斥四桶做不到 1 个任务贡献 2 维）
        assertThat(facets.get("overdue")).isEqualTo(1);
        assertThat(facets.get("special")).isEqualTo(1);
        assertThat(((Number) facets.get("overdue")).intValue()
                + ((Number) facets.get("special")).intValue())
                .isEqualTo(2);
        assertThat(facets.get("unprechecked")).isEqualTo(2); // t1/t3 无预审

        @SuppressWarnings("unchecked")
        Map<String, Object> buckets = (Map<String, Object>) summary.get("buckets");
        int bucketSum = ((Number) buckets.get("P1_RESUBMIT")).intValue()
                + ((Number) buckets.get("P2_OVERDUE")).intValue()
                + ((Number) buckets.get("P3_SPECIAL")).intValue()
                + ((Number) buckets.get("P4_NORMAL")).intValue();
        assertThat(bucketSum).isEqualTo(3); // 互斥四桶仍严格等于总数（向后兼容）

        @SuppressWarnings("unchecked")
        List<Map<String, Object>> items = (List<Map<String, Object>>) payload.get("items");
        assertThat(items).hasSize(3);
        Map<String, Map<String, Object>> byTask = new LinkedHashMap<>();
        items.forEach(it -> byTask.put(String.valueOf(it.get("taskId")), it));

        // t1：超期 + 特殊流程 + 二次重提，富化字段全部透出，未预审 → 无风险/无拟办
        Map<String, Object> overdueSpecial = byTask.get("t1");
        assertThat(overdueSpecial.get("flowType")).isEqualTo("special");
        assertThat(overdueSpecial.get("overdue")).isEqualTo(true);
        assertThat(overdueSpecial.get("projectName")).isEqualTo("锦江医院二期工程");
        assertThat(overdueSpecial.get("docNumber")).isEqualTo("DOC-XM20260915-1031-002");
        assertThat(overdueSpecial.get("stageName")).isEqualTo("施工准备"); // 不做无谓拼接
        assertThat(overdueSpecial.get("nodeName")).isEqualTo("部门审核");
        assertThat(overdueSpecial.get("partialFlag")).isEqualTo(true);
        assertThat(overdueSpecial.get("precheckStatus")).isEqualTo("NONE");
        assertThat(overdueSpecial.get("hasRisk")).isEqualTo(false);
        assertThat(overdueSpecial.get("overallAction")).isEqualTo("");
        assertThat(overdueSpecial.get("overallActionLabel")).isEqualTo("");

        // t2：stageName 空 → 取 phaseName；黄灯风险 + 中文拟办标签，速报英文枚举已清洗
        Map<String, Object> risky = byTask.get("t2");
        assertThat(risky.get("stageName")).isEqualTo("配套");
        assertThat(risky.get("nodeName")).isEqualTo("PM审核");
        assertThat(risky.get("hasRisk")).isEqualTo(true);
        assertThat(risky.get("overallAction")).isEqualTo("PARTIAL_APPROVE");
        assertThat(risky.get("overallActionLabel")).isEqualTo("建议部分通过");
        assertThat(risky.get("coverBrief")).isEqualTo("共 2 份：🟢1 🟡1 🔴0，拟办 建议部分通过");

        // t3：阶段名全空 → 空串
        assertThat(byTask.get("t3").get("stageName")).isEqualTo("");
        assertThat(byTask.get("t3").get("docNumber")).isEqualTo("DOC-C");

        // 正文态势概述使用全量 facets，不再复述四桶分拣
        assertThat(text).contains("共 3 条").contains("检出风险 1 条").contains("超期 1 条")
                .contains("特殊流程 1 条").contains("待预审 2 条");
        assertThat(text).contains("已在右侧工作台展开待办队列");
        assertThat(text).doesNotContain("分拣：二次重提");
        server.verify();
    }

    @Test
    @DisplayName("块2-10 filter=special 直达筛选：items 只留特殊流程，facets/total 仍为全量口径")
    void listReviewTasksFiltersBySpecialKeepingFullFacets() {
        String tenDaysAgo = LocalDateTime.now().minusDays(10).format(TS);
        String oneDayAgo = LocalDateTime.now().minusDays(1).format(TS);
        server.expect(requestTo(BASE + "/task-center/task/todo-page?pageNo=1&pageSize=15"))
                .andRespond(withSuccess("""
                        {"code":0,"data":{"total":2,"list":[
                          {"id":"t1","title":"特殊流程任务","categoryLabel":"资料备案","businessId":"9041",
                           "createTime":"%s","initiatorName":"张三","nodeType":"approval"},
                          {"id":"t2","title":"常规任务","categoryLabel":"资料备案","businessId":"9042",
                           "createTime":"%s","initiatorName":"李四","nodeType":"approval"}
                        ]}}
                        """.formatted(tenDaysAgo, oneDayAgo), MediaType.APPLICATION_JSON));
        server.expect(requestTo(BASE + "/doc/ledger/get?id=9041"))
                .andRespond(withSuccess("{\"code\":0,\"data\":{\"id\":9041,\"status\":1,\"isSpecial\":true}}",
                        MediaType.APPLICATION_JSON));
        server.expect(requestTo(BASE + "/doc/ledger/get?id=9042"))
                .andRespond(withSuccess("{\"code\":0,\"data\":{\"id\":9042,\"status\":1,\"isSpecial\":false}}",
                        MediaType.APPLICATION_JSON));

        ListReviewTasksTool tool = new ListReviewTasksTool(client, support, audit, assembler);
        String text = tool.listReviewTasks("todo", null, "special", "1001", "tok", "1", "conv_ui_block_test");

        @SuppressWarnings("unchecked")
        Map<String, Object> payload = (Map<String, Object>) onlyUiBlock("REVIEW_TODO_LIST").getBlockPayload();
        @SuppressWarnings("unchecked")
        Map<String, Object> summary = (Map<String, Object>) payload.get("summary");
        assertThat(summary.get("initialFilter")).isEqualTo("special");
        // items 被过滤为 1 条，但 total/facets 仍是全量 2 条（统计不缩水）
        assertThat(summary.get("total")).isEqualTo(2);
        @SuppressWarnings("unchecked")
        Map<String, Object> facets = (Map<String, Object>) summary.get("facets");
        assertThat(facets.get("all")).isEqualTo(2);
        assertThat(facets.get("special")).isEqualTo(1);
        assertThat(facets.get("overdue")).isEqualTo(1);

        @SuppressWarnings("unchecked")
        List<Map<String, Object>> items = (List<Map<String, Object>>) payload.get("items");
        assertThat(items).hasSize(1);
        assertThat(items.get(0).get("taskId")).isEqualTo("t1");

        assertThat(text).contains("共 2 条").contains("当前视图 1 条").contains("筛选：特殊流程");
        server.verify();
    }

    @Test
    @DisplayName("块2-11 filter 非法值静默降级 all：initialFilter=all 且 items 不缩水")
    void listReviewTasksFallsBackToAllForInvalidFilter() {
        String oneDayAgo = LocalDateTime.now().minusDays(1).format(TS);
        server.expect(requestTo(BASE + "/task-center/task/todo-page?pageNo=1&pageSize=15"))
                .andRespond(withSuccess("""
                        {"code":0,"data":{"total":1,"list":[
                          {"id":"t1","title":"常规任务","categoryLabel":"资料备案","businessId":"9051",
                           "createTime":"%s","initiatorName":"张三","nodeType":"approval"}
                        ]}}
                        """.formatted(oneDayAgo), MediaType.APPLICATION_JSON));
        server.expect(requestTo(BASE + "/doc/ledger/get?id=9051"))
                .andRespond(withSuccess("{\"code\":0,\"data\":{\"id\":9051,\"status\":1,\"isSpecial\":false}}",
                        MediaType.APPLICATION_JSON));

        ListReviewTasksTool tool = new ListReviewTasksTool(client, support, audit, assembler);
        String text = tool.listReviewTasks("todo", null, "NOT_A_FILTER", "1001", "tok", "1", "conv_ui_block_test");

        @SuppressWarnings("unchecked")
        Map<String, Object> payload = (Map<String, Object>) onlyUiBlock("REVIEW_TODO_LIST").getBlockPayload();
        @SuppressWarnings("unchecked")
        Map<String, Object> summary = (Map<String, Object>) payload.get("summary");
        assertThat(summary.get("initialFilter")).isEqualTo("all");
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> items = (List<Map<String, Object>>) payload.get("items");
        assertThat(items).hasSize(1);
        assertThat(text).doesNotContain("筛选：");
        server.verify();
    }

    @Test
    @DisplayName("块2-12 keyword 覆盖富化字段：按台账编号/项目名命中（富化后再过滤）")
    void listReviewTasksMatchesKeywordAgainstEnrichedFields() {
        String oneDayAgo = LocalDateTime.now().minusDays(1).format(TS);
        server.expect(requestTo(BASE + "/task-center/task/todo-page?pageNo=1&pageSize=15"))
                .andRespond(withSuccess("""
                        {"code":0,"data":{"total":2,"list":[
                          {"id":"t1","title":"锦江医院二期_施工准备","categoryLabel":"资料备案","businessId":"9061",
                           "createTime":"%s","initiatorName":"张三","nodeType":"approval"},
                          {"id":"t2","title":"无关任务","categoryLabel":"资料备案","businessId":"9062",
                           "createTime":"%s","initiatorName":"李四","nodeType":"approval"}
                        ]}}
                        """.formatted(oneDayAgo, oneDayAgo), MediaType.APPLICATION_JSON));
        server.expect(requestTo(BASE + "/doc/ledger/get?id=9061"))
                .andRespond(withSuccess("""
                        {"code":0,"data":{"id":9061,"projectName":"锦江医院二期工程",
                         "docNumber":"DOC-XM20260915-1061-002","status":1,"isSpecial":false}}
                        """, MediaType.APPLICATION_JSON));
        server.expect(requestTo(BASE + "/doc/ledger/get?id=9062"))
                .andRespond(withSuccess("""
                        {"code":0,"data":{"id":9062,"projectName":"其他项目","docNumber":"DOC-OTHER",
                         "status":1,"isSpecial":false}}
                        """, MediaType.APPLICATION_JSON));

        ListReviewTasksTool tool = new ListReviewTasksTool(client, support, audit, assembler);
        // 台账编号在富化数据里，关键词小写命中（证明过滤发生在富化之后）
        tool.listReviewTasks("todo", "doc-xm20260915-1061", null, "1001", "tok", "1", "conv_ui_block_test");

        @SuppressWarnings("unchecked")
        Map<String, Object> payload = (Map<String, Object>) onlyUiBlock("REVIEW_TODO_LIST").getBlockPayload();
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> items = (List<Map<String, Object>>) payload.get("items");
        assertThat(items).hasSize(1);
        assertThat(items.get(0).get("taskId")).isEqualTo("t1");
        @SuppressWarnings("unchecked")
        Map<String, Object> summary = (Map<String, Object>) payload.get("summary");
        // 关键字只影响当前视图，不影响全量统计
        assertThat(summary.get("total")).isEqualTo(2);
        server.verify();
    }

    // ────────────────────────── 块 2：v2 详情体检单 ──────────────────────────

    @Test
    @DisplayName("块2-3 详情 v2：focus/normal 分层（returned 置顶）、灯色注入与 PM 拟办 partial")
    void getReviewDetailEmitsPrecheckV2Layers() {
        expectDetailBase("t3", "9003", """
                {"code":0,"data":{"id":9003,"docNumber":"DOC-3","projectName":"项目C",
                 "projectId":"2001","phaseId":"3001","stageName":"前期","phaseName":"配套","status":1,"isSpecial":false,
                 "nodeGroups":[{"nodeId":"n1","nodeName":"立项节点","fileEntries":[
                   {"entryId":"e1","category":"可研批复","notApplicable":0,"summary":"已取得批文"},
                   {"entryId":"e2","category":"用地批准书","notApplicable":0,"summary":"已取得批文"},
                   {"entryId":"e3","category":"环评批复","notApplicable":0,"summary":"已取得批文"}
                 ]}]}}
                """, pmRoles());
        stubPmOpinionRows("9003", """
                {"code":0,"data":{"stats":{"obtained":3,"vacant":0,"notInvolved":0},"rows":[
                  {"entryId":"e1","category":"可研批复","notApplicable":0,"summary":"已取得批文","pmOpinion":""},
                  {"entryId":"e2","category":"用地批准书","notApplicable":0,"summary":"已取得批文","auditStatus":2,"pmOpinion":"上次退回"},
                  {"entryId":"e3","category":"环评批复","notApplicable":0,"summary":"已取得批文","pmOpinion":""}
                ]}}
                """);
        stubDepts();

        PrecheckEntryResult e1 = insertEntry("9003", "e1", "可研批复", "RED", "REJECT",
                "批文文号与摘要不一致", "请核正文号后补正。", "DONE", "ELECTRONIC", "[\"历史：文号不符\"]");
        PrecheckEntryResult e2 = insertEntry("9003", "e2", "用地批准书", "GREEN", "APPROVE",
                "上次退回的第8页缺章已补充双方红章", "问题已补正，同意通过。", "DONE", "ELECTRONIC", "[]");
        PrecheckEntryResult e3 = insertEntry("9003", "e3", "环评批复", "GREEN", "APPROVE",
                "[第1页] 批复文号一致", "资料已复核，通过。", "DONE", "ELECTRONIC", "[]");
        cacheStore.upsertSummary(summaryWithEntries("t3", "9003", "P1_RESUBMIT", 2, 0, 1,
                List.of(e1.getId(), e2.getId(), e3.getId())));

        GetReviewDetailTool tool = new GetReviewDetailTool(client, support, audit, assembler);
        String text = tool.getReviewDetail("t3", "1001", "tok", "1", "conv_ui_block_test");

        assertThat(text).contains("AI 预审：🟢2 🟡0 🔴1");
        AgentStreamEvent block = onlyUiBlock("REVIEW_DETAIL");
        @SuppressWarnings("unchecked")
        Map<String, Object> payload = (Map<String, Object>) block.getBlockPayload();
        assertThat(payload.get("version")).isEqualTo(2);
        // 既有 v1 字段与结构原样保留
        assertThat(payload).containsKeys("taskId", "ledgerId", "docLedger", "basicInfo",
                "risks", "nodes", "chain", "auditLogs", "precheck");

        @SuppressWarnings("unchecked")
        Map<String, Object> precheck = (Map<String, Object>) payload.get("precheck");
        assertThat(precheck.get("status")).isEqualTo("DONE");
        assertThat(precheck.get("greenCount")).isEqualTo(2);
        assertThat(precheck.get("yellowCount")).isEqualTo(0);
        assertThat(precheck.get("redCount")).isEqualTo(1);
        assertThat(precheck.get("degradedCount")).isEqualTo(0);
        assertThat(precheck.get("defaultOverallAction")).isEqualTo("partial");
        assertThat(precheck.get("defaultOverallOpinion")).isEqualTo("部分通过。");

        @SuppressWarnings("unchecked")
        List<Map<String, Object>> focus = (List<Map<String, Object>>) precheck.get("focusItems");
        assertThat(focus).hasSize(2);
        // 上次退回项置顶（即便已变绿），RED 其次
        assertThat(focus.get(0).get("entryId")).isEqualTo("e2");
        assertThat(focus.get(0).get("returned")).isEqualTo(true);
        assertThat(focus.get(0).get("lightColor")).isEqualTo("GREEN");
        assertThat(focus.get(0).get("tagText")).isEqualTo("上次退回 · 二次重提已补正");
        assertThat(focus.get(0).get("tagLevel")).isEqualTo("green");
        assertThat(focus.get(0).get("rowNo")).isEqualTo(2);
        assertThat(focus.get(1).get("entryId")).isEqualTo("e1");
        assertThat(focus.get(1).get("lightColor")).isEqualTo("RED");
        assertThat(focus.get(1).get("defaultPass")).isEqualTo(false);
        assertThat(focus.get(1).get("rowNo")).isEqualTo(1);
        assertThat(String.valueOf(focus.get(1).get("evidence"))).contains("文号");
        assertThat((List<?>) focus.get(1).get("historyTips")).isNotEmpty();

        @SuppressWarnings("unchecked")
        List<Map<String, Object>> normal = (List<Map<String, Object>>) precheck.get("normalItems");
        assertThat(normal).hasSize(1);
        assertThat(normal.get(0).get("entryId")).isEqualTo("e3");
        assertThat(normal.get(0).get("lightColor")).isEqualTo("GREEN");

        @SuppressWarnings("unchecked")
        List<Map<String, Object>> depts = (List<Map<String, Object>>) precheck.get("depts");
        assertThat(depts).hasSize(2);
        assertThat(depts.get(0).get("deptId")).isEqualTo("10");
        assertThat(depts.get(0).get("name")).isEqualTo("法务部");

        // nodes 既有结构内注入灯色（供台账全貌抽屉）
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> nodes = (List<Map<String, Object>>) payload.get("nodes");
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> nodeItems = (List<Map<String, Object>>) nodes.get(0).get("items");
        Map<String, Object> redNodeItem = nodeItems.stream()
                .filter(it -> "e1".equals(it.get("entryId"))).findFirst().orElseThrow();
        assertThat(redNodeItem.get("lightColor")).isEqualTo("RED");
        server.verify();
    }

    @Test
    @DisplayName("块2-3b 孤儿缓存条目（entryId 未命中待审行）不渲染不计数，不注入灯色")
    void getReviewDetailDropsOrphanCacheEntries() {
        expectDetailBase("t9", "9009", """
                {"code":0,"data":{"id":9009,"docNumber":"DOC-9","projectName":"项目I",
                 "projectId":"2009","phaseId":"3009","stageName":"前期","phaseName":"配套","status":1,"isSpecial":false,
                 "nodeGroups":[{"nodeId":"n1","nodeName":"立项节点","fileEntries":[
                   {"entryId":"e1","category":"工程前期建安工程投资估算","notApplicable":1,"summary":""},
                   {"entryId":"e0","category":"工程前期建安工程投资估算","notApplicable":1,"summary":""}
                 ]}]}}
                """, pmRoles());
        // 主平台待审清单只返回 e1（e0 为重提后同类别遗留旧条目，已被待审口径过滤）
        stubPmOpinionRows("9009", """
                {"code":0,"data":{"stats":{"obtained":0,"vacant":1,"notInvolved":0},"rows":[
                  {"entryId":"e1","category":"工程前期建安工程投资估算","notApplicable":1,"summary":"","pmOpinion":""}
                ]}}
                """);
        stubDepts();

        // 预审按台账全量枚举，同类别两条都进了缓存且都是红灯（文案一致）
        PrecheckEntryResult e1 = insertEntry("9009", "e1", "工程前期建安工程投资估算", "RED", "REJECT",
                "条目标记空缺且未附佐证材料", "该材料尚未取得，请补齐后重新提交。", "DONE", "VACANT", "[]");
        PrecheckEntryResult e0 = insertEntry("9009", "e0", "工程前期建安工程投资估算", "RED", "REJECT",
                "条目标记空缺且未附佐证材料", "该材料尚未取得，请补齐后重新提交。", "DONE", "VACANT", "[]");
        cacheStore.upsertSummary(summaryWithEntries("t9", "9009", "P1_RESUBMIT", 0, 0, 2,
                List.of(e0.getId(), e1.getId())));

        GetReviewDetailTool tool = new GetReviewDetailTool(client, support, audit, assembler);
        String text = tool.getReviewDetail("t9", "1001", "tok", "1", "conv_ui_block_test");

        // 体检单口径与待审清单严格一致：孤儿 e0 不渲染、不计数
        assertThat(text).contains("待审 1 项").contains("AI 预审：🟢0 🟡0 🔴1");
        AgentStreamEvent block = onlyUiBlock("REVIEW_DETAIL");
        @SuppressWarnings("unchecked")
        Map<String, Object> payload = (Map<String, Object>) block.getBlockPayload();
        @SuppressWarnings("unchecked")
        Map<String, Object> precheck = (Map<String, Object>) payload.get("precheck");
        assertThat(precheck.get("redCount")).isEqualTo(1);
        assertThat(precheck.get("totalEntries")).isEqualTo(1);
        List<Map<String, Object>> focus = itemList(precheck.get("focusItems"));
        assertThat(focus).hasSize(1);
        assertThat(focus.get(0).get("entryId")).isEqualTo("e1");
        assertThat(focus.get(0).get("rowNo")).isEqualTo(1);
        assertThat((List<?>) precheck.get("normalItems")).isEmpty();
        // 台账全貌 nodes：孤儿条目不再注入红灯（保持 v1 素行），真实待审行照常注入
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> nodes = (List<Map<String, Object>>) payload.get("nodes");
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> nodeItems = (List<Map<String, Object>>) nodes.get(0).get("items");
        assertThat(nodeItems.stream().filter(it -> "e0".equals(it.get("entryId"))).findFirst().orElseThrow())
                .doesNotContainKey("lightColor");
        assertThat(nodeItems.stream().filter(it -> "e1".equals(it.get("entryId"))).findFirst().orElseThrow())
                .containsEntry("lightColor", "RED");
        server.verify();
    }

    @Test
    @DisplayName("块2-4 详情非 PM：存在红灯 → 拟办退回发起人并预填红项说明")
    void getReviewDetailNonPmRejectsWhenRedExists() {
        expectDetailBase("t4", "9004", """
                {"code":0,"data":{"id":9004,"docNumber":"DOC-4","projectName":"项目D",
                 "projectId":"2002","phaseId":"3002","stageName":"前期","phaseName":"配套","status":1,"isSpecial":false,
                 "nodeGroups":[{"nodeId":"n1","nodeName":"立项节点","fileEntries":[
                   {"entryId":"e1","category":"可研批复","notApplicable":0,"summary":"已取得批文"},
                   {"entryId":"e2","category":"环评批复","notApplicable":0,"summary":"已取得批文"}
                 ]}]}}
                """, "{\"code\":0,\"data\":{\"roles\":[\"staff_role\"]}}");
        stubPmOpinionRows("9004", """
                {"code":0,"data":{"stats":{"obtained":2,"vacant":0,"notInvolved":0},"rows":[
                  {"entryId":"e1","category":"可研批复","notApplicable":0,"summary":"已取得批文","pmOpinion":""},
                  {"entryId":"e2","category":"环评批复","notApplicable":0,"summary":"已取得批文","pmOpinion":""}
                ]}}
                """);
        stubDepts();

        PrecheckEntryResult e1 = insertEntry("9004", "e1", "可研批复", "RED", "REJECT",
                "总投金额与可研批复不符", "退回补正。", "DONE", "ELECTRONIC", "[]");
        PrecheckEntryResult e2 = insertEntry("9004", "e2", "环评批复", "GREEN", "APPROVE",
                "[第1页] 文号一致", "通过。", "DONE", "ELECTRONIC", "[]");
        cacheStore.upsertSummary(summaryWithEntries("t4", "9004", "P4_NORMAL", 1, 0, 1,
                List.of(e1.getId(), e2.getId())));

        GetReviewDetailTool tool = new GetReviewDetailTool(client, support, audit, assembler);
        tool.getReviewDetail("t4", "1001", "tok", "1", "conv_ui_block_test");

        @SuppressWarnings("unchecked")
        Map<String, Object> payload = (Map<String, Object>) onlyUiBlock("REVIEW_DETAIL").getBlockPayload();
        @SuppressWarnings("unchecked")
        Map<String, Object> precheck = (Map<String, Object>) payload.get("precheck");
        assertThat(precheck.get("defaultOverallAction")).isEqualTo("reject");
        assertThat(String.valueOf(precheck.get("defaultOverallOpinion")))
                .contains("存在1项资料异常（第1项）").contains("退回发起人补正");
        server.verify();
    }

    @Test
    @DisplayName("块2-7 详情特殊流程末位拟办通过：推荐下级审批人 + 降级条目计数")
    void getReviewDetailSpecialApproveRecommendsApprovers() {
        expectDetailBase("t7", "9007", """
                {"code":0,"data":{"id":9007,"docNumber":"DOC-7","projectName":"项目G",
                 "projectId":"2004","phaseId":"3004","stageName":"前期","phaseName":"配套","status":1,"isSpecial":true,
                 "nodeGroups":[{"nodeId":"n1","nodeName":"立项节点","fileEntries":[
                   {"entryId":"e1","category":"可研批复","notApplicable":0,"summary":"已取得批文"},
                   {"entryId":"e2","category":"环评批复","notApplicable":0,"summary":"已取得批文"}
                 ]}]}}
                """, pmRoles());
        stubPmOpinionRows("9007", """
                {"code":0,"data":{"stats":{"obtained":2,"vacant":0,"notInvolved":0},"rows":[
                  {"entryId":"e1","category":"可研批复","notApplicable":0,"summary":"已取得批文","pmOpinion":""},
                  {"entryId":"e2","category":"环评批复","notApplicable":0,"summary":"已取得批文","pmOpinion":""}
                ]}}
                """);
        server.expect(requestTo(BASE + "/doc/recommend/assignees?projectId=2004"
                        + "&subStageId=3004&limit=8&category=doc_collect"))
                .andRespond(withSuccess("""
                        {"code":0,"data":[
                          {"userId":"101","nickname":"王建国","deptName":"分管副总"},
                          {"userId":"102","nickname":"李法务","deptName":"法务部"}
                        ]}
                        """, MediaType.APPLICATION_JSON));
        stubDepts();

        PrecheckEntryResult e1 = insertEntry("9007", "e1", "可研批复", "GREEN", "APPROVE",
                "[第1页] 文号一致", "通过。", "DONE", "ELECTRONIC", "[]");
        PrecheckEntryResult e2 = insertEntry("9007", "e2", "环评批复", "YELLOW", "MANUAL_REVIEW",
                "扫描件模糊，红章待人工复核", "请人工复核红章。", "DEGRADED", "SCAN", "[]");
        cacheStore.upsertSummary(summaryWithEntries("t7", "9007", "P3_SPECIAL", 1, 1, 0,
                List.of(e1.getId(), e2.getId())));

        GetReviewDetailTool tool = new GetReviewDetailTool(client, support, audit, assembler);
        tool.getReviewDetail("t7", "1001", "tok", "1", "conv_ui_block_test");

        @SuppressWarnings("unchecked")
        Map<String, Object> payload = (Map<String, Object>) onlyUiBlock("REVIEW_DETAIL").getBlockPayload();
        @SuppressWarnings("unchecked")
        Map<String, Object> precheck = (Map<String, Object>) payload.get("precheck");
        assertThat(precheck.get("defaultOverallAction")).isEqualTo("approve");
        assertThat(precheck.get("defaultOverallOpinion")).isEqualTo("通过。");
        assertThat(precheck.get("degradedCount")).isEqualTo(1);

        @SuppressWarnings("unchecked")
        List<Map<String, Object>> focus = (List<Map<String, Object>>) precheck.get("focusItems");
        assertThat(focus).hasSize(1);
        assertThat(focus.get(0).get("entryId")).isEqualTo("e2");
        assertThat(focus.get(0).get("lightColor")).isEqualTo("YELLOW");

        @SuppressWarnings("unchecked")
        List<Map<String, Object>> normal = (List<Map<String, Object>>) precheck.get("normalItems");
        assertThat(normal).hasSize(1);
        assertThat(normal.get(0).get("entryId")).isEqualTo("e1");

        @SuppressWarnings("unchecked")
        List<Map<String, Object>> approvers = (List<Map<String, Object>>) precheck.get("recommendedApprovers");
        assertThat(approvers).hasSize(2);
        assertThat(approvers.get(0).get("userId")).isEqualTo("101");
        assertThat(approvers.get(0).get("nickname")).isEqualTo("王建国");
        assertThat(approvers.get(0).get("deptName")).isEqualTo("分管副总");
        server.verify();
    }

    @Test
    @DisplayName("块2-8 详情空缺标签：有佐证=黄「附受理回执」，无佐证=红「无佐证材料」")
    void getReviewDetailTagsVacantEntriesByProof() {
        expectDetailBase("t8", "9008", """
                {"code":0,"data":{"id":9008,"docNumber":"DOC-8","projectName":"项目H",
                 "projectId":"2005","phaseId":"3005","stageName":"前期","phaseName":"配套","status":1,"isSpecial":false,
                 "nodeGroups":[{"nodeId":"n1","nodeName":"立项节点","fileEntries":[
                   {"entryId":"e1","category":"用地批准书","notApplicable":1,"summary":""},
                   {"entryId":"e2","category":"施工许可证","notApplicable":1,"summary":""}
                 ]}]}}
                """, pmRoles());
        stubPmOpinionRows("9008", """
                {"code":0,"data":{"stats":{"obtained":0,"vacant":2,"notInvolved":0},"rows":[
                  {"entryId":"e1","category":"用地批准书","notApplicable":1,"summary":"","pmOpinion":""},
                  {"entryId":"e2","category":"施工许可证","notApplicable":1,"summary":"","pmOpinion":""}
                ]}}
                """);
        stubDepts();

        PrecheckEntryResult e1 = insertEntry("9008", "e1", "用地批准书", "RED", "REJECT",
                "条目标记空缺/不涉及且未附佐证材料，空缺策略 CONDITIONAL", "请补齐后重提。",
                "DONE", "VACANT", "[]");
        PrecheckEntryResult e2 = insertEntry("9008", "e2", "施工许可证", "YELLOW", "MANUAL_REVIEW",
                "空缺条目仅核验佐证材料：受理回执.pdf（空缺策略 CONDITIONAL）", "容缺放行。",
                "DONE", "VACANT_WITH_PROOF", "[]");
        cacheStore.upsertSummary(summaryWithEntries("t8", "9008", "P4_NORMAL", 0, 1, 1,
                List.of(e1.getId(), e2.getId())));

        GetReviewDetailTool tool = new GetReviewDetailTool(client, support, audit, assembler);
        tool.getReviewDetail("t8", "1001", "tok", "1", "conv_ui_block_test");

        @SuppressWarnings("unchecked")
        Map<String, Object> payload = (Map<String, Object>) onlyUiBlock("REVIEW_DETAIL").getBlockPayload();
        @SuppressWarnings("unchecked")
        Map<String, Object> precheck = (Map<String, Object>) payload.get("precheck");
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> focus = (List<Map<String, Object>>) precheck.get("focusItems");
        assertThat(focus).hasSize(2);
        Map<String, Map<String, Object>> byEntry = new LinkedHashMap<>();
        focus.forEach(it -> byEntry.put(String.valueOf(it.get("entryId")), it));

        Map<String, Object> noProof = byEntry.get("e1");
        assertThat(noProof.get("statusLabel")).isEqualTo("空缺");
        assertThat(noProof.get("notApplicable")).isEqualTo(1);
        assertThat(noProof.get("tagText")).isEqualTo("空缺 · 无佐证材料");
        assertThat(noProof.get("tagLevel")).isEqualTo("red");

        Map<String, Object> withProof = byEntry.get("e2");
        assertThat(withProof.get("tagText")).isEqualTo("空缺 · 附受理回执");
        assertThat(withProof.get("tagLevel")).isEqualTo("yellow");
        server.verify();
    }

    @Test
    @DisplayName("块2-5 详情按需入队：无缓存无 Job → ON_DEMAND 入队并返回 QUEUED 进度")
    void getReviewDetailEnqueuesOnDemandWhenNoCache() {
        expectDetailBase("t5", "9005", """
                {"code":0,"data":{"id":9005,"docNumber":"DOC-5","projectName":"项目E",
                 "projectId":"2003","phaseId":"3003","stageName":"前期","phaseName":"配套","status":1,"isSpecial":false,
                 "nodeGroups":[{"nodeId":"n1","nodeName":"立项节点","fileEntries":[
                   {"entryId":"5001","category":"可研批复","notApplicable":0,"summary":"已取得批文"}
                 ]}]}}
                """, pmRoles());
        stubPmOpinionRows("9005", """
                {"code":0,"data":{"stats":{"obtained":1,"vacant":0,"notInvolved":0},"rows":[
                  {"entryId":"5001","category":"可研批复","notApplicable":0,"summary":"已取得批文","pmOpinion":""}
                ]}}
                """);
        // 台账存在 1 条有效明细 → ensureEnqueued 可入队
        PrecheckTestDb.insertEntry(precheckJdbc, 5001L, 9005L, "DOC_FEASIBILITY",
                "可研批复", "http://file/5001.pdf", LocalDateTime.now());

        GetReviewDetailTool tool = new GetReviewDetailTool(client, support, audit, assembler);
        tool.getReviewDetail("t5", "1001", "tok", "1", "conv_ui_block_test");

        @SuppressWarnings("unchecked")
        Map<String, Object> payload = (Map<String, Object>) onlyUiBlock("REVIEW_DETAIL").getBlockPayload();
        @SuppressWarnings("unchecked")
        Map<String, Object> precheck = (Map<String, Object>) payload.get("precheck");
        assertThat(precheck.get("status")).isEqualTo("QUEUED");
        assertThat(precheck.get("doneEntries")).isEqualTo(0);
        assertThat(precheck.get("totalEntries")).isEqualTo(1);
        assertThat((List<?>) precheck.get("focusItems")).isEmpty();
        assertThat(jobStore.countByStatus(PrecheckJob.STATUS_QUEUED)).isEqualTo(1);
        server.verify();
    }

    @Test
    @DisplayName("块2-6 v1 兼容：非资料台账任务 payload 不含 precheck 键")
    void plainTaskPayloadStaysV1WithoutPrecheck() {
        server.expect(requestTo(BASE + "/task-center/task/todo-page?pageNo=1&pageSize=20"))
                .andRespond(withSuccess("""
                        {"code":0,"data":{"total":1,"list":[
                          {"id":"t6","title":"非台账任务","categoryLabel":"其他事项","businessId":"6666",
                           "createTime":"2026-12-01 10:00:00","initiatorName":"张三","nodeType":"approval","approveStatus":1}
                        ]}}
                        """, MediaType.APPLICATION_JSON));
        server.expect(requestTo(BASE + "/doc/ledger/get?id=6666"))
                .andRespond(withSuccess("{\"code\":1,\"msg\":\"非资料台账任务\"}", MediaType.APPLICATION_JSON));

        GetReviewDetailTool tool = new GetReviewDetailTool(client, support, audit, assembler);
        tool.getReviewDetail("t6", "1001", "tok", "1", "conv_ui_block_test");

        @SuppressWarnings("unchecked")
        Map<String, Object> payload = (Map<String, Object>) onlyUiBlock("REVIEW_DETAIL").getBlockPayload();
        assertThat(payload.get("version")).isEqualTo(1);
        assertThat(payload.get("docLedger")).isEqualTo(false);
        assertThat(payload).doesNotContainKey("precheck");
        server.verify();
    }

    // ────────────────────────── 块 3：原始字段 / 审批日志 / basicInfo / 选人 ──────────────────────────

    @Test
    @DisplayName("块3-1 详情原始字段：focus/normal 两数组同构透出分组/类别编码/文件名/补充附件/提供人/备注/上次意见")
    void getReviewDetailExposesRawEntryFieldsOnBothArrays() {
        expectDetailBase("t31", "9101", """
                {"code":0,"data":{"id":9101,"docNumber":"DOC-31","projectName":"项目J",
                 "projectId":"2101","phaseId":"3101","stageName":"前期","phaseName":"配套","status":1,"isSpecial":false,
                 "nodeGroups":[{"nodeId":"n1","nodeName":"立项节点","fileEntries":[
                   {"entryId":"e1","category":"可研批复","categoryCode":"DELIVERY_1","notApplicable":0,"summary":"台账摘要e1",
                    "fileName":"old-e1.pdf","fileUrl":"http://old/e1.pdf","provider":"台账提供人","providerTime":"2026-11-01 09:00",
                    "remark":"台账备注1","lastPmOpinion":"台账意见1"},
                   {"entryId":"e2","category":"环评批复","categoryCode":"DELIVERY_2","notApplicable":0,"summary":"台账摘要e2",
                    "fileName":"e2.pdf","fileUrl":"http://f/e2.pdf","extraAttachmentName":"佐证2.pdf",
                    "extraAttachmentUrl":"http://f/extra2.pdf","provider":"李四","providerTime":"2026-11-02 09:00",
                    "remark":"备注2","lastPmOpinion":"意见2"}
                 ]}]}}
                """, pmRoles());
        stubPmOpinionRows("9101", """
                {"code":0,"data":{"stats":{"obtained":2,"vacant":0,"notInvolved":0},"rows":[
                  {"entryId":"e1","category":"可研批复","categoryCode":"DELIVERY_1","notApplicable":0,"summary":"填报摘要e1",
                   "fileName":"e1.pdf","fileUrl":"http://f/e1.pdf","extraAttachmentName":"佐证1.pdf",
                   "extraAttachmentUrl":"http://f/extra1.pdf","provider":"张三","providerTime":"2026-12-01 10:00",
                   "remark":"申报备注1","pmOpinion":"上次意见1"},
                  {"entryId":"e2","category":"环评批复","notApplicable":0,"summary":"填报摘要e2","pmOpinion":""}
                ]}}
                """);
        stubDepts();

        PrecheckEntryResult e1 = insertEntry("9101", "e1", "可研批复", "RED", "REJECT",
                "批文文号与申报不一致", "请核正文号后补正。", "DONE", "ELECTRONIC", "[]");
        PrecheckEntryResult e2 = insertEntry("9101", "e2", "环评批复", "GREEN", "APPROVE",
                "[第1页] 批复文号一致", "资料已复核，通过。", "DONE", "ELECTRONIC", "[]");
        cacheStore.upsertSummary(summaryWithEntries("t31", "9101", "P4_NORMAL", 1, 0, 1,
                List.of(e1.getId(), e2.getId())));

        GetReviewDetailTool tool = new GetReviewDetailTool(client, support, audit, assembler);
        tool.getReviewDetail("t31", "1001", "tok", "1", "conv_ui_block_test");

        Map<String, Object> precheck = mapOf(detailPayload().get("precheck"));
        List<Map<String, Object>> focus = itemList(precheck.get("focusItems"));
        List<Map<String, Object>> normal = itemList(precheck.get("normalItems"));
        assertThat(focus).hasSize(1);
        assertThat(normal).hasSize(1);

        // focus 行：pm-opinion 待审行取值优先
        Map<String, Object> red = focus.get(0);
        assertThat(red.get("entryId")).isEqualTo("e1");
        assertThat(red.get("groupName")).isEqualTo("立项节点");
        assertThat(red.get("categoryCode")).isEqualTo("DELIVERY_1");
        assertThat(red.get("fileName")).isEqualTo("e1.pdf");
        assertThat(red.get("fileUrl")).isEqualTo("http://f/e1.pdf");
        assertThat(red.get("extraAttachmentName")).isEqualTo("佐证1.pdf");
        assertThat(red.get("extraAttachmentUrl")).isEqualTo("http://f/extra1.pdf");
        assertThat(red.get("summary")).isEqualTo("填报摘要e1");
        assertThat(red.get("provider")).isEqualTo("张三");
        assertThat(red.get("providerTime")).isEqualTo("2026-12-01 10:00");
        assertThat(red.get("remark")).isEqualTo("申报备注1");
        assertThat(red.get("lastPmOpinion")).isEqualTo("上次意见1");
        // 块 1 既有字段保留（不因富化丢失）
        assertThat(red.get("evidence")).isEqualTo("批文文号与申报不一致");
        assertThat(red.get("defaultPass")).isEqualTo(false);
        assertThat(red.get("lightColor")).isEqualTo("RED");

        // normal 行：pm-opinion 缺失字段回退台账 nodeGroups 归档行
        Map<String, Object> green = normal.get(0);
        assertThat(green.get("entryId")).isEqualTo("e2");
        assertThat(green.get("groupName")).isEqualTo("立项节点");
        assertThat(green.get("categoryCode")).isEqualTo("DELIVERY_2");
        assertThat(green.get("fileName")).isEqualTo("e2.pdf");
        assertThat(green.get("fileUrl")).isEqualTo("http://f/e2.pdf");
        assertThat(green.get("extraAttachmentName")).isEqualTo("佐证2.pdf");
        assertThat(green.get("extraAttachmentUrl")).isEqualTo("http://f/extra2.pdf");
        assertThat(green.get("summary")).isEqualTo("填报摘要e2"); // pm-opinion 优先
        assertThat(green.get("provider")).isEqualTo("李四");
        assertThat(green.get("providerTime")).isEqualTo("2026-11-02 09:00");
        assertThat(green.get("remark")).isEqualTo("备注2");
        assertThat(green.get("lastPmOpinion")).isEqualTo("意见2");
        assertThat(green.get("evidence")).isEqualTo("[第1页] 批复文号一致");

        // 两数组字段结构一致：原始业务字段 + 块 1 既有字段在两数组均存在
        Set<String> rawKeys = Set.of("groupName", "categoryCode", "fileName", "fileUrl",
                "extraAttachmentName", "extraAttachmentUrl", "summary", "provider",
                "providerTime", "remark", "lastPmOpinion");
        Set<String> legacyKeys = Set.of("rowNo", "entryId", "category", "statusLabel", "notApplicable",
                "lightColor", "returned", "evidence", "defaultPass", "defaultOpinion",
                "historyTips", "isConfidential", "sealDegraded", "docMode");
        assertThat(red.keySet()).containsAll(rawKeys).containsAll(legacyKeys);
        assertThat(green.keySet()).containsAll(rawKeys).containsAll(legacyKeys);
        server.verify();
    }

    @Test
    @DisplayName("块3-2 审批日志：发起提交/补正重提映射、待审核恒排末尾不倒挂、statusType 三态")
    void getReviewDetailFixesAuditLogLabelsAndOrdering() {
        expectDetailBase("t32", "9201", """
                {"code":0,"data":{"id":9201,"docNumber":"DOC-32","projectName":"项目K","status":1,
                 "isSpecial":false,"nodeGroups":[]}}
                """, pmRoles(),
                """
                {"code":0,"data":[
                  {"endTime":"2026-11-05 10:20","nodeName":"部门审核","assigneeName":"赵六","approveStatus":1},
                  {"endTime":"2026-11-01 08:00","nodeName":"部门审核","assigneeName":"王五"},
                  {"endTime":"2026-11-01 09:00","nodeName":"发起人节点","nodeType":"submitter","assigneeName":"张三","approveStatus":1},
                  {"endTime":"2026-11-02 10:00","nodeName":"部门审核","assigneeName":"李四","approveStatus":2,"opinion":"请补正"},
                  {"endTime":"2026-11-03 09:30","nodeName":"发起人节点","nodeType":"submitter","assigneeName":"张三","approveStatus":1}
                ]}
                """, "{\"code\":0,\"data\":[]}");
        stubPmOpinionRows("9201", "{\"code\":0,\"data\":{\"stats\":{},\"rows\":[]}}");

        GetReviewDetailTool tool = new GetReviewDetailTool(client, support, audit, assembler);
        tool.getReviewDetail("t32", "1001", "tok", "1", "conv_ui_block_test");

        List<Map<String, Object>> logs = itemList(detailPayload().get("auditLogs"));
        assertThat(logs).hasSize(5);
        // 文案：发起人节点不再出现「通过」，按是否补正重提区分
        assertThat(logs.stream().map(l -> l.get("status")).toList())
                .containsExactly("发起提交", "驳回", "补正重提", "通过", "待审核");
        assertThat(logs.stream().map(l -> l.get("actionLabel")).toList())
                .containsExactly("发起提交", "驳回", "补正重提", "通过", "待审核");
        assertThat(logs.stream().map(l -> l.get("statusType")).toList())
                .containsExactly("done", "returned", "done", "done", "current");
        // 完成记录按时间升序
        assertThat(logs.stream().map(l -> l.get("time")).toList())
                .containsExactly("2026-11-01 09:00", "2026-11-02 10:00", "2026-11-03 09:30",
                        "2026-11-05 10:20", "2026-11-01 08:00");
        // 待审核恒排末尾：其时间最早，若按时间排序绝不会在末位（修复 11:14:47 待审核排 11:14:48 之后）
        assertThat(logs.get(4).get("status")).isEqualTo("待审核");
        assertThat(logs.get(4).get("statusType")).isEqualTo("current");
        assertThat(logs.get(4).get("time")).isEqualTo("2026-11-01 08:00");
        // 发起人节点文案只可能是「发起提交 / 补正重提」
        assertThat(logs.stream().filter(l -> String.valueOf(l.get("node")).contains("发起"))
                .map(l -> String.valueOf(l.get("status"))).toList())
                .containsExactly("发起提交", "补正重提");
        server.verify();
    }

    @Test
    @DisplayName("块3-3 详情 basicInfo：currentNodeName 取链上当前节点，stageName 兜底 header.nodeName")
    void getReviewDetailFillsCurrentNodeNameAndStageFallbackByNodeName() {
        expectDetailBase("t33", "9301", """
                {"code":0,"data":{"id":9301,"docNumber":"DOC-33","projectName":"项目L","status":1,
                 "isSpecial":false,"nodeName":"部门审核","nodeGroups":[]}}
                """, pmRoles(),
                "{\"code\":0,\"data\":[]}",
                """
                {"code":0,"data":[
                  {"nodeName":"发起人","assigneeNames":"张三","status":"completed"},
                  {"nodeName":"部门审核","assigneeNames":"王五","status":"running"},
                  {"nodeName":"领导审核","assigneeNames":"","status":"waiting"}
                ]}
                """);
        stubPmOpinionRows("9301", "{\"code\":0,\"data\":{\"stats\":{},\"rows\":[]}}");

        GetReviewDetailTool tool = new GetReviewDetailTool(client, support, audit, assembler);
        tool.getReviewDetail("t33", "1001", "tok", "1", "conv_ui_block_test");

        Map<String, Object> basicInfo = mapOf(detailPayload().get("basicInfo"));
        assertThat(basicInfo.get("currentNodeName")).isEqualTo("部门审核"); // 链上首个未完成节点
        assertThat(basicInfo.get("stageName")).isEqualTo("部门审核"); // stage/phase 全空 → header.nodeName
        server.verify();
    }

    @Test
    @DisplayName("块3-3b 详情 basicInfo：stageName 再兜底 task.categoryLabel，chain 缺失时按 PM 角色兜底节点名")
    void getReviewDetailFallsBackToCategoryLabelAndPmNode() {
        expectDetailBase("t34", "9401", """
                {"code":0,"data":{"id":9401,"docNumber":"DOC-34","projectName":"项目M","status":1,
                 "isSpecial":false,"nodeGroups":[]}}
                """, pmRoles());
        stubPmOpinionRows("9401", "{\"code\":0,\"data\":{\"stats\":{},\"rows\":[]}}");

        GetReviewDetailTool tool = new GetReviewDetailTool(client, support, audit, assembler);
        tool.getReviewDetail("t34", "1001", "tok", "1", "conv_ui_block_test");

        Map<String, Object> basicInfo = mapOf(detailPayload().get("basicInfo"));
        assertThat(basicInfo.get("stageName")).isEqualTo("资料备案"); // 任务 categoryLabel 兜底
        assertThat(basicInfo.get("currentNodeName")).isEqualTo("PM审核");
        server.verify();
    }

    @Test
    @DisplayName("块3-3c 详情 basicInfo：三级兜底全空返回空串，非 PM 角色缺省节点名")
    void getReviewDetailReturnsEmptyStageWhenAllFallbacksMissing() {
        server.expect(requestTo(BASE + "/task-center/task/todo-page?pageNo=1&pageSize=20"))
                .andRespond(withSuccess("""
                        {"code":0,"data":{"total":1,"list":[
                          {"id":"t35","title":"无阶段任务","businessId":"9501",
                           "createTime":"2026-12-01 10:00:00","initiatorName":"张三","nodeType":"approval","approveStatus":1}
                        ]}}
                        """, MediaType.APPLICATION_JSON));
        server.expect(requestTo(BASE + "/doc/ledger/get?id=9501"))
                .andRespond(withSuccess("""
                        {"code":0,"data":{"id":9501,"docNumber":"DOC-35","status":1,"isSpecial":false,"nodeGroups":[]}}
                        """, MediaType.APPLICATION_JSON));
        server.expect(requestTo(BASE + "/system/auth/get-permission-info"))
                .andRespond(withSuccess("{\"code\":0,\"data\":{\"roles\":[\"staff_role\"]}}", MediaType.APPLICATION_JSON));
        server.expect(requestTo(BASE + "/system/dict-data/simple-list"))
                .andRespond(withSuccess("{\"code\":0,\"data\":[]}", MediaType.APPLICATION_JSON));
        server.expect(requestTo(BASE + "/task-center/task/approve-check?taskId=t35"))
                .andRespond(withSuccess("{\"code\":0,\"data\":{\"isLastInNode\":true,\"approvalStrategy\":\"AND\"}}",
                        MediaType.APPLICATION_JSON));
        server.expect(requestTo(BASE + "/doc/ledger-process/audit-logs?ledgerId=9501"))
                .andRespond(withSuccess("{\"code\":0,\"data\":[]}", MediaType.APPLICATION_JSON));
        server.expect(requestTo(BASE + "/task-center/task/approve-chain?taskId=t35"))
                .andRespond(withSuccess("{\"code\":0,\"data\":[]}", MediaType.APPLICATION_JSON));
        stubPmOpinionRows("9501", "{\"code\":0,\"data\":{\"stats\":{},\"rows\":[]}}");

        GetReviewDetailTool tool = new GetReviewDetailTool(client, support, audit, assembler);
        tool.getReviewDetail("t35", "1001", "tok", "1", "conv_ui_block_test");

        Map<String, Object> basicInfo = mapOf(detailPayload().get("basicInfo"));
        assertThat(basicInfo.get("stageName")).isEqualTo(""); // 禁止孤立「· —」：空串由前端隐藏
        assertThat(basicInfo.get("currentNodeName")).isEqualTo("部门/领导审核");
        server.verify();
    }

    @Test
    @DisplayName("块3-4 选人框 postName：数组/字符串/缺失/postNames 四态，数组用 ' / ' 连接")
    void coauditUsersExposesPostNameVariants() {
        server.expect(requestTo(BASE + "/system/user/page-for-ignore-auth?pageNo=1&pageSize=20"))
                .andRespond(withSuccess("""
                        {"code":0,"data":{"list":[
                          {"id":"101","nickname":"王建国","deptName":"分管副总","postName":["副总经理","党委委员"]},
                          {"id":"102","nickname":"李法务","deptName":"法务部","postName":"法务主管"},
                          {"id":"103","nickname":"无职务","deptName":"工程部"},
                          {"id":"104","nickname":"别名职务","deptName":"工程部","postNames":["科长","副处长"]}
                        ]}}
                        """, MediaType.APPLICATION_JSON));
        HuaxiAuthContext.set(1001L, 1L, "tok");
        try {
            ReviewActionController controller = new ReviewActionController(client, support, null, null, null);
            R<List<Map<String, Object>>> resp = controller.coauditUsers(null, null);

            assertThat(resp.getData()).hasSize(4);
            assertThat(resp.getData().get(0).get("postName")).isEqualTo("副总经理 / 党委委员");
            assertThat(resp.getData().get(1).get("postName")).isEqualTo("法务主管");
            assertThat(resp.getData().get(2).get("postName")).isEqualTo("");
            assertThat(resp.getData().get(3).get("postName")).isEqualTo("科长 / 副处长");
            // 原有字段不动
            assertThat(resp.getData().get(0).get("userId")).isEqualTo("101");
            assertThat(resp.getData().get(0).get("nickname")).isEqualTo("王建国");
            assertThat(resp.getData().get(0).get("deptName")).isEqualTo("分管副总");
        } finally {
            HuaxiAuthContext.clear();
        }
        server.verify();
    }

    @Test
    @DisplayName("块3-5 部门清单接口：返回标准化 deptId/name 列表供未预审选人抽屉按需加载")
    void coauditDeptsReturnsNormalizedList() {
        server.expect(requestTo(BASE + "/system/dept/simple-list"))
                .andRespond(withSuccess("""
                        {"code":0,"data":[
                          {"id":"10","name":"法务部"},
                          {"id":"11","name":"工程部"}
                        ]}
                        """, MediaType.APPLICATION_JSON));
        HuaxiAuthContext.set(1001L, 1L, "tok");
        try {
            ReviewActionController controller = new ReviewActionController(client, support, null, null, null);
            R<List<Map<String, Object>>> resp = controller.coauditDepts();

            assertThat(resp.getData()).hasSize(2);
            assertThat(resp.getData().get(0)).containsEntry("deptId", "10").containsEntry("name", "法务部");
            assertThat(resp.getData().get(1)).containsEntry("deptId", "11").containsEntry("name", "工程部");
        } finally {
            HuaxiAuthContext.clear();
        }
        server.verify();
    }

    @Test
    @DisplayName("全貌人工审核：nodes 透出 pending/categoryCode/isConfidential/lastPmOpinion 区分待审与只读项")
    void getReviewDetailNodesExposePendingAndRawMeta() {
        expectDetailBase("t36", "9701", """
                {"code":0,"data":{"id":9701,"docNumber":"DOC-71","projectName":"项目全貌",
                 "projectId":"2701","phaseId":"3701","stageName":"前期","phaseName":"配套","status":1,"isSpecial":false,
                 "nodeGroups":[{"nodeId":"n1","nodeName":"立项节点","fileEntries":[
                   {"entryId":"e1","category":"已归档件","categoryCode":"CAT_01","notApplicable":0,"summary":"往期通过"},
                   {"entryId":"e2","category":"本次待审件","categoryCode":"CAT_02","notApplicable":1,"summary":"待审摘要","isConfidential":1}
                 ]}]}}
                """, pmRoles());
        stubPmOpinionRows("9701", """
                {"code":0,"data":{"stats":{"obtained":0,"vacant":1,"notInvolved":0},"rows":[
                  {"entryId":"e2","category":"本次待审件","categoryCode":"CAT_02","notApplicable":1,"summary":"待审摘要",
                   "auditStatus":2,"pmOpinion":"上次缺材料","isConfidential":1}
                ]}}
                """);

        GetReviewDetailTool tool = new GetReviewDetailTool(client, support, audit, assembler);
        tool.getReviewDetail("t36", "1001", "tok", "1", "conv_ui_block_test");

        List<Map<String, Object>> nodes = itemList(detailPayload().get("nodes"));
        List<Map<String, Object>> items = itemList(nodes.get(0).get("items"));
        assertThat(items).hasSize(2);

        Map<String, Object> archived = items.get(0);
        assertThat(archived.get("entryId")).isEqualTo("e1");
        assertThat(archived.get("pending")).isEqualTo(false);
        assertThat(archived.get("categoryCode")).isEqualTo("CAT_01");

        Map<String, Object> pending = items.get(1);
        assertThat(pending.get("entryId")).isEqualTo("e2");
        assertThat(pending.get("pending")).isEqualTo(true);
        assertThat(pending.get("rowNo")).isEqualTo(1);
        assertThat(pending.get("categoryCode")).isEqualTo("CAT_02");
        assertThat(pending.get("isConfidential")).isEqualTo(true);
        assertThat(pending.get("returned")).isEqualTo(true);
        assertThat(pending.get("lastPmOpinion")).isEqualTo("上次缺材料");
        server.verify();
    }

    @Test
    @DisplayName("渐进预审 3A：RUNNING 且 doneEntries>0 时透出本轮已完成 partialItems，隔离历史旧缓存")
    void getReviewDetailRunningEmitsProgressivePartialItemsAndIsolatesStale() {
        expectDetailBase("t37", "9702", """
                {"code":0,"data":{"id":9702,"docNumber":"DOC-72","projectName":"项目渐进",
                 "projectId":"2702","phaseId":"3702","stageName":"前期","phaseName":"配套","status":1,"isSpecial":false,
                 "nodeGroups":[{"nodeId":"n1","nodeName":"立项节点","fileEntries":[
                   {"entryId":"e1","category":"可研批复","notApplicable":0,"summary":"摘要1"},
                   {"entryId":"e2","category":"环评批复","notApplicable":0,"summary":"摘要2"}
                 ]}]}}
                """, pmRoles());
        stubPmOpinionRows("9702", """
                {"code":0,"data":{"stats":{"obtained":2,"vacant":0,"notInvolved":0},"rows":[
                  {"entryId":"e1","category":"可研批复","notApplicable":0,"summary":"摘要1","pmOpinion":""},
                  {"entryId":"e2","category":"环评批复","notApplicable":0,"summary":"摘要2","pmOpinion":""}
                ]}}
                """);

        // 创建 RUNNING 态 Job（doneEntries=1/2）
        jobStore.insert(PrecheckJob.builder()
                .taskId("t37").ledgerId("9702").instanceId("inst-37")
                .triggerType(PrecheckJob.TRIGGER_ON_DEMAND).priority(90)
                .ledgerFingerprint("fp-37").ruleBundleHash("rb-37").totalEntries(2).build());
        precheckJdbc.update("UPDATE agentx_review_precheck_job SET status = 'RUNNING', done_entries = 1 WHERE task_id = 't37'");

        // e1 为本轮刚落库；e2 为昨日旧轮次残余缓存（应被时间水位线隔离）
        insertEntry("9702", "e1", "可研批复", "GREEN", "APPROVE",
                "本轮核验文号一致", "资料已复核，通过。", "DONE", "ELECTRONIC", "[]");
        PrecheckEntryResult stale = insertEntry("9702", "e2", "环评批复", "RED", "REJECT",
                "昨日旧错误", "昨日退回意见。", "DONE", "ELECTRONIC", "[]");
        precheckJdbc.update("UPDATE agentx_review_precheck_entry SET created_at = ? WHERE id = ?",
                java.sql.Timestamp.valueOf(LocalDateTime.now().minusDays(1)), stale.getId());

        GetReviewDetailTool tool = new GetReviewDetailTool(client, support, audit, assembler);
        tool.getReviewDetail("t37", "1001", "tok", "1", "conv_ui_block_test");

        Map<String, Object> precheck = mapOf(detailPayload().get("precheck"));
        assertThat(precheck.get("status")).isEqualTo("RUNNING");
        assertThat(itemList(precheck.get("focusItems"))).isEmpty();
        assertThat(itemList(precheck.get("normalItems"))).isEmpty();

        List<Map<String, Object>> partial = itemList(precheck.get("partialItems"));
        assertThat(partial).hasSize(1);
        assertThat(partial.get(0).get("entryId")).isEqualTo("e1");
        assertThat(partial.get(0).get("lightColor")).isEqualTo("GREEN");

        List<Map<String, Object>> nodeItems = itemList(itemList(detailPayload().get("nodes")).get(0).get("items"));
        assertThat(nodeItems.get(0)).containsEntry("lightColor", "GREEN");
        assertThat(nodeItems.get(1)).doesNotContainKey("lightColor");
        server.verify();
    }

    @Test
    @DisplayName("未预审特殊流程末位：即使 summary 为空仍返回 recommendedApprovers 供纯人工选人")
    void getReviewDetailSpecialUnprecheckedStillRecommendsApprovers() {
        expectDetailBase("t38", "9703", """
                {"code":0,"data":{"id":9703,"docNumber":"DOC-73","projectName":"项目特流",
                 "projectId":"2703","phaseId":"3703","stageName":"前期","phaseName":"配套","status":1,"isSpecial":true,
                 "nodeGroups":[{"nodeId":"n1","nodeName":"立项节点","fileEntries":[
                   {"entryId":"e1","category":"可研批复","notApplicable":0,"summary":"摘要1"}
                 ]}]}}
                """, pmRoles());
        stubPmOpinionRows("9703", """
                {"code":0,"data":{"stats":{"obtained":1,"vacant":0,"notInvolved":0},"rows":[
                  {"entryId":"e1","category":"可研批复","notApplicable":0,"summary":"摘要1","pmOpinion":""}
                ]}}
                """);
        server.expect(requestTo(BASE + "/doc/recommend/assignees?projectId=2703"
                        + "&subStageId=3703&limit=8&category=doc_collect"))
                .andRespond(withSuccess("""
                        {"code":0,"data":[{"userId":"101","nickname":"王建国","deptName":"分管副总"}]}
                        """, MediaType.APPLICATION_JSON));
        PrecheckTestDb.insertEntry(precheckJdbc, 97031L, 9703L, "DOC_FEASIBILITY",
                "可研批复", "http://file/97031.pdf", LocalDateTime.now());

        GetReviewDetailTool tool = new GetReviewDetailTool(client, support, audit, assembler);
        tool.getReviewDetail("t38", "1001", "tok", "1", "conv_ui_block_test");

        Map<String, Object> precheck = mapOf(detailPayload().get("precheck"));
        assertThat(precheck.get("status")).isEqualTo("QUEUED");
        List<Map<String, Object>> approvers = itemList(precheck.get("recommendedApprovers"));
        assertThat(approvers).hasSize(1);
        assertThat(approvers.get(0)).containsEntry("userId", "101").containsEntry("nickname", "王建国");
        server.verify();
    }

    @Test
    @DisplayName("预审失败态：只读轮询返回 FAILED 并脱敏 Java 异常类名，不阻断人工审核")
    void getReviewDetailFailedJobSanitizesErrorMessage() {
        expectDetailBase("t39", "9704", """
                {"code":0,"data":{"id":9704,"docNumber":"DOC-74","projectName":"项目失败",
                 "projectId":"2704","phaseId":"3704","stageName":"前期","phaseName":"配套","status":1,"isSpecial":false,
                 "nodeGroups":[{"nodeId":"n1","nodeName":"立项节点","fileEntries":[
                   {"entryId":"e1","category":"可研批复","notApplicable":0,"summary":"摘要1"}
                 ]}]}}
                """, pmRoles());
        stubPmOpinionRows("9704", """
                {"code":0,"data":{"stats":{"obtained":1,"vacant":0,"notInvolved":0},"rows":[
                  {"entryId":"e1","category":"可研批复","notApplicable":0,"summary":"摘要1","pmOpinion":""}
                ]}}
                """);
        jobStore.insert(PrecheckJob.builder()
                .taskId("t39").ledgerId("9704").instanceId("inst-39")
                .triggerType(PrecheckJob.TRIGGER_ON_DEMAND).priority(90)
                .ledgerFingerprint("fp-39").ruleBundleHash("rb-39").totalEntries(1).build());
        precheckJdbc.update("UPDATE agentx_review_precheck_job SET status = 'FAILED', error_message = ? WHERE task_id = 't39'",
                "java.lang.IllegalStateException: socket read timeout");

        ReviewSupport.ReviewTaskRef task = support.findMyReviewTask("t39", "tok", 1L);
        GetReviewDetailTool tool = new GetReviewDetailTool(client, support, audit, assembler);
        Map<String, Object> payload = tool.buildDetail(task, "tok", 1L, false).payload();

        Map<String, Object> precheck = mapOf(payload.get("precheck"));
        assertThat(precheck.get("status")).isEqualTo("FAILED");
        String err = String.valueOf(precheck.get("errorMessage"));
        assertThat(err).doesNotContain("IllegalStateException").doesNotContain("java.lang");
        assertThat(err).isEqualTo("附件解析或核验超时");
        server.verify();
    }

    @Test
    @DisplayName("防盲扫护栏：同轮禁止连续展开不同 taskId 详情；同 taskId 刷新与跨轮次正常放行")
    void getReviewDetailBlocksMultiTaskSweepWithinSameRootSession() {
        expectDetailBase("t1", "9601", """
                {"code":0,"data":{"id":9601,"docNumber":"DOC-61","projectName":"项目甲",
                 "projectId":"2601","phaseId":"3601","stageName":"前期","phaseName":"配套","status":1,"isSpecial":false,
                 "nodeGroups":[]}}
                """, pmRoles());
        stubPmOpinionRows("9601", "{\"code\":0,\"data\":{\"stats\":{},\"rows\":[]}}");

        // 同 taskId 再次刷新（放行）
        expectDetailBase("t1", "9601", """
                {"code":0,"data":{"id":9601,"docNumber":"DOC-61","projectName":"项目甲",
                 "projectId":"2601","phaseId":"3601","stageName":"前期","phaseName":"配套","status":1,"isSpecial":false,
                 "nodeGroups":[]}}
                """, pmRoles());
        stubPmOpinionRows("9601", "{\"code\":0,\"data\":{\"stats\":{},\"rows\":[]}}");

        // 切换到下一轮会话（不同 rootSessionId）查询 t2（放行）
        expectDetailBase("t2", "9602", """
                {"code":0,"data":{"id":9602,"docNumber":"DOC-62","projectName":"项目乙",
                 "projectId":"2602","phaseId":"3602","stageName":"前期","phaseName":"配套","status":1,"isSpecial":false,
                 "nodeGroups":[]}}
                """, pmRoles());
        stubPmOpinionRows("9602", "{\"code\":0,\"data\":{\"stats\":{},\"rows\":[]}}");

        GetReviewDetailTool tool = new GetReviewDetailTool(client, support, audit, assembler);

        // 1. 本轮首次展开 t1 成功
        String first = tool.getReviewDetail("t1", "1001", "tok", "1", "conv_ui_block_test");
        assertThat(first).contains("预审任务_t1");

        // 2. 同轮企图顺手遍历第 2 条 t2 → 入口直接拦截，零 HTTP 请求、不发射第 2 张 UI_BLOCK
        String blocked = tool.getReviewDetail("t2", "1001", "tok", "1", "conv_ui_block_test");
        assertThat(blocked)
                .contains("⛔ 本轮已展开任务")
                .contains("预审任务_t1")
                .contains("listReviewTasks")
                .contains("ask_user_question");

        // 3. 同轮重查同一条 t1 仍允许刷新
        String refreshed = tool.getReviewDetail("t1", "1001", "tok", "1", "conv_ui_block_test");
        assertThat(refreshed).contains("预审任务_t1");

        // 4. 切换到新提问轮次（新 rootSessionId）后，允许正常展开 t2
        RunnableParams nextTurnParams = RunnableParams.builder()
                .conversationId("conv_ui_block_test")
                .userId("1001")
                .build();
        ToolExecutionContext.set(nextTurnParams, "conv_ui_block_test", "call_test_2", "getReviewDetail",
                events::add, null, null, null, null, "sess_turn_2");
        String nextTurn = tool.getReviewDetail("t2", "1001", "tok", "1", "conv_ui_block_test");
        assertThat(nextTurn).contains("预审任务_t2");

        long detailCount = events.stream()
                .filter(e -> e.getType() == AgentStreamEvent.Type.UI_BLOCK)
                .filter(e -> "REVIEW_DETAIL".equals(e.getBlockType()))
                .count();
        assertThat(detailCount).isEqualTo(3);
        server.verify();
    }

    @Test
    @DisplayName("防盲扫护栏：首次定位失败（未找到/重新填写任务）释放槽位，允许同轮纠错重试")
    void getReviewDetailReleasesSlotWhenInitialLookupDoesNotEmitDetail() {
        // 首次传 missing：todo-page/done-page 均无命中
        server.expect(requestTo(BASE + "/task-center/task/todo-page?pageNo=1&pageSize=20"))
                .andRespond(withSuccess("{\"code\":0,\"data\":{\"total\":0,\"list\":[]}}", MediaType.APPLICATION_JSON));
        server.expect(requestTo(BASE + "/task-center/task/done-page?pageNo=1&pageSize=20"))
                .andRespond(withSuccess("{\"code\":0,\"data\":{\"total\":0,\"list\":[]}}", MediaType.APPLICATION_JSON));
        // 紧接着同一轮改传有效 t1：应放行展开
        expectDetailBase("t1", "9603", """
                {"code":0,"data":{"id":9603,"docNumber":"DOC-63","projectName":"项目丙",
                 "projectId":"2603","phaseId":"3603","stageName":"前期","phaseName":"配套","status":1,"isSpecial":false,
                 "nodeGroups":[]}}
                """, pmRoles());
        stubPmOpinionRows("9603", "{\"code\":0,\"data\":{\"stats\":{},\"rows\":[]}}");

        GetReviewDetailTool tool = new GetReviewDetailTool(client, support, audit, assembler);
        String missing = tool.getReviewDetail("missing", "1001", "tok", "1", "conv_ui_block_test");
        assertThat(missing).contains("未在您的待办/已办中找到该任务");

        String recovered = tool.getReviewDetail("t1", "1001", "tok", "1", "conv_ui_block_test");
        assertThat(recovered).contains("预审任务_t1");
        assertThat(onlyUiBlock("REVIEW_DETAIL")).isNotNull();
        server.verify();
    }

    // ────────────────────────── 已办 Markdown 表格 + 只读复盘（无右侧卡）──────────────────────────

    @Test
    @DisplayName("已办列表：真分页下推 pageNo/pageSize + 按 endTime 倒序 + 不发 UI_BLOCK + 含实时快照与 MD 表格")
    void listReviewTasksDoneSortsByEndTimeDescSupportsLimitWithoutUiBlock() {
        server.expect(requestTo(BASE + "/task-center/task/done-page?pageNo=1&pageSize=2"))
                .andRespond(withSuccess("""
                        {"code":0,"data":{"total":3,"list":[
                          {"id":"d3","title":"中间办结任务","categoryLabel":"资料备案","businessId":"9803",
                           "createTime":"2026-11-11 15:57:47","endTime":"2026-12-09 11:48:02",
                           "approveStatus":4,"opinion":"部分通过，1项退回","initiatorName":"申报人C","nodeName":"部门审核"},
                          {"id":"d2","title":"最新办结任务","categoryLabel":"资料备案","businessId":"9802",
                           "createTime":"2026-11-16 10:01:23","endTime":"2026-12-09 11:54:14",
                           "approveStatus":1,"opinion":"通过。","initiatorName":"申报人B","nodeName":"项目经理审核"}
                        ]}}
                        """, MediaType.APPLICATION_JSON));
        // limit=2 直接下推 pageSize=2：仅对当页 d2 和 d3 调 /doc/ledger/get
        server.expect(requestTo(BASE + "/doc/ledger/get?id=9802"))
                .andRespond(withSuccess("{\"code\":0,\"data\":{\"id\":9802,\"status\":2,\"isSpecial\":false}}",
                        MediaType.APPLICATION_JSON));
        server.expect(requestTo(BASE + "/doc/ledger/get?id=9803"))
                .andRespond(withSuccess("{\"code\":0,\"data\":{\"id\":9803,\"status\":4,\"isSpecial\":true}}",
                        MediaType.APPLICATION_JSON));

        ListReviewTasksTool tool = new ListReviewTasksTool(client, support, audit, assembler);
        String text = tool.listReviewTasks("done", null, null, 2, "1001", "tok", "1", "conv_ui_block_test");

        // 不占右侧工作台
        assertThat(events.stream().filter(e -> e.getType() == AgentStreamEvent.Type.UI_BLOCK)).isEmpty();
        assertThat(text)
                .contains("共 3 条")
                .contains("第 1/2 页，本页 2 条")
                .contains("pageNo=2")
                .contains("| 序号 | 任务名称 | 流程类型 | 审核节点 | 提交人 | 审批结果 | 审批意见 | 办结时间 |")
                .contains("| 1 | 最新办结任务 | 常规流程 | 项目经理审核 | 申报人B | 已通过 | 通过。 | 2026-12-09 11:54:14 |")
                .contains("| 2 | 中间办结任务 | 特殊流程 | 部门审核 | 申报人C | 部分通过 | 部分通过，1项退回 | 2026-12-09 11:48:02 |")
                .doesNotContain("最早办结任务")
                .doesNotContain("列表卡已展示")
                .contains("[实时快照");
        server.verify();
    }

    @Test
    @DisplayName("已办列表关键字过滤：小页早停扫描 + 命中富化后 projectName / docNumber")
    void listReviewTasksDoneMatchesKeywordAgainstEnrichedFields() {
        server.expect(requestTo(BASE + "/task-center/task/done-page?pageNo=1&pageSize=20"))
                .andRespond(withSuccess("""
                        {"code":0,"data":{"total":2,"list":[
                          {"id":"d1","title":"审核任务一","categoryLabel":"资料备案","businessId":"9811",
                           "createTime":"2026-12-01 09:00:00","endTime":"2026-12-09 10:00:00",
                           "approveStatus":1,"opinion":"同意","initiatorName":"张三","nodeName":"PM审核"},
                          {"id":"d2","title":"审核任务二","categoryLabel":"资料备案","businessId":"9812",
                           "createTime":"2026-12-01 09:00:00","endTime":"2026-12-09 09:00:00",
                           "approveStatus":2,"opinion":"重传","initiatorName":"李四","nodeName":"PM审核"}
                        ]}}
                        """, MediaType.APPLICATION_JSON));
        server.expect(requestTo(BASE + "/doc/ledger/get?id=9811"))
                .andRespond(withSuccess("""
                        {"code":0,"data":{"id\":9811,\"projectName\":\"南三高速公路项目\",\"docNumber\":\"DOC-NS-001\",\"status\":2,\"isSpecial\":false}}
                        """, MediaType.APPLICATION_JSON));
        server.expect(requestTo(BASE + "/doc/ledger/get?id=9812"))
                .andRespond(withSuccess("""
                        {"code":0,"data":{"id\":9812,\"projectName\":\"其他项目\",\"docNumber\":\"DOC-OT-002\",\"status\":3,\"isSpecial\":false}}
                        """, MediaType.APPLICATION_JSON));

        ListReviewTasksTool tool = new ListReviewTasksTool(client, support, audit, assembler);
        String text = tool.listReviewTasks("done", "doc-ns-001", null, 10, "1001", "tok", "1", "conv_ui_block_test");

        assertThat(text).contains("匹配到 1 条已办").contains("审核任务一").doesNotContain("审核任务二");
        server.verify();
    }

    @Test
    @DisplayName("已办单条详情（轻量只读）：不发 REVIEW_DETAIL 卡、不入队预审、返回条目与轨迹")
    void getReviewDetailDoneTaskIsReadonlyWithoutUiBlockOrPrecheck() {
        server.expect(requestTo(BASE + "/task-center/task/todo-page?pageNo=1&pageSize=20"))
                .andRespond(withSuccess("{\"code\":0,\"data\":{\"total\":0,\"list\":[]}}", MediaType.APPLICATION_JSON));
        server.expect(requestTo(BASE + "/task-center/task/done-page?pageNo=1&pageSize=20"))
                .andRespond(withSuccess("""
                        {"code":0,"data":{"total":1,"list":[
                          {"id":"d1","title":"南三高速公路项目_项目前期_前期配套文件的审核任务","categoryLabel":"资料备案",
                           "businessId":"9821","createTime":"2026-11-11 15:57:47","endTime":"2026-12-09 11:48:02",
                           "approveStatus":4,"opinion":"部分通过，1 项退回补充","initiatorName":"申报人员1","nodeName":"项目经理审核"}
                        ]}}
                        """, MediaType.APPLICATION_JSON));
        server.expect(requestTo(BASE + "/doc/ledger/get?id=9821"))
                .andRespond(withSuccess("""
                        {"code":0,"data":{"id":9821,"docNumber":"DOC-NS-9821","projectName":"南三高速公路项目",
                         "stageName":"项目前期","phaseName":"前期配套文件","status":4,"isSpecial":false,
                         "nodeGroups":[{"nodeId":"n1","nodeName":"立项节点","fileEntries":[
                           {"entryId":"e1","category":"可研批复","fileName":"keyan.pdf","notApplicable":0,"auditStatus":2,"pmOpinion":"同意"},
                           {"entryId":"e2","category":"环评批复","fileName":"","notApplicable":1,"auditStatus":3,"pmOpinion":"缺正式批文"}
                         ]}]}}
                        """, MediaType.APPLICATION_JSON));
        server.expect(requestTo(BASE + "/doc/ledger-process/audit-logs?ledgerId=9821"))
                .andRespond(withSuccess("""
                        {"code":0,"data":[
                          {"endTime":"2026-11-11 15:57:47","nodeName":"发起人","nodeType":"submitter","assigneeName":"申报人员1","approveStatus":1,"opinion":"提交"},
                          {"endTime":"2026-12-09 11:48:02","nodeName":"项目经理审核","assigneeName":"项目经理1","approveStatus":4,"opinion":"部分通过，1 项退回补充"}
                        ]}
                        """, MediaType.APPLICATION_JSON));
        server.expect(requestTo(BASE + "/task-center/task/approve-chain?taskId=d1"))
                .andRespond(withSuccess("{\"code\":0,\"data\":[]}", MediaType.APPLICATION_JSON));

        // 预置条目验证不会误触发按需预审入队
        PrecheckTestDb.insertEntry(precheckJdbc, 98211L, 9821L, "DOC_FEASIBILITY",
                "可研批复", "http://file/98211.pdf", LocalDateTime.now());

        GetReviewDetailTool tool = new GetReviewDetailTool(client, support, audit, assembler);
        String text = tool.getReviewDetail("d1", "1001", "tok", "1", "conv_ui_block_test");

        assertThat(events.stream().filter(e -> e.getType() == AgentStreamEvent.Type.UI_BLOCK)).isEmpty();
        assertThat(jobStore.countByStatus(PrecheckJob.STATUS_QUEUED)).isEqualTo(0);
        assertThat(text)
                .contains("已办任务复盘")
                .contains("DOC-NS-9821")
                .contains("部分通过，1 项退回补充")
                .contains("可研批复")
                .contains("缺正式批文")
                .contains("发起提交")
                .contains("未触发预审且未打开右侧工作台卡片");
        server.verify();
    }

    @Test
    @DisplayName("非台账已办单条详情（轻量只读）：不发 REVIEW_DETAIL 卡")
    void getReviewDetailPlainDoneTaskIsReadonlyWithoutUiBlock() {
        server.expect(requestTo(BASE + "/task-center/task/todo-page?pageNo=1&pageSize=20"))
                .andRespond(withSuccess("{\"code\":0,\"data\":{\"total\":0,\"list\":[]}}", MediaType.APPLICATION_JSON));
        server.expect(requestTo(BASE + "/task-center/task/done-page?pageNo=1&pageSize=20"))
                .andRespond(withSuccess("""
                        {"code":0,"data":{"total":1,"list":[
                          {"id":"d_plain","title":"非台账已办任务","categoryLabel":"其他事项","businessId":"6688",
                           "createTime":"2026-12-01 10:00:00","endTime":"2026-12-02 10:00:00",
                           "approveStatus":1,"opinion":"已阅同意","initiatorName":"张三","nodeName":"审批节点"}
                        ]}}
                        """, MediaType.APPLICATION_JSON));
        server.expect(requestTo(BASE + "/doc/ledger/get?id=6688"))
                .andRespond(withSuccess("{\"code\":1,\"msg\":\"非资料台账\"}", MediaType.APPLICATION_JSON));

        GetReviewDetailTool tool = new GetReviewDetailTool(client, support, audit, assembler);
        String text = tool.getReviewDetail("d_plain", "1001", "tok", "1", "conv_ui_block_test");

        assertThat(events.stream().filter(e -> e.getType() == AgentStreamEvent.Type.UI_BLOCK)).isEmpty();
        assertThat(text).contains("已办任务复盘").contains("已通过").contains("已阅同意").contains("未弹出右侧工作台卡片");
        server.verify();
    }

    // ────────────────────────── 测试辅助 ──────────────────────────

    /** 最近一条 REVIEW_DETAIL 的 block payload */
    @SuppressWarnings("unchecked")
    private Map<String, Object> detailPayload() {
        return (Map<String, Object>) onlyUiBlock("REVIEW_DETAIL").getBlockPayload();
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> mapOf(Object raw) {
        return raw == null ? Map.of() : (Map<String, Object>) raw;
    }

    @SuppressWarnings("unchecked")
    private static List<Map<String, Object>> itemList(Object raw) {
        return raw == null ? List.of() : (List<Map<String, Object>>) raw;
    }

    private ReviewPrecheckViewAssembler newAssembler(PrecheckCacheStore cache, PrecheckJobStore jobs) {
        return new ReviewPrecheckViewAssembler(cache, jobs, onDemandService, client,
                new FillContextSupport(client), new ObjectMapper());
    }

    /** 详情用例公共桩：todo-page 定位 → 台账头 → 角色/字典 → 审批轨迹/链 → 是否末位 */
    private void expectDetailBase(String taskId, String ledgerId, String ledgerJson, String rolesJson) {
        expectDetailBase(taskId, ledgerId, ledgerJson, rolesJson,
                "{\"code\":0,\"data\":[]}", "{\"code\":0,\"data\":[]}");
    }

    /** 详情用例公共桩（可自定义审批轨迹/审批链响应，块 3 日志与节点断言用） */
    private void expectDetailBase(String taskId, String ledgerId, String ledgerJson, String rolesJson,
                                  String auditLogsJson, String chainJson) {
        server.expect(requestTo(BASE + "/task-center/task/todo-page?pageNo=1&pageSize=20"))
                .andRespond(withSuccess("""
                        {"code":0,"data":{"total":1,"list":[
                          {"id":"%s","title":"预审任务_%s","categoryLabel":"资料备案","businessId":"%s",
                           "createTime":"2026-12-01 10:00:00","initiatorName":"张三","nodeType":"approval","approveStatus":1}
                        ]}}
                        """.formatted(taskId, taskId, ledgerId), MediaType.APPLICATION_JSON));
        server.expect(requestTo(BASE + "/doc/ledger/get?id=" + ledgerId))
                .andRespond(withSuccess(ledgerJson, MediaType.APPLICATION_JSON));
        server.expect(requestTo(BASE + "/system/auth/get-permission-info"))
                .andRespond(withSuccess(rolesJson, MediaType.APPLICATION_JSON));
        server.expect(requestTo(BASE + "/system/dict-data/simple-list"))
                .andRespond(withSuccess(pmDict(rolesJson), MediaType.APPLICATION_JSON));
        server.expect(requestTo(BASE + "/task-center/task/approve-check?taskId=" + taskId))
                .andRespond(withSuccess("{\"code\":0,\"data\":{\"isLastInNode\":true,\"approvalStrategy\":\"AND\"}}",
                        MediaType.APPLICATION_JSON));
        server.expect(requestTo(BASE + "/doc/ledger-process/audit-logs?ledgerId=" + ledgerId))
                .andRespond(withSuccess(auditLogsJson, MediaType.APPLICATION_JSON));
        server.expect(requestTo(BASE + "/task-center/task/approve-chain?taskId=" + taskId))
                .andRespond(withSuccess(chainJson, MediaType.APPLICATION_JSON));
    }

    private void stubPmOpinionRows(String ledgerId, String json) {
        server.expect(requestTo(BASE + "/doc/ledger-process/pm-opinion/list?ledgerId=" + ledgerId))
                .andRespond(withSuccess(json, MediaType.APPLICATION_JSON));
    }

    private void stubDepts() {
        server.expect(requestTo(BASE + "/system/dept/simple-list"))
                .andRespond(withSuccess("""
                        {"code":0,"data":[{"id":"10","name":"法务部"},{"id":"11","name":"工程部"}]}
                        """, MediaType.APPLICATION_JSON));
    }

    private static String pmRoles() {
        return "{\"code\":0,\"data\":{\"roles\":[\"pm_role\"]}}";
    }

    /** 字典桩：PM 角色编码与角色集合对齐（含 pm_role 时映射 task_pm_opinion_roles） */
    private static String pmDict(String rolesJson) {
        if (rolesJson.contains("pm_role")) {
            return """
                    {"code":0,"data":[
                      {"dictType":"task_pm_opinion_roles","value":"pm_role"},
                      {"dictType":"doc_obtained_pm_opinion","value":"obtained","label":"资料已复核，通过"}
                    ]}
                    """;
        }
        return "{\"code\":0,\"data\":[]}";
    }

    private PrecheckEntryResult insertEntry(String ledgerId, String entryId, String category,
                                            String lightColor, String action, String evidence,
                                            String prefill, String status, String docMode,
                                            String historyTipsJson) {
        PrecheckEntryResult row = PrecheckEntryResult.builder()
                .ledgerId(ledgerId)
                .entryId(entryId)
                .categoryCode("CODE_" + entryId)
                .categoryName(category)
                .contentMd5("MD5_" + entryId)
                .ruleVersion(0)
                .lastRejectHash("")
                .docMode(docMode)
                .lightColor(lightColor)
                .suggestAction(action)
                .evidenceSummary(evidence)
                .historyTipsJson(historyTipsJson)
                .prefillPmOpinion(prefill)
                .status(status)
                .costMs(10)
                .build();
        cacheStore.insertEntry(row);
        return row;
    }

    private static PrecheckSummaryRecord summary(String taskId, String ledgerId, String bucket,
                                                 String coverBrief, int green, int yellow, int red,
                                                 String tagsJson, String entryIdsJson) {
        return PrecheckSummaryRecord.builder()
                .taskId(taskId)
                .ledgerId(ledgerId)
                .jobId(1L)
                .bucketCode(bucket)
                .tagsJson(tagsJson)
                .coverBrief(coverBrief)
                .greenCount(green)
                .yellowCount(yellow)
                .redCount(red)
                .overallAction("PARTIAL_APPROVE")
                .recommendedApproversJson("[]")
                .entryCacheIdsJson(entryIdsJson)
                .ruleBundleHash("hash")
                .build();
    }

    private static PrecheckSummaryRecord summaryWithEntries(String taskId, String ledgerId, String bucket,
                                                            int green, int yellow, int red, List<Long> entryIds) {
        StringBuilder ids = new StringBuilder("[");
        for (int i = 0; i < entryIds.size(); i++) {
            ids.append(i > 0 ? "," : "").append(entryIds.get(i));
        }
        ids.append(']');
        return summary(taskId, ledgerId, bucket,
                "共 " + (green + yellow + red) + " 份：🟢" + green + " 🟡" + yellow + " 🔴" + red,
                green, yellow, red, "[]", ids.toString());
    }

    /** summary 批量查询计数桩（验证待办卡无 N+1） */
    private static class CountingCacheStore extends PrecheckCacheStore {
        int summaryBatchCalls;

        CountingCacheStore(DataSource dataSource) {
            super(dataSource);
        }

        @Override
        public Map<String, PrecheckSummaryRecord> findSummariesByTaskIds(Collection<String> taskIds) {
            summaryBatchCalls++;
            return super.findSummariesByTaskIds(taskIds);
        }
    }

    /** 最新 Job 批量查询计数桩 */
    private static class CountingJobStore extends PrecheckJobStore {
        int latestBatchCalls;

        CountingJobStore(DataSource dataSource) {
            super(dataSource);
        }

        @Override
        public Map<String, PrecheckJob> findLatestByTaskIds(Collection<String> taskIds) {
            latestBatchCalls++;
            return super.findLatestByTaskIds(taskIds);
        }
    }

    private AgentStreamEvent onlyUiBlock(String blockType) {
        List<AgentStreamEvent> blocks = events.stream()
                .filter(e -> e.getType() == AgentStreamEvent.Type.UI_BLOCK)
                .filter(e -> blockType.equals(e.getBlockType()))
                .toList();
        assertThat(blocks).as("应恰好发射 1 张 " + blockType).hasSize(1);
        return blocks.get(0);
    }

    @Test
    @DisplayName("已办真分页第 2 页：透传 pageNo=2&pageSize=5 且序号连续、输出分页提示")
    void listReviewTasksDonePassesPageNoAndPageSizeToBackend() {
        server.expect(requestTo(BASE + "/task-center/task/done-page?pageNo=2&pageSize=5"))
                .andRespond(withSuccess("""
                        {"code":0,"data":{"total":12,"list":[
                          {"id":"d6","title":"第2页任务1","categoryLabel":"资料备案","businessId":"9906",
                           "createTime":"2026-12-01 09:00:00","endTime":"2026-12-08 10:00:00",
                           "approveStatus":1,"opinion":"通过","initiatorName":"赵六","nodeName":"部门审核"}
                        ]}}
                        """, MediaType.APPLICATION_JSON));
        server.expect(requestTo(BASE + "/doc/ledger/get?id=9906"))
                .andRespond(withSuccess("{\"code\":0,\"data\":{\"id\":9906,\"status\":2,\"isSpecial\":false}}",
                        MediaType.APPLICATION_JSON));

        ListReviewTasksTool tool = new ListReviewTasksTool(client, support, audit, assembler);
        String text = tool.listReviewTasks("done", null, null, 2, 5, null, "1001", "tok", "1", "conv_ui_block_test");

        assertThat(text)
                .contains("共 12 条")
                .contains("第 2/3 页")
                .contains("| 6 | 第2页任务1 |")
                .contains("pageNo=3");
        server.verify();
    }

    @Test
    @DisplayName("方案A待办真分页：todo-page?pageNo=2&pageSize=1 + 共享只读库全量 facets + pagination 载荷")
    @SuppressWarnings("unchecked")
    void listReviewTasksTodoSchemeAPaginatesAndKeepsFullFacets() {
        precheckJdbc.update("INSERT INTO system_users (id, nickname) VALUES (901, '申报员甲')");
        precheckJdbc.update("INSERT INTO doc_project (id, name, code) VALUES (301, '高速项目', 'XM-1')");
        precheckJdbc.update("INSERT INTO doc_ledger (id, project_id, doc_number, status, is_special, current_instance_id, update_time) VALUES (9011, 301, 'DOC-1', 1, 1, 6011, ?)", LocalDateTime.now());
        precheckJdbc.update("INSERT INTO doc_ledger (id, project_id, doc_number, status, is_special, current_instance_id, update_time) VALUES (9012, 301, 'DOC-2', 1, 0, 6012, ?)", LocalDateTime.now());
        precheckJdbc.update("INSERT INTO ru_task_node (id, instance_id, node_name, node_type, status) VALUES (5011, 6011, 'PM', 'approval', 'running')");
        precheckJdbc.update("INSERT INTO ru_task_node (id, instance_id, node_name, node_type, status) VALUES (5012, 6012, 'PM', 'approval', 'running')");
        precheckJdbc.update("INSERT INTO ru_task (id, instance_id, node_id, instance_title, node_name, category_label, business_id, assignee_id, initiator_id, status, create_time, tenant_id) "
                + "VALUES (7011, 6011, 5011, '第1条特殊待办', 'PM', '资料备案', '9011', 1001, 901, 'running', ?, 1)", LocalDateTime.now().minusDays(10));
        precheckJdbc.update("INSERT INTO ru_task (id, instance_id, node_id, instance_title, node_name, category_label, business_id, assignee_id, initiator_id, status, create_time, tenant_id) "
                + "VALUES (7012, 6012, 5012, '第2条常规待办', 'PM', '资料备案', '9012', 1001, 901, 'running', ?, 1)", LocalDateTime.now().minusDays(1));

        // 常规第 2 页：仅拉 todo-page?pageNo=2&pageSize=1，仅富化 9012（不拉 9011）
        server.expect(requestTo(BASE + "/task-center/task/todo-page?pageNo=2&pageSize=1"))
                .andRespond(withSuccess("""
                        {"code":0,"data":{"total":2,"list":[
                          {"id":"7012","title":"第2条常规待办","categoryLabel":"资料备案","businessId":"9012",
                           "createTime":"2026-12-08 10:00:00","nodeType":"approval","initiatorName":"申报员甲"}
                        ]}}
                        """, MediaType.APPLICATION_JSON));
        server.expect(requestTo(BASE + "/doc/ledger/get?id=9012"))
                .andRespond(withSuccess("{\"code\":0,\"data\":{\"id\":9012,\"status\":1,\"isSpecial\":false,\"projectName\":\"高速项目\",\"docNumber\":\"DOC-2\"}}",
                        MediaType.APPLICATION_JSON));

        ListReviewTasksTool tool = new ListReviewTasksTool(client, support, audit, assembler);
        tool.setTaskReadRepository(new HuaxiTaskReadRepository(precheckDs));

        String text = tool.listReviewTasks("todo", null, null, 2, 1, null, "1001", "tok", "1", "conv_ui_block_test");

        assertThat(text).contains("共 2 条").contains("第 2/2 页").contains("特殊流程 1 条").contains("超期 1 条");
        Map<String, Object> payload = (Map<String, Object>) onlyUiBlock("REVIEW_TODO_LIST").getBlockPayload();
        Map<String, Object> pagination = (Map<String, Object>) payload.get("pagination");
        assertThat(pagination)
                .containsEntry("pageNo", 2)
                .containsEntry("pageSize", 1)
                .containsEntry("total", 2L)
                .containsEntry("totalPages", 2)
                .containsEntry("hasMore", false);
        Map<String, Object> summary = (Map<String, Object>) payload.get("summary");
        Map<String, Integer> facets = (Map<String, Integer>) summary.get("facets");
        assertThat(facets).containsEntry("all", 2).containsEntry("special", 1).containsEntry("overdue", 1);
        server.verify();
    }

    @Test
    @DisplayName("方案A任务精准定位：注入共享只读库后 0 次 HTTP todo/done 盲扫")
    void reviewSupportLocatesTaskViaReadRepoWithoutHttpPageScan() {
        precheckJdbc.update("INSERT INTO ru_task_node (id, instance_id, node_name, node_type, status) VALUES (5021, 6021, 'PM', 'approval', 'running')");
        precheckJdbc.update("INSERT INTO ru_task (id, instance_id, node_id, instance_title, node_name, business_id, assignee_id, status, create_time, tenant_id) "
                + "VALUES (7021, 6021, 5021, '精准定位任务', 'PM', '9021', 1001, 'running', ?, 1)", LocalDateTime.now());
        // 只期待单条 /doc/ledger/get，绝不期待任何 todo-page/done-page 请求
        server.expect(requestTo(BASE + "/doc/ledger/get?id=9021"))
                .andRespond(withSuccess("{\"code\":0,\"data\":{\"id\":9021,\"status\":1,\"isSpecial\":false}}",
                        MediaType.APPLICATION_JSON));

        ReviewSupport fastSupport = new ReviewSupport(client);
        fastSupport.setTaskReadRepository(new HuaxiTaskReadRepository(precheckDs));

        ReviewSupport.ReviewTaskRef ref = fastSupport.findMyReviewTask("7021", 1001L, "tok", 1L);
        assertThat(ref).isNotNull();
        assertThat(ref.taskId()).isEqualTo("7021");
        assertThat(ref.ledgerId()).isEqualTo("9021");
        assertThat(ref.todo()).isTrue();
        // 越权用户直接拦截，同样 0 次 HTTP
        assertThat(fastSupport.findMyReviewTask("7021", 2002L, "tok", 1L)).isNull();
        server.verify();
    }
}
