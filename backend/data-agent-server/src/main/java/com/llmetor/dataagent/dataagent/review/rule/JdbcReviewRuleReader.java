package com.llmetor.dataagent.dataagent.review.rule;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.extern.slf4j.Slf4j;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

import javax.sql.DataSource;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * {@link ReviewRuleReader} 默认实现：只读直查规则管理模块的表（P1 全局作用域）。
 *
 * <p>与规则管理模块（reviewrule.ReviewRuleService）对齐的口径：</p>
 * <ul>
 *   <li>「生效」= status='ENABLED' 且 active_version 非空；版本号取 active_version
 *       （与其 versionMap() 同口径）；生效快照列（check_points/seal_config/vacant_config）
 *       由其发布/回退时同步刷新，本类只读不写；</li>
 *   <li>全局底线与默认空缺口径读 agentx_review_rule_global(id=1)，行缺失时由调用方回退内置默认。</li>
 * </ul>
 *
 * <p>只读 SELECT，零写操作。查库失败时返回 null/空 Map（平滑降级到 L3 通用底线），
 * 绝不因规则库异常阻断轮询队列。</p>
 */
@Slf4j
@Component
public class JdbcReviewRuleReader implements ReviewRuleReader {

    private static final ObjectMapper JSON = new ObjectMapper();

    private static final String BASE_QUERY =
            "SELECT id, category_code, category_name, scope_type, scope_value, active_version AS rule_version, "
                    + "check_points, seal_config, vacant_config FROM agentx_review_rule";

    /** 与 ReviewRuleService.versionMap() 完全同口径 */
    private static final String VERSION_MAP_SQL =
            "SELECT category_code, active_version FROM agentx_review_rule "
                    + "WHERE status = 'ENABLED' AND active_version IS NOT NULL "
                    + "AND scope_type = 'GLOBAL' AND scope_value = '*'";

    private final JdbcTemplate jdbc;

    public JdbcReviewRuleReader(DataSource dataSource) {
        this.jdbc = new JdbcTemplate(dataSource);
    }

    @Override
    public ReviewRuleSnapshot findEnabledByCategoryCode(String categoryCode) {
        return queryOne(BASE_QUERY
                + " WHERE category_code = ? AND status = 'ENABLED' AND active_version IS NOT NULL"
                + " AND scope_type = 'GLOBAL' AND scope_value = '*'"
                + " ORDER BY active_version DESC LIMIT 1", categoryCode);
    }

    @Override
    public ReviewRuleSnapshot findEnabledByCategoryName(String categoryName) {
        return queryOne(BASE_QUERY
                + " WHERE category_name = ? AND status = 'ENABLED' AND active_version IS NOT NULL"
                + " AND scope_type = 'GLOBAL' AND scope_value = '*'"
                + " ORDER BY active_version DESC LIMIT 1", categoryName);
    }

    @Override
    public Map<String, Integer> findEnabledVersionMap() {
        try {
            Map<String, Integer> versions = new LinkedHashMap<>();
            jdbc.query(VERSION_MAP_SQL, rs -> {
                versions.put(rs.getString("category_code"), rs.getInt("active_version"));
            });
            return versions;
        } catch (Exception e) {
            log.error("[precheck] 读取规则版本映射失败（按全 0 处理，本轮回退通用底线）", e);
            return Map.of();
        }
    }

    @Override
    public GlobalBaselineConfig findGlobalBaseline() {
        try {
            List<GlobalBaselineConfig> rows = jdbc.query(
                    "SELECT generic_rules, default_vacant_mode FROM agentx_review_rule_global WHERE id = 1",
                    (rs, i) -> parseBaseline(rs.getString("generic_rules"),
                            rs.getString("default_vacant_mode")));
            return rows.isEmpty() ? null : rows.get(0);
        } catch (Exception e) {
            log.warn("[precheck] 读取全局底线配置失败（回退内置 G1~G5 默认）：{}", e.getMessage());
            return null;
        }
    }

    /** 解析 generic_rules JSON（code/name/desc/channel/level/locked/enabled），仅保留 enabled 项 */
    private GlobalBaselineConfig parseBaseline(String genericRulesJson, String defaultVacantMode) {
        List<String> enabledCodes = new ArrayList<>();
        try {
            JsonNode array = JSON.readTree(genericRulesJson == null ? "[]" : genericRulesJson);
            for (JsonNode node : array) {
                if (node.path("enabled").asBoolean(false) && node.hasNonNull("code")) {
                    enabledCodes.add(node.get("code").asText());
                }
            }
        } catch (Exception e) {
            log.warn("[precheck] 解析 generic_rules 失败（回退内置默认）：{}", e.getMessage());
            return null;
        }
        String mode = defaultVacantMode == null || defaultVacantMode.isBlank()
                ? GenericBaselineRules.DEFAULT_VACANT_MODE : defaultVacantMode.trim();
        return new GlobalBaselineConfig(List.copyOf(enabledCodes), mode);
    }

    private ReviewRuleSnapshot queryOne(String sql, Object param) {
        try {
            List<ReviewRuleSnapshot> rows = jdbc.query(sql, (rs, i) -> new ReviewRuleSnapshot(
                            rs.getLong("id"),
                            rs.getString("category_code"),
                            rs.getString("category_name"),
                            rs.getString("scope_type"),
                            rs.getString("scope_value"),
                            rs.getInt("rule_version"),
                            rs.getString("check_points"),
                            rs.getString("seal_config"),
                            rs.getString("vacant_config")),
                    param);
            return rows.isEmpty() ? null : rows.get(0);
        } catch (Exception e) {
            log.error("[precheck] 读取规则快照失败（降级通用底线） param={}", param, e);
            return null;
        }
    }
}
