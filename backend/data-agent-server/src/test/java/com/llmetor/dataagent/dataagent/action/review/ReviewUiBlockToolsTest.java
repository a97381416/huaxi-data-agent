package com.llmetor.dataagent.dataagent.action.review;

import com.llmetor.dataagent.dataagent.action.ActionAuditLogger;
import com.llmetor.dataagent.dataagent.action.RestActionClient;
import com.llmetor.miniagentx.agent.ToolExecutionContext;
import com.llmetor.miniagentx.model.AgentStreamEvent;
import com.llmetor.miniagentx.model.RunnableParams;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.http.MediaType;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.test.web.client.MockRestServiceServer;
import org.springframework.web.client.RestClient;

import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.method;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.requestTo;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withSuccess;

/**
 * UI_BLOCK 业务卡契约单测（TC-1.1 / TC-2.1）：
 * 待办列表卡统计与等待时长倒序、详情卡按节点分组与上次退回标记。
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
        server.expect(requestTo(BASE + "/task-center/task/todo-page?pageNo=1&pageSize=100"))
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

        ListReviewTasksTool tool = new ListReviewTasksTool(client, support, audit);
        String text = tool.listReviewTasks("todo", null, "1001", "tok", "1", "conv_ui_block_test");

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
        server.expect(requestTo(BASE + "/task-center/task/todo-page?pageNo=1&pageSize=200"))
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

        GetReviewDetailTool tool = new GetReviewDetailTool(client, support, audit);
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
        server.expect(requestTo(BASE + "/task-center/task/todo-page?pageNo=1&pageSize=200"))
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

        GetReviewDetailTool tool = new GetReviewDetailTool(client, support, audit);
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

    private AgentStreamEvent onlyUiBlock(String blockType) {
        List<AgentStreamEvent> blocks = events.stream()
                .filter(e -> e.getType() == AgentStreamEvent.Type.UI_BLOCK)
                .filter(e -> blockType.equals(e.getBlockType()))
                .toList();
        assertThat(blocks).as("应恰好发射 1 张 " + blockType).hasSize(1);
        return blocks.get(0);
    }
}
