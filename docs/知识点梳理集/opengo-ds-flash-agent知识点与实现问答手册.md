# huaxi-data-agent 知识点 × 实现 问答手册

> 项目：huaxi-data-agent（华西智能问数 / 业务办理 Agent）
> 生成日期：2026-12-02
> 说明：每条 = **一句话答案 → 知识点 → 本项目怎么做的 → 代码位置**。按"主链路 → 执行 → 上下文 → 工具 → HITL → 多 Agent → 记忆 → 观测 → 评测 → 治理"排序，可以当项目导读用。

---

## 一、主链路与执行内核

### Q1. 用户点"发送"后，请求经过哪些层？

**一句话**：鉴权 → 会话/流注册 → Agent 装配 → ReAct 循环 → 工具执行 → 事件流回传 → 终态落库。

**知识点**：Agent 请求链路和普通 REST 最大的区别是"长连接 + 多事件 + 可中断"。

**本项目**：
1. `HuaxiAuthFilter` 解析 `Bearer token`，查 `system_oauth2_access_token`，把 userId/tenantId 放进 ThreadLocal，30s 本地缓存。
2. `AgentController.stream` 判断四条路径：recovery（续传）/ takeOver（顶替）/ resume（断点恢复）/ 全新执行。
3. 全新执行交给 `DodoAgent`，按 `data-agent.agent.mode` 选 single 或 multi，构建 `ReactAgent`。
4. `ReactAgent` 每次请求 new 一个 `AgentLoopExecutor`，执行 ReAct 循环。
5. 事件流注册进 `InMemoryLiveStreamRegistry`，后台 `connect()` 驱动，HTTP 连接只是订阅者。

**代码**：`backend/data-agent-server/src/main/java/com/llmetor/dataagent/dataagent/controller/AgentController.java:77`、`.../agent/DodoAgent.java:277`、`.../stream/InMemoryLiveStreamRegistry.java:40`

---

### Q2. ReAct 循环具体怎么转？什么时候停？

**一句话**：一轮 LLM → 解析 tool_calls → 执行工具 → 结果回灌 → 下一轮，直到模型不再调工具、轮次耗尽、熔断或人工暂停。

**知识点**：ReAct 的终止条件必须显式设计，不能只依赖模型"自觉收口"。

**本项目**：
- 主循环在 `AgentLoopExecutor.run()`，每轮把当前消息链发给 LLM。
- 终止条件：
  1. 模型返回无 tool_calls → 正常 `COMPLETE`；
  2. 达到 `max-rounds: 50` → 强制 `forceFinal` 生成结论；
  3. `LoopGuard` 触发 `BREAK` → 跳过执行、逼出终态；
  4. 用户中断 / HITL 挂起 → `PAUSED`；
  5. LLM 连续失败超过重试次数 → `ERROR`。
- 子 Agent 轮次单独收紧：`subMaxRounds = min(maxRounds, 35)`，防止子任务无限探索拖垮超时窗口。

**代码**：`backend/mini-agentx-core/src/main/java/com/llmetor/miniagentx/agent/AgentLoopExecutor.java:233`、`.../agent/SubAgentRegistry.java:272`

---

### Q3. 多个工具调用是并行还是串行？结果顺序怎么保证？

**一句话**：默认并行，结果按原始 `tool_call_id` 顺序统一回灌；HITL/写操作类工具强制串行。

**知识点**：并行降延迟，但消息协议要求 `assistant(tool_calls)` 与 `tool` 响应严格对应且有序。

**本项目**：
- `ToolCallExecutor.executeAsync` 用线程池并行执行每个 toolCall。
- 每个工具立即发 `TOOL_START`；等**全部完成**后，按原始顺序统一发 `TOOL_END`，失败也发（`success=false`，错误 JSON 照常回灌）。
- `DEFAULT_SERIAL_TOOLS` 里的工具（审批、提交、填报向导、ask_user_question 等）一轮命中多个时，自动切入串行队列逐个审批并预落盘快照。
- 找不到工具不抛异常，返回结构化错误 JSON，让模型自己纠正。

**代码**：`backend/mini-agentx-core/src/main/java/com/llmetor/miniagentx/agent/ToolCallExecutor.java:24`、`:77`

---

### Q4. LLM 调用失败会怎样？

**一句话**：按配置重试（默认 3 次、间隔 3s），每次失败都推 `ERROR` 事件，耗尽后终止并返回错误。

**知识点**：LLM 失败分"可重试"（网络/限流/5xx）与"不可重试"（参数错误/内容审核），不能一律重试。

**本项目**：
- `DodoAgent` 构建 Agent 时固定 `maxRetries(3)`、`retryIntervalMs` 来自 yml（默认 3000ms）。
- 每次重试都发 `ERROR` 事件，前端能看到"正在重试"。
- 重试耗尽后走 `forceFinal` 或直接 `ERROR + COMPLETE`，不会让流悬挂。

**代码**：`.../agent/DodoAgent.java:539`、`.../agent/AgentLoopExecutor.java`（`retries` 字段）

---

### Q5. 工具执行失败会不会终止循环？

**一句话**：不会。失败结果作为 observation 回灌给模型，由模型决定重写参数、换工具还是放弃。

**知识点**：工具错误是"信息"而不是"异常"；面向 LLM 的错误必须可行动。

**本项目**：
- 工具异常被捕获，包装成错误 JSON（`success=false`），随 `TOOL_END` 回灌。
- `executeSql` 的 SQL 错误会带上"哪张表/哪个字段/哪条规则不满足"，驱动模型重写 SQL（最多 3 次）。
- 业务写工具的错误会区分：401 登录过期、403 无权限、业务 code 非 0、主后端不可达、5xx，各自给不同话术。

**代码**：`.../safety/SqlSafetyGuard.java:37`、`.../action/RestActionClient.java:39`

---

### Q6. 死循环怎么防？

**一句话**：`LoopGuard` 三级熔断：WARN（第 3 次）→ ESCALATE（第 5 次）→ BREAK（第 7 次），只统计"同名 + 同参数"的纯单工具轮。

**知识点**：防循环不能只看"调了几次"，要看"有没有产生新信息"；参数变化是真实进展。

**本项目**：
- 计数规则：仅"该轮全部 tool call 同名"且"参数与上次相同"才累计；混合轮不计数也不重置。
- WARN/ESCALATE 在工具结果末尾追加系统提示；BREAK 跳过执行并注入熔断响应，主循环随即 `forceFinal`。
- 豁免名单 `ignore-tools: executeSql`——合法高频工具不计数。
- 触发背景是真实事故：TodoWrite 死循环、context_reload 穿插后又回到 TodoWrite。

**代码**：`backend/mini-agentx-core/src/main/java/com/llmetor/miniagentx/agent/LoopGuard.java:17`

---

### Q7. 为什么"执行"要和"HTTP 连接"解耦？

**一句话**：用户断开/刷新不应该杀掉正在跑的任务；执行在后台继续，连接只是订阅事件。

**知识点**：Agent 任务是有成本的（token、时间、副作用），连接生命周期不应决定执行生命周期。

**本项目**：
- `InMemoryLiveStreamRegistry.register` 把源流 `replay().connect()`，注册即开始后台执行。
- 前端断开只取消自己的订阅，事件继续进 replay 缓存。
- 流终止时按 `key+value` 摘除，避免"同一会话紧接着开下一轮"时误删新流。
- `withHeartbeat` 每 25s 发 SSE 注释心跳，防网关超时断连。

**代码**：`.../stream/InMemoryLiveStreamRegistry.java:40`、`.../controller/AgentController.java:362`

---

### Q8. 刷新页面/断线后，怎么续上刚才的回答？

**一句话**：每个事件带自增 `seq`（写进 SSE id），前端重连带 `startSeq`，后端从 replay 缓存补发错过的事件，再接实时尾流。

**知识点**：断线续传 = 事件序号 + 可重放缓冲 + 客户端游标；三者缺一不可。

**本项目**：
- `register` 用 `.index((i, evt) -> id = i+1)` 给每个事件编号。
- `attach(conversationId, startSeq)` 用 `skipUntil(id >= startSeq)` 补发。
- 前端刷新后先查 `/agent/stream/status`，有活跃流就带 `recovery=true` 重连。
- 属主校验：非本人流返回 403，无流返回 404。
- 注意：心跳不进入 replay 缓存，避免污染序号。

**代码**：`.../stream/InMemoryLiveStreamRegistry.java:58`、`.../controller/AgentController.java:92`

---

## 二、中断、恢复与顶替

### Q9. "停止"和"暂停"有什么区别？

**一句话**：`stop` 保存快照、可恢复；`takeOver` 打断旧回答、丢弃快照、直接开新执行。

**知识点**：取消（cancel）与暂停（pause）是两种语义，产品行为与状态持久化完全不同。

**本项目**：
- `GET /agent/stop`：调 `DodoAgent.interrupt` → 产生 `agentx_pause_state` 快照 → 推 `PAUSED` → 可后续 resume。
- 新消息顶替：`takeOverActiveStream` 先 interrupt，轮询 ≤3s 等旧流停下，再 `discardInterruptedState` 丢弃快照；半截回答保留在历史里。
- 旧流 3s 内停不下来 → 返回 409，防止同会话并行执行。

**代码**：`.../controller/AgentController.java:279`、`:316` 附近

---

### Q10. 中断快照里存了什么？

**一句话**：消息链、待执行工具、剩余工具、当前轮次、token 计数、中断原因、HITL 决策单 ID。

**知识点**：快照的目标不是"记住答案"，而是"能原地接着跑"，所以必须包含工具级状态。

**本项目**：
- `PauseState` 序列化：`messagesJson`、`pendingToolCalls`、`remainingToolCalls`、`currentRound`、`totalPromptTokens/CompletionTokens`、`reason`、`decisionId`、`sessionId`。
- 存 `agentx_pause_state`（JdbcPauseStateStore），进程重启也能恢复。
- 恢复时先剥离链尾的"中断占位响应"，再按 resume 语义回灌。

**代码**：`backend/mini-agentx-core/src/main/java/com/llmetor/miniagentx/model/PauseState.java`、`.../interrupt/JdbcPauseStateStore.java`

---

### Q11. 恢复执行时，工具是怎么"重放"的？

**一句话**：空 query = 本地真实重放 pending 工具（不重调 LLM）；非空 query = 跳过工具、注入"已跳过"占位，把用户补充语作为新消息继续。

**知识点**：恢复语义要区分"继续执行"与"改变意图"；前者重放，后者重规划。

**本项目**：
- `AgentLoopExecutor.initMessagesFromResume` 判断 `resumeQuery` 是否为空。
- 空：按 `pendingToolCalls` 逐个重新执行，结果回灌，继续循环。
- 非空：给未执行工具填"已跳过"占位，追加 `RESUME_INTERRUPT_USER_PROMPT`（原问题 + 用户补充），让模型重新决策。
- 延迟发现的工具会从历史里恢复可调用态，避免 resume 后"工具消失"。

**代码**：`.../agent/AgentLoopExecutor.java:351`、`:498`

---

### Q12. HITL 挂起后，为什么能"稍后继续"？

**一句话**：工具线程等待超时/停机时抛 `HitlParkException`，内核落快照并推 `PAUSED`；用户操作决策单后走 `/agent/resume` 重放。

**知识点**：长等待不能霸占线程；把"等待"变成"可持久化的中断点"。

**本项目**：
- 必选卡在线等 1800s；超时抛 `HitlParkException(decisionId)`。
- `ToolCallExecutor` 的 `PreParkHook` 在进入阻塞前先落盘，保证"先持久化再等待"。
- `ParkCallback` 截断同批次后续工具，立即优雅收尾。
- 用户点击卡片 → `POST /api/hitl/decisions/{id}/decide` → 决策单状态变更 → 下次 `/agent/resume` 重放工具。

**代码**：`.../interrupt/HitlParkException.java:6`、`.../agent/ToolCallExecutor.java` 的 `PreParkHook/ParkCallback`

---

## 三、上下文工程

### Q13. 上下文什么时候触发压缩？

**一句话**：消息数 ≥100 或估算 token ≥90000 时进入压缩链；最近 50 条永远保护。

**知识点**：压缩要有"触发阈值 + 保护区 + 策略优先级"，否则容易压坏当前任务。

**本项目**：
- `ContextPolicy` 默认值：`lastKeep=50`、`msgThreshold=100`、`tokenThreshold=90000`。
- 策略按 L1 → L2 → L4 顺序尝试，先触发者赢。
- 当前轮/最近消息不参与压缩，保证连续性。

**代码**：`backend/mini-agentx-core/src/main/java/com/llmetor/miniagentx/context/ContextPolicy.java:4`、`.../ContextCompactor.java:86`

---

### Q14. L1/L2/L4 分别压什么？

**一句话**：L1 压"连续工具消息段"，L2 压"单条超大消息"，L4 压"完整历史轮次"（LLM 摘要）。

**知识点**：按"结构"压缩比按"长度"压缩更安全；不同结构用不同策略。

**本项目**：

| 策略 | 触发条件 | 做法 |
|---|---|---|
| L1 | 连续工具消息 ≥6 条且段 ≥5000 token | 整段替换为"工具名 + args 前 100 字 + 结果预览 + uuid 取回指引" |
| L2 | 历史区单条 >2000 token | 原文 offload，原地替换为预览 + uuid |
| L4 | 完整轮次段（user → 无工具 assistant） | 调 LLM 生成轮次摘要，最多 3 轮 |

- 协议安全：L1 移除工具段时把前导 `assistant(tool_calls)` 一并带走，避免孤儿 tool 消息。
- L2 对 tool 消息只做内容替换，不改结构。

**代码**：`.../ContextCompactor.java:109`（L1）、`:212`（L2）、`:289`（L4）

---

### Q15. offload 之后，模型怎么把原文取回来？

**一句话**：原文按 uuid 存进 `agentx_session.offload_context`，模型调 `context_reload(uuid)` 按需取回。

**知识点**：压缩的可逆性决定"信息不丢"；offload 是"移出上下文"，不是"删除"。

**本项目**：
- `AgentxSessionStore` 实现 `OffloadStore`，把 offload 原文按 uuid 存成会话状态键。
- `ContextReloadTool` 注册进常驻工具，模型看到替换文本里的 uuid 就能取回。
- 取回是"按需"的：不取回就只占一行摘要，取回才付 token。

**代码**：`.../memory/AgentxSessionStore.java:21`、`.../context/ContextReloadTool.java`

---

### Q16. 工具太多、首轮 prompt 放不下怎么办？

**一句话**：三层装配——常驻层、延迟层、条件层；延迟层靠 `tool_search` 按需发现。

**知识点**：工具描述本身占 token；工具越多，选择越难。分层是"上下文预算"与"选择质量"的双重优化。

**本项目**：
- 常驻层：`lookupGlossary`、`todoWrite`、HITL 卡工具（每请求必带）。
- 延迟层：SQL 六工具 + 全部业务动作工具，进 `DeferredToolRegistry`，由 `tool_search` 发现（单次最多返回 8 个）。
- 条件层：SkillsTool（有启用技能）、analyzeFile（会话有文件）、MCP 联网工具（开联网）。
- multi 模式下子 Agent 改为"工具常驻直发"，省掉首轮 tool_search，同时防跨业务串台。

**代码**：`.../config/DataAgentToolsConfig.java:29`、`.../agent/DodoAgent.java:613`

---

### Q17. 系统提示词是由哪些部分拼起来的？

**一句话**：基础提示词（外置 md）+ 用户上下文 + 会话文件 + 长期记忆 + 当前 HITL 状态 + 技能指令，动态段放末尾。

**知识点**：静态规则与动态上下文分离；关键指令放末尾利用近因效应。

**本项目**：
- `SystemPrompt` 从 `classpath:prompts/system-prompt.md` 加载，改提示词不用改 Java。
- 动态追加顺序：用户上下文（角色/部门/数据范围）→ 会话文件段 → 记忆段 → 活动填报表单/审核工作台状态 → 斜杠技能优先加载指令。
- 子 Agent 的提示词 = 角色说明 + 动态加载的 SKILL.md 正文 + 用户上下文 + 记忆 + 文件段。
- 子 Agent 明确写"工具已直发，禁止调用 tool_search"。

**代码**：`.../prompt/SystemPrompt.java:13`、`.../prompt/UserContextBuilder.java:17`、`.../agent/SubAgentRegistry.java:315`

---

## 四、工具设计与 SQL 安全

### Q18. 为什么 SQL 能力要拆成六个工具？

**一句话**：`listTables / describeTables / validateSql / executeSql / calculate / currentTime` 各司其职，让模型"先看再写、先验再跑"。

**知识点**：工具粒度应匹配"决策步骤"，而不是匹配"底层 API"。

**本项目**：
- `listTables` 给表名 + 注释 + 关联表；`describeTables` 给字段/类型/示例值/外键。
- `validateSql` 只做静态校验，不执行；`executeSql` 才走完整六步。
- `calculate` 用 exp4j 做数学表达式，避免模型心算。
- `currentTime` 提供统一时间基准，避免模型编日期。
- 这六个工具在 single 模式属于延迟层，在 multi 模式属于问数子 Agent 常驻层。

**代码**：`backend/data-agent-server/src/main/java/com/llmetor/dataagent/dataagent/tools/`

---

### Q19. `executeSql` 的安全链路有几步？

**一句话**：六步固定顺序：静态校验 → 行级权限改写 → EXPLAIN 预检 → 只读执行 → 敏感脱敏 → 格式化回灌。

**知识点**：SQL 安全要"AST 校验 + 权限改写 + 执行层限制"三层，单靠正则或提示词都不够。

**本项目**：
1. `SqlSafetyGuard`：仅 SELECT/WITH、禁多语句、禁危险函数、JOIN ≤3、LIMIT 治理。
2. `DataScopeRewriter`：按用户数据范围注入 WHERE/ON。
3. `ExplainPrecheckService`：EXPLAIN FORMAT JSON，超时或预估行数过大拦截（fail-open）。
4. `ReadOnlyQueryRunner`：只读连接，30s 超时。
5. `SensitiveFilter`：敏感字段脱敏。
6. 格式化成 markdown 表格 + 行数提示回灌 LLM。

**代码**：`.../tools/ExecuteSqlTool.java:29`、`.../safety/SqlSafetyGuard.java:37`

---

### Q20. 行级数据权限怎么注入 SQL？

**一句话**：用 JSqlParser 遍历 AST，按表分派规则，把权限条件 AND 进 WHERE 或 LEFT JOIN 的 ON。

**知识点**：数据权限必须落在 SQL 层，不能靠提示词"请只查自己的数据"。

**本项目**：
- `doc_project`：`dept_id IN (部门并集) OR creator = 本人`，并**无条件追加草稿可见性**（草稿仅创建者可见）。
- 23 张 `project_id` 台账表：`project_id IN (SELECT id FROM doc_project WHERE 权限条件)`。
- `doc_warning`：部门 + 负责人；`doc_warning_event`：经 warning 子查询。
- 权限并集为空 → `1=0`，fail-closed。
- 数据范围来源：用户 → 角色 → `data_scope`（1~6 档）→ 部门树展开 + 兼职部门 + 自定义部门。

**代码**：`.../permission/DataScopeRewriter.java:40`、`.../permission/YudaoDataScopeRule.java:15`、`.../permission/DataScopeResolver.java:33`

---

### Q21. 权限改写最容易踩哪些坑？

**一句话**：OR 优先级、LEFT JOIN 语义、子查询/UNION/CTE 递归、空权限集、fail-closed 边界。

**知识点**：SQL 改写是"结构化编辑"，任何括号/位置错误都可能造成越权或漏数据。

**本项目**：
- 原 WHERE/ON 条件先包 `Parenthesis` 再 AND，防止原条件顶层 OR 把权限条件"缩进"成单分支。
- LEFT JOIN 右表的权限条件必须进 `ON`，进 WHERE 会把 NULL 扩展行过滤掉，LEFT 退化成 INNER。
- USING 写法无法携带条件、无 ON 的 LEFT JOIN 直接拒绝。
- 递归处理 PlainSelect / JOIN / 子查询 / UNION 分支 / WITH。
- 改写意外异常回落 SELF 重试（最小权限），SELF 再失败才拒绝。

**代码**：`.../permission/DataScopeRewriter.java:40`（类注释写得很细）

---

### Q22. 写操作怎么防重复提交、防篡改？

**一句话**：两段式确认令牌：首轮只出计划、签一次性 token（绑定 userId + action + payload 哈希，300s），二轮带 token 才真正执行。

**知识点**：高危写操作要"先预览、后确认、可审计、不可重放"。

**本项目**：
- `ApproveTaskTool` 首轮：归属/状态守卫 → 计算流程分支 → 签发 `ConfirmTokenService` 令牌 → 计划入 `ReviewPlanCache` → 零副作用返回。
- 二轮：重查任务现状（漂移则作废）→ `verifyAndConsume` 一次性消费 → 调主后端 `/admin-api` → 审计。
- 令牌绑定 `userId + action + payload 哈希`，换载荷即失效。
- 写请求（POST/PUT/DELETE）`RestActionClient` **一律不重试**。
- 超时/断流抛 `UnknownOutcomeException` → 拉 `VERIFY_OUTCOME` 核对卡，绝不自动重试。

**代码**：`.../action/review/ApproveTaskTool.java:25`、`.../action/ConfirmTokenService.java`、`.../action/RestActionClient.java:39`

---

### Q23. `userId`、`token` 这些参数为什么不让模型传？

**一句话**：由内核按工具 inputSchema 白名单**强制注入**，模型传什么都无效——防幻觉、防越权、防注入。

**知识点**：可信上下文（身份、租户、凭证）不能进入模型可编辑的参数空间。

**本项目**：
- `ToolCallExecutor` 在调用前按工具 `inputSchema.properties` 注入 `toolParams`：漏填补、乱填盖。
- `DodoAgent.buildToolParams` 从当前请求线程的登录态取 `userId / token / tenantId / conversationId`。
- 工具方法签名里声明同名参数即可接收，模型侧不可见真实值。
- 子 Agent 显式复制父级 `toolParams`，保证凭证继承且不提权。

**代码**：`.../agent/ToolCallExecutor.java:24`、`.../agent/DodoAgent.java:321`、`.../agent/SubAgentTool.java:21`

---

## 五、HITL（人机协同）

### Q24. 哪些操作会触发 HITL？

**一句话**：高危写操作、必答信息收集、结果未知核对、计划确认、填报表单、审核工作台。

**知识点**：HITL 不是"所有操作都问人"，而是按**风险与歧义**分级触发。

**本项目**：
- 写操作：`approveTask / rejectTask / partialApproveLedger / submitLedgerForReview / resubmitLedger`。
- 信息收集：`ask_user_question`（可选澄清 / 必答选择）。
- 结果核对：`UnknownOutcomeException` → `VERIFY_OUTCOME`。
- 计划确认：`confirm_plan`。
- 填报表单：`open_fill_locator / open_fill_form` 向导卡。
- 审核工作台：`open_review_workbench`。

**代码**：`.../hitl/DecisionModels.java:17`、`.../config/DataAgentToolsConfig.java:100`

---

### Q25. 有哪几类 HITL 卡片？

**一句话**：授权、收集、核对、计划确认、填报定位/节点/表单、审核工作台，共 7 类。

**知识点**：不同决策需要不同信息结构；卡片是"结构化决策界面"，不是聊天消息。

**本项目**：

| 类型 | 用途 | 关键交互 |
|---|---|---|
| `PERMISSION` | 写操作授权 | 展示动作、对象、关键参数、影响 |
| `QUESTION` | 信息收集 | 单选/多选/文本，支持默认值与"其他" |
| `VERIFY_OUTCOME` | 写结果未知 | 确认"已成功/未生效/放弃" |
| `PLAN_CONFIRM` | 计划确认 | 展示步骤，确认后执行 |
| `FILL_LOCATOR` | 填报定位 | 项目/阶段/子阶段三步选 |
| `FILL_NODE` / `FILL_FORM` | 节点选择 / 表单填写 | 选节点、AI 预填、暂存 |
| `REVIEW_WORKBENCH` | 审核工作台 | 逐条判定、意见、下级安排 |

**代码**：`.../hitl/DecisionModels.java:17-26`、`frontend/src/components/Hitl*Card.vue`

---

### Q26. 快路径和慢路径怎么选？超时后发生什么？

**一句话**：必选卡在线等 1800s（快路径），超时或停机转挂起（慢路径）；可选澄清只等 60s，超时按默认假设跳过。

**知识点**：同步等待延迟低但占资源；异步挂起省资源但依赖状态持久化。按"是否必须回答"分流。

**本项目**：
- `required=true`：`DecisionAwaitRegistry` 内存 `CompletableFuture` 等待 + 2s DB 轮询兜底；超时抛 `HitlParkException` → 落快照 → `PAUSED`。
- `required=false`：软等待 60s，超时返回"已按默认假设继续"，不阻断会话。
- 服务优雅停机时，`SmartLifecycle` 主动唤醒所有等待线程进入 `PARKED`，保证体面落盘。
- 子 Agent 硬超时 ≥ `max(600s, max(在线等待, 决策有效期) × 2 + 10min)`，防止长 HITL 被强杀。

**代码**：`.../hitl/DecisionAwaitRegistry.java:26`、`.../hitl/HitlProperties.java`、`.../agent/SubAgentRegistry.java:261`

---

### Q27. 决策单的状态机是怎样的？

**一句话**：`PENDING → APPROVED/REJECTED → CONSUMED`，旁路 `EXPIRED / SUPERSEDED / AUTO_APPROVED_BY_GRANT`。

**知识点**：决策单是"一次性资源"，必须有幂等消费、过期、取代三条兜底路径。

**本项目**：
- CAS 乐观锁更新状态；`commandId` 幂等；`ownerUserId` 归属校验；`payloadHash` 防篡改。
- 消费时校验"仍为 APPROVED"才置 `CONSUMED`，重复点击不会重复执行。
- 超时定时 + 按需双路径置 `EXPIRED`。
- 用户发新消息时，旧 PENDING 单置 `SUPERSEDED` 并推 `HITL_WITHDRAWN`。

**代码**：`.../hitl/DecisionService.java:43`、`.../hitl/DecisionModels.java:28`

---

### Q28. 会话级放行（Grant）怎么防滥用？

**一句话**：按 `scopeKey` 精确匹配 + 最大使用次数 20 + 硬超时 2h + 可一键撤销。

**知识点**：免确认必须"范围窄、有配额、会过期、能撤销"，否则一次授权变永久放行。

**本项目**：
- `agentx_decision_grant` 记录 scopeKey、max_uses、used_count、expires_at。
- 命中且未超限时，决策单直接置 `AUTO_APPROVED_BY_GRANT`，不再打扰用户。
- `POST /api/hitl/grants/{grantId}/revoke` 立即撤销。
- 授权按操作类型 + 对象范围生成 scopeKey，不同对象不会互相放行。

**代码**：`.../hitl/DecisionService.java`、`sql/agentx_pg.sql`（`agentx_decision_grant`）

---

### Q29. 为什么需要"核对型 HITL"？

**一句话**：写请求超时/断流时，主平台可能已受理也可能没受理；既不能假设成功，也不能自动重试，只能让人核对。

**知识点**：分布式写操作的"未知结果"是三类结果（成功/失败/未知）中最危险的一类。

**本项目**：
- `RestActionClient` 捕获 ReadTimeout / 504 / 连接重置 / 响应断流，抛 `UnknownOutcomeException`。
- `HitlToolHelper` 统一截获，拉起 `VERIFY_OUTCOME` 卡。
- 用户选择 `CONFIRMED_SUCCEEDED / CONFIRMED_NOT_APPLIED / ABORTED`，分别走不同后续。
- 全程审计，记录请求时间、路径、错误摘要、HTTP 状态。

**代码**：`.../action/UnknownOutcomeException.java:6`、`.../hitl/HitlToolHelper.java:23`

---

### Q30. 用户正在填表/审核时又发新消息，旧卡怎么办？

**一句话**：普通待决单置 `SUPERSEDED` 并撤回；填报表单特殊处理——先探测、允许本轮预填、未命中才取代。

**知识点**：多轮对话与卡片交互会竞争"当前焦点"，需要明确的取代策略。

**本项目**：
- 新消息进来先 `markSupersededExceptFillForm`：除 `FILL_FORM` 外的 PENDING 单全部撤回并推 `HITL_WITHDRAWN`。
- 若存在活跃 `FILL_FORM`，先释放旧 await 线程，并启动"本轮预填监听"。
- 本轮若调用了 `prefill_fill_form`，说明用户是在补充表单，保留表单；否则在 `COMPLETE/PAUSED` 时置 `SUPERSEDED`。
- 避免"旧卡突然复活"和"用户换话题后表单还挂着"。

**代码**：`.../controller/AgentController.java:110`、`.../hitl/DecisionService.java:593`

---

## 六、多 Agent

### Q31. 为什么从单 Agent 演进到多 Agent？

**一句话**：用"上下文隔离 + 工具隔离 + 角色专业化"换更稳的路由和更少的串台。

**知识点**：多 Agent 的第一收益不是"更强"，而是"更可控"；代价是通信成本与调试复杂度。

**本项目**：
- 单 Agent 的问题：30+ 工具全在一个池子里，模型容易选错；提示词越写越长；跨业务串台。
- 拆成 4 个垂类子 Agent：问数、首次填报、审核处理、驳回重提。
- 主路由只负责识别意图 + 委派 + 汇总，工具池极小。
- `data-agent.agent.mode: single / multi` 可一键回滚。

**代码**：`.../agent/DodoAgent.java:417`、`.../agent/SubAgentRegistry.java:33`

---

### Q32. 子 Agent 怎么做到"有状态"、跨轮记得？

**一句话**：每个子 Agent 用 `rootConvId::agentCode` 派生独立会话 ID，消息链独立持久化，同一子会话串行互斥。

**知识点**：多 Agent 的"记忆"不是共享一个大上下文，而是"每个角色有自己的会话历史"。

**本项目**：
- `SubAgentTool` 派生 `subConvId = rootConvId + "::" + agentCode`。
- 子 Agent 的 `sessionStore` 按 `subConvId` 读写，跨轮保留。
- 同一 `subConvId` 加串行锁，避免同轮双调冲突或互相覆盖 `working_messages`。
- 父级只接收子 Agent 的结构化结果，不继承子会话的全部消息。

**代码**：`backend/mini-agentx-core/src/main/java/com/llmetor/miniagentx/agent/SubAgentTool.java:21`

---

### Q33. 子 Agent 的工具和上下文怎么隔离？

**一句话**：物理隔离工具池——每个子 Agent 只拿到自己业务域的工具，提示词也各自独立。

**知识点**：工具隔离比提示词约束更可靠；模型看不到的工具就不会选。

**本项目**：
- `SubAgentToolGroups` 定义四组工具：
  - 问数：lookupGlossary + SQL 六工具 + HITL + TodoWrite；
  - 填报：10 个填报/向导工具；
  - 审核：8 个审核/工作台工具；
  - 驳回重提：4 个任务工具。
- 每组都带 `cancelConfirm + todoWrite + askUserQuestion + confirmPlan`。
- 子 Agent 提示词明确写"你的工具已直发，禁止 tool_search"。
- 父路由只保留委派工具 + 通用卡工具 + 扩展技能。

**代码**：`.../config/DataAgentToolsConfig.java:100`、`.../agent/SubAgentRegistry.java:150`

---

### Q34. 子 Agent 的流式事件怎么透传给前端？

**一句话**：子事件打上 `(agentCode, parentToolCallId)` 实时写父 sink；子终态被拦截，父流终态唯一。

**知识点**：多 Agent 流式协议必须解决"事件归属"与"终态唯一"两个问题。

**本项目**：
- `SubAgentTool` 订阅子 Agent 的 `Flux`，把 `THINKING/TEXT/TOOL_START/TOOL_END` 转发到父 sink。
- 子 `COMPLETE/PAUSED` 不转发，由父 Agent 统一收口。
- 前端按 `agentCode` 渲染子 Agent 卡片/抽屉，按 `parentToolCallId` 挂到对应委派节点下。
- 子 Agent 的轮次、token、耗时单独统计。

**代码**：`.../agent/SubAgentTool.java:21`、`frontend/src/components/SubAgentCard.vue`

---

### Q35. 子 Agent 超时、父中断、子恢复怎么处理？

**一句话**：子超时返回结构化失败 JSON；父中断级联停子；恢复时校验 `parentToolCallId` 匹配才续跑，不匹配丢弃旧快照。

**知识点**：多 Agent 的"生命周期"必须父子联动，否则会出现僵尸任务或"诈尸"。

**本项目**：
- 子 Agent 硬超时：默认 600s，实际按 HITL 窗口放大（`max(600s, max(1800s, 30min) × 2 + 10min)`）。
- 父 `InterruptContext` 被订阅，父停子必停。
- 子快照带 `parentToolCallId`；恢复时匹配才续跑，防止上一轮遗留快照被误用。
- 子任务失败不挂死父循环，返回 JSON 让父 Agent 决定重试/换人/告知用户。

**代码**：`.../agent/SubAgentTool.java:21`、`.../agent/SubAgentRegistry.java:261`

---

### Q36. 多 Agent 的 Trace 怎么串起来？

**一句话**：每张 trace 表加 `agent_code` + `parent_session_id`，监控会话表加 `parent_tool_call_id`，形成父子树。

**知识点**：多 Agent 的可观测性前提是"调用树"，不是平铺日志。

**本项目**：
- `agentx_trace` / `agentx_monitor_session` / `agentx_monitor_trace` 都有 `agent_code`、`parent_session_id`。
- `agentx_monitor_session` 额外有 `parent_tool_call_id`，能精确挂到父级哪次工具调用。
- 监控详情页按树渲染子会话轮次。
- 风险归属也能落到具体子 Agent。

**代码**：`sql/trace-monitor/V08__subagent_trace_hierarchy.sql:6`、`.../monitor/MonitorTraceCollector.java:117`

---

## 七、技能、MCP、模型

### Q37. 技能和工具有什么区别？

**一句话**：工具是"能做什么"，技能是"这类事该怎么做"；技能是程序性知识，工具是原子能力。

**知识点**：把 SOP 写进工具描述会让工具臃肿难更新；技能让流程可独立演进。

**本项目**：
- 4 个业务技能：`data-analysis`、`declarant-fill`、`reviewer-workflow`、`declarant-workflow`。
- 技能正文是 `SKILL.md`（含 frontmatter：名称、描述、触发条件）。
- 垂类技能被"提升"为独立子 Agent，正文动态加载进子 Agent 提示词。
- 扩展技能（如 skill-creator）仍由主路由的 `SkillsTool` 按需加载。

**代码**：`backend/skills/`、`.../skill/SkillManager.java:22`

---

### Q38. `SKILL.md` 是怎么被加载和生效的？

**一句话**：DB 管元数据与启停，文件系统存正文；每请求实时查启用目录，停用立即生效。

**知识点**：技能需要"版本化 + 热更新 + 可启停"，不能编译进代码。

**本项目**：
- `SkillManager` 启动时建表、同步内置目录到 DB。
- 来源三种：`builtin`（仓库目录）、`upload`（zip）、`manual`（管理界面）。
- `getEnabledSkillDirs()` 每请求实时查，停用后下一轮立即不加载。
- 上传时校验 zip → 解压 → 定位 SKILL.md → 提取 frontmatter → 存内容 → DB upsert。
- 斜杠命令指定技能时，主路由只装该技能并追加"优先加载"指令；若映射到子 Agent，则强制委派。

**代码**：`.../skill/SkillManager.java:22`、`.../agent/SubAgentRegistry.java:56`

---

### Q39. MCP 工具怎么接入？`ALWAYS` 和 `ONLINE_TOGGLE` 有什么区别？

**一句话**：DB 管服务配置，启动/变更时连通并缓存工具；`ALWAYS` 常驻，`ONLINE_TOGGLE` 只在用户开联网时注入。

**知识点**：MCP 是"外部工具接入协议"，核心工程问题是生命周期、工具发现、名称冲突与信任边界。

**本项目**：
- `McpServerManager` 管 CRUD 与连通；`McpClientRegistry` 存"已连通客户端 + 工具回调"，`version` 递增。
- `DodoAgent` 每请求比对 `version`，变更后重建延迟层目录与联网工具清单——下一轮热生效。
- `ALWAYS` 型进延迟层（`tool_search` 发现）；`ONLINE_TOGGLE` 型在 `online=true` 时常驻注入。
- 停用/失败/删除即移除并关闭客户端。
- 运行中的会话用旧清单跑完，不做插拔。

**代码**：`.../mcp/McpClientRegistry.java:12`、`.../agent/DodoAgent.java:244`

---

### Q40. 多模型怎么管理？请求级切换怎么实现？

**一句话**：`agentx_chat_model` 存配置，`ChatModelManager` 按 code 解析并缓存实例；配置变更清缓存，下一请求热生效。

**知识点**：模型选择应该是"配置 + 评测"驱动，而不是写死在代码里。

**本项目**：
- 实例按 `code + 配置指纹` 惰性构建并缓存，编辑后自动换键重建。
- 请求没传 code / code 失效 → 回退默认模型（`is_default=1` 唯一）。
- 库空 → 回退 yml 兜底的 Spring AI `ChatModel` bean。
- 默认模型不变式：有且仅有一行 `is_default=1`；删除/停用时自动移交。
- 支持每模型配置 `temperature`、超时、`completions_path`、`thinking_off_param`。

**代码**：`.../model/ChatModelManager.java:22`

---

### Q41. "关闭深度思考"是怎么实现的？

**一句话**：每个模型可配 `thinking_off_param`，请求显式 `thinking=false` 时把该参数注入 `extra_body`。

**知识点**：不同厂商关闭思考的参数不同（Qwen 是 `enable_thinking`，GLM 是 `thinking.type`），必须按模型配置化。

**本项目**：
- `agentx_chat_model.thinking_off_param` 存 JSON 字符串。
- `DodoAgent.resolveThinkingOffParam` 按实际生效模型行取值。
- 内核每轮 LLM 调用把该参数注入 `extra_body`；null 表示走模型默认。
- 思考回流形态也有配置：`REASONING_CONTENT` / `THINK_TAG` / `DISABLED`。

**代码**：`.../agent/DodoAgent.java:501`、`application.yml` 的 `thinking-mode`

---

## 八、长期记忆

### Q42. 长期记忆分几层？每层存什么？

**一句话**：L0 原话 → L1 原子便签 → L2 场景档案 → L3 用户画像，越往上越抽象、越省 token。

**知识点**：记忆分层是"保真度 / 成本 / 抽象度"的权衡。

**本项目**：
- L0：`agentx_session.original_messages`，完整历史原话。
- L1：`agentx_mem_atom`，抽取的事实/偏好便签，可向量 + 关键词检索。
- L2：`agentx_mem_scene`，按主题聚合的场景档案。
- L3：`agentx_mem_persona`，稳定的用户画像，开机注入。
- 另有 `agentx_mem_checkpoint`（蒸馏游标）、`agentx_mem_setting`（开关）、`agentx_mem_op_log`（操作日志）。

**代码**：`backend/data-agent-memory/src/main/java/com/llmetor/dataagent/memory/spi/LongTermMemoryPort.java:9`、`sql/memory/V09__long_term_memory.sql`

---

### Q43. 记忆什么时候写？写之前怎么过滤？

**一句话**：对话终态异步投递，后台蒸馏管线按"抽取 → 冲突决策 → 质量过滤 → 聚合 → 画像重写"处理；空闲会话有兜底扫描。

**知识点**：记忆写入必须异步、可降级、有质量门槛，否则会污染长期记忆。

**本项目**：
- `MemoryCaptureCollector` 在会话终态投递 `TurnRecord`。
- `MemoryDistillPipeline`：L0 游标读取 → L1 两阶段冲突四决策 → L2 红橙黄场景聚合 → L3 画像重写。
- `MemoryQualityFilter` 过滤低质量/重复内容。
- `MemorySweepJob` 每 2 分钟扫"有待蒸馏但用户已离开"的会话，防止只聊 1~2 轮就丢记忆。
- 写失败自吞异常，不阻断主对话。

**代码**：`.../adapter/pgnative/MemoryDistillPipeline.java:39`、`.../adapter/pgnative/MemorySweepJob.java:14`

---

### Q44. 记忆什么时候读？怎么防止污染上下文？

**一句话**：开机只注入 L3 画像 + L2 场景目录；具体记忆按需检索（向量 + 关键词 RRF），默认不全量塞上下文。

**知识点**：记忆是"工具"，不是"常驻上下文"；按需检索比全量注入更稳。

**本项目**：
- `loadBootstrap`：加载用户画像 + 场景目录摘要，进系统提示词。
- `searchAtoms`：向量 + 关键词 RRF 混合检索，TopK。
- `readScene`：按场景名读正文。
- `searchHistory`：回溯 L0 原话。
- 记忆工具 `memory_search / memory_read_scene / memory_search_history` 由 Agent 按需调用。
- 子 Agent 也有记忆工具，提示词明确"未知简称/习惯先查记忆再执行"。

**代码**：`.../memory/tools/`、`.../hook/MemoryPromptContributor.java`

---

### Q45. 用户怎么"忘记"？权限降级怎么办？

**一句话**：`clearUserMemory` 一键清空该用户全部长期记忆；权限降级/关闭时同步清场。

**知识点**：记忆系统必须支持"被遗忘权"与租户隔离，否则是合规风险。

**本项目**：
- `LongTermMemoryPort.clearUserMemory(tenantId, userId)` 返回 `ClearReport`。
- 前端"记忆中心"可查看/清除。
- 记忆按 `tenantId + userId` 严格 scope 隔离，召回不跨用户。
- 全局/用户级热开关可随时关闭，关闭后退化为 `NoopLongTermMemory`。

**代码**：`.../memory/spi/LongTermMemoryPort.java:9`、`.../memory/MemoryController.java`

---

## 九、可观测性与监控

### Q46. Trace 为什么拆成"瘦表 + payload 表"？

**一句话**：列表/聚合只需要索引字段，大字段（全量消息、输出、思考）拆到 payload 表按需加载，控制存储与查询成本。

**知识点**：Trace 数据量随轮次线性增长，大字段是存储和查询的主要成本。

**本项目**：
- `agentx_trace` 瘦表：session、round、耗时、token、成功与否、`round_type`、`tool_names`、`input_chars`、`agent_code`、`parent_session_id`。
- `agentx_trace_payload`：input/output/think 大字段，一对一。
- 双写同事务；迁移期 `WRITE_LEGACY_BIG_COLUMNS=true` 兼容旧读侧，稳定后停写旧列。
- 分析列在写入时提取，避免查询时解析大 JSON。

**代码**：`backend/mini-agentx-core/src/main/java/com/llmetor/miniagentx/trace/TraceManager.java:19`

---

### Q47. 监控中心为什么又建了一套自有表？

**一句话**：旧 trace 表是"轮次审计"，监控需要"窗口/提问/轮次"三层聚合视图和可检索字段，所以双轨写入。

**知识点**：审计模型与分析模型的目标不同；不要为了分析去改审计表结构。

**本项目**：
- `TraceCollector` SPI 抽象采集；`CompositeTraceCollector` 组合双写。
- 旧轨 `TraceManager` 写 `agentx_trace`；新轨 `MonitorTraceCollector` 写 `agentx_monitor_conversation/session/trace`。
- 新表支持窗口聚合、提问检索、子 Agent 归属、风险关联。
- 采集失败仅 warn + 失败计数，不阻断主流程。

**代码**：`.../monitor/MonitorTraceCollector.java:30`、`.../trace/CompositeTraceCollector.java`

---

### Q48. 异常检测规则怎么工作？为什么用异步队列？

**一句话**：会话终态后投递异步检测，规则从 DB 读开关/阈值，命中写 `agentx_monitor_risk`；队列满则丢弃，由定时扫描兜底。

**知识点**：检测是"旁路能力"，不能影响主链路；异步 + 有界队列 + 兜底扫描是标准组合。

**本项目**：
- `DetectDispatcher`：单线程池 + 有界队列 200，队列满直接丢弃并 warn。
- `DetectSweepJob` 每 5 分钟扫"终态但未检测"的会话兜底。
- 规则分四类：工具规则 7 条、ReAct 规则、技能规则、答案规则。
- `AnomalyDetectService` 一次提问一次检测：读 session + trace → 惰性取 payload → 逐条 eval → `RiskStore.replace` 幂等落库。
- `data-agent.monitor.detect.enabled` 是进程级熔断。

**代码**：`.../monitor/detect/DetectDispatcher.java:15`、`.../monitor/detect/AnomalyDetectService.java:19`、`.../monitor/detect/ToolRules.java:18`

---

### Q49. AI 诊断报告的生成方式是什么？

**一句话**：复用 ReAct Agent + Trace 查询工具，对某次提问/会话做"检索证据 → 归因 → 输出 markdown 报告"，流式推给前端。

**知识点**：AI 诊断不是"让模型看一堆日志瞎猜"，而是"给模型一套查询工具 + 固定报告骨架"。

**本项目**：
- `MonitorDiagnoseService` 构建 `ReactAgent`，挂 `TraceQueryTools`（检索提问/全貌/单轮/首现）。
- 构造不传 dataSource（不落会话）、`enableTrace=false`（不污染被测记录）、`temperature=0`。
- SSE 三类事件：`thinking / tool_call / stage`，报告正文增量推送。
- 报告落 `agentx_monitor_report`，归因/置信度/影响轮正则提取进 `metrics_json`。
- 模板可配：v2 七段骨架，效果不佳可回退 v1 四段。

**代码**：`.../monitor/MonitorDiagnoseService.java:33`、`.../monitor/prompt/MonitorDiagnosePrompts.java`

---

### Q50. 监控和主流程怎么解耦？写失败会影响回答吗？

**一句话**：不会。采集、检测、诊断全部自吞异常 + 独立小事务 + 异步队列，失败只 warn/计数。

**知识点**：旁路系统必须"可失败"，不能把可观测性变成可用性风险。

**本项目**：
- `MonitorTraceCollector` 所有方法自吞异常，失败计数进 `agentx_monitor_metric`。
- `DetectDispatcher` 队列满丢弃，SweepJob 兜底。
- 诊断是独立流，不写被测会话。
- Trace 写入用 `REQUIRES_NEW` 独立事务，失败不影响业务事务。

**代码**：`.../monitor/MonitorTraceCollector.java:30`、`.../monitor/detect/DetectDispatcher.java:15`

---

## 十、评测

### Q51. 评测为什么用 LLM-as-Judge？

**一句话**：Agent 输出是开放文本，没有唯一答案；用 rubric + 参考答案让裁判模型打分，是成本与覆盖面的折中。

**知识点**：Judge 是"可扩展的近似评估"，不能替代关键场景的人工验收。

**本项目**：
- `AgentEvalJudgeService`：裸模型、无工具、`temperature=0`、单次 `call`，只比对"问题 / 标准答案 / Agent 报告"。
- 四维度档位分，加权总分与通过判定由**程序**计算（正确性 ≥3 记通过）。
- 报告超 8000 字截断；结构化输出缺失自动重试 1 次。

**代码**：`.../eval/AgentEvalJudgeService.java:22`

---

### Q52. 怎么保证评测可复现？

**一句话**：固定数据集、固定模型、`temperature=0`、固定 rubric、报告落文件可追溯。

**知识点**：评测的可复现性取决于"输入、模型、参数、判分规则"四件事都固定。

**本项目**：
- 数据集：`scripts/agent/dataset.jsonl`，按简/中/难分层。
- 裁判/诊断模型可配，temperature 固定 0。
- 报告目录 `scripts/agent/report/`，文件名白名单防路径穿越。
- 错误诊断单独出报告，便于归因。

**代码**：`.../eval/EvalReportService.java:16`、`.../eval/AgentDiagnoseService.java`

---

### Q53. BIRD 评测和本地评测有什么区别？

**一句话**：本地评测是"业务题 + 标准答案 + LLM Judge"；BIRD 是外部基准，按题直开 SQLite，用 Execution Accuracy 判分。

**知识点**：外部基准测的是"SQL 能力上限"，本地评测测的是"业务落地效果"，两者互补。

**本项目**：
- `BirdEvalService` 每题打开对应 SQLite 库，给 Agent `listTables / describeTables / verifySql` 工具。
- 限制 `max-rounds`（默认 50），最终比对执行结果（EX）。
- 数据集与业务库隔离，避免污染。
- 本地评测则跑真实业务库（带权限），更接近线上。

**代码**：`.../eval/bird/BirdEvalService.java`、`.../eval/bird/sqlite/SqliteQueryExecutor.java`

---

## 十一、文件与多模态

### Q54. 文件上传后经历什么？

**一句话**：UUID + 落 MinIO + 状态 PROCESSING → 按类型路由（文本 Tika 解析 / 图片延迟识别 / 其他只存元数据）→ 大文本切分向量化 → 状态回填。

**知识点**：文件处理要"按类型分流 + 失败可降级"，不能因为解析失败阻断问答。

**本项目**：
- `FileManageService`：启动建表 → 上传 → MinIO（objectName 带 UUID）→ 类型路由。
- 文本类：Tika 解析，全文 ≥10000 字 → 切分 + 向量化（`embed=1`）；小文件只存截断文本。
- 图片：只落存储，延迟到 `analyzeFile` 按需多模态，结果懒写回 `extracted_text`。
- 文件与会话两阶段关联：上传时 link 会话，执行结束按轮补 link session。
- 向量化失败回退 `embed=0`，不阻断上传。

**代码**：`.../file/FileManageService.java:27`

---

### Q55. 大文件为什么切分向量化？小文件为什么不用？

**一句话**：大文件塞不进上下文，需要 RAG 按需检索；小文件直接全文注入更简单、更准。

**知识点**：RAG 不是默认选项；"能全文放进上下文"时，全文比检索更可靠。

**本项目**：
- 阈值 `large-file-threshold: 10000` 字符。
- 大文件：切分 → pgvector（1024 维、COSINE、HNSW）→ 检索时 4 变体（压缩 + 3 扩展）→ 去重合并 TopK。
- 小文件：`extracted_text` 截断 20000 字直接进提示词。
- 检索失败/向量库不可用 → 返回空列表，主流程不阻断。

**代码**：`.../file/EmbeddingService.java:28`

---

## 十二、安全、降级与工程治理

### Q56. 认证为什么不用 Sa-Token，而是自己写 Filter？

**一句话**：要和华西 yudao 的 token 协议完全对齐，做到"华西签发的 token 天然可被本服务校验"，为将来 SSO 零开发铺路。

**知识点**：认证方案的选择取决于"生态兼容"而不是"库是否流行"。

**本项目**：
- `HuaxiAuthFilter` 读 `Authorization: Bearer`，查 `system_oauth2_access_token`（未删除、未过期）。
- userId/tenantId 放 `HuaxiAuthContext`（ThreadLocal），token→userId 本地缓存 30s。
- 白名单对齐原契约：登录、根路径、静态资源、评测端点。
- 前端 `localStorage['ACCESS_TOKEN']` 与华西同 key，将来跳转无需改造。

**代码**：`.../auth/HuaxiAuthFilter.java:6`

---

### Q57. 项目里哪些地方体现了 fail-closed？

**一句话**：权限解析失败回落 SELF、权限并集为空 `1=0`、SQL 解析失败拒绝、结构上无法注入权限条件拒绝。

**知识点**：安全相关失败必须"少给数据/拒绝执行"，而不是"放行"。

**本项目**：
- `DataScopeResolver`：用户不存在/无角色 → SELF 最小权限。
- `YudaoDataScopeRule`：权限并集为空 → `1=0` 恒假。
- `SqlSafetyGuard`：AST 解析失败 → 拒绝。
- `DataScopeRewriter`：无 ON 的 LEFT JOIN、USING 无法携带条件 → `RewriteException` 拒绝。
- 改写意外异常 → 回落 SELF 重试；SELF 再失败才拒绝。

**代码**：`.../permission/DataScopeResolver.java:33`、`.../safety/SqlSafetyGuard.java:37`

---

### Q58. 哪些地方做了"降级不阻断"？

**一句话**：Trace 写失败、检测队列满、记忆失败、RAG 不可用、可选澄清超时、MCP 不可用、子 Agent 超时——全部降级而非抛错。

**知识点**：可用性设计要区分"核心路径"与"增强路径"；增强路径失败不应拖垮核心。

**本项目**：

| 场景 | 降级行为 |
|---|---|
| Trace 写失败 | warn + 失败计数，回答照常 |
| 检测队列满 | 丢弃，SweepJob 5 分钟后兜底 |
| 记忆蒸馏失败 | 自吞异常，下次 Sweep 再试 |
| pgvector 不可用 | `embed=0`，RAG 返回空 |
| 可选澄清超时 | 按默认假设继续 |
| MCP 连不上 | 工具不注入，其他能力照常 |
| 子 Agent 超时 | 返回结构化失败 JSON，父循环不挂死 |
| 主后端不可达 | 读能力不受影响，写操作给降级话术 |

**代码**：散落在各服务的 `try/catch + warn`，典型见 `MonitorTraceCollector.java:30`、`EmbeddingService.java:28`

---

### Q59. 当前项目有哪些技术债/风险点？

**一句话**：双模并存、文档滞后、配置残留、工作区未收敛、上游同步冲突区多。

**知识点**：架构演进中"能回滚"和"能收敛"同样重要；长期双轨会变成维护负担。

**本项目**：
1. `single / multi` 两套装配逻辑并存，提示词、工具分组、超时策略两处维护。
2. README 只写到 M-H5，后续多 Agent/HITL/监控/记忆未回写。
3. `application.yml` 仍保留整段 `sa-token` 配置（依赖已删）；`DataAgentApplication` 的 `@MapperScan` 仍引用已删除的 `sys.mapper`。
4. 当前 `hitl` 分支有 46 个文件、约 2800 行未提交改动。
5. `UPSTREAM.md` 的永久冲突区已积累 12 项，上游 patch 同步成本高。
6. 部分注释与配置不一致（如 `AskUserQuestionTool` 注释写 60s，实际必选卡 1800s）。
7. 评测端点仍在鉴权白名单，生产需网关屏蔽。

**代码**：`UPSTREAM.md`、`README.md`、`application.yml`、`DataAgentApplication.java:14`

---

### Q60. 这个项目最值得学的设计是什么？

**一句话**：把"不确定的模型"关进"确定的工程外壳"里——内核稳定、业务可插拔、每步可观测、危险可回滚。

**知识点**：Agent 工程的成熟度，不看 prompt 写得多花，看"失败时系统是否仍然可控"。

**本项目体现**：
1. **内核/业务分离**：`mini-agentx-core` 只管循环/上下文/中断/Trace，业务在 `data-agent-server`。
2. **SPI 抽象**：`TraceCollector`、`LongTermMemoryPort`、`PermissionRule`、`SkillContentStore` 都可替换。
3. **多层防线**：SQL AST + 行级权限 + EXPLAIN + 只读执行 + 脱敏。
4. **HITL 分级**：低风险自动、高风险确认、未知结果核对。
5. **可回滚**：single/multi 开关、HITL 灰度、检测总开关、诊断模板版本可切。
6. **可观测**：双轨 Trace + 规则检测 + AI 诊断 + 评测闭环。
7. **降级文化**：旁路能力失败不阻断主流程。

---

## 附：推荐阅读顺序（按链路，不走弯路）

1. `AgentController` → `InMemoryLiveStreamRegistry`：搞懂请求与流。
2. `DodoAgent` → `ReactAgent` → `AgentLoopExecutor`：搞懂循环与终止。
3. `ToolCallExecutor` → `LoopGuard` → `DataAgentToolsConfig`：搞懂工具并行、熔断、分层。
4. `ContextCompactor` → `ContextPolicy` → `AgentxSessionStore`：搞懂压缩与持久化。
5. `DecisionService` → `DecisionAwaitRegistry` → `HitlToolHelper`：搞懂 HITL 快慢路径。
6. `SubAgentTool` → `SubAgentRegistry`：搞懂多 Agent 隔离与委派。
7. `ExecuteSqlTool` → `SqlSafetyGuard` → `DataScopeRewriter`：搞懂 SQL 安全与权限。
8. `MonitorTraceCollector` → `AnomalyDetectService` → `MonitorDiagnoseService`：搞懂可观测。
9. `MemoryDistillPipeline` → `PgNativeLongTermMemory`：搞懂记忆。
10. `AgentEvalJudgeService` → `BirdEvalService`：搞懂评测。
