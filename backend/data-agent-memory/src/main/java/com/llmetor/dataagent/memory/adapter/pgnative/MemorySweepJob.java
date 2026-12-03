package com.llmetor.dataagent.memory.adapter.pgnative;

import com.llmetor.dataagent.memory.config.MemoryProperties;
import com.llmetor.dataagent.memory.service.MemoryToggleService;
import lombok.extern.slf4j.Slf4j;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;

import java.sql.Timestamp;
import java.time.Instant;
import java.util.List;

/**
 * 长期记忆空闲兜底扫描（复刻 DetectSweepJob）：
 * 定时扫描长时间未达轮次阈值但有积压（pending_turns > 0）的会话，防止用户只聊 1~2 轮就关窗导致记忆丢失。
 */
@Slf4j
public class MemorySweepJob {

    private static final int BATCH_SIZE = 20;

    private final JdbcTemplate jdbc;
    private final MemoryProperties properties;
    private final MemoryToggleService toggleService;
    private final MemoryDistillPipeline pipeline;

    public MemorySweepJob(JdbcTemplate jdbc,
                          MemoryProperties properties,
                          MemoryToggleService toggleService,
                          MemoryDistillPipeline pipeline) {
        this.jdbc = jdbc;
        this.properties = properties;
        this.toggleService = toggleService;
        this.pipeline = pipeline;
    }

    @Scheduled(fixedDelay = 120_000, initialDelay = 60_000)
    public void sweepIdleCheckpoints() {
        try {
            if (!properties.isEnabled() || !toggleService.isGlobalEnabled()) {
                return;
            }
            long idleSeconds = Math.max(30L, properties.getDistill().getIdleFlushSeconds());
            Timestamp cutoff = Timestamp.from(Instant.now().minusSeconds(idleSeconds));
            List<String> convIds = jdbc.queryForList(
                    "SELECT conversation_id FROM agentx_mem_checkpoint "
                            + "WHERE pending_turns > 0 AND last_active_at <= ? "
                            + "ORDER BY last_active_at ASC LIMIT " + BATCH_SIZE,
                    String.class, cutoff);
            if (convIds.isEmpty()) {
                return;
            }
            int flushed = 0;
            for (String convId : convIds) {
                try {
                    if (pipeline.flushIdleConversation(convId)) {
                        flushed++;
                    }
                } catch (Exception e) {
                    log.debug("[memory-sweep] 空闲会话蒸馏失败: convId={}, err={}", convId, e.getMessage());
                }
            }
            if (flushed > 0) {
                log.info("[memory-sweep] 空闲兜底蒸馏完成: 扫描 {} 条，完成 {} 条", convIds.size(), flushed);
            }
        } catch (Exception e) {
            log.warn("[memory-sweep] 兜底扫描异常（下轮重试）: {}", e.getMessage());
        }
    }
}
