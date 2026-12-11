package com.llmetor.dataagent.dataagent.action.review;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.llmetor.dataagent.auth.HuaxiAuthContext;
import com.llmetor.dataagent.auth.service.HuaxiAuthService;
import com.llmetor.dataagent.common.R;
import com.llmetor.dataagent.dataagent.action.ActionAuditLogger;
import com.llmetor.dataagent.dataagent.action.ConfirmTokenService;
import com.llmetor.dataagent.dataagent.action.RestActionClient;
import com.llmetor.dataagent.dataagent.action.fill.FillContextSupport;
import com.llmetor.dataagent.dataagent.hitl.DecisionAwaitRegistry;
import com.llmetor.dataagent.dataagent.hitl.DecisionController;
import com.llmetor.dataagent.dataagent.hitl.DecisionModels.CreateDecisionRequest;
import com.llmetor.dataagent.dataagent.hitl.DecisionModels.CreateResult;
import com.llmetor.dataagent.dataagent.hitl.DecisionModels.DecideRequest;
import com.llmetor.dataagent.dataagent.hitl.DecisionModels.DecideResponse;
import com.llmetor.dataagent.dataagent.hitl.DecisionModels.HitlCardPayload;
import com.llmetor.dataagent.dataagent.hitl.DecisionModels.KeyParamItem;
import com.llmetor.dataagent.dataagent.hitl.DecisionService;
import com.llmetor.dataagent.dataagent.hitl.HitlProperties;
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
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.test.web.client.MockRestServiceServer;
import org.springframework.web.client.RestClient;
import org.springframework.web.server.ResponseStatusException;

import javax.sql.DataSource;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static com.llmetor.dataagent.dataagent.hitl.DecisionModels.MODE_FAST_TRACK_EXECUTED;
import static com.llmetor.dataagent.dataagent.hitl.DecisionModels.MODE_NEED_RESUME;
import static com.llmetor.dataagent.dataagent.hitl.DecisionModels.OPTION_ALLOW_ONCE;
import static com.llmetor.dataagent.dataagent.hitl.DecisionModels.RESOLUTION_MODE_FAST_TRACK_DIRECT;
import static com.llmetor.dataagent.dataagent.hitl.DecisionModels.STATUS_APPROVED;
import static com.llmetor.dataagent.dataagent.hitl.DecisionModels.STATUS_CONSUMED;
import static com.llmetor.dataagent.dataagent.hitl.DecisionModels.STATUS_PENDING;
import static com.llmetor.dataagent.dataagent.hitl.DecisionModels.TYPE_PERMISSION;
import static com.llmetor.dataagent.dataagent.hitl.DecisionModels.TYPE_VERIFY_OUTCOME;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.jsonPath;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.method;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.requestTo;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withStatus;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withSuccess;

/**
 * 快轨预审 REST 与 L3 终签执行闭环单测（块 3）。
 *
 * <p>覆盖计划 §5 的 8 组场景：PM partial 建单与快轨标记、退回行意见防呆、角色/终结门控、
 * 特殊流程末位缺下级拦截、任务漂移 409、decide 快轨同步执行（成功 / 超时未知不重试 / 漂移）
 * 与慢轨 PERMISSION 决策单行为回归。</p>
 */
@DisplayName("快轨预审 L3 终签")
class ReviewPrecheckFastSubmitTest {

    private static final String BASE = "http://mock-backend/admin-api";
    private static final String PLATFORM_URL = "http://127.0.0.1:3000";
    private static final long UID = 1001L;
    private static final long TENANT = 1L;
    private static final String TOKEN = "tok";
    private static final DateTimeFormatter TS = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss");

    private MockRestServiceServer server;
    private RestClient.Builder builder;
    private RestActionClient client;
    private ReviewSupport support;
    private ActionAuditLogger audit;
    private JdbcTemplate jdbc;
    private PrecheckCacheStore cacheStore;
    private PrecheckJobStore jobStore;
    private DecisionService decisionService;
    private ReviewFastSubmitService fastSubmitService;
    private ListReviewTasksTool listReviewTasksTool;
    private GetReviewDetailTool detailTool;
    /** 审计留痕（单测不落库，仅收集条目用于断言） */
    private final List<ActionAuditLogger.Entry> auditEntries = new ArrayList<>();
    private final ObjectMapper objectMapper = new ObjectMapper();

    @BeforeEach
    void setUp() {
        builder = RestClient.builder();
        server = MockRestServiceServer.bindTo(builder).ignoreExpectOrder(true).build();
        client = new RestActionClient(builder, BASE, 0);
        support = new ReviewSupport(client);

        DataSource ds = PrecheckTestDb.createDataSource();
        PrecheckTestDb.createAllTables(ds);
        jdbc = new JdbcTemplate(ds);
        cacheStore = new PrecheckCacheStore(ds);
        jobStore = new PrecheckJobStore(ds);
        HuaxiTaskReadRepository repository = new HuaxiTaskReadRepository(ds);
        RuleCodeMatcher matcher = new RuleCodeMatcher(new JdbcReviewRuleReader(ds), repository);
        PrecheckOnDemandService onDemandService = new PrecheckOnDemandService(
                cacheStore, jobStore, repository, matcher);
        ReviewPrecheckViewAssembler assembler = new ReviewPrecheckViewAssembler(cacheStore, jobStore,
                onDemandService, client, new FillContextSupport(client), objectMapper);

        audit = new ActionAuditLogger(ds) {
            @Override
            public void log(Entry entry) {
                auditEntries.add(entry);
            }
        };
        auditEntries.clear();
        listReviewTasksTool = new ListReviewTasksTool(client, support, audit, assembler);
        detailTool = new GetReviewDetailTool(client, support, audit, assembler);

        HitlProperties props = new HitlProperties();
        DecisionAwaitRegistry registry = new DecisionAwaitRegistry();
        registry.start();
        decisionService = new DecisionService(ds, objectMapper, new ConfirmTokenService(300), props, registry);
        fastSubmitService = new ReviewFastSubmitService(client, support, decisionService, audit, cacheStore,
                listReviewTasksTool, objectMapper, PLATFORM_URL);
        // 生产由 Spring @Lazy 字段注入；单测手动构造后反射接线
        ReflectionTestUtils.setField(decisionService, "fastSubmitService", fastSubmitService);
        ReflectionTestUtils.setField(decisionService, "auditLogger", audit);

        HuaxiAuthContext.set(UID, TENANT, TOKEN);
    }

    @AfterEach
    void tearDown() {
        HuaxiAuthContext.clear();
        ToolExecutionContext.clear();
    }

    // ────────────────────────── 1. prepare-submit 正常 ──────────────────────────

    @Test
    @DisplayName("1. PM partial：建单 + resolution_mode=FAST_TRACK_DIRECT + payload 含 fastTrack/yellowWarnItems")
    void prepareSubmitPmPartialCreatesFastTrackDecision() {
        expectTaskLocation("t1", "9001", false);
        expectRoles(true);
        expectRows("9001", rows9001());
        seedPrecheckWarnings("t1", "9001");

        HitlCardPayload card = fastSubmitService.prepareSubmit(partialReq(), UID, TOKEN, TENANT);

        assertThat(card.decisionId()).startsWith("dec_");
        assertThat(card.type()).isEqualTo(TYPE_PERMISSION);
        assertThat(card.toolName()).isEqualTo("partialApproveLedger");
        assertThat(card.allowSessionGrant()).isFalse();
        assertThat(card.status()).isEqualTo(STATUS_PENDING);

        Map<String, Object> row = decisionRow(card.decisionId());
        assertThat(row.get("RESOLUTION_MODE")).isEqualTo(RESOLUTION_MODE_FAST_TRACK_DIRECT);
        String payloadJson = (String) row.get("PAYLOAD_JSON");
        assertThat(payloadJson)
                .contains("\"fastTrack\":true")
                .contains("\"yellowWarnItems\"")
                .contains("\"pass\":false")
                .contains("预算说明未定稿")
                .contains("\"requestBodyJson\"");

        @SuppressWarnings("unchecked")
        Map<String, Object> raw = (Map<String, Object>) card.rawPayload();
        assertThat(raw.get("fastTrack")).isEqualTo(true);
        assertThat(raw.get("taskId")).isEqualTo("t1");
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> warns = (List<Map<String, Object>>) raw.get("yellowWarnItems");
        assertThat(warns).hasSize(2);
        assertThat(warns).extracting(m -> String.valueOf(m.get("reason")))
                .anyMatch(r -> r.contains("涉密"))
                .anyMatch(r -> r.contains("印章识别降级") && r.contains("解析降级"));

        assertThat(card.keyParams()).extracting(KeyParamItem::label)
                .contains("任务ID", "审核动作", "判定统计", "总体意见", "影响");
        assertThat(card.keyParams()).extracting(KeyParamItem::value)
                .anyMatch(v -> v != null && v.contains("资料已复核，通过")); // 未覆盖/已取得行字典缺省
        server.verify();
    }

    // ────────────────────────── 2. 退回行意见防呆 ──────────────────────────

    @Test
    @DisplayName("2a. 退回行意见为同意话术 → 400 且无决策单")
    void partialRejectRowWithAgreePhraseRejected() {
        expectTaskLocation("t1", "9001", false);
        expectRoles(true);
        expectRows("9001", rows9001());

        ReviewFastSubmitService.FastSubmitRequest req = new ReviewFastSubmitService.FastSubmitRequest(
                "conv_x", "t1", "partial", null,
                List.of(new ReviewFastSubmitService.RowDecision(3, "13", false, "资料已复核，通过")),
                null, null, null, null);

        assertThatThrownBy(() -> fastSubmitService.prepareSubmit(req, UID, TOKEN, TENANT))
                .isInstanceOf(ReviewFastSubmitService.ValidationException.class)
                .hasMessageContaining("同意话术");
        assertThat(countDecisions()).isZero();
        server.verify();
    }

    @Test
    @DisplayName("2b. 退回行意见为空 → 400 且无决策单")
    void partialRejectRowBlankOpinionRejected() {
        expectTaskLocation("t1", "9001", false);
        expectRoles(true);
        expectRows("9001", rows9001());

        ReviewFastSubmitService.FastSubmitRequest req = new ReviewFastSubmitService.FastSubmitRequest(
                "conv_x", "t1", "partial", null,
                List.of(new ReviewFastSubmitService.RowDecision(3, "13", false, "   ")),
                null, null, null, null);

        assertThatThrownBy(() -> fastSubmitService.prepareSubmit(req, UID, TOKEN, TENANT))
                .isInstanceOf(ReviewFastSubmitService.ValidationException.class)
                .hasMessageContaining("不通过行的意见必填");
        assertThat(countDecisions()).isZero();
        server.verify();
    }

    // ────────────────────────── 3. 角色 / 终结门控 ──────────────────────────

    @Test
    @DisplayName("3a. 非 PM 传 partial → 400 且无决策单")
    void nonPmPartialRejected() {
        expectTaskLocation("t1", "9001", false);
        expectRoles(false);

        ReviewFastSubmitService.FastSubmitRequest req = new ReviewFastSubmitService.FastSubmitRequest(
                "conv_x", "t1", "partial", null,
                List.of(new ReviewFastSubmitService.RowDecision(3, "13", false, "退回补齐。")),
                null, null, null, null);

        assertThatThrownBy(() -> fastSubmitService.prepareSubmit(req, UID, TOKEN, TENANT))
                .isInstanceOf(ReviewFastSubmitService.ValidationException.class)
                .hasMessageContaining("项目经理");
        assertThat(countDecisions()).isZero();
        server.verify();
    }

    @Test
    @DisplayName("3b. canFinish=false 传 finishFlow=true → 400 且无决策单")
    void finishFlowWithoutCanFinishRejected() {
        expectTaskLocation("t1", "9001", false);
        expectRoles(true);

        ReviewFastSubmitService.FastSubmitRequest req = new ReviewFastSubmitService.FastSubmitRequest(
                "conv_x", "t1", "approve", "通过。", List.of(), null, true, null, null);

        assertThatThrownBy(() -> fastSubmitService.prepareSubmit(req, UID, TOKEN, TENANT))
                .isInstanceOf(ReviewFastSubmitService.ValidationException.class)
                .hasMessageContaining("无权终结特殊流程");
        assertThat(countDecisions()).isZero();
        server.verify();
    }

    // ────────────────────────── 4. 特殊流程末位缺下级 ──────────────────────────

    @Test
    @DisplayName("4. 特殊流程末位 approve 无 nextApproverIds 且无 finishFlow → 400 且无决策单")
    void specialLastNodeApproveWithoutNextRejected() {
        expectTaskLocation("t2", "9002", true);
        expectRoles(true);
        expectRows("9002", rows9002());
        server.expect(requestTo(BASE + "/task-center/task/approve-check?taskId=t2"))
                .andRespond(withSuccess("{\"code\":0,\"data\":{\"isLastInNode\":true,"
                        + "\"approvalStrategy\":\"AND\"}}", MediaType.APPLICATION_JSON));

        ReviewFastSubmitService.FastSubmitRequest req = new ReviewFastSubmitService.FastSubmitRequest(
                "conv_x", "t2", "approve", "通过。", List.of(), null, false, null, null);

        assertThatThrownBy(() -> fastSubmitService.prepareSubmit(req, UID, TOKEN, TENANT))
                .isInstanceOf(ReviewFastSubmitService.ValidationException.class)
                .hasMessageContaining("下级审批人");
        assertThat(countDecisions()).isZero();
        server.verify();
    }

    // ────────────────────────── 5. 任务漂移（prepare） ──────────────────────────

    @Test
    @DisplayName("5. 待办已办结（仅在 done-page）→ 409 TASK_DRIFTED 且无决策单")
    void prepareSubmitTaskDriftedRejected() {
        server.expect(requestTo(BASE + "/task-center/task/todo-page?pageNo=1&pageSize=20"))
                .andRespond(withSuccess(emptyPage(), MediaType.APPLICATION_JSON));
        server.expect(requestTo(BASE + "/task-center/task/done-page?pageNo=1&pageSize=20"))
                .andRespond(withSuccess(taskPage("t1", "9001"), MediaType.APPLICATION_JSON));
        expectLedgerGet("9001", false);

        assertThatThrownBy(() -> fastSubmitService.prepareSubmit(partialReq(), UID, TOKEN, TENANT))
                .isInstanceOf(ReviewFastSubmitService.TaskDriftedException.class)
                .hasMessageContaining("已不在您的待办");
        assertThat(countDecisions()).isZero();
        server.verify();
    }

    @Test
    @DisplayName("5b. 残缺缓存自愈前（Job 终态 DONE 但 summary 缺失）：prepare-submit 不误判漂移、不脏写")
    void prepareSubmitToleratesStaleDoneJobWithoutSummary() {
        expectTaskLocation("t1", "9001", false);
        expectRoles(true);
        expectRows("9001", rows9001());
        // 历史脏数据：预审 Job 已终态 DONE，但 summary 缺失（详情卡打开时才由 ON_DEMAND 自愈重入队）
        insertTerminalJob("t1", "9001");

        HitlCardPayload card = fastSubmitService.prepareSubmit(partialReq(), UID, TOKEN, TENANT);

        // 不误判漂移：归属/台账现状只看主平台真实状态，预审残缺不影响提交
        assertThat(card.decisionId()).startsWith("dec_");
        Map<String, Object> row = decisionRow(card.decisionId());
        assertThat(row.get("RESOLUTION_MODE")).isEqualTo(RESOLUTION_MODE_FAST_TRACK_DIRECT);
        String payloadJson = (String) row.get("PAYLOAD_JSON");
        assertThat(payloadJson).contains("\"fastTrack\":true");
        // 黄灯清单降级为空数组（summary 缺失不阻断、不伪造黄灯）
        assertThat(payloadJson).contains("\"yellowWarnItems\":[]");
        @SuppressWarnings("unchecked")
        Map<String, Object> raw = (Map<String, Object>) card.rawPayload();
        assertThat((List<?>) raw.get("yellowWarnItems")).isEmpty();
        // 不脏写：prepare-submit 不补写 summary 缓存，也不改动 Job 状态（自愈只由详情卡按需入队负责）
        assertThat(precheckSummaryCount()).isZero();
        assertThat(jobStatus("t1")).isEqualTo(PrecheckJob.STATUS_DONE);
        server.verify();
    }

    // ────────────────────────── 6. decide 快轨执行 ──────────────────────────

    @Test
    @DisplayName("6a. 快轨批准成功：executionResult.success=true、CONSUMED、mode=FAST_TRACK_EXECUTED、下一条=P2")
    void fastTrackDecideExecutesPlatformWriteOnce() {
        // 全部预期先声明（MockRestServiceServer 不允许请求发出后再追加预期）
        expectTaskLocation("t1", "9001", false);  // prepare 定位
        expectRoles(true);
        expectRows("9001", rows9001());
        expectTaskLocation("t1", "9001", false);  // execute 前现状复审
        server.expect(requestTo(BASE + "/doc/ledger-process/partial-approve"))
                .andExpect(method(HttpMethod.POST))
                .andExpect(jsonPath("$.ledgerId").value(9001))
                .andExpect(jsonPath("$.decisions.length()").value(3))
                .andExpect(jsonPath("$.decisions[2].pass").value(false))
                .andRespond(withSuccess("{\"code\":0,\"data\":true}", MediaType.APPLICATION_JSON));
        // 成功后的「剩余待办 + 下一条高优」采集
        String oneDayAgo = LocalDateTime.now().minusDays(1).format(TS);
        String tenDaysAgo = LocalDateTime.now().minusDays(10).format(TS);
        server.expect(requestTo(BASE + "/task-center/task/todo-page?pageNo=1&pageSize=15"))
                .andRespond(withSuccess("""
                        {"code":0,"data":{"total":3,"list":[
                          {"id":"t1","title":"已办任务","categoryLabel":"资料备案","businessId":"9001",
                           "createTime":"%s","initiatorName":"张三","nodeType":"approval"},
                          {"id":"t2","title":"常规任务","categoryLabel":"资料备案","businessId":"9002",
                           "createTime":"%s","initiatorName":"李四","nodeType":"approval"},
                          {"id":"t3","title":"超期任务","categoryLabel":"资料备案","businessId":"9003",
                           "createTime":"%s","initiatorName":"王五","nodeType":"approval"}
                        ]}}
                        """.formatted(oneDayAgo, oneDayAgo, tenDaysAgo), MediaType.APPLICATION_JSON));
        expectLedgerGet("9001", false);
        expectLedgerGet("9002", false);
        expectLedgerGet("9003", false);

        HitlCardPayload card = fastSubmitService.prepareSubmit(partialReq(), UID, TOKEN, TENANT);

        DecideResponse resp = decisionService.decide(card.decisionId(), UID, "张三", "127.0.0.1",
                new DecideRequest(OPTION_ALLOW_ONCE, card.revision(), "cmd-fast-1", null, null));

        assertThat(resp.mode()).isEqualTo(MODE_FAST_TRACK_EXECUTED);
        assertThat(resp.executionResult()).isNotNull();
        assertThat(resp.executionResult().success()).isTrue();
        assertThat(resp.executionResult().message()).contains("已提交华西主平台");
        assertThat(resp.executionResult().remainingTodoCount()).isEqualTo(2);
        assertThat(resp.executionResult().nextTask()).isNotNull();
        assertThat(resp.executionResult().nextTask().taskId()).isEqualTo("t3");
        assertThat(resp.verifyDecision()).isNull();

        Map<String, Object> row = decisionRow(card.decisionId());
        assertThat(row.get("STATUS")).isEqualTo(STATUS_CONSUMED);
        // 快轨标记未被 decide 的 resolution_mode 覆写抹掉
        assertThat(row.get("RESOLUTION_MODE")).isEqualTo(RESOLUTION_MODE_FAST_TRACK_DIRECT);
        server.verify();
    }

    @Test
    @DisplayName("6b. 主平台写抛 UnknownOutcomeException：拉起 VERIFY_OUTCOME 核对单且写请求只发一次")
    void fastTrackUnknownOutcomeCreatesVerifyDecisionWithoutRetry() {
        CountingClient counting = new CountingClient(builder, BASE);
        ReviewFastSubmitService countingService = newFastService(counting);
        ReflectionTestUtils.setField(decisionService, "fastSubmitService", countingService);

        expectTaskLocation("t1", "9001", false);
        expectRoles(true);
        expectRows("9001", rows9001());
        expectTaskLocation("t1", "9001", false);
        server.expect(requestTo(BASE + "/doc/ledger-process/partial-approve"))
                .andExpect(method(HttpMethod.POST))
                .andRespond(withStatus(HttpStatus.GATEWAY_TIMEOUT));

        HitlCardPayload card = countingService.prepareSubmit(partialReq(), UID, TOKEN, TENANT);

        DecideResponse resp = decisionService.decide(card.decisionId(), UID, "张三", "127.0.0.1",
                new DecideRequest(OPTION_ALLOW_ONCE, card.revision(), "cmd-fast-unknown", null, null));

        assertThat(counting.postCalls).isEqualTo(1); // 绝不自动重试
        assertThat(resp.executionResult()).isNotNull();
        assertThat(resp.executionResult().success()).isFalse();
        assertThat(resp.executionResult().errorCode()).isEqualTo("UNKNOWN_OUTCOME");
        assertThat(resp.verifyDecision()).isNotNull();
        assertThat(resp.verifyDecision().type()).isEqualTo(TYPE_VERIFY_OUTCOME);
        assertThat(resp.verifyDecision().toolName()).isEqualTo("partialApproveLedger");
        assertThat(resp.verifyDecision().allowSessionGrant()).isFalse();
        // 结果未知时决策单回到已签字态（未 CONSUME 成完成）
        assertThat(decisionRow(card.decisionId()).get("STATUS")).isEqualTo(STATUS_APPROVED);
        server.verify();
    }

    // ────────────────────────── 7. decide 快轨 + 漂移 ──────────────────────────

    @Test
    @DisplayName("7. 快轨批准前任务已被他人办结 → TASK_DRIFTED，决策单不 CONSUME、零写")
    void fastTrackDecideDriftedKeepsDecisionApproved() {
        // 全部预期先声明：prepare 定位 → execute 复审（待办为空、done-page 已办结）
        server.expect(requestTo(BASE + "/task-center/task/todo-page?pageNo=1&pageSize=20"))
                .andRespond(withSuccess(taskPage("t1", "9001"), MediaType.APPLICATION_JSON));
        expectLedgerGet("9001", false);
        expectRoles(true);
        expectRows("9001", rows9001());
        server.expect(requestTo(BASE + "/task-center/task/todo-page?pageNo=1&pageSize=20"))
                .andRespond(withSuccess(emptyPage(), MediaType.APPLICATION_JSON));
        server.expect(requestTo(BASE + "/task-center/task/done-page?pageNo=1&pageSize=20"))
                .andRespond(withSuccess(taskPage("t1", "9001"), MediaType.APPLICATION_JSON));
        expectLedgerGet("9001", false);

        HitlCardPayload card = fastSubmitService.prepareSubmit(partialReq(), UID, TOKEN, TENANT);

        DecideResponse resp = decisionService.decide(card.decisionId(), UID, "张三", "127.0.0.1",
                new DecideRequest(OPTION_ALLOW_ONCE, card.revision(), "cmd-fast-drift", null, null));

        assertThat(resp.mode()).isEqualTo(MODE_FAST_TRACK_EXECUTED);
        assertThat(resp.executionResult()).isNotNull();
        assertThat(resp.executionResult().success()).isFalse();
        assertThat(resp.executionResult().errorCode()).isEqualTo("TASK_DRIFTED");
        assertThat(resp.verifyDecision()).isNull();
        assertThat(decisionRow(card.decisionId()).get("STATUS")).isEqualTo(STATUS_APPROVED);
        server.verify(); // 无主平台写请求（未声明任何 POST 预期）
    }

    // ────────────────────────── 8. 慢轨回归 ──────────────────────────

    @Test
    @DisplayName("8. 慢轨 PERMISSION 决策单（resolution_mode=NULL）decide 行为不变：NEED_RESUME 且无 executionResult")
    void slowTrackDecisionKeepsLegacyBehaviour() {
        CountingClient counting = new CountingClient(builder, BASE);
        ReviewFastSubmitService countingService = newFastService(counting);
        ReflectionTestUtils.setField(decisionService, "fastSubmitService", countingService);

        CreateResult created = decisionService.createOrAutoApprove(new CreateDecisionRequest(
                "conv_slow", "conv_slow", null, null, UID,
                TYPE_PERMISSION, "approveTask", null, null, false,
                "审核通过 (approveTask)", "普通任务",
                List.of(new KeyParamItem("任务ID", "t9")),
                "普通审批通过", Map.of("bizId", "t9"), "hash-normal", null));
        assertThat(created.entity().resolutionMode()).isNull();

        DecideResponse resp = decisionService.decide(created.entity().decisionId(), UID, "张三",
                "127.0.0.1", new DecideRequest(OPTION_ALLOW_ONCE, created.entity().revision(),
                        "cmd-slow-1", null, null));

        assertThat(resp.mode()).isEqualTo(MODE_NEED_RESUME);
        assertThat(resp.executionResult()).isNull();
        assertThat(resp.verifyDecision()).isNull();
        assertThat(resp.status()).isEqualTo(STATUS_APPROVED);
        assertThat(counting.postCalls).isZero();
        assertThat(decisionRow(created.entity().decisionId()).get("RESOLUTION_MODE"))
                .isEqualTo(MODE_NEED_RESUME);
        server.verify();
    }

    // ────────────────────────── 9-10. 4.2 详情快轨契约 ──────────────────────────

    @Test
    @DisplayName("9. 详情快轨：triggerOnDemand=false 只读不建 Job；true 时 ON_DEMAND 入队 QUEUED")
    void detailTriggerOnDemandToggle() {
        // 全部预期先声明：两轮详情采集（只读 + 按需入队）
        expectDetailStubs("t5", "9005");
        expectDetailStubs("t5", "9005");
        PrecheckTestDb.insertEntry(jdbc, 5001L, 9005L, "DOC_FEASIBILITY", "可研批复",
                "https://huaxi.test/e5001.pdf", LocalDateTime.now());

        ReviewSupport.ReviewTaskRef task1 = support.findMyReviewTask("t5", TOKEN, TENANT);
        GetReviewDetailTool.DetailPayload readOnly = detailTool.buildDetail(task1, TOKEN, TENANT, false);

        assertThat(readOnly.payload()).containsKeys("taskId", "ledgerId", "docLedger",
                "basicInfo", "precheck", "nodes", "chain", "auditLogs");
        @SuppressWarnings("unchecked")
        Map<String, Object> precheck = (Map<String, Object>) readOnly.payload().get("precheck");
        assertThat(precheck.get("status")).isEqualTo("NONE");
        assertThat(jobStore.countByStatus(PrecheckJob.STATUS_QUEUED)).isZero();

        ReviewSupport.ReviewTaskRef task2 = support.findMyReviewTask("t5", TOKEN, TENANT);
        GetReviewDetailTool.DetailPayload enqueued = detailTool.buildDetail(task2, TOKEN, TENANT, true);
        @SuppressWarnings("unchecked")
        Map<String, Object> precheck2 = (Map<String, Object>) enqueued.payload().get("precheck");
        assertThat(precheck2.get("status")).isEqualTo("QUEUED");
        assertThat(precheck2.get("totalEntries")).isEqualTo(1);
        assertThat(jobStore.countByStatus(PrecheckJob.STATUS_QUEUED)).isEqualTo(1);
        server.verify();
    }

    @Test
    @DisplayName("10. 详情接口：不在名下/已办结 → 404 taskDrifted；非资料台账 → 400")
    void precheckDetailControllerErrors() {
        ReviewActionController controller = new ReviewActionController(
                client, support, listReviewTasksTool, detailTool, fastSubmitService);
        server.expect(requestTo(BASE + "/task-center/task/todo-page?pageNo=1&pageSize=20"))
                .andRespond(withSuccess(emptyPage(), MediaType.APPLICATION_JSON));
        server.expect(requestTo(BASE + "/task-center/task/done-page?pageNo=1&pageSize=20"))
                .andRespond(withSuccess(emptyPage(), MediaType.APPLICATION_JSON));
        server.expect(requestTo(BASE + "/task-center/task/todo-page?pageNo=1&pageSize=20"))
                .andRespond(withSuccess(taskPage("t6", "6666"), MediaType.APPLICATION_JSON));
        server.expect(requestTo(BASE + "/doc/ledger/get?id=6666"))
                .andRespond(withSuccess("{\"code\":1,\"msg\":\"非资料台账任务\"}",
                        MediaType.APPLICATION_JSON));

        ResponseEntity<R<Map<String, Object>>> drifted = controller.precheckDetail("missing", false);
        assertThat(drifted.getStatusCode().value()).isEqualTo(404);
        assertThat(drifted.getBody()).isNotNull();
        assertThat(drifted.getBody().getCode()).isEqualTo(404);
        assertThat(drifted.getBody().getData()).containsEntry("taskDrifted", true);

        assertThatThrownBy(() -> controller.precheckDetail("t6", false))
                .isInstanceOf(ResponseStatusException.class)
                .satisfies(e -> assertThat(((ResponseStatusException) e).getStatusCode().value())
                        .isEqualTo(400));
        server.verify();
    }

    // ────────────────────────── 11. 快轨执行未预期异常兜底 ──────────────────────────

    @Test
    @DisplayName("11. decide 快轨执行抛未预期异常：HTTP 200 + EXECUTION_ERROR，审计留痕且决策单仍 APPROVED")
    void fastTrackUnexpectedRuntimeErrorDegradesToExecutionError() {
        expectTaskLocation("t1", "9001", false);
        expectRoles(true);
        expectRows("9001", rows9001());
        HitlCardPayload card = fastSubmitService.prepareSubmit(partialReq(), UID, TOKEN, TENANT);

        // stub 执行器抛未预期 RuntimeException（模拟守卫前置调用等未被内部兜底的异常）
        ReviewFastSubmitService throwing = new ReviewFastSubmitService(null, null, decisionService, audit,
                cacheStore, null, objectMapper, PLATFORM_URL) {
            @Override
            public ReviewFastSubmitService.FastExecuteOutcome executeApprovedDecision(
                    String decisionId, long currentUserId, String currentUserName, String conversationId) {
                throw new IllegalStateException("模拟执行器未预期异常");
            }
        };
        ReflectionTestUtils.setField(decisionService, "fastSubmitService", throwing);

        DecisionController controller = new DecisionController(
                decisionService, Mockito.mock(HuaxiAuthService.class));
        MockHttpServletRequest http = new MockHttpServletRequest("POST",
                "/api/hitl/decisions/" + card.decisionId() + "/decide");

        ResponseEntity<R<DecideResponse>> resp = controller.decide(card.decisionId(),
                new DecideRequest(OPTION_ALLOW_ONCE, card.revision(), "cmd-fast-boom", null, null), http);

        assertThat(resp.getStatusCode().value()).isEqualTo(200);
        DecideResponse body = resp.getBody() == null ? null : resp.getBody().getData();
        assertThat(body).isNotNull();
        assertThat(body.mode()).isEqualTo(MODE_FAST_TRACK_EXECUTED);
        assertThat(body.executionResult()).isNotNull();
        assertThat(body.executionResult().success()).isFalse();
        assertThat(body.executionResult().errorCode()).isEqualTo("EXECUTION_ERROR");
        assertThat(body.executionResult().message())
                .contains("快轨执行异常")
                .contains("模拟执行器未预期异常");
        assertThat(body.decision()).isNotNull();
        assertThat(body.decision().status()).isEqualTo(STATUS_APPROVED);
        assertThat(decisionRow(card.decisionId()).get("STATUS")).isEqualTo(STATUS_APPROVED);
        // catch 中审计留痕：tool 带 fast-track: 前缀、success=false、detail 含异常摘要与 decisionId
        assertThat(auditEntries).anySatisfy(e -> {
            assertThat(e.tool()).startsWith("fast-track:");
            assertThat(e.success()).isFalse();
            assertThat(e.decisionId()).isEqualTo(card.decisionId());
            assertThat(e.detail()).contains(card.decisionId()).contains("模拟执行器未预期异常");
        });
        server.verify();
    }

    // ────────────────────────── 测试辅助 ──────────────────────────

    private ReviewFastSubmitService newFastService(RestActionClient actionClient) {
        return new ReviewFastSubmitService(actionClient, new ReviewSupport(actionClient), decisionService,
                audit, cacheStore, listReviewTasksTool, objectMapper, PLATFORM_URL);
    }

    /** 单测用写调用计数桩（验证 UnknownOutcome 不自动重试 / 慢轨零写） */
    private static class CountingClient extends RestActionClient {
        int postCalls;

        CountingClient(RestClient.Builder builder, String baseUrl) {
            super(builder, baseUrl, 0);
        }

        @Override
        public ActionResult post(String path, Object body, String token, Long tenantId) {
            postCalls++;
            return super.post(path, body, token, tenantId);
        }
    }

    private ReviewFastSubmitService.FastSubmitRequest partialReq() {
        return new ReviewFastSubmitService.FastSubmitRequest("conv_x", "t1", "partial", null,
                List.of(new ReviewFastSubmitService.RowDecision(1, "11", true, ""),
                        new ReviewFastSubmitService.RowDecision(3, "13", false,
                                "预算说明未定稿且无佐证，退回补齐。")),
                null, null, null, null);
    }

    /** 待办定位（todo-page pageSize=200 + 台账头） */
    private void expectTaskLocation(String taskId, String ledgerId, boolean special) {
        server.expect(requestTo(BASE + "/task-center/task/todo-page?pageNo=1&pageSize=20"))
                .andRespond(withSuccess(taskPage(taskId, ledgerId), MediaType.APPLICATION_JSON));
        expectLedgerGet(ledgerId, special);
    }

    private void expectLedgerGet(String ledgerId, boolean special) {
        server.expect(requestTo(BASE + "/doc/ledger/get?id=" + ledgerId))
                .andRespond(withSuccess(ledgerJson(ledgerId, special), MediaType.APPLICATION_JSON));
    }

    private void expectRoles(boolean pm) {
        server.expect(requestTo(BASE + "/system/auth/get-permission-info"))
                .andRespond(withSuccess(pm
                        ? "{\"code\":0,\"data\":{\"roles\":[\"pm_role\"]}}"
                        : "{\"code\":0,\"data\":{\"roles\":[\"staff_role\"]}}", MediaType.APPLICATION_JSON));
        server.expect(requestTo(BASE + "/system/dict-data/simple-list"))
                .andRespond(withSuccess(pm ? """
                        {"code":0,"data":[
                          {"dictType":"task_pm_opinion_roles","value":"pm_role"},
                          {"dictType":"doc_obtained_pm_opinion","value":"obtained","label":"资料已复核，通过"}
                        ]}
                        """ : "{\"code\":0,\"data\":[]}", MediaType.APPLICATION_JSON));
    }

    private void expectRows(String ledgerId, String rowsJson) {
        server.expect(requestTo(BASE + "/doc/ledger-process/pm-opinion/list?ledgerId=" + ledgerId))
                .andRespond(withSuccess(rowsJson, MediaType.APPLICATION_JSON));
    }

    /** 详情采集链公共桩：定位 → 台账头 → 角色/字典 → 待审行 → 会签位置 → 轨迹/链 */
    private void expectDetailStubs(String taskId, String ledgerId) {
        expectTaskLocation(taskId, ledgerId, false);
        expectRoles(true);
        expectRows(ledgerId, """
                {"code":0,"data":{"stats":{"obtained":1,"vacant":0,"notInvolved":0},"rows":[
                  {"entryId":"5001","category":"可研批复","notApplicable":0,"summary":"已取得批文","pmOpinion":""}
                ]}}
                """);
        server.expect(requestTo(BASE + "/task-center/task/approve-check?taskId=" + taskId))
                .andRespond(withSuccess("{\"code\":0,\"data\":{\"isLastInNode\":true,"
                        + "\"approvalStrategy\":\"AND\"}}", MediaType.APPLICATION_JSON));
        server.expect(requestTo(BASE + "/doc/ledger-process/audit-logs?ledgerId=" + ledgerId))
                .andRespond(withSuccess("{\"code\":0,\"data\":[]}", MediaType.APPLICATION_JSON));
        server.expect(requestTo(BASE + "/task-center/task/approve-chain?taskId=" + taskId))
                .andRespond(withSuccess("{\"code\":0,\"data\":[]}", MediaType.APPLICATION_JSON));
    }

    private static String taskPage(String taskId, String ledgerId) {
        return """
                {"code":0,"data":{"total":1,"list":[
                  {"id":"%s","title":"预审任务_%s","categoryLabel":"资料备案","businessId":"%s",
                   "createTime":"2026-12-01 10:00:00","initiatorName":"张三","nodeType":"approval","approveStatus":1}
                ]}}
                """.formatted(taskId, taskId, ledgerId);
    }

    private static String emptyPage() {
        return "{\"code\":0,\"data\":{\"total\":0,\"list\":[]}}";
    }

    private static String ledgerJson(String ledgerId, boolean special) {
        return """
                {"code":0,"data":{"id":%s,"docNumber":"DOC-%s","projectName":"项目A",
                 "projectId":"2001","phaseId":"3001","stageName":"前期","phaseName":"配套",
                 "status":1,"isSpecial":%s}}
                """.formatted(ledgerId, ledgerId, special);
    }

    /** 3 行待审：2 已取得 + 1 空缺（退回目标行） */
    private static String rows9001() {
        return """
                {"code":0,"data":{"stats":{"obtained":2,"vacant":1,"notInvolved":0},"rows":[
                  {"entryId":"11","category":"可研批复","notApplicable":0,"summary":"已取得批文","pmOpinion":""},
                  {"entryId":"12","category":"用地批准书","notApplicable":0,"summary":"已取得批文","pmOpinion":""},
                  {"entryId":"13","category":"施工图预算说明","notApplicable":1,"summary":"","pmOpinion":""}
                ]}}
                """;
    }

    private static String rows9002() {
        return """
                {"code":0,"data":{"stats":{"obtained":1,"vacant":0,"notInvolved":0},"rows":[
                  {"entryId":"21","category":"环评批复","notApplicable":0,"summary":"已取得批文","pmOpinion":""}
                ]}}
                """;
    }

    /** 预审黄灯清单底座：涉密条目 + 印章/解析双降级条目 */
    private void seedPrecheckWarnings(String taskId, String ledgerId) {
        PrecheckEntryResult e1 = insertEntry(ledgerId, "11", "可研批复", "GREEN", "ELECTRONIC", "DONE", null);
        PrecheckEntryResult e2 = insertEntry(ledgerId, "12", "用地批准书", "YELLOW", "CONFIDENTIAL", "DONE", null);
        PrecheckEntryResult e3 = insertEntry(ledgerId, "13", "施工图预算说明", "YELLOW", "SCAN", "DEGRADED",
                "{\"degraded\":true}");
        cacheStore.upsertSummary(PrecheckSummaryRecord.builder()
                .taskId(taskId).ledgerId(ledgerId).jobId(1L)
                .bucketCode("P4_NORMAL").tagsJson("[]").coverBrief("共 3 份：🟢1 🟡2 🔴0")
                .greenCount(1).yellowCount(2).redCount(0)
                .overallAction("PARTIAL_APPROVE").recommendedApproversJson("[]")
                .entryCacheIdsJson("[" + e1.getId() + "," + e2.getId() + "," + e3.getId() + "]")
                .ruleBundleHash("hash").build());
    }

    private PrecheckEntryResult insertEntry(String ledgerId, String entryId, String category,
                                            String color, String docMode, String status, String sealJson) {
        PrecheckEntryResult row = PrecheckEntryResult.builder()
                .ledgerId(ledgerId)
                .entryId(entryId)
                .categoryCode("CODE_" + entryId)
                .categoryName(category)
                .contentMd5("MD5_" + entryId)
                .ruleVersion(0)
                .lastRejectHash("")
                .docMode(docMode)
                .sealResultJson(sealJson)
                .lightColor(color)
                .suggestAction("MANUAL_REVIEW")
                .evidenceSummary("核验依据-" + entryId)
                .historyTipsJson("[]")
                .prefillPmOpinion("预填意见-" + entryId)
                .status(status)
                .costMs(10)
                .build();
        cacheStore.insertEntry(row);
        return row;
    }

    private Map<String, Object> decisionRow(String decisionId) {
        return jdbc.queryForMap("SELECT status, resolution_mode, payload_json FROM agentx_decision "
                + "WHERE decision_id = ?", decisionId);
    }

    /** 历史脏数据：预审 Job 直接置终态 DONE，且不写 summary（模拟全 0/缓存丢失的残缺态） */
    private void insertTerminalJob(String taskId, String ledgerId) {
        jobStore.insert(PrecheckJob.builder()
                .taskId(taskId).ledgerId(ledgerId).instanceId("inst-1")
                .triggerType(PrecheckJob.TRIGGER_SUBMIT).priority(50)
                .ledgerFingerprint("fp-" + taskId).ruleBundleHash("rb-" + taskId)
                .totalEntries(3).build());
        jdbc.update("UPDATE agentx_review_precheck_job SET status = ? WHERE task_id = ?",
                PrecheckJob.STATUS_DONE, taskId);
    }

    private int precheckSummaryCount() {
        Integer count = jdbc.queryForObject(
                "SELECT COUNT(*) FROM agentx_review_precheck_summary", Integer.class);
        return count == null ? 0 : count;
    }

    private String jobStatus(String taskId) {
        return jdbc.queryForObject(
                "SELECT status FROM agentx_review_precheck_job WHERE task_id = ?", String.class, taskId);
    }

    private int countDecisions() {
        Integer count = jdbc.queryForObject("SELECT COUNT(*) FROM agentx_decision", Integer.class);
        return count == null ? 0 : count;
    }
}
