package com.llmetor.dataagent.memory.adapter.pgnative;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.llmetor.dataagent.memory.config.MemoryProperties;
import com.llmetor.dataagent.memory.service.ChineseTokenizer;
import com.llmetor.dataagent.memory.service.MemoryPromptTemplates;
import com.llmetor.dataagent.memory.service.MemoryQualityFilter;
import com.llmetor.dataagent.memory.service.MemoryResilientChatExecutor;
import com.llmetor.dataagent.memory.service.MemoryToggleService;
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
import org.springframework.ai.chat.messages.Message;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.sql.Timestamp;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.ReentrantLock;

/**
 * 后台记忆蒸馏管线：L0 原话游标读取 → L1 两阶段冲突四决策 → L2 红橙黄场景聚合 → L3 画像重写。
 */
@Slf4j
public class MemoryDistillPipeline {

    private static final int USER_LOCK_STRIPES = 64;

    private final JdbcTemplate jdbc;
    private final MemoryProperties properties;
    private final MemoryToggleService toggleService;
    private final MemoryResilientChatExecutor chatExecutor;
    private final MemoryEmbeddingProvider embeddingProvider;
    private final PgNativeLongTermMemory memoryPort;
    private final MemoryBootstrapCache bootstrapCache;
    private final boolean postgres;
    private final boolean pgvectorAvailable;
    private final TransactionTemplate txTemplate;
    private final ReentrantLock[] userLocks;
    private final ObjectMapper objectMapper = new ObjectMapper();
    private final MessageJsonSerializer messageSerializer = new MessageJsonSerializer();

    public MemoryDistillPipeline(JdbcTemplate jdbc,
                                 MemoryProperties properties,
                                 MemoryToggleService toggleService,
                                 MemoryResilientChatExecutor chatExecutor,
                                 MemoryEmbeddingProvider embeddingProvider,
                                 PgNativeLongTermMemory memoryPort,
                                 MemoryBootstrapCache bootstrapCache,
                                 boolean postgres) {
        this(jdbc, properties, toggleService, chatExecutor, embeddingProvider,
                memoryPort, bootstrapCache, postgres, postgres);
    }

    public MemoryDistillPipeline(JdbcTemplate jdbc,
                                 MemoryProperties properties,
                                 MemoryToggleService toggleService,
                                 MemoryResilientChatExecutor chatExecutor,
                                 MemoryEmbeddingProvider embeddingProvider,
                                 PgNativeLongTermMemory memoryPort,
                                 MemoryBootstrapCache bootstrapCache,
                                 boolean postgres,
                                 boolean pgvectorAvailable) {
        this.jdbc = jdbc;
        this.properties = properties;
        this.toggleService = toggleService;
        this.chatExecutor = chatExecutor;
        this.embeddingProvider = embeddingProvider;
        this.memoryPort = memoryPort;
        this.bootstrapCache = bootstrapCache;
        this.postgres = postgres;
        this.pgvectorAvailable = postgres && pgvectorAvailable;
        this.txTemplate = jdbc.getDataSource() != null
                ? new TransactionTemplate(new DataSourceTransactionManager(jdbc.getDataSource()))
                : null;
        this.userLocks = new ReentrantLock[USER_LOCK_STRIPES];
        for (int i = 0; i < USER_LOCK_STRIPES; i++) {
            this.userLocks[i] = new ReentrantLock();
        }
    }

    private ReentrantLock lockFor(String tenantId, String userId) {
        String key = (tenantId == null ? "0" : tenantId) + ":" + (userId == null ? "" : userId);
        return userLocks[Math.floorMod(key.hashCode(), USER_LOCK_STRIPES)];
    }

    /** 收到终态轮次后先推进 pending_turns，再按暖启动/稳态门槛决定是否立即蒸馏 */
    public void processTurn(TurnRecord turn) {
        if (turn == null || turn.conversationId() == null || turn.conversationId().isBlank()) {
            return;
        }
        if (!toggleService.isEffectiveEnabled(turn.tenantId(), turn.userId())) {
            return;
        }
        ReentrantLock lock = lockFor(turn.tenantId(), turn.userId());
        lock.lock();
        try {
            String agentScope = toAgentScope(turn.agentCode());
            Checkpoint ckpt = upsertAndIncrementCheckpoint(turn.conversationId(), turn.tenantId(), turn.userId(), agentScope);
            if (!shouldTrigger(ckpt)) {
                return;
            }
            distillConversation(ckpt, turn.sessionId());
        } finally {
            lock.unlock();
        }
    }

    /** SweepJob 空闲兜底调用 */
    public boolean flushIdleConversation(String conversationId) {
        List<Checkpoint> rows = loadCheckpoint(conversationId);
        if (rows.isEmpty()) {
            return false;
        }
        Checkpoint pre = rows.get(0);
        if (pre.pendingTurns() <= 0 || !toggleService.isEffectiveEnabled(pre.tenantId(), pre.userId())) {
            return false;
        }
        ReentrantLock lock = lockFor(pre.tenantId(), pre.userId());
        lock.lock();
        try {
            List<Checkpoint> latest = loadCheckpoint(conversationId);
            if (latest.isEmpty()) {
                return false;
            }
            Checkpoint ckpt = latest.get(0);
            if (ckpt.pendingTurns() <= 0 || !toggleService.isEffectiveEnabled(ckpt.tenantId(), ckpt.userId())) {
                return false;
            }
            return distillConversation(ckpt, null);
        } finally {
            lock.unlock();
        }
    }

    private List<Checkpoint> loadCheckpoint(String conversationId) {
        return jdbc.query(
                "SELECT conversation_id, tenant_id, user_id, agent_scope, last_extracted_seq, pending_turns, extract_batches "
                        + "FROM agentx_mem_checkpoint WHERE conversation_id = ?",
                (rs, i) -> new Checkpoint(
                        rs.getString(1), rs.getString(2), rs.getString(3), rs.getString(4),
                        rs.getInt(5), rs.getInt(6), rs.getInt(7)),
                conversationId);
    }

    boolean distillConversation(Checkpoint ckpt, String sourceSessionId) {
        List<SessionItem> allItems = loadOriginalItems(ckpt.conversationId());
        if (allItems.isEmpty()) {
            resetCheckpointPending(ckpt.conversationId(), ckpt.lastExtractedSeq(), false, 0);
            return false;
        }

        int lastSeq = ckpt.lastExtractedSeq();
        List<SessionItem> newItems = allItems.stream().filter(it -> it.itemIndex() > lastSeq).toList();
        if (newItems.isEmpty()) {
            resetCheckpointPending(ckpt.conversationId(), lastSeq, false, 0);
            return false;
        }

        // P1-6: 先过滤出有意义的 User/Assistant 原话，再做批窗口切片，防止 ToolResponse 挤掉用户原话
        List<RenderedItem> meaningfulNew = new ArrayList<>();
        for (SessionItem item : newItems) {
            String rendered = MemoryQualityFilter.sanitizeSingleMessage(item.message());
            if (rendered != null) {
                meaningfulNew.add(new RenderedItem(item, rendered));
            }
        }

        int tailSeq = newItems.get(newItems.size() - 1).itemIndex();
        if (meaningfulNew.isEmpty()) {
            resetCheckpointPending(ckpt.conversationId(), tailSeq, false, 0);
            return false;
        }

        int maxBatchMsgs = Math.max(2, properties.getDistill().getBatchWindowMessages());
        int bgLimit = Math.max(0, properties.getDistill().getBackgroundContextMessages());
        int conflictTopK = Math.max(1, properties.getDistill().getConflictRecallTopK());
        MemoryScope searchScope = new MemoryScope(
                ckpt.tenantId(), ckpt.userId(), ckpt.agentScope(), ckpt.conversationId(), true);

        // 先按顺序分批消化（单次最多连续处理 3 批），未消化完仅推进到已处理游标并保留 pending_turns=1 供兜底
        Set<String> touchedScenes = new LinkedHashSet<>();
        int cursor = 0;
        int batchesRun = 0;
        while (cursor < meaningfulNew.size() && batchesRun < 3) {
            int end = Math.min(meaningfulNew.size(), cursor + maxBatchMsgs);
            List<RenderedItem> batch = meaningfulNew.subList(cursor, end);
            int batchEndSeq = batch.get(batch.size() - 1).item().itemIndex();
            int batchStartSeq = batch.get(0).item().itemIndex();

            List<String> bgLines = collectBackgroundLines(allItems, batchStartSeq, bgLimit);
            List<String> targetLines = batch.stream().map(RenderedItem::line).toList();
            String effectiveSessionId = sourceSessionId != null
                    ? sourceSessionId
                    : batch.get(batch.size() - 1).item().sessionId();

            List<CandidateAtom> candidates = extractL1Candidates(ckpt.agentScope(), bgLines, targetLines);
            for (CandidateAtom cand : candidates) {
                List<MemoryAtomHit> existing = memoryPort.searchAtoms(searchScope, cand.content(), conflictTopK);
                ConflictOutcome outcome = applyConflictDecision(ckpt, effectiveSessionId, cand, existing);
                if (outcome.sceneName() != null && !outcome.sceneName().isBlank()) {
                    touchedScenes.add(outcome.sceneName());
                }
            }

            cursor = end;
            batchesRun++;
            boolean hasMore = cursor < meaningfulNew.size();
            int nextSeq = hasMore ? batchEndSeq : tailSeq;
            resetCheckpointPending(ckpt.conversationId(), nextSeq, batchesRun == 1, hasMore ? 1 : 0);
        }

        // L2 场景聚合与红橙黄防膨胀
        for (String sceneName : touchedScenes) {
            aggregateScene(ckpt.tenantId(), ckpt.userId(), ckpt.agentScope(), sceneName);
        }
        if (!touchedScenes.isEmpty()) {
            enforceL2SceneBudget(ckpt.tenantId(), ckpt.userId());
        }

        // L3 画像重写
        maybeRewritePersona(ckpt.tenantId(), ckpt.userId());
        return true;
    }

    private List<String> collectBackgroundLines(List<SessionItem> allItems, int beforeSeq, int bgLimit) {
        if (bgLimit <= 0) {
            return List.of();
        }
        List<String> allBg = new ArrayList<>();
        for (SessionItem item : allItems) {
            if (item.itemIndex() < beforeSeq) {
                String rendered = MemoryQualityFilter.sanitizeSingleMessage(item.message());
                if (rendered != null) {
                    allBg.add(rendered);
                }
            }
        }
        if (allBg.size() > bgLimit) {
            return allBg.subList(allBg.size() - bgLimit, allBg.size());
        }
        return allBg;
    }

    private List<CandidateAtom> extractL1Candidates(String agentScope, List<String> bgLines, List<String> targetLines) {
        String prompt = MemoryPromptTemplates.buildL1ExtractPrompt(agentScope, bgLines, targetLines);
        Optional<String> jsonOpt = chatExecutor.callJson(prompt);
        if (jsonOpt.isEmpty()) {
            return List.of();
        }
        try {
            JsonNode root = objectMapper.readTree(extractJsonArray(jsonOpt.get()));
            if (!root.isArray()) {
                return List.of();
            }
            int limit = Math.max(1, properties.getDistill().getMaxAtomsPerBatch());
            List<CandidateAtom> out = new ArrayList<>();
            for (JsonNode node : root) {
                if (out.size() >= limit) {
                    break;
                }
                String content = node.path("content").asText("").trim();
                if (!MemoryQualityFilter.isValidAtomCandidate(content)) {
                    continue;
                }
                String atomType = normalizeAtomType(node.path("atomType").asText("episodic"));
                String sceneName = MemoryQualityFilter.truncate(node.path("sceneName").asText("通用习惯").trim(), 80);
                if (sceneName.isEmpty()) {
                    sceneName = "通用习惯";
                }
                String bg = MemoryQualityFilter.truncate(node.path("background").asText("").trim(), 300);
                int priority = Math.max(1, Math.min(100, node.path("priority").asInt(50)));
                out.add(new CandidateAtom(atomType, sceneName, content, bg, priority));
            }
            return out;
        } catch (Exception e) {
            log.warn("[memory-distill] L1 提取结果解析失败（跳过本批）: err={}", e.getMessage());
            return List.of();
        }
    }

    /** 冲突四决策结构化结果：供显式存档回执精确返回 action 与生效便签 ID */
    record ConflictOutcome(String action, String atomId, String sceneName, String finalContent) {
    }

    private ConflictOutcome applyConflictDecision(Checkpoint ckpt,
                                                  String sessionId,
                                                  CandidateAtom cand,
                                                  List<MemoryAtomHit> existing) {
        if (existing.isEmpty()) {
            String id = insertAtom(ckpt, sessionId, cand.atomType(), cand.sceneName(), cand.content(), cand.background(),
                    cand.priority(), 1, "store", "无相似旧便签，直接新增");
            return new ConflictOutcome("store", id, cand.sceneName(), cand.content());
        }

        String prompt = MemoryPromptTemplates.buildL1ConflictPrompt(
                cand.atomType(), cand.sceneName(), cand.content(), cand.background(), existing);
        Optional<String> jsonOpt = chatExecutor.callJson(prompt);
        if (jsonOpt.isEmpty()) {
            String id = insertAtom(ckpt, sessionId, cand.atomType(), cand.sceneName(), cand.content(), cand.background(),
                    cand.priority(), 1, "store", "冲突模型不可用，保守新增");
            return new ConflictOutcome("store", id, cand.sceneName(), cand.content());
        }

        try {
            JsonNode node = objectMapper.readTree(extractJsonObject(jsonOpt.get()));
            String action = node.path("action").asText("store").trim().toLowerCase();
            String targetId = node.path("targetId").isNull() ? "" : node.path("targetId").asText("").trim();
            String mergedContent = node.path("mergedContent").isNull() ? "" : node.path("mergedContent").asText("").trim();
            String mergedBg = node.path("mergedBackground").isNull() ? "" : node.path("mergedBackground").asText("").trim();
            String sceneName = node.path("sceneName").isNull() ? "" : node.path("sceneName").asText("").trim();
            String reason = node.path("reason").asText("");

            String effScene = sceneName.isEmpty() ? cand.sceneName() : MemoryQualityFilter.truncate(sceneName, 80);
            String effContent = (!mergedContent.isEmpty() && MemoryQualityFilter.isValidAtomCandidate(mergedContent))
                    ? mergedContent : cand.content();
            String effBg = mergedBg.isEmpty() ? cand.background() : MemoryQualityFilter.truncate(mergedBg, 300);

            boolean validTarget = !targetId.isEmpty() && existing.stream().anyMatch(e -> e.id().equals(targetId));

            switch (action) {
                case "skip" -> {
                    writeOpLog(ckpt.tenantId(), ckpt.userId(), "l1", "skip",
                            validTarget ? targetId : null, null, null, reason);
                    String hitId = validTarget ? targetId : existing.get(0).id();
                    MemoryAtomHit hit = existing.stream().filter(e -> e.id().equals(hitId)).findFirst().orElse(existing.get(0));
                    return new ConflictOutcome("skip", hitId, hit.sceneName(), hit.content());
                }
                case "update" -> {
                    if (!validTarget) {
                        String id = insertAtom(ckpt, sessionId, cand.atomType(), effScene, effContent, effBg,
                                cand.priority(), 1, "store", reason);
                        return new ConflictOutcome("store", id, effScene, effContent);
                    }
                    int oldVersion = existing.stream().filter(e -> e.id().equals(targetId))
                            .mapToInt(e -> 1).findFirst().orElse(1);
                    // 查真实旧版本号
                    Integer dbVer = queryAtomVersion(targetId);
                    int nextVer = (dbVer == null ? oldVersion : dbVer) + 1;
                    String newId = insertAtom(ckpt, sessionId, cand.atomType(), effScene, effContent, effBg,
                            cand.priority(), nextVer, "update", reason);
                    jdbc.update(
                            "UPDATE agentx_mem_atom SET status = 'superseded', superseded_by = ?, updated_at = ? WHERE id = ?",
                            newId, Timestamp.from(Instant.now()), targetId);
                    return new ConflictOutcome("update", newId, effScene, effContent);
                }
                case "merge" -> {
                    if (!validTarget) {
                        String id = insertAtom(ckpt, sessionId, cand.atomType(), effScene, effContent, effBg,
                                cand.priority(), 1, "store", reason);
                        return new ConflictOutcome("store", id, effScene, effContent);
                    }
                    String tokens = ChineseTokenizer.tokenizeToString(effContent + " " + effBg);
                    String vecLiteral = pgvectorAvailable
                            ? embedLiteral(effContent + (effBg.isEmpty() ? "" : " " + effBg))
                            : null;
                    Timestamp now = Timestamp.from(Instant.now());
                    if (pgvectorAvailable && vecLiteral != null) {
                        jdbc.update(
                                """
                                UPDATE agentx_mem_atom
                                SET content = ?, background = ?, scene_name = ?, content_tokens = ?,
                                    embedding = ?::vector,
                                    version = version + 1, updated_at = ?
                                WHERE id = ?
                                """,
                                effContent, effBg, effScene, tokens, vecLiteral, now, targetId);
                    } else {
                        jdbc.update(
                                """
                                UPDATE agentx_mem_atom
                                SET content = ?, background = ?, scene_name = ?, content_tokens = ?,
                                    embedding = NULL,
                                    version = version + 1, updated_at = ?
                                WHERE id = ?
                                """,
                                effContent, effBg, effScene, tokens, now, targetId);
                    }
                    writeOpLog(ckpt.tenantId(), ckpt.userId(), "l1", "merge",
                            targetId, null, effContent, reason);
                    return new ConflictOutcome("merge", targetId, effScene, effContent);
                }
                default -> {
                    String id = insertAtom(ckpt, sessionId, cand.atomType(), effScene, effContent, effBg,
                            cand.priority(), 1, "store", reason);
                    return new ConflictOutcome("store", id, effScene, effContent);
                }
            }
        } catch (Exception e) {
            log.warn("[memory-distill] 冲突决策解析失败，按新增落库: err={}", e.getMessage());
            String id = insertAtom(ckpt, sessionId, cand.atomType(), cand.sceneName(), cand.content(), cand.background(),
                    cand.priority(), 1, "store", "冲突解析异常保底新增");
            return new ConflictOutcome("store", id, cand.sceneName(), cand.content());
        }
    }

    private String insertAtom(Checkpoint ckpt,
                              String sessionId,
                              String atomType,
                              String sceneName,
                              String content,
                              String background,
                              int priority,
                              int version,
                              String op,
                              String reason) {
        String id = "atc_" + UUID.randomUUID().toString().replace("-", "").substring(0, 16);
        String tokens = ChineseTokenizer.tokenizeToString(content + " " + (background == null ? "" : background));
        String vecLiteral = pgvectorAvailable
                ? embedLiteral(content + (background == null || background.isBlank() ? "" : " " + background))
                : null;
        Timestamp now = Timestamp.from(Instant.now());
        if (pgvectorAvailable && vecLiteral != null) {
            jdbc.update(
                    """
                    INSERT INTO agentx_mem_atom (
                        id, tenant_id, user_id, agent_scope, atom_type, scene_name,
                        content, background, priority, embedding, content_tokens,
                        source_conv_id, source_session_id, status, version, created_at, updated_at
                    ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?::vector, ?, ?, ?, 'active', ?, ?, ?)
                    """,
                    id, ckpt.tenantId(), ckpt.userId(), ckpt.agentScope(), atomType, sceneName,
                    content, background, priority, vecLiteral, tokens,
                    ckpt.conversationId(), sessionId, version, now, now);
        } else {
            jdbc.update(
                    """
                    INSERT INTO agentx_mem_atom (
                        id, tenant_id, user_id, agent_scope, atom_type, scene_name,
                        content, background, priority, embedding, content_tokens,
                        source_conv_id, source_session_id, status, version, created_at, updated_at
                    ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, NULL, ?, ?, ?, 'active', ?, ?, ?)
                    """,
                    id, ckpt.tenantId(), ckpt.userId(), ckpt.agentScope(), atomType, sceneName,
                    content, background, priority, tokens,
                    ckpt.conversationId(), sessionId, version, now, now);
        }
        writeOpLog(ckpt.tenantId(), ckpt.userId(), "l1", op, id, null, content, reason);
        return id;
    }

    /** 人工编辑/删除 L1 便签后同步刷新受影响的 L2 场景与 L3 画像 */
    public void syncAfterAtomMutation(String tenantId, String userId, String agentScope, String sceneName) {
        if (userId == null || userId.isBlank()) {
            return;
        }
        String tid = (tenantId == null || tenantId.isBlank()) ? "0" : tenantId.trim();
        String uid = userId.trim();
        if (!toggleService.isEffectiveEnabled(tid, uid)) {
            return;
        }
        ReentrantLock lock = lockFor(tid, uid);
        lock.lock();
        try {
            if (agentScope != null && !agentScope.isBlank() && sceneName != null && !sceneName.isBlank()) {
                Integer remain = jdbc.queryForObject(
                        "SELECT COUNT(*) FROM agentx_mem_atom WHERE tenant_id = ? AND user_id = ? "
                                + "AND agent_scope = ? AND scene_name = ? AND status = 'active'",
                        Integer.class, tid, uid, agentScope, sceneName);
                if (remain != null && remain > 0) {
                    aggregateScene(tid, uid, agentScope, sceneName);
                } else {
                    jdbc.update(
                            "DELETE FROM agentx_mem_scene WHERE tenant_id = ? AND user_id = ? AND agent_scope = ? AND scene_name = ?",
                            tid, uid, agentScope, sceneName);
                }
            }
            Integer activeAtomsObj = jdbc.queryForObject(
                    "SELECT COUNT(*) FROM agentx_mem_atom WHERE tenant_id = ? AND user_id = ? AND status = 'active'",
                    Integer.class, tid, uid);
            int activeAtoms = activeAtomsObj == null ? 0 : activeAtomsObj;
            if (activeAtoms == 0) {
                jdbc.update("DELETE FROM agentx_mem_persona WHERE tenant_id = ? AND user_id = ?", tid, uid);
            } else {
                List<Map<String, Object>> personaRows = jdbc.queryForList(
                        "SELECT id, content_md FROM agentx_mem_persona WHERE tenant_id = ? AND user_id = ?",
                        tid, uid);
                if (!personaRows.isEmpty()) {
                    rewritePersonaNow(tid, uid, activeAtoms, personaRows);
                }
            }
            bootstrapCache.evictByUser(tid, uid);
        } finally {
            lock.unlock();
        }
    }

    /**
     * 用户显式主动存档（memory_save / 管理页手动新增）：同步落库 L1，复用冲突四决策。
     * 仅做 L1 写入，L2/L3 交给 {@link #maintainSceneAndPersona} 异步维护。
     */
    public SaveAtomResult saveExplicitAtom(MemoryScope scope, SaveAtomRequest request) {
        if (scope == null || scope.userId().isEmpty() || request == null || request.content().isBlank()) {
            return SaveAtomResult.rejected("参数不完整，未保存");
        }
        String tid = scope.tenantId();
        String uid = scope.userId();
        String agentScope = scope.effectiveAgentScope();
        ReentrantLock lock = lockFor(tid, uid);
        // 后台蒸馏会在锁内做多次 LLM 调用（可达数十秒）：显式存档最多等 2s，锁忙则降级直接落库，避免用户请求长时间挂起
        boolean locked;
        try {
            locked = lock.tryLock(2, TimeUnit.SECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            locked = false;
        }
        try {
            // 合成检查点：仅复用 insertAtom/applyConflictDecision 所需的归属字段
            Checkpoint synthetic = new Checkpoint(scope.conversationId(), tid, uid, agentScope, -1, 0, 0);
            CandidateAtom cand = new CandidateAtom(
                    request.atomType(), request.sceneName(), request.content(), request.background(), request.priority());
            ConflictOutcome outcome;
            if (!locked) {
                String id = insertAtom(synthetic, request.sourceSessionId(), cand.atomType(), cand.sceneName(),
                        cand.content(), cand.background(), cand.priority(), 1, "store",
                        "用户锁忙降级直接落库(" + request.source() + ")，跳过冲突检查");
                outcome = new ConflictOutcome("store", id, cand.sceneName(), cand.content());
            } else if (request.runConflictCheck()) {
                int conflictTopK = Math.max(1, properties.getDistill().getConflictRecallTopK());
                MemoryScope searchScope = new MemoryScope(tid, uid, agentScope, scope.conversationId(), true);
                List<MemoryAtomHit> existing = memoryPort.searchAtoms(searchScope, request.content(), conflictTopK);
                outcome = applyConflictDecision(synthetic, request.sourceSessionId(), cand, existing);
            } else {
                String id = insertAtom(synthetic, request.sourceSessionId(), cand.atomType(), cand.sceneName(),
                        cand.content(), cand.background(), cand.priority(), 1, "store",
                        "显式存档(" + request.source() + ")跳过冲突检查直接落库");
                outcome = new ConflictOutcome("store", id, cand.sceneName(), cand.content());
            }
            String effScene = outcome.sceneName() == null || outcome.sceneName().isBlank()
                    ? request.sceneName() : outcome.sceneName();
            String effContent = outcome.finalContent() == null || outcome.finalContent().isBlank()
                    ? request.content() : outcome.finalContent();
            return new SaveAtomResult(
                    !"rejected".equals(outcome.action()),
                    outcome.action(),
                    outcome.atomId(),
                    agentScope,
                    request.atomType(),
                    effScene,
                    effContent,
                    describeOutcome(outcome));
        } finally {
            if (locked) {
                lock.unlock();
            }
        }
    }

    /**
     * 显式存档后的 L2 场景聚合、L3 画像维护与缓存失效（由 MemoryCaptureDispatcher 在后台线程调用）。
     */
    public void maintainSceneAndPersona(String tenantId, String userId, String agentScope, String sceneName) {
        String tid = (tenantId == null || tenantId.isBlank()) ? "0" : tenantId.trim();
        String uid = userId == null ? "" : userId.trim();
        if (uid.isEmpty() || !toggleService.isEffectiveEnabled(tid, uid)) {
            return;
        }
        ReentrantLock lock = lockFor(tid, uid);
        lock.lock();
        try {
            if (agentScope != null && !agentScope.isBlank() && sceneName != null && !sceneName.isBlank()) {
                aggregateScene(tid, uid, agentScope, sceneName);
                enforceL2SceneBudget(tid, uid);
            }
            maybeRewritePersona(tid, uid);
            bootstrapCache.evictByUser(tid, uid);
        } finally {
            lock.unlock();
        }
    }

    private static String describeOutcome(ConflictOutcome outcome) {
        String scene = outcome.sceneName() == null ? "" : outcome.sceneName();
        return switch (outcome.action() == null ? "" : outcome.action()) {
            case "update" -> "已记住，更新了旧记忆并归类在【" + scene + "】";
            case "merge" -> "已记住，与旧记忆合并为一条";
            case "skip" -> "已有相同或覆盖性记忆，未重复写入";
            case "rejected" -> "未保存";
            default -> "已记住，归类在【" + scene + "】";
        };
    }

    void aggregateScene(String tenantId, String userId, String agentScope, String sceneName) {
        List<MemoryAtomHit> sceneAtoms = jdbc.query(
                """
                SELECT id, agent_scope, atom_type, scene_name, content, background, priority,
                       source_conv_id, source_session_id, updated_at
                FROM agentx_mem_atom
                WHERE tenant_id = ? AND user_id = ? AND agent_scope = ? AND scene_name = ? AND status = 'active'
                ORDER BY priority DESC, updated_at DESC
                LIMIT 30
                """,
                (rs, i) -> new MemoryAtomHit(
                        rs.getString(1), rs.getString(2), rs.getString(3), rs.getString(4),
                        rs.getString(5), rs.getString(6), rs.getInt(7), 1.0,
                        rs.getString(8), rs.getString(9), rs.getTimestamp(10).toLocalDateTime()),
                tenantId, userId, agentScope, sceneName);
        if (sceneAtoms.isEmpty()) {
            return;
        }
        List<Map<String, Object>> existingRows = jdbc.queryForList(
                "SELECT id, content_md FROM agentx_mem_scene WHERE tenant_id = ? AND user_id = ? AND agent_scope = ? AND scene_name = ?",
                tenantId, userId, agentScope, sceneName);
        String existingMd = existingRows.isEmpty() ? "" : String.valueOf(existingRows.get(0).get("content_md"));

        String summary = MemoryQualityFilter.truncate(sceneAtoms.get(0).content(), 180);
        StringBuilder fallbackMd = new StringBuilder("### ").append(sceneName).append("\n\n");
        for (MemoryAtomHit a : sceneAtoms) {
            fallbackMd.append("- ").append(a.content()).append("\n");
        }
        String contentMd = MemoryQualityFilter.truncate(fallbackMd.toString(), properties.getDistill().getL2MaxChars());

        Optional<String> jsonOpt = chatExecutor.callJson(
                MemoryPromptTemplates.buildL2SceneAggregatePrompt(agentScope, sceneName, existingMd, sceneAtoms));
        if (jsonOpt.isPresent()) {
            try {
                JsonNode node = objectMapper.readTree(extractJsonObject(jsonOpt.get()));
                String llmSummary = node.path("summary").asText("").trim();
                String llmMd = node.path("contentMd").asText("").trim();
                if (!llmSummary.isEmpty()) {
                    summary = MemoryQualityFilter.truncate(llmSummary, 200);
                }
                if (!llmMd.isEmpty()) {
                    contentMd = MemoryQualityFilter.truncate(llmMd, properties.getDistill().getL2MaxChars());
                }
            } catch (Exception e) {
                log.debug("[memory-distill] L2 聚合 JSON 解析失败，使用规则拼接: {}", e.getMessage());
            }
        }

        Timestamp now = Timestamp.from(Instant.now());
        if (existingRows.isEmpty()) {
            String id = "scn_" + UUID.randomUUID().toString().replace("-", "").substring(0, 16);
            try {
                jdbc.update(
                        """
                        INSERT INTO agentx_mem_scene (id, tenant_id, user_id, agent_scope, scene_name, summary, content_md, heat, version, updated_at)
                        VALUES (?, ?, ?, ?, ?, ?, ?, 1, 1, ?)
                        """,
                        id, tenantId, userId, agentScope, sceneName, summary, contentMd, now);
                writeOpLog(tenantId, userId, "l2", "l2_upsert", id, null, summary, "新建场景档案: " + sceneName);
            } catch (DuplicateKeyException dup) {
                jdbc.update(
                        "UPDATE agentx_mem_scene SET summary = ?, content_md = ?, heat = heat + 1, version = version + 1, updated_at = ? "
                                + "WHERE tenant_id = ? AND user_id = ? AND agent_scope = ? AND scene_name = ?",
                        summary, contentMd, now, tenantId, userId, agentScope, sceneName);
            }
        } else {
            String id = String.valueOf(existingRows.get(0).get("id"));
            jdbc.update(
                    "UPDATE agentx_mem_scene SET summary = ?, content_md = ?, heat = heat + 1, version = version + 1, updated_at = ? WHERE id = ?",
                    summary, contentMd, now, id);
            writeOpLog(tenantId, userId, "l2", "l2_upsert", id, null, summary, "更新场景档案: " + sceneName);
        }
    }

    /** L2 三级防膨胀（12 黄 / 14 橙 / 15 红硬上限）：仅在同 agent_scope 内合并最低热场景，事务保护且防重名冲突 */
    void enforceL2SceneBudget(String tenantId, String userId) {
        int maxScenes = Math.max(2, properties.getDistill().getL2MaxScenes());
        int orange = Math.max(2, Math.min(maxScenes, properties.getDistill().getL2WarnOrange()));
        List<Map<String, Object>> scenes = queryUserScenesAsc(tenantId, userId);
        if (scenes.size() < orange) {
            return;
        }
        while (scenes.size() >= orange && scenes.size() >= 2) {
            // 按 agent_scope 分组，严禁跨领域合并
            Map<String, List<Map<String, Object>>> byScope = new LinkedHashMap<>();
            for (Map<String, Object> sc : scenes) {
                String scopeKey = String.valueOf(sc.get("agent_scope"));
                byScope.computeIfAbsent(scopeKey, k -> new ArrayList<>()).add(sc);
            }
            List<Map<String, Object>> candidateGroup = null;
            for (List<Map<String, Object>> group : byScope.values()) {
                if (group.size() >= 2 && (candidateGroup == null || group.size() > candidateGroup.size())) {
                    candidateGroup = group;
                }
            }
            if (candidateGroup == null) {
                break;
            }

            Map<String, Object> a = candidateGroup.get(0);
            Map<String, Object> b = candidateGroup.get(1);
            String idA = String.valueOf(a.get("id"));
            String idB = String.valueOf(b.get("id"));
            String nameA = String.valueOf(a.get("scene_name"));
            String nameB = String.valueOf(b.get("scene_name"));
            String scope = String.valueOf(b.get("agent_scope"));

            String mergedName = nameB;
            String mergedSummary = MemoryQualityFilter.truncate(a.get("summary") + "；" + b.get("summary"), 200);
            String mergedMd = MemoryQualityFilter.truncate(a.get("content_md") + "\n\n" + b.get("content_md"),
                    properties.getDistill().getL2MaxChars());

            Optional<String> jsonOpt = chatExecutor.callJson(MemoryPromptTemplates.buildL2SceneMergePrompt(
                    nameA, String.valueOf(a.get("content_md")), nameB, String.valueOf(b.get("content_md"))));
            if (jsonOpt.isPresent()) {
                try {
                    JsonNode node = objectMapper.readTree(extractJsonObject(jsonOpt.get()));
                    String mn = node.path("sceneName").asText("").trim();
                    String ms = node.path("summary").asText("").trim();
                    String mm = node.path("contentMd").asText("").trim();
                    if (!mn.isEmpty()) mergedName = MemoryQualityFilter.truncate(mn, 80);
                    if (!ms.isEmpty()) mergedSummary = MemoryQualityFilter.truncate(ms, 200);
                    if (!mm.isEmpty()) mergedMd = MemoryQualityFilter.truncate(mm, properties.getDistill().getL2MaxChars());
                } catch (Exception ignored) {
                }
            }

            // 校验 mergedName 不与同 scope 下第三场景重名；若冲突则安全回退为 nameB
            String candidateName = mergedName;
            boolean collidesWithThird = candidateGroup.stream().anyMatch(sc -> {
                String id = String.valueOf(sc.get("id"));
                return !id.equals(idA) && !id.equals(idB)
                        && candidateName.equals(String.valueOf(sc.get("scene_name")));
            });
            final String finalName = collidesWithThird ? nameB : candidateName;
            final String finalSummary = mergedSummary;
            final String finalMd = mergedMd;

            Runnable mergeDbWork = () -> {
                Timestamp now = Timestamp.from(Instant.now());
                jdbc.update("DELETE FROM agentx_mem_scene WHERE id = ?", idA);
                jdbc.update(
                        "UPDATE agentx_mem_atom SET scene_name = ?, updated_at = ? "
                                + "WHERE tenant_id = ? AND user_id = ? AND agent_scope = ? AND scene_name IN (?, ?)",
                        finalName, now, tenantId, userId, scope, nameA, nameB);
                jdbc.update(
                        "UPDATE agentx_mem_scene SET scene_name = ?, summary = ?, content_md = ?, "
                                + "version = version + 1, updated_at = ? WHERE id = ?",
                        finalName, finalSummary, finalMd, now, idB);
                writeOpLog(tenantId, userId, "l2", "l2_merge", idB, nameA + "+" + nameB, finalName,
                        "触发L2容量防线同域合并场景(" + scope + ")");
            };
            if (txTemplate != null) {
                txTemplate.executeWithoutResult(status -> mergeDbWork.run());
            } else {
                mergeDbWork.run();
            }

            scenes = queryUserScenesAsc(tenantId, userId);
        }
    }

    private List<Map<String, Object>> queryUserScenesAsc(String tenantId, String userId) {
        return jdbc.queryForList(
                "SELECT id, agent_scope, scene_name, summary, content_md, heat FROM agentx_mem_scene "
                        + "WHERE tenant_id = ? AND user_id = ? ORDER BY heat ASC, updated_at ASC",
                tenantId, userId);
    }

    void maybeRewritePersona(String tenantId, String userId) {
        Integer activeAtomsObj = jdbc.queryForObject(
                "SELECT COUNT(*) FROM agentx_mem_atom WHERE tenant_id = ? AND user_id = ? AND status = 'active'",
                Integer.class, tenantId, userId);
        int activeAtoms = activeAtomsObj == null ? 0 : activeAtomsObj;
        if (activeAtoms == 0) {
            return;
        }
        List<Map<String, Object>> personaRows = jdbc.queryForList(
                "SELECT id, content_md, atom_count_at_gen FROM agentx_mem_persona WHERE tenant_id = ? AND user_id = ?",
                tenantId, userId);

        boolean shouldGen;
        if (personaRows.isEmpty()) {
            shouldGen = activeAtoms >= Math.max(1, properties.getDistill().getL3BootstrapMinAtoms());
        } else {
            int prevCount = ((Number) personaRows.get(0).get("atom_count_at_gen")).intValue();
            shouldGen = (activeAtoms - prevCount) >= Math.max(1, properties.getDistill().getL3TriggerEveryNAtoms());
        }
        if (!shouldGen) {
            return;
        }
        rewritePersonaNow(tenantId, userId, activeAtoms, personaRows);
    }

    private void rewritePersonaNow(String tenantId, String userId, int activeAtoms, List<Map<String, Object>> personaRows) {
        String existingMd = personaRows.isEmpty() ? "" : String.valueOf(personaRows.get(0).get("content_md"));
        List<MemoryAtomHit> topAtoms = jdbc.query(
                """
                SELECT id, agent_scope, atom_type, scene_name, content, background, priority,
                       source_conv_id, source_session_id, updated_at
                FROM agentx_mem_atom
                WHERE tenant_id = ? AND user_id = ? AND status = 'active'
                ORDER BY priority DESC, updated_at DESC
                LIMIT 40
                """,
                (rs, i) -> new MemoryAtomHit(
                        rs.getString(1), rs.getString(2), rs.getString(3), rs.getString(4),
                        rs.getString(5), rs.getString(6), rs.getInt(7), 1.0,
                        rs.getString(8), rs.getString(9), rs.getTimestamp(10).toLocalDateTime()),
                tenantId, userId);

        Optional<String> personaOpt = chatExecutor.callText(MemoryPromptTemplates.buildL3PersonaPrompt(existingMd, topAtoms));
        if (personaOpt.isEmpty()) {
            return;
        }
        String newMd = MemoryQualityFilter.truncate(personaOpt.get().trim(), properties.getDistill().getL3MaxChars());
        Timestamp now = Timestamp.from(Instant.now());
        if (personaRows.isEmpty()) {
            String id = "prs_" + UUID.randomUUID().toString().replace("-", "").substring(0, 16);
            try {
                jdbc.update(
                        "INSERT INTO agentx_mem_persona (id, tenant_id, user_id, content_md, atom_count_at_gen, version, updated_at) "
                                + "VALUES (?, ?, ?, ?, ?, 1, ?)",
                        id, tenantId, userId, newMd, activeAtoms, now);
                writeOpLog(tenantId, userId, "l3", "l3_rewrite", id, null, newMd, "首次生成L3用户长期画像");
            } catch (DuplicateKeyException dup) {
                jdbc.update(
                        "UPDATE agentx_mem_persona SET content_md = ?, atom_count_at_gen = ?, version = version + 1, updated_at = ? "
                                + "WHERE tenant_id = ? AND user_id = ?",
                        newMd, activeAtoms, now, tenantId, userId);
            }
        } else {
            String id = String.valueOf(personaRows.get(0).get("id"));
            jdbc.update(
                    "UPDATE agentx_mem_persona SET content_md = ?, atom_count_at_gen = ?, version = version + 1, updated_at = ? WHERE id = ?",
                    newMd, activeAtoms, now, id);
            writeOpLog(tenantId, userId, "l3", "l3_rewrite", id, null, newMd, "增量重写L3用户长期画像");
        }
    }

    private Checkpoint upsertAndIncrementCheckpoint(String conversationId, String tenantId, String userId, String agentScope) {
        Timestamp now = Timestamp.from(Instant.now());
        int updated = jdbc.update(
                """
                UPDATE agentx_mem_checkpoint
                SET pending_turns = pending_turns + 1, tenant_id = ?, user_id = ?, agent_scope = ?,
                    last_active_at = ?, updated_at = ?
                WHERE conversation_id = ?
                """,
                tenantId, userId, agentScope, now, now, conversationId);
        if (updated == 0) {
            try {
                jdbc.update(
                        """
                        INSERT INTO agentx_mem_checkpoint (
                            conversation_id, tenant_id, user_id, agent_scope,
                            last_extracted_seq, pending_turns, extract_batches, last_active_at, updated_at
                        ) VALUES (?, ?, ?, ?, -1, 1, 0, ?, ?)
                        """,
                        conversationId, tenantId, userId, agentScope, now, now);
            } catch (DuplicateKeyException dup) {
                jdbc.update(
                        """
                        UPDATE agentx_mem_checkpoint
                        SET pending_turns = pending_turns + 1, tenant_id = ?, user_id = ?, agent_scope = ?,
                            last_active_at = ?, updated_at = ?
                        WHERE conversation_id = ?
                        """,
                        tenantId, userId, agentScope, now, now, conversationId);
            }
        }
        return jdbc.queryForObject(
                "SELECT conversation_id, tenant_id, user_id, agent_scope, last_extracted_seq, pending_turns, extract_batches "
                        + "FROM agentx_mem_checkpoint WHERE conversation_id = ?",
                (rs, i) -> new Checkpoint(
                        rs.getString(1), rs.getString(2), rs.getString(3), rs.getString(4),
                        rs.getInt(5), rs.getInt(6), rs.getInt(7)),
                conversationId);
    }

    private boolean shouldTrigger(Checkpoint ckpt) {
        List<Integer> warmup = properties.getDistill().getWarmupThresholds();
        int batches = ckpt.extractBatches();
        int threshold;
        if (warmup != null && batches < warmup.size()) {
            // warmupThresholds 配置的是累计轮次 [1, 2, 4]，需换算为距上次蒸馏后的增量轮次 [1, 1, 2]
            int cur = Math.max(1, warmup.get(batches));
            int prev = batches == 0 ? 0 : Math.max(0, warmup.get(batches - 1));
            threshold = Math.max(1, cur - prev);
        } else {
            threshold = Math.max(1, properties.getDistill().getEveryNTurns());
        }
        return ckpt.pendingTurns() >= threshold;
    }

    private void resetCheckpointPending(String conversationId, int lastExtractedSeq, boolean incrementBatch, int remainingPending) {
        jdbc.update(
                "UPDATE agentx_mem_checkpoint SET last_extracted_seq = ?, pending_turns = ?, "
                        + "extract_batches = extract_batches + ?, updated_at = ? WHERE conversation_id = ?",
                lastExtractedSeq, Math.max(0, remainingPending), incrementBatch ? 1 : 0,
                Timestamp.from(Instant.now()), conversationId);
    }

    private List<SessionItem> loadOriginalItems(String conversationId) {
        try {
            List<Map<String, Object>> rows = jdbc.queryForList(
                    "SELECT session_id, item_index, state_data FROM agentx_session "
                            + "WHERE conversation_id = ? AND state_key = 'original_messages' ORDER BY item_index ASC",
                    conversationId);
            List<SessionItem> out = new ArrayList<>();
            for (Map<String, Object> row : rows) {
                String sessionId = (String) row.get("session_id");
                int idx = ((Number) row.get("item_index")).intValue();
                String data = (String) row.get("state_data");
                if (data == null || data.isBlank()) {
                    continue;
                }
                List<Message> msgs = messageSerializer.fromJsonArray(data);
                for (Message msg : msgs) {
                    out.add(new SessionItem(sessionId, idx, msg));
                }
            }
            return out;
        } catch (Exception e) {
            log.warn("[memory-distill] 读取 L0 会话历史失败: convId={}, err={}", conversationId, e.getMessage());
            return List.of();
        }
    }

    private Integer queryAtomVersion(String id) {
        List<Integer> vers = jdbc.query(
                "SELECT version FROM agentx_mem_atom WHERE id = ?",
                (rs, i) -> rs.getInt(1), id);
        return vers.isEmpty() ? null : vers.get(0);
    }

    private String embedLiteral(String text) {
        if (embeddingProvider == null || !embeddingProvider.isAvailable() || text == null || text.isBlank()) {
            return null;
        }
        try {
            float[] vec = embeddingProvider.embed(text);
            return PgNativeLongTermMemory.toVectorLiteral(vec);
        } catch (Exception e) {
            log.debug("[memory-distill] 向量化失败（降级无向量落库）: {}", e.getMessage());
            return null;
        }
    }

    private void writeOpLog(String tenantId, String userId, String layer, String op,
                            String targetId, String beforeJson, String afterJson, String reason) {
        try {
            jdbc.update(
                    "INSERT INTO agentx_mem_op_log (id, tenant_id, user_id, layer, op, target_id, before_json, after_json, reason, created_at) "
                            + "VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?)",
                    SnowflakeIdGenerator.nextId(),
                    tenantId,
                    userId,
                    layer,
                    op,
                    targetId,
                    beforeJson,
                    afterJson,
                    reason,
                    Timestamp.from(Instant.now()));
        } catch (Exception e) {
            log.debug("[memory-distill] 写入审计日志失败（忽略）: {}", e.getMessage());
        }
    }

    private static String toAgentScope(String agentCode) {
        if (agentCode == null || agentCode.isBlank()
                || "router".equals(agentCode) || "single".equals(agentCode)) {
            return "global";
        }
        return agentCode.trim();
    }

    private static String normalizeAtomType(String raw) {
        String lower = raw == null ? "" : raw.trim().toLowerCase();
        if ("persona".equals(lower) || "episodic".equals(lower) || "instruction".equals(lower)) {
            return lower;
        }
        return "episodic";
    }

    private static String extractJsonArray(String text) {
        int start = text.indexOf('[');
        int end = text.lastIndexOf(']');
        if (start >= 0 && end > start) {
            return text.substring(start, end + 1);
        }
        return text;
    }

    private static String extractJsonObject(String text) {
        int start = text.indexOf('{');
        int end = text.lastIndexOf('}');
        if (start >= 0 && end > start) {
            return text.substring(start, end + 1);
        }
        return text;
    }

    record Checkpoint(String conversationId, String tenantId, String userId, String agentScope,
                      int lastExtractedSeq, int pendingTurns, int extractBatches) {
    }

    private record SessionItem(String sessionId, int itemIndex, Message message) {
    }

    private record RenderedItem(SessionItem item, String line) {
    }

    private record CandidateAtom(String atomType, String sceneName, String content, String background, int priority) {
    }
}
