# 用 ReAct Agent 实现 L0-L3 记忆：写入 / 读取 / 更新三侧设计

> 基于 TencentDB-Agent-Memory 的真实实现逻辑（已核对仓库 v3 API 文档），结合自研简化的取舍，全程用小王的例子逐轮落到 schema。
> 标注约定：【真实项目】= 仓库文档里确认的事实；【自研建议】= 我们自己实现时的简化/增强。

## 0. 先定位：ReAct 在这套系统里扮演什么角色

ReAct = `Thought(想) → Action(做) → Observation(看结果)` 循环。这套记忆系统里有**两个 Agent 角色**：

| 角色 | 是谁 | 它的 ReAct 循环长什么样 |
|---|---|---|
| **主 Agent**（小王的 Claude） | 干活的编码 Agent | Action 从"读写文件/跑命令"扩展出一组**记忆工具**：`atomic_search`、`conversation_search`、`scenario_read`。读取侧主要发生在这里 |
| **后台秘书 Agent**（提取器/聚合器/画像器） | 你自己写的后台任务 | 定时/触发式运行的小 ReAct：先检索旧记忆（判断重复/冲突），再决定写入什么 |

一个关键认知，小白记住这一句就够了：

> **L0 不需要 LLM（纯录音）；LLM 只参与"提炼(L1)、归档(L2)、画像(L3)、挖手册(Skill)"和"查询理解"。记忆的读和写，都做成 ReAct 循环里可调用的工具（Action）。**

另外：真实项目用独立 Proxy 拦截请求做注入；**自研时不需要 Proxy**，直接在你 ReAct 主循环里加两个钩子 `on_session_start`（注入记忆）和 `on_round_end`（存 L0）就够了。

---

## 1. 写入侧

### 1.1 触发时机（事件表）

| # | 事件 | 触发的动作 | 用 LLM？ |
|---|---|---|---|
| W1 | 每轮回答完（流式结束） | 追加写 L0 | ❌ |
| W2 | 攒够 N 轮 / 空闲超时 / 会话结束 | L1 提取 | ✅ |
| W3 | L1 写入后延迟 10 秒（防抖） | L2 聚合（重写对应场景文件） | ✅ |
| W4 | L2 更新后 + 冷启动或距上次 ≥24h | L3 画像重写 | ✅ |
| W5 | 纯问答轮（无工具调用）进 skill buffer；buffer 达阈值 | Skill 归档 | ✅ |

【真实项目】`/v3/conversation/add` 写成功后**异步触发 L1 抽取**（`notifyPipeline`），不阻塞对话；Proxy 有 skill buffer 的**阈值自动归档**（文档确认至少 3 个触发条件，另有手动 `force-archive-skill`）；会话缓存 TTL 1800 秒。
【自研建议】N=5、空闲 10 分钟、L2 延迟 10 秒——这些具体数值官方没公开，就当可配参数写进配置文件，跑起来再调。

### 1.2 L0：原话 + ReAct 痕迹（纯 I/O，无 LLM）

**存储**：SQLite 表（【真实项目】存在 `vectors.db`，走 `/v3/conversation/add` 接口）。

```sql
CREATE TABLE l0_records (
  id          TEXT PRIMARY KEY,      -- 服务端生成,如 msg_000001
  session_id  TEXT NOT NULL,         -- sess_xiaowang_20261016
  round_no    INTEGER,
  role        TEXT CHECK(role IN ('user','assistant')),
  content     TEXT,                  -- 原话,一字不差
  timestamp   TEXT,                  -- 2026-10-16T09:00:11+08:00
  recorded_at TEXT
);
-- ReAct 关键:assistant 轮把 Thought/Action/Observation 也存下来
CREATE TABLE l0_trace (
  id          TEXT PRIMARY KEY,
  l0_id       TEXT REFERENCES l0_records(id),
  seq         INTEGER,
  thought     TEXT,      -- 推理
  action      TEXT,      -- 工具名+参数,如 grep("pay-callback/verify.go")
  observation TEXT       -- 工具返回(截断到~2KB)
);
```

为什么 L0 要存 trace？因为 L1 提取器要靠它分辨"用户只是问了"还是"Agent 真的查了日志确认了"——便签的可信度不一样。

【真实项目】官方 ConversationItem 字段：`id, version, role, content, timestamp, recorded_at, session_id, team_id, user_id, agent_id`（trace 走单独的 `/v3/session/add` 落盘，单次上限 32MiB）。

**小王第 1 轮实存内容**（W1 触发时，Proxy/钩子发出的请求长这样）：

```json
POST /v3/conversation/add
{
  "session_id": "sess_xiaowang_20261016",
  "messages": [
    {"role": "user",      "content": "支付回调偶尔签名验证失败，帮我查一下",
     "timestamp": "2026-10-16T09:00:11+08:00"},
    {"role": "assistant", "content": "我分析了 pay-callback/verify.go 的签名校验逻辑……初步怀疑是时间戳容差不足，明天可以加日志验证。",
     "timestamp": "2026-10-16T09:01:02+08:00"}
  ]
}
```

返回：`{"accepted_ids": ["msg_000001","msg_000002"], "accepted_versions": ["v1","v1"], "total_count": 2}`

第 2~4 轮完全一样，只是内容不同。第 4 轮小王说"就用 ±300 秒吧，别改太大" → 又存两条（`msg_000007/000008`）。

### 1.3 L1：原子事实便签（第一次用 LLM）

**Schema**（【自研建议】版，在官方极简版上加了 `scene` 和 `priority`）：

```sql
CREATE TABLE l1_records (
  id            TEXT PRIMARY KEY,    -- atc_0019
  content       TEXT NOT NULL,       -- 一句话事实,≤8192
  background    TEXT,                -- 背景说明(官方字段,很妙:脱离对话也能看懂)
  type          TEXT CHECK(type IN ('episodic','persona','instruction')),
                -- episodic=发生过的事 | persona=用户偏好习惯 | instruction=用户下的指令
  scene         TEXT,                -- 【自研】支付模块 (官方没有,scene由L2路径承担)
  priority      INTEGER DEFAULT 50,  -- 【自研】1-100,检索预算裁剪用
  source_l0_ids TEXT,                -- JSON数组,溯源到L0
  status        TEXT DEFAULT 'active',  -- active | superseded (软删,更新侧用)
  superseded_by TEXT,
  version       INTEGER DEFAULT 1,
  created_at    TEXT, updated_at     TEXT
);
CREATE VIRTUAL TABLE l1_fts USING fts5(content, content='l1_records');  -- 全文索引
-- 向量列可用 sqlite-vec 扩展,起步阶段只用 FTS5 也行
```

**L1 提取提示词**（【真实项目】提示词是一等公民：有 Memory-Prompt 接口，按 `layer: l1/l2/l3` 存储和热替换。自研就放 `prompts/l1.txt`）：

```text
你是记忆提炼员。从最近的对话中提炼"原子事实便签"。

规则:
1. 每条便签 = 一句可独立成立的话,主语明确
2. type 三选一:
   - episodic: 客观发生过的事("时间戳容差调整为±300秒")
   - persona: 用户的偏好/习惯("小王倾向保守修复")
   - instruction: 用户下的指令("以后改配置前先备份")
3. 只记录确定的事,禁止推测;拿不准就不记
4. background 写清上下文,保证脱离原对话也能看懂
5. priority 1-100:越影响未来开发越高
6. 对照【已有便签】做去重判断,每条给出 dedupe 决策

输入: 最近5轮对话 + 已有便签列表(可能为空)
严格输出 JSON 数组,不要输出其他内容:
[{"content":"...","type":"...","background":"...","scene":"...","priority":80,
  "source_rounds":[3,4],
  "dedupe":{"action":"new|merge|supersede","target_id":null}}]
```

**第 5 轮结束（W2 触发），提取器这个 mini-ReAct Agent 的完整运行**：

```text
Thought: 5轮攒齐了,先搜一下"支付模块"下已有哪些便签,免得写重复
Action:  atomic_search {"query": "支付 时间戳 容差", "limit": 5}
Observation: [] (空——小王是新用户,冷启动)
Thought: 没有旧便签,全部按 new 写入
Action:  llm_extract(rounds=1..5)   ← 内部跑上面的 layer=l1 提示词
Observation: 3条便签,dedupe全是new
Action:  atomic_write(batch)
```

**实际落库的 3 条**（这就是 L1 的真实样子）：

```json
[
 {"id":"atc_0019","content":"支付回调签名验证失败的原因是时间戳容差不足,已修复",
  "type":"episodic","background":"pay-callback 签名校验时时间戳超出容差窗口被拒,定位过程见L0轮2-4",
  "scene":"支付模块","priority":70,"source_l0_ids":["msg_000005","msg_000008"],
  "status":"active","version":1},

 {"id":"atc_0020","content":"时间戳校验容差设为±300秒",
  "type":"episodic","background":"小王原话:就用±300秒吧,别改太大",
  "scene":"支付模块","priority":80,"source_l0_ids":["msg_000007"],
  "status":"active","version":1},

 {"id":"atc_0021","content":"小王倾向保守修复:先确认根因,做最小改动",
  "type":"persona","background":"整个排查过程中小王两次阻止扩大改动范围",
  "scene":"支付模块","priority":85,"source_l0_ids":["msg_000007","msg_000009"],
  "status":"active","version":1}
]
```

### 1.4 L2：场景档案（Markdown 文件）

**格式**：`scene_blocks/{scene}.md`，META 头 + 固定章节。
【真实项目】走 `/v3/scenario/write {path, content, summary}`，服务端自动剥 META 头单独管理；`read` 文件不存在时返回 200 且 `content: null`（不报 404）——读取方永远不用 try-catch，好设计。

```markdown
---META---
summary: 支付回调签名验证问题的排查与修复
scene: 支付模块
heat: 1
last_updated: 2026-10-16T09:05:00+08:00
---
## 核心叙事
2026-10-16 排查支付回调签名验证失败,定位为时间戳容差不足(±60秒),调整为±300秒,已修复上线。

## 关键事实
- 时间戳校验容差:±300秒 (atc_0020, 2026-10-16)

## 用户偏好
- 小王倾向保守修复:先确认根因,做最小改动 (atc_0021)

## 未决问题
- ±300秒是否需要同步给风控团队确认?
```

**聚合提示词**（layer=l2）：

```text
你是档案管理员。把【新增便签】合并进【旧档案】。

规则:
1. 重写整份档案(不是打补丁),保持章节结构不变
2. 旧信息保留,除非被新便签明确推翻(推翻时旧内容移除,叙事里写清变更)
3. 核心叙事按时间排序,每件事一行:日期+做了什么+结论
4. 关键事实只放"硬结论",并在括号里标注来源便签id
5. heat 和 last_updated 由系统维护,你不要写

输入: 旧档案全文(可能为null) + 新增便签列表
输出: 完整 Markdown 文件内容
```

第 5 轮后 10 秒（W3 触发）：`scenario/read("scene_blocks/支付模块.md")` 返回 `content: null`（新场景）→ LLM 生成上面整份文件 → `scenario/write` 落盘，系统把 heat 置 1。

### 1.5 L3：用户画像（persona.md）

【真实项目】`/v3/core/write {content}`；写入时服务端会自动剥离"Scene Navigation"段——说明官方的 L3 不只是画像，还会带一份场景导航（人物卡后面附着 L2 目录），由服务端维护。

```markdown
# 用户画像: 小王
原型: 谨慎的后端工程师
长期偏好:
- 修复倾向最小改动,先要证据再下结论 (confidence 0.6, 2026-10-16)
工作习惯:
- (待积累)
```

**画像提示词**（layer=l3）：

```text
你是用户画像分析师。根据【旧画像】和近期的 persona 类便签,重写用户画像。

规则:
1. 全量重写输出整份画像
2. 旧条目默认保留;只有出现明确相反的新证据才删除,并在心里给理由
3. 每条偏好标 confidence(0-1) 和确认日期;同一偏好再次被确认则 confidence+0.1(上限0.95)
4. 技术细节(如具体参数值)不要进画像——那属于L2档案
5. 最多15行,画像必须稳定,抖动比缺失更有害

输入: 旧画像(可能为null) + 近N天 persona 类便签
输出: 完整 Markdown
```

第 5 轮后（W4 触发，冷启动条件满足）：生成上面 6 行。小王全程无感。

### 1.6 Skill：操作手册

**触发**：纯问答轮（ReAct 循环里没有工具调用的轮）单独切进 skill buffer；buffer 达到阈值（【真实项目】确认是阈值制，另有手动 force-archive）→ LLM 汇总成手册。

**Schema**（对照官方 SkillSummary：`skill_id, name, description, version, is_head, status, owner_user_id, team_id, metadata`）：

```json
{
  "skill_id": "skl_0003",
  "name": "线上问题排查SOP",
  "description": "排查支付类线上问题的标准步骤",
  "version": 1,
  "is_head": true,
  "status": "draft",              // draft → published,面板上"配装"给其他Agent后变published
  "visibility": "team",           // private | team (官方还有 restricted/agent)
  "steps_md": "## 步骤\n1. 先看 Grafana「支付成功率」面板\n2. 再查 pay-service 日志",
  "source_session_ids": ["sess_xiaowang_20261016"],
  "owner_user_id": "xiaowang",
  "created_at_ms": 1760582400000
}
```

---

## 2. 读取侧

### 2.1 六个读取点总表

| # | 时机 | 谁发起 | 读什么 | 去向 | 预算 |
|---|---|---|---|---|---|
| R1 | 新会话首个请求 | 系统（钩子/Proxy）自动 | L3 全文 + L2 目录（summary+heat，**不读正文**） | system prompt 末尾 | ~500 token |
| R2 | ReAct 循环中 | **Agent 自己 Thought 决定** | L1 搜索（BM25+向量+RRF） | Observation | limit=5 |
| R3 | 需要核对原话时 | Agent 自己 | L0 conversation/search | Observation | limit=3，兜底用 |
| R4 | L1 提取时 | 提取器（后台） | 同场景旧便签 | 提示词输入 | 去重用 |
| R5 | L2 聚合时 | 聚合器（后台） | 旧档案全文 | 提示词输入 | 全量 |
| R6 | L3 更新时 | 画像器（后台） | 旧画像 + persona 类便签 | 提示词输入 | 全量 |

**小白最容易漏的认知：写入也要读取（R4~R6）。** 记忆系统一半的"读"发生在后台秘书干活的时候，不是为了回答你，而是为了不去重、不冲突、不抖动。

【真实项目】README 原文的检索策略：平时 L2/L3 做快速上下文引导；需要具体事实时 "BM25 + vector retrieval + RRF" 退回到 L1/L0；结果受 "item count, character budget, and timeout limits" 约束。搜索接口参数：`query(1–2048)`, `limit(默认5,上限100)`, `type?`, 时间范围；返回项带 `score`。

### 2.2 R1 实录：第二天早上，注入了什么

小王新会话问"再帮我看下支付模块，加个对账功能"。请求转发给模型**之前**，钩子往 system prompt 末尾追加：

```text
[以下为系统自动注入的记忆,非用户输入]
# 用户画像 (L3)
原型: 谨慎的后端工程师
长期偏好: 修复倾向最小改动,先要证据再下结论

# 场景档案目录 (L2,只列目录;正文和便签按需用工具查)
- 支付模块.md — 支付回调签名验证问题的排查与修复 (heat 1, 2026-10-16)

# 记忆工具(你有以下能力,需要时在推理中直接调用)
- atomic_search(query): 搜事实便签
- conversation_search(query): 搜历史原话
- scenario_read(path): 读某份场景档案全文
拿不准的细节先查再说,不要凭空猜。
```

### 2.3 R2 实录：主 Agent 的 ReAct trace（"记住"的闭环在这里）

```text
Thought: 加对账功能会碰到回调验签,昨天的容差值我记不记得?档案目录说昨天修过签名验证,
         但目录里没有具体数值。先搜便签。
Action:  atomic_search {"query": "支付 时间戳 容差"}
Observation: [{"id":"atc_0020","content":"时间戳校验容差设为±300秒","score":0.87},
              {"id":"atc_0019","content":"支付回调签名验证失败的原因是时间戳容差不足,已修复","score":0.71}]
Thought: 容差是±300秒。再确认下当时小王的原话,免得理解偏了
Action:  conversation_search {"query": "容差 别改太大"}
Observation: [{"role":"user","content":"就用±300秒吧,别改太大","timestamp":"2026-10-16T10:xx"}]
Thought: 齐了——对账模块沿用±300秒,并且注意小王要保守实现。开始写代码。
Action:  write_file("pay-recon/...")
```

注意主 Agent 只在**真正需要时**拉了 2 次记忆（约 200 token），而不是把昨天整段对话塞进上下文——这就是"按需读取不撑爆窗口"的实现本质。

### 2.4 检索怎么实现（简化版）

```text
score = 0.6 * BM25分(FTS5) + 0.4 * 向量余弦相似度   ← 或用 RRF 融合两路排序
过滤: status = 'active' (被取代的便签不出现!)
排序后截断: limit=5 且总字符 ≤ 2000
```

---

## 3. 更新侧

### 3.1 总原则：越底层越只增，越顶层越全量重写

| 层 | 更新方式 | 为什么 |
|---|---|---|
| L0 | **append-only**，永不修改 | 录音笔；审计与溯源的唯一依据 |
| L1 | **增量**：插入 new / 合并 merge / 取代 supersede | 便签会重复、会过时，但要软删可回滚 |
| L2 | **单文件全量重写**，系统级增量（只重写受影响的 scene 文件） | 文档要连贯，打补丁会碎 |
| L3 | **定期全量重写**，内容保守（旧条目默认保留） | 画像抖动比缺失更有害 |
| Skill | **版本链** v1→v2，`is_head` 指向当前版 | SOP 会演进，旧版要留档 |

### 3.2 L1 的三种增量操作（dedupe 决策的落地）

提取器每产出一条新便签，对照旧便签做三选一：

| dedupe.action | 条件 | 操作 |
|---|---|---|
| `new` | 无语义相近的旧便签 | 插入，version=1 |
| `merge` | 相似度>0.92 且同 scene，说同一件事 | 旧 id 保留，content 由 LLM 合并，version+1 |
| `supersede` | 新旧**冲突**（旧"容差±60"，新"容差±300"） | 旧记录 `status='superseded', superseded_by=新id`（**不物理删**）；新记录正常插入 |

### 3.3 更新操作日志（谁改了记忆，为什么改）

【真实项目】有 Generation-Log 接口（list/get），印证这个设计的必要性。自研版：

```sql
CREATE TABLE memory_ops (
  id          TEXT PRIMARY KEY,
  layer       TEXT,      -- l1 | l2 | l3 | skill
  op          TEXT,      -- l1_add | l1_merge | l1_supersede | l2_rewrite | l3_rewrite | skill_archive
  target_id   TEXT,      -- atc_0020 / scene_blocks/支付模块.md
  before_json TEXT,      -- 改前快照
  after_json  TEXT,      -- 改后快照
  reason      TEXT,      -- LLM给的理由,如"用户明确推翻旧容差值"
  created_at  TEXT
);
```

这是调试生命线：小王问"你怎么记得 ±120 不是 ±300"时，你能查出整条变更链。

### 3.4 实例：第三天，小王改主意了（冲突更新的全链路）

第三天小王说："±300 太松了，风控要求 ±120，改一下。" 该轮结束后 W2 触发，提取器 mini-ReAct：

```text
Thought: 出现新的容差值,先查旧便签
Action:  atomic_search {"query": "时间戳 容差"}
Observation: [{"id":"atc_0020","content":"时间戳校验容差设为±300秒","status":"active"}]
Thought: 新旧冲突,不能并存(否则日后检索两条都命中,Agent无所适从) → supersede
Action:  llm_extract(rounds=该轮)
Observation: [{"content":"时间戳容差由±300秒收紧为±120秒(风控要求)","type":"episodic",...,
               "dedupe":{"action":"supersede","target_id":"atc_0020"}}]
Action:  atomic_write → 新便签 atc_0033; atc_0020 → status='superseded', superseded_by='atc_0033'
         memory_ops 记一条 {op:'l1_supersede', reason:'用户明确推翻旧容差值'}
```

随后级联：
- **L2 重写**（10 秒后）：核心叙事追加一行"2026-10-18 容差由±300秒收紧为±120秒(风控要求)"；关键事实更新；heat 1→2。
- **L3 不动**：技术参数不属于人格，也没有新的 persona 便签——**L3 的更新是有条件的**，不是每次 L2 变都跟着变。
- 日后小王再搜"容差"：`atc_0020` 已被过滤（status≠active），只命中 ±120，且 superseded_by 链保留完整历史。

### 3.5 删除 / 遗忘

【真实项目】`/v3/chat-memory/clear {memory_ids}` 分层联动删，返回每条的 `{cleared, l0_deleted, l1_deleted, profile_deleted}`——一次"忘掉我"会同时清三层。自研直接照抄这个语义：删 L0 时找到 `source_l0_ids` 引用它的 L1，连带处理再触发 L2 重写。

---

## 4. 真实项目 vs 本文自研版：诚实对照

| 点 | 【真实项目】 | 【自研建议】 |
|---|---|---|
| L1 字段 | `{type: episodic/persona/instruction, background, content, version}`，无 priority/scene | 加 `scene`+`priority`：单机规模下检索裁剪更直接 |
| scene 归属 | 由 L2 文件路径承担（`scenario/write {path}`） | 冗余一份到 L1 字段，提取时顺手填 |
| 触发数值 | 未公开（确认 skill buffer 是阈值归档制） | 5 轮/10 分钟/10 秒当默认参数，可配 |
| 存储 | SQLite(vectors.db, 全文+向量) + Markdown | 同款：SQLite+FTS5 起步，向量用 sqlite-vec |
| 提示词 | Memory-Prompt 接口，layer=l1/l2/l3 可配可热替换 | 外置 `prompts/*.txt` 文件 |
| 注入 | 独立 Proxy 拦截改写 system prompt | 主循环 `on_session_start` 钩子，无需 Proxy |
| 遗忘 | chat-memory/clear 三层联动 | 照抄 |
| 多租户 | team_id/user_id/agent_id/task_id 隔离 + ACL 可见性 | 单机先留 user_id 列，占位不改逻辑 |

> 顺带一提官方文档里的两个坑：`atomic/update` 返回的 version 是字符串 `"v2"` 而 query/search 返回数字——自己实现时统一用整数；`scenario/read`/`core/read` 文件不存在不报 404 只返回 `content:null`——读取侧要判空而不是判错。

## 5. 最小落地路线（小白版，每步半天到一天）

1. **第 1 天**：SQLite 建上面 3 张表 + `on_round_end` 写 L0。全程无 LLM，先让录音笔转起来。
2. **第 2 天**：写 `prompts/l1.txt`，加定时器（5 轮/10 分钟）触发 L1 提取。**先不做 dedupe**，全部按 new 插入——先跑通再变好。
3. **第 3 天**：L2 聚合（全量重写版）+ L3 画像（冷启动一次）。
4. **第 4 天**：读取侧两件事——`on_session_start` 注入 L3+L2 目录；给主 Agent 注册 `atomic_search` 工具并在 system prompt 里教它用。
5. **第 5 天**：提取器升级成 mini-ReAct（加 R4 检索旧便签 + dedupe/supersede）+ memory_ops 日志表。
6. **之后**：向量检索（sqlite-vec）、skill buffer、L1 的 merge 策略、多用户隔离……按需加。

验证方法和小王一样：第一天告诉 Agent"我喜欢改配置前先备份"，第二天开新会话看它的 `atomic_search` 会不会自己找出这条便签。
