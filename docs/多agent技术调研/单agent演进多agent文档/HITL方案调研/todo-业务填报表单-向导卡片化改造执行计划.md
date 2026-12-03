# 资料填报向导卡片化改造 · 执行计划

> **文档状态**：已评审拍板 · 待开发（`todo`）  
> **适用范围**：`declarant-fill`（资料填报专员）交互与后端直写改造  
> **相关基线**：`UI_DNA.md`、`done-一期-HITL底座与授权型闭环方案.md`、`done-三期-HITL多类型扩展(收集型_核对型_计划确认型)方案.md`、`done-审计留痕_权限追责_与同类放行安全规范.md`

---

## 一、已拍板参数总览（开发硬约束）

| 决策项 | 拍板定稿 | 开发约束说明 |
|---|---|---|
| **阶段层级** | 固定 **2 层**（项目 → 阶段 → 子阶段） | 定位卡固定 3 步联动，不做动态树递归 |
| **表单提交** | **后端直接入库** | `POST /api/fill/form/submit` 直接复用 `FillPatchMerger` + 暂存 service 落库，不经 LLM 转写；结果交回 LLM 写小结 |
| **文件上传** | **单主文件 + 可选附件** | 沿用现有 `fileUrl + fileName` 与 `attachmentUrl + attachmentName`，本期不做多文件列表 |
| **保密设置** | **本期不做** | 表单不渲染 `isConfidential` / `visibleRoleIds` |
| **摘要润色** | **本期不做** | 不提供「✨ 帮我整理」按钮，不新增润色 LLM 接口 |
| **批量多节点** | **本期不做** | 节点卡仅单选 1 个节点进入表单 |
| **表单打开期间对话** | **不拦截输入框，由 LLM 结合上下文区分** | 注入「当前正打开节点 X 的表单」上下文：补充字段调 `prefill_fill_form`（**不触发旧单 `SUPERSEDED`**）；明确换话题/放弃再走原 TakeOver |
| **灰度开关** | **不做灰度** | 不新增开关配置，全量切换至新向导卡片流 |
| **观测与 Trace 口径** | **三层隔离，不污染 LLM trace** | 卡片生命周期走 `agentx_decision` + 工具结果进 `agentx_monitor_trace`；写库必进 `agentx_action_log`；纯读联动/上传接口不进 trace，靠 `X-Conversation-Id` / `X-Decision-Id` 串服务端日志 |
| **提审流程** | **保持不变** | 第 7 步继续走现有 `ask_user_question` → `submitLedgerForReview` → `PERMISSION` 授权卡 |

---

## 二、现状诊断与总体改造思路

### 2.1 大白话对比

| 维度 | 改造前（痛点） | 改造后（价值） |
|---|---|---|
| **选项目/阶段/子阶段** | 聊天框里来回问 3 轮，模型易记混项目名，甚至循环翻查几十个项目 | 弹出 **3 步联动定位卡**，中间步骤由前端直调后端（0 token、毫秒返回），确认后交回 LLM |
| **选文件节点** | LLM 输出大段 Markdown 清单，用户打字选序号，填完一个再重问 | 弹出**持久节点卡**，按「必填 / 选填 / 已完成」分组单选；暂存后原地刷新进度并推荐下一个 |
| **填字段 & 传文件** | 对话逐轮攒字段，LLM 转写为 `fillFileEntry` patch，字段多易漏易错 | 按节点出一张**类别表单卡**，状态/文件/摘要联动前端本地校验，点「暂存」后端直写入库 |
| **口述补充** | 结构化填选与口语指令混在同一条对话链 | **表单管填选，对话管兜底**：卡片开着时口述「4~6 都不涉及」，LLM 推送「🤖 AI 预填」进表单高亮，用户确认后入库 |
| **可观测性** | 8~15 轮 LLM 调用塞满 trace | 单节点填报收敛至 **4~5 轮 LLM**；trace 干净无噪音，写库审计与卡片耗时各有专表 |

### 2.2 全局数据与观测流转（ASCII 全景）

```
 用户说话 ──► LLM (declarant-fill)
                │  ① 调 open_fill_locator / open_fill_form
                ▼
         [ agentx_monitor_trace ]  ◄── 只记 LLM 轮次 & 工具入参/返回摘要（无前端点击噪音）
                │  ② 挂起并生成决策单
                ▼
         [   agentx_decision    ]  ◄── 记卡片打开/提交/取消/人工耗时（MetricAggregateJob 自动聚合）
                │
                │  ③ 前端 HitlActionDock 渲染专用卡
                ▼
   ┌────────────────────────────────────────────────────────┐
   │  FillLocatorCard  ──► 直调 /api/fill/locator/*  (纯读)  │ ──► 仅打 MDC 日志(带 convId/decId)
   │  FillNodeCard     ──► 直调 /api/fill/nodes      (纯读)  │ ──► 不进 LLM trace
   │  FillFormCard     ──► 上传 / 校验（前端本地完成）         │
   │        │                                               │
   │        └─ 点「暂存」──► POST /api/fill/form/submit      │
   └────────────────────────────┬───────────────────────────┘
                                │  ④ 后端复用 FillPatchMerger + 暂存 service 直接落库
                                ▼
                   ┌────────────────────────┐
                   │ 主后端台账 create/update │
                   └────────────┬───────────┘
                                │  ⑤ 同步写审计 & 唤醒 HITL 决策单
                ┌───────────────┴───────────────┐
                ▼                               ▼
     [ agentx_action_log ]          [ 唤醒工具返回给 LLM ]
     (谁/哪会话/哪卡片/改了啥/报错)    (返回: 成功数+warnings+耗时)
                                                │
                                                ▼
                                     LLM 出简短小结 + 刷新节点卡
```

---

## 三、核心业务场景（大白话 + 状态契约 + 独立时序图 + 分层测试）

### 场景 1：三步定位卡（空手来填 / 信息不全 / 次日续填草稿）

#### 3.1.1 大白话场景描述
用户说「我想填资料，不知道填哪些」或「继续昨天的填报」。LLM 抽取出候选词后调用 `open_fill_locator(project?, phase?, subStage?)`，后端由 `FillEntityResolver` 做精确/编码/唯一包含匹配：
- **三项全唯一命中**：不弹定位卡，直接返回已定位结果并衔接打开场景 2（节点卡）。
- **缺失或歧义**：挂起生成 `FILL_LOCATOR` 决策单，前端渲染定位卡。若用户有草稿，默认选中「继续草稿」页签一键直达；新建填报时在 1→2→3 步间前端直调后端接口，最后点「确认定位」唤醒 LLM。

#### 3.1.2 状态机与界面契约

**互斥状态枚举（`locatorState`）**：`LOADING_INIT` | `DRAFT_LIST` | `STEP_PROJECT` | `STEP_PHASE` | `STEP_SUB_STAGE` | `LOADING_NEXT` | `SUBMITTING` | `COMPLETED` | `CANCELLED` | `ERROR`

| 状态 | 列表区域 | 上一步按钮 | 下一步 / 确认定位按钮 | 取消按钮 | 提示/加载态 |
|---|---|---|---|---|---|
| `LOADING_INIT` | 骨架占位禁点 | 隐藏 | 禁用 | 可点 | 列表区 `v-loading` |
| `DRAFT_LIST` | 草稿单选列表 | 隐藏 | 选中草稿后「继续填写」可点 | 可点 | 无草稿展示 `<el-empty :image-size="60" />` |
| `STEP_PROJECT` / `STEP_PHASE` / `STEP_SUB_STAGE` | 仅展示当前步单选列表（前置锁置灰不可选） | 第 1 步隐藏；2/3 步可点 | 未选中禁用；选中可点 | 可点 | 无 |
| `LOADING_NEXT` | 当前步锁定防点 | 禁用 | loading 且禁用 | 禁用 | 目标区 `v-loading` |
| `SUBMITTING` | 全部只读 | 禁用 | loading 且禁用 | 禁用 | 无 |
| `COMPLETED` / `CANCELLED` | 退出活跃槽位 | 隐藏 | 隐藏 | 隐藏 | 无 |
| `ERROR` | 保留当前选项 | 可点 | 允许重试 | 可点 | 卡片内红条展示原因 |

**ASCII 线框图**：
```
┌─ 填报定位 ───────────────────────────────────── 步骤 1 / 3 ─┐
│  [ 继续草稿 (2) ]   [ 新建填报 (当前) ]                       │
│ ─────────────────────────────────────────────────────────── │
│  ① 项目 ● ──────── ② 阶段 ○ ──────── ③ 子阶段 ○             │
│  🔍 [ 搜索项目名称 / 编号...                         ]       │
│                                                             │
│  ● 华西科研中心        HX-2024-007           备案进度 12%    │
│  ○ 华西二期综合楼      HX-2024-001           备案进度 45%    │
│  ○ 运营维护示范楼      HX-2025-002     🔒 前置未完成(置灰)   │
│  ... (列表区 max-h-64 .thin-scroll 滚动)                    │
│ ─────────────────────────────────────────────────────────── │
│                                        [ 取消 ]  [ 下一步 → ]│
└─────────────────────────────────────────────────────────────┘
```

**空间锚点与样式约束（对齐 `UI_DNA.md`）**：
- **外部对齐**：挂载于 `HitlActionDock.vue`（`mx-auto mb-2.5 w-full max-w-4xl`），与下方聊天输入框严格同宽居中对齐。
- **内部骨架**：外框 `rounded-xl border border-gray-100 bg-white shadow-sm overflow-hidden`；头 `border-b border-gray-50 px-3.5 py-2.5`；身 `p-3.5 max-h-80 overflow-y-auto thin-scroll`；脚 `border-t border-gray-50 px-3.5 py-2 flex justify-end gap-2`。
- **视觉继承**：选中态 `bg-blue-50 border-blue-100 text-blue-600`；编号 `font-mono text-xs text-gray-500`；主按钮 `el-button type="primary" size="small"`；长项目名 `truncate` + `title`。

#### 3.1.3 端到端时序图

```mermaid
sequenceDiagram
    participant U as 申报人
    participant FE as FillLocatorCard
    participant BE as FillWizardController
    participant HITL as DecisionService
    participant LLM as declarant-fill

    U->>LLM: 我想填报资料
    LLM->>HITL: 调 open_fill_locator(缺省参数)
    HITL-->>FE: SSE 推送 FILL_LOCATOR 决策单(PENDING)
    FE->>BE: GET /api/fill/locator/projects (Header带convId/decId)
    BE-->>FE: 返回项目列表 + 草稿列表
    U->>FE: 选项目点下一步
    FE->>BE: GET /api/fill/locator/phases?projectId=P1
    BE-->>FE: 返回一级阶段列表
    U->>FE: 选阶段点下一步
    FE->>BE: GET /api/fill/locator/sub-stages?projectId=P1&phaseId=PH1
    BE-->>FE: 返回二级子阶段列表
    U->>FE: 选子阶段点确认定位
    FE->>HITL: POST /api/hitl/decisions/{id}/decide (CONFIRM_LOCATOR)
    HITL-->>LLM: 唤醒返回三要素ID
    LLM-->>U: 衔接打开节点卡(场景2)
```

#### 3.1.4 分层验收测试矩阵
- `TC-1.1 [单测/状态机]`：`FillEntityResolver` 三要素全唯一命中返回 `SKIP_CARD`；单项目命中返回 `STEP_PHASE`；多项目歧义返回 `STEP_PROJECT` 且仅列候选。
- `TC-1.2 [前端E2E-Mock]`：拦截 `/phases` 延迟 800ms，断言进入 `LOADING_NEXT` 时「上一步/下一步」均禁用，**反向断言：阶段未返回前绝不提前渲染第 2 步视图**；50 字超长项目名无横向溢出。
- `TC-1.3 [全链路E2E]`：走完 3 步定位提交，`agentx_decision` 状态为 `ANSWERED`；**反向断言：`agentx_monitor_trace` 中无 `/locator/*` 轮次记录**。

---

### 场景 2：持久节点卡（选节点 & 暂存后原地刷新）

#### 3.2.1 大白话场景描述
定位完成后，LLM 调 `open_fill_form(projectId, subStageId)`（不传 `nodeId`）挂起 `FILL_NODE` 决策单。节点卡按「必填 / 选填 / 已完成」分组，单选 1 个节点点「开始填写」进入场景 3。暂存完成后，LLM 输出简短小结并刷新节点卡，已填节点打勾、光标默认推荐下一个未填必填节点；全部必填达标后「去提交审核」解锁。

#### 3.2.2 状态机与界面契约

**互斥状态枚举（`nodeCardState`）**：`LOADING` | `SELECTING` | `SUBMITTING` | `COMPLETED` | `CANCELLED` | `ERROR`

| 状态 | 节点单选列表 | 「开始填写 / 继续补」 | 「去提交审核」 | 「先到这里」 |
|---|---|---|---|---|
| `LOADING` | 骨架占位禁用 | 禁用 | 禁用 | 可点 |
| `SELECTING` | 可单选；待补节点带行内「继续补」 | 未选禁用；选中可点 | 必填未齐禁用(hover 提示缺项)；全齐可点 | 可点 |
| `SUBMITTING` | 全部只读 | loading 禁用 | 禁用 | 禁用 |
| `COMPLETED` / `CANCELLED` | 退出活跃槽位 | 隐藏 | 隐藏 | 隐藏 |

**ASCII 线框图**：
```
┌─ 选择要填报的文件节点 ────────────────────── 必填 1/3 · 选填 0/2 ─┐
│ 📍 华西科研中心 › 竣工结算阶段 › 外部结算                 [ 更换 ] │
│ 进度条 ████████░░░░░░░░░░░░░░░░░ 33%                              │
│ ───────────────────────────────────────────────────────────────── │
│ 必填节点                                                          │
│  ✓ 外部结算过程性资料    5/6 ⚠ 1 项待补                [ 继续补 ]  │
│  ● 外部结算成果性资料    类别 4 · 已填 0/4            ⭐ 推荐下一个 │
│  ○ 争议处理资料          类别 2 · 已填 0/2                         │
│ 选填节点（可不填）                                                 │
│  ○ 结算补充说明          类别 1 · 已填 0/1                         │
│ ───────────────────────────────────────────────────────────────── │
│  [ 先到这里 ]              [ 去提交审核(必填未齐) ]  [ 开始填写 → ] │
└───────────────────────────────────────────────────────────────────┘
```

**空间锚点与样式约束**：同源挂载于 `HitlActionDock.vue`（`max-w-4xl`）；面包屑 `bg-gray-50 rounded-lg px-3 py-1.5 text-xs text-gray-600 flex items-center justify-between`；底部按钮右对齐按「次操作 → 条件操作 → 主操作」排列。

#### 3.2.3 端到端时序图

```mermaid
sequenceDiagram
    participant U as 申报人
    participant FE as FillNodeCard
    participant HITL as DecisionService
    participant LLM as declarant-fill

    LLM->>HITL: 调 open_fill_form(projectId, subStageId)
    HITL-->>FE: SSE 推送 FILL_NODE 决策单(带节点进度)
    U->>FE: 选节点并点开始填写
    FE->>HITL: POST /api/hitl/decisions/{id}/decide (SELECT_NODE, nodeId=N2)
    HITL-->>LLM: 唤醒返回 nodeId=N2
    LLM->>HITL: 调 open_fill_form(projectId, subStageId, nodeId=N2)
    HITL-->>FE: 推送 FILL_FORM 决策单(进入场景3)
    Note over FE,LLM: 场景3暂存完成后
    LLM-->>U: 输出文字小结 + 推送刷新后的 FILL_NODE 决策单
```

#### 3.2.4 分层验收测试矩阵
- `TC-2.1 [单测/状态机]`：任一必填节点存在 `notApplicable=-1` 或「已取得缺主文件」时，`canSubmitReview=false`；全部满足时为 `true`。
- `TC-2.2 [前端E2E-Mock]`：必填未齐时，**反向断言：「去提交审核」按钮呈 `disabled` 且点击无网络请求**；点击「更换」提交 `CHANGE_LOCATOR`。
- `TC-2.3 [全链路E2E]`：完成第 1 个节点后返回节点卡，进度更新且默认选中下一个未填必填节点。

---

### 场景 3：类别表单卡（字段联动 + 上传匹配 + 直接入库）

#### 3.3.1 大白话场景描述
选定节点后弹出 `FILL_FORM` 表单卡，按类别逐行展示：状态单选（已取得/空缺/不涉及/其他）、单主文件上传区（拖拽/点选）、摘要、折叠「更多」（可选附件、提供人、提供时间、备注）。顶部提供「批量上传（按文件名相似度自动匹配类别）」和「一键：剩余全部不涉及」。点「暂存」直调 `/api/fill/form/submit`，后端复用 `FillPatchMerger` 校验并直接落库、写 `agentx_action_log`、唤醒决策单，结果交回 LLM 写小结。

#### 3.3.2 状态机与界面契约

**互斥状态枚举（`formState`）**：`LOADING` | `EDITING` | `UPLOADING` | `BATCH_MATCHING` | `SUBMITTING` | `SAVED` | `CANCELLED` | `SUBMIT_ERROR`

| 状态 | 表单输入与切换 | 批量匹配弹层 | 「暂存」按钮 | 「取消」按钮 | 草稿恢复/错误条 |
|---|---|---|---|---|---|
| `LOADING` | 禁用 | 隐藏 | 禁用 | 可点 | 隐藏 |
| `EDITING` | 可编辑；已完成行默认折叠 | 隐藏 | 可点（未完成标黄不拦暂存） | 可点 | 本地草稿较新时显示恢复条 |
| `UPLOADING` | 仅上传中行文件区锁死 | 隐藏 | **禁用**（防提交残缺 URL） | 可点 | 不变 |
| `BATCH_MATCHING` | 背景锁定 | `el-dialog(640px)` 展示匹配表 | 不可操作 | 不可操作 | 不变 |
| `SUBMITTING` | 全部只读 | 隐藏 | loading 禁用 | 禁用 | 隐藏 |
| `SUBMIT_ERROR` | 恢复可编辑，**保留全部输入** | 隐藏 | 允许重试 | 可点 | 顶部红条提示后端原因 |
| `SAVED` | 清空 `localStorage`，退出活跃槽位 | 隐藏 | 隐藏 | 隐藏 | 隐藏 |

**字段本地联动规则**：
- `已取得 (0)`：主文件**必传**（未传标黄提示，提审拦截），摘要必填。
- `空缺 (1)` / `不涉及 (2)`：隐藏主文件区，摘要必填（动态切换占位提示）。
- `其他 (3)`：主文件可选，摘要必填。
- **上传联动**：在 `待上传 (-1)` 或 `空缺 (1)` 行上传主文件后，自动切为 `已取得 (0)` 并提供行内「撤销」。

**ASCII 线框图**：
```
┌─ 填报：外部结算过程性资料 ──────────────────── 已填 2 / 6 ────────┐
│ 📍 华西科研中心 › 竣工结算 › 外部结算 › 过程性资料                 │
│ [ 📎 批量上传(自动匹配类别) ]        [ 一键：剩余全部「不涉及」 ]  │
│ ───────────────────────────────────────────────────────────────── │
│ ▶ 1. 工程结算书 *                                         ✅ 完成 │
│ ───────────────────────────────────────────────────────────────── │
│ ▼ 2. 审计结算报告 *                                     ⚠ 缺主文件 │
│    状态   (●已取得)  (○空缺)  (○不涉及)  (○其他)                  │
│    主文件 [ ⬆ 拖拽文件到此处，或 选择文件 ]                        │
│           ❗ 已取得必须上传主文件，否则无法提审                     │
│    摘要   [ 请输入资料摘要...                                   ] │
│    ▸ 更多（可选附件 / 提供人 / 提供时间 / 备注）                    │
│ ───────────────────────────────────────────────────────────────── │
│ ▼ 3. 第三方结算资料                           ✅ 完成  🤖 AI预填   │
│    状态   (○已取得)  (●空缺)  (○不涉及)  (○其他)                  │
│    摘要   [ 对方单位尚未出具，预计 2026-12 底补齐                ] │
│ ───────────────────────────────────────────────────────────────── │
│ 💬 也可直接在下方对话说「4~6都不涉及，原因是…」                    │
│                                [ 取消 ]  [ 暂存（1项未完成） ]     │
└───────────────────────────────────────────────────────────────────┘
```

**空间锚点与样式约束**：挂载于 `HitlActionDock.vue`（`max-w-4xl`）；主表单区 `max-h-[460px] overflow-y-auto thin-scroll`（确保 `1280x720` 下底脚按钮完全可见）；批量匹配弹层用 `<el-dialog width="640px" destroy-on-close>`；标签「🤖 AI预填」用 `bg-blue-50 text-blue-600 border border-blue-100 rounded-full px-2 py-0.5 text-[11px]`。

#### 3.3.3 端到端时序图

```mermaid
sequenceDiagram
    participant U as 申报人
    participant FE as FillFormCard
    participant UP as 业务上传接口
    participant BE as FillWizardController
    participant SVC as FillWizardService
    participant MAIN as 主后端台账接口
    participant AUD as ActionAuditLogger
    participant HITL as DecisionService
    participant LLM as declarant-fill

    U->>FE: 拖入主文件
    FE->>UP: 上传主文件
    UP-->>FE: 返回 fileUrl + fileName(联动切已取得)
    U->>FE: 填写摘要并点暂存
    FE->>BE: POST /api/fill/form/submit (decisionId + entries + commandId)
    BE->>SVC: 权限校验 + FillPatchMerger 合并与三道闸
    SVC->>MAIN: 调用台账 create/update 直接落库
    MAIN-->>SVC: 返回台账ID与批次号
    SVC->>AUD: 写 agentx_action_log (convId + decisionId + success=1)
    SVC->>HITL: 标记 ANSWERED 并唤醒等待线程
    BE-->>FE: 返回 200 (成功数 + warnings)
    FE->>FE: 清空 localStorage 草稿
    HITL-->>LLM: 唤醒 open_fill_form 返回暂存摘要
    LLM-->>U: 输出简短小结 + 刷新节点卡
```

#### 3.3.4 分层验收测试矩阵
- `TC-3.1 [单测/状态机]`：锁定行（`auditStatus=2`）被拒；非白名单字段被拒；`notApplicable=0` 无文件允许暂存并返回 warning；重复 `commandId` 幂等不重复写主后端。
- `TC-3.2 [前端E2E-Mock]`：上传延迟 1s 时，**反向断言：「暂存」按钮必须禁用**；切「空缺」主文件区立即隐藏；`/submit` 返回 500 时用户输入不丢失且不重复弹错误 Toast。
- `TC-3.3 [全链路E2E]`：上传主文件 + 可选附件 + 填不涉及后暂存，主后端台账入库成功，`agentx_action_log` 记录齐全且 `decision_id` 一致，LLM 小结与实际一致。

---

### 场景 4：边填边说（表单打开期间对话协同预填）

#### 3.4.1 大白话场景描述
`FILL_FORM` 卡片正处于 `EDITING` 时，用户在聊天框直接打字「4~6 都不涉及，本项目没有争议处理」。后端不拦截输入框，正常送入 LLM 并注入「当前正打开节点 X 的填报表单」上下文。LLM 判断属于补充字段，调 `prefill_fill_form(decisionId, patches)` 通过 SSE 推回当前表单（**不触发旧决策单 `SUPERSEDED`**）；若用户明确说「不填了/帮我查别的」，则走原 TakeOver 顶掉旧卡。

#### 3.4.2 状态机与界面契约
- 仅在 `formState === 'EDITING'` 下合并 SSE `FILL_FORM_PREFILL` 事件（`SUBMITTING` 时丢弃防竞态）；对应行自动展开并标「🤖 AI预填」，顶部提示「已预填 N 项，请核对后暂存 [撤销本次预填]」。
- **反向保护**：AI 预填绝不自动提交暂存，且不覆盖用户已手工上传的未保存主文件。

#### 3.4.3 端到端时序图

```mermaid
sequenceDiagram
    participant U as 申报人
    participant FE as FillFormCard
    participant LLM as declarant-fill
    participant TOOL as PrefillFillFormTool
    participant SSE as AgentStreamEvent

    Note over FE: FILL_FORM 卡片处于 EDITING
    U->>LLM: 4到6项都不涉及，原因是无争议处理
    LLM->>TOOL: 调 prefill_fill_form(decisionId, patches)
    TOOL->>TOOL: 校验 decisionId 仍为 PENDING + 类别匹配
    TOOL->>SSE: 推送 FILL_FORM_PREFILL (不建新单, 不触发 SUPERSEDED)
    SSE-->>FE: 合入第 4~6 行并高亮「🤖AI预填」
    LLM-->>U: 已预填第 4~6 项，核对后点暂存即可
    U->>FE: 核对无误点暂存(走场景3直写入库)
```

#### 3.4.4 分层验收测试矩阵
- `TC-4.1 [单测/状态机]`：`SUBMITTING` 态忽略预填事件；「撤销本次预填」精确回滚到预填前快照。
- `TC-4.2 [前端E2E-Mock]`：模拟 SSE 预填事件，**反向断言：页面不出现第二张表单卡，且不自动发 `/submit` 请求**；对应行展开并显示 `🤖AI预填`。
- `TC-4.3 [全链路E2E]`：口述预填 → 点暂存 → 主后端落库值一致；另测发无关话题确认触发原 TakeOver 置 `SUPERSEDED`。

---

## 四、生产级异常与边界场景（必查清单）

| 异常维度 | 触发场景 | 处理规则 | 界面表现 |
|---|---|---|---|
| **前端/视口/网络** | F5 刷新 / 弱网闪断 | 刷新通过 `GET /api/hitl/decisions/conversation` 恢复 PENDING 卡片；表单未暂存内容按 `fill_draft:{userId}:{nodeId}` 500ms 防抖写 `localStorage` | 卡片原样恢复；本地草稿较新时顶部出恢复提示条「[恢复] [丢弃]」 |
| **前端/视口/网络** | 双击连点提交/下一步 | FSM 进入 `SUBMITTING` / `LOADING_NEXT` 立即禁用按钮；后端用 `decisionId + commandId`（`uk_decision_cmd`）幂等 | 按钮 loading 禁点，重放请求直接返回首次成功结果 |
| **前端/视口/网络** | 超长文本 & 双视口适配 | `FillFormCard` 主区 `max-h-[460px]` 内部滚动；名称 `truncate` + `title` | `1440x900` 与 `1280x720` 均无横向溢出、按钮在视口内 |
| **时间/生命周期** | 离开超 30 分钟超时 | `DecisionService` 自动置 `EXPIRED`；`localStorage` 保留 24 小时 | 提示已过期并引导重开；重开后自动提示恢复本地草稿 |
| **服务端/基础设施** | 发版重启内存线程丢失 | 复用 HITL 慢路径 `MODE_NEED_RESUME`：`/submit` 落库标 `ANSWERED` 后，前端按 `NEED_RESUME` 发续跑唤醒 LLM | 无感续接，不卡死不丢数据 |
| **服务端/基础设施** | 主后端暂存超时(结果未知) | **严禁自动重试**；`ActionAuditLogger` 记 `success=0` + 异常，**不唤醒**决策单（保持 `PENDING`） | 停在 `SUBMIT_ERROR`，保留全部输入，红条提示刷新核对或重试 |
| **并发/安全/一致性** | 越权调 `/api/fill/*` | 强制 `HuaxiAuthContext` 取真人 `userId` + `FunctionPermissionChecker` 校验 `doc:project:file:fill` + 校验 `decision.ownerUserId == userId` | 一律 HTTP 403 |
| **并发/安全/一致性** | 非草稿态台账(审批中/已通过/驳回) | 复用 `ListFillNodesTool` 边界分支，开表与提交前校验台账状态 | 卡片内提示不可填报原因并禁用暂存 |

---

## 五、结合现有代码的改造映射清单

### 5.1 数据层（零 DDL 变更）
- `agentx_decision`：复用现有表，仅扩展 `type` 枚举 `FILL_LOCATOR` / `FILL_NODE` / `FILL_FORM`。
- `agentx_action_log`：复用现有表，表单直写入库时写 `conversation_id` + `decision_id` + `tool="fillFormSubmit"`。
- `agentx_monitor_trace` / `agentx_monitor_metric`：零改动；`MetricAggregateJob` 自动按新 `type` 聚合卡片次数与耗时。

### 5.2 后端层（`backend/data-agent-server/src/main/java/com/llmetor/dataagent/dataagent/`）
- **HITL 底座**：
  - 修改 `hitl/DecisionModels.java`：新增 `TYPE_FILL_LOCATOR`、`TYPE_FILL_NODE`、`TYPE_FILL_FORM` 及决策选项常量。
  - 修改 `hitl/DecisionService.java`：放行新类型状态流转（强制禁止 `allowSessionGrant`）；支持表单挂起期间识别 `prefill_fill_form` 不误触 `SUPERSEDED`。
- **填报业务与直调接口**：
  - 新增 `action/fill/FillWizardService.java`：抽取复用 `FillContextSupport`、`FillPatchMerger` 与主后端落库调用。
  - 新增 `action/fill/FillWizardController.java`（`@RequestMapping("/api/fill")`，严禁注册为 LLM 工具）：
    - `GET /locator/projects`、`GET /locator/phases`、`GET /locator/sub-stages`
    - `GET /nodes`、`GET /form`
    - `POST /form/submit`（权限校验 → 合并校验 → 主后端落库 → `ActionAuditLogger` → 唤醒 `DecisionService`）
  - 新增 `action/fill/FillEntityResolver.java`：三要素解析器。
  - 新增 `action/fill/OpenFillLocatorTool.java`、`OpenFillFormTool.java`、`PrefillFillFormTool.java`，注册到 `config/DataAgentToolsConfig.java`（仅授权给 `declarant-fill`）。

### 5.3 前端层（`frontend/src/`）
- 新增 `api/fillWizard.js`：封装 6 个 `/api/fill/*` 接口，统一带 `X-Conversation-Id`、`X-Decision-Id`；报错交由 `request.js` 拦截器统一处理（严禁页面 `catch` 重复弹 Toast）。
- 新增 `composables/useFormDraftCache.js`：`localStorage` 草稿读写与 24h 过期清理公共 Hook。
- 新增专用组件（严格遵循 `UI_DNA.md`，**单一互斥状态枚举驱动渲染**）：
  - `components/FillLocatorCard.vue`（状态：`locatorState`）
  - `components/FillNodeCard.vue`（状态：`nodeCardState`）
  - `components/FillFormCard.vue`（状态：`formState`）
  - `components/FillBatchUploadDialog.vue`（批量上传文件名相似度匹配弹层）
- 修改 `components/HitlActionDock.vue`：在 `cardComponent(type)` 中新增 `FILL_LOCATOR` / `FILL_NODE` / `FILL_FORM` 映射。
- 修改会话 SSE 监听处：透传 `FILL_FORM_PREFILL` 事件给当前活跃 `FillFormCard`。

### 5.4 SOP 层
- 修改 `backend/skills/declarant-fill/SKILL.md`：重写第 0~5 步，移除“对话分批收集协议”，改为“工具开卡 + 表单挂起期口述调 `prefill_fill_form`”；第 7 步提审保持不变。

---

## 六、分期实施路线（M1 ~ M4）

- [ ] **M1 · 后端底座与直调接口**：`FillWizardService` + `FillWizardController` + 权限/审计/日志埋点 + 单元测试（覆盖 `TC-3.1`）。
- [ ] **M2 · HITL 扩展与 3 个 Agent 工具**：`DecisionModels/Service` + `FillEntityResolver` + `OpenFillLocatorTool` / `OpenFillFormTool` / `PrefillFillFormTool` + 集成测试（覆盖 `TC-1.1`、`TC-2.1`、`TC-4.1`）。
- [ ] **M3 · 前端三张专用卡与上传联动**：`fillWizard.js` + `useFormDraftCache.js` + 4 个 Vue 组件 + `HitlActionDock.vue` 接入 + SSE 预填监听 + 前端 E2E-Mock 与双视口体检（覆盖 `TC-1.2`、`TC-2.2`、`TC-3.2`、`TC-4.2`）。
- [ ] **M4 · SOP 重写与全链路回归**：重写 `backend/skills/declarant-fill/SKILL.md` + 全链路 E2E 回归（覆盖 `TC-1.3`、`TC-2.3`、`TC-3.3`、`TC-4.3`）+ 监控中心三表对账（单节点 LLM 轮次稳定 4~5 轮）。

---

## 七、开发与视觉自测执行门禁（硬性交付标准，不满足禁止汇报完成）

1. **状态互斥验证**：对定位切步加载、文件上传中、表单提交中、SSE 预填并发等异步场景，必须通过模拟延迟的自动化测试验证“过程态反向断言”100% 通过（不该出现的元素绝不提前渲染、提交/上传中防重按钮必须禁用）。
2. **双视口前端布局体检**：在 **`1440x900`** 与 **`1280x720`** 两个视口下，使用真实浏览器注入正常数据、空数据与超长极端数据（50 字项目名/类别名 + 200 字摘要），逐项校验：
   - ① 无横向溢出（`scrollWidth <= clientWidth`）；
   - ② 无元素重叠遮挡；
   - ③ 底部主操作按钮（「下一步」「确认定位」「开始填写」「暂存」）完全在视口内；
   - ④ 卡片与下方聊天输入框同源对齐误差 `≤ 2px`；
   - ⑤ 控制台无 Error、无 404 资源、无重复错误 Toast、无对比度硬伤。
3. **视觉自审闭环（写审分离）**：对定位卡（步骤 1~3 / 草稿页签）、节点卡（必填未齐 / 全部就绪）、表单卡（展开编辑 / AI 预填高亮 / 批量匹配弹层 / 错误态）截取渲染图，按【对齐与间距 / 视觉层级 / 截断换行 / 与 `UI_DNA.md` 风格一致性】执行独立审查（优先使用独立 Sub-agent 挑刺），发现排版或审美缺陷必须修复并重新截图复验后方可交付。
4. **安全与观测对账门禁**：
   - 越权用户调用全部 `/api/fill/*` 返回 403；
   - 表单提交后核对 `agentx_action_log`、`agentx_decision` 与 `agentx_monitor_trace` 三表联动一致，且 `agentx_monitor_trace` 中无 `/api/fill/locator/*` 噪音记录。
