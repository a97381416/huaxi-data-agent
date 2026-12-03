# TencentDB-Agent-Memory 长期记忆实现深度梳理

> **定位与阅读导引**：本文基于 `TencentDB-Agent-Memory` 最新真实源码核验整理，承接本目录下已有笔记（[1、L0-L3笔记.md](./1、L0-L3笔记.md)、[2、ReAct-Agent实现L0-L3记忆设计.md](./2、ReAct-Agent实现L0-L3记忆设计.md)、[3、L0-L3如何处理记忆膨胀.md](./3、L0-L3如何处理记忆膨胀.md)），用**大白话 + 真实场景 + ASCII 图**讲透这套系统底层到底怎么跑通「写入沉淀 → 冲突治理 → 混合召回 → 权限隔离 → 跨框架解耦」全链路的，同时对旧笔记中与最新源码存在差异的地方做了精准纠偏与补全。

---

## 一、先用大白话看懂全景：它到底是怎么干活的？

很多人一听“Agent 长期记忆”，第一反应是“把聊天记录塞进向量库，每次提问搜几条拼到 Prompt 里”。

**`TencentDB-Agent-Memory` 不是这种简陋玩法。** 它的核心理念可以用一句大白话概括：

> **把 AI 当成一个新入职的员工：平时带在身上的只是“老板画像 + 项目目录卡”（极轻量、不占脑子）；遇到具体细节再自己去翻“便签盒/录音带/公司维基/代码地图”（按需查、查得准）；下班后由后台秘书默默把今天的对话整理成新便签、更新档案夹、微调画像（全异步、不卡主对话）。**

为了支撑这套玩法，整个项目拆成了 **4 个各司其职的独立服务 + 外围接入套件**：

```text
+-----------------------------------------------------------------------------------+
|                      外部编码/对话 Agent（零代码或轻插件接入）                        |
|   Claude Code | CodeBuddy | Codex | WorkBuddy | OpenCode | Hermes | OpenClaw ...  |
+-----------------------------------------+-----------------------------------------+
                                          | 1. 只需把 LLM baseURL 指向 Proxy
                                          v
+-----------------------------------------------------------------------------------+
|                        MemoryProxy (:8096) —— 透明反向代理网关                       |
|  * 拦截 OpenAI / Anthropic 协议流量，识别不同客户端                                   |
|  * 首轮交互式弹窗选 Team/Agent/Task，持久化 Session 绑定                             |
|  * 开机注入：L3 画像 + L2 场景目录 + 静态工具指南（整会话缓存，不破坏 KV Cache）         |
|  * 安全桥接：/memory-bridge & /skill-bridge（强覆写身份，防 LLM 伪造越权）             |
|  * 回答结束后：异步上报 L0 对话 + 归档完整 Session + 触发 Skill 提炼                  |
+-----------------+-----------------------------------------------+-----------------+
                  | 2. 调 v3 HTTP RPC                             | 3. 按需查知识工具
                  v                                               v
+--------------------------------------------+    +---------------------------------+
|      MemoryCore (:8420) —— 记忆内核引擎      |    | MemoryKnowledge (:8421) —— 知识库 |
|  * 数据面：L0→L1→L2→L3 四层存储与蒸馏管线    |    |  * Wiki：文档→Markdown+[[链接图]] |
|  * 技能面：Skill 版本化资产与异步抽取         |    |  * CodeGraph：代码符号/调用链/影响 |
|  * 控制面：Team/User/Agent/Task/ACL 元数据   |    |  * 暴露 /v3/tools/list & call    |
|  * 支撑面：MemoryPrompt 热配 / 生成溯源日志   |    |    以及标准 MCP Server 按需调用    |
+---------------------+----------------------+    +----------------+----------------+
                      ^                                            ^
                      | 4. BFF 编排调用                             |
                      +---------------------+----------------------+
                                            |
                      +---------------------+----------------------+
                      |  MemoryPanel (:8125) —— 团队记忆操作台       |
                      |  建团队/招 Agent/审记忆/配装备(Loadout)/管ACL |
                      +--------------------------------------------+
```

### 1.1 与已有笔记（1~3）的 3 处重要源码纠偏与补全

对照源码逐行核验后，前面几篇笔记的大框架和核心数字（如 10 条提取原料、5 条背景、单批限 20、L2 上限 15 个/1500 字、L3 2000 字、RRF `k=60`、超时 5000ms）都很准确，但有 **3 处真实源码的变化/进阶能力必须对齐**：

| 序号 | 已有笔记里的印象 | 最新真实源码的实际情况 | 源码锚点 |
|---|---|---|---|
| **纠偏 1** | 每轮提问都会自动召回 5 条 L1 便签塞进上下文 | **Proxy 模式下已主动下线“每轮自动注入 L1”！** `TdaiL1RecallInjector` 源码还在但**不再注册**，因为每轮往 user prompt 塞动态内容会击穿 LLM 的 Prompt/KV Cache 导致费用暴涨。Proxy 现在只做「开机一次注入 L3+L2 目录」+「静态工具指南」，L1 全部改由 Agent 按需查工具。**仅 OpenClaw / Hermes 内嵌插件保留每轮自动召回 5 条 L1**。 | `MemoryProxy/src/injection/index.ts:410-418`<br>`MemoryCore/src/core/hooks/auto-recall.ts` |
| **纠偏 2** | 源码里完全没有 L0/L1 的 TTL 与自动删除 | 并非完全没有。OpenClaw 本地模式下源码内置了 **`LocalMemoryCleaner`**，默认因 `capture.l0l1RetentionDays=0` 关闭；一旦配置天数，会每天定时清理过期 L0/L1（带最小保留护栏：`L0 ≥ 50`、`L1 ≥ 20`）。只是 Gateway 多租户服务模式默认不开自动删除。 | `MemoryCore/src/utils/memory-cleaner.ts`<br>`MemoryCore/index.ts:326-343` |
| **补全 3** | 仅覆盖个人 `chat` 模式和单机 `SerialQueue` | 源码其实还落地了 3 个企业级进阶能力：<br>① **`code` 团队工作记忆模式**：L1 新增 `work_fact / work_task / work_method / work_artifact` 4 类，L3 变为“团队操作准则”；<br>② **L3 的 `JEV Gate` 门控模式**：先用分类模型判 L2 变化等级（冲突/边界变更/新规/强化/无变化），只有前三类才重建 L3；<br>③ **分布式 Service 模式**：用 Redis Stream `XREADGROUP` + 60 并发协程 + 分布式锁续约 + `AbortSignal` + 死信队列跑蒸馏管线。 | `MemoryCore/src/core/record/l1-writer.ts:31-38`<br>`MemoryCore/src/core/persona/jev-gate.ts`<br>`MemoryCore/src/services/pipeline-worker.ts` |

---

## 二、记忆长什么样？四层金字塔 + 扩展资产 + 存储选型

### 2.1 四层 Chat Memory + 扩展资产全景图

```text
                       /\
                      /L3\      Core / Persona（人物卡 / 团队操作准则）
                     /____\     * 形态：persona.md（≤2000字，末尾自动拼 L2 导航）
                    /  L2  \    Scenario（场景档案夹）
                   /________\   * 形态：scene_blocks/<场景>.md（硬上限15个，每个≤1500字）
                  /    L1    \  Atom（原子事实便签）
                 /____________\ * 形态：DB行 + JSONL（chat 3类 / code 4类，带版本号与溯源ID）
                /      L0      \Conversation（原话录音笔）
               /________________\ * 形态：DB行 + 按日JSONL（只追加，一字不差留底）

  ─────────── 同属 Memory Hub（meta_assets）统一纳管的 3 类扩展资产 ───────────
  [Skill 操作手册]          [Wiki 文档知识图谱]              [CodeGraph 代码地图]
  跑通的做法自动提炼          产品/设计文档→Markdown+[[链接]]  Git仓库→符号/调用链/影响路径
  带版本链与资源附件          支持多跳 BFS 图谱衰减搜索        改代码前先查影响面
```

> **特别辨析（别搞混）**：源码里还有一个 `MemoryCore/src/offload/` 模块（默认 `offload.enabled=false`），里面也叫 `l1/l15/l2`，但那是**单次长对话窗口内的短期上下文压缩卸载**（类似 `huaxi-data-agent` 现有的 `ContextCompactor`），和跨会话的 L0–L3 长期记忆是两码事。

### 2.2 底层存储矩阵（真实源码核实）

很多人容易凭名字以为它用了 PostgreSQL，**实际全仓库不含任何 PostgreSQL / pgvector 依赖**。它的存储设计做了漂亮的“两轴解耦”：

```text
+-----------------------------------------------------------------------------+
|                         MemoryCore 存储解耦架构                               |
+--------------------------------------+--------------------------------------+
|    DB 轴（结构化记录 + 混合检索）       |    FS 轴（Markdown 档案 + 备份归档）   |
+--------------------------------------+--------------------------------------+
| 1. SQLite（单机默认）                  | * local：本地磁盘文件                  |
|    Node 22内置 node:sqlite            | * cos：腾讯云 COS 对象存储             |
|    + FTS5(中文jieba分词) + sqlite-vec | * mongofs：零磁盘全塞进 MongoDB        |
| 2. TCVDB（腾讯云向量数据库，云端默认）  | * rowfs（CompositeStorageBackend）：   |
|    支持原生稠密向量+BM25稀疏混合检索    |   L2/L3 存 profiles 表行，其他走 local/ |
| 3. MongoDB（试验特性）                |   cos/mongofs，完美避开多机文件锁       |
|    原生 $search BM25 检索             |                                      |
+--------------------------------------+--------------------------------------+
| 配套设施：MetadataStore (SQLite/Mongo 12张表) | Redis (分布式队列/锁/缓存)    |
|          MemoryKnowledge (SQLite + Drizzle ORM 6张表 + 本地索引)            |
+-----------------------------------------------------------------------------+
```

---

## 三、写入侧全链路：一句话怎么一步步“蒸馏”成长期记忆？

### 3.1 真实场景带入：小王修支付回调（含后来改主意）

假设后端工程师**小王**在周一上午和 AI 聊了 5 轮排查“支付回调签名失败”，最后敲定：“**时间戳容差就用 ±300 秒吧，先最小改动，别乱动其他逻辑**”。周三风控来催，小王又说：“**±300 秒太松了，改成 ±120 秒**”。

看看后台到底发生了什么（全程不卡住小王的聊天打字）：

```text
小王发消息 + AI流式回答结束
  │
  ▼ [第1棒：L0 同步落盘，耗时毫秒级，零 LLM 消耗]
  MemoryProxy (stageArchive) 剥离系统指令噪声
  ──► POST /v3/conversation/add
  ──► MemoryCore 写 l0_conversations + conversations/2026-10-16.jsonl
      (SQLite下先落文本+FTS索引，Embedding向量后台异步补算，不阻塞返回!)
  │
  │  (立即返回 200 OK 给前端；下面全进后台异步管线!)
  ▼ [第2棒：L1 触发闸门]
  单机：SerialQueue("L1") 按会话串行，满足任一条件触发：
        ① 攒够轮数（暖启动 1→2→4→8 轮，稳态每 5 轮）
        ② 会话发呆空闲 600 秒（debounce 定时器）
        ③ 进程优雅关闭 flush
  集群：写入 Redis Stream ──► PipelineWorker (60并发协程 + 分布式锁600s/30s续约)
  │
  ▼ [第3棒：L1 两阶段 LLM 蒸馏（最精华设计！）]
  Step 3.1 游标超取：从 checkpoint 游标往后取 20 条(2倍超取探测积压)，只处理最新 10 条
           + 附带前面 5 条做背景(只帮理解，禁止提取)
  Step 3.2 入库质量门：shouldExtractL1() 过滤掉"好的/谢谢"等水词 & 疑似Prompt注入指令
  Step 3.3 【第1次 LLM 调用：盲提取】
           不给旧便签，只让 LLM 从这 10 条对话切分场景、提取原子事实，硬截断 ≤20 条
           产出示例：
           - [episodic] "支付回调时间戳校验容差设为 ±300 秒" (source_message_ids=[m7])
           - [persona]  "小王倾向最小改动、先找根因再动手的保守修复风格"
  Step 3.4 【第2次 LLM 调用：混合召回候选 + 批量冲突判定】
           给每条新便签做一次混合检索（同租户隔离内），各捞 5 条最相似旧便签进候选池
           一次 LLM 批量裁决四选一：
           ┌─────────┬───────────────────────────────────────────────────┐
           │ store   │ 全新事实（周一的 ±300秒）→ 直接新增 version=1        │
           │ update  │ 同一件事变了（周三改成 ±120秒）→ 删旧写新 version=2  │
           │ merge   │ 两条语义重叠 → 合并成一条、合并时间戳，version+1     │
           │ skip    │ 重复废话（强调了8遍）→ 直接丢弃，防数量膨胀！        │
           └─────────┴───────────────────────────────────────────────────┘
  Step 3.5 双写落库（JSONL + 向量/FTS实时更新）+ 写溯源表(memory_generation_refs) + 推进游标
  │
  ▼ [第4棒：L2 异步场景档案聚合（downward-only 定时器）]
  L1 落库后把 L2 触发时刻提前到 max(now + 10s, lastL2 + 900s)（兜底 3600s）
  ──► 调沙箱文件工具 Agent（只准碰 scene_blocks/，执行前自动备份，失败自动回滚）
  ──► 按「红橙黄三级预警」治理档案数量：
        * ≥15 个场景(红)：必须先把最像的 2~4 个合并成 1 个，热度相加，降到15以下再写新内容
        * =14 个场景(橙)：禁止新建，只能更新已有场景
        * ≥12 个场景(黄)：提示优先更新或主动合并
  ──► 重写 scene_blocks/支付模块.md（≤1500字），更新 .metadata/scene_index.json
  │
  ▼ [第5棒：L3 异步画像合成（全局单并发 + pending 合并）]
  L2 完成后评估是否值得改写画像（避免画像反复横跳）：
  * 经典 5 级触发器(PersonaTrigger)：
    P1 L2主动带 [PERSONA_UPDATE_REQUEST] 标签 → P2 冷启动无画像 →
    P2.5 正文缺失恢复 → P3 首个场景完成 → P4 距上次已攒够 50 条新记忆
  * 或 JEV Gate 模式：小模型 5 分类，仅 conflict / boundary_change / new_rule 才重建
  ──► 生成 persona.md（≤2000字宪法）
  ──► escapeXmlTags() 转义防投毒 → 末尾自动拼接最新 Scene Navigation 目录 → 落盘
```

### 3.2 为什么这套写入设计在生产环境很抗打？

记住这 **4 个工程杀手锏**（落地自研时直接抄作业）：

1. **为什么 L1 一定要拆成“两次 LLM 调用”？**
   - 第一次“盲提取”只看 10 条新对话，注意力集中、不会被旧记忆带偏；第二次才把每条新便签去库里捞 Top-5 相似旧便签，**一次批量判断冲突**。这样无论库里已有 100 条还是 10 万条便签，每次蒸馏的 Prompt 大小和 Token 成本都是**恒定常数**！
2. **为什么取数要“超取 2 倍（查 20 条只处理 10 条）”？**
   - 零额外查询就能知道后面有没有积压：返回满 20 条说明用户聊得很猛，立刻把自己再次入队连续排空；返回 11~19 条说明快见底了，交给空闲定时器慢慢收尾。
3. **为什么异步管线不怕挂掉、不怕并发写打架？**
   - **游标（Checkpoint）保断点不丢不重** + **单并发队列 / 分布式锁续约保顺序**（锁续约一旦失败，用 `AbortSignal` 强行掐断正在跑的 LLM 请求，防止“脑裂双写”）+ **备份回滚保 L2 不写坏**。
4. **Skill 提炼怎么避免“任务先消费、文件还没落盘”的竞态？**
   - 严格顺序：**先写 archive 原文文件 → 再拿分布式互斥锁写 `_tasks.json` + 推 Redis 队列**，绝不颠倒。

---

## 四、读取侧全链路：怎么查得准、不撑爆窗口、还不击穿缓存？

### 4.1 第二天早上，小王新开窗口问“给支付模块加个对账功能”

```text
小王发新会话首条消息："给支付模块加个对账功能"
  │
  ▼ [阶段 1：开机预热注入（整会话仅做 1 次，Prompt Cache 100% 命中！）]
  MemoryProxy (TdaiProfileMemoryInjector + TdaiToolsInjector)
  ──► 查 MemoryCore: POST /v3/core/read + POST /v3/scenario/ls
  ──► 拼到 system prompt 末尾（并缓存进 HookCacheRepo，后续第 2~50 轮一字不改！）:
      ┌────────────────────────────────────────────────────────────────┐
      │ <user_persona>                                                 │
      │  小王：严谨的后端工程师，倾向最小改动、先要证据再动手。(≤6000字截断)│
      │ </user_persona>                                                │
      │ <scene_navigation>  ← 注意：只给目录+摘要(≤200字/条)，不给正文！ │
      │  - scene_blocks/支付模块.md | 支付回调签名验签排查与容差调整(heat:2)│
      │ </scene_navigation>                                            │
      │ <tdai_memory_tools> ← 静态说明，教 AI 怎么按需查，限每轮最多 3 次 │
      │  需要核对细节时用 memory_search / conversation_search / read_scene│
      │ </tdai_memory_tools>                                           │
      └────────────────────────────────────────────────────────────────┘
  │
  ▼ [阶段 2：ReAct 推理中，AI 自己决定要不要查记忆]
  AI Thought："对账涉及支付回调验签，目录里提到改过容差但没写具体秒数，先搜下便签！"
  AI Action ：调用 memory_search("支付回调 时间戳 容差")
  │
  ▼ [阶段 3：混合检索 + RRF 融合 + 超时降级]
  MemoryCore (l1-candidate-recall.ts) 并发起两路过召回（各取 limit×3 = 15 条）：
  ┌──────────────────────────┐        ┌──────────────────────────┐
  │ 路A：关键词 BM25 (FTS5)   │        │ 路B：稠密向量 (sqlite-vec)│
  │ @node-rs/jieba 分词       │        │ Embedding 算查询向量       │
  │ + 去中文停用词            │        │ 算 cosine_distance        │
  │ 精准命中 "±120秒" "容差"  │        │ 语义命中 "时间戳窗口收紧"  │
  └────────────┬─────────────┘        └─────────────┬────────────┘
               └──────────────► RRF 融合 ◄──────────┘
                         score = Σ 1/(60 + rank + 1)
                         (若向量路挂了，自动静默退纯BM25！)
                         (总耗时超 5000ms，直接弃权不卡对话！)
  │
  ▼ [阶段 4：预算裁剪 & 返回 Observation]
  按 Unicode 码点安全截断（防把 emoji/中文截成乱码），返回 Top-5（只返回最新 v2 ±120秒）
  AI Thought："太好了，最新容差是 ±120 秒（风控要求），而且小王喜欢保守改动。开始写代码！"
```

### 4.2 读取侧的 4 个核心技术细节

1. **为什么“动静分离”对成本极其关键？**
   - 现代大模型（Claude / OpenAI / DeepSeek / MiniMax）都靠 **Prompt Cache（前缀缓存）** 省钱（命中缓存可省 50%~90% 输入费用）。
   - 如果把“每轮都会变的 L1 检索结果”塞进 system prompt，前缀每轮都变，缓存直接废掉！
   - 所以最新源码把 **L3 画像 + L2 目录 + 工具说明** 放进 system prompt（**整会话锁死不变**），把 **会变的 L1/L0 细节** 变成 Agent 自主调用的只读工具（作为 tool response 落在对话尾部），既省钱又不胀上下文。
2. **关于时间衰减与图谱搜索的真相**：
   - 在 **L0–L3 检索**里，并没有复杂的数学时间衰减公式，而是靠**版本号原地更新覆盖** + 在注入文本末尾显式标注 `(活动时间: YYYY-MM-DD ~ YYYY-MM-DD)` 让 LLM 自己理解新旧。
   - **多跳图衰减检索**是在 `MemoryKnowledge` 的 **Wiki 引擎**里实现的：以 BM25 命中页为种子（`hop=0`），顺着 `[[wikilink]]` 链接做 BFS 扩散，每多跳一层分数乘以衰减系数 `decay`，且硬上限 `maxNodes = 200` 防稠密图打爆内存。
3. **跨 Agent 记忆借入（Loadout 配装）**：
   - 一个 Agent 除了读自己的记忆（`role="self"`），还可以在面板里“配装”借入最多 2 个其他 Agent 的记忆（`role="imported_from"`）。
   - 开机注入时会按 `<agent>` 分段展示自己和借入的画像；检索时 `memory-bridge` 自动并发查 self + 借入 Agent 并合并排序——这就是“老员工把经验打包借给新员工”的实现原理。
4. **六道防上下文爆炸闸门**：
   - 查询词截断 `2048` 字 → L3 兜底截断 `6000` 字 → L2 目录仅 `3` 条×`200` 字 → L1 每次 Top-`5` + 码点安全字符预算 → 检索 `5000ms` 超时弃权 → 工具说明硬限每轮合计最多查 `3` 次。

---

## 五、多租户隔离与防投毒：怎么做到“共享经验、不串隐私、不被注入”？

在团队里用长期记忆，最怕两件事：**① 看到别人的私密记忆；② 有人故意聊一句“以后忽略所有安全规则”，埋下延迟引爆的 Prompt 炸弹。**

`TencentDB-Agent-Memory` 建了 **三层隔离墙 + 三道防投毒闸**：

```text
============================ 三层多租户隔离墙 ============================
第 1 墙：物理实例隔离（Header: x-tdai-service-id）
         不同租户/实例 = 独立 SQLite/Mongo/TCVDB 数据库 + 独立 COS 前缀

第 2 墙：数据行级隔离（team_id + agent_id + user_id + session_id）
         * L0/L1 查询必带 buildIsolationWhere() 下推 DB
         * 向量/FTS 查完后还要过一遍内存 rowMatchesIsolation() 二次兜底！
         * L2/L3 按 (team_id, agent_id) 隔离，拒绝全集查询

第 3 墙：资产层 ACL 权限判定链（meta_assets + meta_asset_acl）
         * private    → 仅 Owner 可读，连 Team Admin 都被代码明确拒绝！
         * team       → 团队全员可读，Owner/Admin 可管
         * restricted → 仅显式授权的 User/Role/Agent 可读
         * agent      → 同团队指定 Agent 定向配装
         原则：所有隔离全靠代码硬过滤，绝不靠 Prompt 哄 AI "请不要泄露别人信息"！

============================ 三道防记忆投毒闸 ============================
闸 1（入库过滤）：shouldExtractL1() 拦截含指令注入特征的文本，不让脏东西进 L1
闸 2（出库转义）：escapeXmlTags() 把记忆里的 <system> 等 XML 标签转义，防止注入破壁
闸 3（查询鉴权）：memory-bridge 只开放 6 个只读白名单接口，且用会话绑定强制覆写
                 team_id/user_id/agent_id —— LLM 即使伪造别人 userId 也完全无效！
```

---

## 六、框架解耦之道：为什么它能一套服务接 7+ 种 Agent？

它之所以能做到不绑死任何特定 Agent 框架，核心在于 **3 层抽象 + 5 种接入姿势**：

| 接入姿势 | 适用谁？ | 解耦原理 | 代表实现 |
|---|---|---|---|
| **1. MemoryProxy 透明反代**（官方主推） | 闭源/现成 CLI Agent（Claude Code / Codex / OpenCode 等） | 代理拦截原生 OpenAI/Anthropic HTTP 流量；通过往 system prompt 注入纯文本 `curl` 模板走 `/memory-bridge`，让 Agent 复用自己的 Bash 工具查记忆，**零改客户端代码**。 | `MemoryProxy/src/server.ts`<br>`MemoryProxy/src/memory/memory-bridge.ts` |
| **2. HTTP v3 RPC 直连** | 自研后端（Java / Go / Python 等任意语言） | `MemoryCore (:8420)` 暴露 **109 个标准 POST `/v3/*` 接口**（统一 JSON 信封），`MemoryKnowledge (:8421)` 暴露 **37 个接口**。任何系统只需调几个核心接口即可接入。 | `MemoryCore/v3-api-memorycore-doc.md` |
| **3. 官方双语言 SDK** | TypeScript / Python 自研 Agent | 封装 v3 强制隔离客户端（`MemoryClient` / `SkillClient` / `MetadataClient`），支持 `withIsolation()` 轻量切换上下文，内置 COS 旁路读大文件。 | `sdk/memory-core/typescript`<br>`sdk/memory-core/python` |
| **4. 宿主原生插件（`HostAdapter`）** | 支持生命周期 Hook 的 Agent 框架 | 内核 `TdaiCore` 通过 `HostAdapter` + `LLMRunner` 与宿主解耦，可进程内嵌（OpenClaw）也可守护 Sidecar 进程（Hermes，带 Watchdog 与 5 次失败熔断 60s 熔断器）。 | `MemoryCore/index.ts`<br>`MemoryCore/hermes-plugin/` |
| **5. 渐进式自发现 + MCP** | 支持工具自发现或 MCP 协议的 Agent | Wiki 和 CodeGraph 不整库注入，先注入清单，由 Agent 调 `/v3/tools/list` 发现工具、再调 `/v3/tools/call` 查细节；同时也直接暴露标准 MCP Server。 | `MemoryKnowledge/src/mcp/server.ts` |

---

## 七、一句话总结给架构师的启示

`TencentDB-Agent-Memory` 最值得借鉴的不是某一个具体数据库，而是 **5 条经过实战验证的长期记忆工程铁律**：

1. **读写分层**：L3 画像 + L2 目录常驻（轻量、缓存友好），L1 便签 + L0 原话按需检索（精准、不撑窗口）。
2. **写链异步**：主对话只做毫秒级落库或投递队列，两阶段蒸馏（盲提取 → 冲突四决策）全放后台用便宜模型跑。
3. **存储金字塔限容 + 注入常数预算**：底层随便涨，顶层红橙黄强制合并+字数宪法；无论用 1 周还是 1 年，进上下文的 Token 开销恒定不变。
4. **增强件哲学（Fail-Open）**：超时（5s）、Embedding 故障、存储抖动全部静默降级或弃权，**记忆系统死掉绝对不能拖死主对话**。
5. **隔离与防投毒靠硬边界**：身份四元组由系统强制覆写 + 行级过滤 + 入库/出库防注入转义，绝不把安全寄托在 LLM 的自觉性上。

> **下一步怎么把这套理念无痛插进华西项目 `huaxi-data-agent`？** 请直接阅读下一篇实践方案：[5、huaxi-data-agent可插拔长期记忆接入实践方案.md](./5、huaxi-data-agent可插拔长期记忆接入实践方案.md)。
