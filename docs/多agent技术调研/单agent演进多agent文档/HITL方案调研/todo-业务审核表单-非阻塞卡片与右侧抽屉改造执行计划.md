# todo-业务审核表单-非阻塞卡片与右侧抽屉改造执行计划

> **配套规范文档**：[todo-业务审核表单-异常兜底与UI_BLOCK通用协议规范.md](./todo-业务审核表单-异常兜底与UI_BLOCK通用协议规范.md)  
> **视觉基线参考**：[UI_DNA.md](../../../../UI_DNA.md)  
> **已定稿交互原型**：[review-ux-prototype.html](../../../prototypes/review-ux-prototype.html)

---

## 一、背景与已拍板参数

### 1. 现状痛点与目标架构
当前审核工作台在用户仅询问「我还有哪些处理事项？」时，由 `reviewer-workflow/SKILL.md` 强制触发阻塞式 `ask_user_question(required=true)`，导致正文空白、56 条待审在卡片上下区重复堆砌、底部输入框被 `HitlActionDock` 锁死且用户未看任务详情即被催促审核。

本次改造确立企业级四层交互分工，一次性合并落地：
1. **L1 · AI 正文（Markdown）**：仅用 2~3 句话提炼摘要、超期/特殊流程统计、风险重点与追问回答，严禁手写长表格。
2. **L2 · 消息流非阻塞业务卡（`UI_BLOCK`）**：通过通用 `UI_BLOCK` 协议透传接口真实 JSON，在正文下方渲染「待审任务列表卡」「三段式台账详情卡」，**全程不锁死底部输入框**。
3. **L3 · 右侧抽屉（`el-drawer direction="rtl"`）**：统一承接高信息密度查看与操作——`更多字段(440px)`、`宽屏全貌(880px)`、`选择下级审批人(480px)`、`部分通过逐条判定(880px)`。
4. **L4 · 底部 HITL 工作台（瘦身版）**：仅在用户明确点击「开始审核」后弹出，移除重复的待审条目大表，聚焦“结论选择 + 审批人/逐条摘要 + 总体意见 + 提交”，提交后走既有 L3 红色 `PERMISSION` 终签授权卡。

### 2. 已拍板核心决策
| 决策项 | 拍板结论 |
|---|---|
| **落地节奏** | **一次性合并开发**（协议底座 + 列表卡/详情卡/双只读抽屉 + 工作台瘦身/选人抽屉/部分通过浮窗同步交付） |
| **列表卡点「查看详情」行为** | **自动帮用户发送对话消息**触发 AI 回复（MD 风险重点 + 正文三段式详情卡），保留完整对话上下文便于后续追问 |
| **底部工作台瘦身幅度** | **彻底移除上半区重复的待审条目表**，仅保留结论切换、审批人标签/部分通过摘要条、总体意见与提交按钮 |
| **宽屏全貌抽屉内容** | 完整展示 **① 基础信息全貌 + ② 文件填报信息（支持独立搜索与筛选）+ ③ 完整审批日志**，顶部带锚点快速定位 |
| **HITL 选人与部分通过交互** | 特殊流程「选择审批人」右侧浮窗多选；PM 点击「部分通过」自动滑出右侧 880px 文件填报栏，新增「审核状态」+「项目经理意见」两栏 |

---

## 二、核心业务场景（FSM 状态互斥 + 布局契约 + 独立时序图）

### 场景 1：查待办全景（待审任务列表卡 · 非阻塞）

#### 1.1 状态机与显隐互斥表（`TodoListCardState`）
唯一互斥状态枚举：`IDLE` / `FILTERED_EMPTY` / `NAVIGATING_DETAIL`

| 状态 | 搜索/筛选/分页 | 行内「查看详情 →」 | 空状态提示 | 底部输入框 | 底部 HITL 弹窗 |
|---|---|---|---|---|---|
| `IDLE` | 可用 | 可点 | 隐藏 | **可用** | **禁止弹出** |
| `FILTERED_EMPTY` | 可用 | 无行 | `el-empty` + 重置 | **可用** | **禁止弹出** |
| `NAVIGATING_DETAIL` | 保持可读 | 当前行 loading，其余禁用防重 | 隐藏 | 按全局流式态 | **禁止弹出** |

#### 1.2 空间锚点与样式约束
- **外部对齐**：挂载于 `ChatView.vue` AI 消息气泡同源父容器内，与上方 AI Markdown 正文左对齐、100% 同宽，顶部间距 `mt-2.5`。
- **内部骨架**：遵循 `UI_DNA.md` 头/身/脚三段式卡片（`rounded-xl border border-gray-200 bg-white shadow-sm`）；筛选区 `bg-gray-50`，超期 `≥7天` 标 `text-red-600 font-semibold`，特殊流程标红标签。
- **全状态覆盖**：0 条待审时不渲染空卡片，仅正文告知无待审；超长任务名 `truncate` + `title` 悬浮全称。

#### 1.3 端到端时序图
```mermaid
sequenceDiagram
    participant U as 审核人
    participant FE as ChatView + ReviewTodoListCard
    participant BE as AgentController / DodoAgent
    participant Tool as ListReviewTasksTool
    participant Biz as 华西主后端

    U->>FE: 输入“我还有哪些处理事项？”
    FE->>BE: POST /api/agent/stream
    BE->>Tool: listReviewTasks(status=todo)
    Tool->>Biz: GET /task-center/task/todo-page + /doc/ledger/get
    Biz-->>Tool: 返回待审列表及富化信息
    Tool-->>BE: emitUiBlock(REVIEW_TODO_LIST, payload) + 返回精简摘要文本
    BE-->>FE: SSE: UI_BLOCK + TEXT(2句话摘要) + COMPLETE
    Note over FE: 底部输入框保持自由，不弹 HITL 卡片
    FE->>U: 正文摘要 + 内嵌待审列表卡（搜索/超期与特殊筛选/分页）
    U->>FE: 点击某行「查看详情 →」
    FE->>BE: 自动发送用户消息“查看待审任务详情：任务名（taskId=xxx）”
```

---

### 场景 2：看台账详情（三段式详情卡 + 更多字段抽屉 + 宽屏全貌抽屉）

#### 2.1 状态机与显隐互斥表（`DetailDrawerState`）
唯一互斥状态枚举：`NONE` / `EXTRA_FIELD_DRAWER`（440px） / `WIDE_FULL_DRAWER`（880px）

| 状态 | 正文三段式详情卡 | 更多字段抽屉 (440px) | 宽屏全貌抽屉 (880px) | 底部输入框 | 底部 HITL 卡 |
|---|---|---|---|---|---|
| `NONE` | 正常展示 | 隐藏 | 隐藏 | **可用** | 隐藏 |
| `EXTRA_FIELD_DRAWER` | 保留底层 | **展开**（含上下项翻页） | **互斥隐藏** | 遮罩后方 | 隐藏 |
| `WIDE_FULL_DRAWER` | 保留底层 | **互斥隐藏** | **展开**（基础+可搜索填报+审批日志） | 遮罩后方 | 隐藏 |

#### 2.2 空间锚点与样式约束
- **外部对齐**：详情卡与消息流同宽；两个抽屉统一 `el-drawer direction="rtl" append-to-body`，宽度 `440px` 与 `min(880px, 92vw)`。
- **内部骨架**：
  - 详情卡分三段：**① 基本信息**（默认 6 项核心字段 + 右上角「展开更多基本信息 ▾」+ 风险速览条）；**② 文件填报信息**（按 `nodeName` 手风琴分组，有空缺/退回的节点默认展开、全正常节点默认折叠；主表固定 5 列 `# / 文件类别+微标记 / 状态 / 附件 / 摘要 / 更多▸`）；**③ 审核信息**（审批链进度 + 最近轨迹 + 「展开全部审批轨迹 ▾」）；底部右对齐「⤢ 宽屏抽屉看全貌」与「✅ 开始审核这条任务」。
  - 宽屏全貌抽屉固定顶部锚点条（`① 基础信息` / `② 文件填报信息` / `③ 审批日志`），填报区内置独立搜索框与状态筛选胶囊。
- **全状态覆盖**：非资料台账类任务（`docLedger=false`）隐藏文件节点区；无附件显示 `—`；无轨迹显示“暂无审批留痕”。

#### 2.3 端到端时序图
```mermaid
sequenceDiagram
    participant U as 审核人
    participant FE as ReviewDetailCard + Drawers
    participant BE as AgentController / DodoAgent
    participant Tool as GetReviewDetailTool
    participant Biz as 华西主后端

    U->>FE: 点击「查看详情」或说“看第1条详情”
    FE->>BE: POST /api/agent/stream
    BE->>Tool: getReviewDetail(taskId)
    Tool->>Biz: 聚合台账头 + pm-opinion/list + approve-check + audit-logs + approve-chain
    Biz-->>Tool: 返回完整台账数据（含 nodeName 与扩展字段）
    Tool-->>BE: emitUiBlock(REVIEW_DETAIL, payload) + 返回风险摘要文本
    BE-->>FE: SSE: UI_BLOCK + TEXT(风险重点) + COMPLETE
    FE->>U: 渲染正文三段式详情卡
    alt 点行内「更多 ▸」
        U->>FE: 打开 440px 更多字段抽屉（支持上一项/下一项）
    else 点「⤢ 宽屏抽屉看全貌」
        U->>FE: 打开 880px 全貌抽屉（基础信息 + 可搜索填报 + 审批日志）
    end
```

---

### 场景 3：特殊流程审批通过（瘦身 HITL 工作台 + 右侧选人抽屉）

#### 3.1 状态机与显隐互斥表（`WorkbenchActionMode` × `WorkbenchDrawerState`）
- `WorkbenchActionMode`：`APPROVE` / `PARTIAL` / `REJECT`
- `WorkbenchDrawerState`：`NONE` / `APPROVER_PICKER`（480px） / `PARTIAL_JUDGE`（880px）

| 状态组合 | 下级审批人标签区 | 部分通过摘要条 | 右侧选人抽屉 | 右侧逐条判定抽屉 | 提交按钮 |
|---|---|---|---|---|---|
| `APPROVE` + `NONE` | 特殊流程末位显示 | 隐藏 | 隐藏 | 隐藏 | 无终结权且未选人时禁用 |
| `APPROVE` + `APPROVER_PICKER` | 保留底层 | 隐藏 | **展开**（草稿多选） | **互斥隐藏** | 抽屉点「确认选择」才回写 |
| `REJECT` + `NONE` | 隐藏 | 隐藏 | 隐藏 | 隐藏 | 意见为空时禁用 |

#### 3.2 端到端时序图
```mermaid
sequenceDiagram
    participant U as 审核人
    participant FE as ReviewWorkbenchCard + ApproverDrawer
    participant API as ReviewActionController
    participant HITL as DecisionController / OpenReviewWorkbenchTool
    participant Biz as 华西主后端

    U->>FE: 点击详情卡「开始审核这条任务」
    FE->>HITL: 触发 open_review_workbench(taskId)
    HITL-->>FE: SSE: HITL_REQUEST(REVIEW_WORKBENCH)
    FE->>U: 底部展开瘦身版审核工作台
    U->>FE: 点击「+ 选择审批人 ▸」
    FE->>U: 右侧滑出 480px 选人抽屉（常用推荐 + 部门页签）
    U->>FE: 切换部门或输入姓名搜索
    FE->>API: GET /api/review/coaudit/users?deptId=&keyword=
    API->>Biz: GET /system/user/page-for-ignore-auth
    Biz-->>API: 返回人员列表
    API-->>FE: 返回标准化人员 JSON
    U->>FE: 多选并点「确认选择」
    FE->>U: 关闭抽屉，回填已选审批人标签到工作台
    U->>FE: 提交审核结论
    FE->>HITL: POST /api/hitl/decisions/{id}/decide
    HITL-->>FE: 恢复 Agent 调 approveTask -> 拉起 L3 红色终签卡
```

---

### 场景 4：PM 部分通过（瘦身 HITL 工作台 + 右侧文件填报逐条判定浮窗）

#### 4.1 状态机与显隐互斥表
| 状态组合 | 部分通过摘要条 | 右侧逐条判定抽屉 (880px) | 抽屉「确认回填」按钮 | 工作台「提交审核结论」 |
|---|---|---|---|---|
| 切换至 `PARTIAL` | 显示 | **自动滑出展开** | 必填意见缺失时拦截并提示 | 遮罩后方 |
| `PARTIAL` + `NONE`（已回填） | 显示通过/退回统计 + 重开按钮 | 隐藏 | — | ≥1 条退回且必填意见齐全时可点 |
| 切回 `APPROVE`/`REJECT` | 隐藏（保留草稿防误切） | 自动关闭 | — | 按目标模式校验 |

#### 4.2 端到端时序图
```mermaid
sequenceDiagram
    participant U as PM 审核人
    participant FE as ReviewWorkbenchCard + PartialJudgeDrawer
    participant HITL as DecisionController
    participant Agent as DodoAgent / PartialApproveLedgerTool
    participant Biz as 华西主后端

    U->>FE: 在底部工作台选中「部分通过（PM逐条退回）」
    FE->>U: 自动滑出 880px 右侧文件填报逐条判定抽屉
    U->>FE: 按节点搜索/筛选，逐条切「✓通过/✕退回」并填「项目经理意见」
    U->>FE: 点击「确认逐条判定并回填工作台」
    FE->>U: 校验通过，关闭抽屉并更新工作台摘要与总体意见草稿
    U->>FE: 点击「提交审核结论」
    FE->>HITL: POST /api/hitl/decisions/{id}/decide (action=partial, rowDecisions=[...])
    HITL->>Agent: 恢复执行直连 partialApproveLedger -> 弹出 L3 红色终签卡
    U->>FE: 点击【仅本次允许】
    Agent->>Biz: POST /doc/ledger-process/partial-approve
    Biz-->>Agent: 台账置部分通过，退回发起人补正
    Agent-->>FE: 回报结果 + 播报剩余待审条数
```

---

## 三、精确代码改造清单

### 1. 内核与流式协议层（`backend/mini-agentx-core`）
- `backend/mini-agentx-core/src/main/java/com/llmetor/miniagentx/model/AgentStreamEvent.java`
  - `Type` 枚举新增 `UI_BLOCK`；新增 `blockType`、`blockPayload` 字段与工厂方法 `uiBlock(...)`。
- `backend/mini-agentx-core/src/main/java/com/llmetor/miniagentx/agent/ToolExecutionContext.java`
  - 新增 `emitUiBlock(String blockType, Object payload)`，在工具执行期间将非阻塞业务卡注入当前流并暂存到本轮 assistant 消息持久化结构中。

### 2. 后端服务、工具与 Skill 层（`backend/data-agent-server` & `backend/skills`）
- `backend/data-agent-server/src/main/java/com/llmetor/dataagent/dataagent/action/review/ListReviewTasksTool.java`
  - 新增可选参数 `keyword`；统计 `total / overdueCount(≥7天) / specialCount`，按等待时长倒序组装 `REVIEW_TODO_LIST` 并调用 `emitUiBlock`；返回给 LLM 的文本精简为统计摘要 + Top 5。
- `backend/data-agent-server/src/main/java/com/llmetor/dataagent/dataagent/action/review/GetReviewDetailTool.java`
  - 补齐 `nodeName`、可选附件、提供人、提供时间、详细备注等扩展字段；按 `nodeName` 分组组装 `REVIEW_DETAIL`（含 `basicInfo / risks / nodes / auditLogs / chain`）并调用 `emitUiBlock`。
- `backend/data-agent-server/src/main/java/com/llmetor/dataagent/dataagent/action/review/OpenReviewWorkbenchTool.java`
  - `buildPayload` 中 `rows` 补充 `nodeName` 字段，并透出 `depts` 部门列表与常用推荐人列表供右侧抽屉直接使用。
- **新增** `backend/data-agent-server/src/main/java/com/llmetor/dataagent/dataagent/action/review/ReviewActionController.java`
  - 提供 `GET /api/review/coaudit/users`（参数 `deptId`、`keyword`，从 `HuaxiAuthContext` 取登录态），代理主后端 `/system/user/page-for-ignore-auth`。
- 会话消息存储与回放层（`SessionController` / 会话持久化服务）：
  - 持久化 assistant 消息的 `uiBlocks` JSON 数组，历史会话加载时原样返回。
- `backend/skills/reviewer-workflow/SKILL.md`
  - 废除“多条待审立即弹 `ask_user_question`”；明确「查待办只出列表卡 → 看详情只出详情卡 → 开始审核才弹工作台」三段节奏；仅在模糊点名审核且命中 2~5 条重名任务时弹精简消歧卡。

### 3. 前端层（`frontend/src`）
- `frontend/src/api/review.js`（新增）：封装 `fetchCoauditUsers({ deptId, keyword })`。
- `frontend/src/views/ChatView.vue`：
  - 处理 SSE `UI_BLOCK` 事件并写入当前 assistant 消息的 `uiBlocks`；
  - 在消息正文 Markdown 下方挂载 `<UiBlockRenderer :blocks="msg.uiBlocks" @action="handleUiBlockAction" />`；
  - `handleUiBlockAction` 响应 `view-detail`（自动发送定位消息）与 `open-workbench`（触发审核工作台）。
- `frontend/src/components/UiBlockRenderer.vue`（新增）：通用非阻塞业务卡分发器（注册 `REVIEW_TODO_LIST`、`REVIEW_DETAIL`）。
- `frontend/src/components/review/`（新增目录）：
  - `ReviewTodoListCard.vue`：待审任务列表卡（搜索、超期/特殊筛选、分页、防双击）。
  - `ReviewDetailCard.vue`：三段式台账详情卡（基本信息折叠 + 多节点手风琴 + 审批链/轨迹 + 底部按钮）。
  - `ReviewExtraFieldsDrawer.vue`：440px 右侧只读更多字段抽屉（含上下项翻页）。
  - `ReviewFullDetailDrawer.vue`：880px 右侧宽屏全貌抽屉（基础信息 + 可搜索填报信息 + 审批日志 + 顶部锚点）。
  - `ReviewApproverPickerDrawer.vue`：480px 右侧选人抽屉（搜索 + 常用推荐 + 部门切换 + 多选草稿隔离）。
  - `ReviewPartialJudgeDrawer.vue`：880px 右侧部分通过逐条判定浮窗（节点分组 + 搜索筛选 + 审核状态切换 + 项目经理意见必填校验）。
- `frontend/src/components/ReviewWorkbenchCard.vue`（改造瘦身）：
  - 移除上半区重复待审条目大表；
  - 引入单一状态枚举 `drawerMode: 'NONE' | 'APPROVER_PICKER' | 'PARTIAL_JUDGE'`；
  - 串联 `ReviewApproverPickerDrawer` 与 `ReviewPartialJudgeDrawer`。

---

## 四、分层测试验收清单

| 编号 | 测试层级 | 验收场景与断言 |
|---|---|---|
| `TC-1.1` | `[单测/状态机]` | `ListReviewTasksTool` 正确统计 `overdueCount`、`specialCount` 并按等待时长倒序；返回给 LLM 文本简洁不超长。 |
| `TC-1.2` | `[前端E2E-Mock]` | 问“我还有哪些处理事项？”后：**反向断言** `HitlActionDock` 不出现、底部输入框可用；列表卡搜索/超期筛选/分页正常；双击「查看详情」仅发 1 次请求。 |
| `TC-1.3` | `[全链路E2E]` | 真实查待办后按 F5 刷新，历史消息内待审列表卡完整还原且可继续点击查看详情。 |
| `TC-2.1` | `[单测/状态机]` | `GetReviewDetailTool` 按 `nodeName` 正确分组；`DetailDrawerState` 严格保证 440px 与 880px 抽屉互斥。 |
| `TC-2.2` | `[前端E2E-Mock]` | 三段式详情卡有异常节点默认展开、全正常节点默认折叠；点「更多 ▸」打开 440px 抽屉可上下翻项；点「宽屏抽屉看全貌」同时渲染基础信息、可搜索文件填报栏、审批日志三大区。 |
| `TC-2.3` | `[全链路E2E]` | 详情卡附件点击可预览原件；底部追问附件内容不破坏已渲染详情卡。 |
| `TC-3.1` | `[单测/状态机]` | 选人抽屉点取消不污染工作台已选人员；特殊流程无终结权且未选人时阻断提交。 |
| `TC-3.2` | `[前端E2E-Mock]` | 拦截 `/api/review/coaudit/users` 延迟 500ms 验证 loading 态；搜索并多选 2 人确认后工作台标签区正确同步且可点 `✕` 移除。 |
| `TC-3.3` | `[全链路E2E]` | 特殊流程选人提交 → 自动触发 `approveTask` + L3 红色终签卡 → 允许后正确流转至下级会签人。 |
| `TC-4.1` | `[单测/状态机]` | 部分通过校验：退回行意见为空拦截；空缺/不涉及行选通过但意见为空拦截；已取得行选通过自动补默认文案。 |
| `TC-4.2` | `[前端E2E-Mock]` | 点「部分通过」自动滑出 880px 浮窗，含「审核状态」「项目经理意见」两栏；判定 2 条退回并填意见确认后，工作台摘要条准确更新且载荷 `rowDecisions` 符合契约。 |
| `TC-4.3` | `[全链路E2E]` | PM 账号完成部分通过 → L3 终签 → 主平台台账置「部分通过」且各行 PM 意见准确落库。 |

---

## 五、开发与视觉自测执行门禁（硬性交付标准）

> 以下门禁为 AI 或工程师执行本计划开发后的**强制验收条件**，任一项不满足禁止汇报完成：

1. **状态互斥自动化验证**：
   - 所有异步与多抽屉场景必须通过 Mock 延迟测试，确认**过程态反向断言**全部通过（查待办绝不提前弹出 HITL 弹窗；440px/880px/选人/部分通过抽屉任意时刻至多展开 1 个；切回其他结论时自动关闭互斥抽屉）。
2. **多视口通用前端布局体检**：
   - 必须在 **`1440×900`** 与 **`1280×720`** 两个视口下，使用真实浏览器分别注入「正常数据」「空数据」「超长极端数据（50 字任务名 + 200 字备注 + 20 条条目）」自动校验：
     - ① 正文卡片与抽屉均无意外横向溢出；
     - ② 无元素重叠遮挡；
     - ③ 关键操作按钮（「查看详情」「开始审核」「确认选择」「提交审核结论」）完全在视口内可点击；
     - ④ 正文内嵌卡片与上方 AI Markdown 正文左对齐误差 `≤ 2px`；
     - ⑤ 无 Console Error、无 404 资源、无低对比度硬伤。
3. **视觉自审闭环（写审分离）**：
   - 对 5 个核心画面截取渲染图：① 待审列表卡、② 三段式台账详情卡、③ 宽屏全貌抽屉、④ 右侧选人抽屉、⑤ 右侧部分通过逐条判定浮窗；
   - 按【对齐与间距 / 视觉层级 / 截断换行 / 与 `UI_DNA.md` 风格一致性】执行独立审查（优先使用独立 Sub-agent 挑刺，严禁跳过），发现任何排版或审美缺陷必须修复并重新截图复验后方可交付。
