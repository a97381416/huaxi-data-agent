package com.llmetor.dataagent.dataagent.review.rule;

/**
 * 规则只读读取接口（预审引擎与规则管理模块的解耦点）。
 *
 * <p>规则管理的 CRUD/发布由 {@code reviewrule.ReviewRuleService} 负责，预审引擎只依赖本接口做只读匹配；
 * 默认实现 {@link JdbcReviewRuleReader} 直读 {@code agentx_review_rule} 发布生效快照列
 * （与规则管理模块约定的只读契约），未来可直接替换 Bean 而不影响匹配链路。</p>
 *
 * <p>契约红线（对齐规则管理模块「生效」语义）：</p>
 * <ul>
 *   <li>仅 status = ENABLED 且 active_version IS NOT NULL 的已发布规则可见；</li>
 *   <li>版本号以 active_version 为准（与 ReviewRuleService.versionMap() 同口径）；</li>
 *   <li>未发布草稿（draft_config）与已停用（DISABLED）一律不可见。</li>
 * </ul>
 */
public interface ReviewRuleReader {

    /** L1：按文件类别编码精确查找已发布规则（编码与华西 doc_file_category.code 对齐） */
    ReviewRuleSnapshot findEnabledByCategoryCode(String categoryCode);

    /** L2：按文件类别名称精确兜底查找已发布规则（仅 category_code 为空的自定义条目使用） */
    ReviewRuleSnapshot findEnabledByCategoryName(String categoryName);

    /**
     * category_code → 生效版本号映射（与规则管理 ReviewRuleService.versionMap() 同口径，
     * 未配置/未发布的编码不在 Map 中，调用方按 0=通用底线处理）。轮询器计算 rule_bundle_hash 用。
     */
    java.util.Map<String, Integer> findEnabledVersionMap();

    /**
     * 全局底线配置（启用的 G1~G5 编号 + 默认空缺口径，读 agentx_review_rule_global）。
     * 读不到（表未建/行缺失/异常）返回 null，由调用方回退代码内置默认。
     */
    GlobalBaselineConfig findGlobalBaseline();
}
