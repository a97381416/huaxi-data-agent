package com.llmetor.dataagent.memory.spi;

import java.util.List;
import java.util.Optional;

/**
 * 长期记忆统一底层端口（SPI）。
 *
 * <p>默认实现为 {@code PgNativeLongTermMemory}；硬关闭（{@code data-agent.memory.enabled=false}）时
 * 退化为 {@code NoopLongTermMemory}。所有读方法必须内建超时降级，所有写方法异步且自吞异常。
 */
public interface LongTermMemoryPort {

    /** 当前租户与用户在运行期热开关下的最终生效状态 */
    boolean isEffectiveEnabled(String tenantId, String userId);

    /** 开机预热：加载用户 L3 画像 + L2 场景目录摘要（严禁抛异常阻塞主对话） */
    BootstrapContext loadBootstrap(MemoryScope scope, int maxScenes, int maxPersonaChars);

    /** 按需混合检索 L1 原子便签（向量 + 关键词 RRF，仅返回 active 且严格按 scope 隔离） */
    List<MemoryAtomHit> searchAtoms(MemoryScope scope, String query, int topK);

    /** 按需读取单个 L2 场景档案正文（不存在或关闭返回 Optional.empty） */
    Optional<String> readScene(MemoryScope scope, String sceneName);

    /** 按需回溯 L0 历史原话（检索 agentx_session.original_messages） */
    List<ConversationSnippet> searchHistory(MemoryScope scope, String query, int topK);

    /** 终态异步投递：通知记忆引擎有一轮新对话落库（内部必须 0ms 异步+自吞异常） */
    void onTurnCompleted(TurnRecord turn);

    /**
     * 用户显式主动存档（memory_save 工具 / 管理页手动新增）：同步落库 L1（复用冲突四决策），
     * L2/L3 由内部异步维护；关闭或参数不完整时返回对应失败回执，绝不抛异常。
     */
    SaveAtomResult saveAtom(MemoryScope scope, SaveAtomRequest request);

    /** 一键遗忘/权限降级清场：清空指定用户的全部长期记忆 */
    ClearReport clearUserMemory(String tenantId, String userId);
}
