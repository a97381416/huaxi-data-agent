package com.llmetor.dataagent.dataagent.trace;

import com.llmetor.dataagent.auth.HuaxiAuthContext;
import com.llmetor.dataagent.common.R;
import com.llmetor.dataagent.dataagent.monitor.dto.PageResult;
import com.llmetor.dataagent.dataagent.monitor.dto.RoundDetailVO;
import com.llmetor.dataagent.dataagent.trace.dto.AgentTraceVOs.SessionTraceDetail;
import com.llmetor.dataagent.dataagent.trace.dto.AgentTraceVOs.TraceConversationItem;
import lombok.extern.slf4j.Slf4j;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * 独立链路追踪只读接口（计划 §2.2）：/api/traces/conversations、/api/traces/sessions/{sessionId}、
 * /api/traces/rounds/{traceId}。
 *
 * <p>鉴权：HuaxiAuthFilter 白名单为精确路径匹配（仅 /auth/login、/ 与评测端点），
 * {@code /api/traces/*} 不在白名单，默认全部受登录保护；本 Controller 再读
 * {@link HuaxiAuthContext} 做数据级隔离（本人或管理员）。
 *
 * <p>错误形态（前端拦截器取 body.msg 弹错）：HTTP 403 + code 40301（越权）；
 * HTTP 404 + code 40401（提问/轮次不存在）；HTTP 500 + code 500（查询异常）。
 */
@Slf4j
@RestController
@RequestMapping("/api/traces")
public class AgentTraceController {

    /** 越权业务码（HTTP 403） */
    public static final int CODE_FORBIDDEN = 40301;
    /** 资源不存在业务码（HTTP 404） */
    public static final int CODE_NOT_FOUND = 40401;

    private final AgentTraceQueryService queryService;

    public AgentTraceController(AgentTraceQueryService queryService) {
        this.queryService = queryService;
    }

    /** 接口 1：按会话分页查询链路列表（管理员查全员；普通用户强制仅本人） */
    @GetMapping("/conversations")
    public ResponseEntity<R<PageResult<TraceConversationItem>>> conversations(
            @RequestParam(required = false) String q,
            @RequestParam(required = false) String agentCode,
            @RequestParam(required = false) Boolean hasApi,
            @RequestParam(required = false) Boolean hasError,
            @RequestParam(required = false) Boolean hasHitl,
            @RequestParam(required = false) Integer page,
            @RequestParam(required = false) Integer size) {
        try {
            return ResponseEntity.ok(R.ok(queryService.conversations(
                    HuaxiAuthContext.getCurrentUserIdOrNull(), q, agentCode, hasApi, hasError, hasHitl,
                    page, size)));
        } catch (AgentTraceQueryService.TraceAccessDeniedException e) {
            return ResponseEntity.status(HttpStatus.FORBIDDEN).body(R.fail(CODE_FORBIDDEN, e.getMessage()));
        } catch (Exception e) {
            log.warn("[agent-trace] 会话链路列表查询失败: {}", e.getMessage(), e);
            return ResponseEntity.status(HttpStatus.INTERNAL_SERVER_ERROR)
                    .body(R.fail(R.FAIL, "查询链路列表失败"));
        }
    }

    /** 接口 2：单次提问完整链路详情（主链路分轮 + 子智能体递归 + 工具/API 明细） */
    @GetMapping("/sessions/{sessionId}")
    public ResponseEntity<R<SessionTraceDetail>> sessionDetail(@PathVariable String sessionId) {
        try {
            return ResponseEntity.ok(R.ok(queryService.sessionDetail(
                    HuaxiAuthContext.getCurrentUserIdOrNull(), sessionId)));
        } catch (AgentTraceQueryService.TraceNotFoundException e) {
            return ResponseEntity.status(HttpStatus.NOT_FOUND).body(R.fail(CODE_NOT_FOUND, e.getMessage()));
        } catch (AgentTraceQueryService.TraceAccessDeniedException e) {
            return ResponseEntity.status(HttpStatus.FORBIDDEN).body(R.fail(CODE_FORBIDDEN, e.getMessage()));
        } catch (Exception e) {
            log.warn("[agent-trace] 提问链路详情查询失败: sessionId={}, err={}", sessionId, e.getMessage(), e);
            return ResponseEntity.status(HttpStatus.INTERNAL_SERVER_ERROR)
                    .body(R.fail(R.FAIL, "查询链路详情失败"));
        }
    }

    /** 接口 3：单轮完整上下文（payload 懒加载，权限同详情） */
    @GetMapping("/rounds/{traceId}")
    public ResponseEntity<R<RoundDetailVO>> roundDetail(@PathVariable long traceId) {
        try {
            return ResponseEntity.ok(R.ok(queryService.roundDetail(
                    HuaxiAuthContext.getCurrentUserIdOrNull(), traceId)));
        } catch (AgentTraceQueryService.TraceNotFoundException e) {
            return ResponseEntity.status(HttpStatus.NOT_FOUND).body(R.fail(CODE_NOT_FOUND, e.getMessage()));
        } catch (AgentTraceQueryService.TraceAccessDeniedException e) {
            return ResponseEntity.status(HttpStatus.FORBIDDEN).body(R.fail(CODE_FORBIDDEN, e.getMessage()));
        } catch (Exception e) {
            log.warn("[agent-trace] 单轮上下文查询失败: traceId={}, err={}", traceId, e.getMessage(), e);
            return ResponseEntity.status(HttpStatus.INTERNAL_SERVER_ERROR)
                    .body(R.fail(R.FAIL, "查询单轮上下文失败"));
        }
    }
}
