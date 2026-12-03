# 填报 Agent 未按 SOP 执行导致耗时与 Token 暴涨问题排查

> **归档日期**：2026-11-30  
> **事故发生时间**：2026-11-27 17:22 ~ 17:55  
> **复现会话 ID**：`dodo_conv_9c94d023-baf7-47cf-9982-57d677c2cf87`（根 Session：`1883002751050317825`）  
> **用户原问题**：`我想填报资料、但是我不知道要填哪些？帮我梳理下`  
> **涉及模块**：`RouterAgent`（主路由）、`declarant-fill`（资料填报专员）、`SubAgentTool`（多 Agent 内核）

---

## 一、问题现象与成本统计

用户提问「我想填报资料、但是我不知道要填哪些？帮我梳理下」，主路由正确委派给了 `call_declarant_fill`（资料填报专员）。按照 `declarant-fill/SKILL.md` 的 SOP 约定，本应 **1~2 轮内完成**：

1. 调 `listMyDrafts` + `listMyProjects`；
2. 正文输出简洁的草稿/项目进度总览表；
3. 立即调用 `ask_user_question(required=true)` 弹卡让用户挑选 1 个草稿或项目，等待用户决策。

**实际执行情况却完全失控**：填报 Agent 绕过 SOP 弹卡收口，对名下全部 **28 个项目**逐一翻查阶段树与节点清单，叠加内核文本丢失触发二次重跑、深度思考与上下文持续膨胀，导致单次问询连带后续流转累计耗时 **32 分钟**、消耗千万级 Prompt Tokens。

### 关键阶段 Trace 统计（来自 `agentx_monitor_session`）

| 阶段 / Session ID | Agent | 状态 | 轮数 | Prompt Tokens | Completion Tokens | 耗时 | 异常行为 |
|---|---|---|---:|---:|---:|---:|---|
| `1883002751050317825`（根） | `router` | completed | 16 | 591,186 | 22,694 | 1,926.5s | 首跳过度扩写 task；后续连续委派 7 次子 Agent |
| `1883002754656370695`（第 1 次） | `declarant-fill` | completed | 10 | 607,424 | 41,510 | 189.0s | 放弃 SOP 弹卡，R2~R8 扫遍 28 个项目；R9 报告被清空 |
| `1883002965966454914`（第 2 次） | `declarant-fill` | completed | 8 | 1,152,938 | 67,832 | 219.0s | 因第 1 次报告丢失，被 Router 要求重跑并输出全量清单 |
| `1883003286404989209`（第 3 次） | `declarant-fill` | completed | 14 | 2,896,794 | 67,402 | 255.8s | 带着 18~22 万上下文继续推进 P0-1 |
| `1883003572061208941` | `declarant-workflow` | interrupted | 26 | 4,131,332 | 188,392 | 599.9s | 排查“未知节点”陷入循环直至 600s 超时中断 |
| `1883004204084101640` | `declarant-workflow` | completed | 10 | 529,788 | 38,292 | 153.5s | 降级重试仍查无台账任务 |
| `1883004370249843247` | `data-analysis` | interrupted | 26 | 1,383,580 | 52,124 | 166.4s | 转查库核查“未知节点”跑满 26 轮中断 |
| `1883004574615208587`（第 4 次） | `declarant-fill` | completed | 6 | 1,442,592 | 27,618 | 122.3s | 带着 23~25 万上下文收口 P0-1 |

> 仅针对「梳理要填哪些资料」这一开场动作本身（前两次 `declarant-fill`），就已消耗 **18 轮 LLM、408 秒（近 7 分钟）、176 万 Prompt Tokens + 10.9 万 Completion Tokens**。

---

## 二、异常链路还原

```mermaid
sequenceDiagram
    actor U as 用户
    participant R as RouterAgent (主路由)
    participant F as declarant-fill (资料填报专员)
    participant K as SubAgentTool (内核)
    participant T as 填报业务工具

    U->>R: 我想填报资料、但是我不知道要填哪些？帮我梳理下
    Note over R: R1 过度扩写 task：<br/>要求列出「每个项目下待填报的节点/资料类别、必填、四态汇总」
    R->>F: call_declarant_fill(扩写后的全量普查 task)
    F->>T: R1 并行调 listMyDrafts + listMyProjects
    T-->>F: 返回 5 份草稿 + 28 个项目
    Note over F: R2 思考冲突：<br/>「按 SOP 应弹卡选项目，但用户(task)明确要求梳理每个项目下的节点」
    F->>T: R2~R8 连续 7 轮狂调 listPhaseTree / listFillNodes 扫遍 28/28 项目
    Note over F: R9 输出 17,376 token 完整报告，同轮末尾顺手调 TodoWrite
    F->>K: TEXT(完整报告) + TOOL_END(TodoWrite)
    Note over K: SubAgentTool 收到 TOOL_END 执行 roundText.setLength(0)<br/>整篇 R9 报告被直接清空！
    Note over F: R10 以为报告已输出，只回 435 字收尾句
    K-->>R: 仅返回 R10 的 435 字尾巴（「以上即为完整梳理…」）
    Note over R: R2 以为输出被截断，再次派发 call_declarant_fill 要求完整重述
    R->>F: call_declarant_fill(重述全部项目与草稿清单)
    Note over F: 带着 11万~16万 历史上下文再跑 8 轮（+219s，+115万 prompt tokens）
```

---

## 三、四大核心根因（附代码定位与 Trace 证据）

### 根因 1：Router 主路由“过度扩写”任务，直接覆盖了填报 SOP 第 0/1 步（最核心诱因）

* **代码定位**：
  * `backend/data-agent-server/src/main/java/com/llmetor/dataagent/dataagent/agent/DodoAgent.java`（L77-L93，`ROUTER_SYSTEM_PROMPT`）
* **Trace 证据**：
  * 用户原话：`我想填报资料、但是我不知道要填哪些？帮我梳理下`
  * Router R1 实际发给 `call_declarant_fill` 的 `task`：
    > *「用户（admin，系统管理员/项目文件管理员）表示：想填报资料，但不清楚需要填报哪些。请查询并梳理其当前可填报的资料节点清单，包括：1）我可填报的项目清单（项目名称、编号、当前所处阶段/环节）；2）**每个项目下待填报的节点/资料类别（节点名称、填报状态、是否必填、已填项数/总项数）**；3）按"待填报、填报中（草稿）、已提交待审核、需重新填报（被驳回）"分类汇总，说明哪些是可以立即开始填报的、哪些需要先处理其他环节。请以清晰的清单形式输出，并标明优先级建议。」*
  * `declarant-fill`（`1883002754656370695`）R2 真实 `think` 日志：
    > *「用户有 28 个项目和 5 份草稿。用户想要一个全局的节点清单梳理。这是个大工作量。……**按 SOP，我应该先输出全景表格，然后弹卡让用户选择。但用户明确要求"梳理其当前可填报的资料节点清单"，包括每个项目下的节点。**」*
* **机理分析**：
  * 在子 Agent 的对话视角中，Router 传入的 `task` 是以 **User Message** 角色进入的（且位于上下文最末尾，Recency 权重最高）。
  * 当 Router 擅自把模糊意图扩写成“逐个项目展开阶段树和节点清单”的具体指令时，子 Agent 会将其视为用户的硬性要求，从而压倒 System Prompt 中 `SKILL.md` 第 1 步的弹卡收口流程。

---

### 根因 2：`declarant-fill` SOP 与防翻树护栏存在盲区

* **代码定位**：
  * `backend/skills/declarant-fill/SKILL.md`（L40-L62，第 0 步 / 第 1 步）
  * `backend/data-agent-server/src/main/java/com/llmetor/dataagent/dataagent/agent/SubAgentRegistry.java`（L164-L168）
* **问题分析**：
  * `SKILL.md` 第 0 步仅覆盖了“只说‘我要填报’ → 查草稿/项目 → 从第 1 步走起”，未针对**“不知道填哪些 / 帮我梳理下”**这类宽泛探查意图设定明确的止损规则。
  * `SubAgentRegistry` 中已有的防翻树护栏仅限制了「跨项目全量数量统计（如汇总全部已上报/已通过数量）」，未禁止**「在未选定单个项目前，跨多项目循环调用 `listPhaseTree` / `listFillNodes` 展开明细」**。
  * 面对管理员账号下 28 个项目，子 Agent 缺乏硬性边界，最终在 R2~R8 扫遍全部 28 个项目的阶段树与节点。

---

### 根因 3：`SubAgentTool` 在 `TOOL_END` 时清空 `roundText`，导致整篇报告丢失并触发二次重跑

* **代码定位**：
  * `backend/mini-agentx-core/src/main/java/com/llmetor/miniagentx/agent/SubAgentTool.java`（L229-L235）
  ```java
  if (type == AgentStreamEvent.Type.TEXT && ev.getContent() != null) {
      roundText.append(ev.getContent());
      allText.append(ev.getContent());
  } else if (type == AgentStreamEvent.Type.TOOL_END) {
      // 进入工具回灌后的下一轮前清空临时段，优先保留子 Agent 最后一轮的总结文本
      roundText.setLength(0);
  }
  ```
* **Trace 证据**：
  * `declarant-fill`（`1883002754656370695`）R9 耗时 **58.5s**、产出 **17,376 completion tokens**，在写出完整梳理正文的同时，末尾附带调用了 `TodoWrite`（将 4 项待办全部标为 `completed`）。
  * `TodoWrite` 执行完毕触发 `TOOL_END`，`SubAgentTool` 执行 `roundText.setLength(0)`，将 R9 的整篇正文清空。
  * R10 模型认为前一步已经向用户输出了完整报告，只输出了 435 字的收尾提示（`以上即为完整梳理。需要我现在就开始收口草稿吗？……`）。
  * Router R2 仅收到这 435 字尾巴，在 `think` 中判定 *“The result I see is the tail end of the sub-agent's response... I'm missing the full 梳理”*，于是**再次调用 `call_declarant_fill`** 要求完整重述——直接多花 **219s + 115 万 Prompt Tokens**。

---

### 根因 4：流程型子 Agent 开启深度思考 + 历史上下文膨胀（复利放大）

* **代码定位**：
  * `backend/data-agent-server/src/main/java/com/llmetor/dataagent/dataagent/agent/SubAgentRegistry.java`（L173-L175）
  * `backend/data-agent-server/src/main/resources/application.yml`（L70, L82）
* **问题分析**：
  * `declarant-fill` 沿用了全局 `REASONING_CONTENT` 深度思考配置，确定性的工具调用与状态梳理轮次每轮 `think` 耗时 10~40 秒。
  * 子 Agent 拥有独立跨轮记忆（`rootConvId + "::declarant-fill"`），28 个项目的阶段树与节点清单结果全部堆积在上下文中，而默认上下文压缩阈值高达 `100 条 / 90K tokens`，导致后续每轮 `prompt_tokens` 一路飙升至 **16 万 ~ 25 万**，Prefill 延迟与 Token 账单呈指数级放大。

---

## 四、修复方案与优先级

### P0（立即可改，根治“不走 SOP + 翻倍重跑”）

1. **收紧 Router 的委派透传纪律（防过度扩写）**
   * **文件**：`backend/data-agent-server/src/main/java/com/llmetor/dataagent/dataagent/agent/DodoAgent.java`（`ROUTER_SYSTEM_PROMPT`）
   * **改法**：在「自包含交接」铁律中补充明确约束：
     > 委派 `task` 只忠实转述用户原话意图与实体参数，**严禁替用户擅自扩写或发明细粒度要求（如要求子专员逐个项目展开全部阶段树/节点清单或生成多维汇总表）**；具体交互节奏与分步引导完全交由垂类专员自身 SOP 执行。

2. **补齐 `declarant-fill` 对“梳理/不知道填哪些”的防翻树硬边界**
   * **文件**：
     * `backend/skills/declarant-fill/SKILL.md`（第 0 步 & 第 1 步）
     * `backend/data-agent-server/src/main/java/com/llmetor/dataagent/dataagent/agent/SubAgentRegistry.java`（L164-L168）
   * **改法**：明确约定——无论用户（或上游委派指令）怎么问「不知道要填哪些 / 帮我梳理下 / 看看可填报清单」，只要尚未锁定具体单个项目：
     * **仅允许调用 `listMyDrafts` + `listMyProjects`** 获取草稿与项目总览；
     * 输出精简 Markdown 总览表后，**立即调用 `ask_user_question(required=true)` 让用户先选定 1 个草稿或项目**；
     * **严禁在未锁定单个项目前对多个项目循环调用 `listPhaseTree` 或 `listFillNodes`**（若项目数 > 1，单次绝不展开多项目阶段树）。

3. **修复 `SubAgentTool` 中 `roundText` 被 `TodoWrite` 清空的问题**
   * **文件**：`backend/mini-agentx-core/src/main/java/com/llmetor/miniagentx/agent/SubAgentTool.java`（L229-L235）
   * **改法（双保险）**：
     * **内核侧**：保留上一轮非空正文兜底（例如 `lastNonEmptyRoundText`），或仅在业务工具返回后清空、对 `TodoWrite` 类状态同步工具不清空 `roundText`；若最终 `roundText` 显著短于 `lastNonEmptyRoundText` 且不含实质主体时合并回传。
     * **装配/提示词侧**：评估从 `declarant-fill` 等步骤固定的流程型子 Agent 中移除 `TodoWrite`，或在子 Agent Prompt 中明确「输出最终正文的那一轮严禁附带任何工具调用（含 `TodoWrite`）」。

### P1（性能与成本压降，对齐耗时优化方案）

4. **流程型子 Agent 默认关闭深度思考**
   * 对 `declarant-fill` / `reviewer-workflow` / `declarant-workflow` 默认注入关思考参数或切换轻量快模型，消除每轮 10~40s 的无效推理延迟。
5. **下调子 Agent 上下文压缩阈值**
   * 针对子 Agent 记忆流（`subConvId`）适当降低压缩阈值（如从 90K 降至 30K~40K），避免单轮 `prompt_tokens` 膨胀到 15 万~25 万。

---

## 五、回归验证清单

修复完成后，使用原问题重新测试并核对 Trace：

- [ ] 输入：`我想填报资料、但是我不知道要填哪些？帮我梳理下`
- [ ] **Router R1**：`call_declarant_fill` 的 `task` 不再包含“列出每个项目下全部节点/资料类别”等扩写要求。
- [ ] **declarant-fill R1~R2**：仅调用 `listMyDrafts` + `listMyProjects`（0 次 `listPhaseTree`、0 次 `listFillNodes`），正文输出草稿与项目总览表后立即调用 `ask_user_question(required=true)` 弹卡等待用户选定项目。
- [ ] **端到端指标**：子 Agent 轮次 ≤ 2 轮，端到端响应时间 < 15s，Prompt Tokens < 5 万。
