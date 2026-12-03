package com.llmetor.dataagent.memory.adapter.pgnative;

import com.llmetor.dataagent.memory.config.MemoryProperties;
import com.llmetor.dataagent.memory.service.ChineseTokenizer;
import com.llmetor.dataagent.memory.service.MemoryQualityFilter;
import com.llmetor.dataagent.memory.service.MemoryToggleService;
import com.llmetor.dataagent.memory.spi.BootstrapContext;
import com.llmetor.dataagent.memory.spi.ClearReport;
import com.llmetor.dataagent.memory.spi.ConversationSnippet;
import com.llmetor.dataagent.memory.spi.LongTermMemoryPort;
import com.llmetor.dataagent.memory.spi.MemoryAtomHit;
import com.llmetor.dataagent.memory.spi.MemoryBootstrapCache;
import com.llmetor.dataagent.memory.spi.MemoryEmbeddingProvider;
import com.llmetor.dataagent.memory.spi.MemoryScope;
import com.llmetor.dataagent.memory.spi.SaveAtomRequest;
import com.llmetor.dataagent.memory.spi.SaveAtomResult;
import com.llmetor.dataagent.memory.spi.TurnRecord;
import com.llmetor.miniagentx.memory.MessageJsonSerializer;
import com.llmetor.miniagentx.utils.SnowflakeIdGenerator;
import lombok.extern.slf4j.Slf4j;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.Message;
import org.springframework.ai.chat.messages.UserMessage;
import org.springframework.jdbc.core.JdbcTemplate;

import java.sql.Timestamp;
import java.time.Instant;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

/**
 * PG 原生长期记忆引擎（L0 复用 agentx_session + L1 pgvector/trgm RRF 混合检索 + L2 场景 + L3 画像）。
 *
 * <p>全链路遵循 Fail-Open 纪律：读侧严格超时弃权返回空，写侧 0ms 异步入队。
 */
@Slf4j
public class PgNativeLongTermMemory implements LongTermMemoryPort {

    private static final double RRF_K = 60.0;

    private final JdbcTemplate jdbc;
    private final MemoryProperties properties;
    private final MemoryToggleService toggleService;
    private final MemoryEmbeddingProvider embeddingProvider;
    private final MemoryBootstrapCache bootstrapCache;
    private final boolean postgres;
    private final boolean pgvectorAvailable;
    private final boolean pgTrgmAvailable;
    private volatile MemoryCaptureDispatcher captureDispatcher;
    private volatile MemoryDistillPipeline distillPipeline;
    private final MessageJsonSerializer messageSerializer = new MessageJsonSerializer();

    public PgNativeLongTermMemory(JdbcTemplate jdbc,
                                  MemoryProperties properties,
                                  MemoryToggleService toggleService,
                                  MemoryEmbeddingProvider embeddingProvider,
                                  MemoryBootstrapCache bootstrapCache,
                                  boolean postgres) {
        this(jdbc, properties, toggleService, embeddingProvider, bootstrapCache, postgres, postgres, postgres);
    }

    public PgNativeLongTermMemory(JdbcTemplate jdbc,
                                  MemoryProperties properties,
                                  MemoryToggleService toggleService,
                                  MemoryEmbeddingProvider embeddingProvider,
                                  MemoryBootstrapCache bootstrapCache,
                                  boolean postgres,
                                  boolean pgvectorAvailable,
                                  boolean pgTrgmAvailable) {
        this.jdbc = jdbc;
        this.properties = properties;
        this.toggleService = toggleService;
        this.embeddingProvider = embeddingProvider;
        this.bootstrapCache = bootstrapCache;
        this.postgres = postgres;
        this.pgvectorAvailable = postgres && pgvectorAvailable;
        this.pgTrgmAvailable = postgres && pgTrgmAvailable;
    }

    public void setCaptureDispatcher(MemoryCaptureDispatcher captureDispatcher) {
        this.captureDispatcher = captureDispatcher;
    }

    /** Setter 注入（沿用 setCaptureDispatcher 模式，避免构造函数循环依赖） */
    public void setDistillPipeline(MemoryDistillPipeline distillPipeline) {
        this.distillPipeline = distillPipeline;
    }

    @Override
    public boolean isEffectiveEnabled(String tenantId, String userId) {
        return toggleService.isEffectiveEnabled(tenantId, userId);
    }

    @Override
    public BootstrapContext loadBootstrap(MemoryScope scope, int maxScenes, int maxPersonaChars) {
        if (scope == null || scope.userId().isEmpty() || !isEffectiveEnabled(scope.tenantId(), scope.userId())) {
            return BootstrapContext.EMPTY;
        }
        long timeoutMs = Math.max(200L, properties.getRecall().getBootstrapTimeoutMs());
        try {
            return CompletableFuture.supplyAsync(() -> doLoadBootstrap(scope, maxScenes, maxPersonaChars))
                    .orTimeout(timeoutMs, TimeUnit.MILLISECONDS)
                    .exceptionally(ex -> {
                        log.warn("[memory-pg] 开机加载记忆超时或异常，静默降级: userId={}, err={}",
                                scope.userId(), ex.getMessage());
                        return BootstrapContext.EMPTY;
                    })
                    .join();
        } catch (Exception e) {
            log.warn("[memory-pg] 开机加载记忆失败，静默降级: userId={}, err={}", scope.userId(), e.getMessage());
            return BootstrapContext.EMPTY;
        }
    }

    private BootstrapContext doLoadBootstrap(MemoryScope scope, int maxScenes, int maxPersonaChars) {
        String personaMd = "";
        List<String> personaRows = jdbc.query(
                "SELECT content_md FROM agentx_mem_persona WHERE tenant_id = ? AND user_id = ?",
                (rs, i) -> rs.getString(1), scope.tenantId(), scope.userId());
        if (!personaRows.isEmpty() && personaRows.get(0) != null) {
            personaMd = MemoryQualityFilter.truncate(personaRows.get(0), maxPersonaChars);
        }

        List<BootstrapContext.SceneNavItem> scenes;
        if (maxScenes <= 0) {
            scenes = List.of();
        } else if (scope.includeGlobal() && !"global".equals(scope.effectiveAgentScope())) {
            scenes = jdbc.query(
                    """
                    SELECT agent_scope, scene_name, summary, heat
                    FROM agentx_mem_scene
                    WHERE tenant_id = ? AND user_id = ? AND agent_scope IN (?, 'global')
                    ORDER BY CASE WHEN agent_scope = ? THEN 0 ELSE 1 END, heat DESC, updated_at DESC
                    LIMIT ?
                    """,
                    (rs, i) -> new BootstrapContext.SceneNavItem(
                            rs.getString(1), rs.getString(2), rs.getString(3), rs.getInt(4)),
                    scope.tenantId(), scope.userId(), scope.effectiveAgentScope(),
                    scope.effectiveAgentScope(), maxScenes);
        } else {
            scenes = jdbc.query(
                    """
                    SELECT agent_scope, scene_name, summary, heat
                    FROM agentx_mem_scene
                    WHERE tenant_id = ? AND user_id = ?
                    ORDER BY heat DESC, updated_at DESC
                    LIMIT ?
                    """,
                    (rs, i) -> new BootstrapContext.SceneNavItem(
                            rs.getString(1), rs.getString(2), rs.getString(3), rs.getInt(4)),
                    scope.tenantId(), scope.userId(), maxScenes);
        }

        Integer atomCnt = jdbc.queryForObject(
                "SELECT COUNT(*) FROM agentx_mem_atom WHERE tenant_id = ? AND user_id = ? AND status = 'active'",
                Integer.class, scope.tenantId(), scope.userId());
        Integer sceneCnt = jdbc.queryForObject(
                "SELECT COUNT(*) FROM agentx_mem_scene WHERE tenant_id = ? AND user_id = ?",
                Integer.class, scope.tenantId(), scope.userId());
        return new BootstrapContext(
                personaMd,
                scenes,
                atomCnt == null ? 0 : atomCnt,
                sceneCnt == null ? 0 : sceneCnt);
    }

    @Override
    public List<MemoryAtomHit> searchAtoms(MemoryScope scope, String query, int topK) {
        if (scope == null || scope.userId().isEmpty() || query == null || query.isBlank()) {
            return List.of();
        }
        if (!isEffectiveEnabled(scope.tenantId(), scope.userId())) {
            return List.of();
        }
        int effectiveTopK = topK > 0 ? topK : properties.getRecall().getAtomTopK();
        int candidateLimit = Math.max(effectiveTopK * 3, 15);
        long timeoutMs = Math.max(300L, properties.getRecall().getSearchTimeoutMs());

        try {
            CompletableFuture<List<MemoryAtomHit>> vecFuture = CompletableFuture
                    .supplyAsync(() -> searchByVector(scope, query, candidateLimit))
                    .exceptionally(ex -> {
                        log.debug("[memory-pg] 向量路召回降级空: {}", ex.getMessage());
                        return List.of();
                    });

            CompletableFuture<List<MemoryAtomHit>> kwFuture = CompletableFuture
                    .supplyAsync(() -> searchByKeywords(scope, query, candidateLimit))
                    .exceptionally(ex -> {
                        log.debug("[memory-pg] 关键词路召回降级空: {}", ex.getMessage());
                        return List.of();
                    });

            return CompletableFuture.allOf(vecFuture, kwFuture)
                    .thenApply(v -> mergeRrf(vecFuture.join(), kwFuture.join(), effectiveTopK))
                    .orTimeout(timeoutMs, TimeUnit.MILLISECONDS)
                    .exceptionally(ex -> {
                        log.warn("[memory-pg] 混合检索超时或异常，返回空集: userId={}, err={}",
                                scope.userId(), ex.getMessage());
                        return List.of();
                    })
                    .join();
        } catch (Exception e) {
            log.warn("[memory-pg] searchAtoms 异常，降级为空: {}", e.getMessage());
            return List.of();
        }
    }

    /** 路 A：pgvector 余弦向量检索（仅 PostgreSQL + vector 扩展 + EmbeddingProvider 可用时启用） */
    private List<MemoryAtomHit> searchByVector(MemoryScope scope, String query, int limit) {
        if (!pgvectorAvailable || embeddingProvider == null || !embeddingProvider.isAvailable()) {
            return List.of();
        }
        float[] vec = embeddingProvider.embed(query);
        if (vec == null || vec.length == 0) {
            return List.of();
        }
        String vecLiteral = toVectorLiteral(vec);
        String scopeClause = buildScopeFilterSql(scope);
        List<Object> params = new ArrayList<>();
        params.add(vecLiteral);
        params.add(scope.tenantId());
        params.add(scope.userId());
        addScopeFilterParams(scope, params);
        params.add(vecLiteral);
        params.add(limit);

        String sql = """
                SELECT id, agent_scope, atom_type, scene_name, content, background, priority,
                       source_conv_id, source_session_id, updated_at,
                       1.0 - (embedding <=> ?::vector) AS vec_score
                FROM agentx_mem_atom
                WHERE tenant_id = ? AND user_id = ? AND status = 'active'
                  AND embedding IS NOT NULL
                  %s
                ORDER BY embedding <=> ?::vector ASC
                LIMIT ?
                """.formatted(scopeClause);

        return jdbc.query(sql, (rs, i) -> new MemoryAtomHit(
                rs.getString("id"),
                rs.getString("agent_scope"),
                rs.getString("atom_type"),
                rs.getString("scene_name"),
                rs.getString("content"),
                rs.getString("background"),
                rs.getInt("priority"),
                rs.getDouble("vec_score"),
                rs.getString("source_conv_id"),
                rs.getString("source_session_id"),
                toLocalDateTime(rs.getTimestamp("updated_at"))
        ), params.toArray());
    }

    /** 路 B：分词 + pg_trgm / ILIKE 关键词精确路（PostgreSQL 与 H2 单测均可跑） */
    private List<MemoryAtomHit> searchByKeywords(MemoryScope scope, String query, int limit) {
        List<String> tokens = ChineseTokenizer.tokenize(query);
        String tokenizedQuery = tokens.isEmpty() ? query.trim() : String.join(" ", tokens);
        String scopeClause = buildScopeFilterSql(scope);

        if (postgres && pgTrgmAvailable) {
            StringBuilder likeOr = new StringBuilder();
            List<Object> params = new ArrayList<>();
            params.add(tokenizedQuery);
            params.add(scope.tenantId());
            params.add(scope.userId());
            addScopeFilterParams(scope, params);

            likeOr.append("(content ILIKE ? OR COALESCE(content_tokens, '') ILIKE ?");
            params.add("%" + query.trim() + "%");
            params.add("%" + query.trim() + "%");
            for (int i = 0; i < Math.min(tokens.size(), 6); i++) {
                likeOr.append(" OR COALESCE(content_tokens, '') ILIKE ?");
                params.add("%" + tokens.get(i) + "%");
            }
            likeOr.append(" OR similarity(COALESCE(content_tokens, ''), ?) > 0.05)");
            params.add(tokenizedQuery);
            params.add(limit);

            String sql = """
                    SELECT id, agent_scope, atom_type, scene_name, content, background, priority,
                           source_conv_id, source_session_id, updated_at,
                           similarity(COALESCE(content_tokens, ''), ?) AS kw_score
                    FROM agentx_mem_atom
                    WHERE tenant_id = ? AND user_id = ? AND status = 'active'
                      %s
                      AND %s
                    ORDER BY kw_score DESC, priority DESC, updated_at DESC
                    LIMIT ?
                    """.formatted(scopeClause, likeOr);

            return jdbc.query(sql, (rs, i) -> new MemoryAtomHit(
                    rs.getString("id"),
                    rs.getString("agent_scope"),
                    rs.getString("atom_type"),
                    rs.getString("scene_name"),
                    rs.getString("content"),
                    rs.getString("background"),
                    rs.getInt("priority"),
                    rs.getDouble("kw_score"),
                    rs.getString("source_conv_id"),
                    rs.getString("source_session_id"),
                    toLocalDateTime(rs.getTimestamp("updated_at"))
            ), params.toArray());
        }

        // H2 / 通用 SQL 退化路径：在应用层做分词命中打分
        List<Object> params = new ArrayList<>();
        params.add(scope.tenantId());
        params.add(scope.userId());
        addScopeFilterParams(scope, params);
        String sql = """
                SELECT id, agent_scope, atom_type, scene_name, content, background, priority,
                       content_tokens, source_conv_id, source_session_id, updated_at
                FROM agentx_mem_atom
                WHERE tenant_id = ? AND user_id = ? AND status = 'active'
                  %s
                ORDER BY priority DESC, updated_at DESC
                LIMIT 100
                """.formatted(scopeClause);

        List<MemoryAtomHit> scored = new ArrayList<>();
        jdbc.query(sql, rs -> {
            String content = rs.getString("content");
            String tokenStr = rs.getString("content_tokens");
            String haystack = ((content == null ? "" : content) + " " + (tokenStr == null ? "" : tokenStr))
                    .toLowerCase(Locale.ROOT);
            int hits = 0;
            if (haystack.contains(query.trim().toLowerCase(Locale.ROOT))) {
                hits += 2;
            }
            for (String tok : tokens) {
                if (haystack.contains(tok)) {
                    hits++;
                }
            }
            if (hits > 0) {
                scored.add(new MemoryAtomHit(
                        rs.getString("id"),
                        rs.getString("agent_scope"),
                        rs.getString("atom_type"),
                        rs.getString("scene_name"),
                        content,
                        rs.getString("background"),
                        rs.getInt("priority"),
                        (double) hits,
                        rs.getString("source_conv_id"),
                        rs.getString("source_session_id"),
                        toLocalDateTime(rs.getTimestamp("updated_at"))));
            }
        }, params.toArray());
        scored.sort(Comparator.comparingDouble(MemoryAtomHit::score).reversed()
                .thenComparing(MemoryAtomHit::priority, Comparator.reverseOrder()));
        return scored.size() > limit ? scored.subList(0, limit) : scored;
    }

    /** Java 侧 RRF 融合（k=60）并按字符预算截断 */
    private List<MemoryAtomHit> mergeRrf(List<MemoryAtomHit> vecHits, List<MemoryAtomHit> kwHits, int topK) {
        Map<String, MemoryAtomHit> byId = new LinkedHashMap<>();
        Map<String, Double> scores = new LinkedHashMap<>();

        for (int i = 0; i < vecHits.size(); i++) {
            MemoryAtomHit hit = vecHits.get(i);
            byId.putIfAbsent(hit.id(), hit);
            scores.merge(hit.id(), 1.0 / (RRF_K + i + 1), Double::sum);
        }
        for (int i = 0; i < kwHits.size(); i++) {
            MemoryAtomHit hit = kwHits.get(i);
            byId.putIfAbsent(hit.id(), hit);
            scores.merge(hit.id(), 1.0 / (RRF_K + i + 1), Double::sum);
        }

        List<MemoryAtomHit> ranked = new ArrayList<>(byId.size());
        for (Map.Entry<String, Double> e : scores.entrySet()) {
            MemoryAtomHit base = byId.get(e.getKey());
            ranked.add(new MemoryAtomHit(
                    base.id(), base.agentScope(), base.atomType(), base.sceneName(),
                    base.content(), base.background(), base.priority(), e.getValue(),
                    base.sourceConvId(), base.sourceSessionId(), base.updatedAt()));
        }
        ranked.sort(Comparator.comparingDouble(MemoryAtomHit::score).reversed()
                .thenComparing(MemoryAtomHit::priority, Comparator.reverseOrder()));

        int maxChars = Math.max(200, properties.getRecall().getMaxTotalRecallChars());
        List<MemoryAtomHit> result = new ArrayList<>();
        int totalChars = 0;
        for (MemoryAtomHit hit : ranked) {
            if (result.size() >= topK) {
                break;
            }
            int len = (hit.content() == null ? 0 : hit.content().length())
                    + (hit.background() == null ? 0 : hit.background().length());
            if (!result.isEmpty() && totalChars + len > maxChars) {
                break;
            }
            result.add(hit);
            totalChars += len;
        }
        return result;
    }

    @Override
    public Optional<String> readScene(MemoryScope scope, String sceneName) {
        if (scope == null || scope.userId().isEmpty() || sceneName == null || sceneName.isBlank()) {
            return Optional.empty();
        }
        if (!isEffectiveEnabled(scope.tenantId(), scope.userId())) {
            return Optional.empty();
        }
        long timeoutMs = Math.max(300L, properties.getRecall().getSearchTimeoutMs());
        try {
            return CompletableFuture.supplyAsync(() -> doReadScene(scope, sceneName))
                    .orTimeout(timeoutMs, TimeUnit.MILLISECONDS)
                    .exceptionally(ex -> {
                        log.warn("[memory-pg] 读取 L2 场景超时或异常（降级返回空）: sceneName={}, err={}",
                                sceneName, ex.getMessage());
                        return Optional.empty();
                    })
                    .join();
        } catch (Exception e) {
            log.warn("[memory-pg] readScene 异常（降级返回空）: {}", e.getMessage());
            return Optional.empty();
        }
    }

    private Optional<String> doReadScene(MemoryScope scope, String sceneName) {
        List<Map<String, Object>> rows = jdbc.queryForList(
                """
                SELECT id, content_md FROM agentx_mem_scene
                WHERE tenant_id = ? AND user_id = ? AND scene_name = ?
                ORDER BY CASE WHEN agent_scope = ? THEN 0 WHEN agent_scope = 'global' THEN 1 ELSE 2 END,
                         updated_at DESC
                LIMIT 1
                """,
                scope.tenantId(), scope.userId(), sceneName.trim(), scope.effectiveAgentScope());
        if (rows.isEmpty()) {
            return Optional.empty();
        }
        String id = String.valueOf(rows.get(0).get("id"));
        String md = String.valueOf(rows.get(0).get("content_md"));
        try {
            jdbc.update("UPDATE agentx_mem_scene SET heat = heat + 1 WHERE id = ?", id);
        } catch (Exception ignored) {
        }
        return Optional.ofNullable(md);
    }

    @Override
    public List<ConversationSnippet> searchHistory(MemoryScope scope, String query, int topK) {
        if (scope == null || scope.userId().isEmpty() || query == null || query.isBlank()) {
            return List.of();
        }
        if (!isEffectiveEnabled(scope.tenantId(), scope.userId())) {
            return List.of();
        }
        long timeoutMs = Math.max(300L, properties.getRecall().getSearchTimeoutMs());
        try {
            return CompletableFuture.supplyAsync(() -> doSearchHistory(scope, query, topK))
                    .orTimeout(timeoutMs, TimeUnit.MILLISECONDS)
                    .exceptionally(ex -> {
                        log.warn("[memory-pg] L0 历史检索超时或异常（降级返回空）: userId={}, err={}",
                                scope.userId(), ex.getMessage());
                        return List.of();
                    })
                    .join();
        } catch (Exception e) {
            log.warn("[memory-pg] L0 历史检索异常（降级返回空）: userId={}, err={}", scope.userId(), e.getMessage());
            return List.of();
        }
    }

    private List<ConversationSnippet> doSearchHistory(MemoryScope scope, String query, int topK) {
        int limit = topK > 0 ? topK : 5;
        List<String> tokens = ChineseTokenizer.tokenize(query);
        String qLower = query.trim().toLowerCase(Locale.ROOT);

        List<Map<String, Object>> rows = jdbc.queryForList(
                """
                SELECT s.conversation_id, s.session_id, s.item_index, s.state_data, s.created_at
                FROM agentx_session s
                WHERE s.state_key = 'original_messages'
                  AND EXISTS (
                      SELECT 1 FROM agentx_conversation c
                      WHERE c.user_id = ?
                        AND (s.conversation_id = c.conversation_id
                             OR s.conversation_id LIKE c.conversation_id || '::%')
                  )
                ORDER BY s.created_at DESC, s.item_index DESC
                LIMIT 80
                """,
                scope.userId());

        record ScoredSnippet(ConversationSnippet snippet, int score) {
        }
        List<ScoredSnippet> matched = new ArrayList<>();
        for (Map<String, Object> row : rows) {
            String stateData = (String) row.get("state_data");
            if (stateData == null || stateData.isBlank()) {
                continue;
            }
            // 未包含转义 unicode 时先做 O(N) 原串预过滤，跳过大 JSON 反序列化开销
            if (!stateData.contains("\\u") && !rawTextMightMatch(stateData, qLower, tokens)) {
                continue;
            }
            List<Message> msgs = messageSerializer.fromJsonArray(stateData);
            for (Message msg : msgs) {
                String role;
                String text;
                if (msg instanceof UserMessage um) {
                    role = "user";
                    text = um.getText();
                } else if (msg instanceof AssistantMessage am) {
                    role = "assistant";
                    text = am.getText();
                } else {
                    continue;
                }
                if (text == null || text.isBlank() || MemoryQualityFilter.containsSensitiveOrInjection(text)) {
                    continue;
                }
                String textLower = text.toLowerCase(Locale.ROOT);
                int score = textLower.contains(qLower) ? 3 : 0;
                for (String tok : tokens) {
                    if (textLower.contains(tok)) {
                        score++;
                    }
                }
                if (score > 0) {
                    matched.add(new ScoredSnippet(new ConversationSnippet(
                            (String) row.get("conversation_id"),
                            (String) row.get("session_id"),
                            ((Number) row.get("item_index")).intValue(),
                            role,
                            MemoryQualityFilter.truncate(text, 400),
                            toLocalDateTime((Timestamp) row.get("created_at"))), score));
                }
            }
        }
        matched.sort(Comparator.comparingInt(ScoredSnippet::score).reversed());
        List<ConversationSnippet> out = new ArrayList<>();
        for (int i = 0; i < Math.min(limit, matched.size()); i++) {
            out.add(matched.get(i).snippet());
        }
        return out;
    }

    private static boolean rawTextMightMatch(String stateData, String qLower, List<String> tokens) {
        String lower = stateData.toLowerCase(Locale.ROOT);
        if (lower.contains(qLower)) {
            return true;
        }
        for (String tok : tokens) {
            if (lower.contains(tok)) {
                return true;
            }
        }
        return false;
    }

    @Override
    public void onTurnCompleted(TurnRecord turn) {
        if (turn == null || turn.userId() == null || turn.userId().isBlank()) {
            return;
        }
        if (!"completed".equals(turn.status())) {
            return;
        }
        MemoryProperties.AgentMemoryPolicy policy = properties.policyFor(turn.agentCode());
        if ("none".equalsIgnoreCase(policy.getCaptureMode())) {
            return;
        }
        if (!isEffectiveEnabled(turn.tenantId(), turn.userId())) {
            return;
        }
        MemoryCaptureDispatcher dispatcher = this.captureDispatcher;
        if (dispatcher != null) {
            dispatcher.submit(turn);
        }
    }

    @Override
    public SaveAtomResult saveAtom(MemoryScope scope, SaveAtomRequest request) {
        if (scope == null || scope.userId().isEmpty() || request == null || request.content().isBlank()) {
            return SaveAtomResult.rejected("参数不完整，未保存");
        }
        if (!isEffectiveEnabled(scope.tenantId(), scope.userId())) {
            return SaveAtomResult.disabled();
        }
        MemoryDistillPipeline pipeline = this.distillPipeline;
        if (pipeline == null) {
            return SaveAtomResult.error("记忆引擎尚未就绪，请稍后重试");
        }
        try {
            SaveAtomResult result = pipeline.saveExplicitAtom(scope, request);
            bootstrapCache.evictByUser(scope.tenantId(), scope.userId());
            if (result.saved() && captureDispatcher != null) {
                captureDispatcher.submitSceneMaintenance(
                        scope.tenantId(), scope.userId(), result.agentScope(), result.sceneName());
            }
            return result;
        } catch (Exception e) {
            log.warn("[memory-pg] 显式主动存档失败（降级返回失败回执）: userId={}, err={}",
                    scope.userId(), e.getMessage());
            return SaveAtomResult.error("记忆保存降级失败");
        }
    }

    @Override
    public ClearReport clearUserMemory(String tenantId, String userId) {
        String tid = (tenantId == null || tenantId.isBlank()) ? "0" : tenantId.trim();
        String uid = userId == null ? "" : userId.trim();
        if (uid.isEmpty()) {
            return ClearReport.ZERO;
        }
        int atoms = jdbc.update("DELETE FROM agentx_mem_atom WHERE tenant_id = ? AND user_id = ?", tid, uid);
        int scenes = jdbc.update("DELETE FROM agentx_mem_scene WHERE tenant_id = ? AND user_id = ?", tid, uid);
        int persona = jdbc.update("DELETE FROM agentx_mem_persona WHERE tenant_id = ? AND user_id = ?", tid, uid);
        int ckpts = jdbc.update("DELETE FROM agentx_mem_checkpoint WHERE tenant_id = ? AND user_id = ?", tid, uid);
        bootstrapCache.evictByUser(tid, uid);
        try {
            jdbc.update(
                    "INSERT INTO agentx_mem_op_log (id, tenant_id, user_id, layer, op, target_id, reason, created_at) "
                            + "VALUES (?, ?, ?, 'clear', 'clear', ?, ?, ?)",
                    SnowflakeIdGenerator.nextId(), tid, uid, uid,
                    "一键遗忘清空用户记忆: atoms=" + atoms + ", scenes=" + scenes + ", persona=" + persona,
                    Timestamp.from(Instant.now()));
        } catch (Exception ignored) {
        }
        log.info("[memory-pg] 用户记忆已清空: tenantId={}, userId={}, atoms={}, scenes={}, persona={}",
                tid, uid, atoms, scenes, persona);
        return new ClearReport(atoms, scenes, persona, ckpts);
    }

    private String buildScopeFilterSql(MemoryScope scope) {
        String effScope = scope.effectiveAgentScope();
        if (scope.includeGlobal() && !"global".equals(effScope)) {
            return "AND agent_scope IN (?, 'global')";
        }
        if (!scope.includeGlobal()) {
            return "AND agent_scope = ?";
        }
        return "";
    }

    private void addScopeFilterParams(MemoryScope scope, List<Object> params) {
        String effScope = scope.effectiveAgentScope();
        if (scope.includeGlobal() && !"global".equals(effScope)) {
            params.add(effScope);
        } else if (!scope.includeGlobal()) {
            params.add(effScope);
        }
    }

    public static String toVectorLiteral(float[] vec) {
        if (vec == null || vec.length == 0) {
            return null;
        }
        StringBuilder sb = new StringBuilder(vec.length * 8 + 2);
        sb.append('[');
        for (int i = 0; i < vec.length; i++) {
            if (i > 0) {
                sb.append(',');
            }
            sb.append(vec[i]);
        }
        sb.append(']');
        return sb.toString();
    }

    private static LocalDateTime toLocalDateTime(Timestamp ts) {
        return ts == null ? null : ts.toLocalDateTime();
    }
}
