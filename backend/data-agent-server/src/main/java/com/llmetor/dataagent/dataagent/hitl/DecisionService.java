package com.llmetor.dataagent.dataagent.hitl;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.llmetor.dataagent.dataagent.action.ActionAuditLogger;
import com.llmetor.dataagent.dataagent.action.ConfirmTokenService;
import com.llmetor.dataagent.dataagent.action.review.ReviewFastSubmitService;
import com.llmetor.dataagent.dataagent.hitl.DecisionModels.*;
import static com.llmetor.dataagent.dataagent.hitl.DecisionModels.*;
import com.llmetor.miniagentx.agent.ToolExecutionContext;
import com.llmetor.miniagentx.model.AgentStreamEvent;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.annotation.Lazy;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.DefaultTransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.util.StringUtils;
import org.springframework.web.server.ResponseStatusException;

import javax.sql.DataSource;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Duration;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * 一期 HITL 核心决策单与会话级授权服务：
 * <ul>
 *   <li>决策单持久化（agentx_decision），替代内存 ConfirmTokenService；</li>
 *   <li>安全防线：CAS 乐观锁、commandId 幂等、ownerUserId 归属校验、payloadHash 防篡改；</li>
 *   <li>会话级同类放行（agentx_decision_grant）：按 scopeKey 精确匹配，含 max_uses 配额、硬超时与一键撤销；</li>
 *   <li>生命周期管理：过期自动失效（定时+按需）、新消息 TakeOver 置为 SUPERSEDED。</li>
 * </ul>
 */
@Slf4j
@Service
public class DecisionService {

    private static final DateTimeFormatter TS_FMT = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss");

    /** 快轨执行未预期异常的降级错误码（前端按失败提示人工处理，decision 卡片保持已签字态） */
    private static final String ERROR_EXECUTION = "EXECUTION_ERROR";

    private final JdbcTemplate jdbc;
    private final TransactionTemplate txTemplate;
    private final ObjectMapper objectMapper;
    private final ConfirmTokenService confirmTokenService;
    private final HitlProperties properties;
    private final DecisionAwaitRegistry awaitRegistry;
    /**
     * 快轨直出 L3 终签执行器（{@code resolution_mode='FAST_TRACK_DIRECT'} 的决策单在
     * {@code ALLOW_ONCE} 批准后同步执行主平台写）。字段注入 + {@link Lazy} 断开
     * hitl ↔ review 构造环；单测手动构造时可保持 null（快轨执行路径不生效）。
     */
    @Autowired(required = false)
    @Lazy
    private ReviewFastSubmitService fastSubmitService;
    /** 快轨执行未预期异常的兜底审计（字段注入，单测手动构造时可为 null） */
    @Autowired(required = false)
    private ActionAuditLogger auditLogger;
    /** 表单挂起期间对话轮次预填命中标记（decisionId → 本轮是否调用过 prefill_fill_form） */
    private final ConcurrentHashMap<String, AtomicBoolean> turnPrefillWatch = new ConcurrentHashMap<>();

    public DecisionService(DataSource dataSource,
                           ObjectMapper objectMapper,
                           ConfirmTokenService confirmTokenService,
                           HitlProperties properties) {
        this(dataSource, objectMapper, confirmTokenService, properties, new DecisionAwaitRegistry());
    }

    @Autowired
    public DecisionService(DataSource dataSource,
                           ObjectMapper objectMapper,
                           ConfirmTokenService confirmTokenService,
                           HitlProperties properties,
                           DecisionAwaitRegistry awaitRegistry) {
        this.jdbc = new JdbcTemplate(dataSource);
        DefaultTransactionDefinition txDef = new DefaultTransactionDefinition();
        txDef.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRED);
        this.txTemplate = new TransactionTemplate(new DataSourceTransactionManager(dataSource), txDef);
        this.objectMapper = objectMapper;
        this.confirmTokenService = confirmTokenService;
        this.properties = properties;
        this.awaitRegistry = awaitRegistry != null ? awaitRegistry : new DecisionAwaitRegistry();
        initSchema();
    }

    private void initSchema() {
        execDdl("""
                CREATE TABLE IF NOT EXISTS agentx_decision (
                  decision_id        varchar(64)  NOT NULL,
                  conversation_id    varchar(100) NOT NULL,
                  session_id         varchar(100) NOT NULL,
                  tool_call_id       varchar(100) DEFAULT NULL,
                  agent_code         varchar(64)  DEFAULT NULL,
                  owner_user_id      bigint       NOT NULL,
                  type               varchar(32)  NOT NULL,
                  status             varchar(32)  NOT NULL,
                  revision           int          NOT NULL DEFAULT 1,
                  tool_name          varchar(100) NOT NULL,
                  scope_key          varchar(255) DEFAULT NULL,
                  action_summary     text         NOT NULL,
                  payload_json       text         NOT NULL,
                  payload_hash       varchar(128) NOT NULL,
                  options_json       text         DEFAULT NULL,
                  decision_option    varchar(64)  DEFAULT NULL,
                  answer_json        text         DEFAULT NULL,
                  user_words         text         DEFAULT NULL,
                  grant_id           varchar(64)  DEFAULT NULL,
                  answered_by        bigint       DEFAULT NULL,
                  answered_by_name   varchar(100) DEFAULT NULL,
                  client_ip          varchar(64)  DEFAULT NULL,
                  command_id         varchar(64)  DEFAULT NULL,
                  expires_at         timestamp    NOT NULL,
                  created_at         timestamp    NOT NULL DEFAULT CURRENT_TIMESTAMP,
                  answered_at        timestamp    DEFAULT NULL,
                  consumed_at        timestamp    DEFAULT NULL,
                  resolution_mode    varchar(32)  DEFAULT NULL,
                  PRIMARY KEY (decision_id)
                )
                """);
        execDdl("ALTER TABLE agentx_decision ADD COLUMN IF NOT EXISTS resolution_mode varchar(32) DEFAULT NULL");
        execDdl("CREATE INDEX IF NOT EXISTS idx_decision_conv_status ON agentx_decision (conversation_id, status)");
        execDdl("CREATE INDEX IF NOT EXISTS idx_decision_owner_status ON agentx_decision (owner_user_id, status, expires_at)");
        execDdl("CREATE UNIQUE INDEX IF NOT EXISTS uk_decision_cmd ON agentx_decision (decision_id, command_id) WHERE command_id IS NOT NULL");

        execDdl("""
                CREATE TABLE IF NOT EXISTS agentx_decision_grant (
                  grant_id           varchar(64)  NOT NULL,
                  user_id            bigint       NOT NULL,
                  conversation_id    varchar(100) NOT NULL,
                  source_decision_id varchar(64)  NOT NULL,
                  tool_name          varchar(100) NOT NULL,
                  scope_key          varchar(255) NOT NULL,
                  scope_desc         varchar(500) DEFAULT NULL,
                  status             varchar(20)  NOT NULL DEFAULT 'ACTIVE',
                  max_uses           int          NOT NULL DEFAULT 20,
                  used_count         int          NOT NULL DEFAULT 0,
                  expires_at         timestamp    NOT NULL,
                  created_at         timestamp    NOT NULL DEFAULT CURRENT_TIMESTAMP,
                  revoked_at         timestamp    DEFAULT NULL,
                  PRIMARY KEY (grant_id)
                )
                """);
        execDdl("CREATE INDEX IF NOT EXISTS idx_grant_lookup ON agentx_decision_grant (user_id, conversation_id, scope_key, status)");
    }

    private void execDdl(String sql) {
        try {
            jdbc.execute(sql);
        } catch (Exception e) {
            log.debug("[hitl] DDL 执行跳过（若已存在或方言不支持可忽略）: {}", e.getMessage());
        }
    }

    public HitlProperties getProperties() {
        return properties;
    }

    /** 是否启用 HITL（支持按工具粒度灰度） */
    public boolean isHitlEnabled(String toolName) {
        if (!properties.isEnabled()) {
            return false;
        }
        return properties.getDisabledTools() == null || !properties.getDisabledTools().contains(toolName);
    }

    /** 复用规范化 SHA-256 哈希算法 */
    public String payloadHash(Object payload) {
        return confirmTokenService.payloadHash(payload);
    }

    /**
     * 创建决策单；若允许会话级同类放行且命中有效授权，则自动扣减配额并落库 AUTO_APPROVED_BY_GRANT 记录。
     */
    public CreateResult createOrAutoApprove(CreateDecisionRequest req) {
        // 二期 HITL 慢路径恢复：若当前处于 HITL_TOOL_REQUEST 恢复重放，复用已存在的决策单，不重复建单
        String resumeDecId = ToolExecutionContext.currentResumeDecisionId();
        if (StringUtils.hasText(resumeDecId)) {
            DecisionEntity existing = findById(resumeDecId);
            if (existing != null && existing.ownerUserId() == req.ownerUserId()
                    && Objects.equals(existing.toolName(), req.toolName())) {
                log.info("[hitl] 慢路径恢复复用原决策单: decisionId={}, status={}, tool={}",
                        existing.decisionId(), existing.status(), req.toolName());
                return new CreateResult(existing, toCardPayload(existing, null), false, null);
            }
        }

        String rootConvId = resolveConversationId(req.conversationId());
        String toolCallId = StringUtils.hasText(req.toolCallId())
                ? req.toolCallId() : ToolExecutionContext.currentToolCallId();
        String agentCode = StringUtils.hasText(req.agentCode())
                ? req.agentCode() : ToolExecutionContext.currentAgentCode();
        String sessionId = StringUtils.hasText(req.sessionId()) ? req.sessionId() : rootConvId;

        int ttlMin = req.ttlMinutes() != null && req.ttlMinutes() > 0
                ? req.ttlMinutes() : properties.getDefaultTtlMinutes();
        LocalDateTime now = LocalDateTime.now();
        LocalDateTime expiresAt = now.plusMinutes(ttlMin);

        String payloadJson = toJson(req.rawPayload());
        String optionsJson = buildOptionsMetaJson(req);

        // 检查会话级同类放行（安全红线：仅 PERMISSION 类型允许同类放行，QUESTION/VERIFY_OUTCOME/PLAN_CONFIRM 绝对禁止）
        String effectiveType = StringUtils.hasText(req.type()) ? req.type().trim().toUpperCase() : TYPE_PERMISSION;
        boolean permissionType = TYPE_PERMISSION.equals(effectiveType);
        DecisionGrantEntity matchedGrant = null;
        if (permissionType && req.allowSessionGrant() && StringUtils.hasText(req.scopeKey())) {
            matchedGrant = tryConsumeGrant(req.ownerUserId(), rootConvId, req.scopeKey());
        }

        String decisionId = "dec_" + UUID.randomUUID().toString().replace("-", "").substring(0, 16);
        String status = matchedGrant != null ? STATUS_AUTO_APPROVED_BY_GRANT : STATUS_PENDING;
        String decisionOption = matchedGrant != null ? OPTION_ALLOW_SESSION : null;
        String grantId = matchedGrant != null ? matchedGrant.grantId() : null;
        LocalDateTime answeredAt = matchedGrant != null ? now : null;
        Long answeredBy = matchedGrant != null ? req.ownerUserId() : null;

        jdbc.update("""
                INSERT INTO agentx_decision (
                  decision_id, conversation_id, session_id, tool_call_id, agent_code, owner_user_id,
                  type, status, revision, tool_name, scope_key, action_summary, payload_json, payload_hash,
                  options_json, decision_option, grant_id, answered_by, expires_at, created_at, answered_at
                ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, 1, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                """,
                decisionId, rootConvId, sessionId, toolCallId, agentCode, req.ownerUserId(),
                req.type(), status, req.toolName(), req.scopeKey(), req.actionSummary(),
                payloadJson, req.payloadHash(), optionsJson, decisionOption, grantId, answeredBy,
                Timestamp.valueOf(expiresAt), Timestamp.valueOf(now),
                answeredAt != null ? Timestamp.valueOf(answeredAt) : null);

        DecisionEntity entity = findById(decisionId);
        ToolExecutionContext.HitlQueueInfo queueInfo = ToolExecutionContext.currentQueueInfo();
        HitlCardPayload card = toCardPayload(entity, null, queueInfo);

        if (matchedGrant != null) {
            log.info("[hitl] 命中会话级同类放行: decisionId={}, grantId={}, tool={}, scopeKey={}, used={}/{}",
                    decisionId, matchedGrant.grantId(), req.toolName(), req.scopeKey(),
                    matchedGrant.usedCount(), matchedGrant.maxUses());
            return new CreateResult(entity, card, true, matchedGrant);
        }

        // 未命中放行：向主会话 SSE 流推送 HITL_REQUEST（附带队列进度 1/3 与排队预览）
        ToolExecutionContext.emit(AgentStreamEvent.hitlRequest(decisionId, req.type(), card));
        log.info("[hitl] 创建待决策单: decisionId={}, convId={}, userId={}, tool={}, allowSessionGrant={}, queue={}/{}",
                decisionId, rootConvId, req.ownerUserId(), req.toolName(), req.allowSessionGrant(),
                queueInfo != null ? queueInfo.index() : 1, queueInfo != null ? queueInfo.total() : 1);
        return new CreateResult(entity, card, false, null);
    }

    /** 二期/三期 HITL：进入在线原地等待（进入前预落盘 PauseState，默认对齐最长 30 分钟有效期） */
    public DecisionAwaitRegistry.AwaitResult awaitDecision(String decisionId) {
        return awaitDecision(decisionId, true);
    }

    /** 三期 HITL：savePrePark=true 落挂起快照走长窗口在线等待（默认 1800s）；savePrePark=false（可选澄清）不落挂起快照，同样对齐最大 30 分钟等待窗口 */
    public DecisionAwaitRegistry.AwaitResult awaitDecision(String decisionId, boolean savePrePark) {
        if (savePrePark) {
            ToolExecutionContext.savePreParkState(decisionId);
        }
        long timeoutSec = savePrePark
                ? properties.getInlineAwaitSeconds()
                : Math.min(properties.getInlineAwaitSeconds(), properties.getSoftAwaitSeconds());
        return awaitRegistry.registerAndAwait(decisionId, timeoutSec, this::findById);
    }

    /** 三期 HITL：收集型问答超时软收尾（不卡死会话，发 HITL_WITHDRAWN） */
    public void markSoftTimedOut(String decisionId) {
        if (!StringUtils.hasText(decisionId)) {
            return;
        }
        int updated = jdbc.update(
                "UPDATE agentx_decision SET status = ?, revision = revision + 1 WHERE decision_id = ? AND status = ?",
                STATUS_TIMED_OUT_SOFT, decisionId, STATUS_PENDING);
        if (updated > 0) {
            DecisionEntity entity = findById(decisionId);
            emitWithdrawn(entity);
            log.info("[hitl] 收集型问答超时自动跳过: decisionId={}", decisionId);
        }
    }

    /** 二期 HITL：向 SSE 推送 HITL_RESOLVED（用于拒绝或消费完成时折叠卡片） */
    public void emitResolved(DecisionEntity entity) {
        if (entity != null) {
            ToolExecutionContext.emit(AgentStreamEvent.hitlResolved(
                    entity.decisionId(), entity.type(), toCardPayload(entity, null)));
        }
    }

    /** 二期 HITL：向 SSE 推送 HITL_WITHDRAWN */
    public void emitWithdrawn(DecisionEntity entity) {
        if (entity != null) {
            ToolExecutionContext.emit(AgentStreamEvent.hitlWithdrawn(
                    entity.decisionId(), entity.type(), toCardPayload(entity, null)));
        }
    }

    /**
     * 人工签字审批 / 问答提交 / 核对拍板 / 计划确认（CAS 乐观锁 + 真人鉴权 + 幂等键 + 风险门控）。
     */
    public DecideResponse decide(String decisionId, long currentUserId, String currentUserName,
                                 String clientIp, DecideRequest req) {
        if (req == null || !StringUtils.hasText(req.option())) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "审批选项不能为空");
        }
        String option = req.option().trim().toUpperCase();

        DecisionEntity entity = findById(decisionId);
        if (entity == null) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "审批单不存在: " + decisionId);
        }

        // 校验选项与决策单类型是否匹配
        validateOptionForType(entity.type(), option);

        // 1. 归属权校验（严禁越权替他人审批）
        if (entity.ownerUserId() != currentUserId) {
            log.warn("[hitl] 越权审批拦截: decisionId={}, owner={}, actor={}",
                    decisionId, entity.ownerUserId(), currentUserId);
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, "无权操作他人的审批单");
        }

        // 2. commandId 幂等键检查（防双击并发重放，保留原决议模式）
        if (StringUtils.hasText(req.commandId()) && req.commandId().equals(entity.commandId())) {
            log.info("[hitl] 命中幂等重放: decisionId={}, commandId={}", decisionId, req.commandId());
            String prevMode = StringUtils.hasText(entity.resolutionMode())
                    ? entity.resolutionMode() : MODE_NEED_RESUME;
            // 快轨单的重放响应同样标记已执行，前端据此跳过慢轨 resume；拒绝态沿用慢轨口径
            if (RESOLUTION_MODE_FAST_TRACK_DIRECT.equals(prevMode)) {
                prevMode = OPTION_ALLOW_ONCE.equals(entity.decisionOption())
                        ? MODE_FAST_TRACK_EXECUTED : MODE_NEED_RESUME;
            }
            return buildDecideResponse(entity, prevMode);
        }

        // 3. 过期校验
        LocalDateTime now = LocalDateTime.now();
        if (entity.expiresAt() != null && now.isAfter(entity.expiresAt())) {
            if (STATUS_PENDING.equals(entity.status())) {
                jdbc.update("UPDATE agentx_decision SET status = ?, revision = revision + 1 "
                                + "WHERE decision_id = ? AND status = ?",
                        STATUS_EXPIRED, decisionId, STATUS_PENDING);
            }
            throw new ResponseStatusException(HttpStatus.GONE, "EXPIRED: 该审批单已过期失效，请重新发起");
        }

        // 4. 状态校验
        if (!STATUS_PENDING.equals(entity.status())) {
            throw new ResponseStatusException(HttpStatus.CONFLICT,
                    "该审批单当前状态不可操作（" + entity.status() + "），请刷新页面");
        }

        // 快轨直出标记必须在事务覆写 resolution_mode 之前从 entity 读取：
        // 批准（ALLOW_ONCE）后同步执行主平台写，不等待、不重发
        final boolean fastTrack = RESOLUTION_MODE_FAST_TRACK_DIRECT.equals(entity.resolutionMode());

        // 5. 乐观锁版本校验
        int expectedRev = req.revision() != null ? req.revision() : entity.revision();
        if (expectedRev != entity.revision()) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "审批单版本已变更，请刷新后重试");
        }

        // 6. L3 不可逆工具及非 PERMISSION 类型禁止本会话同类放行（收集型权限隔离硬拦截）
        Map<String, Object> optsMeta = parseJsonMap(entity.optionsJson());
        boolean allowSessionGrant = TYPE_PERMISSION.equals(entity.type())
                && Boolean.TRUE.equals(optsMeta.get("allowSessionGrant"));
        if (OPTION_ALLOW_SESSION.equals(option) && !allowSessionGrant) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST,
                    "该操作禁止本会话同类放行");
        }

        String targetStatus = resolveTargetStatus(entity.type(), option);
        String userWords = StringUtils.hasText(req.userWords()) ? req.userWords().trim() : null;
        String answerJsonStr = req.answerJson() != null ? toJson(req.answerJson()) : null;
        String cmdId = StringUtils.hasText(req.commandId()) ? req.commandId().trim() : null;

        // 7-8. 事务内原子执行 CAS 更新与授权单写入（防 CAS 冲突时残留脏 grant 记录）
        final boolean shouldInsertGrant = TYPE_PERMISSION.equals(entity.type())
                && OPTION_ALLOW_SESSION.equals(option)
                && StringUtils.hasText(entity.scopeKey());
        final String grantId = shouldInsertGrant
                ? "gr_" + UUID.randomUUID().toString().replace("-", "").substring(0, 16) : null;
        final String scopeDesc = shouldInsertGrant ? stringVal(optsMeta.get("scopeDesc")) : null;
        final LocalDateTime grantExpires = shouldInsertGrant ? now.plusHours(properties.getGrantTtlHours()) : null;

        txTemplate.executeWithoutResult(txStatus -> {
            int updated = jdbc.update("""
                    UPDATE agentx_decision
                    SET status = ?, decision_option = ?, user_words = ?, answer_json = ?,
                        grant_id = ?, answered_by = ?, answered_by_name = ?, client_ip = ?,
                        command_id = ?, answered_at = ?, revision = revision + 1
                    WHERE decision_id = ? AND status = ? AND revision = ?
                    """,
                    targetStatus, option, userWords, answerJsonStr,
                    grantId, currentUserId, currentUserName, clientIp,
                    cmdId, Timestamp.valueOf(now),
                    decisionId, STATUS_PENDING, expectedRev);

            if (updated == 0) {
                throw new ResponseStatusException(HttpStatus.CONFLICT, "并发冲突：审批单已被其他操作处理");
            }

            if (shouldInsertGrant) {
                jdbc.update("""
                        INSERT INTO agentx_decision_grant (
                          grant_id, user_id, conversation_id, source_decision_id, tool_name,
                          scope_key, scope_desc, status, max_uses, used_count, expires_at, created_at
                        ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, 0, ?, ?)
                        """,
                        grantId, currentUserId, entity.conversationId(), decisionId, entity.toolName(),
                        entity.scopeKey(), scopeDesc, GRANT_ACTIVE, properties.getGrantMaxUses(),
                        Timestamp.valueOf(grantExpires), Timestamp.valueOf(now));
            }
        });

        // 事务已提交后再唤醒等待线程，确保被唤醒线程可见最新终态
        DecisionAwaitRegistry.AwaitResult awaitResult = buildAwaitResult(targetStatus, option, userWords, grantId, answerJsonStr);
        boolean inlineResumed = awaitRegistry.tryComplete(decisionId, awaitResult);
        String mode = inlineResumed ? MODE_INLINE_RESUMED : MODE_NEED_RESUME;
        final boolean fastTrackExecuted = fastTrack && OPTION_ALLOW_ONCE.equals(option)
                && fastSubmitService != null;
        if (fastTrackExecuted) {
            mode = MODE_FAST_TRACK_EXECUTED;
        }
        // resolution_mode 覆写守卫生效于快轨单：FAST_TRACK_DIRECT 标记不能被本次覆写抹成
        // NEED_RESUME（快轨单无等待线程，tryComplete 恒 false），否则执行链路/重放识别即丢失。
        jdbc.update("UPDATE agentx_decision SET resolution_mode = ? WHERE decision_id = ? "
                        + "AND (resolution_mode IS NULL OR resolution_mode <> ?)",
                mode, decisionId, RESOLUTION_MODE_FAST_TRACK_DIRECT);
        DecisionEntity refreshed = findById(decisionId);

        log.info("[hitl] 用户决策完成: decisionId={}, type={}, option={}, status={}, mode={}, actor={}({}), grantId={}",
                decisionId, entity.type(), option, targetStatus, mode, currentUserName, currentUserId, grantId);

        if (fastTrackExecuted) {
            // 快轨闭环：签字已落库（APPROVED）→ 同步执行主平台写（外部 HTTP 不进事务）
            ExecutionResult executionResult;
            HitlCardPayload verifyDecision = null;
            try {
                ReviewFastSubmitService.FastExecuteOutcome outcome = fastSubmitService.executeApprovedDecision(
                        decisionId, currentUserId, currentUserName, entity.conversationId());
                executionResult = outcome.executionResult();
                verifyDecision = outcome.verifyDecision();
            } catch (Exception e) {
                // 最外层兜底：执行器内部已自处理已知失败（漂移/超时未知/主平台业务失败），
                // 此处只兜未预期异常，防止 decide 整体 500 导致 executionResult 丢失；
                // 决策单保持已签字态（APPROVED）不动，用户无法重试也不落脏写。
                String summary = summarizeException(e);
                executionResult = ExecutionResult.fail(ERROR_EXECUTION,
                        "快轨执行异常：" + summary);
                log.error("[hitl] 快轨执行未预期异常（决策单保留已签字态）: decisionId={}, err={}",
                        decisionId, summary, e);
                auditFastTrackExecutionError(entity.conversationId(), currentUserId, entity, decisionId, summary);
            }
            DecisionEntity afterExecute = findById(decisionId);
            return buildDecideResponse(afterExecute != null ? afterExecute : refreshed, mode,
                    executionResult, verifyDecision);
        }
        return buildDecideResponse(refreshed, mode);
    }

    private static void validateOptionForType(String type, String option) {
        String t = StringUtils.hasText(type) ? type.trim().toUpperCase() : TYPE_PERMISSION;
        boolean valid = switch (t) {
            case TYPE_QUESTION -> OPTION_SUBMIT_ANSWERS.equals(option)
                    || OPTION_SKIP_QUESTION.equals(option)
                    || OPTION_ABORTED.equals(option);
            case TYPE_VERIFY_OUTCOME -> OPTION_CONFIRMED_SUCCEEDED.equals(option)
                    || OPTION_CONFIRMED_NOT_APPLIED.equals(option)
                    || OPTION_ABORTED.equals(option);
            case TYPE_PLAN_CONFIRM -> OPTION_APPROVE_PLAN.equals(option) || OPTION_REVISE_PLAN.equals(option);
            case TYPE_FILL_LOCATOR -> OPTION_CONFIRM_LOCATOR.equals(option) || OPTION_CANCEL_LOCATOR.equals(option);
            case TYPE_FILL_NODE -> OPTION_SELECT_NODE.equals(option)
                    || OPTION_CHANGE_LOCATOR.equals(option)
                    || OPTION_SUBMIT_REVIEW_INTENT.equals(option)
                    || OPTION_STOP_FILL.equals(option);
            case TYPE_FILL_FORM -> OPTION_SUBMIT_FILL_FORM.equals(option) || OPTION_CANCEL_FILL_FORM.equals(option);
            case TYPE_REVIEW_WORKBENCH -> OPTION_SUBMIT_REVIEW_DECISION.equals(option)
                    || OPTION_CANCEL_REVIEW.equals(option);
            default -> OPTION_ALLOW_ONCE.equals(option) || OPTION_ALLOW_SESSION.equals(option)
                    || OPTION_REJECTED.equals(option) || OPTION_REJECT_ALL.equals(option);
        };
        if (!valid) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST,
                    "决策单类型 " + t + " 不支持选项: " + option);
        }
    }

    private static String resolveTargetStatus(String type, String option) {
        return switch (option) {
            case OPTION_SUBMIT_ANSWERS,
                 OPTION_CONFIRM_LOCATOR,
                 OPTION_SELECT_NODE,
                 OPTION_CHANGE_LOCATOR,
                 OPTION_SUBMIT_REVIEW_INTENT,
                 OPTION_SUBMIT_FILL_FORM,
                 OPTION_SUBMIT_REVIEW_DECISION -> STATUS_ANSWERED;
            case OPTION_SKIP_QUESTION -> STATUS_SKIPPED;
            case OPTION_CONFIRMED_SUCCEEDED -> STATUS_CONFIRMED_SUCCEEDED;
            case OPTION_CONFIRMED_NOT_APPLIED -> STATUS_CONFIRMED_NOT_APPLIED;
            case OPTION_ABORTED,
                 OPTION_CANCEL_LOCATOR,
                 OPTION_STOP_FILL,
                 OPTION_CANCEL_FILL_FORM,
                 OPTION_CANCEL_REVIEW -> STATUS_ABORTED;
            case OPTION_REVISE_PLAN -> STATUS_REVISED;
            case OPTION_REJECTED, OPTION_REJECT_ALL -> STATUS_REJECTED;
            default -> STATUS_APPROVED;
        };
    }

    private static DecisionAwaitRegistry.AwaitResult buildAwaitResult(
            String targetStatus, String option, String userWords, String grantId, String answerJsonStr) {
        return switch (targetStatus) {
            case STATUS_ANSWERED -> DecisionAwaitRegistry.AwaitResult.answered(option, answerJsonStr);
            case STATUS_SKIPPED -> DecisionAwaitRegistry.AwaitResult.skipped();
            case STATUS_CONFIRMED_SUCCEEDED -> DecisionAwaitRegistry.AwaitResult.confirmedSucceeded();
            case STATUS_CONFIRMED_NOT_APPLIED -> DecisionAwaitRegistry.AwaitResult.confirmedNotApplied();
            case STATUS_ABORTED -> DecisionAwaitRegistry.AwaitResult.aborted();
            case STATUS_REVISED -> DecisionAwaitRegistry.AwaitResult.revised(userWords);
            case STATUS_REJECTED -> DecisionAwaitRegistry.AwaitResult.rejected(option, userWords);
            default -> DecisionAwaitRegistry.AwaitResult.approved(option, grantId);
        };
    }

    /** 填报表单提交前校验结果（支持 commandId 幂等短回路） */
    public record FillFormPrecheck(boolean idempotentHit, DecideResponse idempotentResponse, DecisionEntity entity) {
    }

    /**
     * 表单直写入库前校验（归属、类型、幂等键、过期、状态与乐观锁），不修改状态。
     */
    public FillFormPrecheck precheckFillFormSubmit(String decisionId, long currentUserId,
                                                   String commandId, Integer revision) {
        DecisionEntity entity = findById(decisionId);
        if (entity == null) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "填报表单决策单不存在: " + decisionId);
        }
        if (entity.ownerUserId() != currentUserId) {
            log.warn("[hitl] 越权提交填报表单拦截: decisionId={}, owner={}, actor={}",
                    decisionId, entity.ownerUserId(), currentUserId);
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, "无权操作他人的填报表单");
        }
        if (!TYPE_FILL_FORM.equals(entity.type())) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "决策单类型不是 FILL_FORM: " + entity.type());
        }
        if (StringUtils.hasText(commandId) && commandId.equals(entity.commandId())) {
            String prevMode = StringUtils.hasText(entity.resolutionMode())
                    ? entity.resolutionMode() : MODE_NEED_RESUME;
            return new FillFormPrecheck(true, buildDecideResponse(entity, prevMode), entity);
        }
        LocalDateTime now = LocalDateTime.now();
        if (entity.expiresAt() != null && now.isAfter(entity.expiresAt())) {
            if (STATUS_PENDING.equals(entity.status())) {
                jdbc.update("UPDATE agentx_decision SET status = ?, revision = revision + 1 "
                                + "WHERE decision_id = ? AND status = ?",
                        STATUS_EXPIRED, decisionId, STATUS_PENDING);
            }
            throw new ResponseStatusException(HttpStatus.GONE, "EXPIRED: 该填报表单已过期，请重新打开");
        }
        if (!STATUS_PENDING.equals(entity.status())) {
            throw new ResponseStatusException(HttpStatus.CONFLICT,
                    "该填报表单当前状态不可提交（" + entity.status() + "），请刷新页面");
        }
        int expectedRev = revision != null ? revision : entity.revision();
        if (expectedRev != entity.revision()) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "表单版本已变更，请刷新后重试");
        }
        return new FillFormPrecheck(false, null, entity);
    }

    /**
     * 主后端暂存成功后，将 FILL_FORM 决策单原子置为 ANSWERED 并唤醒等待线程。
     */
    public DecideResponse completeFillForm(String decisionId, long currentUserId, String currentUserName,
                                           String clientIp, String commandId, Integer revision,
                                           Map<String, Object> submitResult) {
        return decide(decisionId, currentUserId, currentUserName, clientIp,
                new DecideRequest(OPTION_SUBMIT_FILL_FORM, revision, commandId, null, submitResult));
    }

    /**
     * 校验并消费决策单（二轮工具执行前调用，保证一次性与防篡改）。
     */
    public ConsumeOutcome verifyAndConsume(String decisionId, long userId, String toolName, String payloadHash) {
        if (!StringUtils.hasText(decisionId)) {
            return new ConsumeOutcome(false, ConsumeStatus.NOT_FOUND, null, "缺少决策单 ID");
        }
        DecisionEntity entity = findById(decisionId.trim());
        if (entity == null) {
            return new ConsumeOutcome(false, ConsumeStatus.NOT_FOUND, null, "决策单不存在或已失效");
        }
        if (entity.ownerUserId() != userId) {
            return new ConsumeOutcome(false, ConsumeStatus.USER_MISMATCH, entity, "决策单归属用户不匹配");
        }
        if (!Objects.equals(entity.toolName(), toolName)) {
            return new ConsumeOutcome(false, ConsumeStatus.ACTION_MISMATCH, entity, "决策单动作类型不匹配");
        }
        if (STATUS_CONSUMED.equals(entity.status())) {
            return new ConsumeOutcome(false, ConsumeStatus.ALREADY_CONSUMED, entity, "该决策单已执行完成，不能重复执行");
        }
        if (STATUS_EXPIRED.equals(entity.status())
                || (entity.expiresAt() != null && LocalDateTime.now().isAfter(entity.expiresAt()))) {
            return new ConsumeOutcome(false, ConsumeStatus.EXPIRED, entity, "该决策单已过期失效");
        }
        if (!STATUS_APPROVED.equals(entity.status()) && !STATUS_AUTO_APPROVED_BY_GRANT.equals(entity.status())) {
            return new ConsumeOutcome(false, ConsumeStatus.NOT_APPROVED, entity,
                    "决策单当前状态为 " + entity.status() + "，尚未获得批准");
        }
        if (!Objects.equals(entity.payloadHash(), payloadHash)) {
            return new ConsumeOutcome(false, ConsumeStatus.PAYLOAD_MISMATCH, entity,
                    "业务数据或操作参数已发生变化（指纹不匹配），已拦截执行");
        }

        LocalDateTime now = LocalDateTime.now();
        int updated = jdbc.update("""
                UPDATE agentx_decision
                SET status = ?, consumed_at = ?, revision = revision + 1
                WHERE decision_id = ? AND status IN (?, ?) AND revision = ?
                """,
                STATUS_CONSUMED, Timestamp.valueOf(now),
                entity.decisionId(), STATUS_APPROVED, STATUS_AUTO_APPROVED_BY_GRANT, entity.revision());

        if (updated == 0) {
            return new ConsumeOutcome(false, ConsumeStatus.ALREADY_CONSUMED, entity, "并发冲突或已被消费");
        }

        DecisionEntity consumed = findById(entity.decisionId());
        HitlCardPayload card = toCardPayload(consumed, null);
        ToolExecutionContext.emit(AgentStreamEvent.hitlResolved(consumed.decisionId(), consumed.type(), card));
        log.info("[hitl] 决策单已核验消费: decisionId={}, tool={}, userId={}",
                consumed.decisionId(), toolName, userId);
        return new ConsumeOutcome(true, ConsumeStatus.OK, consumed, "OK");
    }

    /**
     * 用户发新消息 TakeOver：将该会话下尚未处理的 PENDING 决策单置为 SUPERSEDED。
     */
    public List<HitlCardPayload> markSuperseded(String conversationId, long userId) {
        return markSupersededInternal(conversationId, userId, false);
    }

    /**
     * TakeOver 时保留活跃中的 FILL_FORM（支持表单打开期间对话补充 prefill_fill_form）
     * 与 REVIEW_WORKBENCH（支持审核工作台打开期间对话协同 prefill_review_workbench），仅取代其他旧单。
     */
    public List<HitlCardPayload> markSupersededExceptFillForm(String conversationId, long userId) {
        return markSupersededInternal(conversationId, userId, true);
    }

    private List<HitlCardPayload> markSupersededInternal(String conversationId, long userId, boolean keepInteractiveCards) {
        if (!StringUtils.hasText(conversationId)) {
            return List.of();
        }
        String whereExtra = keepInteractiveCards ? " AND type NOT IN ('FILL_FORM', 'REVIEW_WORKBENCH')" : "";
        List<DecisionEntity> pending = jdbc.query(
                "SELECT * FROM agentx_decision WHERE conversation_id = ? AND owner_user_id = ? AND status = ?" + whereExtra,
                DECISION_ROW_MAPPER, conversationId, userId, STATUS_PENDING);
        if (pending.isEmpty()) {
            return List.of();
        }
        int rows = jdbc.update(
                "UPDATE agentx_decision SET status = ?, revision = revision + 1 "
                        + "WHERE conversation_id = ? AND owner_user_id = ? AND status = ?" + whereExtra,
                STATUS_SUPERSEDED, conversationId, userId, STATUS_PENDING);
        log.info("[hitl] 新消息顶掉旧审批单: convId={}, userId={}, keepInteractiveCards={}, count={}",
                conversationId, userId, keepInteractiveCards, rows);
        return pending.stream().map(e -> {
            awaitRegistry.tryComplete(e.decisionId(), DecisionAwaitRegistry.AwaitResult.superseded());
            DecisionEntity updated = copyWithStatus(e, STATUS_SUPERSEDED);
            return toCardPayload(updated, null);
        }).toList();
    }

    /**
     * 开新填报向导卡前清理同会话残留的旧 FILL_* 待决单，确保单焦点槽位干净。
     *
     * <p>本轮处于「表单挂起期对话协同」watch 保护中的决策单除外（见
     * {@link #beginTurnPrefillWatch}）：用户在表单卡挂起期间发协同消息时，AI 回复内再次调用
     * 填报工具（open_fill_locator / open_fill_form）不得把用户正在填写的表单卡顶掉，
     * 与 {@link #markSupersededExceptFillForm} 的 FILL_FORM 保活语义保持一致。</p>
     */
    public List<HitlCardPayload> supersedePendingFillWizard(String conversationId, long userId) {
        if (!StringUtils.hasText(conversationId)) {
            return List.of();
        }
        List<DecisionEntity> pending = jdbc.query(
                "SELECT * FROM agentx_decision WHERE conversation_id = ? AND owner_user_id = ? AND status = ? "
                        + "AND type IN ('FILL_LOCATOR', 'FILL_NODE', 'FILL_FORM')",
                DECISION_ROW_MAPPER, conversationId, userId, STATUS_PENDING);
        if (pending.isEmpty()) {
            return List.of();
        }
        // 协同轮次 watch 保护中的表单卡保留 PENDING（不清理、不推送 HITL_WITHDRAWN）
        List<DecisionEntity> supersedable = pending.stream()
                .filter(e -> !isTurnPrefillWatched(e.decisionId()))
                .toList();
        int kept = pending.size() - supersedable.size();
        if (kept > 0) {
            log.info("[hitl] 填报向导清理保留本轮协同 watch 保护的决策单: convId={}, userId={}, kept={}",
                    conversationId, userId, kept);
        }
        if (supersedable.isEmpty()) {
            return List.of();
        }
        for (DecisionEntity e : supersedable) {
            jdbc.update(
                    "UPDATE agentx_decision SET status = ?, revision = revision + 1 "
                            + "WHERE decision_id = ? AND status = ?",
                    STATUS_SUPERSEDED, e.decisionId(), STATUS_PENDING);
        }
        return supersedable.stream().map(e -> {
            awaitRegistry.tryComplete(e.decisionId(), DecisionAwaitRegistry.AwaitResult.superseded());
            HitlCardPayload card = toCardPayload(copyWithStatus(e, STATUS_SUPERSEDED), null);
            ToolExecutionContext.emit(AgentStreamEvent.hitlWithdrawn(card.decisionId(), card.type(), card));
            return card;
        }).toList();
    }

    /** 开新审核工作台卡前清理同会话残留的旧 REVIEW_WORKBENCH 待决单，确保单焦点槽位干净 */
    public List<HitlCardPayload> supersedePendingReviewWorkbench(String conversationId, long userId) {
        if (!StringUtils.hasText(conversationId)) {
            return List.of();
        }
        List<DecisionEntity> pending = jdbc.query(
                "SELECT * FROM agentx_decision WHERE conversation_id = ? AND owner_user_id = ? AND status = ? "
                        + "AND type IN ('REVIEW_WORKBENCH')",
                DECISION_ROW_MAPPER, conversationId, userId, STATUS_PENDING);
        if (pending.isEmpty()) {
            return List.of();
        }
        jdbc.update(
                "UPDATE agentx_decision SET status = ?, revision = revision + 1 "
                        + "WHERE conversation_id = ? AND owner_user_id = ? AND status = ? "
                        + "AND type IN ('REVIEW_WORKBENCH')",
                STATUS_SUPERSEDED, conversationId, userId, STATUS_PENDING);
        return pending.stream().map(e -> {
            awaitRegistry.tryComplete(e.decisionId(), DecisionAwaitRegistry.AwaitResult.superseded());
            HitlCardPayload card = toCardPayload(copyWithStatus(e, STATUS_SUPERSEDED), null);
            ToolExecutionContext.emit(AgentStreamEvent.hitlWithdrawn(card.decisionId(), card.type(), card));
            return card;
        }).toList();
    }

    /** 将指定仍为 PENDING 的决策单置为 SUPERSEDED（用于表单开着但用户明确换话题的场景） */
    public HitlCardPayload markDecisionSuperseded(String decisionId, long userId) {
        if (!StringUtils.hasText(decisionId)) {
            return null;
        }
        DecisionEntity e = findById(decisionId.trim());
        if (e == null || e.ownerUserId() != userId || !STATUS_PENDING.equals(e.status())) {
            return null;
        }
        int updated = jdbc.update(
                "UPDATE agentx_decision SET status = ?, revision = revision + 1 "
                        + "WHERE decision_id = ? AND owner_user_id = ? AND status = ?",
                STATUS_SUPERSEDED, e.decisionId(), userId, STATUS_PENDING);
        if (updated == 0) {
            return null;
        }
        awaitRegistry.tryComplete(e.decisionId(), DecisionAwaitRegistry.AwaitResult.superseded());
        return toCardPayload(copyWithStatus(e, STATUS_SUPERSEDED), null);
    }

    /** 查询指定会话当前未过期且待处理的 FILL_FORM 决策单 */
    public DecisionEntity findActivePendingFillForm(String conversationId, long userId) {
        return findActivePendingByType(conversationId, userId, TYPE_FILL_FORM);
    }

    /** 查询指定会话当前未过期且待处理的 REVIEW_WORKBENCH 决策单（审核工作台挂起态协同用） */
    public DecisionEntity findActivePendingReviewWorkbench(String conversationId, long userId) {
        return findActivePendingByType(conversationId, userId, TYPE_REVIEW_WORKBENCH);
    }

    private DecisionEntity findActivePendingByType(String conversationId, long userId, String type) {
        if (!StringUtils.hasText(conversationId)) {
            return null;
        }
        expireOverdueForUser(userId);
        List<DecisionEntity> list = jdbc.query(
                "SELECT * FROM agentx_decision WHERE conversation_id = ? AND owner_user_id = ? "
                        + "AND type = ? AND status = 'PENDING' AND expires_at > CURRENT_TIMESTAMP "
                        + "ORDER BY created_at DESC LIMIT 1",
                DECISION_ROW_MAPPER, conversationId.trim(), userId, type);
        return list.isEmpty() ? null : list.get(0);
    }

    /** 构建「表单打开期间对话协同」系统提示词上下文（供 Router / single / declarant-fill 共用） */
    public String buildActiveFillFormPrompt(String conversationId, Long userId) {
        if (!StringUtils.hasText(conversationId) || userId == null) {
            return "";
        }
        DecisionEntity active = findActivePendingFillForm(conversationId, userId);
        if (active == null) {
            return "";
        }
        Map<String, Object> payload = parseJsonMap(active.payloadJson());
        String projectName = stringVal(payload.get("projectName"));
        String subStageName = stringVal(payload.get("subStageName"));
        String nodeName = stringVal(payload.get("nodeName"));
        StringBuilder sb = new StringBuilder();
        sb.append("<当前正打开的资料填报表单>\n");
        sb.append("- decisionId: ").append(active.decisionId()).append('\n');
        sb.append("- 目标: ").append(projectName != null ? projectName : "")
                .append(" / ").append(subStageName != null ? subStageName : "")
                .append(" / ").append(nodeName != null ? nodeName : "").append('\n');
        Object rawEntries = payload.get("entries");
        if (rawEntries instanceof List<?> list && !list.isEmpty()) {
            sb.append("- 类别清单（序号从 1 起）：\n");
            int idx = 1;
            for (Object item : list) {
                if (item instanceof Map<?, ?> m) {
                    String cat = stringVal(m.get("category"));
                    Object stObj = m.get("notApplicable");
                    int st = stObj instanceof Number n ? n.intValue() : -1;
                    String stLabel = switch (st) {
                        case 0 -> "已取得";
                        case 1 -> "空缺";
                        case 2 -> "不涉及";
                        case 3 -> "其他";
                        default -> "待上传";
                    };
                    boolean locked = Boolean.TRUE.equals(m.get("locked"));
                    sb.append("  ").append(idx++).append(". ").append(cat)
                            .append(" [状态:").append(stLabel).append(locked ? ", 已锁定" : "").append("]\n");
                }
            }
        }
        sb.append("【协同规则】\n");
        sb.append("1. 若用户正在口述补充/修改上述表单的字段或状态（如「4~6都不涉及」「第2项改成空缺，原因是…」或上传业务文件指定某项），")
                .append("必须调用 `prefill_fill_form(decisionId=\"").append(active.decisionId())
                .append("\", patches=[...])` 将 AI 预填推回表单卡片（严禁调 `open_fill_form` 重开表单，也严禁替用户提交入库）。\n");
        sb.append("2. 若用户明确说「不填了/取消」或询问与本表单无关的问题，请正常响应或委派其他专员，系统将自动收起旧表单。\n");
        sb.append("</当前正打开的资料填报表单>");
        return sb.toString();
    }

    /**
     * 构建「审核工作台打开期间对话协同」系统提示词上下文（供 Router / reviewer 子专员共用）：
     * 审核员可在卡片打开期间向 AI 追问附件细节、润色驳回意见或调整逐条判定，
     * AI 通过 prefill_review_workbench 推回卡片高亮，不作废当前待审卡片。
     */
    public String buildActiveReviewWorkbenchPrompt(String conversationId, Long userId) {
        if (!StringUtils.hasText(conversationId) || userId == null) {
            return "";
        }
        DecisionEntity active = findActivePendingReviewWorkbench(conversationId, userId);
        if (active == null) {
            return "";
        }
        Map<String, Object> payload = parseJsonMap(active.payloadJson());
        String taskTitle = stringVal(payload.get("taskTitle"));
        String docNumber = stringVal(payload.get("docNumber"));
        String flowType = stringVal(payload.get("flowType"));
        StringBuilder sb = new StringBuilder();
        sb.append("<当前正打开的审核工作台>\n");
        sb.append("- decisionId: ").append(active.decisionId()).append('\n');
        sb.append("- 任务: ").append(taskTitle != null ? taskTitle : "");
        if (docNumber != null && !docNumber.isBlank()) {
            sb.append("（批次 ").append(docNumber).append("）");
        }
        sb.append("｜流程: ").append(flowType != null ? flowType : "").append('\n');
        Object rawRows = payload.get("rows");
        if (rawRows instanceof List<?> list && !list.isEmpty()) {
            sb.append("- 待审条目（rowNo 从 1 起）：\n");
            for (Object item : list) {
                if (item instanceof Map<?, ?> m) {
                    sb.append("  ").append(stringVal(m.get("rowNo"))).append(". ")
                            .append(stringVal(m.get("category")))
                            .append("｜文件: ").append(stringVal(m.get("fileName")))
                            .append("｜状态: ").append(stringVal(m.get("statusLabel"))).append('\n');
                }
            }
        }
        sb.append("【协同规则】\n");
        sb.append("1. 用户正在审阅该工作台卡片期间追问附件内容、要求润色总体/驳回意见或调整某条判定时，")
                .append("回答后必须调用 `prefill_review_workbench(decisionId=\"").append(active.decisionId())
                .append("\", patches=[...])` 将结果推回卡片（严禁调 `open_review_workbench` 重开，也严禁替用户提交审核）。\n");
        sb.append("2. 若用户明确说「不审了/取消」或询问无关话题，请正常响应或委派其他专员，系统将自动收起旧工作台。\n");
        sb.append("</当前正打开的审核工作台>");
        return sb.toString();
    }

    /** 释放仍在 await 中的旧线程（不改 DB 状态，保持 PENDING 供本轮 prefill 或后续处理） */
    public void releaseWaiterForTakeOver(String decisionId) {
        if (StringUtils.hasText(decisionId)) {
            awaitRegistry.tryComplete(decisionId.trim(), DecisionAwaitRegistry.AwaitResult.parked());
        }
    }

    public void beginTurnPrefillWatch(String decisionId) {
        if (StringUtils.hasText(decisionId)) {
            turnPrefillWatch.put(decisionId.trim(), new AtomicBoolean(false));
        }
    }

    /** 决策单是否处于本轮「表单挂起期对话协同」watch 保护中（未被 finishTurnPrefillWatch 摘除） */
    public boolean isTurnPrefillWatched(String decisionId) {
        return StringUtils.hasText(decisionId) && turnPrefillWatch.containsKey(decisionId.trim());
    }

    public void markTurnPrefillHit(String decisionId) {
        if (StringUtils.hasText(decisionId)) {
            AtomicBoolean flag = turnPrefillWatch.get(decisionId.trim());
            if (flag != null) {
                flag.set(true);
            }
        }
    }

    public boolean finishTurnPrefillWatch(String decisionId) {
        if (!StringUtils.hasText(decisionId)) {
            return false;
        }
        AtomicBoolean flag = turnPrefillWatch.remove(decisionId.trim());
        return flag != null && flag.get();
    }

    private static DecisionEntity copyWithStatus(DecisionEntity e, String status) {
        return new DecisionEntity(
                e.decisionId(), e.conversationId(), e.sessionId(), e.toolCallId(), e.agentCode(),
                e.ownerUserId(), e.type(), status, e.revision() + 1, e.toolName(),
                e.scopeKey(), e.actionSummary(), e.payloadJson(), e.payloadHash(), e.optionsJson(),
                e.decisionOption(), e.answerJson(), e.userWords(), e.grantId(), e.answeredBy(),
                e.answeredByName(), e.clientIp(), e.commandId(), e.expiresAt(), e.createdAt(),
                e.answeredAt(), e.consumedAt(), e.resolutionMode());
    }

    /** 查询待办列表（支持按会话过滤或全局汇总，附带会话标题） */
    public List<HitlCardPayload> listPending(long userId, String conversationId) {
        // 先按需将已超时的 PENDING 置为 EXPIRED
        expireOverdueForUser(userId);
        String sql;
        Object[] args;
        if (StringUtils.hasText(conversationId)) {
            sql = """
                    SELECT d.*, (
                      SELECT c.question FROM agentx_conversation c
                      WHERE c.conversation_id = d.conversation_id
                      ORDER BY c.created_at ASC LIMIT 1
                    ) AS conv_title
                    FROM agentx_decision d
                    WHERE d.owner_user_id = ? AND d.conversation_id = ?
                      AND d.status = 'PENDING' AND d.expires_at > CURRENT_TIMESTAMP
                    ORDER BY CASE d.type
                      WHEN 'VERIFY_OUTCOME' THEN 1
                      WHEN 'PERMISSION' THEN 2
                      WHEN 'PLAN_CONFIRM' THEN 3
                      WHEN 'QUESTION' THEN 4
                      ELSE 5 END ASC, d.created_at DESC
                    """;
            args = new Object[]{userId, conversationId.trim()};
        } else {
            sql = """
                    SELECT d.*, (
                      SELECT c.question FROM agentx_conversation c
                      WHERE c.conversation_id = d.conversation_id
                      ORDER BY c.created_at ASC LIMIT 1
                    ) AS conv_title
                    FROM agentx_decision d
                    WHERE d.owner_user_id = ?
                      AND d.status = 'PENDING' AND d.expires_at > CURRENT_TIMESTAMP
                    ORDER BY CASE d.type
                      WHEN 'VERIFY_OUTCOME' THEN 1
                      WHEN 'PERMISSION' THEN 2
                      WHEN 'PLAN_CONFIRM' THEN 3
                      WHEN 'QUESTION' THEN 4
                      ELSE 5 END ASC, d.created_at DESC
                    """;
            args = new Object[]{userId};
        }
        return jdbc.query(sql, (rs, i) -> {
            DecisionEntity e = DECISION_ROW_MAPPER.mapRow(rs, i);
            String title = rs.getString("conv_title");
            if (title != null && title.length() > 30) {
                title = title.substring(0, 30) + "…";
            }
            return toCardPayload(e, title);
        }, args);
    }

    /** 查询指定会话的所有决策单（包含待决与历史留痕，用于刷新还原与审计回显） */
    public List<HitlCardPayload> listByConversation(long userId, String conversationId) {
        if (!StringUtils.hasText(conversationId)) {
            return List.of();
        }
        expireOverdueForUser(userId);
        List<DecisionEntity> list = jdbc.query(
                "SELECT * FROM agentx_decision WHERE owner_user_id = ? AND conversation_id = ? ORDER BY created_at ASC",
                DECISION_ROW_MAPPER, userId, conversationId.trim());
        return list.stream().map(e -> toCardPayload(e, null)).toList();
    }

    /** 一键撤销会话级同类放行 */
    public boolean revokeGrant(String grantId, long userId) {
        if (!StringUtils.hasText(grantId)) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "grantId 不能为空");
        }
        List<DecisionGrantEntity> grants = jdbc.query(
                "SELECT * FROM agentx_decision_grant WHERE grant_id = ?",
                GRANT_ROW_MAPPER, grantId.trim());
        if (grants.isEmpty()) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "授权记录不存在");
        }
        DecisionGrantEntity grant = grants.get(0);
        if (grant.userId() != userId) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, "无权撤销他人的授权");
        }
        int updated = jdbc.update(
                "UPDATE agentx_decision_grant SET status = ?, revoked_at = CURRENT_TIMESTAMP "
                        + "WHERE grant_id = ? AND status = ?",
                GRANT_REVOKED, grant.grantId(), GRANT_ACTIVE);
        log.info("[hitl] 撤销会话级授权: grantId={}, userId={}, updated={}", grantId, userId, updated);
        return updated > 0;
    }

    public DecisionEntity findById(String decisionId) {
        if (!StringUtils.hasText(decisionId)) {
            return null;
        }
        List<DecisionEntity> list = jdbc.query(
                "SELECT * FROM agentx_decision WHERE decision_id = ?",
                DECISION_ROW_MAPPER, decisionId.trim());
        return list.isEmpty() ? null : list.get(0);
    }

    public HitlCardPayload toCardPayload(DecisionEntity e, String convTitle) {
        return toCardPayload(e, convTitle, null);
    }

    public HitlCardPayload toCardPayload(DecisionEntity e, String convTitle,
                                         ToolExecutionContext.HitlQueueInfo queueInfo) {
        if (e == null) {
            return null;
        }
        Map<String, Object> opts = parseJsonMap(e.optionsJson());
        Object rawPayload = parseJsonAny(e.payloadJson());
        List<KeyParamItem> keyParams = parseKeyParams(opts.get("keyParams"));
        String actionLabel = stringVal(opts.get("actionLabel"));
        String targetSummary = stringVal(opts.get("targetSummary"));
        String scopeDesc = stringVal(opts.get("scopeDesc"));
        boolean allowSessionGrant = Boolean.TRUE.equals(opts.get("allowSessionGrant"));

        long remainingSeconds = 0L;
        if (e.expiresAt() != null && STATUS_PENDING.equals(e.status())) {
            remainingSeconds = Math.max(0L, Duration.between(LocalDateTime.now(), e.expiresAt()).getSeconds());
        }

        Integer queueIndex = queueInfo != null ? queueInfo.index() : null;
        Integer queueTotal = queueInfo != null ? queueInfo.total() : null;
        List<QueuePreviewItem> queuePreview = null;
        if (queueInfo != null && queueInfo.upcoming() != null && !queueInfo.upcoming().isEmpty()) {
            queuePreview = queueInfo.upcoming().stream()
                    .map(item -> new QueuePreviewItem(
                            item.toolCallId(), item.toolName(), friendlyToolLabel(item.toolName())))
                    .toList();
        }

        return new HitlCardPayload(
                e.decisionId(),
                e.conversationId(),
                e.toolCallId(),
                e.agentCode(),
                e.type(),
                e.status(),
                e.revision(),
                e.toolName(),
                actionLabel,
                targetSummary,
                e.actionSummary(),
                keyParams,
                rawPayload,
                e.scopeKey(),
                scopeDesc,
                allowSessionGrant,
                e.decisionOption(),
                e.userWords(),
                e.grantId(),
                e.answeredByName(),
                formatTs(e.expiresAt()),
                formatTs(e.createdAt()),
                formatTs(e.answeredAt()),
                formatTs(e.consumedAt()),
                remainingSeconds,
                convTitle,
                queueIndex,
                queueTotal,
                queuePreview,
                StringUtils.hasText(e.answerJson()) ? parseJsonAny(e.answerJson()) : null
        );
    }

    private static String friendlyToolLabel(String toolName) {
        if (toolName == null) {
            return "高危操作";
        }
        return switch (toolName) {
            case "approveTask" -> "审核通过";
            case "rejectTask" -> "审核驳回";
            case "partialApproveLedger" -> "台账部分通过";
            case "submitLedgerForReview" -> "提交台账审核";
            case "resubmitLedger" -> "重新提交台账";
            case "open_review_workbench" -> "审核工作台";
            default -> toolName;
        };
    }

    /** 三期 HITL：查询监控中心 HITL 专项统计指标（单条聚合 SQL + 快慢路径占比） */
    public Map<String, Object> getHitlMetrics(int hours) {
        LocalDateTime since = LocalDateTime.now().minusHours(Math.max(1, hours));
        Timestamp ts = Timestamp.valueOf(since);
        Map<String, Object> row = jdbc.queryForMap("""
                SELECT
                  COUNT(*) AS total,
                  COALESCE(SUM(CASE WHEN type = 'PERMISSION' THEN 1 ELSE 0 END), 0) AS cnt_permission,
                  COALESCE(SUM(CASE WHEN type = 'QUESTION' THEN 1 ELSE 0 END), 0) AS cnt_question,
                  COALESCE(SUM(CASE WHEN type = 'VERIFY_OUTCOME' THEN 1 ELSE 0 END), 0) AS cnt_verify,
                  COALESCE(SUM(CASE WHEN type = 'PLAN_CONFIRM' THEN 1 ELSE 0 END), 0) AS cnt_plan,
                  COALESCE(SUM(CASE WHEN type = 'FILL_LOCATOR' THEN 1 ELSE 0 END), 0) AS cnt_fill_locator,
                  COALESCE(SUM(CASE WHEN type = 'FILL_NODE' THEN 1 ELSE 0 END), 0) AS cnt_fill_node,
                  COALESCE(SUM(CASE WHEN type = 'FILL_FORM' THEN 1 ELSE 0 END), 0) AS cnt_fill_form,
                  AVG(CASE WHEN answered_at IS NOT NULL THEN EXTRACT(EPOCH FROM (answered_at - created_at)) * 1000 ELSE NULL END) AS avg_resp_ms,
                  COALESCE(SUM(CASE WHEN status IN ('APPROVED','CONSUMED','AUTO_APPROVED_BY_GRANT','ANSWERED','CONFIRMED_SUCCEEDED','CONFIRMED_NOT_APPLIED') THEN 1 ELSE 0 END), 0) AS cnt_approved,
                  COALESCE(SUM(CASE WHEN status IN ('REJECTED','REVISED','ABORTED') THEN 1 ELSE 0 END), 0) AS cnt_rejected,
                  COALESCE(SUM(CASE WHEN status IN ('SKIPPED','TIMED_OUT_SOFT') THEN 1 ELSE 0 END), 0) AS cnt_skipped,
                  COALESCE(SUM(CASE WHEN resolution_mode = 'INLINE_RESUMED' THEN 1 ELSE 0 END), 0) AS cnt_inline,
                  COALESCE(SUM(CASE WHEN resolution_mode = 'NEED_RESUME' THEN 1 ELSE 0 END), 0) AS cnt_slow,
                  COALESCE(SUM(CASE WHEN status = 'AUTO_APPROVED_BY_GRANT' THEN 1 ELSE 0 END), 0) AS cnt_auto_grant
                FROM agentx_decision
                WHERE created_at >= ?
                """, ts);

        long totalCount = toLong(row.get("total"));
        long permCnt = toLong(row.get("cnt_permission"));
        long qCnt = toLong(row.get("cnt_question"));
        long verifyCnt = toLong(row.get("cnt_verify"));
        long planCnt = toLong(row.get("cnt_plan"));
        long approved = toLong(row.get("cnt_approved"));
        long rejected = toLong(row.get("cnt_rejected"));
        long skipped = toLong(row.get("cnt_skipped"));
        long inlineCnt = toLong(row.get("cnt_inline"));
        long slowCnt = toLong(row.get("cnt_slow"));
        long decidedModeTotal = inlineCnt + slowCnt;
        long autoGrantCnt = toLong(row.get("cnt_auto_grant"));
        Object avgObj = row.get("avg_resp_ms");
        long avgRespMs = avgObj instanceof Number n ? Math.round(n.doubleValue()) : 0L;

        Map<String, Long> byType = new LinkedHashMap<>();
        byType.put(TYPE_PERMISSION, permCnt);
        byType.put(TYPE_QUESTION, qCnt);
        byType.put(TYPE_VERIFY_OUTCOME, verifyCnt);
        byType.put(TYPE_PLAN_CONFIRM, planCnt);
        byType.put(TYPE_FILL_LOCATOR, toLong(row.get("cnt_fill_locator")));
        byType.put(TYPE_FILL_NODE, toLong(row.get("cnt_fill_node")));
        byType.put(TYPE_FILL_FORM, toLong(row.get("cnt_fill_form")));

        Map<String, Object> result = new LinkedHashMap<>();
        result.put("total", totalCount);
        result.put("byType", byType);
        result.put("avgResponseMs", avgRespMs);
        result.put("approveRate", pct(approved, totalCount));
        result.put("rejectRate", pct(rejected, totalCount));
        result.put("skipRate", pct(skipped, totalCount));
        result.put("verifyOutcomeRate", pct(verifyCnt, totalCount));
        result.put("inlineCount", inlineCnt);
        result.put("slowPathCount", slowCnt);
        result.put("inlineRate", pct(inlineCnt, decidedModeTotal));
        result.put("slowPathRate", pct(slowCnt, decidedModeTotal));
        result.put("autoApprovedCount", autoGrantCnt);
        return result;
    }

    private static long toLong(Object v) {
        return v instanceof Number n ? n.longValue() : 0L;
    }

    private static double pct(long num, long den) {
        return den > 0 ? Math.round(num * 1000.0 / den) / 10.0 : 0.0;
    }

    /** 定时扫描过期单据（每 5 分钟兜底清理） */
    @Scheduled(fixedRate = 300_000L)
    public void expireOverdueDecisions() {
        try {
            int count = jdbc.update(
                    "UPDATE agentx_decision SET status = ?, revision = revision + 1 "
                            + "WHERE status = ? AND expires_at <= CURRENT_TIMESTAMP",
                    STATUS_EXPIRED, STATUS_PENDING);
            if (count > 0) {
                log.info("[hitl] 定时过期清理完成: expiredCount={}", count);
            }
            jdbc.update(
                    "UPDATE agentx_decision_grant SET status = ? "
                            + "WHERE status = ? AND expires_at <= CURRENT_TIMESTAMP",
                    GRANT_EXPIRED, GRANT_ACTIVE);
        } catch (Exception e) {
            log.warn("[hitl] 定时过期清理异常: {}", e.getMessage());
        }
    }

    private void expireOverdueForUser(long userId) {
        jdbc.update(
                "UPDATE agentx_decision SET status = ?, revision = revision + 1 "
                        + "WHERE owner_user_id = ? AND status = ? AND expires_at <= CURRENT_TIMESTAMP",
                STATUS_EXPIRED, userId, STATUS_PENDING);
    }

    private DecisionGrantEntity tryConsumeGrant(long userId, String conversationId, String scopeKey) {
        List<DecisionGrantEntity> list = jdbc.query("""
                SELECT * FROM agentx_decision_grant
                WHERE user_id = ? AND conversation_id = ? AND scope_key = ?
                  AND status = 'ACTIVE' AND expires_at > CURRENT_TIMESTAMP AND used_count < max_uses
                ORDER BY created_at DESC LIMIT 1
                """, GRANT_ROW_MAPPER, userId, conversationId, scopeKey);
        if (list.isEmpty()) {
            return null;
        }
        DecisionGrantEntity grant = list.get(0);
        int updated = jdbc.update("""
                UPDATE agentx_decision_grant
                SET used_count = used_count + 1
                WHERE grant_id = ? AND status = 'ACTIVE' AND used_count < max_uses AND expires_at > CURRENT_TIMESTAMP
                """, grant.grantId());
        if (updated == 0) {
            return null;
        }
        return new DecisionGrantEntity(
                grant.grantId(), grant.userId(), grant.conversationId(), grant.sourceDecisionId(),
                grant.toolName(), grant.scopeKey(), grant.scopeDesc(), grant.status(),
                grant.maxUses(), grant.usedCount() + 1, grant.expiresAt(), grant.createdAt(), grant.revokedAt());
    }

    /** 根据已决决策单生成兜底续跑提示词（供 decide 响应与 AgentController 无断点兜底续跑共用） */
    public String buildResumePrompt(DecisionEntity entity) {
        if (entity == null) {
            return null;
        }
        if (TYPE_QUESTION.equals(entity.type())) {
            if (STATUS_ANSWERED.equals(entity.status())) {
                return "用户已完成需求细节补充（decisionId=" + entity.decisionId()
                        + "），答案 JSON：" + entity.answerJson() + "。请基于这些明确需求继续完成任务。";
            }
            if (STATUS_SKIPPED.equals(entity.status()) || STATUS_TIMED_OUT_SOFT.equals(entity.status())) {
                return "用户选择跳过需求补充（decisionId=" + entity.decisionId()
                        + "），请说明您的默认假设口径并继续完成任务。";
            }
            if (STATUS_ABORTED.equals(entity.status())) {
                return "用户已取消本次选择确认并终止任务（decisionId=" + entity.decisionId()
                        + "），请不要继续执行该流程，简短友好收口即可。";
            }
            return null;
        }
        if (TYPE_VERIFY_OUTCOME.equals(entity.type())) {
            return switch (entity.status()) {
                case STATUS_CONFIRMED_SUCCEEDED -> "用户已人工核对主平台确认操作已生效（decisionId="
                        + entity.decisionId() + "），无需重复执行，请继续后续流程。";
                case STATUS_CONFIRMED_NOT_APPLIED -> "用户已人工核对主平台确认未生效（decisionId="
                        + entity.decisionId() + "），请安全重发一次写操作（tool=" + entity.toolName() + "）。";
                case STATUS_ABORTED -> "用户已放弃本次核对操作（decisionId=" + entity.decisionId() + "），请终止该写操作。";
                default -> null;
            };
        }
        if (TYPE_PLAN_CONFIRM.equals(entity.type())) {
            if (STATUS_REVISED.equals(entity.status())) {
                String words = StringUtils.hasText(entity.userWords()) ? entity.userWords() : "请调整计划";
                return "用户打回了执行计划（decisionId=" + entity.decisionId()
                        + "），修改意见：「" + words + "」。请按用户意见调整计划并重新确认。";
            }
            if (STATUS_APPROVED.equals(entity.status())) {
                return "用户已批准执行计划（decisionId=" + entity.decisionId()
                        + "），请按计划开始逐步执行。";
            }
            return null;
        }
        if (TYPE_FILL_LOCATOR.equals(entity.type())) {
            if (STATUS_ANSWERED.equals(entity.status())) {
                return "用户已在填报定位卡完成选择（decisionId=" + entity.decisionId()
                        + "），选择结果 JSON：" + entity.answerJson()
                        + "。请立即调用 open_fill_form(projectId=..., subStageId=...) 打开该子阶段的节点选择卡（不要传 nodeId）。";
            }
            if (STATUS_ABORTED.equals(entity.status())) {
                return "用户取消了填报定位（decisionId=" + entity.decisionId() + "），请简短友好收口。";
            }
            return null;
        }
        if (TYPE_FILL_NODE.equals(entity.type())) {
            if (STATUS_ANSWERED.equals(entity.status())) {
                String opt = entity.decisionOption();
                if (OPTION_CHANGE_LOCATOR.equals(opt)) {
                    return "用户在节点卡点击了「更换项目/阶段」（decisionId=" + entity.decisionId()
                            + "），请立即调用 open_fill_locator() 让用户重新定位项目与阶段。";
                }
                if (OPTION_SUBMIT_REVIEW_INTENT.equals(opt)) {
                    return "用户在节点卡点击了「去提交审核」（decisionId=" + entity.decisionId()
                            + "），信息 JSON：" + entity.answerJson()
                            + "。请按提审流程（第7步）调用 listReviewOptions 查询审核人并收集提审参数后调用 submitLedgerForReview。";
                }
                return "用户已在节点卡选定填报节点（decisionId=" + entity.decisionId()
                        + "），选择结果 JSON：" + entity.answerJson()
                        + "。请立即调用 open_fill_form(projectId=..., subStageId=..., nodeId=...) 打开该节点的表单卡。";
            }
            if (STATUS_ABORTED.equals(entity.status())) {
                return "用户在节点卡点击了「先到这里」（decisionId=" + entity.decisionId()
                        + "），请简短总结当前已暂存情况并告知随时可继续。";
            }
            return null;
        }
        if (TYPE_FILL_FORM.equals(entity.type())) {
            if (STATUS_ANSWERED.equals(entity.status())) {
                return "用户已在表单卡片完成暂存并直接入库（decisionId=" + entity.decisionId()
                        + "），暂存结果 JSON：" + entity.answerJson()
                        + "。请用简短清晰的语言向用户输出暂存小结（含批次号、成功数与 warnings 提醒），"
                        + "随后立即调用 open_fill_form(projectId=..., subStageId=...) 刷新节点卡（不要传 nodeId）。";
            }
            if (STATUS_ABORTED.equals(entity.status())) {
                return "用户取消了当前节点表单填报（decisionId=" + entity.decisionId()
                        + "），表单上下文 JSON：" + entity.payloadJson()
                        + "。请简短回应并调用 open_fill_form(projectId=..., subStageId=...) 返回节点选择卡（不要传 nodeId）。";
            }
            return null;
        }
        if (TYPE_REVIEW_WORKBENCH.equals(entity.type())) {
            if (STATUS_ANSWERED.equals(entity.status())) {
                return "用户已在审核工作台完成审阅与判定（decisionId=" + entity.decisionId()
                        + "），操作结果 JSON：" + entity.answerJson()
                        + "。请严格按其中 action 字段立即调用对应审核写工具（approve=approveTask / "
                        + "partial=partialApproveLedger / reject=rejectTask）执行，参数按 JSON 原样传递，"
                        + "严禁再向用户重复确认或重新弹卡。";
            }
            if (STATUS_ABORTED.equals(entity.status())) {
                return "用户取消了本次审核工作台操作（decisionId=" + entity.decisionId()
                        + "），请简短友好收口，不要继续执行任何审核写操作。";
            }
            return null;
        }
        if (STATUS_REJECTED.equals(entity.status())) {
            String reason = StringUtils.hasText(entity.userWords()) ? entity.userWords() : "未说明具体原因";
            return "【系统审批通知】用户已在审批卡片上【拒绝】执行决策单 " + entity.decisionId()
                    + "（" + entity.actionSummary() + "），拒绝理由：「" + reason
                    + "」。请不要调用写操作执行，并结合该拒绝理由向用户反馈调整建议或下一步方案。";
        }
        if (STATUS_APPROVED.equals(entity.status())) {
            return "【系统审批通知】用户已在审批卡片上【批准】决策单 " + entity.decisionId()
                    + "（" + entity.actionSummary() + "）。请立即调用工具 `" + entity.toolName()
                    + "` 完成执行（confirmToken 请传入 \"" + entity.decisionId()
                    + "\"，若为多专员模式请转交对应专员传入该 confirmToken 执行，并确保关联业务主键如 taskId/ledgerId 一致），然后向用户汇报执行结果。";
        }
        return null;
    }

    private DecideResponse buildDecideResponse(DecisionEntity entity, String mode) {
        return buildDecideResponse(entity, mode, null, null);
    }

    private DecideResponse buildDecideResponse(DecisionEntity entity, String mode,
                                              ExecutionResult executionResult,
                                              HitlCardPayload verifyDecision) {
        String resumePrompt = buildResumePrompt(entity);
        return new DecideResponse(
                entity.decisionId(),
                entity.status(),
                entity.revision(),
                mode,
                entity.grantId(),
                entity.decisionOption(),
                entity.userWords(),
                entity.answeredByName(),
                formatTs(entity.answeredAt()),
                resumePrompt,
                toCardPayload(entity, null),
                executionResult,
                verifyDecision
        );
    }

    /**
     * 快轨直出 L3 终签标记（{@code resolution_mode='FAST_TRACK_DIRECT'}）：
     * decide 识别该标记后在 {@code ALLOW_ONCE} 批准时同步执行主平台写。
     *
     * @return 是否标记成功（决策单不存在/更新失败返回 false）
     */
    public boolean markFastTrackDirect(String decisionId) {
        if (!StringUtils.hasText(decisionId)) {
            return false;
        }
        int updated = jdbc.update(
                "UPDATE agentx_decision SET resolution_mode = ? WHERE decision_id = ?",
                RESOLUTION_MODE_FAST_TRACK_DIRECT, decisionId.trim());
        if (updated == 0) {
            log.warn("[hitl] 快轨标记失败（决策单不存在）: decisionId={}", decisionId);
            return false;
        }
        log.info("[hitl] 快轨直出决策单已标记: decisionId={}, mode={}", decisionId, RESOLUTION_MODE_FAST_TRACK_DIRECT);
        return true;
    }

    /**
     * 快轨执行失败回退：verifyAndConsume 已把状态 CAS 成 CONSUMED，但主平台写失败时
     * 「已签字事实」不回滚，仅将状态还原为 APPROVED（consumed_at 清空）供前端提示人工处理。
     * decide 只能从 PENDING 进入，故还原后的单据不会被再次自动执行。
     */
    public void reopenAfterExecutionFailure(String decisionId) {
        if (!StringUtils.hasText(decisionId)) {
            return;
        }
        int updated = jdbc.update(
                "UPDATE agentx_decision SET status = ?, consumed_at = NULL, revision = revision + 1 "
                        + "WHERE decision_id = ? AND status = ?",
                STATUS_APPROVED, decisionId.trim(), STATUS_CONSUMED);
        if (updated > 0) {
            log.warn("[hitl] 快轨执行失败，决策单回退为已签字态: decisionId={}", decisionId);
        }
    }

    /** 异常摘要（类名 + 消息，截断 300 字符，防响应/审计膨胀） */
    private static String summarizeException(Throwable e) {
        String msg = e.getMessage();
        String summary = (msg == null || msg.isBlank())
                ? e.getClass().getSimpleName()
                : e.getClass().getSimpleName() + ": " + msg;
        int cap = 300;
        return summary.length() <= cap ? summary : summary.substring(0, cap) + "…";
    }

    /** 快轨执行未预期异常审计（tool 带 fast-track: 前缀；detail 记异常摘要与 decisionId） */
    private void auditFastTrackExecutionError(String conversationId, long userId, DecisionEntity entity,
                                             String decisionId, String summary) {
        if (auditLogger == null) {
            return;
        }
        auditLogger.log(ActionAuditLogger.entry()
                .conversationId(conversationId)
                .userId(userId)
                .tool("fast-track:" + entity.toolName())
                .action("execute-error")
                .businessObject("decision:" + decisionId)
                .decisionId(decisionId)
                .success(false)
                .errorMessage(summary)
                .detail("未预期执行异常，decisionId=" + decisionId + "，摘要：" + summary
                        + "；已签字事实保留（APPROVED）")
                .build());
    }

    private String resolveConversationId(String fallback) {
        String root = ToolExecutionContext.currentRootConversationId();
        return StringUtils.hasText(root) ? root : (StringUtils.hasText(fallback) ? fallback : "unknown");
    }

    private String buildOptionsMetaJson(CreateDecisionRequest req) {
        Map<String, Object> meta = new LinkedHashMap<>();
        meta.put("actionLabel", req.actionLabel());
        meta.put("targetSummary", req.targetSummary());
        meta.put("keyParams", req.keyParams());
        meta.put("scopeDesc", req.scopeDesc());
        meta.put("allowSessionGrant", req.allowSessionGrant());
        return toJson(meta);
    }

    private String toJson(Object obj) {
        if (obj == null) {
            return "{}";
        }
        try {
            return objectMapper.writeValueAsString(obj);
        } catch (Exception e) {
            return "{}";
        }
    }

    private Map<String, Object> parseJsonMap(String json) {
        if (!StringUtils.hasText(json)) {
            return Map.of();
        }
        try {
            return objectMapper.readValue(json, new TypeReference<>() {});
        } catch (Exception e) {
            return Map.of();
        }
    }

    private Object parseJsonAny(String json) {
        if (!StringUtils.hasText(json)) {
            return Map.of();
        }
        try {
            return objectMapper.readValue(json, Object.class);
        } catch (Exception e) {
            return json;
        }
    }

    private List<KeyParamItem> parseKeyParams(Object raw) {
        if (!(raw instanceof List<?> list)) {
            return List.of();
        }
        return list.stream().map(item -> {
            if (item instanceof Map<?, ?> m) {
                return new KeyParamItem(stringVal(m.get("label")), stringVal(m.get("value")));
            }
            return null;
        }).filter(Objects::nonNull).toList();
    }

    private static String stringVal(Object v) {
        return v == null ? null : String.valueOf(v);
    }

    private static String formatTs(LocalDateTime dt) {
        return dt == null ? null : dt.format(TS_FMT);
    }

    private static LocalDateTime toLocalDateTime(Timestamp ts) {
        return ts == null ? null : ts.toLocalDateTime();
    }

    private static final RowMapper<DecisionEntity> DECISION_ROW_MAPPER = new RowMapper<>() {
        @Override
        public DecisionEntity mapRow(ResultSet rs, int rowNum) throws SQLException {
            long ansBy = rs.getLong("answered_by");
            Long answeredBy = rs.wasNull() ? null : ansBy;
            return new DecisionEntity(
                    rs.getString("decision_id"),
                    rs.getString("conversation_id"),
                    rs.getString("session_id"),
                    rs.getString("tool_call_id"),
                    rs.getString("agent_code"),
                    rs.getLong("owner_user_id"),
                    rs.getString("type"),
                    rs.getString("status"),
                    rs.getInt("revision"),
                    rs.getString("tool_name"),
                    rs.getString("scope_key"),
                    rs.getString("action_summary"),
                    rs.getString("payload_json"),
                    rs.getString("payload_hash"),
                    rs.getString("options_json"),
                    rs.getString("decision_option"),
                    rs.getString("answer_json"),
                    rs.getString("user_words"),
                    rs.getString("grant_id"),
                    answeredBy,
                    rs.getString("answered_by_name"),
                    rs.getString("client_ip"),
                    rs.getString("command_id"),
                    toLocalDateTime(rs.getTimestamp("expires_at")),
                    toLocalDateTime(rs.getTimestamp("created_at")),
                    toLocalDateTime(rs.getTimestamp("answered_at")),
                    toLocalDateTime(rs.getTimestamp("consumed_at")),
                    rs.getString("resolution_mode")
            );
        }
    };

    private static final RowMapper<DecisionGrantEntity> GRANT_ROW_MAPPER = (rs, rowNum) -> new DecisionGrantEntity(
            rs.getString("grant_id"),
            rs.getLong("user_id"),
            rs.getString("conversation_id"),
            rs.getString("source_decision_id"),
            rs.getString("tool_name"),
            rs.getString("scope_key"),
            rs.getString("scope_desc"),
            rs.getString("status"),
            rs.getInt("max_uses"),
            rs.getInt("used_count"),
            toLocalDateTime(rs.getTimestamp("expires_at")),
            toLocalDateTime(rs.getTimestamp("created_at")),
            toLocalDateTime(rs.getTimestamp("revoked_at"))
    );
}
