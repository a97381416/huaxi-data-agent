package com.llmetor.dataagent.memory.config;

import lombok.Data;
import org.springframework.boot.context.properties.ConfigurationProperties;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 长期记忆模块配置（绑定 data-agent.memory.*）。
 *
 * <p>说明：
 * <ul>
 *   <li>{@code enabled=false} 时为硬关闭：不初始化记忆表、不挂载工具与调度任务；</li>
 *   <li>{@code enabled=true} 时装配 pg-native 记忆引擎，并受运行期热开关（全局 + 个人）控制。</li>
 * </ul>
 */
@Data
@ConfigurationProperties(prefix = "data-agent.memory")
public class MemoryProperties {

    /** 模块级开关（false 时退化为 NoopLongTermMemory，零开销） */
    private boolean enabled = true;

    /** 运行期全局热开关初始种子值（仅 agentx_mem_setting 缺失 global 行时生效） */
    private boolean defaultRuntimeEnabled = true;

    /** 后台蒸馏模型标识（从 agentx_chat_model 表获取，默认 glm-5.3-flash） */
    private String distillModelCode = "glm-5.3-flash";

    /** 读取侧预算与降级超时 */
    private Recall recall = new Recall();

    /** 写入侧异步蒸馏与防膨胀策略 */
    private Distill distill = new Distill();

    /** 多 Agent 精细配装策略（key = agentCode，如 router / single / data-analysis） */
    private Map<String, AgentMemoryPolicy> agents = defaultAgents();

    public AgentMemoryPolicy policyFor(String agentCode) {
        if (agentCode == null || agentCode.isBlank()) {
            return new AgentMemoryPolicy(true, true, "global");
        }
        AgentMemoryPolicy policy = agents.get(agentCode.trim());
        if (policy != null) {
            return policy;
        }
        return new AgentMemoryPolicy(true, true, "router".equals(agentCode) || "single".equals(agentCode) ? "global" : "scoped");
    }

    private static Map<String, AgentMemoryPolicy> defaultAgents() {
        Map<String, AgentMemoryPolicy> map = new LinkedHashMap<>();
        map.put("single", new AgentMemoryPolicy(true, true, "global"));
        map.put("router", new AgentMemoryPolicy(true, true, "global"));
        map.put("data-analysis", new AgentMemoryPolicy(true, true, "scoped"));
        map.put("declarant-fill", new AgentMemoryPolicy(true, true, "scoped"));
        map.put("reviewer-workflow", new AgentMemoryPolicy(true, true, "scoped"));
        map.put("declarant-workflow", new AgentMemoryPolicy(true, true, "scoped"));
        return map;
    }

    @Data
    public static class Recall {
        /** 开机加载 L3+L2 目录超时毫秒数（超时即放弃注入） */
        private long bootstrapTimeoutMs = 1500L;
        /** 按需工具检索超时毫秒数（超时即返回空，不阻断主对话） */
        private long searchTimeoutMs = 3000L;
        /** L3 画像注入截断字符上限 */
        private int maxPersonaChars = 2000;
        /** 开机注入 Top-N 场景目录条数（只给摘要不给正文） */
        private int maxSceneNavItems = 3;
        /** 单条 L2 目录摘要截断上限 */
        private int maxSceneSummaryChars = 200;
        /** 单次 memory_search 返回 L1 便签上限 */
        private int atomTopK = 5;
        /** 单次检索返回总字符预算 */
        private int maxTotalRecallChars = 2000;
        /** 单轮记忆工具调用硬上限（防 AI 死搜） */
        private int maxToolCallsPerTurn = 3;
        /** 单轮 memory_save 主动存档调用硬上限（独立计数，不与检索工具共用配额） */
        private int maxSaveCallsPerTurn = 2;
        /** 开机快照进缓存的 TTL（分钟），同一会话复用以保 Prompt Cache */
        private int sessionCacheTtlMinutes = 30;
    }

    @Data
    public static class Distill {
        /** 有界异步队列容量（满则丢弃，SweepJob 兜底） */
        private int queueCapacity = 200;
        /** 暖启动阈值：新会话第 1、2、4 轮分别触发，稳态后按 everyNTurns 触发 */
        private List<Integer> warmupThresholds = List.of(1, 2, 4);
        /** 稳态每 N 轮提炼 1 次 L1 */
        private int everyNTurns = 5;
        /** 空闲兜底提炼阈值（秒） */
        private int idleFlushSeconds = 600;
        /** 单批提取原话条数 */
        private int batchWindowMessages = 10;
        /** 额外携带的前序背景原话条数 */
        private int backgroundContextMessages = 5;
        /** 单批产出 L1 便签上限 */
        private int maxAtomsPerBatch = 20;
        /** 冲突判定召回旧便签条数 */
        private int conflictRecallTopK = 5;
        /** L2 场景数红线硬上限 */
        private int l2MaxScenes = 15;
        /** L2 橙线告警（触发温和合并） */
        private int l2WarnOrange = 14;
        /** L2 黄线提醒 */
        private int l2WarnYellow = 12;
        /** 单份 L2 场景档案字数上限 */
        private int l2MaxChars = 1500;
        /** L2 聚合防抖秒数 */
        private int l2DebounceSeconds = 10;
        /** 距上次画像新增 N 条 L1 触发 L3 重写 */
        private int l3TriggerEveryNAtoms = 20;
        /** 首次自动生成 L3 画像的最小 L1 便签数 */
        private int l3BootstrapMinAtoms = 3;
        /** L3 画像字数上限 */
        private int l3MaxChars = 2000;
    }

    @Data
    public static class AgentMemoryPolicy {
        private boolean injectBootstrap = true;
        private boolean mountTools = true;
        /** global / scoped / none */
        private String captureMode = "global";

        public AgentMemoryPolicy() {
        }

        public AgentMemoryPolicy(boolean injectBootstrap, boolean mountTools, String captureMode) {
            this.injectBootstrap = injectBootstrap;
            this.mountTools = mountTools;
            this.captureMode = captureMode;
        }
    }
}
