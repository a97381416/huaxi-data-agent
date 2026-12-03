package com.llmetor.dataagent.dataagent.action.fill;

import com.fasterxml.jackson.databind.node.ObjectNode;
import com.llmetor.dataagent.auth.HuaxiAuthContext;
import com.llmetor.dataagent.auth.dto.LoginUserVO;
import com.llmetor.dataagent.auth.service.HuaxiAuthService;
import com.llmetor.dataagent.common.R;
import com.llmetor.dataagent.dataagent.action.fill.FillWizardService.SubmitFormRequest;
import com.llmetor.dataagent.dataagent.hitl.DecisionModels;
import com.llmetor.dataagent.dataagent.hitl.DecisionModels.DecideResponse;
import com.llmetor.dataagent.dataagent.hitl.DecisionModels.DecisionEntity;
import com.llmetor.dataagent.dataagent.hitl.DecisionService;
import jakarta.servlet.http.HttpServletRequest;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.slf4j.MDC;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.util.StringUtils;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.multipart.MultipartFile;
import org.springframework.web.server.ResponseStatusException;

import java.util.List;
import java.util.Map;

/**
 * 资料填报向导前端直调接口（不经 LLM，不写 agentx_monitor_trace）：
 * <ul>
 *   <li>纯读定位联动：{@code GET /locator/projects} / {@code /locator/phases} / {@code /locator/sub-stages}</li>
 *   <li>纯读视图聚合：{@code GET /nodes} / {@code GET /form}</li>
 *   <li>直写入库：{@code POST /form/submit}</li>
 * </ul>
 *
 * <p>安全红线：绝不信任前端传入的 userId，强制从 {@link HuaxiAuthContext} 取真人登录态并校验
 * {@code doc:project:file:fill} 功能权限；严禁将本类接口注册为 LLM 工具。
 */
@Slf4j
@RestController
@RequestMapping("/api/fill")
@RequiredArgsConstructor
public class FillWizardController {

    private final FillWizardService fillWizardService;
    private final FillSummaryPolishService summaryPolishService;
    private final DecisionService decisionService;
    private final HuaxiAuthService authService;

    /** 定位卡第 1 步：项目列表与名下草稿列表 */
    @GetMapping("/locator/projects")
    public R<Map<String, Object>> locatorProjects(
            @RequestParam(value = "includeDrafts", required = false, defaultValue = "true") boolean includeDrafts,
            @RequestHeader(value = "X-Conversation-Id", required = false) String convId,
            @RequestHeader(value = "X-Decision-Id", required = false) String decisionId) {
        return withContext(convId, decisionId, () -> {
            long uid = requireFillUser(decisionId);
            log.debug("[fill-api] 查询定位项目列表: userId={}, includeDrafts={}", uid, includeDrafts);
            return R.ok(fillWizardService.listLocatorProjects(
                    HuaxiAuthContext.getTokenOrNull(), HuaxiAuthContext.getTenantIdOrNull(), includeDrafts));
        });
    }

    /** 定位卡第 2 步：一级阶段列表 */
    @GetMapping("/locator/phases")
    public R<List<Map<String, Object>>> locatorPhases(
            @RequestParam("projectId") String projectId,
            @RequestHeader(value = "X-Conversation-Id", required = false) String convId,
            @RequestHeader(value = "X-Decision-Id", required = false) String decisionId) {
        return withContext(convId, decisionId, () -> {
            long uid = requireFillUser(decisionId);
            log.debug("[fill-api] 查询一级阶段: userId={}, projectId={}", uid, projectId);
            return R.ok(fillWizardService.listLocatorPhases(
                    projectId, HuaxiAuthContext.getTokenOrNull(), HuaxiAuthContext.getTenantIdOrNull()));
        });
    }

    /** 定位卡第 3 步：二级子阶段列表 */
    @GetMapping("/locator/sub-stages")
    public R<List<Map<String, Object>>> locatorSubStages(
            @RequestParam("projectId") String projectId,
            @RequestParam("phaseId") String phaseId,
            @RequestHeader(value = "X-Conversation-Id", required = false) String convId,
            @RequestHeader(value = "X-Decision-Id", required = false) String decisionId) {
        return withContext(convId, decisionId, () -> {
            long uid = requireFillUser(decisionId);
            log.debug("[fill-api] 查询二级子阶段: userId={}, projectId={}, phaseId={}", uid, projectId, phaseId);
            return R.ok(fillWizardService.listLocatorSubStages(
                    projectId, phaseId, HuaxiAuthContext.getTokenOrNull(), HuaxiAuthContext.getTenantIdOrNull()));
        });
    }

    /** 场景 2：获取子阶段节点清单与填报进度 */
    @GetMapping("/nodes")
    public R<Map<String, Object>> nodes(
            @RequestParam("projectId") String projectId,
            @RequestParam(value = "subStageId", required = false) String subStageId,
            @RequestParam(value = "phaseId", required = false) String phaseId,
            @RequestHeader(value = "X-Conversation-Id", required = false) String convId,
            @RequestHeader(value = "X-Decision-Id", required = false) String decisionId) {
        String effectiveSubStage = StringUtils.hasText(subStageId) ? subStageId : phaseId;
        if (!StringUtils.hasText(effectiveSubStage)) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "缺少 subStageId");
        }
        return withContext(convId, decisionId, () -> {
            long uid = requireFillUser(decisionId);
            log.debug("[fill-api] 查询节点清单: userId={}, projectId={}, subStageId={}", uid, projectId, effectiveSubStage);
            FillContextSupport.FillContext ctx = fillWizardService.loadFillContext(
                    projectId, effectiveSubStage, HuaxiAuthContext.getTokenOrNull(), HuaxiAuthContext.getTenantIdOrNull());
            return R.ok(fillWizardService.buildNodeCardData(ctx));
        });
    }

    /** 场景 3：获取单节点类别表单初始数据 */
    @GetMapping("/form")
    public R<Map<String, Object>> form(
            @RequestParam("projectId") String projectId,
            @RequestParam(value = "subStageId", required = false) String subStageId,
            @RequestParam(value = "phaseId", required = false) String phaseId,
            @RequestParam("nodeId") String nodeId,
            @RequestHeader(value = "X-Conversation-Id", required = false) String convId,
            @RequestHeader(value = "X-Decision-Id", required = false) String decisionId) {
        String effectiveSubStage = StringUtils.hasText(subStageId) ? subStageId : phaseId;
        if (!StringUtils.hasText(effectiveSubStage)) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "缺少 subStageId");
        }
        return withContext(convId, decisionId, () -> {
            long uid = requireFillUser(decisionId);
            log.debug("[fill-api] 查询节点表单: userId={}, projectId={}, subStageId={}, nodeId={}",
                    uid, projectId, effectiveSubStage, nodeId);
            FillContextSupport.FillContext ctx = fillWizardService.loadFillContext(
                    projectId, effectiveSubStage, HuaxiAuthContext.getTokenOrNull(), HuaxiAuthContext.getTenantIdOrNull());
            ObjectNode node = FillContextSupport.resolveNode(ctx.nodes(), nodeId);
            return R.ok(fillWizardService.buildFormCardData(ctx, node));
        });
    }

    /** 场景 3：上传文件摘要自动提取与润色（直调解析+默认LLM，不进 LLM trace） */
    @PostMapping(value = "/form/polish-summary", consumes = MediaType.MULTIPART_FORM_DATA_VALUE)
    public R<Map<String, Object>> polishSummary(
            @RequestParam("file") MultipartFile file,
            @RequestParam("category") String category,
            @RequestParam(value = "nodeName", required = false) String nodeName,
            @RequestParam(value = "projectName", required = false) String projectName,
            @RequestParam(value = "templateSummary", required = false) String templateSummary,
            @RequestHeader(value = "X-Conversation-Id", required = false) String convId,
            @RequestHeader(value = "X-Decision-Id", required = false) String decisionId) {
        if (file == null || file.isEmpty()) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "请提供待润色的文件");
        }
        return withContext(convId, decisionId, () -> {
            long uid = requireFillUser(decisionId);
            log.debug("[fill-api] 文件摘要润色: userId={}, category={}, file={}",
                    uid, category, file.getOriginalFilename());
            FillSummaryPolishService.PolishResult result = summaryPolishService.polish(
                    file, category, nodeName, projectName, templateSummary);
            return R.ok(Map.of(
                    "summary", result.summary(),
                    "source", result.source(),
                    "extractedChars", result.extractedChars()
            ));
        });
    }

    /** 场景 3：表单直写入库（暂存） */
    @PostMapping("/form/submit")
    public ResponseEntity<R<DecideResponse>> submitForm(
            @RequestBody SubmitFormRequest req,
            @RequestHeader(value = "X-Conversation-Id", required = false) String convId,
            @RequestHeader(value = "X-Decision-Id", required = false) String headerDecisionId,
            HttpServletRequest httpRequest) {
        String decId = (req != null && StringUtils.hasText(req.decisionId())) ? req.decisionId() : headerDecisionId;
        return withContext(convId, decId, () -> {
            long uid = requireFillUser(decId);
            String userName = resolveUserName(uid);
            String clientIp = resolveClientIp(httpRequest);
            DecideResponse resp = fillWizardService.submitForm(
                    uid, userName, clientIp,
                    HuaxiAuthContext.getTokenOrNull(), HuaxiAuthContext.getTenantIdOrNull(), req);
            if (DecisionModels.MODE_INLINE_RESUMED.equals(resp.mode())) {
                return ResponseEntity.accepted().body(R.ok(resp));
            }
            return ResponseEntity.ok(R.ok(resp));
        });
    }

    private long requireFillUser(String decisionId) {
        Long uid = HuaxiAuthContext.getCurrentUserIdOrNull();
        if (uid == null) {
            throw new ResponseStatusException(HttpStatus.UNAUTHORIZED, "未登录或登录已过期");
        }
        fillWizardService.requireFillPermission(uid);
        if (StringUtils.hasText(decisionId)) {
            DecisionEntity entity = decisionService.findById(decisionId.trim());
            if (entity != null && entity.ownerUserId() != uid) {
                log.warn("[fill-api] 越权访问决策单拦截: decisionId={}, owner={}, actor={}",
                        decisionId, entity.ownerUserId(), uid);
                throw new ResponseStatusException(HttpStatus.FORBIDDEN, "无权访问他人的填报单据");
            }
        }
        return uid;
    }

    private String resolveUserName(long userId) {
        try {
            LoginUserVO user = authService.buildLoginUser(userId, null);
            return StringUtils.hasText(user.getNickname()) ? user.getNickname() : user.getUsername();
        } catch (Exception e) {
            return "用户#" + userId;
        }
    }

    private String resolveClientIp(HttpServletRequest req) {
        String forwarded = req.getHeader("X-Forwarded-For");
        if (StringUtils.hasText(forwarded)) {
            return forwarded.split(",")[0].trim();
        }
        return req.getRemoteAddr();
    }

    private <T> T withContext(String convId, String decisionId, java.util.function.Supplier<T> supplier) {
        boolean putConv = StringUtils.hasText(convId);
        boolean putDec = StringUtils.hasText(decisionId);
        if (putConv) {
            MDC.put("convId", convId.trim());
        }
        if (putDec) {
            MDC.put("decisionId", decisionId.trim());
        }
        try {
            return supplier.get();
        } catch (FillContextSupport.TaskFlowException tfe) {
            throw new ResponseStatusException(HttpStatus.BAD_GATEWAY, tfe.getMessage(), tfe);
        } finally {
            if (putConv) {
                MDC.remove("convId");
            }
            if (putDec) {
                MDC.remove("decisionId");
            }
        }
    }
}
