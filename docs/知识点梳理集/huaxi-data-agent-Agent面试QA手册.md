# `huaxi-data-agent` Agent 面试知识点 QA 手册（首批 30 题）

> **定位**：面向中高级 / 资深 Agent 应用研发与 AI 架构面试，所有论据、类名、配置参数、事故数据与架构取舍均**严格核实自当前项目真实源码**（Java 21 + Spring Boot 3.5.6 + Spring AI 1.1.4 + PostgreSQL + Vue 3）。
> **使用建议**：每题均按「**一句话破题** → **项目真实实现与设计权衡** → **面试官追问 / 演进边界**」三段式组织；已明确标注「**当前已落地**」与「**下一步演进方向**」，避免面试深挖时将规划文档当成已上线代码。

---

## 模块一：架构总览与单 Agent → 多 Agent 演进（Q1 – Q5）

### Q1. 介绍一下 `huaxi-data-agent` 的整体架构，以及为什么自研 `mini-agentx-core` 内核而不直接用 Spring AI 内置工具循环？

**一句话破题**：这是一个面向工程项目管理平台的企业级业务智能体（覆盖智能问数、资料填报、审核预审、驳回重提四大场景），我们在 Spring AI `ChatModel` 之上自研了零业务依赖的 `mini-agentx-core` 执行内核，核心原因是**企业级 Agent 需要对执行循环拥有白盒级控制权**。

**项目真实实现与设计权衡**：
1. **三模块分层**：
   - `mini-agentx-core`（42 个类，零业务/MyBatis 依赖）：承接 ReAct 循环、流式输出、SafePoint 断点恢复、L1/L2/L4 上下文压缩、防死循环熔断、延迟工具发现、SubAgent 桥接与 `TraceCollector` SPI。
   - `data-agent-memory`：可插拔 L0-L3 长期记忆引擎（支持 `pg-native` 与 `Noop` 无痛退化）。
   - `data-agent-server`：业务域服务，承载多 Agent 路由、Text-to-SQL 六步安全管线、yudao 行级数据权限、HITL 全栈交互、异步智能预审引擎、监控风控与评测体系。
2. **为什么关闭 Spring AI 内置循环**：在 [AgentLoopExecutor.java](../../backend/mini-agentx-core/src/main/java/com/llmetor/miniagentx/agent/AgentLoopExecutor.java) 中我们显式设置 `internalToolExecutionEnabled(false)`，只把 Spring AI 当作统一的大模型适配层。因为 Spring AI 的内置工具循环是黑盒的，无法精细插入我们生产刚需的 6 类能力：
   - **每轮前内联上下文压缩**（`compactIfNeeded`）；
   - **工具参数强行覆盖注入凭证**（防 LLM 伪造 `userId`/`token`）；
   - **同轮工具并发 / 遇高危写操作自动切串行队列**；
   - **HITL 挂起与 SafePoint 快照恢复**；
   - **逐轮 LLM Trace 与工具/HTTP 毫秒级 Span 埋点**；
   - **循环熔断器 `LoopGuard` 与强制终轮收敛**。

**追问点：既然要掌控循环，为什么不直接选 LangGraph / Dify？**
- 客户底座是 Java + Spring Boot + yudao 体系，权限校验、MyBatis/JDBC、业务 REST 编排和事务治理都在 JVM 内；用 Java 自研薄内核可以零跨语言 RPC 损耗复用现有数据源与权限生态，同时比 Dify 这类静态 DAG 编排平台更适合开放式多轮问数与复杂表单协同。

---

### Q2. 项目为什么从单 Agent 演进到多 Agent？如何保证上线不翻车？

**一句话破题**：单 Agent 挂载 30+ 业务工具和 4 套大 SOP 后，出现**工具 Schema 膨胀、跨业务串台、首轮必耗 `tool_search` 轮次和上下文互相污染**四大痛点；因此演进为「**主路由 `RouterAgent` + 4 个有状态垂类子 Agent**」，并通过配置开关保证 1 秒回滚。

**项目真实实现与设计权衡**：
1. **架构形态**（[DodoAgent.java](../../backend/data-agent-server/src/main/java/com/llmetor/dataagent/dataagent/agent/DodoAgent.java) + [SubAgentRegistry.java](../../backend/data-agent-server/src/main/java/com/llmetor/dataagent/dataagent/agent/SubAgentRegistry.java)）：
   - 主路由仅挂 4 个委派工具（`call_data_analysis` / `call_declarant_fill` / `call_reviewer_workflow` / `call_declarant_resubmit`）+ 通用规划/HITL/记忆/扩展技能，不直接碰业务 SQL 或审批写工具。
   - 4 个子 Agent 各自绑定**物理隔离的常驻工具组**（`DataAgentToolsConfig.subAgentToolGroups()`）与专属 `SKILL.md` 正文，子 Agent 内部零 `tool_search` 往返，且绝对不会发生填报专员误调审批工具或跨项目跑 SQL 统计的越界。
2. **为什么是“有状态”子 Agent 而非无状态一次性调用**：
   - 数据分析常有“按这个结果再下钻前 5 个项目”的多轮追问，审核/填报也有“看详情 → 看第 2 条 → 修改意见”的连续操作。给每个子 Agent 分配独立状态键 `subConvId = rootConvId + "::" + agentCode`，使同一窗口内每个专员保持独立跨轮记忆，既不互相污染，也不用每次把全量上下文塞给主路由。
3. **1 秒无损回滚设计**：
   - 通过 `data-agent.agent.mode: multi | single` 全局开关（并支持 `ChatRequest.agentMode` 请求级覆盖）实现双模共存；同时保留 `SkillManager` 热启停，管理台停用某垂类技能后，主路由下一请求自动卸载该 `SubAgentTool`。

**追问点：多 Agent 委派是同步串行还是异步并行？**
- 当前生产落地为**同步串行委派**（`SubAgentTool` 内部 `CountDownLatch.await` 阻塞等待，且 `ToolCallExecutor` 见到 `SubAgentTool` 自动切串行，同 `subConvId` 加 `SUB_LOCKS` 互斥防并发覆写消息链）。对于只读类 `data-analysis` 的无状态并行拆解与后台异步派发，属于下一阶段架构演进项，目前有明确设计方案但尚未在主干强上，优先保证了状态一致性与 HITL 交互有序性。

---

### Q3. `SubAgentTool` 如何实现子 Agent 的状态隔离、事件流透传、文本防截断与防“诈尸”恢复？

**一句话破题**：[SubAgentTool.java](../../backend/mini-agentx-core/src/main/java/com/llmetor/miniagentx/agent/SubAgentTool.java) 是把一个完整 `ReactAgent` 伪装成标准 `ToolCallback` 的桥接器，核心解决**数据归属、流终态唯一性、中断恢复一致性**三个工程难题。

**项目真实实现与设计权衡**：
1. **两套会话 ID 分治（隔离与归属兼得）**：
   - 内核会话键用 `subConvId = rootConvId + "::" + agentCode` 且设 `subAgent = true`：子 Agent 独立存取 `agentx_session` 的 `working/original/offload`，但不往 `agentx_conversation` 建行，保证左侧历史列表严格“一问一行”。
   - 业务参数 `toolParams.conversationId` **强绑回外层 `rootConvId`**：确保子 Agent 调 `analyzeFile`、落库 `agentx_decision`（HITL 卡片）与 `UI_BLOCK` 全部归属用户可见的根会话窗口。
2. **流式透传与终态唯一性**：
   - 子流每个过程事件（`THINKING`/`TEXT`/`TOOL_START`/`TOOL_END`/`HITL_*`/`UI_BLOCK`）经 `ev.withSource(agentCode, parentToolCallId)` 打上溯源标签，共用父级 `emitLock` 实时推入父 SSE `sink`；
   - **严控终态唯一**：拦截子流的 `COMPLETE` 和 `PAUSED` 绝不外泄给父流，只做本地终态记录并释放 `CountDownLatch`；若子流因 `HITL_TOOL_REQUEST` 挂起，则向父循环抛出 `HitlParkException` 联动挂起主流程。
3. **文本防截断（真实踩坑修复）**：
   - 曾出现子 Agent 在 R9 写出 1.7 万 token 完整报告的同时调用了 `TodoWrite`，`TOOL_END` 清空 `roundText` 导致最终只向主路由返回 R10 的 435 字尾巴，诱发主路由误判截断而二次重跑。
   - 修复：维护 `lastNonEmptyRoundText` 记录最长非空正文；若终轮正文显著短于此前长正文（`bigRound.length() > finalAnswer.length() * 3`），自动合并回传。
4. **级联中断与防“诈尸”恢复**：
   - 订阅父 `InterruptContext.onInterrupt` 实现“父停子必停”；
   - 下次调用前检查子快照，**仅当 `snap.params.parentToolCallId` 与当前调用 ID 精确相等时**才 `resumeStream`，否则主动 `discardInterruptedState` 清理过期断点，彻底防止旧中断现场“诈尸”。

**追问点：子 Agent 硬超时怎么设才不会在 HITL 填表期间误杀？**
- 我们在 `SubAgentRegistry.resolveSubAgentTimeoutMs()` 中做了动态联动公式：`max(600s, max(inlineAwait, ttl) * 2 + 600s)`（当前 30 分钟 HITL 窗口下硬超时自动放宽到 70 分钟）；真超时则调 `stopStream`（走 `onForceStop` 跳过写 `working_messages` 防脏上下文污染）并返回结构化超时 JSON。

---

### Q4. 多 Agent 协同中，主路由“过度扩写”导致子 Agent 失控暴涨 Token 的真实事故是怎么定位和解决的？

**一句话破题**：在多 Agent 架构下，**主路由发给子 Agent 的 `task` 会以 `UserMessage` 身份出现在子上下文最末尾（Recency 权重最高），一旦主路由擅自扩写指令，会直接压倒子 Agent SystemPrompt 里的 SOP 护栏**。

**项目真实复盘（2026-11-30 事故）**：
1. **现象与量化损失**：用户提问「我想填报资料、但是我不知道要填哪些？帮我梳理下」，按 SOP 本应 1~2 轮查草稿/项目后弹卡让用户选 1 个项目；结果填报 Agent 绕过弹卡，循环翻遍了名下 **28 个项目**的全部阶段树与节点清单，叠加 `TodoWrite` 清空报告引发的二次重跑与上下文膨胀（单轮升至 25 万 token），最终整条会话耗时 **32 分钟（1,926.5s）**、累计消耗超 **1,170 万 Prompt Tokens**。
2. **Trace 定位出的四层根因**：
   - **主路由过度扩写**：把 20 字模糊意图扩写成「列出每个项目下待填报节点/资料类别/四态汇总/优先级建议」。查看子 Agent R2 真实 `think` 日志发现它明确意识到“按 SOP 应弹卡，但用户明确要求列出每个项目下的节点”，于是服从了 User Message。
   - **子 SOP 防翻树盲区**：未限制未锁定单个项目前禁止循环调 `listPhaseTree`/`listFillNodes`。
   - **内核丢报告引发翻倍重跑**：R9 产出 17,376 token 完整报告并顺手调 `TodoWrite`，被 `SubAgentTool` 在 `TOOL_END` 清空 `roundText`，主路由仅收到 435 字收尾句，触发二次重跑（白耗 +219s、+115 万 Prompt Tokens）。
   - **放大器**：流程型子 Agent 沿用全局深度思考 + 90K 高压缩阈值。
3. **已落地的根治措施**：
   - **主路由短透传铁律**（`DodoAgent.ROUTER_SYSTEM_PROMPT` & `SubAgentTool` Schema）：强制 `task` 为「用户原话 + 实体/记忆线索」，≤100 字，严禁扩写维度/格式或替专员下发“拉起卡片”等执行命令；
   - **填报流程升级向导卡片化**：开局直出 `open_fill_locator` 三步定位卡，从交互形态上消灭多项目盲翻树；
   - **内核 `lastNonEmptyRoundText` 合并兜底** + 强制最终输出轮禁附带任何工具调用（含 `TodoWrite`）。

**加分总结**：多 Agent 调试第一铁律是**先看主路由下发的 `task` 原文与 `thinking`**，不要一上来就怪子 Agent 不听话——很多时候子 Agent 很听话，是主路由下错了圣旨。

---

### Q5. 多 Agent 链路端到端耗时高达 55~105 秒，你们是怎么系统性拆解瓶颈并设计提速方案的？

**一句话破题**：多 Agent 慢通常不是单个接口慢，而是**“多轮串行 LLM 往返 × 每轮深度思考 × 首尾双重长文本生成 × 大 Prompt Prefill”的乘法效应**。

**项目真实排查拆解（以一次常规问数为例，耗时 55~105s）**：
1. **现状瓶颈量化**：
   - **同质慢模型复利**：主路由分发、查表、校验 SQL、确定性填报审批等全部复用同一个带 `REASONING_CONTENT` 深度思考的模型，单轮 `think` 耗时 5~15s，6~10 轮串行直接拉爆延迟；
   - **SOP 诱导伪串行**：`validateSql` 与 `executeSql` 强拆两轮（尽管 `ExecuteSqlTool` 内部已有 `SqlSafetyGuard` 双保险）、68 张固定白名单表每次新会话现调 `listTables`、探查工具（`describeTables`/`lookupGlossary`/`currentTime`）逐轮单发未利用底层 `ToolCallExecutor` 并发能力；
   - **双重总结**：子 Agent 输出整篇 Markdown 报告后返回主路由，主路由再深度思考 + 重新排版输出一遍（白耗 10~25s）；
   - **上下文过重**：`SKILL.md` 偏重且每请求读盘、子 Agent 沿用 100 条/90K 高压缩阈值。
2. **已落地缓解 vs 下一步分阶段架构演进（清晰区分边界）**：
   - **当前已落地**：子 Agent 轮次封顶 35 轮；`data-analysis` 加入 SQL 步数预算铁律（轻量 1~2 条、完整报告 3~6 条）；审核/填报通过非阻塞 `UI_BLOCK` + 限制主路由复述 ≤60 字显著压缩二次输出；预审引擎与长期记忆蒸馏已率先独立路由到高速模型 `glm-5.3-flash` 并默认关思考。
   - **下一步 P0/P1/P2 演进路线（预期将问数从 55~105s 压降至 12~24s，提速 ~75%）**：
     - **P0**：主路由与流程型子 Agent 差异化绑定快模型/强制关思考；彻底将 `validateSql` 收敛进 `executeSql` 砍掉 1 整轮；单子 Agent 委派支持 `directReturn` 直出透传跳过主路由复述；
     - **P1**：将 68 张表精简目录预置进 Prompt 省去 `listTables`，引导首轮并发探查；`SKILL.md` 瘦身 + 内存缓存；为子 Agent 单独配置更激进的 `ContextPolicy`（如 24~30 条 / 20~25K token）；
     - **P2**：按钮结构化消息与 `/斜杠命令` 走规则 Fast-Path 0ms 跳过主路由 LLM；只读问数子任务开放细粒度并发。

---

## 模块二：Agent 核心执行引擎、状态机与并发控制（Q6 – Q9）

### Q6. ReAct 执行循环怎么防止死循环、坏 JSON 参数和同轮并发工具冲突？

**一句话破题**：靠**四道内核防线**：最大步数强制收敛（`forceFinal`）、参数敏感的三级循环熔断（`LoopGuard`）、零依赖坏 JSON 兜底（`JsonRepairUtil`）、以及**普通并发 / 写操作与子 Agent 自动切串行**的智能调度器。

**项目真实实现细节**：
1. **三级循环熔断器（`LoopGuard`，源于 `TodoWrite` 死循环事故）**：
   - **判定非常克制**：只对**纯单工具轮**且**参数与上次纯轮完全一致**（`lastPureArgs` 比对）的工具计数。参数变了（例如换了 SQL 或更新了计划状态）视为有效进展不计数；混合轮既不计数也不清零（防止模型穿插 `context_reload` 绕过计数）；并支持 `ignore-tools: executeSql` 豁免合法高频工具。
   - **阶梯响应**：第 3 次 `WARN`（工具结果末尾注提示）→ 第 5 次 `ESCALATE`（明示即将熔断）→ 第 7 次 `BREAK`（跳过执行，触发 `scheduleRound(true)` 不带工具逼出终答）。
   - **配套节奏护栏（`PlanSyncReminder`）**：用过 `TodoWrite` 的会话每连续 5 轮未更新计划，在末工具结果追加提醒，纠正进度条滞后跳格。
2. **流式坏参兜底与强制终轮**：
   - `AgentLoopExecutor.mergeToolCall` 合并流式分片后，经 `JsonRepairUtil.isValidJson()` 做括号配平校验，空参或残缺 JSON 强制退化为 `"{}"`，防止脏参数进入消息历史引发下轮 LLM API 400；
   - 触达 `maxRounds`（主 50 / 子 35）时补配对占位响应并调 `scheduleRound(true)` 无工具收口。
3. **并发 vs 串行自动切换（[ToolCallExecutor.java](../../backend/mini-agentx-core/src/main/java/com/llmetor/miniagentx/agent/ToolCallExecutor.java)）**：
   - 只读工具提交至独立 `toolPool` 并行提速，完成后按原序发 `TOOL_END`；
   - 只要本轮任一工具命中 `DEFAULT_SERIAL_TOOLS`（11 个高危写/HITL/表单工具）或 `instanceof SubAgentTool`，整批自动切入 `executeSerialAsync` 串行队列，透传 `HitlQueueInfo(index, total, upcoming)` 供前端展示排队进度，且遇 `HitlParkException` 或用户【全部拒绝】立刻截断后续工具绝不偷跑。

**追问点：工具执行抛异常会让整个 ReAct 循环挂掉吗？**
- 不会。除 `HitlParkException` 外，业务工具异常会被捕获并封装成错误结果、`TOOL_END(success=false)` 回灌给模型，驱动模型自我纠错（比如修正 SQL 或补参数）；只有 LLM 本身网络/服务报错才会触发 `maxRetries=3`（间隔 3s）的 `Mono.delay` 重试。

---

### Q7. 如何实现 SSE 流式输出的“刷新不丢（断线续传）”和“新消息顶掉旧回答（`takeOver`）”？

**一句话破题**：核心是把 **“Agent 后端执行生命周期”与“前端 HTTP SSE 连接生命周期”彻底解耦**，通过带递增序号的 `ConnectableFlux.replay()` 内存回放流实现断线续传，通过受控中断 + 有限等待实现新消息无缝顶掉旧流。

**项目真实实现细节**：
1. **刷新不丢（[InMemoryLiveStreamRegistry.java](../../backend/data-agent-server/src/main/java/com/llmetor/dataagent/dataagent/stream/InMemoryLiveStreamRegistry.java) + `AgentController`）**：
   - **执行与连接解耦**：`register(convId, ownerUserId, source)` 先用 `.index((i, evt) -> id = i + 1)` 赋全局递增 SSE `id`，包装成 `ConnectableFlux` 调用 `.replay()` 并立即 `.connect()` 后台消费。前端刷新/切 tab/断网只会取消前端订阅，后端 Agent 照常跑完并一次性落库 `agentx_session` + `agentx_ui_block`。
   - **增量续传**：页面恢复先查 `GET /agent/stream/status`，再带 `recovery=true, startSeq=N` 重连 `/agent/stream`；后端校验存在性（404）与属主权限（403）后调用 `entry.replay().skipUntil(id >= startSeq)`，瞬时补齐断网期间漏掉的事件并无缝衔接实时尾流。
   - **心跳与防并发误删**：`withHeartbeat()` 叠加 25s SSE 注释心跳（`:keepalive`，不进回放缓存）防代理断连，`spring.mvc.async.request-timeout: -1` 适配长窗口；流结束 `doFinally` 用 `live.remove(convId, entry)` 按键值精确摘除，防止旧流收尾误删同会话刚启动的新流。
2. **可顶掉（`takeOverActiveStream`）**：
   - 非恢复请求发现活跃流时：先对活跃 `FILL_FORM` 释放旧等待线程但**保 DB 为 `PENDING`**（支撑挂起期对话预填表单）→ 调 `interrupt()` 打断旧流并保存半截回答入历史 → **最多轮询 30×100ms（3s）**等旧流注销（超时返回 HTTP `409 CONFLICT` 兜底互斥）→ `discardInterruptedState` 级联清旧主/子快照 → 撤回其余旧待决卡片（在流头拼 `HITL_WITHDRAWN`）→ 启动新一轮。

**追问点：单机内存版 `InMemoryLiveStreamRegistry` 多实例部署怎么办？**
- 诚实说明现状与演进：当前单机部署采用内存 `ConnectableFlux` 零序列化开销、开发运维最简；多实例水平扩展时，只需为 `LiveStreamRegistry` 新增 Redis Stream 实现（`XADD` 写事件、`XREAD` 按 `startSeq` 续读 + Pub/Sub 跨节点发 `interrupt` 指令），`AgentController` 接口层无需改动。

---

### Q8. 深度思考模型（DeepSeek / Qwen / MiniMax / GLM）的思考流如何拆分？动态关思考踩过什么坑？

**一句话破题**：内核通过三态 `ThinkingMode` + 跨 chunk 前缀状态机 `ThinkTagParser` 统一兼容两类协议的思考流拆分，并通过数据库驱动的 `extraBody` 动态参数解决不同厂商关思考协议碎片化问题。

**项目真实实现与踩坑实录**：
1. **三态思考分流（`ThinkingMode` + `ThinkTagParser`）**：
   - `REASONING_CONTENT`（生产默认）：从 Spring AI `AssistantMessage.getMetadata().get("reasoningContent")` 提取思考增量发 `THINKING`，并记录首末思考块时间差计算 `think_duration_ms` 写入 Trace；正文直发 `TEXT`。
   - `THINK_TAG`（适配 `<think>...</think>` 内嵌流式输出）：由于流式 chunk 随时可能把标签劈成两半（如 `<th` + `ink>`），`ThinkTagParser` 用 `longestSuffixPrefix()` 暂存残缺标签前缀等待下一 chunk 拼接，流结束 `flush()` 保证不吞字。
   - `DISABLED`：经 `ThinkTagParser` 剥离思考段，仅发正文。
2. **多模型热配置与关思考的真实坑点**：
   - **坑 1（Spring AI 1.1.0 丢弃 `extraBody`）**：在 `backend/pom.xml` 中明确锁定 **Spring AI 1.1.4**，因为 1.1.0 版本 `OpenAiChatOptions.extraBody` 在 `createRequest` 阶段被静默丢弃，导致 `{"enable_thinking":false}` 根本发不出去，后来通过抓包实测并升级 1.1.4 才解决。
   - **坑 2（厂商关思考协议不统一）**：Qwen/DashScope 是 `{"enable_thinking":false}`，智谱 GLM 是 `{"thinking":{"type":"disabled"}}` 且自定义 `completions_path` 无 `/v1` 段。我们在 `agentx_chat_model` 表中按模型持久化 `thinking_off_param` 和 `completions_path`，`ChatModelManager` 按配置指纹惰性缓存独立 `OpenAiChatModel` 实例。
   - **坑 3（不支持关思考的模型直接 400/422）**：在长期记忆蒸馏执行器 `MemoryResilientChatExecutor` 中做了**能力探测降级缓存**——优先注入 `thinkingOffParam`，若遇 400/422 自动降级开启思考重调，并将该模型“不支持关思考”的标记缓存 6 小时（模型配置变更时通过 `ChatModelManager.addInvalidateListener` 实时失效）。

---

### Q9. 用户手动点击“停止”后再发新提问，为什么会引发跨轮意图污染？如何三层根治？

**一句话破题**：**为满足 OpenAI `tool_call` / `tool_response` 配对协议而注入的每一句占位文案，都会进入后续轮次的上下文并真实参与 LLM 推理**；用笼统带祈使句的占位文本，会反向诱导大模型续接用户早已放弃的旧意图。

**项目真实事故与根治方案（2026-12-03 排查复盘）**：
1. **事故现场**：审核员操作序列：`我要处理任务` → `查看详情` → `换个任务`（刷新 57 条待审）→ `电调`（思考中途**手动点击停止**）→ `第二条`。
   - 预期：查看最近待审列表的第 2 条。
   - 实际：主路由下发 `待审任务列表按「电调」筛选，查看第2条的详情`，导致审核专员盲筛 `电调`/`电`/`调度` 空跑 4 步、浪费 **27.5s**。
2. **根因还原**：
   - 手动停止时 `AgentLoopExecutor.closeDanglingToolCalls()` 为了防止下轮调用因孤儿 `tool_call` 报 400，写入了占位响应：`"[占位] 本轮工具调用未产生真实结果（轮次上限/中断），请基于已有信息作答。"`。
   - 它把「**用户主动停止放弃**」与「**系统异常/超轮次**」混为一谈，且结尾带祈使句「请基于已有信息作答」。主路由在 Round 4 的真实 `thinking` 里认为“电调只是中断没跑完”，于是强行把两轮意图拼到了一起。
3. **三层落地根治**：
   - **内核占位语义拆分**（`AgentLoopExecutor.java`）：拆分为 `PLACEHOLDER_MAX_ROUNDS` 与 `PLACEHOLDER_USER_INTERRUPT`（`"[占位] 本轮执行已被用户手动停止，工具调用已取消。若用户随后提出新问题，视为已放弃本轮未完成请求，无需延续或拼接本轮的查询条件。"`），同时保留 `[占位]` 前缀以兼容空发送纯恢复时的 `stripTrailingPlaceholderResponses()` 剥离。
   - **服务端新提问丢快照**（`AgentController.java`）：手动停止后用户发了非空新消息时，直接 `discardInterruptedState` 走全新独立轮次，不再拼旧断点澄清语。
   - **主路由抗污染铁律**（`DodoAgent.ROUTER_SYSTEM_PROMPT`）：明文规定“已停止轮次不串味”，遇到简短导航口令基于最近一次**已完成**的有效上下文理解。

---

## 模块三：HITL（人机协同）与交互范式设计（Q10 – Q13）

### Q10. 你们的 HITL 体系是如何设计的？为什么要分“五层交互边界”和“三条执行轨道”？

**一句话破题**：纯靠 LLM 文本让用户“回复序号 A1 / 手打确认”体验脆且不安全；我们建设了支持 **8 种业务/通用卡片**的持久化 HITL 底座，用「**五层交互边界**」防止弹窗疲劳，用「**三条执行轨道**」平衡响应延迟、长窗口等待与免 LLM 提效。

**项目真实实现细节**：
1. **五层交互边界（防过度弹窗疲劳，固化在 [system-prompt.md](../../backend/data-agent-server/src/main/resources/prompts/system-prompt.md) 与各工具中）**：
   - **L1 可选澄清**（`ask_user_question(required=false)`）：仅限宽泛分析或高歧义口径，支持跳过；单对象先查库核验，唯一命中绝不弹卡；
   - **L2 业务必选与收参**（`ask_user_question(required=true)` + 专用向导卡 `FILL_LOCATOR`/`FILL_NODE`/`FILL_FORM`/`REVIEW_WORKBENCH`）：选对象、多对象消歧、收集审批意见，能合在一张卡绝不连弹两张；
   - **L3 批量计划确认**（`confirm_plan`）：批量改不涉及、新增自定义类别、部分通过逐条清单确认；
   - **L4 高危写操作自动拦截**（系统级 `PERMISSION` 红色授权卡）：提审、通过、驳回、重提等写工具参数收齐后直接调工具，由后端代码硬拦截弹窗，**严禁 LLM 在正文让用户手打确认或代签**；
   - **L5 专用文件上传槽**：保留输入区直传与待补槽，禁用问答卡替代上传。
2. **三条执行轨道（`DecisionService` + `DecisionAwaitRegistry`）**：
   - **轨道 1 · 快路径原地唤醒（`INLINE_RESUMED`，HTTP 202）**：工具发 `HITL_REQUEST` 后在当前线程阻塞等待（统一放宽至 **30 分钟长窗口** `inline-await-seconds: 1800`）；用户点击卡片落库后，内存 `CompletableFuture` 毫秒级唤醒工具线程原地继续，**零额外 LLM 消耗**。
   - **轨道 2 · 慢路径挂起与原地重放（`NEED_RESUME`，HTTP 200）**：超 30 分钟或服务重启触发 `HitlParkException`，落盘 `PauseState(HITL_TOOL_REQUEST, decisionId, pending, remaining)` 释放线程；用户事后签字后走 `resumeStream(convId, null)`，本地按原 `decisionId` 直接重放挂起工具（跳过已决弹窗、不重走 LLM）。
   - **轨道 3 · 快轨直出终签（`FAST_TRACK_DIRECT`）**：审核工作台点击「采纳 AI 预审建议，直接终签」时，后端直建 L3 授权卡，批准后经 `ReviewFastSubmitService` 同步调主平台写库，**全程 0 次 LLM 调用**。

---

### Q11. HITL 挂起期间遇到服务重启、多实例集群或写接口 504 超时（结果未知）怎么兜底？

**一句话破题**：分别通过「**等待前预落盘 + `SmartLifecycle` 优雅挂起**」、「**本地 Future + 2s DB 轮询双唤醒**」、以及「**`VERIFY_OUTCOME` 人工核对卡严禁盲目重试**」三套生产级容错机制兜底。

**项目真实实现细节**：
1. **等待期间进程重启/发版不丢现场**：
   - 工具进入阻塞等待前，先执行 `ToolExecutionContext.savePreParkState(decId)`（子 Agent 弹卡也会穿透回调外层预落盘），在不改动内存 `messages` 的前提下预先把 `PauseState` 写入 `agentx_pause_state`（TTL 7 天）；
   - `DecisionAwaitRegistry` 实现 Spring `SmartLifecycle` 且 `getPhase() = Integer.MAX_VALUE`（确保早于 DataSource 关闭），停机时批量唤醒所有等待线程返回 `PARKED`，工具抛出 `HitlParkException` 优雅收尾；重启后用户点击卡片自动切换慢路径 `NEED_RESUME` 恢复执行。
2. **零中间件兼容多实例集群唤醒**：
   - 如果用户点击卡片的 `POST /api/hitl/decisions/{id}/decide` 路由到了节点 B，而阻塞线程在节点 A，节点 A 的本地 `CompletableFuture` 不会触发；
   - 因此 `DecisionAwaitRegistry.registerAndAwait()` 内置了 **本地 Future 毫秒唤醒 + 每 2 秒 DB 轮询兜底（`DB_POLL_INTERVAL_MS = 2000L`）**，不引入额外 MQ/Redis 订阅即可在多实例下稳定唤醒。
3. **高危写接口超时（504 / SocketTimeout）严禁自动重试**：
   - 审批通过/驳回一旦因为网络超时返回 `UnknownOutcomeException`，自动重试极易引发重复审批或状态错乱。
   - `HitlToolHelper.executeWithVerifyOutcome()` 截获不确定超时后，自动弹出 **`VERIFY_OUTCOME`（核对型）卡片**引导审核员赴主平台确认实际结果，提供三态回执：`CONFIRMED_SUCCEEDED`（补记成功审计）/ `CONFIRMED_NOT_APPLIED`（安全重发一次）/ `ABORTED`（中止）。

---

### Q12. 多 Agent 下审核场景为什么会出现“盲审”？你们是如何演进到“左聊右审分屏工作台 + 挂起期对话协同”的？

**一句话破题**：盲审的本质是**“信息展示与决策交互在多 Agent 下的结构性撕裂”**——子 Agent 的详情正文藏在折叠抽屉里，但阻塞弹出的通用问答卡却顶到了主界面底栏；我们用「**正文上提兜底 → 非阻塞 `UI_BLOCK` 左聊右审分屏 → 挂起期表单/工作台上下文注入**」彻底重构了交互范式。

**项目真实演进（2026-12-01 复盘 → 当前已落地架构）**：
1. **痛点根因**：单 Agent 时“正文输出全景表 → 弹卡选择”在同一个气泡里；切到多 Agent 后，子 Agent 正文默认进了右侧折叠的 `SubAgentDrawer`，调用 `ask_user_question` 阻塞时主路由还没机会汇总，用户对着只有一行标题的弹窗被迫“盲审”。同时还存在无法在线预览原始附件、审核连弹 2~4 张卡、选下级审批人显示纯数字 ID 等缺陷。
2. **三步治本落地**：
   - **通用防盲审（正文先行门控）**：`AskUserQuestionTool` 自动抓取 `ToolExecutionContext.currentRoundText()` 写入 `contextMarkdown` 兜底；前端 `ChatView.vue` 实现「主正文 → 子专员弹卡前正文 → `contextMarkdown`」三选一自动上提至主对话流，流式播完再解锁卡片，遵循「**正文看全景，卡片只做选**」。
   - **左聊右审一体化工作台**：引入非阻塞 `UI_BLOCK` 协议与 `ReviewSplitWorkbench.vue`（左栏自然语言对话、右栏任务队列表 + 带附件预览/红黄绿 AI 预审体检单的详情面板），用 `GetReviewDetailTool` 透出附件链接并加 `sessionDetailGuards` 单轮防盲扫护栏；同时修复 `ApproveTaskTool` 反查展示「姓名（部门）」、在 L3 红卡完整透出逐条 PM 意见和部分通过逐行明细，实现“所见即所签”。
   - **挂起期对话协同（双向联动不作废卡片）**：当 `FILL_FORM` 或 `REVIEW_WORKBENCH` 打开时，`DodoAgent` 动态往上下文注入 `<当前正打开的资料填报表单>` / `<当前正打开的审核工作台>`；用户在左侧口述“4~6 项不涉及”或“把第 2 条驳回意见改委婉点”，`takeOver` 保护机制保留待决卡为 `PENDING`，并精准路由给对应专员调 `prefill_fill_form` / `patchPrecheckDraft` 实时推 `FILL_FORM_PREFILL` / `PRECHECK_DRAFT_PATCH` 高亮回填右侧面板。

---

### Q13. 高危业务写工具如何做到防伪造身份、防双击重放、防数据漂移和防越权授权？

**一句话破题**：**绝不信任 LLM 传参，也绝不信任前端单次提交**——我们在工具层、HITL 审批层和主平台层建了五道确定性代码防线。

**项目真实实现细节**：
1. **身份防伪造（`ToolCallExecutor.injectToolParams`）**：解析工具 JSON Schema 声明字段，把 `RunnableParams.toolParams` 中的可信 `userId`/`token`/`tenantId`/`conversationId` **强制覆盖**进执行参数（LLM 漏填则补、伪造则覆盖），同时前端 `TOOL_START` 经 `maskSensitiveArgs` 将凭证脱敏为 `***`。
2. **按钮级功能权限双校（`FunctionPermissionChecker`）**：写工具执行前查 `system_user_role → system_role_menu → system_menu(type=3)` 校验操作权限（30s 缓存），调用华西主后端 REST 时主后端再用用户自己的 `Bearer token` 做二次权威鉴权。
3. **防双击幂等与并发防篡改（`DecisionService`）**：
   - `owner_user_id` 强校验（防止他人越权签字）；
   - `revision` CAS 乐观锁防并发竞态；
   - `(decision_id, command_id)` 部分唯一索引实现请求级幂等防双击；
   - `payload_hash`（SHA-256）校验防决策单生成后底层业务数据漂移（快轨终签落库前同样二次复核待审快照一致性）。
4. **会话级放行红线（`agentx_decision_grant`）**：
   - 仅允许 `PERMISSION` 且 `allowSessionGrant=true` 的工具走会话级放行，收集型/计划确认型/核对型硬编码禁止；
   - 按 `(user_id, conversation_id, scope_key)` 精确匹配，硬上限 `20 次 / 2 小时`，且提供 `/api/hitl/grants/{id}/revoke` 随时一键撤销。

---

## 模块四：上下文工程（对话内记忆）与 L0-L3 长期记忆（Q14 – Q18）

### Q14. 对话内上下文工程（L1/L2/L4 压缩 + `context_reload`）如何做到“压缩不丢信息”且绝不破坏 Tool-Calling 协议？

**一句话破题**：核心是「**双视图隔离（`original` 用户看 / `working` 模型读）+ 三层低成本优先压缩 + `OffloadStore` 可逆归档取回 + 协议配对高于压缩收益**」。

**项目真实实现细节**（[ContextCompactor.java](../../backend/mini-agentx-core/src/main/java/com/llmetor/miniagentx/context/ContextCompactor.java)）：
1. **双视图 + 跨请求复利（`AgentxSessionStore`）**：
   - `original_messages` 只增不减（存历史真相供前端回放）；`working_messages` 全删全插（存压缩后链，下次请求优先加载，让省下的 Token 在同一对话多轮请求间复利）；`offload_context` 复用同表按 UUID 存原文归档。
2. **触发时机与双阈值**：
   - 每轮 LLM 调用前同步检查：**非系统消息数 ≥ 100 或估算 Token ≥ 90K（≈128K×0.7）任一触发**（防条数多但短、也防条数少但单条大）；
   - 零依赖 `TokenEstimator`（`round(cjk/1.5) + (other+3)/4`）省掉几十 MB tokenizer 词典与维护成本，服务粗粒度阈值决策绰绰有余；
   - 链尾最近 **50 条为保护禁区**，任何策略不碰，骑边界的工具段整段放弃不拦腰截断。
3. **L1 → L2 → L4 成本递增策略链（先触发者赢，每轮最多压一层防过度压缩）**：
   - **L1（纯规则零成本）**：历史区连续工具响应 ≥6 条且 ≥5,000 token → 连带前导 `assistant(toolCalls)` 整段卸盘，换成含工具名 + 参数前 100 字 + 结果前 200 字预览的小抄（+ `uuid`）。
   - **L2（纯规则零成本）**：历史区单条 >2,000 token 的消息（**铁律：跳过带 `toolCalls` 的 `AssistantMessage`**）→ 原地换成前 200 字预览 + `uuid`，保留原 `tool_call_id` 配对结构。
   - **L4（兜底 LLM 摘要）**：完整历史对话轮 ≥5,000 token → 从近往远最多摘要 3 轮，**保留 `UserMessage` 原话**，整轮归档换摘要 + `uuid`。
4. **可逆取回闭环与容错**：
   - 挂载 `context_reload(uuid)` 工具，按 UUID 精确回读原文（经 `MessageTextRenderer` 完整展开思考/正文/工具参果，32K 字符截断），取不到时返回防幻觉提示“未找到，请勿编造原文”；
   - 压缩属于增益非关键路径，任何异常仅 `warn` 不阻断主流程，且 `enableCompaction=false` 一键可逆。

---

### Q15. 你们的 L0-L3 可插拔长期记忆是如何设计的？为什么用 `pgvector + pg_trgm` 双路 RRF 混合检索？

**一句话破题**：对话内压缩解决“单窗口不爆”，跨对话长期记忆解决“换新窗口依然记得你的偏好、项目别名和业务习惯”；我们基于 PostgreSQL 原生能力建了可插拔的 **L0-L3 四层漏斗记忆**，兼顾召回精度、零额外中间件和 Prompt Cache 稳定。

**项目真实实现细节**（`backend/data-agent-memory` + [V09__long_term_memory.sql](../../sql/memory/V09__long_term_memory.sql)）：
1. **L0–L3 四层物理建模**：
   - **L0 原始对话**：零副本复用 `agentx_session` 的 `original_messages`，供后台游标增量蒸馏与 `memory_search_history` 原话回溯；
   - **L1 原子事实便签（`agentx_mem_atom`）**：最小事实单元（`persona`/`episodic`/`instruction`），配 `vector(1024)` HNSW 索引 + `content_tokens` GIN `pg_trgm` 索引 + 软删版本链（`status`/`superseded_by`）；
   - **L2 场景档案（`agentx_mem_scene`）**：按 `(tenant, user, agent_scope, scene_name)` 聚合专题长档案（≤1500 字，带热度 `heat`）；
   - **L3 用户长期画像（`agentx_mem_persona`）**：每用户 1 行高密度画像（≤2000 字）。
2. **为什么选 `pgvector + pg_trgm` 双路 RRF 融合而非纯向量检索**：
   - 业务场景充满专有名词、项目代称（如“老王一号项目”）、编号和特定口径，纯 Embedding 向量检索对精准字面/简称极易漏召回；纯关键字又抓不住语义改写。
   - `PgNativeLongTermMemory.searchAtoms` 并行跑路 A（`pgvector` 余弦距离 Top `max(topK*3, 15)`）+ 路 B（Jieba 分词 + `pg_trgm` 相似度 + `ILIKE`），在 Java 侧做 **RRF 融合（`K=60`）**，再按 `topK=5` 和 `2000` 字符预算双截断，总超时 3000ms 严格 **Fail-Open**。
3. **可插拔与 C 模式热开关**：
   - `data-agent.memory.enabled=false` 时 `@ConditionalOnMissingBean` 自动退化为 `NoopLongTermMemory`（零建表、零线程池、零工具 Schema 注入）；
   - 运行期支持 `agentx_mem_setting` 全局+用户双级热开关（2s 本地 TTL 缓存），切换即时生效。

---

### Q16. 长期记忆怎么防范“绕过行级数据权限泄密”以及“多 Agent 双重蒸馏”？

**一句话破题**：这两处是企业级 Agent 上长期记忆最隐蔽的架构雷区——我们靠 **蒸馏源头物理切除 `ToolResponseMessage`** 堵死权限渗漏，靠 **主/子分离 `TraceCollector`** 堵死双重蒸馏。

**项目真实实现细节**：
1. **防权限渗漏（四重红线）**：
   - **蒸馏清洗物理切除**（[MemoryQualityFilter.java](../../backend/data-agent-memory/src/main/java/com/llmetor/dataagent/memory/service/MemoryQualityFilter.java)）：在把 L0 对话送进蒸馏 LLM 之前，**强制丢弃所有 `ToolResponseMessage`**——这意味着 `executeSql` 返回的数据行集、审批台账明细、项目敏感指标**绝无可能**进入长期记忆库，从根源阻断用户权限降级后靠历史记忆绕过 DataScope 查到旧数据的隐患；同时剔除含 `*{6,}` 脱敏掩码和 Prompt 注入特征的消息。
   - **租户+用户双隔离**：所有表强制 `(tenant_id, user_id)` 复合过滤，L0 回溯 `doSearchHistory` 带 `EXISTS (SELECT 1 FROM agentx_conversation WHERE user_id = ?)` 硬隔离；工具层通过 `MemoryToolContextHelper` 强绑内核 `RunnableParams`，绝不信任 LLM 传的用户 ID。
   - **开机注入防误当实时数据**：`MemoryPromptTemplates.formatBootstrapBlock` 对记忆内容做 XML 转义，并在块头部写死红线「记忆仅反映偏好与背景，严禁当作实时业务数据直接作答」。
2. **防多 Agent 双重蒸馏**：
   - `MemoryCaptureCollector` 挂载在内核 `TraceCollector.closeSession`（仅 `completed` 终态 0ms 异步投递）。
   - 如果把同一个 `traceCollector` 传给主路由和子 Agent，一轮对话结束主子都会触发记忆提取，不仅翻倍烧 Token 还会引发同内容并发冲突。因此 `DodoAgent` 专门构造了**不含 `MemoryCaptureCollector` 的 `subAgentTraceCollector`** 传给子 Agent，只在根主会话收口时统一采集。

---

### Q17. 长期记忆的异步蒸馏节奏、冲突覆盖、主动存档锁竞争与记忆膨胀是怎么治理的？

**一句话破题**：用「**暖启动+稳态+空闲兜底**」控制蒸馏成本，用「**召回 Top-5 + LLM 四选一仲裁**」解决事实更新冲突，用「**2s `tryLock` 退让**」保护在线 `memory_save` 延迟，用「**同域低热合并红线**」压住 L2 无限膨胀。

**项目真实实现细节**（`MemoryDistillPipeline` + `MemorySweepJob`）：
1. **三段触发节奏**：
   - **暖启动**：`warmupThresholds = [1, 2, 4]`（新会话前几次交互尽快学到用户称呼/偏好，给用户即时正反馈）；
   - **稳态**：每满 `5` 轮批量蒸馏一次，单批窗口 10 条消息 + 5 条背景上下文，单次最多连续跑 3 批防长任务饿死队列；
   - **空闲兜底**：`MemorySweepJob` 每 120s 扫描 `agentx_mem_checkpoint` 中 `pending_turns > 0` 且空闲超 10 分钟的会话补齐蒸馏，防零碎短对话漏提。
2. **两阶段提取与四选一冲突仲裁**：
   - 阶段一用 `<background_dialogue>` + `<target_dialogue>` XML 隔离提取候选 L1（每批上限 20 条）；
   - 阶段二对每条候选检索旧活跃 L1 Top-5，由 LLM 裁决：`store`（新增）/ `update`（写新版本行 `version+1`，旧行软删置 `status='superseded', superseded_by=newId`）/ `merge`（原地融合更新）/ `skip`（重复跳过），全量变更写入 `agentx_mem_op_log` 可解释审计。
3. **主动存档（`memory_save`）锁竞争退让**：
   - 单用户写链路由 **64 槽位分段 `ReentrantLock`** 串行化；但后台蒸馏持锁期间可能含多次 LLM 调用，如果用户在此时触发同步 `memory_save`（priority=85）死等锁会卡死在线对话。
   - 设计权衡：`saveExplicitAtom` 采用 `lock.tryLock(2, SECONDS)`，2 秒拿不到锁直接降级跳过冲突仲裁原地落库，随后立刻失效缓存并异步维护 L2/L3。
4. **防记忆膨胀**：
   - **L2 场景硬上限**：单用户上限 15 个（警戒橙线 14），触发 `enforceL2SceneBudget` 时**按 `agent_scope` 分组严禁跨域合并**，挑选同域 `heat ASC, updated_at ASC` 最低热的两个场景交 LLM 合并并在事务内迁移关联 L1 的 `scene_name`；单份 L2 硬截断 1500 字。
   - **L3 画像重写**：活跃 L1 首次 ≥3 条生成，此后每净增 20 条取 Top-40 活跃 L1 全量重写，硬截断 2000 字。
   - **工具防滥用护栏**：`MemoryToolGuard` 限制单轮检索类工具最多 3 次、`memory_save` 独立配额最多 2 次，互不抢占。

---

### Q18. 在长对话、动态时间、长期记忆并存的 Agent 里，你们怎么保护 LLM 的 Prompt Cache（KV Cache）命中率？

**一句话破题**：Prompt Cache 的命脉是 **前缀字节级完全稳定**；任何会逐轮变化的内容（当前时间、本轮记忆更新、临时文件状态）只要塞进 `SystemMessage`，就会导致每轮全量重算 Prefill。

**项目真实的三项保缓存工程设计**：
1. **动态时间后置到当轮 `UserMessage`**：
   - 我们在 `AgentLoopExecutor.appendTurnTimeTag()` 中将 `[当前时刻：yyyy-MM-dd HH:mm:ss]` 拼在当轮 `UserMessage` 末尾（且蒸馏清洗 `MemoryQualityFilter` 时会自动剥离），绝不放进 `SystemMessage` 破坏前缀稳定。
2. **长期记忆开机预热块按会话冻结（`RedisMemoryBootstrapCache`）**：
   - 开机注入的 L3 画像 + Top-3 L2 场景目录按 `mem:init:{tid}:{uid}:{convId}:{scope}` 缓存 **30 分钟**，保证同一会话多轮对话内注入块字节级一致；
   - 当用户通过 `memory_save` 或管理台主动改了记忆时，如何实现跨实例 **O(1) 即时失效**而不跑危险的 Redis `KEYS`？我们采用了**双版本号键**（`mem:ver:global` 与 `mem:ver:user:{tid}:{uid}`）拼接进缓存 Key，更新时仅 `INCR` 版本号即可 O(1) 逻辑淘汰旧缓存。
3. **工具清单稳定 + `working_messages` 跨请求继承**：
   - 多 Agent 模式下 4 个子 Agent 工具组常驻固定，避免了单 Agent `tool_search` 动态变更工具定义引发的多次前缀失效；
   - 压缩后的 `working_messages` 跨请求持久化继承，避免下一次提问重新背负膨胀历史再重压一遍导致前缀反复抖动。

---

## 模块五：Text-to-SQL、安全纵深与行级数据权限（Q19 – Q22）

### Q19. Text-to-SQL 面对 68 张业务表和大量行业口径黑话（如双状态、版本快照、官方备案率），怎么把准确率做高？

**一句话破题**：靠「**白名单 M-Schema 结构化自省（含脱敏示例值探针）+ 43 条业务术语表精准双索引匹配 + 渐进式表探索 SOP**」，用确定性工程知识替代模型瞎猜。

**项目真实实现细节**：
1. **M-Schema 白名单自省与 PG 适配**（`dataagent/mschema/*`）：
   - **白名单优先**：`application.yml` 精确放行 **68 张**核心业务表/视图（`include-tables`），并用 `exclude-tables: agentx_*,QRTZ_*,infra_*,bpm_*` 兜底，彻底屏蔽无关系统表噪音。
   - **PG 迁移实坑**：从 MySQL 迁到 PostgreSQL 时，JDBC 元数据 `catalog`/`schema` 语义反转（PG 必须 `catalog=null, schema="public"` 否则扫进 `pg_catalog`），示例值探针标识符从反引号改为双引号，类型集补齐 PG 的 `BPCHAR`/`CHARACTER VARYING` 等。
   - **并发示例值探针 + 脱敏联动**：对非敏感字符串列并发采集最多 5 个 distinct 示例值（总超时 5s，单值超 30 字截断），并共享 `sensitive-filter.mask-fields` 永不采集敏感列样本；输出 XiYan-SQL 风格 M-Schema 文本，启动预热写入 Redis（TTL 7 天）+ 内存 `volatile` 降级兜底。
2. **业务术语表 `glossary.yml`（43 条）为什么用精确索引而非向量 RAG**：
   - `LookupGlossaryTool` 采用 `FunctionToolCallback` 编程式构建，启动时把 43 条术语目录与同义词动态拼入 Tool Description；执行体建立 `termIndex` + `synonymIndex`（小写归一）做**精确查表**。
   - **设计权衡（Why）**：财务/工程口径容不得“85% 相似的错误口径”。例如「备案率」必须直读 `doc_sub_phase_stats` 官方指标禁手算、「双状态」严格区分文件态 `not_applicable` 与审批态 `audit_status`、逗号分隔 `file_url` 必须用 `array_length(string_to_array(...))`、三张产值表路由与版本快照防重复 SUM——精确查表能保证“一词一标准答案”，未命中时返回全清单引导模型重试一次即可命中。

---

### Q20. 你们的 Text-to-SQL 执行链有几道安全与性能防线？为什么安全校验 Fail-Closed，而 EXPLAIN 预检 Fail-Open？

**一句话破题**：`ExecuteSqlTool` 强制执行**六步固定编排**（静态 AST 校验 → 权限 AST 改写 → EXPLAIN 预检 → 只读执行 → 敏感列脱敏 → 20 行预览截断）；**安全边界必须 Fail-Closed（宁可误拦绝不漏放），成本防线应该 Fail-Open（解析异常不阻断合法查询）**。

**项目真实实现细节**：
1. **Step 1 · 静态 AST 校验（`SqlSafetyGuard`，Fail-Closed）**：
   - 基于 JSqlParser（解析异常直接拒执行）；文本预扫拦 `LOAD_FILE`/`INTO OUTFILE` 等；强制单语句且必为 `Select`（含 CTE）；
   - 全 AST 遍历拦截 12 个高危函数（`sleep`/`benchmark`/`get_lock`/`sys_exec` 等）；
   - 递归校验嵌套子查询：禁 `FOR UPDATE/SHARE`、禁 `SELECT INTO`、有 `OFFSET` 必带 `ORDER BY`、单层 JOIN ≤3、禁 `CROSS JOIN`/逗号连接/无条件 JOIN 防笛卡尔积；
   - **LIMIT 强约束**：无外层 LIMIT 强加 `LIMIT 200`，超 200 自动下调。
2. **Step 2 · 数据权限 AST 改写（`DataScopeRewriter`，Fail-Closed）**：动态注入当前用户行级过滤条件（详见 Q21）。
3. **Step 3 · EXPLAIN 性能预检（`ExplainPrecheckService`，保守拦截 + Fail-Open）**：
   - **聚合查询直接放行**（含 `GROUP BY`/`HAVING`/`COUNT|SUM|AVG|MIN|MAX(`），因为聚合扫描行数大但结果有界，不能误杀核心报表 SQL；
   - 执行 PG `EXPLAIN (FORMAT JSON)`（5s 超时），DFS 展平计划树：捕获超时 `SQLState 57014` 拦截；拦截单表 `Seq Scan ≥ 100,000` 行；拦截多表 JOIN 估算行数乘积 `≥ 100 万` 且带全扫/join buffer 风险信号；其余 EXPLAIN 自身语法/兼容报错走 **Fail-Open 放行**。
4. **Step 4–6 · 只读执行、透明重试与脱敏截断**：
   - `ReadOnlyQueryRunner` 设 `conn.setReadOnly(true)` + `queryTimeout=30s` + `maxRows=201`；对连接异常（`08*`）和序列化冲突（`40001`）自动退避重试 2 次；
   - `SensitiveFilter` 按 `表.列 → 列名 → label` 三级原地掩码为 `********`；
   - 返回给 LLM 的 Markdown 表仅预览前 **20 行**（防大结果集撑爆上下文），报错则返回结构化引导供 ReAct 自动修正 SQL。

---

### Q21. 基于 SQL AST 改写实现行级数据权限时，怎么防 OR 优先级绕过、LEFT JOIN 退化和自引用子查询栈溢出？

**一句话破题**：AST 注入行级权限绝不是简单的字符串拼 `WHERE`——我们在对接华西 yudao **六档多值并集权限**的过程中，系统性踩过并封堵了这三大经典 AST 陷阱。

**项目真实实现与演进细节**（`DataScopeResolver` + `DataScopeRewriter` + `YudaoDataScopeRule`）：
1. **权限解析（从五档升级为六档多值并集，防吞档事故）**：
   - 优先解析 `system_role.data_scope_codes` JSON 数组（如 `[3,6]`），避免主后端冗余单值列 `data_scope` 只存最小值导致丢失兼职部门；跨角色取并集（`1=全部, 2=自定义部门, 3=本部门, 4=本部门及以下 BFS 展开 DeptTreeCache, 5=仅本人, 6=兼职部门`）。
   - **真实踩坑**：兼职部门刻意只查镜像表 `system_user_concurrent_dept`，不读 `system_users.concurrent_dept_ids`（该列存字符串数组 `'["2061..."]'` 曾导致数字解析静默失败）；`DeptTreeCache` 未就绪直接抛 `DeptTreeCacheNotReadyException`（Fail-Closed）。
2. **三组纳管表分派（38 张表）**：
   - `doc_project`：**即使是 ALL 档也不短路**，仍强制注入草稿可见性 `(status <> 0 OR creator = 'uid')` 对齐主后端；
   - `PROJECT_ID_TABLES`（35 张台账/动态表）：注入 `ref.project_id IN (SELECT id FROM doc_project WHERE (<projectPermSql>) AND deleted = 0)`（刻意不注草稿过滤防台账统计偏小）；
   - `WARNING_TABLES`（2 张预警表）：按部门/责任人精确分派。
3. **三大 AST 攻防解法**：
   - **防 OR 优先级绕过**：如果原 SQL 是 `WHERE a = 1 OR b = 2`，直接拼 `AND perm` 会变成 `a = 1 OR (b = 2 AND perm)` 导致权限形同虚设。我们在 `andIntoWhere` 和 `ON` 注入时，经 `ConditionBuilder.parse("(" + expr + ")")` 将原表达式强制包入 `Parenthesis`（同时绕开了当前版本 JSqlParser `Parenthesis.setExpression` 的列表越界 Bug），保证恒为 `(原条件) AND (权限条件)`。
   - **防 LEFT JOIN 退化为 INNER JOIN**：FROM 主表和 INNER JOIN 条件进 `WHERE`，**LEFT JOIN 右表权限必须注入该 JOIN 的 `ON` 子句**；遇到无法安全改写的 `NATURAL JOIN`、`LEFT JOIN ... USING` 或无 ON 的 `LEFT JOIN` 直接抛 `RewriteException` 拒绝执行。
   - **防自引用子查询栈溢出**：早期 `doc_project_member` 既是纳管表又是子查询载体时曾出现自引用栈溢出，当时做了表特判；现行引擎层通过**先递归改写用户全部内嵌子查询（CTE / UNION / WHERE / ON / FROM），再注入本层表权限**的顺序彻底根治——引擎注入的 `IN (SELECT id FROM doc_project ...)` 永不被二次扫描。

---

### Q22. 业务数据安全怎么做到“查不到 = 不存在”？如果模型把 SQL 权限条件或内部 ID 漏给用户怎么办？

**一句话破题**：光有 SQL 权限过滤不够，大模型天生爱“解释原因”导致侧信道信息泄露——我们构建了**数据库层 + 引擎层 + Prompt 披露红线**三位一体的防泄露体系。

**项目真实实现细节**：
1. **数据库与引擎层两级 Fail-Closed**：
   - `DataScopeRewriter` 遇异常先区分：结构拒写/部门树未就绪直接拒执行；其它意外异常自动回退 `DataScopeContext.selfOnly(userId)` 最小权限重试；权限部门并集为空时注入 `1 = 0` 恒假；
   - 敏感列 `SensitiveFilter` 同一份配置贯穿 M-Schema 示例值探针、`ExecuteSqlTool` 查询结果集、以及 `UserContextBuilder`。
2. **提示词层“查不到 = 不存在”铁律（`system-prompt.md` + `UserContextBuilder`）**：
   - 权限过滤后查询返回空集时，一律回答「您的名下未找到「XX」相关数据」，追问原因只允许说「可能是数据未同步或名称有偏差，请联系管理员核对」；
   - 严禁披露或暗示对象的任何属性（名称/状态/创建人/部门），**严禁向用户解释权限过滤、数据范围、未分配机制，严禁复述注入的 SQL WHERE 条件或暴露 `taskId`/`entryId` 等内部主键**。
3. **长期记忆层联动防侧漏**：`MemoryQualityFilter` 剔除全部 `ToolResponseMessage`，防止越权或过期业务数据被记忆记住并在未来泄露。

---

## 模块六：Skills 技能系统、MCP 工具治理与文件 RAG（Q23 – Q25）

### Q23. Skill 渐进式披露与延迟工具发现（`tool_search`）是如何协作的？为什么演进到多 Agent 后做了差异化收口？

**一句话破题**：单 Agent 时代靠「**Layer 1 元数据常驻 → Layer 2 按需加载 `SKILL.md` → `tool_search` 按需解锁业务工具**」解决 Prompt 与 Schema 爆炸；多 Agent 时代则把 4 个高频核心技能固化为物理隔离的子 Agent 换取低延迟与零串台，把渐进式披露留给长尾扩展技能。

**项目真实实现细节**：
1. **Skill 渐进式披露与安全生命周期（`SkillManager` + `SkillsTool`）**：
   - 本地 `./skills` 为权威源，启动 + 每 3 分钟同步至 `agentx_skill`；ZIP 上传用 `dest.normalize().startsWith(targetDir)` 防 **Zip Slip**，技能名双层校验防路径穿越；`builtin` 技能禁删可停用。
   - **三层披露**：Layer 1 每请求查 DB 把启用技能的 YAML frontmatter 拼进单一 `Skill` 工具的 description；Layer 2 模型按需调 `Skill(name)` 加载剥离 frontmatter 的 `SKILL.md` 正文；Layer 3 目录下 `references/` 和 `scripts/` 按需引用。
2. **延迟工具发现与 Fix B 发现态恢复（`DeferredToolRegistry` + `KeywordToolSearcher`）**：
   - 业务工具预分词缓存，通过 Jieba `INDEX` 模式按精确名 `+100`、名分词 `+50`、子串 `+20`、描述分词 `+10` 打分取 Top-8，解锁后在当前请求跨轮累积注入 `roundTools`；
   - **真实坑（Fix B）**：多轮追问或中断恢复时，新请求 `DeferredToolRegistry.Session` 账本是空的，但模型看到历史消息里调用过 `executeSql` 以为已经可用就直接调，结果报未注册。我们在 `initMessages` / `initMessagesFromResume` 增加了 `restoreDiscoveredToolsFromHistory()`，扫描历史文本自动恢复已发现工具账本。
3. **多 Agent 下的取舍**：
   - 4 个高频垂类技能（`VERTICAL_SKILLS`）改为 `SubAgentRegistry` 每请求热读最新 `SKILL.md` 直注子 Agent Prompt 并直挂隔离工具组，既砍掉首轮 `Skill` + `tool_search` 往返，又保留管理台在线改 Prompt 下一请求热生效的能力；非垂类扩展技能继续通过主路由的 `SkillsTool` 渐进式披露。

---

### Q24. 企业级 MCP（Model Context Protocol）客户端治理要解决哪些生产问题？你们怎么实现热生效和防工具劫持？

**一句话破题**：MCP 落地绝不只是连一个 Demo Server，核心在于**多传输协议统一、配置与连通解耦、凭据安全回传、以及运行期版本驱动热同步与命名空间保护**。

**项目真实实现细节**（`dataagent/mcp/*` + `DodoAgent.syncMcpToolsIfNeeded()`）：
1. **三型协议与非阻塞启动**：
   - 基于 `mcp-core: 1.1.0` 支持 `STREAMABLE`（HTTP Streamable + Bearer）、`SSE`（自定义 endpoint + Bearer）和 `STDIO`（本地子进程 command/args/env，强制 `auth_type=NONE`）。
   - 启动在守护线程 `mcp-init` 异步连通全部启用服务（单服务超时 1~300s 可配），绝不阻塞 Spring Boot 启动；`@PreDestroy` 优雅释放连接。
2. **保存与连通解耦 + 凭据回传契约**：
   - 外部 MCP 服务随时可能短暂抖动，新建/编辑连接失败**不回滚 DB**，而是落 `status=ERROR` 与截断错误原因供 `/sync` 重连；`/test` 接口用临时独立客户端测试完即关，不污染在线注册表。
   - Token 与含 `KEY/TOKEN/SECRET/PASSWORD` 的环境变量返回前端时自动掩码（前 3 后 4），前端原样回传含 `***` 时由 `mergeSecrets` 保留库中原值，避免“编辑别的参数把密钥覆盖成星号”。
3. **版本驱动热同步与防工具重名劫持**：
   - `McpClientRegistry` 维护线程安全工具表和 `volatile long version`，每次变更自增版本号；
   - `DodoAgent` 在每请求入口比对 `version`，变更时在 `mcpSyncLock` 下按注入模式更新：
     - `INJECT_ONLINE_TOGGLE`（如联网搜索 Tavily）：更新 `volatile onlineMcpTools`，仅前端打开联网开关时注入常驻层；
     - `INJECT_ALWAYS`（如图表服务）：先按记录的 `mcpDeferredToolNames` 全部反注册再重新注册（修复重名 `putIfAbsent` 残留旧实例的坑）。同时因为内建业务工具在构造期先于 MCP 注册，恶意或误配的外部 MCP 工具若与 `executeSql`/`approveTask` 重名，会被 `putIfAbsent` 自动拒绝覆盖，**防止工具劫持**。

---

### Q25. 对话文件问答（Tika/MinIO/PgVector RAG）怎么按文件大小和类型分流？生产中踩过哪些基础设施坑？

**一句话破题**：小文件走 RAG 既慢又丢全局结构，大文件全塞上下文又会爆窗口——我们按**类型与 10K 字符阈值动态分流**，并做了数据源隔离与大 Base64 传输防卡死改造。

**项目真实实现细节**（`dataagent/file/*` + `AnalyzeFileTool`）：
1. **上传期与问答期三路分流**：
   - **文本类（25 种格式）**：Apache Tika 2.9.2 抽取全文（放宽至 200 万字符），截断前 20,000 字存入 `extracted_text`。若全文 **≥ 10,000 字**且向量服务可用，经 `OverlapParagraphTextSplitter(chunkSize=500, overlap=50)` 按段落滑窗切块，以 **9 条/批**（避开 DashScope 单批上限）写入 `PgVectorStore`（`text-embedding-v3` 1024 维 + HNSW）置 `embed=1`；异常自动降级 `embed=0` 走直读。
   - **图片类（6 种格式）**：上传期不烧多模态模型，延迟到首次调 `analyzeFile` 时调 `MultimodalService` 识别并**懒写回 `extracted_text` 缓存**。
   - **会话文件指代消解**：`SessionFilesPromptBuilder` 把文件分「本次新上传」和「历史按轮分组」注入 Prompt，并仅在存在文件时条件注入 `analyzeFile`。
2. **四步文件内 RAG 检索（`EmbeddingService.ragRetrieve`）**：
   - `CompressionQueryTransformer`（重写为独立问句）→ `MultiQueryExpander`（1 原问 + 3 改写 = **4 路查询**）→ 每路强制带 `FilterExpressionBuilder.eq("fileid", fileId)` 隔离检索 `topK=5` → 按 `Document.id` 去重合并返回。
3. **三个真实基础设施踩坑**：
   - **Netty 大 Base64 卡死**：`MultimodalService` 刻意弃用默认 Reactor Netty，改用 JDK `SimpleClientHttpRequestFactory`（`HttpURLConnection`），规避 Reactor Netty 出站 buffer 发送高清 Base64 图片时的卡死问题；
   - **副库污染主库**：`application.yml` 排除 `PgVectorStoreAutoConfiguration`，`PgVectorConfig` 只注册 `pgVectorJdbcTemplate`（Hikari `maxPool=5`, `initializationFailTimeout=-1`），不暴露 `DataSource` Bean，既不污染 MyBatis 主数据源又保证向量库挂了不影响主服务启动；
   - **`commons-io` 传递依赖冲突**：在父 `pom.xml` 显式锁定 `commons-io 2.16.1`，覆盖 `jhighlight` 传递的 2.7，修复 `.doc` 解析 `NoSuchMethodError`。

---

## 模块七：智能预审引擎（多模态文档核验 + 规则与 LLM 混合架构）（Q26 – Q27）

### Q26. 审核场景为什么不让 Agent 现场逐个读附件，而是另建异步预审引擎？队列防重、防僵死和增量缓存怎么做？

**一句话破题**：一份工程台账常挂十几个几十页的扫描 PDF，现场同步审会等待数分钟且重复烧 VLM Token；因此我们把预审前置为**零侵入异步预审引擎**，审核员点开详情时秒级加载红黄绿体检单，把多模态重活从在线交互路径彻底剥离。

**项目真实实现细节**（[V11__review_precheck_engine.sql](../../sql/review/V11__review_precheck_engine.sql) + `dataagent/review/precheck/*`）：
1. **零侵入扫描 + 六档优先级调度**：
   - `PrecheckPollScheduler` 每 15s 轮询主库待审视图（`RedisPrecheckPollLock` SETNX 12s 防多实例重扫，水位线保护）；
   - 六档优先级：`P1 重提(100) > 点开按需 ON_DEMAND(90) > 超期(80) > 特殊流程/规则发版(60) > 常规(50) > 补跑(10)`。
2. **三道队列并发防重与防僵死锁**：
   - **防重入队**：PG 部分唯一索引 `uk_precheck_job_active_dedup(task_id, ledger_fingerprint, rule_bundle_hash) WHERE status IN ('QUEUED','RUNNING','DONE','PARTIAL_DONE')`；台账内容指纹或规则发版哈希变更时自动取消旧 `QUEUED` 入新单；
   - **抢单与租约自愈**：PG `FOR UPDATE SKIP LOCKED` 无锁化抢单；初始租约 **300s**，每完 1 条条目续租 **120s**；若宕机超时被回收，旧 Worker 写进度返回 false 即中止防双写；失败指数退避（`60s * 2^retry`，最多 3 次）；
   - **残缺自愈 + 写前防漂移**：点开详情无汇总时 `PrecheckOnDemandService` 自动作废脏终态 Job 并以 P90 插队补跑；汇总写库前最后一刻复查主库 `ru_task.status`，任务已撤回/办结直接 `CANCELLED` 拒写脏数据。
3. **四元组增量缓存（核心亮点）**：
   - `agentx_review_precheck_entry` 唯一键为 **`(entry_id, content_md5, rule_version, last_reject_hash)`**。
   - **为什么必须带上 `last_reject_hash`？** 业务高频出现“申报员没改附件就原样重提”或“规则没变但上次审出了新退回意见”。加入上次退回意见 SHA-256 哈希后，原样重提会强制穿透缓存重跑并触发 G1 二次重提闭环核验，杜绝误复用历史绿灯！而附件、规则、退回意见都没变的条目实现 0ms 缓存复用。

---

### Q27. PDF/扫描件的“盖章核验”直接丢给 VLM 极易产生幻觉，你们是如何用 HSV 物理初筛 × VLM 硬融合解决的？

**一句话破题**：纯视觉大模型对印章有极强的“脑补幻觉”（把黑白件、红线或模糊签字看成红章），且全页送 VLM 成本爆炸；我们设计了「**涉密零外发闸门 → 规则驱动智能选页 → 10ms 纯 Java HSV 物理初筛 → 合规红线硬融合矩阵**」的五层防幻觉流水线。

**项目真实实现细节**（[EntryPrecheckPipeline.java](../../backend/data-agent-server/src/main/java/com/llmetor/dataagent/dataagent/review/precheck/EntryPrecheckPipeline.java) + `common/docinspect/*`）：
1. **前置代码硬闸门（0 模型开销）**：
   - **涉密闸门（D3）**：`is_confidential=1` 且云端模式 → 0 下载 0 外发秒判 🟡 待授权人工查阅；
   - **空缺闸门**：`not_applicable≠0` 不拉主件，无佐证按 `ALLOW/CONDITIONAL/FORBID` 确定性秒判。
2. **V1 确定性解析与预算裁剪（0 次 VLM）**：
   - PDFBox 2.0.31 逐页抽文保留 `[第X页]` 锚点；`ScanPageDetector` 判单页有效字 `<30` 且含图片对象为扫描页，整份超 50% 判 `SCAN`；超长文本用 `PageTextBudgetTrimmer`（前 3 页 + 关键词高命中页 + 末 3 页 + 水填充均摊）控 Token；单文件硬限 50MB/200 页，加密/损坏单条降级 🟡 `DEGRADED` 绝不拖垮整单。
3. **V2 智能选页 + 10ms 纯 Java HSV 物理初筛**：
   - **严控选页预算**（`KeyPageSelector`）：电子件纯验章最多选 **4 页**，扫描件二合一 OCR+验章最多 **8 页**（每批送 VLM ≤4 图），优先提取退回意见里的页码（如“第 3 页缺章”）和落款页；
   - **纯 Java 零 OpenCV 物理初筛**（`HsvSealPreFilter`，~10ms/页）：步长 2 降采样，用高饱和像素占比 `<0.08%` 物理识别黑白件；在 `16×16` 网格内统计红章色域（`H∈[0,12]∪[345,360], S>0.35, V>0.25`）的**最大局部红密度 `≥1.2%` 且全局 `≥0.015%`**，精准区分红章簇与表格红线/噪点。
4. **合规红线硬融合矩阵（`SealAndOcrEngine.fuseDecision`，代码拥有一票否决权）**：
   - 黑白/灰度扫描件 → 无论 VLM 说什么，代码强制覆写 `confidence=LOW` + 🟡；
   - 物理无红像素簇但 VLM 宣称看到红章 → **物理否决降级 🟡**（`NO_RED_PIXEL_CONFLICT`）；
   - VLM 置信度非 `HIGH` 或异常 → 一律降级 🟡（既不误放绿灯也不误杀红灯）；
   - 且下游 `PrecheckJudgeService` Prompt 明确禁止 LLM 推翻视觉硬红线结论；VLM 信号量（`vlm-max-concurrency=3`）在 429/5xx 退避 2s→5s 前主动**先释放信号量再 sleep**，防死占并发坑位。

---

## 模块八：可观测性（Trace/监控风控）与评测体系（Q28 – Q30）

### Q28. Agent 链路追踪与传统微服务 Tracing 有何不同？你们怎么实现父子 Agent 树穿透和毫秒级双 Span？

**一句话破题**：微服务 Tracing 看的是静态 RPC 拓扑，而 Agent 链路是**动态非确定性树（一问多轮 LLM × 多工具 × 子 Agent 嵌套 × HITL 挂起恢复 × 工具内 HTTP 重试）**；我们通过 `TraceCollector` SPI 双轨写 + 父子外键穿透 + 线程栈双 Span 模型实现全链路还原。

**项目真实实现细节**（[MonitorTraceCollector.java](../../backend/data-agent-server/src/main/java/com/llmetor/dataagent/dataagent/monitor/MonitorTraceCollector.java) + [V12__agent_trace_spans.sql](../../sql/trace-monitor/V12__agent_trace_spans.sql)）：
1. **SPI 解耦与监控三表大字段分离**：
   - `TraceCollector` 定义 `openSession / trace / closeSession / recordToolSpan` 四挂点，全部使用 `REQUIRES_NEW` 独立小事务 + 自吞异常（写失败反而自埋 `agentx_monitor_metric(metric='trace_write_failures', dim_user='collector')` 实现可观测自监控）；
   - 列表主表 `agentx_monitor_conversation` 终态通过 `refreshConversation` 全量重算自愈不漂移；轮次表 `agentx_monitor_trace` 保持瘦行，大报文（入参/出参/思考）外置 `agentx_trace_payload`；
   - **真实教训**：早期 `V01` 用 `(conversation_id, round)` 作唯一键，导致多轮对话第 2 问以及多 Agent 子会话同处 `round=1` 撞键静默丢 trace；`V08` 彻底修正为 `(session_id, round)`。
2. **多 Agent 父子穿透与口径不虚增**：
   - `agentx_monitor_session` 增加 `agent_code`、`parent_session_id`、`parent_tool_call_id`，读侧按 `parent_tool_call_id` 把子会话时间线精准嵌套挂到父委派工具节点下（未匹配异常子会话兜底放 `orphanSubSessions`）；
   - 提问计数 KPI 与主列表强制 `parent_session_id IS NULL`，确保子 Agent 不会虚增提问数，但轮次和 Token 全部向上汇总进窗口总账。
3. **毫秒级双 Span（Tool + HTTP）自动关联**：
   - `ToolCallExecutor` 在工具线程压入栈式 ThreadLocal `TraceSpanContext.open(...)` 落 `agentx_trace_tool_span`（区分 `tool`/`hitl`/`subagent`）；
   - `RestActionClient` 每次发外部业务 HTTP（含自动重试 `attempt_no`）自动读取当前线程 `TraceSpanContext` 写 `agentx_trace_http_span` 归属到精确 `tool_call_id`，自动截断 >64KB 报文并脱敏 `Authorization`/`Cookie` 请求头；查询侧自动合并 HITL 挂起+恢复的同 `tool_call_id` Span，并对非管理员强制 SQL 注入 `user_id` 隔离。

---

### Q29. 面对海量线上 Agent 对话，如何做自动化异常风控检测与 AI 根因诊断？

**一句话破题**：人工肉眼翻 Trace 不可扩展——我们建了「**15 条确定性风控规则实时扫雷 + 5 分钟聚合指标大盘 + 专职诊断 ReAct Agent 溯源首错轮**」的三层可观测治理闭环。

**项目真实实现细节**（[AnomalyDetectService.java](../../backend/data-agent-server/src/main/java/com/llmetor/dataagent/dataagent/monitor/detect/AnomalyDetectService.java) + `MonitorDiagnoseService`）：
1. **15 条确定性规则引擎（v2，覆盖四维异常）**：
   - **REACT 5 条**：循环过多（>10 轮）、**恢复感知连续失败**（`REACT-002`：连续失败且直到结束未恢复才报 `high`，避免误报模型自愈成功案例）、同参同结果重复（≥3 次）、终答缺失、滑动 3 轮无有效进展空转；
   - **TOOL 7 条**：工具失败（结构化状态优先 + 剥成功标记后 8000 字兜底）、按工具差异化超时（`executeSql` 5s / `Skill` 3s / 默认 30s）、堆栈/畸形 JSON、**词法剥注释校验 SQL 非法写操作**（`TOOL-004`）、空结果下确定结论、残缺入参、API 业务码失败；
   - **SKILL 1 条**：技能加载失败；
   - **ANSWER 2 条**：工具失败无恢复却编数字结论（`ANSWER-001`）、单一统计返回值与最终回答真数值不一致（`ANSWER-002`）。
   - **工程化执行**：`closeSession` 后 `DetectDispatcher` 单线程有界队列异步秒级检测 + `DetectSweepJob` 每 5 分钟兜底补漏 + `DetectRerunService` 支持改规则后批量回放重算；规则开关与阈值存库支持 Web 弹层热改免重启。
2. **专职诊断 Agent 与 4 个排障工具（`MonitorDiagnoseService` + `TraceQueryTools`）**：
   - 独立 `ReactAgent`（`enableTrace=false` 防污染监控表、`temperature=0`），挂载 `searchQuestions`（忘 ID 按原话模糊查入口）、`traceOverview`（一接口看全提问 + 失败轮 + `input_chars` 骤降压缩点）、`traceRound`（按需拉大字段，默认省 `tools` Schema 省 Token）、`traceFirstAppear`（扫四类消息段定位错误值**首次出现轮次**及 ±120 字上下文）；
   - 既支持管理台按窗口/提问/规则发起 SSE 流式定向诊断，也通过 `ReportScheduleService` 每日 09:00 自动巡检生成七段式运维日报。

---

### Q30. 你们怎么构建 Agent 离线评测与回归保障体系？为什么 LLM-as-a-Judge 裁判不用 Agent 而用裸模型？

**一句话破题**：Agent 改一行 Prompt 极易按倒葫芦浮起瓢，必须有自动化防回归基线——我们沉淀了「**数据集交错与 `gold_sql` 自检 + 裸模型 4 维程序算分裁判 + 错题首错归因 Agent + BIRD 外部基准 + 前端 TestHub 11 里程碑流式回归**」五件套。

**项目真实实现细节**（[AgentEvalJudgeService.java](../../backend/data-agent-server/src/main/java/com/llmetor/dataagent/dataagent/eval/AgentEvalJudgeService.java) + `EvalDatasetCheckService` + `frontend/src/testhub/`）：
1. **数据集质量校验（`EvalDatasetCheckService`）**：
   - 自动校验题量、难度配比（70 简 / 20 中 / 10 难）及**每 10 题严格 `7:2:1` 交错**（保证抽样跑前 N 题时难度分布不漂移）、多账号权限角色与时间锚点（要求用 `SELECT MAX(...)` 替代 `NOW()` 防时间推移导致金标失效），并只读复跑全量 `gold_sql` 确保 100% 可执行。
2. **为什么 LLM-as-a-Judge 用裸模型不用 Agent（核心面试考点）**：
   - `AgentEvalJudgeService` 刻意不用 Agent、**无工具、`temperature=0`、单次 `ChatModel.call`**，仅比对「问题 / 预执行固化标准答案 / Agent 报告（超 8000 字截断）」。
   - **三大原因**：① **确定性与低方差**：工具调用会引入随机探索路径，裸模型 `temperature=0` 才能保证同卷重判一致；② **隔离误差源**：不让裁判自己去写 SQL 查库，防止裁判写错 SQL 冤枉被测 Agent；③ **算分逻辑全收归程序**：模型只给 4 个离散档位分（正确性/完整性/相关性/逻辑性，0~5 分，编造直接正确性记 0），加权总分（`0.4/0.2/0.2/0.2`）与通过门槛（`correctness >= 3`）完全由 Java 计算，杜绝 LLM 算数幻觉；配合 `JsonRepairUtil` + 维度缺失自动重试 1 次保解析率。
3. **错题诊断与流式工程回归**：
   - 失败题交给 `AgentDiagnoseService`（独立诊断 Agent + `TraceQueryTools`）定位首错轮，输出「模型能力 / 提示词 / 工具 / 框架」四类归因；
   - 另建隔离的 SQLite **BIRD 基准评测**（对比 ReactAgent 与裸模型基线）；
   - 前端 **TestHub** 覆盖 M0–M8 与多 Agent `m-sa` 全里程碑，用原生 `fetch` 对 SSE 流做细粒度断言（`subToolCalled`/`idsIncreasing`/`terminalCountEq`/运行中途自动发 `sseStop` 校验断点快照），把“刷新不丢、父停子必停、防诈尸恢复”等核心工程特性纳入一键自动化回归。

---

## 面试前 5 分钟一页速记（核心数字与高频金句）

| 维度 | 核心记忆锚点 / 真实数字 | 面试高亮金句 |
|---|---|---|
| **内核与多 Agent** | `mini-agentx-core` 42 类；`internalToolExecutionEnabled(false)`；主路由 + 4 有状态子 Agent（`rootConvId::agentCode`）；主 50 / 子 35 轮；`LoopGuard` 3/5/7 熔断（豁免 `executeSql`） | “自研内核是为了把压缩、安全覆参、串并行切换、HITL 挂起和 Trace 埋点白盒化掌控。” |
| **并发与流控** | `ConnectableFlux.replay()` 序号续传 + 25s 心跳；`takeOver` 30×100ms 轮询兜底 409；Spring AI 1.1.4 修 `extraBody` 丢弃 | “刷新不丢的本质是把 Agent 执行生命周期与 HTTP SSE 连接生命周期彻底解耦。” |
| **HITL 交互** | 8 类卡片 / 5 层边界 / 3 条轨道（快路径 30min + 2s DB 轮询 / 慢路径 `PauseState` 重放 / 快轨 0-LLM 终签）；504 弹 `VERIFY_OUTCOME` 禁重试 | “正文看全景，卡片只做选；高危写操作代码硬拦截，绝不靠 Prompt 让用户手打确认。” |
| **上下文与记忆** | 对话内：100 条/90K 触发，尾 50 禁区，L1→L2→L4 + `context_reload`；跨对话：L0-L3、`pgvector+pg_trgm` RRF(K=60)、L2 上限 15、Redis 双版本号 O(1) 失效 | “压缩遵循协议配对高于压缩收益；长期记忆靠切除 `ToolResponseMessage` 守住权限红线。” |
| **Ask-Data 与安全** | 68 表 M-Schema 白名单（7 天 Redis）+ 43 条精准术语表；六步安全编排（安全 Fail-Closed / EXPLAIN Fail-Open）；yudao 六档并集 AST 改写 | “先改用户子查询、后注本层权限；括号强包原 WHERE 防 OR 绕过，LEFT JOIN 进 ON 防退化。” |
| **异步预审引擎** | PG `SKIP LOCKED` + 300s/120s 租约 + 6 档优先级；四元组缓存 `(entry_id, md5, rule_ver, last_reject_hash)`；10ms 纯 Java HSV × VLM 硬融合（4/8 页上限） | “HSV 物理初筛拥有一票否决权，从物理层面掐断 VLM 对黑白件/红线的红章幻觉。” |
| **可观测与评测** | `TraceCollector` SPI 双轨写 + `(session_id, round)` 唯一键 + Tool/HTTP 双 Span；15 条风控规则；`temperature=0` 裸模型 4 维裁判 + Java 算分 | “协议占位文案本身就是 Prompt；排障先看主路由 `task` 原文与思维链定位首错轮。” |
