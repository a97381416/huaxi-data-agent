package com.llmetor.dataagent.dataagent.session;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.llmetor.miniagentx.utils.SnowflakeIdGenerator;
import jakarta.annotation.PostConstruct;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 非阻塞业务卡持久化（UI_BLOCK 协议配套）。
 *
 * <p>UI_BLOCK 随 assistant 轮次落库：以 (conversation_id, session_id) 归轮、按写入顺序回放，
 * 历史会话打开时直接渲染卡片，不重新触发主后端查询。未知 blockType / 载荷缺字段由前端
 * 渲染器静默降级，不影响正文 Markdown。
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class UiBlockStore {

    private final JdbcTemplate jdbc;
    private final ObjectMapper objectMapper;

    /** 采集缓冲项（流内事件转存；sessionId 供终态缺失时兜底归轮） */
    public record Buffered(String blockType, Object blockPayload, String toolName, String toolCallId,
                           String sessionId) {
    }

    /** 历史回放项 */
    public record Stored(String blockType, String payloadJson, String toolName, String toolCallId) {
    }

    @PostConstruct
    public void initSchema() {
        try {
            jdbc.execute("""
                    CREATE TABLE IF NOT EXISTS agentx_ui_block (
                      id bigint NOT NULL,
                      conversation_id varchar(100) NOT NULL,
                      session_id varchar(100) NOT NULL,
                      block_type varchar(64) NOT NULL,
                      block_payload text NOT NULL,
                      tool_name varchar(100) NULL,
                      tool_call_id varchar(100) NULL,
                      created_at timestamp NULL DEFAULT CURRENT_TIMESTAMP,
                      PRIMARY KEY (id)
                    )
                    """);
            jdbc.execute("CREATE INDEX IF NOT EXISTS idx_ui_block_conv_session " +
                    "ON agentx_ui_block (conversation_id, session_id)");
        } catch (Exception e) {
            log.warn("[ui-block] 建表跳过（表已存在或权限不足）: {}", e.getMessage());
        }
    }

    /** 一轮结束时批量落库（sessionId 为空则丢弃，避免无主数据） */
    public void saveAll(String conversationId, String sessionId, List<Buffered> blocks) {
        if (conversationId == null || conversationId.isBlank()
                || sessionId == null || sessionId.isBlank()
                || blocks == null || blocks.isEmpty()) {
            return;
        }
        try {
            for (Buffered block : blocks) {
                String payload;
                try {
                    payload = objectMapper.writeValueAsString(block.blockPayload());
                } catch (Exception e) {
                    payload = "{}";
                }
                jdbc.update("INSERT INTO agentx_ui_block " +
                                "(id, conversation_id, session_id, block_type, block_payload, tool_name, tool_call_id) " +
                                "VALUES (?, ?, ?, ?, ?, ?, ?)",
                        SnowflakeIdGenerator.nextId(), conversationId, sessionId,
                        block.blockType(), payload, block.toolName(), block.toolCallId());
            }
        } catch (Exception e) {
            log.warn("[ui-block] 持久化失败（不阻断流）: convId={}, sessionId={}, err={}",
                    conversationId, sessionId, e.getMessage());
        }
    }

    /** 历史回放：按写入顺序返回该轮全部业务卡 */
    public List<Map<String, Object>> listBySession(String conversationId, String sessionId) {
        List<Map<String, Object>> out = new ArrayList<>();
        if (conversationId == null || conversationId.isBlank()
                || sessionId == null || sessionId.isBlank()) {
            return out;
        }
        try {
            List<Stored> rows = jdbc.query(
                    "SELECT block_type, block_payload, tool_name, tool_call_id FROM agentx_ui_block " +
                            "WHERE conversation_id = ? AND session_id = ? ORDER BY id ASC",
                    (rs, i) -> new Stored(rs.getString(1), rs.getString(2), rs.getString(3), rs.getString(4)),
                    conversationId, sessionId);
            for (Stored row : rows) {
                Map<String, Object> block = new LinkedHashMap<>();
                block.put("blockType", row.blockType());
                block.put("version", 1);
                try {
                    JsonNode payload = objectMapper.readTree(row.payloadJson());
                    block.put("blockPayload", payload);
                } catch (Exception e) {
                    // 坏数据静默跳过（不阻塞其余卡片与正文）
                    continue;
                }
                if (row.toolName() != null) {
                    block.put("toolName", row.toolName());
                }
                if (row.toolCallId() != null) {
                    block.put("toolCallId", row.toolCallId());
                }
                out.add(block);
            }
        } catch (Exception e) {
            log.debug("[ui-block] 历史业务卡加载跳过: convId={}, sessionId={}, err={}",
                    conversationId, sessionId, e.getMessage());
        }
        return out;
    }
}
