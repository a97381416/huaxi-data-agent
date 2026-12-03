# 审核专员 Agent「盲审」体验问题排查与主/子 Agent 优化评估

> **日期**：2026-12-01  
> **复现账号**：`manager / 123456`  
> **复现提问**：「我要处理任务」  
> **涉及模块**：主路由 Agent（`DodoAgent`）、审核审批专员子 Agent（`reviewer-workflow`）、审核工具集（`action/review/*`）、前端 HITL 交互底栏与抽屉（`HitlActionDock` / `HitlQuestionCard` / `SubAgentCard` / `SubAgentDrawer`）

---

## 一、问题现象与直接根因

### 1.1 现象描述
审核员使用 `manager` 登录并在主对话框发送「我要处理任务」后：
- **右侧子 Agent 详情抽屉**（默认折叠，需手动点击“查看详情”打开）：审核审批专员已经调用 `getReviewDetail` 查询了任务 `2127612083531583490`，并输出了任务状态确认表（任务名、提交人、台账批次、流程类型、我的角色、会签位置、待审条目概览）。
- **左侧主对话区**：主 Agent 仅输出了一句“好的，交给审核审批专员为您拉起办理流程。”，紧接着展示一个折叠的 `SubAgentCard`（仅提示“已在卡片中发起交互确认，等待您操作后继续…”），底栏直接弹出通用问卷卡 `HitlQuestionCard`（Q1. 请选择审核结论：审批通过 / 部分通过 / 驳回退回发起人修改 / 驳回退回上级节点 / 其他）。
- **用户体验痛点**：主界面**完全没有呈现任何待审任务详情、条目内容或附件信息**，审核员被迫在看不见审什么的情况下直接点选审核结论（“盲审”）。

### 1.2 架构层根因（信息与决策撕裂）
在多 Agent 模式（`multi`）下，主 Agent（`DodoAgent`）通过 `SubAgentTool` 委派给审核专员子 Agent 时，存在结构性错位：
1. **展示内容被隔离在抽屉里**：子 Agent 执行过程中产生的 Markdown 正文（`subSteps`）默认仅渲染在右侧 `SubAgentDrawer.vue`，主对话流中的 `SubAgentCard.vue` 在 HITL 等待态下仅展示一行固定文案。
2. **决策卡片却弹在主界面底栏**：审核专员的 SOP（`backend/skills/reviewer-workflow/SKILL.md`）沿用了单 Agent 时代的“先在正文输出全景表，再调 `ask_user_question`”模式。调用 `ask_user_question` 会同步阻塞子 Agent，**此时子 Agent 尚未返回，主 Agent 根本没有机会把任务详情汇总输出到主对话区**，前端 `HitlActionDock.vue` 却已将只含一行截断标题的 `HitlQuestionCard.vue` 顶到了最前端。

---

## 二、从审核员视角出发的全链路优化清单

### 🔴 P0 级（阻断级体验与合规痛点，必须优先解决）

#### 1. 消除「盲审」：让待审全景与审核操作同屏呈现（主界面 + 卡片层）
- **现状痛点**：
  - 资料填报专员已完成专用向导卡片改造（`FillLocatorCard` / `FillNodeCard` / `FillFormCard`），业务上下文与操作高度一体；而审核专员仍停留在通用问卷卡 `HitlQuestionCard`，卡片中不包含待审条目、提交人、摘要、审批轨迹等任何业务上下文。
- **涉及代码**：
  - `frontend/src/components/SubAgentCard.vue`
  - `frontend/src/components/HitlActionDock.vue`
  - `frontend/src/components/HitlQuestionCard.vue`
  - `backend/data-agent-server/src/main/java/com/llmetor/dataagent/dataagent/hitl/AskUserQuestionTool.java`
- **优化建议**：
  - **短期快修（跨子 Agent 通用）**：
    1. 当子 Agent 进入 `isHitlPaused` 等待态时，在主对话流 `SubAgentCard.vue` 下方**自动透出子 Agent 触发 HITL 前输出的最后一段正文**（支持折叠/展开，默认展开）。
    2. 或为 `AskUserQuestionTool` 增加可选参数 `contextMarkdown` / `detailTable`，直接在问答卡顶部渲染精简只读业务上下文区。
  - **中期治本（推荐，对齐填报工作台标准）**：
    1. 新增审核专用卡片工具 `open_review_workbench(taskId)` + 前端专用组件 `ReviewWorkbenchCard.vue`（挂入 `HitlActionDock.vue`）。
    2. **上审下决一体化布局**：上半区直接展示任务头（项目/批次/提交人/流程类型/我的角色/会签位置）+ 待审条目表（类别、文件、状态、摘要、上次 PM 意见）+ 可展开的审批轨迹；下半区直接执行通过 / 部分通过 / 驳回、填写意见、选择下级审批人。

#### 2. 补齐「原始附件在线预览 / 下载」与 AI 辅助初审能力（审核工具层）
- **现状痛点**：
  - `GetReviewDetailTool.java`（`L129-L141`）仅返回 `fileName`（文件名）和申报人自填的 `summary`（摘要），**未返回文件预览或下载入口**。
  - 真实审核场景下，审核员必须能查看原始附件正文（盖章页、签发日期、核心金额/条款等）才能签字担责，不能仅凭文件名和摘要盲审。
- **涉及代码**：
  - `backend/data-agent-server/src/main/java/com/llmetor/dataagent/dataagent/action/review/GetReviewDetailTool.java`
- **优化建议**：
  1. 在 `getReviewDetail`（及后续审核工作台接口）中透出每条资料的 `fileId` / 预览下载链接，支持前端一键在线预览（PDF/图片）或下载原件。
  2. 提供 **AI 辅助核验**：支持审核员点击或口头要求“帮我核对第 1 个文件是否盖章/摘要和正文是否一致”，调用 `analyzeFile` 读取附件正文并输出合规初筛要点。

#### 3. 修复高危授权卡的信息缺失与“数字 ID”显示缺陷（审核写工具层）
- **现状痛点（代码级问题）**：
  1. **下级审批人显示纯数字 ID**：`ApproveTaskTool.java`（`L202`、`L431`）中 `approverNames = String.join("、", normalized)` 实际拼接的是用户 ID 列表（如 `1024、1025`），导致 L3 红色 `PERMISSION` 授权卡和审批回报文案里展示的是纯数字 ID，而非「姓名（部门）」。
  2. **红卡缺失 PM 逐条意见与部分通过明细**：`ApproveTaskTool.java`（`L428-L433`）的 `KeyParamItem` 未包含 PM 逐条意见；`PartialApproveLedgerTool.java`（`L237-L242`）的红卡仅展示“通过 X 条、退回 Y 条”，未列出具体哪几条通过、哪几条退回及退回原因，审核员在最后签字确认前无法核对明细。
- **涉及代码**：
  - `backend/data-agent-server/src/main/java/com/llmetor/dataagent/dataagent/action/review/ApproveTaskTool.java`
  - `backend/data-agent-server/src/main/java/com/llmetor/dataagent/dataagent/action/review/PartialApproveLedgerTool.java`
- **优化建议**：
  1. 特殊流程选下级审批人时反查并展示真实「姓名（部门）」。
  2. 在 L3 授权卡中透出完整的 PM 逐条意见或部分通过逐条判定摘要，确保“所见即所签”。

---

### 🟠 P1 级（高频效率与交互体验痛点）

#### 4. 压缩多卡串联链路，消除无效选项与重复打字（审核 SOP & 卡片层）
- **现状痛点**：
  - **串联卡片过多**：一次完整审核常需连续经过 2~4 张卡片（选任务卡 → 2~3 步问答卡 → PM 补逐条意见 / `confirm_plan` 确认卡 → L3 红色 `PERMISSION` 授权卡），中间夹杂多轮 LLM 等待。
  - **展示非法/无效选项**：当前为常规流程的首个审核节点、无上级节点，Q1 依然展示了「驳回退回上级节点」，点选后走到 `rejectTask` 才报错打回。
  - **部分通过交互繁琐**：选了「部分通过」后，需要在 Q2 纯文本框内手工输入“第 2 条退回原因 xxx”，容易打错序号，且需二次解析再弹 `confirm_plan`。
  - **常规通过缺少默认值预填**：Q2 意见未强制传入 `defaultValue: "通过。"`，常规通过仍需手工打字。
- **涉及代码**：
  - `backend/skills/reviewer-workflow/SKILL.md`
  - `frontend/src/components/HitlQuestionCard.vue`
- **优化建议**：
  1. **动态裁剪选项**：按 `approve-chain` 长度裁剪驳回选项（链长 ≤ 2 时隐藏“退回上级/指定节点”）；待审条目 ≤ 1 时隐藏“部分通过”。
  2. **意见预填与快捷短语**：常规通过默认预填 `defaultValue: "通过。"`，并提供常用意见快捷标签。
  3. **工作台直连减卡**：若落地 `ReviewWorkbenchCard`，部分通过可直接在表格行内勾选「通过/退回」并填意见，点击提交后弹一次轻量二次确认即直连后端落库，省掉多轮 LLM 转译与重复弹卡。

#### 5. 治理审核专员子 Agent“刷新偷懒”与缺少风险预审提示（审核专员子 Agent）
- **现状痛点**：
  - **复现实锤**：右侧抽屉中，子 Agent 重新调用 `getReviewDetail` 后，将 3 条待审条目压缩成了表格里的一行摘要（`已取得 3 个 | 空缺 0 | 不涉及 0 (rowNo 1 ...)`），**未按 SOP 要求逐行展示文件名、摘要与上次 PM 意见**，也未展示审批轨迹。
  - **缺少主动风险提示**：对于存在「空缺项」或「二次重提（上次被驳回/部分通过）」的任务，子 Agent 仅做字段搬运，没有主动标红风险点或对比上次驳回意见。
- **涉及代码**：
  - `backend/data-agent-server/src/main/java/com/llmetor/dataagent/dataagent/agent/SubAgentRegistry.java`（`L195-L212`）
  - `backend/skills/reviewer-workflow/SKILL.md`（`L51-L70`）
- **优化建议**：
  1. 在 `SubAgentRegistry` 与 `reviewer-workflow/SKILL.md` 中加固硬约束：拉起审核操作前必须完整逐行展示待审条目表（含文件名、状态、摘要、上次 PM 意见）与审批轨迹，严禁合并省略。
  2. 增加**审核风险速览**：自动高亮「存在 N 项空缺需重点核对理由」「本任务为驳回重提，上次驳回原因为 xxx」「特殊流程通过后需指定下级会签」等关键信息。

#### 6. 优化主 Agent 意图分流与“卡片挂起期”对话协同（主 Agent 层）
- **现状痛点**：
  1. **主 Agent 越权加戏**：用户仅说“我要处理任务”，主 Agent 委派时却擅自追加了「请拉起审核办理卡片」，违反了 `DodoAgent.java`（`L92`）中“严禁替专员规定是否弹卡”的铁律，诱发子 Agent 急于弹卡而省略展示。
  2. **多角色模糊意图分流不够稳**：`manager` 等账号可能同时存在「待我审核（`approval`）」与「被驳回待我重提（`submitter`）」两类待办，泛泛提问“我要处理任务”时若盲目单派审核专员，易漏掉重提任务。
  3. **缺少卡片挂起期对话协同**：填报专员在 `DodoAgent.java`（`L94`、`L415`）已有 `<当前正打开的资料填报表单>`（`buildActiveFillFormPrompt`）协同机制，支持边看表单边口述预填；而审核卡片挂起时**没有任何上下文注入**，审核员中途想追问历史记录或让 AI 润色驳回意见，发消息容易直接将当前卡片 `SUPERSEDED` 作废。
- **涉及代码**：
  - `backend/data-agent-server/src/main/java/com/llmetor/dataagent/dataagent/agent/DodoAgent.java`
- **优化建议**：
  1. 严格收紧主 Agent 委派 Prompt：原样转述用户意图，禁止自行添加“拉起卡片”等执行指令。
  2. 若落地审核工作台卡片，参照 `buildActiveFillFormPrompt` 增加 `<当前正打开的审核工作台>` 挂起态上下文注入，支持审核员在卡片打开期间向 AI 追问附件细节或润色驳回意见并回填到表单，不作废当前待审卡片。

---

### 🟡 P2 级（待办效率与细节打磨）

#### 7. 待审列表信息补全与“连续审核”闭环（工具与流程层）
- **现状痛点**：
  - `ListReviewTasksTool.java`（`L79-L110`）未返回**提交人、优先级/紧急程度、已等待时长**，且超过 `ENRICH_LIMIT = 10` 条后不再富化流程类型；`ReviewSupport.java`（`L116-L145`）每次定位任务都会扫描 `pageSize=200` 的全量分页，待办较多时存在性能瓶颈。
  - 单条审核办结后，缺少“剩余待审 N 条，是否直接审下一条”的顺滑连审引导。
- **涉及代码**：
  - `backend/data-agent-server/src/main/java/com/llmetor/dataagent/dataagent/action/review/ListReviewTasksTool.java`
  - `backend/data-agent-server/src/main/java/com/llmetor/dataagent/dataagent/action/review/ReviewSupport.java`
- **优化建议**：
  1. 待审列表补充提交人、紧急标识、停留天数，优先展示紧急/停留最久任务。
  2. 单条审批完成后主动播报剩余待审数量，并提供一键继续审下一条的快捷引导。

---

## 三、分阶段落地建议

| 阶段 | 核心交付项 | 解决的问题 | 预估改动量 |
|---|---|---|---|
| **第一阶段：快速止血** | 1. 子 Agent HITL 挂起时将最后一段正文（待审详情表）自动透出到主对话流；<br>2. 修复 `ApproveTaskTool` 下级审批人显示纯 ID、红卡补齐逐条 PM 意见与部分通过明细；<br>3. 加固 `reviewer-workflow` SOP：禁止合并省略待审条目表、按审批链动态裁剪驳回选项、通过默认预填意见；<br>4. 约束主 Agent 严禁擅自追加“请拉起卡片”。 | 立即消除“盲审”体验，修复 ID 裸露与无效选项问题 | 小（1~2 天，前端展示增强 + 后端小修 + Prompt 调优） |
| **第二阶段：工作台升级** | 对齐填报专员 `FillFormCard` 范式，建设专用 **审核工作台卡片（`ReviewWorkbenchCard`）**：<br>1. 审阅全景（含**原始附件在线预览/下载**）+ 逐条判定 + 意见填写 + 选下级审批人同屏闭环；<br>2. 支持卡片挂起期与主对话框协同（AI 预审文件、润色驳回意见）。 | 根治多卡串联、无法预览附件、部分通过难填等深层痛点 | 中（复用现有 HITL 底座与填报卡片交互规范） |
