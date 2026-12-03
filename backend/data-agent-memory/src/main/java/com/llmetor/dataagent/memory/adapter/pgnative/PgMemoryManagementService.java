package com.llmetor.dataagent.memory.adapter.pgnative;

import com.llmetor.dataagent.memory.config.MemoryProperties;
import com.llmetor.dataagent.memory.service.ChineseTokenizer;
import com.llmetor.dataagent.memory.service.MemoryQualityFilter;
import com.llmetor.dataagent.memory.service.MemoryToggleService;
import com.llmetor.dataagent.memory.spi.ClearReport;
import com.llmetor.dataagent.memory.spi.LongTermMemoryPort;
import com.llmetor.dataagent.memory.spi.MemoryBootstrapCache;
import com.llmetor.dataagent.memory.spi.MemoryEmbeddingProvider;
import com.llmetor.dataagent.memory.spi.MemoryScope;
import com.llmetor.dataagent.memory.spi.SaveAtomRequest;
import com.llmetor.dataagent.memory.spi.SaveAtomResult;
import com.llmetor.miniagentx.utils.SnowflakeIdGenerator;
import org.springframework.jdbc.core.JdbcTemplate;

import java.sql.Timestamp;
import java.time.Instant;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;

/**
 * 面向前端「我的记忆」与管理台的 CRUD / 统计 / 审计查询服务。
 */
public class PgMemoryManagementService {

    private final JdbcTemplate jdbc;
    private final MemoryProperties properties;
    private final MemoryToggleService toggleService;
    private final LongTermMemoryPort memoryPort;
    private final MemoryBootstrapCache bootstrapCache;
    private final MemoryEmbeddingProvider embeddingProvider;
    private final boolean postgres;
    private final boolean pgvectorAvailable;
    private final MemoryDistillPipeline distillPipeline;

    public PgMemoryManagementService(JdbcTemplate jdbc,
                                     MemoryProperties properties,
                                     MemoryToggleService toggleService,
                                     LongTermMemoryPort memoryPort,
                                     MemoryBootstrapCache bootstrapCache,
                                     MemoryEmbeddingProvider embeddingProvider,
                                     boolean postgres) {
        this(jdbc, properties, toggleService, memoryPort, bootstrapCache, embeddingProvider,
                postgres, postgres, null);
    }

    public PgMemoryManagementService(JdbcTemplate jdbc,
                                     MemoryProperties properties,
                                     MemoryToggleService toggleService,
                                     LongTermMemoryPort memoryPort,
                                     MemoryBootstrapCache bootstrapCache,
                                     MemoryEmbeddingProvider embeddingProvider,
                                     boolean postgres,
                                     boolean pgvectorAvailable,
                                     MemoryDistillPipeline distillPipeline) {
        this.jdbc = jdbc;
        this.properties = properties;
        this.toggleService = toggleService;
        this.memoryPort = memoryPort;
        this.bootstrapCache = bootstrapCache;
        this.embeddingProvider = embeddingProvider;
        this.postgres = postgres;
        this.pgvectorAvailable = postgres && pgvectorAvailable;
        this.distillPipeline = distillPipeline;
    }

    public MemoryOverviewVO getOverview(String tenantId, String userId, boolean isAdmin) {
        String tid = normTenant(tenantId);
        String uid = normUser(userId);
        boolean moduleEnabled = properties.isEnabled();
        boolean globalEnabled = toggleService.isGlobalEnabled();
        boolean userEnabled = toggleService.isUserEnabled(tid, uid);
        boolean effectiveEnabled = toggleService.isEffectiveEnabled(tid, uid);

        int activeAtoms = queryInt(
                "SELECT COUNT(*) FROM agentx_mem_atom WHERE tenant_id = ? AND user_id = ? AND status = 'active'",
                tid, uid);
        int supersededAtoms = queryInt(
                "SELECT COUNT(*) FROM agentx_mem_atom WHERE tenant_id = ? AND user_id = ? AND status = 'superseded'",
                tid, uid);
        int sceneCount = queryInt(
                "SELECT COUNT(*) FROM agentx_mem_scene WHERE tenant_id = ? AND user_id = ?",
                tid, uid);

        PersonaVO persona = getPersona(tid, uid);
        AdminGlobalStats adminStats = null;
        if (isAdmin) {
            int totalUsers = queryInt("SELECT COUNT(DISTINCT user_id) FROM agentx_mem_atom WHERE status = 'active'");
            int totalActiveAtoms = queryInt("SELECT COUNT(*) FROM agentx_mem_atom WHERE status = 'active'");
            int totalScenes = queryInt("SELECT COUNT(*) FROM agentx_mem_scene");
            int totalPersonas = queryInt("SELECT COUNT(*) FROM agentx_mem_persona");
            adminStats = new AdminGlobalStats(totalUsers, totalActiveAtoms, totalScenes, totalPersonas);
        }

        return new MemoryOverviewVO(
                moduleEnabled,
                globalEnabled,
                userEnabled,
                effectiveEnabled,
                properties.getDistillModelCode(),
                activeAtoms,
                supersededAtoms,
                sceneCount,
                properties.getDistill().getL2MaxScenes(),
                persona,
                adminStats
        );
    }

    public PersonaVO getPersona(String tenantId, String userId) {
        String tid = normTenant(tenantId);
        String uid = normUser(userId);
        List<PersonaVO> rows = jdbc.query(
                "SELECT id, content_md, atom_count_at_gen, version, updated_at FROM agentx_mem_persona "
                        + "WHERE tenant_id = ? AND user_id = ?",
                (rs, i) -> new PersonaVO(
                        rs.getString("id"),
                        rs.getString("content_md"),
                        rs.getInt("atom_count_at_gen"),
                        rs.getInt("version"),
                        toLdt(rs.getTimestamp("updated_at"))),
                tid, uid);
        return rows.isEmpty() ? null : rows.get(0);
    }

    public PersonaVO savePersona(String tenantId, String userId, String contentMd) {
        String tid = normTenant(tenantId);
        String uid = normUser(userId);
        String clean = MemoryQualityFilter.truncate(contentMd == null ? "" : contentMd.trim(),
                properties.getDistill().getL3MaxChars());
        if (clean.isEmpty()) {
            throw new IllegalArgumentException("用户画像内容不能为空");
        }
        int activeAtoms = queryInt(
                "SELECT COUNT(*) FROM agentx_mem_atom WHERE tenant_id = ? AND user_id = ? AND status = 'active'",
                tid, uid);
        Timestamp now = Timestamp.from(Instant.now());
        PersonaVO existing = getPersona(tid, uid);
        if (existing == null) {
            String id = "prs_" + UUID.randomUUID().toString().replace("-", "").substring(0, 16);
            jdbc.update(
                    "INSERT INTO agentx_mem_persona (id, tenant_id, user_id, content_md, atom_count_at_gen, version, updated_at) "
                            + "VALUES (?, ?, ?, ?, ?, 1, ?)",
                    id, tid, uid, clean, activeAtoms, now);
            writeOpLog(tid, uid, "l3", "manual_edit", id, null, clean, "用户手动创建画像");
        } else {
            jdbc.update(
                    "UPDATE agentx_mem_persona SET content_md = ?, atom_count_at_gen = ?, version = version + 1, updated_at = ? "
                            + "WHERE id = ? AND tenant_id = ? AND user_id = ?",
                    clean, activeAtoms, now, existing.id(), tid, uid);
            writeOpLog(tid, uid, "l3", "manual_edit", existing.id(), existing.contentMd(), clean, "用户手动编辑画像");
        }
        bootstrapCache.evictByUser(tid, uid);
        return getPersona(tid, uid);
    }

    public List<SceneVO> listScenes(String tenantId, String userId, String agentScope) {
        String tid = normTenant(tenantId);
        String uid = normUser(userId);
        StringBuilder sql = new StringBuilder(
                "SELECT id, agent_scope, scene_name, summary, content_md, heat, version, updated_at "
                        + "FROM agentx_mem_scene WHERE tenant_id = ? AND user_id = ?");
        List<Object> params = new ArrayList<>();
        params.add(tid);
        params.add(uid);
        if (agentScope != null && !agentScope.isBlank() && !"all".equalsIgnoreCase(agentScope)) {
            sql.append(" AND agent_scope = ?");
            params.add(agentScope.trim());
        }
        sql.append(" ORDER BY heat DESC, updated_at DESC");
        return jdbc.query(sql.toString(), (rs, i) -> new SceneVO(
                rs.getString("id"),
                rs.getString("agent_scope"),
                rs.getString("scene_name"),
                rs.getString("summary"),
                rs.getString("content_md"),
                rs.getInt("heat"),
                rs.getInt("version"),
                toLdt(rs.getTimestamp("updated_at"))), params.toArray());
    }

    public boolean deleteScene(String tenantId, String userId, String sceneId) {
        String tid = normTenant(tenantId);
        String uid = normUser(userId);
        int deleted = jdbc.update(
                "DELETE FROM agentx_mem_scene WHERE id = ? AND tenant_id = ? AND user_id = ?",
                sceneId, tid, uid);
        if (deleted > 0) {
            bootstrapCache.evictByUser(tid, uid);
            writeOpLog(tid, uid, "l2", "manual_delete", sceneId, null, null, "用户删除场景档案");
        }
        return deleted > 0;
    }

    public List<AtomVO> listAtoms(String tenantId, String userId, String agentScope,
                                  String atomType, String status, String keyword) {
        String tid = normTenant(tenantId);
        String uid = normUser(userId);
        StringBuilder sql = new StringBuilder(
                "SELECT id, agent_scope, atom_type, scene_name, content, background, priority, "
                        + "source_conv_id, source_session_id, status, superseded_by, version, created_at, updated_at "
                        + "FROM agentx_mem_atom WHERE tenant_id = ? AND user_id = ?");
        List<Object> params = new ArrayList<>();
        params.add(tid);
        params.add(uid);
        if (agentScope != null && !agentScope.isBlank() && !"all".equalsIgnoreCase(agentScope)) {
            sql.append(" AND agent_scope = ?");
            params.add(agentScope.trim());
        }
        if (atomType != null && !atomType.isBlank() && !"all".equalsIgnoreCase(atomType)) {
            sql.append(" AND atom_type = ?");
            params.add(atomType.trim());
        }
        if (status != null && !status.isBlank() && !"all".equalsIgnoreCase(status)) {
            sql.append(" AND status = ?");
            params.add(status.trim());
        } else {
            sql.append(" AND status <> 'deleted'");
        }
        if (keyword != null && !keyword.isBlank()) {
            sql.append(" AND (LOWER(content) LIKE ? OR LOWER(COALESCE(scene_name, '')) LIKE ?)");
            String pat = "%" + keyword.trim().toLowerCase() + "%";
            params.add(pat);
            params.add(pat);
        }
        sql.append(" ORDER BY updated_at DESC LIMIT 200");
        return jdbc.query(sql.toString(), (rs, i) -> new AtomVO(
                rs.getString("id"),
                rs.getString("agent_scope"),
                rs.getString("atom_type"),
                rs.getString("scene_name"),
                rs.getString("content"),
                rs.getString("background"),
                rs.getInt("priority"),
                rs.getString("source_conv_id"),
                rs.getString("source_session_id"),
                rs.getString("status"),
                rs.getString("superseded_by"),
                rs.getInt("version"),
                toLdt(rs.getTimestamp("created_at")),
                toLdt(rs.getTimestamp("updated_at"))), params.toArray());
    }

    /**
     * 管理页手动新增 L1 便签：复用 saveAtom 冲突去重、向量化、分词、审计与异步 L2/L3 刷新。
     */
    public CreateAtomResultVO createAtom(String tenantId, String userId, String agentScope, String atomType,
                                         String sceneName, String content, String background, Integer priority) {
        String tid = normTenant(tenantId);
        String uid = normUser(userId);
        if (uid.isEmpty()) {
            throw new IllegalArgumentException("用户标识为空，无法新增记忆");
        }
        if (!MemoryQualityFilter.isValidAtomCandidate(content)) {
            throw new IllegalArgumentException("便签内容不合规（需 4~2000 字且不含脱敏/注入文本）");
        }
        String scope = (agentScope == null || agentScope.isBlank()
                || "router".equals(agentScope.trim()) || "single".equals(agentScope.trim()))
                ? "global" : agentScope.trim();
        int effPriority = priority == null ? 90 : Math.max(1, Math.min(100, priority));
        SaveAtomRequest request = new SaveAtomRequest(
                content.trim(), atomType, sceneName, background, effPriority, true, "manual_ui", null, null);
        SaveAtomResult result = memoryPort.saveAtom(new MemoryScope(tid, uid, scope, "", true), request);
        if ("disabled".equals(result.action())) {
            throw new IllegalArgumentException("长期记忆模块已关闭，无法新增记忆");
        }
        AtomVO atom = result.atomId() == null ? null : findAtomById(tid, uid, result.atomId());
        return new CreateAtomResultVO(atom, result.action(), result.message());
    }

    private AtomVO findAtomById(String tid, String uid, String atomId) {
        List<AtomVO> rows = jdbc.query(
                "SELECT id, agent_scope, atom_type, scene_name, content, background, priority, "
                        + "source_conv_id, source_session_id, status, superseded_by, version, created_at, updated_at "
                        + "FROM agentx_mem_atom WHERE id = ? AND tenant_id = ? AND user_id = ?",
                (rs, i) -> new AtomVO(
                        rs.getString("id"),
                        rs.getString("agent_scope"),
                        rs.getString("atom_type"),
                        rs.getString("scene_name"),
                        rs.getString("content"),
                        rs.getString("background"),
                        rs.getInt("priority"),
                        rs.getString("source_conv_id"),
                        rs.getString("source_session_id"),
                        rs.getString("status"),
                        rs.getString("superseded_by"),
                        rs.getInt("version"),
                        toLdt(rs.getTimestamp("created_at")),
                        toLdt(rs.getTimestamp("updated_at"))),
                atomId, tid, uid);
        return rows.isEmpty() ? null : rows.get(0);
    }

    public AtomVO updateAtom(String tenantId, String userId, String atomId, String content,
                             String background, String sceneName, Integer priority) {
        String tid = normTenant(tenantId);
        String uid = normUser(userId);
        if (!MemoryQualityFilter.isValidAtomCandidate(content)) {
            throw new IllegalArgumentException("便签内容不合规（需 4~2000 字且不含脱敏/注入文本）");
        }
        List<Map<String, Object>> oldRows = jdbc.queryForList(
                "SELECT agent_scope, scene_name FROM agentx_mem_atom WHERE id = ? AND tenant_id = ? AND user_id = ?",
                atomId, tid, uid);
        if (oldRows.isEmpty()) {
            throw new IllegalArgumentException("便签不存在或无权操作: " + atomId);
        }
        String oldScope = String.valueOf(oldRows.get(0).get("agent_scope"));
        String oldScene = oldRows.get(0).get("scene_name") == null ? null : String.valueOf(oldRows.get(0).get("scene_name"));

        String cleanContent = content.trim();
        String cleanBg = background == null ? "" : MemoryQualityFilter.truncate(background.trim(), 300);
        String cleanScene = sceneName == null || sceneName.isBlank()
                ? "通用习惯" : MemoryQualityFilter.truncate(sceneName.trim(), 80);
        int effPriority = priority == null ? 60 : Math.max(1, Math.min(100, priority));
        String tokens = ChineseTokenizer.tokenizeToString(cleanContent + " " + cleanBg);
        String vecLiteral = pgvectorAvailable
                ? embedLiteral(cleanContent + (cleanBg.isEmpty() ? "" : " " + cleanBg))
                : null;
        Timestamp now = Timestamp.from(Instant.now());

        int updated;
        if (pgvectorAvailable && vecLiteral != null) {
            updated = jdbc.update(
                    """
                    UPDATE agentx_mem_atom
                    SET content = ?, background = ?, scene_name = ?, priority = ?, content_tokens = ?,
                        embedding = ?::vector, version = version + 1, updated_at = ?
                    WHERE id = ? AND tenant_id = ? AND user_id = ?
                    """,
                    cleanContent, cleanBg, cleanScene, effPriority, tokens, vecLiteral, now, atomId, tid, uid);
        } else {
            updated = jdbc.update(
                    """
                    UPDATE agentx_mem_atom
                    SET content = ?, background = ?, scene_name = ?, priority = ?, content_tokens = ?,
                        embedding = NULL, version = version + 1, updated_at = ?
                    WHERE id = ? AND tenant_id = ? AND user_id = ?
                    """,
                    cleanContent, cleanBg, cleanScene, effPriority, tokens, now, atomId, tid, uid);
        }
        if (updated == 0) {
            throw new IllegalArgumentException("便签不存在或无权操作: " + atomId);
        }
        writeOpLog(tid, uid, "l1", "manual_edit", atomId, null, cleanContent, "用户手动编辑便签");
        bootstrapCache.evictByUser(tid, uid);
        triggerSceneAndPersonaSync(tid, uid, oldScope, oldScene, cleanScene);

        List<AtomVO> rows = jdbc.query(
                "SELECT id, agent_scope, atom_type, scene_name, content, background, priority, "
                        + "source_conv_id, source_session_id, status, superseded_by, version, created_at, updated_at "
                        + "FROM agentx_mem_atom WHERE id = ? AND tenant_id = ? AND user_id = ?",
                (rs, i) -> new AtomVO(
                        rs.getString("id"),
                        rs.getString("agent_scope"),
                        rs.getString("atom_type"),
                        rs.getString("scene_name"),
                        rs.getString("content"),
                        rs.getString("background"),
                        rs.getInt("priority"),
                        rs.getString("source_conv_id"),
                        rs.getString("source_session_id"),
                        rs.getString("status"),
                        rs.getString("superseded_by"),
                        rs.getInt("version"),
                        toLdt(rs.getTimestamp("created_at")),
                        toLdt(rs.getTimestamp("updated_at"))),
                atomId, tid, uid);
        return rows.isEmpty() ? null : rows.get(0);
    }

    public boolean deleteAtom(String tenantId, String userId, String atomId) {
        String tid = normTenant(tenantId);
        String uid = normUser(userId);
        List<Map<String, Object>> oldRows = jdbc.queryForList(
                "SELECT agent_scope, scene_name FROM agentx_mem_atom WHERE id = ? AND tenant_id = ? AND user_id = ?",
                atomId, tid, uid);
        int updated = jdbc.update(
                "UPDATE agentx_mem_atom SET status = 'deleted', updated_at = ? WHERE id = ? AND tenant_id = ? AND user_id = ?",
                Timestamp.from(Instant.now()), atomId, tid, uid);
        if (updated > 0) {
            writeOpLog(tid, uid, "l1", "manual_delete", atomId, null, null, "用户删除便签");
            bootstrapCache.evictByUser(tid, uid);
            if (!oldRows.isEmpty()) {
                String scope = String.valueOf(oldRows.get(0).get("agent_scope"));
                String scene = oldRows.get(0).get("scene_name") == null ? null : String.valueOf(oldRows.get(0).get("scene_name"));
                triggerSceneAndPersonaSync(tid, uid, scope, scene, null);
            }
        }
        return updated > 0;
    }

    private void triggerSceneAndPersonaSync(String tid, String uid, String scope, String oldScene, String newScene) {
        if (distillPipeline == null) {
            return;
        }
        CompletableFuture.runAsync(() -> {
            try {
                if (oldScene != null && !oldScene.equals(newScene)) {
                    distillPipeline.syncAfterAtomMutation(tid, uid, scope, oldScene);
                }
                if (newScene != null) {
                    distillPipeline.syncAfterAtomMutation(tid, uid, scope, newScene);
                } else if (oldScene == null) {
                    distillPipeline.syncAfterAtomMutation(tid, uid, scope, null);
                }
            } catch (Exception ignored) {
            }
        });
    }

    public ClearReport clearMyMemory(String tenantId, String userId) {
        return memoryPort.clearUserMemory(normTenant(tenantId), normUser(userId));
    }

    public List<OpLogVO> listOpLogs(String tenantId, String userId, boolean allUsers, int limit) {
        int lim = Math.max(1, Math.min(200, limit));
        if (allUsers) {
            return jdbc.query(
                    "SELECT id, tenant_id, user_id, layer, op, target_id, before_json, after_json, reason, created_at "
                            + "FROM agentx_mem_op_log ORDER BY created_at DESC LIMIT ?",
                    (rs, i) -> new OpLogVO(
                            rs.getLong("id"), rs.getString("tenant_id"), rs.getString("user_id"),
                            rs.getString("layer"), rs.getString("op"), rs.getString("target_id"),
                            rs.getString("before_json"), rs.getString("after_json"),
                            rs.getString("reason"), toLdt(rs.getTimestamp("created_at"))),
                    lim);
        }
        return jdbc.query(
                "SELECT id, tenant_id, user_id, layer, op, target_id, before_json, after_json, reason, created_at "
                        + "FROM agentx_mem_op_log WHERE tenant_id = ? AND user_id = ? ORDER BY created_at DESC LIMIT ?",
                (rs, i) -> new OpLogVO(
                        rs.getLong("id"), rs.getString("tenant_id"), rs.getString("user_id"),
                        rs.getString("layer"), rs.getString("op"), rs.getString("target_id"),
                        rs.getString("before_json"), rs.getString("after_json"),
                        rs.getString("reason"), toLdt(rs.getTimestamp("created_at"))),
                normTenant(tenantId), normUser(userId), lim);
    }

    /**
     * 清空记忆变更审计日志：普通用户仅清本人记录；管理员可选择清空全员记录。
     */
    public int clearOpLogs(String tenantId, String userId, boolean allUsers) {
        if (allUsers) {
            return jdbc.update("DELETE FROM agentx_mem_op_log");
        }
        return jdbc.update(
                "DELETE FROM agentx_mem_op_log WHERE tenant_id = ? AND user_id = ?",
                normTenant(tenantId), normUser(userId));
    }

    private int queryInt(String sql, Object... args) {
        Integer v = jdbc.queryForObject(sql, Integer.class, args);
        return v == null ? 0 : v;
    }

    private String embedLiteral(String text) {
        if (embeddingProvider == null || !embeddingProvider.isAvailable() || text == null || text.isBlank()) {
            return null;
        }
        try {
            return PgNativeLongTermMemory.toVectorLiteral(embeddingProvider.embed(text));
        } catch (Exception e) {
            return null;
        }
    }

    private void writeOpLog(String tenantId, String userId, String layer, String op,
                            String targetId, String beforeJson, String afterJson, String reason) {
        try {
            jdbc.update(
                    "INSERT INTO agentx_mem_op_log (id, tenant_id, user_id, layer, op, target_id, before_json, after_json, reason, created_at) "
                            + "VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?)",
                    SnowflakeIdGenerator.nextId(), tenantId, userId, layer, op, targetId,
                    beforeJson, afterJson, reason, Timestamp.from(Instant.now()));
        } catch (Exception ignored) {
        }
    }

    private static String normTenant(String tenantId) {
        return (tenantId == null || tenantId.isBlank()) ? "0" : tenantId.trim();
    }

    private static String normUser(String userId) {
        return userId == null ? "" : userId.trim();
    }

    private static LocalDateTime toLdt(Timestamp ts) {
        return ts == null ? null : ts.toLocalDateTime();
    }

    public record MemoryOverviewVO(
            boolean moduleEnabled,
            boolean globalEnabled,
            boolean userEnabled,
            boolean effectiveEnabled,
            String distillModelCode,
            int activeAtoms,
            int supersededAtoms,
            int sceneCount,
            int l2MaxScenes,
            PersonaVO persona,
            AdminGlobalStats adminStats
    ) {
    }

    public record AdminGlobalStats(
            int totalUsers,
            int totalActiveAtoms,
            int totalScenes,
            int totalPersonas
    ) {
    }

    public record PersonaVO(
            String id,
            String contentMd,
            int atomCountAtGen,
            int version,
            LocalDateTime updatedAt
    ) {
    }

    public record SceneVO(
            String id,
            String agentScope,
            String sceneName,
            String summary,
            String contentMd,
            int heat,
            int version,
            LocalDateTime updatedAt
    ) {
    }

    public record AtomVO(
            String id,
            String agentScope,
            String atomType,
            String sceneName,
            String content,
            String background,
            int priority,
            String sourceConvId,
            String sourceSessionId,
            String status,
            String supersededBy,
            int version,
            LocalDateTime createdAt,
            LocalDateTime updatedAt
    ) {
    }

    /** 手动新增回执：action = store/update/merge/skip，atom 在 skip 时为被命中的旧便签 */
    public record CreateAtomResultVO(AtomVO atom, String action, String message) {
    }

    public record OpLogVO(
            long id,
            String tenantId,
            String userId,
            String layer,
            String op,
            String targetId,
            String beforeJson,
            String afterJson,
            String reason,
            LocalDateTime createdAt
    ) {
    }
}
