package com.llmetor.dataagent.dataagent.reviewrule;

import com.llmetor.dataagent.auth.HuaxiAuthContext;
import com.llmetor.dataagent.auth.service.HuaxiAuthService;
import com.llmetor.dataagent.common.R;
import com.llmetor.dataagent.dataagent.reviewrule.dto.AdoptSuggestionRequest;
import com.llmetor.dataagent.dataagent.reviewrule.dto.CategoryOption;
import com.llmetor.dataagent.dataagent.reviewrule.dto.CreateSuggestionRequest;
import com.llmetor.dataagent.dataagent.reviewrule.dto.EffectiveRuleBundle;
import com.llmetor.dataagent.dataagent.reviewrule.dto.GenericRuleConfig;
import com.llmetor.dataagent.dataagent.reviewrule.dto.ReviewRuleDetail;
import com.llmetor.dataagent.dataagent.reviewrule.dto.ReviewRuleListItem;
import com.llmetor.dataagent.dataagent.reviewrule.dto.ReviewRuleUpsertRequest;
import com.llmetor.dataagent.dataagent.reviewrule.dto.RulePublishRequest;
import com.llmetor.dataagent.dataagent.reviewrule.dto.RuleSuggestionView;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;

import java.util.List;
import java.util.Map;
import java.util.NoSuchElementException;
import java.util.function.Supplier;

/**
 * AI 预审规则管理 API（《规则管理》拆分方案）：
 * 特殊规则库 CRUD / 版本发布回退 / 通用底线规则 / 空缺默认策略 / 规则建议转正
 * / 面向预审引擎的生效规则包与版本映射。
 *
 * <p>鉴权口径：HuaxiAuthFilter 登录校验 + 服务端管理员角色校验（admin / super_admin），防普通用户越权篡改规则。
 */
@Slf4j
@RestController
@RequestMapping("/api/review/rules")
@RequiredArgsConstructor
public class ReviewRuleController {

    private final ReviewRuleService reviewRuleService;
    private final HuaxiAuthService huaxiAuthService;

    // ==================== 特殊规则库 ====================

    @GetMapping
    public R<List<ReviewRuleListItem>> list(@RequestParam(required = false) String q,
                                            @RequestParam(required = false) String status,
                                            @RequestParam(required = false) String vacantMode) {
        return call(() -> reviewRuleService.listRules(q, status, vacantMode));
    }

    @GetMapping("/categories")
    public R<List<CategoryOption>> categories(@RequestParam(required = false) String q) {
        return call(() -> reviewRuleService.listCategories(q));
    }

    @GetMapping("/{id}")
    public R<ReviewRuleDetail> detail(@PathVariable Long id) {
        return call(() -> reviewRuleService.getRule(id));
    }

    @PostMapping
    public R<ReviewRuleDetail> create(@RequestBody ReviewRuleUpsertRequest request) {
        return call(() -> reviewRuleService.createRule(request));
    }

    @PutMapping("/{id}")
    public R<ReviewRuleDetail> update(@PathVariable Long id,
                                      @RequestBody ReviewRuleUpsertRequest request) {
        return call(() -> reviewRuleService.updateRule(id, request));
    }

    @DeleteMapping("/{id}/draft")
    public R<ReviewRuleDetail> discardDraft(@PathVariable Long id) {
        return call(() -> reviewRuleService.discardDraft(id));
    }

    @PostMapping("/{id}/publish")
    public R<ReviewRuleDetail> publish(@PathVariable Long id,
                                       @RequestBody(required = false) RulePublishRequest request) {
        return call(() -> reviewRuleService.publishRule(id, request == null ? null : request.getNote()));
    }

    @PutMapping("/{id}/status")
    public R<ReviewRuleDetail> toggle(@PathVariable Long id, @RequestParam boolean enabled) {
        return call(() -> reviewRuleService.toggleRule(id, enabled));
    }

    @PostMapping("/{id}/versions/{version}/rollback")
    public R<ReviewRuleDetail> rollback(@PathVariable Long id, @PathVariable Integer version) {
        return call(() -> reviewRuleService.rollbackVersion(id, version));
    }

    @DeleteMapping("/{id}/versions/{version}")
    public R<ReviewRuleDetail> deleteVersion(@PathVariable Long id, @PathVariable Integer version) {
        return call(() -> reviewRuleService.deleteVersion(id, version));
    }

    @DeleteMapping("/{id}")
    public R<Boolean> delete(@PathVariable Long id) {
        return call(() -> reviewRuleService.deleteRule(id));
    }

    // ==================== 通用底线规则 / 空缺默认策略 ====================

    @GetMapping("/generic")
    public R<GenericRuleConfig> genericConfig() {
        return call(reviewRuleService::getGenericConfig);
    }

    @PutMapping("/generic")
    public R<GenericRuleConfig> saveGenericConfig(@RequestBody GenericRuleConfig request) {
        return call(() -> reviewRuleService.saveGenericConfig(request));
    }

    // ==================== 规则建议 ====================

    @GetMapping("/suggestions")
    public R<List<RuleSuggestionView>> suggestions(@RequestParam(required = false) String status) {
        return call(() -> reviewRuleService.listSuggestions(status));
    }

    @PostMapping("/suggestions")
    public R<RuleSuggestionView> createSuggestion(@RequestBody CreateSuggestionRequest request) {
        return call(() -> reviewRuleService.createSuggestion(request));
    }

    @PostMapping("/suggestions/{id}/adopt")
    public R<Map<String, Object>> adoptSuggestion(@PathVariable Long id,
                                                  @RequestBody(required = false) AdoptSuggestionRequest request) {
        return call(() -> reviewRuleService.adoptSuggestion(id, request));
    }

    @PostMapping("/suggestions/{id}/ignore")
    public R<RuleSuggestionView> ignoreSuggestion(@PathVariable Long id) {
        return call(() -> reviewRuleService.ignoreSuggestion(id));
    }

    // ==================== 预审引擎消费 ====================

    /** 三层规则包：通用底线 + 默认空缺口径 + 指定类别专属规则（codes 逗号分隔）。 */
    @GetMapping("/effective")
    public R<EffectiveRuleBundle> effective(@RequestParam(required = false) String codes) {
        return call(() -> reviewRuleService.effective(codes));
    }

    /** category_code → 生效版本号（预审缓存键 rule_version 的数据源）。 */
    @GetMapping("/version-map")
    public R<Map<String, Object>> versionMap() {
        return call(reviewRuleService::versionMap);
    }

    // ==================== 统一鉴权与异常转换 ====================

    private void requireAdmin() {
        Long userId = HuaxiAuthContext.getCurrentUserIdOrNull();
        if (userId == null) {
            throw new ResponseStatusException(HttpStatus.UNAUTHORIZED, "未登录或登录已过期");
        }
        if (!huaxiAuthService.isAdmin(userId)) {
            log.warn("[review-rule] 非管理员越权访问预审规则管理接口: userId={}", userId);
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, "无权操作，仅管理员可访问预审规则管理");
        }
    }

    private <T> R<T> call(Supplier<T> action) {
        requireAdmin();
        try {
            return R.ok(action.get());
        } catch (ResponseStatusException e) {
            throw e;
        } catch (NoSuchElementException e) {
            return R.notFound(e.getMessage());
        } catch (IllegalArgumentException e) {
            return R.paramError(e.getMessage());
        } catch (Exception e) {
            log.error("[review-rule] 接口处理失败: {}", e.getMessage(), e);
            return R.fail("操作失败: " + e.getMessage());
        }
    }
}
