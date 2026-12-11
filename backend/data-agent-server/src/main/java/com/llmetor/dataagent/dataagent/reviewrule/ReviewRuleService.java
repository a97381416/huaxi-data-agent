package com.llmetor.dataagent.dataagent.reviewrule;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.llmetor.dataagent.auth.HuaxiAuthContext;
import com.llmetor.dataagent.dataagent.reviewrule.dto.AdoptSuggestionRequest;
import com.llmetor.dataagent.dataagent.reviewrule.dto.CategoryOption;
import com.llmetor.dataagent.dataagent.reviewrule.dto.CreateSuggestionRequest;
import com.llmetor.dataagent.dataagent.reviewrule.dto.EffectiveRuleBundle;
import com.llmetor.dataagent.dataagent.reviewrule.dto.EffectiveRuleView;
import com.llmetor.dataagent.dataagent.reviewrule.dto.GenericRule;
import com.llmetor.dataagent.dataagent.reviewrule.dto.GenericRuleConfig;
import com.llmetor.dataagent.dataagent.reviewrule.dto.ReviewRuleConfig;
import com.llmetor.dataagent.dataagent.reviewrule.dto.ReviewRuleDetail;
import com.llmetor.dataagent.dataagent.reviewrule.dto.ReviewRuleListItem;
import com.llmetor.dataagent.dataagent.reviewrule.dto.ReviewRuleUpsertRequest;
import com.llmetor.dataagent.dataagent.reviewrule.dto.ReviewRuleVersionView;
import com.llmetor.dataagent.dataagent.reviewrule.dto.RuleSuggestionView;
import lombok.extern.slf4j.Slf4j;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.support.GeneratedKeyHolder;
import org.springframework.jdbc.support.KeyHolder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import javax.sql.DataSource;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.sql.Timestamp;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.NoSuchElementException;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * AI 预审规则管理服务（《规则管理》拆分方案 P1 + P2 建议转正）。
 *
 * <p>职责：
 * <ul>
 *   <li>agentx_review_rule / _version / _suggestion / _global 四张表的幂等建表与默认数据；</li>
 *   <li>文件类别专属规则草稿保存 → 直接发布新版本 → 回退/删除历史版本；</li>
 *   <li>第一层 G1~G5 通用底线规则与全局空缺兜底策略维护；</li>
 *   <li>历史高频驳回建议的查询、一键加入规则草稿、忽略；</li>
 *   <li>面向预审引擎的生效规则包 / category_code→rule_version 版本映射。</li>
 * </ul>
 *
 * <p>版本与缓存联动：发布后 active_version 自增；预审缓存键
 * {@code (entry_id, file_md5, rule_version)} 中的 rule_version 取本服务
 * {@link #versionMap()} 或 {@link #effective(String)} 的返回值，版本一变缓存自然失效。
 *
 * <p>DDL 与 sql/review/V10__review_rule_management.sql 同构（启动幂等执行，脚本供 DBA 审核）。
 */
@Slf4j
@Service
public class ReviewRuleService {

    private static final Set<String> LEVELS = Set.of("RED", "YELLOW");
    private static final Set<String> PAGE_HINTS = Set.of(
            "FIRST_AND_LAST_2", "LAST_2", "FIRST_AND_LAST_1", "CUSTOM");
    private static final Set<String> VACANT_MODES = Set.of("FORBID", "CONDITIONAL", "ALLOW");
    private static final Set<String> GENERIC_CODES = Set.of("G1", "G2", "G3", "G4", "G5");
    private static final Pattern CODE_PATTERN = Pattern.compile("^[A-Za-z0-9._-]{2,64}$");
    private static final TypeReference<List<GenericRule>> GENERIC_LIST_TYPE = new TypeReference<>() {
    };
    private static final TypeReference<List<String>> STRING_LIST_TYPE = new TypeReference<>() {
    };

    private final JdbcTemplate jdbc;
    private final ObjectMapper mapper;
    private final boolean postgres;
    private final String jsonCast;

    public ReviewRuleService(DataSource dataSource, ObjectMapper mapper) {
        this.jdbc = new JdbcTemplate(dataSource);
        this.mapper = mapper;
        this.postgres = detectPostgres(dataSource);
        this.jsonCast = this.postgres ? "::jsonb" : "";
        ensureSchema();
    }

    // ==================== 建表与默认数据 ====================

    /** 幂等建表（与 sql/review/V10__review_rule_management.sql 同构） */
    public void ensureSchema() {
        String jsonType = postgres ? "JSONB" : "TEXT";
        jdbc.execute("""
                CREATE TABLE IF NOT EXISTS agentx_review_rule (
                  id             BIGSERIAL PRIMARY KEY,
                  category_code  VARCHAR(64)  NOT NULL,
                  category_name  VARCHAR(128) NOT NULL,
                  scope_type     VARCHAR(32)  NOT NULL DEFAULT 'GLOBAL',
                  scope_value    VARCHAR(64)  NOT NULL DEFAULT '*',
                  status         VARCHAR(16)  NOT NULL DEFAULT 'DISABLED',
                  active_version INT,
                  latest_version INT          NOT NULL DEFAULT 0,
                  draft_config   %s,
                  -- 发布生效快照：预审引擎只读本组列（见 review.rule.JdbcReviewRuleReader），
                  -- 每次发布/回退由服务层与 active_version 同步刷新；草稿不写入。
                  rule_version   INT          NOT NULL DEFAULT 0,
                  check_points   %s,
                  seal_config    %s,
                  vacant_config  %s,
                  created_by     VARCHAR(64),
                  created_at     TIMESTAMP    NOT NULL DEFAULT NOW(),
                  updated_by     VARCHAR(64),
                  updated_at     TIMESTAMP    NOT NULL DEFAULT NOW()
                )
                """.formatted(jsonType, jsonType, jsonType, jsonType));
        // 已存在旧表时幂等补列（对齐预审引擎 ReviewRuleSnapshot 只读契约 + 版本单调递增列）
        jdbc.execute("ALTER TABLE agentx_review_rule ADD COLUMN IF NOT EXISTS latest_version INT NOT NULL DEFAULT 0");
        jdbc.execute("ALTER TABLE agentx_review_rule ADD COLUMN IF NOT EXISTS rule_version INT NOT NULL DEFAULT 0");
        jdbc.execute("ALTER TABLE agentx_review_rule ADD COLUMN IF NOT EXISTS check_points " + jsonType);
        jdbc.execute("ALTER TABLE agentx_review_rule ADD COLUMN IF NOT EXISTS seal_config " + jsonType);
        jdbc.execute("ALTER TABLE agentx_review_rule ADD COLUMN IF NOT EXISTS vacant_config " + jsonType);
        jdbc.execute("CREATE UNIQUE INDEX IF NOT EXISTS uk_agentx_review_rule_code_scope "
                + "ON agentx_review_rule (category_code, scope_type, scope_value)");
        jdbc.execute("CREATE INDEX IF NOT EXISTS idx_agentx_review_rule_status "
                + "ON agentx_review_rule (status, updated_at DESC)");

        jdbc.execute("""
                CREATE TABLE IF NOT EXISTS agentx_review_rule_version (
                  id           BIGSERIAL PRIMARY KEY,
                  rule_id      BIGINT       NOT NULL,
                  version      INT          NOT NULL,
                  config_json  %s           NOT NULL,
                  publish_note VARCHAR(500) NOT NULL DEFAULT '',
                  published_by VARCHAR(64),
                  published_at TIMESTAMP    NOT NULL DEFAULT NOW()
                )
                """.formatted(jsonType));
        jdbc.execute("CREATE UNIQUE INDEX IF NOT EXISTS uk_agentx_review_rule_version "
                + "ON agentx_review_rule_version (rule_id, version)");

        // 历史库升级后回填 latest_version（必须在 version 表已创建之后执行）
        jdbc.execute("UPDATE agentx_review_rule SET latest_version = COALESCE(active_version, 0) "
                + "WHERE latest_version = 0 AND active_version IS NOT NULL");
        jdbc.execute("UPDATE agentx_review_rule r "
                + "SET latest_version = (SELECT MAX(v.version) FROM agentx_review_rule_version v WHERE v.rule_id = r.id) "
                + "WHERE EXISTS (SELECT 1 FROM agentx_review_rule_version v "
                + "WHERE v.rule_id = r.id AND v.version > r.latest_version)");

        jdbc.execute("""
                CREATE TABLE IF NOT EXISTS agentx_review_rule_suggestion (
                  id               BIGSERIAL PRIMARY KEY,
                  category_code    VARCHAR(64),
                  category_name    VARCHAR(128) NOT NULL,
                  pattern_summary  VARCHAR(256) NOT NULL,
                  suggested_point  %s           NOT NULL,
                  hit_count        INT          NOT NULL DEFAULT 0,
                  sample_audit_ids %s,
                  status           VARCHAR(16)  NOT NULL DEFAULT 'PENDING',
                  created_at       TIMESTAMP    NOT NULL DEFAULT NOW(),
                  handled_by       VARCHAR(64),
                  handled_at       TIMESTAMP
                )
                """.formatted(jsonType, jsonType));
        jdbc.execute("CREATE INDEX IF NOT EXISTS idx_agentx_review_rule_suggestion_status "
                + "ON agentx_review_rule_suggestion (status, created_at DESC)");

        jdbc.execute("""
                CREATE TABLE IF NOT EXISTS agentx_review_rule_global (
                  id                  INT          PRIMARY KEY,
                  generic_rules       %s           NOT NULL,
                  default_vacant_mode VARCHAR(16)  NOT NULL DEFAULT 'CONDITIONAL',
                  updated_by          VARCHAR(64),
                  updated_at          TIMESTAMP    NOT NULL DEFAULT NOW()
                )
                """.formatted(jsonType));

        seedGlobalIfMissing();
    }

    private void seedGlobalIfMissing() {
        try {
            Integer count = jdbc.queryForObject(
                    "SELECT COUNT(*) FROM agentx_review_rule_global WHERE id = 1", Integer.class);
            if (count != null && count > 0) {
                return;
            }
            String json = toJson(defaultGenericRules());
            jdbc.update("""
                    INSERT INTO agentx_review_rule_global
                        (id, generic_rules, default_vacant_mode, updated_by, updated_at)
                    VALUES (1, ?%s, 'CONDITIONAL', 'system', NOW())
                    ON CONFLICT (id) DO NOTHING
                    """.formatted(jsonCast), json);
        } catch (Exception e) {
            log.warn("[review-rule] 通用规则默认配置初始化失败（不影响建表）: {}", e.getMessage());
        }
    }

    // ==================== 规则列表 / 详情 ====================

    /**
     * 规则列表（服务端筛选；与原型一致：q 匹配编码/名称，状态与空缺策略均为展示口径）。
     */
    public List<ReviewRuleListItem> listRules(String q, String status, String vacantMode) {
        String keyword = q == null ? "" : q.trim().toLowerCase(Locale.ROOT);
        String statusFilter = status == null ? "ALL" : status.trim().toUpperCase(Locale.ROOT);
        String vacantFilter = vacantMode == null ? "ALL" : vacantMode.trim().toUpperCase(Locale.ROOT);

        List<ReviewRuleListItem> rows = jdbc.query("""
                SELECT r.id, r.category_code, r.category_name, r.scope_type, r.scope_value,
                       r.status, r.active_version, r.latest_version, r.draft_config,
                       r.created_at, r.updated_at, r.updated_by,
                       av.config_json AS active_config_json,
                       COALESCE(u.nickname, r.updated_by) AS updated_by_name,
                       (SELECT COUNT(*) FROM agentx_review_rule_version v2 WHERE v2.rule_id = r.id) AS version_count,
                       CASE
                         WHEN COALESCE(r.latest_version, 0) >= COALESCE((SELECT MAX(v3.version)
                                FROM agentx_review_rule_version v3 WHERE v3.rule_id = r.id), 0)
                         THEN COALESCE(r.latest_version, 0)
                         ELSE COALESCE((SELECT MAX(v3.version)
                                FROM agentx_review_rule_version v3 WHERE v3.rule_id = r.id), 0)
                       END AS max_version
                FROM agentx_review_rule r
                LEFT JOIN agentx_review_rule_version av
                       ON av.rule_id = r.id AND av.version = r.active_version
                LEFT JOIN system_users u ON u.id::text = r.updated_by AND u.deleted = 0
                WHERE r.scope_type = 'GLOBAL' AND r.scope_value = '*'
                ORDER BY r.updated_at DESC, r.id DESC
                """, (rs, i) -> mapListItem(rs));

        return rows.stream().filter(r -> {
            if (!keyword.isEmpty()
                    && !containsIgnoreCase(r.getCategoryName(), keyword)
                    && !containsIgnoreCase(r.getCategoryCode(), keyword)) {
                return false;
            }
            if ("ENABLED".equals(statusFilter)
                    && !("ENABLED".equals(r.getStatus()) && r.getActiveVersion() != null)) {
                return false;
            }
            if ("DISABLED".equals(statusFilter)
                    && !("DISABLED".equals(r.getStatus()) && r.getActiveVersion() != null)) {
                return false;
            }
            if ("HAS_DRAFT".equals(statusFilter) && !Boolean.TRUE.equals(r.getHasDraft())) {
                return false;
            }
            return "ALL".equals(vacantFilter) || vacantFilter.equals(r.getVacantMode());
        }).toList();
    }

    public ReviewRuleDetail getRule(Long id) {
        return detail(requireRule(id));
    }

    // ==================== 规则 CRUD / 发布 / 版本 ====================

    /** 新建规则：只落草稿，发布动作单独调用（原型「保存草稿」）。 */
    @Transactional
    public ReviewRuleDetail createRule(ReviewRuleUpsertRequest request) {
        if (request == null) {
            throw new IllegalArgumentException("请求体不能为空");
        }
        String code = normalizeCode(request.getCategoryCode());
        String name = normalizeName(request.getCategoryName());
        String scopeType = blankToDefault(request.getScopeType(), "GLOBAL");
        String scopeValue = blankToDefault(request.getScopeValue(), "*");
        ReviewRuleConfig config = normalizeConfig(request.getConfig());

        Integer dup = jdbc.queryForObject("""
                SELECT COUNT(*) FROM agentx_review_rule
                WHERE category_code = ? AND scope_type = ? AND scope_value = ?
                """, Integer.class, code, scopeType, scopeValue);
        if (dup != null && dup > 0) {
            throw new IllegalArgumentException("文件类别编码 " + code + " 已存在，请直接编辑对应规则");
        }

        String actor = currentActor();
        Long id;
        try {
            id = insertRuleAndReturnId(code, name, scopeType, scopeValue, toJson(config), actor);
        } catch (DuplicateKeyException e) {
            throw new IllegalArgumentException("文件类别编码 " + code + " 已存在，请直接编辑对应规则", e);
        }
        log.info("[review-rule] 新建规则: id={}, code={}, by={}", id, code, actor);
        return detail(requireRule(id));
    }

    /** 保存草稿（不改变线上生效版本）。 */
    @Transactional
    public ReviewRuleDetail updateRule(Long id, ReviewRuleUpsertRequest request) {
        lockRule(id);
        RuleRow row = requireRule(id);
        if (request == null) {
            throw new IllegalArgumentException("请求体不能为空");
        }
        String name = normalizeName(request.getCategoryName());
        ReviewRuleConfig config = normalizeConfig(request.getConfig());
        String actor = currentActor();

        jdbc.update("""
                UPDATE agentx_review_rule
                   SET category_name = ?, draft_config = ?%s,
                       updated_by = ?, updated_at = NOW()
                 WHERE id = ?
                """.formatted(jsonCast), name, toJson(config), actor, row.id());
        log.info("[review-rule] 保存草稿: id={}, code={}, by={}", row.id(), row.categoryCode(), actor);
        return detail(requireRule(id));
    }

    /** 直接将草稿发布为下一个版本，发布即生效（P1 免审批）。 */
    @Transactional
    public ReviewRuleDetail publishRule(Long id, String note) {
        lockRule(id);
        RuleRow row = requireRule(id);
        if (row.draftConfigJson() == null || row.draftConfigJson().isBlank()) {
            throw new IllegalArgumentException("当前没有待发布的草稿");
        }
        int nextVersion = nextVersion(row);
        String publishNote = truncate(blankToDefault(note, row.activeVersion() == null
                ? "初始化规则并发布" : "更新规则至 v" + nextVersion), 500);
        String actor = currentActor();
        ReviewRuleConfig published = parseConfig(row.draftConfigJson());

        jdbc.update("""
                INSERT INTO agentx_review_rule_version
                    (rule_id, version, config_json, publish_note, published_by, published_at)
                VALUES (?, ?, ?%s, ?, ?, NOW())
                """.formatted(jsonCast), row.id(), nextVersion, row.draftConfigJson(), publishNote, actor);

        String newStatus = row.activeVersion() == null ? "ENABLED" : row.status();
        // 同步刷新生效快照列与 latest_version：版本号单调递增，删除历史版本绝不复号（防缓存误命中）
        jdbc.update("""
                UPDATE agentx_review_rule
                   SET active_version = ?, latest_version = ?, rule_version = ?,
                       check_points = ?%s, seal_config = ?%s, vacant_config = ?%s,
                       draft_config = NULL, status = ?,
                       updated_by = ?, updated_at = NOW()
                 WHERE id = ?
                """.formatted(jsonCast, jsonCast, jsonCast), nextVersion, nextVersion, nextVersion,
                toJson(published.getCheckPoints()), toJson(published.getSeal()), toJson(published.getVacant()),
                newStatus, actor, row.id());
        log.info("[review-rule] 发布规则: id={}, code={}, v{}, by={}",
                row.id(), row.categoryCode(), nextVersion, actor);
        return detail(requireRule(id));
    }

    /** 放弃未发布草稿（不影响线上生效版本）。 */
    @Transactional
    public ReviewRuleDetail discardDraft(Long id) {
        lockRule(id);
        RuleRow row = requireRule(id);
        jdbc.update("""
                UPDATE agentx_review_rule
                   SET draft_config = NULL, updated_by = ?, updated_at = NOW()
                 WHERE id = ?
                """, currentActor(), row.id());
        log.info("[review-rule] 放弃草稿: id={}, code={}", row.id(), row.categoryCode());
        return detail(requireRule(id));
    }

    /** 回退线上生效版本；未发布草稿保留。 */
    @Transactional
    public ReviewRuleDetail rollbackVersion(Long id, Integer version) {
        lockRule(id);
        RuleRow row = requireRule(id);
        if (version == null) {
            throw new IllegalArgumentException("缺少目标版本号");
        }
        List<String> targetConfigs = jdbc.queryForList(
                "SELECT config_json FROM agentx_review_rule_version WHERE rule_id = ? AND version = ?",
                String.class, row.id(), version);
        if (targetConfigs.isEmpty()) {
            throw new IllegalArgumentException("版本 v" + version + " 不存在");
        }
        ReviewRuleConfig target = parseConfig(targetConfigs.get(0));
        String actor = currentActor();
        // 回退同样刷新预审引擎直读的生效快照列
        jdbc.update("""
                UPDATE agentx_review_rule
                   SET active_version = ?, rule_version = ?,
                       check_points = ?%s, seal_config = ?%s, vacant_config = ?%s,
                       updated_by = ?, updated_at = NOW()
                 WHERE id = ?
                """.formatted(jsonCast, jsonCast, jsonCast), version, version,
                toJson(target.getCheckPoints()), toJson(target.getSeal()), toJson(target.getVacant()),
                actor, row.id());
        log.info("[review-rule] 回退版本: id={}, code={}, -> v{}, by={}",
                row.id(), row.categoryCode(), version, actor);
        return detail(requireRule(id));
    }

    /** 删除历史版本（当前生效版本不可删）。 */
    @Transactional
    public ReviewRuleDetail deleteVersion(Long id, Integer version) {
        lockRule(id);
        RuleRow row = requireRule(id);
        if (version == null) {
            throw new IllegalArgumentException("缺少目标版本号");
        }
        if (row.activeVersion() != null && row.activeVersion().equals(version)) {
            throw new IllegalArgumentException("当前生效版本不可删除，请先回退至其他版本");
        }
        int deleted = jdbc.update(
                "DELETE FROM agentx_review_rule_version WHERE rule_id = ? AND version = ?",
                row.id(), version);
        if (deleted == 0) {
            throw new IllegalArgumentException("版本 v" + version + " 不存在");
        }
        jdbc.update("UPDATE agentx_review_rule SET updated_by = ?, updated_at = NOW() WHERE id = ?",
                currentActor(), row.id());
        log.info("[review-rule] 删除历史版本: id={}, code={}, v={}", row.id(), row.categoryCode(), version);
        return detail(requireRule(id));
    }

    @Transactional
    public boolean deleteRule(Long id) {
        lockRule(id);
        RuleRow row = requireRule(id);
        jdbc.update("DELETE FROM agentx_review_rule_version WHERE rule_id = ?", row.id());
        jdbc.update("DELETE FROM agentx_review_rule WHERE id = ?", row.id());
        log.info("[review-rule] 删除规则: id={}, code={}", row.id(), row.categoryCode());
        return true;
    }

    /** 启用 / 停用（停用后预审自动降级走通用底线规则）。 */
    @Transactional
    public ReviewRuleDetail toggleRule(Long id, boolean enabled) {
        lockRule(id);
        RuleRow row = requireRule(id);
        if (enabled && row.activeVersion() == null) {
            throw new IllegalArgumentException("规则尚未发布版本，请先发布后再启用");
        }
        jdbc.update("""
                UPDATE agentx_review_rule
                   SET status = ?, updated_by = ?, updated_at = NOW()
                 WHERE id = ?
                """, enabled ? "ENABLED" : "DISABLED", currentActor(), row.id());
        log.info("[review-rule] {}规则: id={}, code={}", enabled ? "启用" : "停用",
                row.id(), row.categoryCode());
        return detail(requireRule(id));
    }

    // ==================== 文件类别下拉 ====================

    /** 华西文件类别选项（doc_file_category，编码作为规则主匹配键）。 */
    public List<CategoryOption> listCategories(String keyword) {
        String q = keyword == null ? "" : keyword.trim();
        if (q.isEmpty()) {
            return jdbc.query("""
                    SELECT code, name FROM doc_file_category
                    WHERE deleted = 0 AND status = 1 AND code IS NOT NULL AND code <> ''
                    ORDER BY name ASC
                    LIMIT 300
                    """, (rs, i) -> new CategoryOption(rs.getString("code"), rs.getString("name")));
        }
        String like = "%" + q + "%";
        return jdbc.query("""
                SELECT code, name FROM doc_file_category
                WHERE deleted = 0 AND status = 1 AND code IS NOT NULL AND code <> ''
                  AND (code ILIKE ? OR name ILIKE ?)
                ORDER BY name ASC
                LIMIT 300
                """, (rs, i) -> new CategoryOption(rs.getString("code"), rs.getString("name")), like, like);
    }

    // ==================== 通用底线规则 / 空缺默认策略 ====================

    public GenericRuleConfig getGenericConfig() {
        List<GenericRuleConfig> rows = jdbc.query("""
                SELECT generic_rules, default_vacant_mode, updated_by, updated_at
                FROM agentx_review_rule_global WHERE id = 1
                """, (rs, i) -> {
            GenericRuleConfig cfg = new GenericRuleConfig();
            cfg.setGenericRules(parseGenericRules(rs.getString("generic_rules")));
            cfg.setDefaultVacantMode(normalizeVacantMode(rs.getString("default_vacant_mode")));
            cfg.setUpdatedBy(rs.getString("updated_by"));
            cfg.setUpdatedAt(toLocalDateTime(rs.getTimestamp("updated_at")));
            return cfg;
        });
        if (rows.isEmpty()) {
            GenericRuleConfig cfg = new GenericRuleConfig();
            cfg.setGenericRules(defaultGenericRules());
            cfg.setDefaultVacantMode("CONDITIONAL");
            return cfg;
        }
        return rows.get(0);
    }

    @Transactional
    public GenericRuleConfig saveGenericConfig(GenericRuleConfig request) {
        if (request == null) {
            throw new IllegalArgumentException("请求体不能为空");
        }
        Map<String, GenericRule> incoming = new LinkedHashMap<>();
        if (request.getGenericRules() != null) {
            for (GenericRule rule : request.getGenericRules()) {
                if (rule != null && rule.getCode() != null) {
                    incoming.put(rule.getCode().trim().toUpperCase(Locale.ROOT), rule);
                }
            }
        }
        if (!incoming.isEmpty() && incoming.keySet().stream().anyMatch(c -> !GENERIC_CODES.contains(c))) {
            throw new IllegalArgumentException("通用底线规则编号仅支持 G1~G5");
        }

        List<GenericRule> merged = new ArrayList<>();
        for (GenericRule base : defaultGenericRules()) {
            GenericRule rule = incoming.getOrDefault(base.getCode(), base);
            rule.setCode(base.getCode());
            rule.setName(blankToDefault(rule.getName(), base.getName()));
            rule.setDesc(blankToDefault(rule.getDesc(), base.getDesc()));
            rule.setChannel(blankToDefault(rule.getChannel(), base.getChannel()));
            rule.setLevel(LEVELS.contains(rule.getLevel()) ? rule.getLevel() : base.getLevel());
            rule.setLocked("G1".equals(base.getCode()));
            if (rule.getEnabled() == null) {
                rule.setEnabled(base.getEnabled());
            }
            if ("G1".equals(base.getCode())) {
                rule.setEnabled(Boolean.TRUE);
            }
            merged.add(rule);
        }

        String mode = normalizeVacantMode(request.getDefaultVacantMode());
        String actor = currentActor();
        jdbc.update("""
                INSERT INTO agentx_review_rule_global
                    (id, generic_rules, default_vacant_mode, updated_by, updated_at)
                VALUES (1, ?%s, ?, ?, NOW())
                ON CONFLICT (id) DO UPDATE SET
                    generic_rules = EXCLUDED.generic_rules,
                    default_vacant_mode = EXCLUDED.default_vacant_mode,
                    updated_by = EXCLUDED.updated_by,
                    updated_at = NOW()
                """.formatted(jsonCast), toJson(merged), mode, actor);
        log.info("[review-rule] 保存通用规则配置: defaultVacantMode={}, by={}", mode, actor);
        return getGenericConfig();
    }

    // ==================== 历史驳回建议 ====================

    public List<RuleSuggestionView> listSuggestions(String status) {
        String filter = status == null ? "" : status.trim().toUpperCase(Locale.ROOT);
        return jdbc.query("""
                SELECT id, category_code, category_name, pattern_summary, suggested_point,
                       hit_count, sample_audit_ids, status, created_at, handled_by, handled_at
                FROM agentx_review_rule_suggestion
                ORDER BY CASE status WHEN 'PENDING' THEN 0 ELSE 1 END, created_at DESC, id DESC
                """, (rs, i) -> mapSuggestion(rs))
                .stream()
                .filter(s -> filter.isEmpty() || "ALL".equals(filter) || filter.equals(s.getStatus()))
                .toList();
    }

    /** 供定时聚类任务 / 人工补录写入待采纳建议。 */
    @Transactional
    public RuleSuggestionView createSuggestion(CreateSuggestionRequest request) {
        if (request == null) {
            throw new IllegalArgumentException("请求体不能为空");
        }
        String name = normalizeName(request.getCategoryName());
        String summary = truncate(blankToDefault(request.getPatternSummary(),
                request.getSuggestedPoint() == null ? "" : request.getSuggestedPoint().getText()), 256);
        if (summary.isBlank()) {
            throw new IllegalArgumentException("请填写高频驳回要点摘要");
        }
        ReviewRuleConfig.CheckPoint point = normalizeCheckPoint(request.getSuggestedPoint());
        String code = request.getCategoryCode() == null || request.getCategoryCode().isBlank()
                ? null : normalizeCode(request.getCategoryCode());
        int hitCount = request.getHitCount() == null ? 1 : Math.max(0, request.getHitCount());
        List<String> samples = request.getSampleAuditIds() == null
                ? List.of() : request.getSampleAuditIds();

        KeyHolder keyHolder = new GeneratedKeyHolder();
        jdbc.update(con -> {
            PreparedStatement ps = con.prepareStatement("""
                    INSERT INTO agentx_review_rule_suggestion
                        (category_code, category_name, pattern_summary, suggested_point,
                         hit_count, sample_audit_ids, status)
                    VALUES (?, ?, ?, ?%s, ?, ?%s, 'PENDING')
                    """.formatted(jsonCast, jsonCast), Statement.RETURN_GENERATED_KEYS);
            ps.setString(1, code);
            ps.setString(2, name);
            ps.setString(3, summary);
            ps.setString(4, toJson(point));
            ps.setInt(5, hitCount);
            ps.setString(6, toJson(samples));
            return ps;
        }, keyHolder);
        Long id = extractGeneratedId(keyHolder);
        log.info("[review-rule] 写入规则建议: id={}, category={}, hits={}", id, name, hitCount);
        return listSuggestions("ALL").stream()
                .filter(s -> id.equals(s.getId()))
                .findFirst()
                .orElseThrow(() -> new NoSuchElementException("规则建议不存在: " + id));
    }

    /**
     * 一键转正：把建议要点追加到目标规则的未发布草稿（不直接发布，管理员确认后手动发布）。
     */
    @Transactional
    public Map<String, Object> adoptSuggestion(Long suggestionId, AdoptSuggestionRequest request) {
        SuggestionRow suggestion = requirePendingSuggestion(suggestionId);
        AdoptSuggestionRequest req = request == null ? new AdoptSuggestionRequest() : request;

        Long ruleId = req.getRuleId();
        RuleRow rule = null;
        String code = firstNonBlank(req.getCategoryCode(), suggestion.categoryCode());
        String name = firstNonBlank(req.getCategoryName(), suggestion.categoryName());

        if (ruleId != null) {
            lockRule(ruleId);
            rule = requireRule(ruleId);
        } else if (code != null && !code.isBlank()) {
            List<Long> ids = jdbc.queryForList("""
                    SELECT id FROM agentx_review_rule
                    WHERE category_code = ? AND scope_type = 'GLOBAL' AND scope_value = '*'
                    """, Long.class, code);
            if (!ids.isEmpty()) {
                lockRule(ids.get(0));
                rule = requireRule(ids.get(0));
                ruleId = rule.id();
            }
        }

        ReviewRuleConfig.CheckPoint point = new ReviewRuleConfig.CheckPoint();
        point.setText(firstNonBlank(req.getText(),
                suggestion.suggestedPoint() == null ? null : suggestion.suggestedPoint().getText()));
        point.setLevel(firstNonBlank(req.getLevel(),
                suggestion.suggestedPoint() == null ? null : suggestion.suggestedPoint().getLevel()));
        point.setNeedPage(req.getNeedPage() != null ? req.getNeedPage()
                : suggestion.suggestedPoint() == null ? Boolean.TRUE : suggestion.suggestedPoint().getNeedPage());
        ReviewRuleConfig.CheckPoint normalizedPoint = normalizeCheckPoint(point);

        ReviewRuleConfig base;
        if (rule != null) {
            base = parseConfig(firstNonBlank(rule.draftConfigJson(), rule.activeConfigJson()));
        } else if (code == null || code.isBlank()) {
            throw new IllegalArgumentException("该建议未关联文件类别编码，请选择目标规则或补充编码");
        } else {
            base = new ReviewRuleConfig();
            base.getSeal().setEnabled(Boolean.FALSE);
            base.getVacant().setMode(getGenericConfig().getDefaultVacantMode());
        }
        boolean duplicated = base.getCheckPoints().stream()
                .anyMatch(p -> p.getText() != null && p.getText().trim().equals(normalizedPoint.getText()));
        if (duplicated) {
            throw new IllegalArgumentException("该核查要点已存在于目标规则中，无需重复采纳");
        }
        base.getCheckPoints().add(normalizedPoint);
        ReviewRuleConfig config = normalizeConfig(base);
        String actor = currentActor();

        if (rule == null) {
            String newCode = normalizeCode(code);
            name = normalizeName(name);
            try {
                ruleId = insertRuleAndReturnId(newCode, name, "GLOBAL", "*", toJson(config), actor);
            } catch (DuplicateKeyException e) {
                throw new IllegalArgumentException("文件类别编码 " + newCode + " 已存在，请重试采纳", e);
            }
            code = newCode;
        } else {
            jdbc.update("""
                    UPDATE agentx_review_rule
                       SET draft_config = ?%s, updated_by = ?, updated_at = NOW()
                     WHERE id = ?
                    """.formatted(jsonCast), toJson(config), actor, rule.id());
            code = rule.categoryCode();
            name = rule.categoryName();
        }

        int adopted = jdbc.update("""
                UPDATE agentx_review_rule_suggestion
                   SET status = 'ADOPTED', handled_by = ?, handled_at = NOW()
                 WHERE id = ? AND status = 'PENDING'
                """, actor, suggestion.id());
        if (adopted == 0) {
            throw new IllegalArgumentException("该建议已被处理，请刷新列表");
        }
        log.info("[review-rule] 建议转正: suggestionId={}, ruleId={}, code={}, by={}",
                suggestion.id(), ruleId, code, actor);

        Map<String, Object> result = new LinkedHashMap<>();
        result.put("suggestionId", suggestion.id());
        result.put("ruleId", ruleId);
        result.put("categoryCode", code);
        result.put("categoryName", name);
        result.put("hasDraft", true);
        result.put("message", "已加入规则草稿，请确认后到特殊规则库发布");
        return result;
    }

    @Transactional
    public RuleSuggestionView ignoreSuggestion(Long suggestionId) {
        SuggestionRow suggestion = requirePendingSuggestion(suggestionId);
        int updated = jdbc.update("""
                UPDATE agentx_review_rule_suggestion
                   SET status = 'IGNORED', handled_by = ?, handled_at = NOW()
                 WHERE id = ? AND status = 'PENDING'
                """, currentActor(), suggestion.id());
        if (updated == 0) {
            throw new IllegalArgumentException("该建议已被处理，请刷新列表");
        }
        log.info("[review-rule] 忽略规则建议: id={}", suggestion.id());
        return listSuggestions("ALL").stream()
                .filter(s -> suggestion.id().equals(s.getId()))
                .findFirst()
                .orElseThrow(() -> new NoSuchElementException("规则建议不存在: " + suggestionId));
    }

    // ==================== 预审引擎消费接口 ====================

    /**
     * 一次拉取三层规则包。codes 为空时返回全部已启用专属规则；
     * codes 指定时，每个 code 都会返回一条（未命中/已停用 matched=false，引擎降级通用底线）。
     */
    public EffectiveRuleBundle effective(String codes) {
        GenericRuleConfig global = getGenericConfig();
        EffectiveRuleBundle bundle = new EffectiveRuleBundle();
        bundle.setGenericRules(global.getGenericRules());
        bundle.setDefaultVacantMode(global.getDefaultVacantMode());

        List<String> requested = parseCodes(codes);
        Map<String, EffectiveRuleView> found = new LinkedHashMap<>();
        if (requested.isEmpty()) {
            jdbc.query("""
                    SELECT r.category_code, r.category_name, r.status, r.active_version,
                           av.config_json AS active_config_json
                    FROM agentx_review_rule r
                    JOIN agentx_review_rule_version av
                      ON av.rule_id = r.id AND av.version = r.active_version
                    WHERE r.status = 'ENABLED' AND r.scope_type = 'GLOBAL' AND r.scope_value = '*'
                    ORDER BY r.category_code
                    """, (rs, i) -> {
                EffectiveRuleView view = new EffectiveRuleView();
                view.setCategoryCode(rs.getString("category_code"));
                view.setCategoryName(rs.getString("category_name"));
                view.setRuleVersion(rs.getInt("active_version"));
                view.setMatched(true);
                view.setStatus("ENABLED");
                view.setConfig(parseConfig(rs.getString("active_config_json")));
                return view;
            }).forEach(v -> found.put(v.getCategoryCode(), v));
            bundle.setRules(new ArrayList<>(found.values()));
            return bundle;
        }

        String placeholders = String.join(",", requested.stream().map(c -> "?").toList());
        jdbc.query("""
                SELECT r.category_code, r.category_name, r.status, r.active_version,
                       av.config_json AS active_config_json
                FROM agentx_review_rule r
                LEFT JOIN agentx_review_rule_version av
                       ON av.rule_id = r.id AND av.version = r.active_version
                WHERE r.scope_type = 'GLOBAL' AND r.scope_value = '*'
                  AND r.category_code IN (%s)
                """.formatted(placeholders), (rs, i) -> {
            EffectiveRuleView view = new EffectiveRuleView();
            view.setCategoryCode(rs.getString("category_code"));
            view.setCategoryName(rs.getString("category_name"));
            String status = rs.getString("status");
            Integer version = (Integer) rs.getObject("active_version");
            view.setStatus(status);
            if ("ENABLED".equals(status) && version != null) {
                view.setRuleVersion(version);
                view.setMatched(true);
                view.setConfig(parseConfig(rs.getString("active_config_json")));
            } else {
                view.setRuleVersion(0);
                view.setMatched(false);
            }
            return view;
        }, requested.toArray()).forEach(v -> found.put(v.getCategoryCode(), v));

        List<EffectiveRuleView> views = new ArrayList<>();
        for (String code : requested) {
            EffectiveRuleView view = found.get(code);
            if (view == null) {
                view = new EffectiveRuleView();
                view.setCategoryCode(code);
                view.setRuleVersion(0);
                view.setMatched(false);
                view.setStatus("MISSING");
            }
            views.add(view);
        }
        bundle.setRules(views);
        return bundle;
    }

    /** category_code → 生效版本号（未配置的类别由引擎按 0 处理）。 */
    public Map<String, Object> versionMap() {
        Map<String, Integer> versions = new LinkedHashMap<>();
        jdbc.query("""
                SELECT category_code, active_version FROM agentx_review_rule
                WHERE status = 'ENABLED' AND active_version IS NOT NULL
                  AND scope_type = 'GLOBAL' AND scope_value = '*'
                ORDER BY category_code
                """, rs -> {
            versions.put(rs.getString("category_code"), rs.getInt("active_version"));
        });
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("versions", versions);
        result.put("defaultVacantMode", getGenericConfig().getDefaultVacantMode());
        result.put("generatedAt", LocalDateTime.now());
        return result;
    }

    // ==================== 内部：查询与映射 ====================

    private ReviewRuleListItem mapListItem(ResultSet rs) throws SQLException {
        ReviewRuleListItem item = new ReviewRuleListItem();
        item.setId(rs.getLong("id"));
        item.setCategoryCode(rs.getString("category_code"));
        item.setCategoryName(rs.getString("category_name"));
        item.setScopeType(rs.getString("scope_type"));
        item.setScopeValue(rs.getString("scope_value"));
        item.setStatus(rs.getString("status"));
        int activeVersion = rs.getInt("active_version");
        item.setActiveVersion(rs.wasNull() ? null : activeVersion);
        String draftJson = rs.getString("draft_config");
        item.setHasDraft(draftJson != null && !draftJson.isBlank());
        item.setVersionCount(rs.getInt("version_count"));
        item.setMaxVersion(rs.getInt("max_version"));
        item.setUpdatedBy(rs.getString("updated_by"));
        item.setUpdatedByName(rs.getString("updated_by_name"));
        item.setCreatedAt(toLocalDateTime(rs.getTimestamp("created_at")));
        item.setUpdatedAt(toLocalDateTime(rs.getTimestamp("updated_at")));

        String activeJson = rs.getString("active_config_json");
        ReviewRuleConfig display = parseConfig(activeJson != null ? activeJson : draftJson);
        fillDisplayFields(item, display);
        return item;
    }

    private void fillDisplayFields(ReviewRuleListItem item, ReviewRuleConfig config) {
        item.setCheckPointCount(config.getCheckPoints().size());
        item.setSealEnabled(Boolean.TRUE.equals(config.getSeal().getEnabled()));
        item.setSealPagesHint(config.getSeal().getPagesHint());
        item.setVacantMode(config.getVacant().getMode());
        item.setFirstCheckPoint(config.getCheckPoints().isEmpty()
                ? "" : blankToDefault(config.getCheckPoints().get(0).getText(), ""));
    }

    /** 行级悲观锁：写操作前锁定主表行（不带 LEFT JOIN，规避 PG FOR UPDATE outer join 报错）。 */
    private void lockRule(Long id) {
        if (id == null) {
            throw new IllegalArgumentException("缺少规则 ID");
        }
        List<Long> locked = jdbc.queryForList(
                "SELECT id FROM agentx_review_rule WHERE id = ? FOR UPDATE", Long.class, id);
        if (locked.isEmpty()) {
            throw new NoSuchElementException("规则不存在: " + id);
        }
    }

    private RuleRow requireRule(Long id) {
        if (id == null) {
            throw new IllegalArgumentException("缺少规则 ID");
        }
        List<RuleRow> rows = jdbc.query("""
                SELECT r.id, r.category_code, r.category_name, r.scope_type, r.scope_value,
                       r.status, r.active_version, r.latest_version, r.draft_config,
                       r.created_by, r.created_at, r.updated_by, r.updated_at,
                       COALESCE(u.nickname, r.updated_by) AS updated_by_name,
                       av.config_json AS active_config_json
                FROM agentx_review_rule r
                LEFT JOIN agentx_review_rule_version av
                       ON av.rule_id = r.id AND av.version = r.active_version
                LEFT JOIN system_users u ON u.id::text = r.updated_by AND u.deleted = 0
                WHERE r.id = ?
                """, (rs, i) -> {
            Integer activeVersion = (Integer) rs.getObject("active_version");
            Integer latestVersion = (Integer) rs.getObject("latest_version");
            return new RuleRow(
                    rs.getLong("id"),
                    rs.getString("category_code"),
                    rs.getString("category_name"),
                    rs.getString("scope_type"),
                    rs.getString("scope_value"),
                    rs.getString("status"),
                    activeVersion,
                    latestVersion == null ? 0 : latestVersion,
                    rs.getString("draft_config"),
                    rs.getString("active_config_json"),
                    rs.getString("created_by"),
                    toLocalDateTime(rs.getTimestamp("created_at")),
                    rs.getString("updated_by"),
                    rs.getString("updated_by_name"),
                    toLocalDateTime(rs.getTimestamp("updated_at")));
        }, id);
        if (rows.isEmpty()) {
            throw new NoSuchElementException("规则不存在: " + id);
        }
        return rows.get(0);
    }

    private ReviewRuleDetail detail(RuleRow row) {
        ReviewRuleDetail detail = new ReviewRuleDetail();
        detail.setId(row.id());
        detail.setCategoryCode(row.categoryCode());
        detail.setCategoryName(row.categoryName());
        detail.setScopeType(row.scopeType());
        detail.setScopeValue(row.scopeValue());
        detail.setStatus(row.status());
        detail.setActiveVersion(row.activeVersion());
        detail.setLatestVersion(row.latestVersion());
        detail.setHasDraft(row.draftConfigJson() != null && !row.draftConfigJson().isBlank());
        detail.setDraftConfig(detail.getHasDraft() ? parseConfig(row.draftConfigJson()) : null);
        detail.setActiveConfig(row.activeConfigJson() == null ? null : parseConfig(row.activeConfigJson()));
        detail.setCreatedBy(row.createdBy());
        detail.setUpdatedBy(row.updatedBy());
        detail.setUpdatedByName(row.updatedByName());
        detail.setCreatedAt(row.createdAt());
        detail.setUpdatedAt(row.updatedAt());
        detail.setVersions(jdbc.query("""
                SELECT v.version, v.config_json, v.publish_note, v.published_by, v.published_at,
                       COALESCE(u.nickname, v.published_by) AS published_by_name
                FROM agentx_review_rule_version v
                LEFT JOIN system_users u ON u.id::text = v.published_by AND u.deleted = 0
                WHERE v.rule_id = ?
                ORDER BY v.version DESC
                """, (rs, i) -> {
            ReviewRuleVersionView view = new ReviewRuleVersionView();
            view.setVersion(rs.getInt("version"));
            view.setConfig(parseConfig(rs.getString("config_json")));
            view.setPublishNote(rs.getString("publish_note"));
            view.setPublishedBy(rs.getString("published_by"));
            view.setPublishedByName(rs.getString("published_by_name"));
            view.setPublishedAt(toLocalDateTime(rs.getTimestamp("published_at")));
            return view;
        }, row.id()));
        return detail;
    }

    private SuggestionRow requirePendingSuggestion(Long id) {
        if (id == null) {
            throw new IllegalArgumentException("缺少建议 ID");
        }
        List<SuggestionRow> rows = jdbc.query("""
                SELECT id, category_code, category_name, pattern_summary, suggested_point,
                       hit_count, sample_audit_ids, status, created_at, handled_by, handled_at
                FROM agentx_review_rule_suggestion WHERE id = ?
                """, (rs, i) -> new SuggestionRow(
                rs.getLong("id"),
                rs.getString("category_code"),
                rs.getString("category_name"),
                rs.getString("pattern_summary"),
                parseCheckPoint(rs.getString("suggested_point")),
                rs.getInt("hit_count"),
                parseStringList(rs.getString("sample_audit_ids")),
                rs.getString("status"),
                toLocalDateTime(rs.getTimestamp("created_at")),
                rs.getString("handled_by"),
                toLocalDateTime(rs.getTimestamp("handled_at"))), id);
        if (rows.isEmpty()) {
            throw new NoSuchElementException("规则建议不存在: " + id);
        }
        SuggestionRow row = rows.get(0);
        if (!"PENDING".equals(row.status())) {
            throw new IllegalArgumentException("该建议已处理（" + row.status() + "），请刷新列表");
        }
        return row;
    }

    private RuleSuggestionView mapSuggestion(ResultSet rs) throws SQLException {
        RuleSuggestionView view = new RuleSuggestionView();
        view.setId(rs.getLong("id"));
        view.setCategoryCode(rs.getString("category_code"));
        view.setCategoryName(rs.getString("category_name"));
        view.setPatternSummary(rs.getString("pattern_summary"));
        view.setSuggestedPoint(parseCheckPoint(rs.getString("suggested_point")));
        view.setHitCount(rs.getInt("hit_count"));
        view.setSampleAuditIds(parseStringList(rs.getString("sample_audit_ids")));
        view.setStatus(rs.getString("status"));
        view.setCreatedAt(toLocalDateTime(rs.getTimestamp("created_at")));
        view.setHandledBy(rs.getString("handled_by"));
        view.setHandledAt(toLocalDateTime(rs.getTimestamp("handled_at")));
        return view;
    }

    private Long insertRuleAndReturnId(String code, String name, String scopeType, String scopeValue,
                                       String draftJson, String actor) {
        KeyHolder keyHolder = new GeneratedKeyHolder();
        jdbc.update(con -> {
            PreparedStatement ps = con.prepareStatement("""
                    INSERT INTO agentx_review_rule
                        (category_code, category_name, scope_type, scope_value, status,
                         active_version, latest_version, draft_config, created_by, updated_by)
                    VALUES (?, ?, ?, ?, 'DISABLED', NULL, 0, ?%s, ?, ?)
                    """.formatted(jsonCast), Statement.RETURN_GENERATED_KEYS);
            ps.setString(1, code);
            ps.setString(2, name);
            ps.setString(3, scopeType);
            ps.setString(4, scopeValue);
            ps.setString(5, draftJson);
            ps.setString(6, actor);
            ps.setString(7, actor);
            return ps;
        }, keyHolder);
        return extractGeneratedId(keyHolder);
    }

    private static boolean detectPostgres(DataSource dataSource) {
        try (java.sql.Connection conn = dataSource.getConnection()) {
            String product = conn.getMetaData().getDatabaseProductName();
            return product != null && product.toLowerCase(Locale.ROOT).contains("postgresql");
        } catch (Exception e) {
            return false;
        }
    }

    private static Long extractGeneratedId(KeyHolder keyHolder) {
        if (keyHolder.getKeyList() == null || keyHolder.getKeyList().isEmpty()) {
            return null;
        }
        Map<String, Object> keys = keyHolder.getKeyList().get(0);
        for (Map.Entry<String, Object> e : keys.entrySet()) {
            if ("id".equalsIgnoreCase(e.getKey()) && e.getValue() instanceof Number num) {
                return num.longValue();
            }
        }
        return null;
    }

    private int nextVersion(RuleRow row) {
        Integer tableMax = jdbc.queryForObject(
                "SELECT COALESCE(MAX(version), 0) FROM agentx_review_rule_version WHERE rule_id = ?",
                Integer.class, row.id());
        int max = Math.max(row.latestVersion(), tableMax == null ? 0 : tableMax);
        return Math.max(max, row.activeVersion() == null ? 0 : row.activeVersion()) + 1;
    }

    // ==================== 内部：校验与解析 ====================

    private String normalizeCode(String raw) {
        String code = raw == null ? "" : raw.trim();
        if (code.isEmpty()) {
            throw new IllegalArgumentException("请填写文件类别编码（code）");
        }
        if (!CODE_PATTERN.matcher(code).matches()) {
            throw new IllegalArgumentException("类别编码仅支持字母、数字、下划线、点和中划线（2~64 位）");
        }
        return code;
    }

    private String normalizeName(String raw) {
        String name = raw == null ? "" : raw.trim();
        if (name.isEmpty()) {
            throw new IllegalArgumentException("请填写文件类别名称");
        }
        if (name.length() > 128) {
            throw new IllegalArgumentException("文件类别名称不能超过 128 个字符");
        }
        return name;
    }

    private ReviewRuleConfig normalizeConfig(ReviewRuleConfig raw) {
        ReviewRuleConfig config = raw == null ? new ReviewRuleConfig() : raw;
        List<ReviewRuleConfig.CheckPoint> points = new ArrayList<>();
        if (config.getCheckPoints() != null) {
            for (ReviewRuleConfig.CheckPoint point : config.getCheckPoints()) {
                if (point == null || point.getText() == null || point.getText().isBlank()) {
                    continue;
                }
                points.add(normalizeCheckPoint(point));
            }
        }
        if (points.isEmpty()) {
            throw new IllegalArgumentException("请至少填写 1 条有效的必核要点");
        }
        config.setCheckPoints(points);

        ReviewRuleConfig.SealConfig seal = config.getSeal() == null
                ? new ReviewRuleConfig.SealConfig() : config.getSeal();
        if (seal.getEnabled() == null) {
            seal.setEnabled(Boolean.FALSE);
        }
        if (!PAGE_HINTS.contains(seal.getPagesHint())) {
            seal.setPagesHint("FIRST_AND_LAST_2");
        }
        if (!LEVELS.contains(seal.getMissingLevel())) {
            seal.setMissingLevel("RED");
        }
        seal.setSealTarget(seal.getSealTarget() == null ? "" : seal.getSealTarget().trim());
        config.setSeal(seal);

        ReviewRuleConfig.VacantConfig vacant = config.getVacant() == null
                ? new ReviewRuleConfig.VacantConfig() : config.getVacant();
        vacant.setMode(normalizeVacantMode(vacant.getMode()));
        vacant.setEvidenceHint(vacant.getEvidenceHint() == null ? "" : vacant.getEvidenceHint().trim());
        vacant.setTemplate(vacant.getTemplate() == null ? "" : vacant.getTemplate().trim());
        config.setVacant(vacant);
        return config;
    }

    private ReviewRuleConfig.CheckPoint normalizeCheckPoint(ReviewRuleConfig.CheckPoint point) {
        ReviewRuleConfig.CheckPoint result = point == null ? new ReviewRuleConfig.CheckPoint() : point;
        String text = result.getText() == null ? "" : result.getText().trim();
        if (text.isEmpty()) {
            throw new IllegalArgumentException("核查要点内容不能为空");
        }
        if (text.length() > 500) {
            throw new IllegalArgumentException("单条核查要点不能超过 500 个字符");
        }
        result.setText(text);
        String level = result.getLevel() == null ? "RED" : result.getLevel().trim().toUpperCase(Locale.ROOT);
        result.setLevel(LEVELS.contains(level) ? level : "RED");
        if (result.getNeedPage() == null) {
            result.setNeedPage(Boolean.TRUE);
        }
        return result;
    }

    private String normalizeVacantMode(String raw) {
        String mode = raw == null ? "" : raw.trim().toUpperCase(Locale.ROOT);
        return VACANT_MODES.contains(mode) ? mode : "CONDITIONAL";
    }

    private ReviewRuleConfig parseConfig(String json) {
        if (json == null || json.isBlank()) {
            return new ReviewRuleConfig();
        }
        try {
            ReviewRuleConfig config = mapper.readValue(json, ReviewRuleConfig.class);
            return config == null ? new ReviewRuleConfig() : config;
        } catch (Exception e) {
            log.warn("[review-rule] 规则配置 JSON 解析失败，按空配置处理: {}", e.getMessage());
            return new ReviewRuleConfig();
        }
    }

    private ReviewRuleConfig.CheckPoint parseCheckPoint(String json) {
        if (json == null || json.isBlank()) {
            return new ReviewRuleConfig.CheckPoint();
        }
        try {
            ReviewRuleConfig.CheckPoint point = mapper.readValue(json, ReviewRuleConfig.CheckPoint.class);
            return point == null ? new ReviewRuleConfig.CheckPoint() : point;
        } catch (Exception e) {
            log.warn("[review-rule] 建议要点 JSON 解析失败: {}", e.getMessage());
            return new ReviewRuleConfig.CheckPoint();
        }
    }

    private List<String> parseStringList(String json) {
        if (json == null || json.isBlank()) {
            return new ArrayList<>();
        }
        try {
            List<String> list = mapper.readValue(json, STRING_LIST_TYPE);
            return list == null ? new ArrayList<>() : list;
        } catch (Exception e) {
            return new ArrayList<>();
        }
    }

    private List<GenericRule> parseGenericRules(String json) {
        if (json == null || json.isBlank()) {
            return defaultGenericRules();
        }
        try {
            List<GenericRule> list = mapper.readValue(json, GENERIC_LIST_TYPE);
            return list == null || list.isEmpty() ? defaultGenericRules() : list;
        } catch (Exception e) {
            log.warn("[review-rule] 通用规则 JSON 解析失败，回退默认配置: {}", e.getMessage());
            return defaultGenericRules();
        }
    }

    private List<GenericRule> defaultGenericRules() {
        return List.of(
                generic("G1", "二次重提闭环",
                        "若存在上次退回意见，优先核查附件 MD5 是否更新且是否已彻底整改上次退回点（最高优先级，永远置顶）",
                        "代码MD5 + LLM/VLM", "RED", true, true),
                generic("G2", "文实相符",
                        "附件标题与正文主题须与所报「文件类别」一致，严防传错文件或以会议纪要/草稿充数",
                        "Tika/OCR + LLM", "RED", false, true),
                generic("G3", "关键摘要一致",
                        "附件载明的项目名称、批复文号、总投资金额、落款日期须与台账填报摘要一致",
                        "Tika/OCR + LLM", "RED", false, true),
                generic("G4", "完整性与清晰度",
                        "文件可读非空白、无明显缺页断档或“征求意见稿/待补”字样，文字清晰可辨",
                        "Tika/OCR + LLM", "YELLOW", false, true),
                generic("G5", "时效性检查",
                        "若批文明确载明有效期，已过期直接亮红灯退回；距到期不足 30 天亮黄灯提前预警",
                        "LLM 日期核对", "YELLOW", false, true));
    }

    private GenericRule generic(String code, String name, String desc, String channel,
                                String level, boolean locked, boolean enabled) {
        GenericRule rule = new GenericRule();
        rule.setCode(code);
        rule.setName(name);
        rule.setDesc(desc);
        rule.setChannel(channel);
        rule.setLevel(level);
        rule.setLocked(locked);
        rule.setEnabled(enabled);
        return rule;
    }

    private List<String> parseCodes(String codes) {
        if (codes == null || codes.isBlank()) {
            return List.of();
        }
        Set<String> result = new LinkedHashSet<>();
        Arrays.stream(codes.split(","))
                .map(String::trim)
                .filter(s -> !s.isEmpty())
                .forEach(result::add);
        return new ArrayList<>(result);
    }

    private String toJson(Object value) {
        try {
            return mapper.writeValueAsString(value);
        } catch (Exception e) {
            throw new IllegalStateException("JSON 序列化失败: " + e.getMessage(), e);
        }
    }

    private String currentActor() {
        Long userId = HuaxiAuthContext.getCurrentUserIdOrNull();
        return userId == null ? "system" : String.valueOf(userId);
    }

    private static LocalDateTime toLocalDateTime(Timestamp timestamp) {
        return timestamp == null ? null : timestamp.toLocalDateTime();
    }

    private static boolean containsIgnoreCase(String value, String lowerKeyword) {
        return value != null && value.toLowerCase(Locale.ROOT).contains(lowerKeyword);
    }

    private static String blankToDefault(String value, String fallback) {
        return value == null || value.isBlank() ? fallback : value.trim();
    }

    private static String firstNonBlank(String first, String second) {
        return first != null && !first.isBlank() ? first.trim() : second;
    }

    private static String truncate(String value, int max) {
        if (value == null) {
            return "";
        }
        return value.length() <= max ? value : value.substring(0, max);
    }

    private record RuleRow(Long id, String categoryCode, String categoryName,
                           String scopeType, String scopeValue, String status,
                           Integer activeVersion, int latestVersion,
                           String draftConfigJson, String activeConfigJson,
                           String createdBy, LocalDateTime createdAt,
                           String updatedBy, String updatedByName, LocalDateTime updatedAt) {
    }

    private record SuggestionRow(Long id, String categoryCode, String categoryName,
                                 String patternSummary, ReviewRuleConfig.CheckPoint suggestedPoint,
                                 Integer hitCount, List<String> sampleAuditIds, String status,
                                 LocalDateTime createdAt, String handledBy, LocalDateTime handledAt) {
    }
}
