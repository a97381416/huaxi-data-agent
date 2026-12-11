package com.llmetor.dataagent.dataagent.action.review;

import com.fasterxml.jackson.databind.JsonNode;
import com.llmetor.dataagent.auth.HuaxiAuthContext;
import com.llmetor.dataagent.common.R;
import com.llmetor.dataagent.dataagent.action.RestActionClient;
import com.llmetor.dataagent.dataagent.hitl.DecisionModels.HitlCardPayload;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.util.StringUtils;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 审核工作台前端直调接口（不经 LLM）。
 *
 * <p>安全红线：绝不信任前端传入的 userId/token，强制从 {@link HuaxiAuthContext} 取真人
 * 登录态后再代理主后端；越权查询直接 401 拒绝。请求体中的 conversationId 仅作决策单归属记录，
 * 不参与任何鉴权判定。</p>
 *
 * <p>快轨接口（块 3）：待办分拣刷新 / 单任务预审轮询 / 直出 L3 终签卡，全部零 LLM 开销；
 * 终签执行沿用 {@code POST /api/hitl/decisions/{id}/decide}。</p>
 */
@Slf4j
@RestController
@RequestMapping("/api/review")
@RequiredArgsConstructor
public class ReviewActionController {

    /** 业务冲突码（TASK_DRIFTED：任务已撤回或被他人处理） */
    private static final int CODE_CONFLICT = 409;

    private final RestActionClient restActionClient;
    private final ReviewSupport support;
    private final ListReviewTasksTool listReviewTasksTool;
    private final GetReviewDetailTool getReviewDetailTool;
    private final ReviewFastSubmitService fastSubmitService;

    private static final int COAUDIT_USER_DEFAULT_PAGE_SIZE = 20;
    private static final int COAUDIT_USER_MAX_PAGE_SIZE = 50;

    /**
     * 右侧选人抽屉：按部门 / 姓名关键字分页查人（代理主后端 page-for-ignore-auth）。
     * 返回标准化 [{userId,nickname,deptName,postName}]（响应头 X-Total-Count 透传总数，向后兼容原数组契约）。
     */
    @GetMapping("/coaudit/users")
    public ResponseEntity<R<List<Map<String, Object>>>> coauditUsers(
            @RequestParam(value = "deptId", required = false) String deptId,
            @RequestParam(value = "keyword", required = false) String keyword,
            @RequestParam(value = "pageNo", required = false, defaultValue = "1") Integer pageNo,
            @RequestParam(value = "pageSize", required = false, defaultValue = "20") Integer pageSize) {
        Long uid = HuaxiAuthContext.getCurrentUserIdOrNull();
        String token = HuaxiAuthContext.getTokenOrNull();
        if (uid == null || !StringUtils.hasText(token)) {
            throw new ResponseStatusException(HttpStatus.UNAUTHORIZED, "未登录或登录已过期");
        }
        int safePageNo = (pageNo == null || pageNo < 1) ? 1 : pageNo;
        int safePageSize = (pageSize == null || pageSize <= 0)
                ? COAUDIT_USER_DEFAULT_PAGE_SIZE
                : Math.min(pageSize, COAUDIT_USER_MAX_PAGE_SIZE);
        Map<String, String> params = new LinkedHashMap<>();
        if (StringUtils.hasText(keyword)) {
            params.put("nickname", keyword.trim());
        }
        if (StringUtils.hasText(deptId)) {
            params.put("deptId", deptId.trim());
        }
        params.put("pageNo", String.valueOf(safePageNo));
        params.put("pageSize", String.valueOf(safePageSize));

        RestActionClient.ActionResult r = restActionClient.get(
                "/system/user/page-for-ignore-auth", params, token, HuaxiAuthContext.getTenantIdOrNull());
        if (!r.success()) {
            log.warn("[review-api] 选人查询失败: uid={}, deptId={}, keyword={}, msg={}",
                    uid, deptId, keyword, r.msg());
            throw new ResponseStatusException(HttpStatus.BAD_GATEWAY, r.msg() == null ? "选人查询失败" : r.msg());
        }
        JsonNode list = r.data().path("list");
        if (list.isMissingNode() || !list.isArray()) {
            list = r.data();
        }
        long total = r.data().path("total").asLong(list.isArray() ? list.size() : 0);
        List<Map<String, Object>> users = new ArrayList<>();
        if (list.isArray()) {
            for (JsonNode u : list) {
                String id = u.path("id").asText("");
                if (!StringUtils.hasText(id)) {
                    continue;
                }
                Map<String, Object> item = new LinkedHashMap<>();
                item.put("userId", id);
                item.put("nickname", u.path("nickname").asText(""));
                item.put("deptName", u.path("deptName").asText(""));
                item.put("postName", userPostName(u));
                users.add(item);
            }
        }
        return ResponseEntity.ok()
                .header("X-Total-Count", String.valueOf(total))
                .header("X-Page-No", String.valueOf(safePageNo))
                .header("X-Page-Size", String.valueOf(safePageSize))
                .body(R.ok(users));
    }

    /**
     * 右侧选人抽屉按需拉取部门清单（代理主后端 /system/dept/simple-list），
     * 供未完成 AI 预审或预审中直审场景打开选人抽屉时使用。
     */
    @GetMapping("/coaudit/depts")
    public R<List<Map<String, Object>>> coauditDepts() {
        Auth auth = requireAuth();
        RestActionClient.ActionResult r = restActionClient.get(
                "/system/dept/simple-list", null, auth.token(), auth.tenant());
        if (!r.success()) {
            log.warn("[review-api] 部门清单查询失败: uid={}, msg={}", auth.uid(), r.msg());
            throw new ResponseStatusException(HttpStatus.BAD_GATEWAY, r.msg() == null ? "部门清单查询失败" : r.msg());
        }
        List<Map<String, Object>> depts = new ArrayList<>();
        if (r.data() != null && r.data().isArray()) {
            for (JsonNode d : r.data()) {
                String id = d.path("id").asText("");
                if (!StringUtils.hasText(id)) {
                    continue;
                }
                Map<String, Object> item = new LinkedHashMap<>();
                item.put("deptId", id);
                item.put("name", d.path("name").asText(""));
                depts.add(item);
            }
        }
        return R.ok(depts);
    }

    /**
     * 职务标签（块 3）：兼容主平台 {@code postName} 字符串/数组与 {@code postNames}，
     * 多职务用 {@code " / "} 连接；缺失返回空串（前端隐藏标签）。
     */
    private static String userPostName(JsonNode user) {
        String joined = joinPostNames(user.path("postName"));
        return joined.isBlank() ? joinPostNames(user.path("postNames")) : joined;
    }

    private static String joinPostNames(JsonNode node) {
        if (node == null || node.isMissingNode() || node.isNull()) {
            return "";
        }
        if (node.isArray()) {
            List<String> parts = new ArrayList<>();
            for (JsonNode part : node) {
                String text = part.isTextual() ? part.asText("") : part.path("name").asText("");
                if (StringUtils.hasText(text)) {
                    parts.add(text.trim());
                }
            }
            return String.join(" / ", parts);
        }
        return node.asText("").trim();
    }

    /**
     * 快轨刷新待办分拣列表（与对话侧 {@code REVIEW_TODO_LIST version=3 + pagination} 载荷逐字段一致）。
     *
     * <p>错误码：401 未登录；502 主平台 todo-page 不可用。</p>
     *
     * @param keyword  可选：标题 / 项目名 / 台账编号 / 提交人关键字
     * @param filter   可选：直达筛选 {@code all|risk|resubmit|overdue|special|unprechecked}
     * @param sort     可选：排序 {@code priority|waitDesc|newest}
     * @param pageNo   可选：页码，从 1 开始（默认 1）
     * @param pageSize 可选：每页条数（默认 15，最大 30）
     */
    @GetMapping("/precheck/todo-list")
    public ResponseEntity<R<Map<String, Object>>> precheckTodoList(
            @RequestParam(value = "keyword", required = false) String keyword,
            @RequestParam(value = "filter", required = false) String filter,
            @RequestParam(value = "sort", required = false) String sort,
            @RequestParam(value = "pageNo", required = false, defaultValue = "1") Integer pageNo,
            @RequestParam(value = "pageSize", required = false, defaultValue = "15") Integer pageSize) {
        Auth auth = requireAuth();
        ListReviewTasksTool.TodoSnapshot snapshot;
        try {
            snapshot = listReviewTasksTool.collectTodoSnapshot(
                    auth.uid(), keyword, filter, sort, pageNo, pageSize, auth.token(), auth.tenant());
        } catch (ReviewSupport.TaskFlowException e) {
            throw new ResponseStatusException(HttpStatus.BAD_GATEWAY,
                    e.getMessage() == null ? "待办查询失败" : e.getMessage());
        }
        return ResponseEntity.ok(R.ok(snapshot.payload()));
    }

    /** 兼容既有单测 2 参调用 */
    ResponseEntity<R<Map<String, Object>>> precheckTodoList(String keyword, String filter) {
        return precheckTodoList(keyword, filter, null, 1, ListReviewTasksTool.TODO_DEFAULT_PAGE_SIZE);
    }

    /** 兼容既有单测 2 参调用 */
    R<List<Map<String, Object>>> coauditUsers(String deptId, String keyword) {
        ResponseEntity<R<List<Map<String, Object>>>> resp = coauditUsers(deptId, keyword, 1, COAUDIT_USER_DEFAULT_PAGE_SIZE);
        return resp.getBody();
    }

    /**
     * 单任务预审进度与最新体检载荷（前端 2.5s 轮询入口）。
     *
     * <p>错误码：401 未登录；404 任务不在当前用户名下/已办结/非审核任务
     * （body 带 {@code code=404 + data.taskDrifted=true}，前端据此锁卡）；
     * 400 非资料台账任务不支持预审。</p>
     */
    @GetMapping("/precheck/detail")
    public ResponseEntity<R<Map<String, Object>>> precheckDetail(
            @RequestParam("taskId") String taskId,
            @RequestParam(value = "triggerOnDemand", required = false, defaultValue = "true")
            boolean triggerOnDemand) {
        Auth auth = requireAuth();
        ReviewSupport.ReviewTaskRef task;
        try {
            task = support.findMyReviewTask(taskId, auth.uid(), auth.token(), auth.tenant());
        } catch (ReviewSupport.TaskFlowException e) {
            throw new ResponseStatusException(HttpStatus.BAD_GATEWAY,
                    e.getMessage() == null ? "任务查询失败" : e.getMessage());
        }
        if (task == null || !task.todo() || "submitter".equals(task.nodeType())) {
            return taskDrifted(taskId);
        }
        if (!task.docLedger()) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "非资料台账任务不支持预审");
        }
        Map<String, Object> payload = getReviewDetailTool.buildDetail(
                task, auth.token(), auth.tenant(), triggerOnDemand).payload();
        return ResponseEntity.ok(R.ok(payload));
    }

    /**
     * 快轨直出 L3 终签确认卡（替代经 LLM 二次转述）。
     *
     * <p>错误码：401 未登录；409 TASK_DRIFTED（任务已撤回/被他人处理，body
     * {@code code=409 + msg=TASK_DRIFTED: ...}，前端锁卡）；400 参数/角色/逐条意见/下级人选校验失败。</p>
     */
    @PostMapping("/precheck/prepare-submit")
    public ResponseEntity<R<?>> prepareSubmit(
            @RequestBody ReviewFastSubmitService.FastSubmitRequest request) {
        Auth auth = requireAuth();
        try {
            HitlCardPayload card = fastSubmitService.prepareSubmit(
                    request, auth.uid(), auth.token(), auth.tenant());
            return ResponseEntity.ok(R.ok(card));
        } catch (ReviewFastSubmitService.TaskDriftedException e) {
            R<Map<String, Object>> body = R.fail(CODE_CONFLICT, "TASK_DRIFTED: " + e.getMessage());
            body.setData(Map.of("taskDrifted", true));
            return ResponseEntity.status(HttpStatus.CONFLICT).body(body);
        } catch (ReviewFastSubmitService.ValidationException e) {
            return ResponseEntity.badRequest().body(R.paramError(e.getMessage()));
        }
    }

    // ────────────────────────── 内部 ──────────────────────────

    /** 当前登录态三元组（全部来自 HuaxiAuthContext，绝不信任请求体） */
    private record Auth(Long uid, String token, Long tenant) {
    }

    private Auth requireAuth() {
        Long uid = HuaxiAuthContext.getCurrentUserIdOrNull();
        String token = HuaxiAuthContext.getTokenOrNull();
        if (uid == null || !StringUtils.hasText(token)) {
            throw new ResponseStatusException(HttpStatus.UNAUTHORIZED, "未登录或登录已过期");
        }
        return new Auth(uid, token, HuaxiAuthContext.getTenantIdOrNull());
    }

    /** 任务漂移：HTTP 404 + R{code=404, data.taskDrifted=true}（前端锁卡） */
    private ResponseEntity<R<Map<String, Object>>> taskDrifted(String taskId) {
        R<Map<String, Object>> body = R.fail(R.NOT_FOUND,
                "任务不在您的待办中或已办结（taskId=" + taskId + "）");
        body.setData(Map.of("taskDrifted", true));
        return ResponseEntity.status(HttpStatus.NOT_FOUND).body(body);
    }
}
