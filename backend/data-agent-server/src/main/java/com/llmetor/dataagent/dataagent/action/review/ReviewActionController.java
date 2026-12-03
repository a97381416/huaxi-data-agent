package com.llmetor.dataagent.dataagent.action.review;

import com.fasterxml.jackson.databind.JsonNode;
import com.llmetor.dataagent.auth.HuaxiAuthContext;
import com.llmetor.dataagent.common.R;
import com.llmetor.dataagent.dataagent.action.RestActionClient;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.http.HttpStatus;
import org.springframework.util.StringUtils;
import org.springframework.web.bind.annotation.GetMapping;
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
 * 登录态后再代理主后端；越权查询直接 401 拒绝。
 */
@Slf4j
@RestController
@RequestMapping("/api/review")
@RequiredArgsConstructor
public class ReviewActionController {

    private final RestActionClient restActionClient;

    /**
     * 右侧选人抽屉：按部门 / 姓名关键字查人（代理主后端 page-for-ignore-auth）。
     * 返回标准化 [{userId,nickname,deptName}]，前端多选后回填工作台 nextApproverIds。
     */
    @GetMapping("/coaudit/users")
    public R<List<Map<String, Object>>> coauditUsers(
            @RequestParam(value = "deptId", required = false) String deptId,
            @RequestParam(value = "keyword", required = false) String keyword) {
        Long uid = HuaxiAuthContext.getCurrentUserIdOrNull();
        String token = HuaxiAuthContext.getTokenOrNull();
        if (uid == null || !StringUtils.hasText(token)) {
            throw new ResponseStatusException(HttpStatus.UNAUTHORIZED, "未登录或登录已过期");
        }
        Map<String, String> params = new LinkedHashMap<>();
        if (StringUtils.hasText(keyword)) {
            params.put("nickname", keyword.trim());
        }
        if (StringUtils.hasText(deptId)) {
            params.put("deptId", deptId.trim());
        }
        params.put("pageNo", "1");
        params.put("pageSize", "50");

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
                users.add(item);
            }
        }
        return R.ok(users);
    }
}
