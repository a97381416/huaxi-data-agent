# huaxi-data-agent 可插拔长期记忆接入实践方案

> **目标**：把 `TencentDB-Agent-Memory` 经过实战验证的 **L0–L3 分层长期记忆思想**，以**完全可插拔、零侵入 ReAct 主循环、1 秒可回滚、严格守住华西数据权限红线**的方式，引入到 `huaxi-data-agent`（Java 21 + Spring Boot 3.5 + Spring AI 1.1 + PostgreSQL/pgvector + 主路由/四垂类子 Agent 架构）中。
>
> **风格约定**：全程用 **大白话 + 华西真实业务场景 + ASCII 图** 讲透落地实践，同时给齐精确的 SPI 接口、表结构、配置项与分期实施清单。

---

## 一、先盘盘 `huaxi-data-agent` 的家底：缺啥？有哪些现成好地基？

### 1.1 现状痛点（大白话版）

现在的 `huaxi-data-agent` 已经非常强了：主路由（`RouterAgent`）带着 4 个有状态垂类专员（问数、首次填报、审核审批、驳回重提），会话内有双视图落库（`original_messages` / `working_messages`）、有长对话压缩卸载（`ContextCompactor` + `offload_context`）、有 HITL 卡片、有监控链路追踪。

但它目前**只有“短期记忆”，没有“长期记忆”**：

```text
当前状态（只有会话内短期记忆）：
┌──────────────────────────────┐        ┌──────────────────────────────┐
│ 周一的对话窗口 conv_001       │   X    │ 周二新开的对话窗口 conv_002   │
│ 李总："看备案率都按万元口径，  │ ──X──► │ 李总："查一下这季度备案情况"  │
│        优先看建安二公司"      │ 失忆！ │ 多多："请问您想看哪个公司？   │
│ 多多："好的，已按万元展示"    │        │        单位用元还是万元？"    │
└──────────────────────────────┘        └──────────────────────────────┘
```

而且你在 `UserContextBuilder.java` 里也留了注释：“上游版的个人档案段 `user_profile` 华西无此表，已移除”。用户每次点“新建会话”，AI 对他的习惯、常用项目简称、审核口径全清零。

### 1.2 好消息：华西项目天生自带 5 块“神仙地基”！

仔细翻完 `huaxi-data-agent` 源码后发现，根本不需要伤筋动骨，项目里已经铺好了 5 块极佳的现成底座：

| 现成资产 | 所在源码 | 引入长期记忆时怎么直接复用？ |
|---|---|---|
| **1. PG + `pgvector` + `EmbeddingService`** | `PgVectorConfig.java`<br>`EmbeddingService.java` | 已经接通 `text-embedding-v3`（1024 维）和 `PgVectorStore`（HNSW 余弦索引），连 **PG 挂掉静默降级（E01）** 都写好了！ |
| **2. `AgentxSessionStore` 双视图** | `AgentxSessionStore.java` | `agentx_session` 的 `original_messages` 本身就是**只追加不污染的 L0 原话录音笔**，根本不用另造一张 L0 冗余表！ |
| **3. `TraceCollector` + `DetectDispatcher`** | `TraceCollector.java`<br>`MonitorTraceCollector.java`<br>`DetectDispatcher.java` | 现成的“终态异步投递 + 有界队列 + 定时 SweepJob 兜底”范式！记忆沉淀完全照抄这套姿势，**0ms 不阻塞主对话**！ |
| **4. `ChatModelManager` 多模型管理** | `ChatModelManager.java` | 可在 DB 里单独配一个便宜快模型（如 Flash/Mini）专门跑后台 L1/L2/L3 蒸馏，主对话继续用好模型，**双模型分级控成本**！ |
| **5. `HuaxiAuthContext` + `toolParams` 强注入** | `DodoAgent.java#buildToolParams`<br>`DataScopeResolver.java` | 工具只要声明 `userId` / `tenantId`，内核执行前**强制覆写为当前登录人真实值**——天然防 LLM 伪造身份越权查别人记忆！ |

> 同时，这也完美契合你规划的 [todo-99-最后-harness进阶-执行内核拦截器化与插件注册化改造方案.md](../todo-99-最后-harness进阶-执行内核拦截器化与插件注册化改造方案.md)：今天零改动 `AgentLoopExecutor` 主循环即可上线，明天 `RoundInterceptor` 和 `ToolProvider` 落地时，记忆插件只需 10 行胶水代码平滑迁移。

---

## 二、核心架构决策：为什么不要硬塞 `MemoryProxy`？应该怎么插拔？

### 2.1 先避一个坑：不要在 `huaxi-data-agent` 前面套 `MemoryProxy`

`TencentDB-Agent-Memory` 的 `MemoryProxy (:8096)` 是给 **Claude Code / Codex 这种改不了源码的闭源 CLI** 用的“外挂代理”。

而 `huaxi-data-agent` 是你自己 100% 掌控源码的 Spring Boot 平台：
- 你自己管登录态（yudao OAuth2 token + `HuaxiAuthContext`）；
- 你自己管多模型切换（`ChatModelManager`）；
- 你自己管主路由 + 4 个垂类子 Agent 的路由与 `SubAgentTool` 串行锁；
- 你自己管 SSE 流式协议与 HITL 交互卡片。

如果硬在 Spring AI 和大模型之间插一层 Node.js `MemoryProxy`，不仅白白多一跳网络延迟，还会把你精心做的 `extraBody`（关思考参数）、多模型动态路由、子 Agent 归属透传全搅乱。

### 2.2 最佳实践：六边形 SPI 端口 + 三适配器热插拔！

用大白话讲：**在 `huaxi-data-agent` 里焊死一个标准“记忆插座”（SPI 接口），至于插座底下接“空插头”、“腾讯云原版 8420 服务”还是“纯 Java 复用华西 PG 库”，全靠 `application.yml` 一行配置切换，上层业务代码一行不用改！**

```text
                 ┌────────────────────────────────────────────────────┐
                 │           huaxi-data-agent 主业务与内核             │
                 │   DodoAgent / SubAgentRegistry / CompositeTrace    │
                 │        (完全不知道底层记忆是谁实现的！)             │
                 └─────────────────────────┬──────────────────────────┘
                                           │ 只依赖一个标准插座（SPI）
                                           ▼
  ═══════════════════  LongTermMemoryPort (统一记忆插座)  ═══════════════════
            │                              │                              │
   provider: none                 provider: tencent              provider: pg-native
   (一键熔断安全岛)                (外挂原版引擎模式)              (★推荐：纯Java原生模式)
            │                              │                              │
            ▼                              ▼                              ▼
  ┌───────────────────┐        ┌───────────────────────┐      ┌────────────────────────┐
  │ NoopMemoryAdapter │        │ TencentHttpAdapter    │      │ PgNativeMemoryAdapter  │
  │ * 读全返回空       │        │ * HTTP 直连 MemoryCore │      │ * L0 复用 agentx_session│
  │ * 写直接静默跳过   │        │   (:8420 /v3/*)       │      │ * L1 存 PG + pgvector  │
  │ * 0 依赖 0 延迟    │        │ * 直接复用原版蒸馏管线  │      │ * L2/L3 存 PG 表       │
  │ * 出故障 1 秒回滚  │        │ * 直接用 MemoryPanel  │      │ * 复用 EmbeddingService│
  └───────────────────┘        │   可视化后台审记忆     │      │ * 复用 ChatModelManager│
                               └───────────────────────┘      │ * 零 Node.js 运维负担！ │
                                                              └────────────────────────┘
```

#### 两种实战后端怎么选？（大白话建议）

| 维度 | 适配器 B：`tencent`（外挂 MemoryCore :8420） | 适配器 C：`pg-native`（纯 Java 复用华西 PG） |
|---|---|---|
| **一句话定位** | **“先拿来主义，最快跑通看效果 + 自带后台面板”** | **“长期生产主力，纯 Java 单技术栈，零额外运维”** |
| **部署成本** | 需额外起一套 Node.js 22 服务（Docker） | **零新增中间件**（直接复用华西现有 PG + pgvector + Redis） |
| **功能完整度** | 开箱自带全套 L0–L3 蒸馏、RRF、Panel 可视化管理 | 按 Phase 1→3 渐进落地，可深度定制华西业务规则与权限 |
| **华西内网交付** | 跨语言服务维护、数据落两套库，客户运维可能嫌重 | 所有表在同一个 PG 库（`agentx_mem_*`），交付验收最顺滑 |
| **推荐策略** | **PoC 验证阶段**可先插它快速体验效果 & 做评测对照 | **生产落地阶段**切到 `pg-native`，接口不变、无缝切换！ |

---

## 三、大白话 + 华西真实场景走查：到底记什么？绝对不能记什么？

在华西项管平台里，长期记忆**不是拿来记闲聊的**，而是专门帮 4 个垂类专员“越用越懂人”。看 4 个高频真实场景 + 1 条生死红线：

### 场景 1：领导问数习惯（L3 画像 + L1 偏好 → 问数专员秒懂）
```text
[周一 · 会话 1]
李总（公司领导）："以后查产值和合同额都用万元、保留两位小数；表格放最前面，
                  结论控制在 3 条以内，我主要盯建安二公司的项目。"
  └── 后台异步沉淀：
      * L1 [persona]     "李总习惯金额用万元且保留2位小数"
      * L1 [instruction] "回答统计类问题时表格前置、结论精炼在3条内"
      * L1 [persona]     "李总重点关注建安二公司"
      * L3 画像更新       浓缩进李总的 persona 卡片

[周四 · 新会话 2]
李总："看下今年备案率垫底的项目。"
  └── 开机自动带入李总 L3 画像（≤2000字，整会话缓存）
  └── Router 委派 call_data_analysis（带入精简偏好）
  └── 问数专员直接：优先突出建安二公司情况 + 金额自动换算万元 + 表格置顶 + 3条核心结论！
      （李总一句话不用重复交代！）
```

### 场景 2：项目简称别名与常用工作上下文（L1 事实 + L2 场景 → 填报专员少弹窗）
```text
[上周 · 会话 1]
张工（申报员）："帮我给成都天府国际生物城三期房建总包项目（后面简称生物城三期）
                填一下主体施工阶段的隐蔽工程验收资料。"
  └── 后台异步沉淀：
      * L1 [episodic] "张工口中的'生物城三期'指'成都天府国际生物城三期房建总包项目'(project_id=1082)"
      * L2 [scene: 资料填报_生物城三期] 记录常用阶段=主体施工、常用审核人=王科

[今天 · 新会话 2]
张工："把生物城三期上周漏传的验收表补交一下。"
  └── call_declarant_fill 推理时自主调用 memory_search("生物城三期 项目")
  └── 秒查到准确项目全称与常填阶段，直接精准定位，免去翻 20 个项目列表反复选！
```

### 场景 3：审核要求变了怎么办？（L1 冲突检测 `update/supersede` → 绝不拿旧规矩办新事）
```text
[上月] 陈科（审核员）："以后帮我初审安全交底附件时，必须确认监理和施工方双签才放行。"
       ──► L1: atc_101 (v1, active) "初审安全交底附件要求监理与施工方双签"

[本月] 陈科："新制度下来了，安全交底只要有电子签章单签就行，不用非得双签了。"
       ──► 后台 L1 冲突检测捞出 atc_101，判定为冲突 (supersede/update)：
           * atc_101 标记 status='superseded', superseded_by='atc_208'（软删可追溯）
           * 新增 atc_208 (v2, active) "初审安全交底附件支持电子签章单签（替代旧双签要求）"
       ──► 下次陈科审材料时，检索只命中 active 的 v2，绝不会新旧两条打架！
```

### 场景 4：多 Agent 怎么分记忆？主路由与 4 个垂类专员的共享/隔离矩阵

这是 `huaxi-data-agent` 演进到 `multi` 模式后最关键的设计问题：**主路由（`router`）和 4 个垂类专员（`data-analysis` / `declarant-fill` / `reviewer-workflow` / `declarant-workflow`）的记忆是全混在一起，还是完全隔离？**

答案：**“画像全局共享，经验分域隔离，跨域按需只读借用”**！

```text
                    +---------------------------------------------------+
                    |      用户级全局 L3 画像 (scope = user:{userId})     |
                    |  表达习惯、单位偏好、项目简称、通用指令（所有人共享）  |
                    +-------------------------+-------------------------+
                                              | 开机自动共享注入（极轻量）
       +------------------+-------------------+-------------------+------------------+
       v                  v                   v                   v                  v
 [Router 主路由]   [data-analysis]    [declarant-fill]   [reviewer-workflow] [declarant-workflow]
  * 读: L3画像      * 读: L3 +         * 读: L3 +          * 读: L3 +          * 读: L3 +
        + L2总目录        问数域 L1/L2        填报域 L1/L2         审核域 L1/L2        重提域 L1/L2
  * 写: 只抽通用    * 写: 问数口径偏好  * 写: 常用项目/阶段  * 写: 审核关注点/    * 写: 高频驳回原因/
        偏好/简称         常用分析维度        填报习惯             批注润色风格        整改偏好
  * 不重复抽子业务  * 借: 可只读查      * 借: 可只读查      * 借: 可只读查      * 借: 可只读查
    细节(防双写!)         用户全局别名        重提域教训           填报域别名          填报域别名
```

### 场景 5（★华西绝对安全红线）：绝不允许长期记忆绕过 `DataScope` 行级数据权限！

> **为什么华西项目必须格外小心？**
> 华西项管平台有极严的 yudao 行级权限（本人/本部门/指定部门/兼职部门/全部）+ 敏感字段脱敏（`********`）。
> 如果用户今天是“建安二公司”经理，查出了一堆敏感金额明细并沉淀进记忆；下个月调岗降权为“仅本人”，如果记忆里存着具体的明细数据，AI 就会从记忆里直接把旧部门的机密数据吐出来——**直接绕过了 `DataScopeRewriter` 的 SQL 权限墙！**

**必须写进代码与提示词的四条铁律**：
1. **只记“元信息”，严禁记“业务数据行”**：L1 提取提示词强约束——只提炼**用户偏好、口径习惯、项目简称映射、个人工作约束**；**严禁**提取具体金额数值、他人个人信息、合同明细列表、带 `********` 脱敏标记的字段。
2. **默认严格 `private`（`(tenant_id, user_id)` 强隔离）**：一期全部记忆强制私有，**绝不做跨用户共享**；任何查询都由内核 `toolParams` 强覆写 `userId` + `tenantId`，LLM 传参无效。
3. **动态业务数据必须走实时 SQL/REST 核验**：系统提示词写死——“记忆里的项目名/ID 只是线索，查数量、查状态、办审批必须实时调 `executeSql` 或业务工具（自动过 `DataScopeRewriter` 与功能权限校验），严禁凭记忆直接报数！”
4. **权限变更/离职联动清场**：保留 `clearUserMemory(tenantId, userId)` 接口，角色/部门权限降级或账号停用时可一键清空该用户记忆缓存与长期记忆。

---

## 四、可插拔解耦架构设计（零修改 `AgentLoopExecutor` 主循环！）

### 4.1 总体插件架构与 3 个无侵入挂点

新建独立包（或独立 Maven 子模块 `mini-agentx-memory`，最推荐先在 `data-agent-server` 下建独立包 `com.llmetor.dataagent.memory` 零依赖业务域，稳定后随时抽成独立 jar）：

```text
backend/data-agent-server/src/main/java/com/llmetor/dataagent/memory/
├── config/
│   ├── MemoryProperties.java          # 绑定 data-agent.memory.*（总开关/provider/模型/预算/超时）
│   └── MemoryAutoConfiguration.java   # 按 @ConditionalOnProperty 装配唯一生效的适配器
├── spi/                               # ★ 核心插件边界（上层只认这 4 个接口）
│   ├── LongTermMemoryPort.java        # 底层读写端口（none / tencent / pg-native 实现它）
│   ├── MemoryPromptContributor.java   # 挂点1：开机预热注入（L3 + L2 目录 + 静态指引）
│   ├── MemoryToolProvider.java        # 挂点2：按需检索工具包（按 agentCode 装配）
│   └── MemoryCaptureCollector.java    # 挂点3：实现 TraceCollector，终态异步投递沉淀
├── adapter/
│   ├── noop/NoopLongTermMemory.java         # provider=none（1秒安全回滚）
│   ├── tencent/TencentMemoryHttpAdapter.java# provider=tencent（直连 8420 /v3/*）
│   └── pgnative/                            # provider=pg-native（纯 Java 复用华西 PG）
│       ├── PgNativeLongTermMemory.java      # RRF 混合检索 + L2/L3 读写
│       ├── MemoryCaptureDispatcher.java     # 有界线程池（复刻 DetectDispatcher）
│       ├── MemoryDistillPipeline.java       # L1 两阶段蒸馏 → L2 三级预警 → L3 画像
│       ├── MemorySweepJob.java              # 定时兜底补漏（复刻 DetectSweepJob）
│       └── MemoryPromptTemplates.java       # L1/冲突/L2/L3 提示词（含华西权限红线约束）
├── tools/
│   ├── MemorySearchTool.java          # memory_search(query, scope?) — 查 L1 便签
│   ├── MemoryReadSceneTool.java       # memory_read_scene(sceneName) — 读 L2 档案全文
│   └── MemorySearchHistoryTool.java   # memory_search_history(query) — 查 L0 历史原话
└── controller/
    └── MemoryAdminController.java     # 查看我的画像/便签 + 纠错 + 一键遗忘(GDPR/降权)
```

#### 对现有代码的改动小到什么程度？（只有 3 处“插座接线”，内核 0 行改动！）

```text
+---------------------------------------------------------------------------------+
|                   现有代码仅需 3 处可选注入（Optional / @Autowired(required=false)）|
+---------------------------------------------------------------------------------+
| 挂点 1（开机注入）                                                               |
|   DodoAgent.buildRouterAgent() / buildAgent() & SubAgentRegistry.buildSubPrompt |
|   ──► 像拼 userCtx / filesCtx 一样，多拼一段：                                   |
|       String memCtx = memoryPromptContributor.build(tenantId, userId,           |
|                                                     rootConvId, agentCode);     |
|                                                                                 |
| 挂点 2（按需工具）                                                               |
|   DodoAgent / SubAgentRegistry 装配工具清单时：                                  |
|   ──► tools.addAll(memoryToolProvider.toolsFor(agentCode));                     |
|       (记忆关闭时返回 List.of()，不占任何 Tool Schema Token！)                   |
|                                                                                 |
| 挂点 3（终态沉淀）                                                               |
|   DodoAgent 构造 CompositeTraceCollector 时：                                   |
|   ──► 原来：new CompositeTraceCollector(List.of(traceManager, monitorCollector)) |
|       现在：如果 memoryCaptureCollector 存在，顺手塞进 List 即可！               |
|       (AgentLoopExecutor.java 一行代码都不用改！)                                |
+---------------------------------------------------------------------------------+
```

> **向前兼容 `todo-99`**：等你后续落地 `RoundInterceptor` 和 `ToolProvider` 时：
> - 挂点 1 + 挂点 3 合并包装成一个 `LongTermMemoryInterceptor implements RoundInterceptor`；
> - 挂点 2 直接实现 `ToolProvider` 接口自动被扫描发现。**核心逻辑一行不用重写！**

---

### 4.2 读/写双链路完整 ASCII 时序图

#### 链路 A：读取侧（新会话开机预热 + ReAct 按需查记忆，Prompt Cache 零击穿）

```text
用户发消息(conv_002)      DodoAgent/SubAgent        Redis会话缓存        LongTermMemoryPort
     │                           │                        │                      │
     ├── "查下生物城三期备案" ───►│                        │                      │
     │                           ├─1.查本会话预热快照─────►│                      │
     │                           │  key: huaxi-data-agent:│                      │
     │                           │       mem:init:{conv}  │                      │
     │                           │◄─(若未命中: 首轮预热)──┤                      │
     │                           ├────────────────────────┼─2.读 L3 + L2目录────►│
     │                           │  (限时 1500ms 超时弃权!)│                      │
     │                           │◄───────────────────────┼─3.返回(截断≤2KB)─────┤
     │                           ├─4.写入Redis(TTL 30m)──►│                      │
     │                           │  【关键:整会话后续轮次  │                      │
     │                           │   直接复用同一份快照，  │                      │
     │                           │   100%保住Prompt Cache!】│                     │
     │                           │                        │                      │
     │  [进入 ReAct 循环]         │                        │                      │
     │  LLM 看到 L2 目录有        │                        │                      │
     │  "生物城三期"，不确定详情   │                        │                      │
     │                           ├──5.调 memory_search ───┼─────────────────────►│
     │                           │  (内核toolParams强制   │  双路并发(限时3000ms):│
     │                           │   覆写userId/tenantId, │  * pgvector 余弦Top15│
     │                           │   且每轮硬限最多 3 次)  │  * PG全文/trgm Top15 │
     │                           │                        │  ─► RRF融合 ─► Top5 │
     │                           │◄─6.返回便签Observation─┼─────────────────────┤
     │                           │  (超时/故障静默返回空, │                      │
     │                           │   绝不阻断主对话!)      │                      │
     │◄── 结合记忆+实时SQL答复 ───┤                        │                      │
```

#### 链路 B：写入侧（回答结束 → 0ms 零阻塞异步蒸馏，复刻 `DetectDispatcher` 范式）

```text
AgentLoopExecutor      CompositeTrace      MemoryCaptureDispatcher     MemoryDistillPipeline
       │                     │                       │                          │
  [回答完成]                  │                       │                          │
  persistTerminal()          │                       │                          │
  1.落 agentx_session        │                       │                          │
    (original_messages       │                       │                          │
     = 天然的 L0 录音笔!)     │                       │                          │
       │                     │                       │                          │
       ├─2.closeSession()───►│                       │                          │
       │   (completed)       ├─3.submitAsync()──────►│ (有界队列200+单/双线程)   │
       │◄─── 立即返回 0ms! ──┴─ (队列满丢弃,Sweep兜底) │                          │
                                                     │                          │
  ================ 以下全在后台异步线程跑，用便宜小模型（ChatModelManager）================
                                                     │                          │
                                                     ├─4.判断防重与触发门槛────►│
                                                     │  * 仅 status=completed   │
                                                     │  * 过滤子Agent防双抽     │
                                                     │  * 暖启动1→2→4→5轮或     │
                                                     │    空闲10分钟触发        │
                                                     │                          ├─5.按游标读 agentx_session
                                                     │                          │  最新10条原话 + 5条背景
                                                     │                          ├─6.质量门过滤水词/注入/脱敏串
                                                     │                          ├─7.[LLM#1 盲提取] ≤20条便签
                                                     │                          │  (严格禁止提取业务明细数据!)
                                                     │                          ├─8.每条新便签混合召回Top5旧便签
                                                     │                          ├─9.[LLM#2 冲突四决策]
                                                     │                          │  store / update / merge / skip
                                                     │                          ├─10.落 agentx_mem_atom + 写op_log
                                                     │                          ├─11.防抖10s触发 L2 场景聚合
                                                     │                          │   (红橙黄预警: 硬上限15个/1500字)
                                                     │                          └─12.满足条件触发 L3 画像重写
                                                     │                              (≤2000字 + escapeXml转义)
```

---

### 4.3 核心 SPI 接口草图（极简、干净、Java 21）

```java
// 1. 统一底层记忆端口（三套实现：none / tencent / pg-native）
public interface LongTermMemoryPort {

    /** 开机预热：读取用户 L3 画像 + L2 场景目录（只给摘要不给正文），必须内建超时降级 */
    BootstrapContext loadBootstrap(MemoryScope scope, int maxScenes, int maxPersonaChars);

    /** 按需检索 L1 原子便签（混合检索 + RRF，仅返回 status=active，严格按 scope 隔离） */
    List<MemoryAtomHit> searchAtoms(MemoryScope scope, String query, int topK);

    /** 按需读取单个 L2 场景档案全文（不存在返回 Optional.empty()，不抛 404） */
    Optional<String> readScene(MemoryScope scope, String sceneName);

    /** 按需回溯 L0 历史原话（核对用户原话兜底用） */
    List<ConversationSnippet> searchHistory(MemoryScope scope, String query, int topK);

    /** 终态异步投递：通知记忆引擎有一轮新对话已落库（内部必须异步+自吞异常） */
    void onTurnCompleted(TurnRecord turn);

    /** 遗忘/降权清场：三层联动清空指定用户的长期记忆 */
    ClearReport clearUserMemory(String tenantId, String userId);
}

// 2. 强制隔离作用域（绝不由 LLM 传参构造，全部来自 HuaxiAuthContext / RunnableParams）
public record MemoryScope(
        String tenantId,        // 华西租户 ID（不可空）
        String userId,          // 当前登录用户 ID（不可空，强制私有隔离）
        String agentCode,       // router / data-analysis / declarant-fill / reviewer-workflow / declarant-workflow
        String conversationId,  // 外层 rootConvId
        boolean includeGlobal   // 子 Agent 查时是否同时包含全局偏好/项目别名
) {}
```

---

### 4.4 `pg-native` 适配器：PG 表设计与 RRF 混合检索方案

> **表命名铁律**：所有表统一用 `agentx_mem_*` 前缀——既符合现有平台表规范，又天然被 `application.yml` 的 `mschema.exclude-tables: agentx_*` 拦截，**绝不会被问数 Agent 的 SQL 工具意外扫描到！**

#### 1) 巧妙复用 + 仅新增 4 张轻量表

- **L0 原话录音笔**：**0 新增表！** 直接复用 `agentx_conversation` + `agentx_session`（`state_key='original_messages'`）。
- **新增 4 张表**（放进 `sql/memory/V09__long_term_memory.sql` 统一脚本管理）：

```sql
-- ① L1 原子事实便签（带 pgvector 1024 维向量 + 软删版本链）
CREATE TABLE IF NOT EXISTS agentx_mem_atom (
    id                varchar(64) PRIMARY KEY,
    tenant_id         varchar(64) NOT NULL,
    user_id           varchar(64) NOT NULL,
    agent_scope       varchar(50) NOT NULL DEFAULT 'global', -- global / data-analysis / declarant-fill / ...
    atom_type         varchar(32) NOT NULL,                  -- persona / episodic / instruction
    scene_name        varchar(100),                          -- 归属场景名
    content           text NOT NULL,                         -- 一句话独立事实（≤2000字）
    background        text,                                  -- 脱离原对话也能看懂的背景说明
    priority          int NOT NULL DEFAULT 50,               -- 1~100
    embedding         vector(1024),                          -- 复用现有 text-embedding-v3（可空，降级退关键词）
    content_tokens    text,                                  -- 分词文本（配合 pg_trgm / tsvector 解决中文检索）
    source_conv_id    varchar(100),
    source_session_id varchar(100),                          -- 溯源到具体哪次提问！
    status            varchar(20) NOT NULL DEFAULT 'active', -- active / superseded / deleted
    superseded_by     varchar(64),                           -- 指向替代它的新便签 ID
    version           int NOT NULL DEFAULT 1,
    created_at        timestamp NOT NULL DEFAULT CURRENT_TIMESTAMP,
    updated_at        timestamp NOT NULL DEFAULT CURRENT_TIMESTAMP
);
CREATE INDEX IF NOT EXISTS idx_mem_atom_scope ON agentx_mem_atom (tenant_id, user_id, status, agent_scope);
CREATE INDEX IF NOT EXISTS idx_mem_atom_vec   ON agentx_mem_atom USING hnsw (embedding vector_cosine_ops);
-- 中文检索加速（如 PG 已装 pg_trgm 扩展；未装可退 ILIKE + 向量路）
-- CREATE INDEX IF NOT EXISTS idx_mem_atom_trgm ON agentx_mem_atom USING gin (content_tokens gin_trgm_ops);

-- ② L2 场景档案（单用户硬上限 15 个，每份 ≤1500 字）
CREATE TABLE IF NOT EXISTS agentx_mem_scene (
    id                varchar(64) PRIMARY KEY,
    tenant_id         varchar(64) NOT NULL,
    user_id           varchar(64) NOT NULL,
    agent_scope       varchar(50) NOT NULL DEFAULT 'global',
    scene_name        varchar(100) NOT NULL,
    summary           varchar(250) NOT NULL,                 -- 开机注入只发这个（≤200字）
    content_md        text NOT NULL,                         -- 按需 read_scene 才拉取（≤1500字）
    heat              int NOT NULL DEFAULT 1,
    version           int NOT NULL DEFAULT 1,
    updated_at        timestamp NOT NULL DEFAULT CURRENT_TIMESTAMP,
    CONSTRAINT uk_mem_scene UNIQUE (tenant_id, user_id, agent_scope, scene_name)
);

-- ③ L3 用户长期画像（每用户 1 行，≤2000 字宪法）
CREATE TABLE IF NOT EXISTS agentx_mem_persona (
    id                varchar(64) PRIMARY KEY,
    tenant_id         varchar(64) NOT NULL,
    user_id           varchar(64) NOT NULL,
    content_md        text NOT NULL,
    atom_count_at_gen int NOT NULL DEFAULT 0,                -- 上次生成时的 L1 累计条数（用于 P4 触发阈值）
    version           int NOT NULL DEFAULT 1,
    updated_at        timestamp NOT NULL DEFAULT CURRENT_TIMESTAMP,
    CONSTRAINT uk_mem_persona UNIQUE (tenant_id, user_id)
);

-- ④ 游标断点 + 变更审计日志（防重防漏 + 可解释性排障生命线）
CREATE TABLE IF NOT EXISTS agentx_mem_checkpoint (
    conversation_id       varchar(100) PRIMARY KEY,
    tenant_id             varchar(64) NOT NULL,
    user_id               varchar(64) NOT NULL,
    last_extracted_seq    int NOT NULL DEFAULT 0,            -- 已蒸馏到的 agentx_session.item_index
    pending_turns         int NOT NULL DEFAULT 0,            -- 待提炼积压轮数
    extract_batches       int NOT NULL DEFAULT 0,            -- 已提炼批次数（用于 1→2→4→5 暖启动）
    last_active_at        timestamp NOT NULL DEFAULT CURRENT_TIMESTAMP,
    updated_at            timestamp NOT NULL DEFAULT CURRENT_TIMESTAMP
);

CREATE TABLE IF NOT EXISTS agentx_mem_op_log (
    id                bigint PRIMARY KEY,
    tenant_id         varchar(64) NOT NULL,
    user_id           varchar(64) NOT NULL,
    layer             varchar(16) NOT NULL,                  -- l1 / l2 / l3
    op                varchar(32) NOT NULL,                  -- store / update / merge / skip / l2_merge / l3_rewrite
    target_id         varchar(100),
    before_json       text,
    after_json        text,
    reason            text,                                  -- LLM 给出的变更理由
    created_at        timestamp NOT NULL DEFAULT CURRENT_TIMESTAMP
);
```

#### 2) PG 原生免训练 RRF 混合检索思路（单条 SQL 或 Java 双路并发合并）

完全复刻 `TencentDB-Agent-Memory` 的双路并发 + RRF（`k = 60`）+ 降级链：
- **路 A（向量语义路）**：调用现有 `EmbeddingService` 的 `EmbeddingModel` 算查询向量 → `ORDER BY embedding <=> ?::vector LIMIT 15`（`limit × 3`）。若 Embedding 服务超时/未配置，静默返回空列表，不抛异常！
- **路 B（关键词精确路）**：应用层轻分词 + PG `pg_trgm` `similarity(content_tokens, ?)`（或 `ts_rank` / 关键词匹配）取 `LIMIT 15`——专治“生物城三期”“±120秒”“V08”这类向量容易漏掉的专有名词和数字！
- **Java 侧 RRF 融合**：`score = Σ 1.0 / (60 + rank + 1)`，过滤 `status = 'active'` 且强制带 `tenant_id = ? AND user_id = ?`，取 Top-5 + Unicode 安全字符预算截断（默认总长 ≤ 2000 字）+ 全程 `CompletableFuture.orTimeout(3000, MILLISECONDS)` 超时弃权！

---

### 4.5 一键插拔配置清单（`application.yml`）

```yaml
data-agent:
  memory:
    enabled: false                   # ★ 总开关：false = 1秒零成本回滚，完全不装配任何记忆 Bean
    provider: pg-native              # 可选：none | tencent | pg-native
    distill-model-code: qwen-flash   # 后台蒸馏专用便宜模型（走现有 ChatModelManager，空则回退默认模型）

    # ── 读取侧：预算与降级闸门 ──
    recall:
      bootstrap-timeout-ms: 1500     # 开机加载 L3+L2 目录超时即放弃注入
      search-timeout-ms: 3000        # 工具检索超时即返回空，不卡主对话
      max-persona-chars: 2000        # L3 注入截断上限
      max-scene-nav-items: 3         # 开机只注入 Top-3 场景目录（不给正文）
      max-scene-summary-chars: 200   # 每条目录摘要截断上限
      atom-top-k: 5                  # 单次 memory_search 最多返回 5 条 L1
      max-total-recall-chars: 2000   # 单次检索返回总字符预算
      max-tool-calls-per-turn: 3     # 单轮记忆工具调用硬上限（防 AI 死搜）
      session-cache-ttl-minutes: 30  # 开机快照进 Redis，整会话不刷新保 Prompt Cache

    # ── 写入侧：异步蒸馏与防膨胀参数 ──
    distill:
      queue-capacity: 200            # 异步有界队列（满则丢弃，等 SweepJob 兜底）
      warmup-thresholds: [1, 2, 4]   # 新会话前几次暖启动阈值，稳态为 every-n-turns
      every-n-turns: 5               # 稳态每 5 轮提炼 1 次 L1
      idle-flush-seconds: 600        # 空闲 10 分钟兜底提炼（SweepJob 扫 checkpoint 表）
      batch-window-messages: 10      # 单批提取原话条数（+5 条背景）
      max-atoms-per-batch: 20        # 单批产出限速器
      conflict-recall-top-k: 5       # 每条新便签召回 5 条旧便签做冲突判定
      l2-max-scenes: 15              # L2 红线硬上限（15 红 / 14 橙 / 12 黄）
      l2-max-chars: 1500             # 单份 L2 场景档案字数上限
      l3-trigger-every-n-atoms: 20   # 距上次画像新增 N 条 L1 触发重写（华西初期调低到20见效更快）

    # ── 多 Agent 精细配装策略 ──
    agents:
      router:             { inject-bootstrap: true,  mount-tools: true,  capture-mode: global }
      data-analysis:      { inject-bootstrap: true,  mount-tools: true,  capture-mode: scoped }
      declarant-fill:     { inject-bootstrap: true,  mount-tools: true,  capture-mode: scoped }
      reviewer-workflow:  { inject-bootstrap: true,  mount-tools: true,  capture-mode: scoped }
      declarant-workflow: { inject-bootstrap: true,  mount-tools: true,  capture-mode: scoped }

    # ── 当 provider=tencent 时的外部服务连接 ──
    tencent:
      base-url: http://127.0.0.1:8420
      service-id: huaxi-data-agent
      auth-token: ${TDAI_KERNEL_AUTH_TOKEN:}
      connect-timeout-ms: 1000
      read-timeout-ms: 3000
```

---

## 五、分阶段渐进式落地路线（每期独立可测、随时可拔）

```text
Phase 0 (1~2天)          Phase 1 (2~3天)            Phase 2 (3~5天)             Phase 3 (3天)
[搭插座 + 安全开关]  ──►  [跑通最小读写闭环]    ──►  [完整金字塔+防膨胀+安全] ──► [多Agent精配+评测+UI]
* 定义 4 个 SPI          * 先选其一快速验证:         * L1 两阶段冲突四决策        * 按 agentCode 精配
* 接好 3 个无侵入挂点       A. 连 8420 原版服务       * L2 红橙黄强制合并          * 接入现有 eval 模块跑
* 默认 enabled=false       B. PG原生 L1 提炼+检索    * L3 画像 + Redis缓存        PersonaMem 风格 A/B
* 现有 277 单测全绿      * 验证跨会话记住偏好/别名    * 权限降级清场+op_log审计    * 前端"我的记忆"管理页
```

### 各阶段验收标准（实打实可验证）
- **Phase 0 验收**：开关关闭时，全量 277 个单测（内核 100 + server 177）100% 绿；启动日志打印 `[memory] 长期记忆已关闭 (NoopLongTermMemory)`，主对话延迟增加 = **0ms**。
- **Phase 1 验收**：用李总账号在会话 A 说“以后查产值按万元、表格置顶”，开新会话 B 直接问“查今年各公司产值”，观察 Trace 确认命中 `memory_search` 且输出自动按万元+表格置顶。
- **Phase 2 验收**：① 连续 8 轮重复强调同一习惯，查 `agentx_mem_atom` 确认只有 1 条记录（防膨胀）；② 故意改口推翻旧规则，确认旧记录变 `superseded`、新记录 `version=2`；③ 故意把 PG 向量连接断掉或制造 5s 延迟，主对话照常 200 流式输出（Fail-Open 验证）；④ 同会话第 2~5 轮检查 system prompt 字节完全一致（Prompt Cache 验证）。
- **Phase 3 验收**：复用 `huaxi-data-agent` 现有 `eval` 评测底座，造 15 道华西真实场景跨会话记忆考题（问数口径 / 项目别名 / 审核标准变更 / 权限红线拒答），对比 `provider=none` vs `provider=pg-native`（以及可选 `provider=tencent`）的准确率、检索命中率与平均延迟。

---

## 六、华西项目落地专属避坑清单（7 个真会踩的深水坑）

| # | 深水坑 | 如果不防会发生什么？ | 对应解法 |
|---|---|---|---|
| **1** | **主路由与子 Agent 重复沉淀** | `multi` 模式下一次提问，主路由和子专员都会调 `closeSession()`，同一段对话会被抽两遍 L1、甚至互相冲突！ | `MemoryCaptureCollector` 通过 `agentCode` + `parentSessionId` 分流：主路由（`parentSessionId==null`）只抽**用户通用偏好/别名**；垂类子 Agent 只抽**本垂类操作习惯**（或统一只在主路由终态合并子摘要做一次蒸馏）。 |
| **2** | **HITL 挂起/中断轮次误沉淀** | 用户填表/审批点到一半挂起（`status=interrupted`）或强停，半截对话语义残缺，抽出来的 L1 全是噪音甚至错误结论。 | 严格只对 **`status="completed"`** 的终态投递蒸馏队列，直接跳过 `interrupted` / `error`。 |
| **3** | **业务明细数据溜进记忆导致越权** | 把 `executeSql` 查出来的项目金额、他人姓名存进 L1，用户调岗降权后仍能从记忆问出旧数据。 | 蒸馏只读 **user 提问 + assistant 偏好确认语**（**主动剔除 `executeSql` 的 ToolResponse 大表数据！**）+ 提示词严禁记明细数值 + 强私有隔离。 |
| **4** | **每轮注入动态内容击穿 Prompt Cache** | 每次问答都重拼不同的记忆进 system prompt，前缀缓存每轮失效，LLM 账单直接翻倍。 | 开机预热的 L3+L2 目录进 Redis（按 `rootConvId` 锁定整会话不变），会变的 L1 细节一律走 `memory_search` 工具在对话尾部召回。 |
| **5** | **PostgreSQL 默认中文全文搜索不管用** | PG 默认 `to_tsvector('simple', ...)` 对中文不按词切分，关键词路形同虚设。 | `content_tokens` 列在 Java 写入前做轻分词（或使用 PG `pg_trgm` 三元组索引），与 `pgvector` 组成真正有效的中文双路 RRF！ |
| **6** | **拿对话主力大模型跑后台蒸馏** | 主对话用旗舰模型，后台每 5 轮再调两次旗舰模型抽 L1+判冲突，Token 成本失控。 | `MemoryProperties.distillModelCode` 明确走 `ChatModelManager` 指向高性价比快模型（且可 DB 热切换），蒸馏预算独立可控。 |
| **7** | **记忆组件抛异常拖垮问数/审批主流程** | 向量库抖动、LLM 限流、反序列化报错，如果往外抛异常，用户连正常审批都办不了。 | 全链路执行与 `MonitorTraceCollector` 同等级的 **Fail-Open 纪律**：读侧超时弃权返回空、写侧队列满丢弃等 SweepJob 兜底、所有异常捕获记 warn + 写监控指标 `memory_failures`。 |
