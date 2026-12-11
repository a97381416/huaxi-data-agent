package com.llmetor.dataagent.dataagent.trace;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.llmetor.dataagent.auth.service.HuaxiAuthService;
import com.llmetor.dataagent.dataagent.eval.trace.TraceQueryService;
import com.llmetor.dataagent.dataagent.monitor.MonitorQueryService;
import com.llmetor.dataagent.dataagent.monitor.dto.PageResult;
import com.llmetor.dataagent.dataagent.trace.dto.AgentTraceVOs.ApiSpan;
import com.llmetor.dataagent.dataagent.trace.dto.AgentTraceVOs.SessionTraceDetail;
import com.llmetor.dataagent.dataagent.trace.dto.AgentTraceVOs.TraceConversationItem;
import com.llmetor.dataagent.dataagent.trace.dto.AgentTraceVOs.TraceRound;
import com.llmetor.dataagent.dataagent.trace.dto.AgentTraceVOs.TraceSessionItem;
import com.llmetor.dataagent.dataagent.trace.dto.AgentTraceVOs.TraceStep;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;

import javax.sql.DataSource;
import java.sql.Timestamp;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * 独立链路追踪查询服务单测（块 3）：H2（PostgreSQL 模式）手工造数，真实跑聚合 SQL。
 *
 * <p>覆盖：会话列表聚合与 q/agentCode/hasApi/hasHitl 筛选、普通用户数据隔离、
 * 详情主链路 2 轮 + 子智能体递归分轮 + 502→200 双 attempt API 挂载、
 * 错误逐层冒泡精确数值、工具 Span 合并（挂起 + 重放）、
 * 无 Span 老数据 hasSpanTiming=false 且轮次步骤完整、40301/40401 权限边界。
 */
class AgentTraceQueryServiceTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    private JdbcTemplate jdbc;
    private AgentTraceQueryService service;

    @BeforeEach
    void setUp() {
        DataSource ds = new DriverManagerDataSource(
                "jdbc:h2:mem:agenttrace" + System.nanoTime() + ";MODE=PostgreSQL;DB_CLOSE_DELAY=-1", "sa", "");
        jdbc = new JdbcTemplate(ds);
        createSchema();
        seed();
        service = new AgentTraceQueryService(ds,
                new MonitorQueryService(ds, new TraceQueryService(ds), 10),
                new HuaxiAuthService(ds));
    }

    // ==================== 1. 会话列表聚合 + 筛选 ====================

    @Test
    void conversationListAggregatesCountsAndTimingBars() {
        PageResult<TraceConversationItem> page =
                service.conversations(2L, null, null, null, null, null, 0, 20);

        // 普通用户 2 只有 C1/C2（C3 属于用户 9）；排序 startAt DESC → C2 在前
        assertThat(page.total()).isEqualTo(2);
        assertThat(page.items()).hasSize(2);
        assertThat(page.items().get(0).conversationId()).isEqualTo("conv_c2");
        assertThat(page.items().get(1).conversationId()).isEqualTo("conv_c1");

        TraceConversationItem c1 = page.items().get(1);
        assertThat(c1.title()).isEqualTo("Q3 资料备案率统计");
        assertThat(c1.userId()).isEqualTo("2");
        assertThat(c1.userName()).isEqualTo("张工");
        assertThat(c1.questionCount()).isEqualTo(2);
        assertThat(c1.status()).isEqualTo("completed");
        assertThat(c1.firstError()).contains("SQL 语法错误");
        assertThat(c1.startAt()).isEqualTo("2026-12-04 10:00:00.000");
        assertThat(c1.endAt()).isEqualTo("2026-12-04 10:00:40.000");
        assertThat(c1.durationMs()).isEqualTo(40_000L);
        // toolCount = 非 hitl span 数（call_sql + call_sub + 子会话 call_http）
        assertThat(c1.toolCount()).isEqualTo(3);
        assertThat(c1.apiCount()).isEqualTo(2);
        assertThat(c1.hitlCount()).isEqualTo(1);
        // errorCount = 失败工具 span（call_sql）+ 失败 http span（attempt1 502）
        assertThat(c1.errorCount()).isEqualTo(2);

        // 耗时四桶：llm=5s+3s+10s+4s+1s，tool=1s+19s+9s，api=1s+8s，hitl=2s
        assertThat(c1.timingBars().llmMs()).isEqualTo(23_000L);
        assertThat(c1.timingBars().toolMs()).isEqualTo(29_000L);
        assertThat(c1.timingBars().apiMs()).isEqualTo(9_000L);
        assertThat(c1.timingBars().hitlMs()).isEqualTo(2_000L);
        assertThat(c1.timingBars().llmPct()).isEqualTo(37);
        assertThat(c1.timingBars().toolPct()).isEqualTo(46);
        assertThat(c1.timingBars().apiPct()).isEqualTo(14);
        assertThat(c1.timingBars().hitlPct()).isEqualTo(3);

        // 根提问展开：S1 主 2 轮 + 子 1 轮；S2 主 2 轮无子
        assertThat(c1.sessions()).hasSize(2);
        TraceSessionItem s1 = c1.sessions().get(0);
        assertThat(s1.sessionId()).isEqualTo("sess_s1");
        assertThat(s1.seq()).isEqualTo(1);
        assertThat(s1.rounds()).isEqualTo(2);
        assertThat(s1.subRounds()).isEqualTo(1);
        assertThat(s1.apiCount()).isEqualTo(2);
        assertThat(s1.errorCount()).isEqualTo(2);
        assertThat(s1.durationMs()).isEqualTo(30_000L);
        TraceSessionItem s2 = c1.sessions().get(1);
        assertThat(s2.sessionId()).isEqualTo("sess_s2");
        assertThat(s2.subRounds()).isZero();
        assertThat(s2.apiCount()).isZero();
        assertThat(s2.errorCount()).isZero();

        // 子智能体聚合
        assertThat(c1.subAgents()).hasSize(1);
        assertThat(c1.subAgents().get(0).agentCode()).isEqualTo("data-analysis");
        assertThat(c1.subAgents().get(0).stepCount()).isEqualTo(1);
        assertThat(c1.subAgents().get(0).apiCount()).isEqualTo(2);
        assertThat(c1.subAgents().get(0).errorCount()).isEqualTo(1);
        assertThat(c1.subAgents().get(0).hitlCount()).isZero();
    }

    @Test
    void conversationListFiltersByKeywordAgentAndFlags() {
        assertThat(service.conversations(2L, "备案率", null, null, null, null, 0, 20).items())
                .extracting(TraceConversationItem::conversationId).containsExactly("conv_c1");
        // q 命中子会话提问/标题以外的路径：外部 API short_path
        assertThat(service.conversations(2L, "todo-page", null, null, null, null, 0, 20).items())
                .extracting(TraceConversationItem::conversationId).containsExactly("conv_c1");
        // q 命中用户名（system_users 尽力匹配）
        assertThat(service.conversations(2L, "张工", null, null, null, null, 0, 20).items())
                .extracting(TraceConversationItem::conversationId).contains("conv_c1");

        assertThat(service.conversations(2L, null, "data-analysis", null, null, null, 0, 20).items())
                .extracting(TraceConversationItem::conversationId).containsExactly("conv_c1");
        // _none：仅主路由（无子会话）
        assertThat(service.conversations(2L, null, "_none", null, null, null, 0, 20).items())
                .extracting(TraceConversationItem::conversationId).containsExactly("conv_c2");

        assertThat(service.conversations(2L, null, null, true, null, null, 0, 20).items())
                .extracting(TraceConversationItem::conversationId).containsExactly("conv_c1");
        assertThat(service.conversations(2L, null, null, null, null, true, 0, 20).items())
                .extracting(TraceConversationItem::conversationId).containsExactlyInAnyOrder("conv_c1", "conv_c2");
        assertThat(service.conversations(2L, null, null, null, true, null, 0, 20).items())
                .extracting(TraceConversationItem::conversationId).containsExactlyInAnyOrder("conv_c1", "conv_c2");

        // 分页参数上限：size 超 100 时取 100（不报错且返回全部 2 条）
        assertThat(service.conversations(2L, null, null, null, null, null, 0, 500).size()).isEqualTo(100);
    }

    @Test
    void conversationListIsolatesOtherUsersForNormalUser() {
        PageResult<TraceConversationItem> mine =
                service.conversations(2L, null, null, null, null, null, 0, 20);
        assertThat(mine.items()).extracting(TraceConversationItem::conversationId)
                .doesNotContain("conv_c3");

        PageResult<TraceConversationItem> other =
                service.conversations(9L, null, null, null, null, null, 0, 20);
        assertThat(other.total()).isEqualTo(1);
        assertThat(other.items().get(0).conversationId()).isEqualTo("conv_c3");

        // 管理员查全员
        PageResult<TraceConversationItem> admin =
                service.conversations(3L, null, null, null, null, null, 0, 20);
        assertThat(admin.total()).isEqualTo(3);
    }

    // ==================== 2. 详情：主链路 + 子智能体 + API ====================

    @Test
    void sessionDetailBuildsRoundsSubAgentAndApiSpans() {
        SessionTraceDetail detail = service.sessionDetail(2L, "sess_s1");

        assertThat(detail.conversationId()).isEqualTo("conv_c1");
        assertThat(detail.sessionId()).isEqualTo("sess_s1");
        assertThat(detail.seq()).isEqualTo(1);
        assertThat(detail.userId()).isEqualTo("2");
        assertThat(detail.question()).isEqualTo("统计备案率");
        assertThat(detail.status()).isEqualTo("completed");
        assertThat(detail.startAt()).isEqualTo("2026-12-04 10:00:00.000");
        assertThat(detail.endAt()).isEqualTo("2026-12-04 10:00:30.000");
        assertThat(detail.hasSpanTiming()).isTrue();
        assertThat(detail.rootRounds()).isEqualTo(2);
        assertThat(detail.subRounds()).isEqualTo(1);
        assertThat(detail.totalApiCalls()).isEqualTo(2);
        assertThat(detail.failedApiCalls()).isEqualTo(1);
        // breakdown：llm=主 5s+3s+子 10s；tool=1s+19s+9s；api=1s+8s；hitl=2s
        assertThat(detail.breakdown().llmMs()).isEqualTo(18_000L);
        assertThat(detail.breakdown().toolMs()).isEqualTo(29_000L);
        assertThat(detail.breakdown().apiMs()).isEqualTo(9_000L);
        assertThat(detail.breakdown().hitlMs()).isEqualTo(2_000L);

        // 起点 ❓
        assertThat(detail.userStep().id()).isEqualTo("sess_s1-user");
        assertThat(detail.userStep().question()).isEqualTo("统计备案率");
        assertThat(detail.userStep().deltaMessages()).hasSize(2);
        assertThat(detail.userStep().deltaMessages().get(1).content()).isEqualTo("统计备案率");
        assertThat(detail.userStep().startAt()).isEqualTo("2026-12-04 10:00:00.000");
        assertThat(detail.userStep().endAt()).isEqualTo("2026-12-04 10:00:10.000");
        assertThat(detail.userStep().durationMs()).isEqualTo(10_000L);

        // 第 1 轮：llm → tool → hitl → subagent
        assertThat(detail.rounds()).hasSize(2);
        TraceRound r1 = detail.rounds().get(0);
        assertThat(r1.round()).isEqualTo(1);
        assertThat(r1.roundKey()).isEqualTo("root-round-1");
        assertThat(r1.startAt()).isEqualTo("2026-12-04 10:00:05.000");
        assertThat(r1.endAt()).isEqualTo("2026-12-04 10:00:10.000");
        assertThat(r1.startOffsetMs()).isEqualTo(5_000L);
        assertThat(r1.durationMs()).isEqualTo(5_000L);
        assertThat(r1.steps()).extracting(TraceStep::type)
                .containsExactly("llm", "tool", "hitl", "subagent");
        assertThat(r1.errorCount()).isEqualTo(2);
        assertThat(r1.steps().get(0).verb()).isEqualTo("模型决策");
        // llm 步骤透传 monitor_trace 主键（接口 3 懒加载入口），工具节点无 traceId
        assertThat(r1.steps().get(0).traceId()).isEqualTo(1001L);
        // 步骤 id 全局唯一（前端选中态 key）
        assertThat(r1.steps()).extracting(TraceStep::id).doesNotHaveDuplicates();

        TraceStep sqlStep = r1.steps().get(1);
        assertThat(sqlStep.toolCallId()).isEqualTo("call_sql");
        assertThat(sqlStep.traceId()).isNull();
        assertThat(sqlStep.toolName()).isEqualTo("executeSql");
        assertThat(sqlStep.verb()).isEqualTo("执行查询");
        assertThat(sqlStep.status()).isEqualTo("error");
        assertThat(sqlStep.startAt()).isEqualTo("2026-12-04 10:00:11.000");
        assertThat(sqlStep.endAt()).isEqualTo("2026-12-04 10:00:12.000");
        assertThat(sqlStep.durationMs()).isEqualTo(1_000L);
        assertThat(sqlStep.rawArgs()).contains("doc_ledger");
        assertThat(sqlStep.rawResult()).contains("SQL 语法错误");
        assertThat(sqlStep.apiErrorCount()).isZero();
        assertThat(sqlStep.apis()).isEmpty();
        assertThat(sqlStep.summary()).contains("doc_ledger").contains("SQL 失败");

        TraceStep hitlStep = r1.steps().get(2);
        assertThat(hitlStep.type()).isEqualTo("hitl");
        assertThat(hitlStep.status()).isEqualTo("hitl");
        assertThat(hitlStep.durationMs()).isEqualTo(2_000L);
        assertThat(hitlStep.verb()).isEqualTo("执行计划确认");
        assertThat(hitlStep.summary()).contains("步骤1");

        TraceStep subStep = r1.steps().get(3);
        assertThat(subStep.type()).isEqualTo("subagent");
        assertThat(subStep.subAgent()).isNotNull();
        assertThat(subStep.subAgent().subSessionId()).isEqualTo("sess_s1_sub");
        assertThat(subStep.subAgent().agentCode()).isEqualTo("data-analysis");
        assertThat(subStep.subAgent().task()).isEqualTo("统计一下备案率");
        assertThat(subStep.subAgent().roundsCount()).isEqualTo(1);
        assertThat(subStep.subAgent().toolCount()).isEqualTo(1);
        assertThat(subStep.subAgent().apiCount()).isEqualTo(2);
        assertThat(subStep.subAgent().errorCount()).isEqualTo(1);
        assertThat(subStep.subAgent().miniPills()).contains("工具 1", "API 2", "报错 1");
        assertThat(subStep.summary()).startsWith("委派：");

        // 子智能体递归 Sub-R1：llm + tool（带 502→200 两条 API）
        assertThat(subStep.subAgent().rounds()).hasSize(1);
        TraceRound subR1 = subStep.subAgent().rounds().get(0);
        assertThat(subR1.round()).isEqualTo(1);
        assertThat(subR1.roundKey()).isEqualTo("sub-round-1");
        assertThat(subR1.errorCount()).isEqualTo(1);
        assertThat(subR1.steps()).extracting(TraceStep::type).containsExactly("llm", "tool");
        assertThat(subR1.steps().get(0).traceId()).isEqualTo(1003L);
        assertThat(subR1.steps().get(1).traceId()).isNull();
        TraceStep httpStep = subR1.steps().get(1);
        assertThat(httpStep.toolCallId()).isEqualTo("call_http");
        assertThat(httpStep.status()).isEqualTo("ok");
        assertThat(httpStep.apiErrorCount()).isEqualTo(1);
        assertThat(httpStep.apis()).hasSize(2);
        assertThat(httpStep.apis()).extracting(ApiSpan::attemptNo).containsExactly(1, 2);
        assertThat(httpStep.apis().get(0).httpStatus()).isEqualTo(502);
        assertThat(httpStep.apis().get(0).status()).isEqualTo("error");
        assertThat(httpStep.apis().get(1).httpStatus()).isEqualTo(200);
        assertThat(httpStep.apis().get(1).status()).isEqualTo("ok");
        assertThat(httpStep.apis().get(0).shortPath()).isEqualTo("/admin-api/doc/review/todo-page");
        assertThat(httpStep.summary()).contains("todo-page").contains("失败 1 次");

        // 第 2 轮：终答
        TraceRound r2 = detail.rounds().get(1);
        assertThat(r2.roundKey()).isEqualTo("root-round-2");
        assertThat(r2.errorCount()).isZero();
        assertThat(r2.steps()).hasSize(1);
        assertThat(r2.steps().get(0).type()).isEqualTo("answer");
        assertThat(r2.steps().get(0).traceId()).isEqualTo(1002L);
        assertThat(r2.steps().get(0).llmOutput()).isEqualTo("最终答案：备案率 88%");
        assertThat(r2.steps().get(0).llmThink()).isEqualTo("先查台账再汇总");
    }

    // ==================== 3. 工具 Span 合并（挂起 + 重放）与错误口径 ====================

    @Test
    void toolSpanMergeUsesEarliestStartLatestEndAndParkIsNotError() {
        SessionTraceDetail detail = service.sessionDetail(2L, "sess_s3");

        TraceRound r1 = detail.rounds().get(0);
        assertThat(r1.steps()).extracting(TraceStep::type).containsExactly("llm", "hitl", "tool");

        TraceStep parkStep = r1.steps().get(1);
        assertThat(parkStep.toolCallId()).isEqualTo("call_park");
        // 挂起 10:05:00→10:06:00 + 重放 10:06:10→10:06:15 → 合并窗口 00→15，dur=75s
        assertThat(parkStep.startAt()).isEqualTo("2026-12-04 10:05:00.000");
        assertThat(parkStep.endAt()).isEqualTo("2026-12-04 10:06:15.000");
        assertThat(parkStep.durationMs()).isEqualTo(75_000L);
        assertThat(parkStep.status()).isEqualTo("hitl");

        TraceStep badStep = r1.steps().get(2);
        assertThat(badStep.toolCallId()).isEqualTo("call_bad");
        assertThat(badStep.status()).isEqualTo("error");
        // errorCount 只算真实失败（call_bad），挂起不算
        assertThat(r1.errorCount()).isEqualTo(1);
        // hitl 耗时按合并窗口计（10:05:00→10:06:15，含人工审批等待间隔）
        assertThat(detail.breakdown().hitlMs()).isEqualTo(75_000L);
    }

    // ==================== 4. 无 Span 老数据：hasSpanTiming=false 且步骤完整 ====================

    @Test
    void sessionDetailWithoutSpansKeepsStepsWithNullTiming() {
        SessionTraceDetail detail = service.sessionDetail(2L, "sess_s2");

        assertThat(detail.hasSpanTiming()).isFalse();
        assertThat(detail.rootRounds()).isEqualTo(2);
        assertThat(detail.rounds()).hasSize(2);

        TraceRound r1 = detail.rounds().get(0);
        assertThat(r1.steps()).extracting(TraceStep::type).containsExactly("llm", "tool");
        TraceStep oldTool = r1.steps().get(1);
        assertThat(oldTool.toolCallId()).isEqualTo("call_oldsql");
        assertThat(oldTool.status()).isEqualTo("ok");
        // 精确 timing 缺失（前端显示「—」），startAt 回退轮次窗口
        assertThat(oldTool.durationMs()).isNull();
        assertThat(oldTool.endOffsetMs()).isNull();
        assertThat(oldTool.startAt()).isNotNull();
        assertThat(oldTool.apis()).isEmpty();
        assertThat(oldTool.apiErrorCount()).isZero();
        assertThat(r1.errorCount()).isZero();

        assertThat(detail.rounds().get(1).steps().get(0).type()).isEqualTo("answer");
        assertThat(detail.rounds().get(1).steps().get(0).llmOutput()).isEqualTo("第二个回答");
    }

    // ==================== 5. 权限边界：40301 / 40401 / 管理员放行 ====================

    @Test
    void permissionAndNotFoundBoundaries() {
        // 非本人非管理员
        assertThatThrownBy(() -> service.sessionDetail(9L, "sess_s1"))
                .isInstanceOf(AgentTraceQueryService.TraceAccessDeniedException.class)
                .hasMessage(AgentTraceQueryService.MSG_FORBIDDEN);
        assertThatThrownBy(() -> service.roundDetail(9L, 1001L))
                .isInstanceOf(AgentTraceQueryService.TraceAccessDeniedException.class)
                .hasMessage(AgentTraceQueryService.MSG_FORBIDDEN);

        // 管理员放行
        assertThat(service.sessionDetail(3L, "sess_s1").sessionId()).isEqualTo("sess_s1");
        assertThat(service.roundDetail(3L, 1001L)).isNotNull();

        // 不存在
        assertThatThrownBy(() -> service.sessionDetail(2L, "sess_not_exists"))
                .isInstanceOf(AgentTraceQueryService.TraceNotFoundException.class)
                .hasMessage(AgentTraceQueryService.MSG_NOT_FOUND);
        assertThatThrownBy(() -> service.roundDetail(2L, 999_999L))
                .isInstanceOf(AgentTraceQueryService.TraceNotFoundException.class);

        // 本人在轮次接口可读（payload 懒加载）
        assertThat(service.roundDetail(2L, 1001L).sessionId()).isEqualTo("sess_s1");
        assertThat(service.roundDetail(2L, 1001L).inputData()).contains("统计备案率");
    }

    // ==================== 建表与造数 ====================

    private void createSchema() {
        jdbc.execute("""
                CREATE TABLE agentx_monitor_conversation (
                  id bigint PRIMARY KEY, conversation_id varchar(100), user_id varchar(100), title varchar(120),
                  question_count int DEFAULT 0, total_rounds int DEFAULT 0, fail_rounds int DEFAULT 0,
                  prompt_tokens bigint DEFAULT 0, completion_tokens bigint DEFAULT 0, status varchar(20),
                  started_at timestamp, last_active_at timestamp, created_at timestamp DEFAULT CURRENT_TIMESTAMP)
                """);
        jdbc.execute("""
                CREATE TABLE agentx_monitor_session (
                  id bigint PRIMARY KEY, conversation_id varchar(100), session_id varchar(100), seq int,
                  user_id varchar(100), question CLOB, status varchar(20), answer CLOB,
                  rounds int, fail_rounds int, prompt_tokens bigint, completion_tokens bigint, duration_ms bigint,
                  first_error CLOB, created_at timestamp, completed_at timestamp,
                  agent_code varchar(50) DEFAULT 'router', parent_session_id varchar(100),
                  parent_tool_call_id varchar(100))
                """);
        jdbc.execute("""
                CREATE TABLE agentx_monitor_trace (
                  id bigint PRIMARY KEY, conversation_id varchar(100), session_id varchar(100), round int,
                  round_type varchar(10), tool_names varchar array NULL, input_chars int,
                  prompt_tokens bigint, completion_tokens bigint, duration_ms bigint, think_duration_ms bigint,
                  success int DEFAULT 1, error_message CLOB, created_at timestamp,
                  agent_code varchar(50) DEFAULT 'router', parent_session_id varchar(100))
                """);
        jdbc.execute("""
                CREATE TABLE agentx_trace_payload (
                  trace_id bigint PRIMARY KEY, input_data CLOB, output_data CLOB, think CLOB,
                  created_at timestamp DEFAULT CURRENT_TIMESTAMP)
                """);
        // 与 TraceSpanStore / V12 同构
        jdbc.execute("""
                CREATE TABLE agentx_trace_tool_span (
                  id bigint PRIMARY KEY, conversation_id varchar(100) NOT NULL, session_id varchar(100) NOT NULL,
                  round int NOT NULL, tool_call_id varchar(100) NOT NULL, agent_code varchar(50) DEFAULT 'router',
                  tool_name varchar(120) NOT NULL, span_type varchar(20) DEFAULT 'tool',
                  started_at timestamp(3) NOT NULL, ended_at timestamp(3) NOT NULL,
                  duration_ms bigint DEFAULT 0, success int DEFAULT 1, error_message text NULL)
                """);
        jdbc.execute("""
                CREATE TABLE agentx_trace_http_span (
                  id bigint PRIMARY KEY, conversation_id varchar(100) NOT NULL, session_id varchar(100) NOT NULL,
                  tool_call_id varchar(100) NOT NULL, agent_code varchar(50) DEFAULT 'router',
                  attempt_no int DEFAULT 1, method varchar(12) NOT NULL, url text NOT NULL,
                  short_path varchar(255) NOT NULL, query_json text NULL, req_headers_json text NULL,
                  req_body text NULL, req_truncated int DEFAULT 0, http_status int NULL,
                  status_text varchar(64) NULL, resp_headers_json text NULL, resp_body text NULL,
                  resp_truncated int DEFAULT 0, started_at timestamp(3) NOT NULL, ended_at timestamp(3) NOT NULL,
                  duration_ms bigint DEFAULT 0, success int DEFAULT 1, error_message text NULL)
                """);
        // 华西主库三表（isAdmin / userName 用；此处只建所需列）
        jdbc.execute("CREATE TABLE system_users (id bigint PRIMARY KEY, username varchar(64), nickname varchar(64), deleted int DEFAULT 0)");
        jdbc.execute("CREATE TABLE system_role (id bigint PRIMARY KEY, code varchar(50), status int DEFAULT 0, deleted int DEFAULT 0)");
        jdbc.execute("CREATE TABLE system_user_role (id bigint PRIMARY KEY, user_id bigint, role_id bigint, deleted int DEFAULT 0)");
    }

    private void seed() {
        jdbc.update("INSERT INTO system_users (id, username, nickname, deleted) VALUES (2, 'zhanggong', '张工', 0)");
        jdbc.update("INSERT INTO system_users (id, username, nickname, deleted) VALUES (3, 'admin', '管理员', 0)");
        jdbc.update("INSERT INTO system_users (id, username, nickname, deleted) VALUES (9, 'other', '李四', 0)");
        jdbc.update("INSERT INTO system_role (id, code, status, deleted) VALUES (1, 'admin', 0, 0)");
        jdbc.update("INSERT INTO system_user_role (id, user_id, role_id, deleted) VALUES (1, 3, 1, 0)");

        // ── 会话窗口 ──
        conversation(1, "conv_c1", "2", "Q3 资料备案率统计", "completed",
                "2026-12-04 10:00:00.000", "2026-12-04 10:00:40.000", 1700, 350);
        conversation(2, "conv_c2", "2", "计划确认链路", "completed",
                "2026-12-04 10:05:00.000", "2026-12-04 10:06:20.000", 100, 20);
        conversation(3, "conv_c3", "9", "他人会话", "completed",
                "2026-12-04 09:00:00.000", "2026-12-04 09:00:10.000", 10, 5);

        // ── 提问（根 + 子） ──
        session(11, "conv_c1", "sess_s1", 1, "2", "统计备案率", "completed",
                2, 1000, 200, 30_000, "2026-12-04 10:00:00.000", "2026-12-04 10:00:30.000",
                "router", null, null, null);
        session(12, "conv_c1", "sess_s2", 2, "2", "第二个问题", "completed",
                2, 500, 100, 5_000, "2026-12-04 10:00:35.000", "2026-12-04 10:00:40.000",
                "router", null, null, null);
        session(13, "conv_c1", "sess_s1_sub", 0, "2", "统计一下备案率", "completed",
                1, 300, 50, 19_000, "2026-12-04 10:00:11.000", "2026-12-04 10:00:30.000",
                "data-analysis", "sess_s1", "call_sub", null);
        session(14, "conv_c2", "sess_s3", 1, "2", "确认计划", "completed",
                1, 100, 20, 75_000, "2026-12-04 10:05:00.000", "2026-12-04 10:06:15.000",
                "router", null, null, null);
        session(15, "conv_c3", "sess_s4", 1, "9", "别人的问题", "completed",
                1, 10, 5, 1_000, "2026-12-04 09:00:00.000", "2026-12-04 09:00:01.000",
                "router", null, null, null);

        // ── 轮次 + payload（主链路会话 S1：R1 工具轮 / R2 终答） ──
        String s1Input1 = messages(
                msg("system", "sys", null),
                msg("user", "统计备案率", null));
        String s1Output1 = toolCalls(
                call("call_sql", "executeSql", "{\"sql\":\"select * from doc_ledger\"}"),
                call("call_confirm", "confirm_plan", "{\"plan\":\"步骤1：查备案\"}"),
                call("call_sub", "call_data_analysis", "{\"task\":\"统计一下备案率\"}"));
        trace(1001, "conv_c1", "sess_s1", 1, "tool", 600, 100, 5_000, true,
                "2026-12-04 10:00:10.000", s1Input1, s1Output1, null);

        String s1Input2 = messages(
                msg("system", "sys", null),
                msg("user", "统计备案率", null),
                msg("tool", "❌ 执行失败（耗时 12ms）：SQL 语法错误", "call_sql"),
                msg("tool", "已确认", "call_confirm"),
                msg("tool", "子助手已完成统计", "call_sub"));
        trace(1002, "conv_c1", "sess_s1", 2, "text", 400, 100, 3_000, true,
                "2026-12-04 10:00:20.000", s1Input2,
                "{\"content\":\"最终答案：备案率 88%\"}", "先查台账再汇总");

        // 子会话 S1SUB：Sub-R1 工具轮（外部 HTTP 工具）
        trace(1003, "conv_c1", "sess_s1_sub", 1, "tool", 300, 50, 10_000, true,
                "2026-12-04 10:00:21.000",
                messages(msg("system", "sub", null), msg("user", "统计一下备案率", null)),
                toolCalls(call("call_http", "listReviewTasks", "{\"pageNo\":1}")), null);

        // 第二个提问 S2：R1 工具轮（无 Span 老数据）/ R2 终答
        trace(1004, "conv_c1", "sess_s2", 1, "tool", 300, 50, 4_000, true,
                "2026-12-04 10:00:36.000",
                messages(msg("system", "sys", null), msg("user", "第二个问题", null)),
                toolCalls(call("call_oldsql", "executeSql", "{\"sql\":\"select * from doc_review\"}")), null);
        trace(1005, "conv_c1", "sess_s2", 2, "text", 200, 50, 1_000, true,
                "2026-12-04 10:00:39.000",
                messages(msg("system", "sys", null), msg("user", "第二个问题", null),
                        msg("tool", "查询成功", "call_oldsql")),
                "{\"content\":\"第二个回答\"}", null);

        // 计划确认会话 S3：R1 工具轮（park + replay + 真实失败）
        trace(1006, "conv_c2", "sess_s3", 1, "tool", 100, 20, 75_000, true,
                "2026-12-04 10:06:15.000",
                messages(msg("system", "sys", null), msg("user", "确认计划", null)),
                toolCalls(call("call_park", "confirm_plan", "{\"plan\":\"提交审批\"}"),
                        call("call_bad", "executeSql", "{\"sql\":\"select * from missing_table\"}")), null);

        // 他人会话 S4
        trace(1007, "conv_c3", "sess_s4", 1, "text", 10, 5, 1_000, true,
                "2026-12-04 09:00:01.000",
                messages(msg("system", "sys", null), msg("user", "别人的问题", null)),
                "{\"content\":\"别人的回答\"}", null);

        // ── 工具 Span（主链路 S1） ──
        toolSpan(2001, "conv_c1", "sess_s1", "call_sql", "router", "executeSql", "tool",
                "2026-12-04 10:00:11.000", "2026-12-04 10:00:12.000", 1_000, false, "SQL 语法错误");
        toolSpan(2002, "conv_c1", "sess_s1", "call_confirm", "router", "confirm_plan", "hitl",
                "2026-12-04 10:00:11.000", "2026-12-04 10:00:13.000", 2_000, true,
                "HITL挂起等待人工处理");
        toolSpan(2003, "conv_c1", "sess_s1", "call_sub", "router", "call_data_analysis", "subagent",
                "2026-12-04 10:00:11.000", "2026-12-04 10:00:30.000", 19_000, true, null);
        // 子会话工具 Span（外部 API 工具）
        toolSpan(2004, "conv_c1", "sess_s1_sub", "call_http", "data-analysis", "listReviewTasks", "tool",
                "2026-12-04 10:00:12.000", "2026-12-04 10:00:21.000", 9_000, true, null);

        // ── 外部 HTTP Span（502 重试 200，两次尝试各一行） ──
        httpSpan(3001, "conv_c1", "sess_s1_sub", "call_http", "data-analysis", 1, "GET",
                "http://main.local/admin-api/doc/review/todo-page?pageNo=1",
                "/admin-api/doc/review/todo-page", 502, "Bad Gateway",
                "2026-12-04 10:00:12.000", "2026-12-04 10:00:13.000", 1_000, false, "HTTP 502 Bad Gateway");
        httpSpan(3002, "conv_c1", "sess_s1_sub", "call_http", "data-analysis", 2, "GET",
                "http://main.local/admin-api/doc/review/todo-page?pageNo=1",
                "/admin-api/doc/review/todo-page", 200, "OK",
                "2026-12-04 10:00:13.000", "2026-12-04 10:00:21.000", 8_000, true, null);

        // ── 计划确认会话 S3：同 call_id 挂起 + 恢复重放（合并窗口），另加真实失败 ──
        toolSpan(2005, "conv_c2", "sess_s3", "call_park", "router", "confirm_plan", "hitl",
                "2026-12-04 10:05:00.000", "2026-12-04 10:06:00.000", 60_000, true,
                "HITL挂起等待人工处理");
        toolSpan(2006, "conv_c2", "sess_s3", "call_park", "router", "confirm_plan", "hitl",
                "2026-12-04 10:06:10.000", "2026-12-04 10:06:15.000", 5_000, true, null);
        toolSpan(2007, "conv_c2", "sess_s3", "call_bad", "router", "executeSql", "tool",
                "2026-12-04 10:05:01.000", "2026-12-04 10:05:02.000", 1_000, false, "SQL 失败：表不存在");
    }

    private void conversation(long id, String convId, String userId, String title, String status,
                              String startedAt, String lastActiveAt, long prompt, long completion) {
        jdbc.update("""
                INSERT INTO agentx_monitor_conversation
                  (id, conversation_id, user_id, title, status, prompt_tokens, completion_tokens, started_at, last_active_at)
                VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?)
                """, id, convId, userId, title, status, prompt, completion,
                ts(startedAt), ts(lastActiveAt));
    }

    private void session(long id, String convId, String sessionId, int seq, String userId, String question,
                         String status, int rounds, long prompt, long completion, long durationMs,
                         String createdAt, String completedAt, String agentCode,
                         String parentSessionId, String parentToolCallId, String firstError) {
        jdbc.update("""
                INSERT INTO agentx_monitor_session
                  (id, conversation_id, session_id, seq, user_id, question, status, rounds, prompt_tokens,
                   completion_tokens, duration_ms, created_at, completed_at, agent_code,
                   parent_session_id, parent_tool_call_id, first_error)
                VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                """, id, convId, sessionId, seq, userId, question, status, rounds, prompt, completion,
                durationMs, ts(createdAt), ts(completedAt), agentCode, parentSessionId, parentToolCallId,
                firstError);
    }

    private void trace(long id, String convId, String sessionId, int round, String roundType,
                       long prompt, long completion, long durationMs, boolean success, String createdAt,
                       String inputData, String outputData, String think) {
        jdbc.update("""
                INSERT INTO agentx_monitor_trace
                  (id, conversation_id, session_id, round, round_type, prompt_tokens, completion_tokens,
                   duration_ms, success, created_at, agent_code)
                VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, 'router')
                """, id, convId, sessionId, round, roundType, prompt, completion, durationMs,
                success ? 1 : 0, ts(createdAt));
        jdbc.update("INSERT INTO agentx_trace_payload (trace_id, input_data, output_data, think) VALUES (?, ?, ?, ?)",
                id, inputData, outputData, think);
    }

    private void toolSpan(long id, String convId, String sessionId, String callId, String agentCode,
                          String toolName, String spanType, String startedAt, String endedAt,
                          long durationMs, boolean success, String error) {
        jdbc.update("""
                INSERT INTO agentx_trace_tool_span
                  (id, conversation_id, session_id, round, tool_call_id, agent_code, tool_name, span_type,
                   started_at, ended_at, duration_ms, success, error_message)
                VALUES (?, ?, ?, 1, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                """, id, convId, sessionId, callId, agentCode, toolName, spanType,
                ts(startedAt), ts(endedAt), durationMs, success ? 1 : 0, error);
    }

    private void httpSpan(long id, String convId, String sessionId, String callId, String agentCode,
                          int attemptNo, String method, String url, String shortPath,
                          Integer httpStatus, String statusText, String startedAt, String endedAt,
                          long durationMs, boolean success, String error) {
        jdbc.update("""
                INSERT INTO agentx_trace_http_span
                  (id, conversation_id, session_id, tool_call_id, agent_code, attempt_no, method, url,
                   short_path, query_json, req_headers_json, req_body, req_truncated, http_status,
                   status_text, resp_headers_json, resp_body, resp_truncated, started_at, ended_at,
                   duration_ms, success, error_message)
                VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, 0, ?, ?, ?, ?, 0, ?, ?, ?, ?, ?)
                """, id, convId, sessionId, callId, agentCode, attemptNo, method, url, shortPath,
                "{\"pageNo\":\"1\"}", "{\"Authorization\":\"Bearer ***e81a\"}", null,
                httpStatus, statusText, "{\"Content-Type\":\"application/json\"}",
                "resp-body-attempt-" + attemptNo, ts(startedAt), ts(endedAt), durationMs,
                success ? 1 : 0, error);
    }

    // ── JSON 造数小工具 ──

    private static Map<String, Object> msg(String role, String content, String toolCallId) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("role", role);
        m.put("content", content);
        if (toolCallId != null) {
            m.put("tool_call_id", toolCallId);
        }
        return m;
    }

    private static String messages(Map<String, Object>... msgs) {
        try {
            return MAPPER.writeValueAsString(List.of(msgs));
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    private static Map<String, Object> call(String id, String name, String arguments) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("id", id);
        m.put("name", name);
        m.put("arguments", arguments);
        return m;
    }

    private static String toolCalls(Map<String, Object>... calls) {
        try {
            return MAPPER.writeValueAsString(Map.of("tool_calls", List.of(calls)));
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    private static Timestamp ts(String value) {
        return Timestamp.valueOf(value);
    }
}
