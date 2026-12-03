# 长期记忆主动存档（`memory_save`）与管理页手动新增实施方案

> **目标**：补齐长期记忆「用户显式主动存档」能力——在对话中支持 `memory_save` 工具实时落库 L1 并异步维护 L2/L3，同时在「我的记忆」管理页补齐 `POST /api/memory/atoms` 手动新增便签闭环，解决稳态期自动蒸馏延迟与用户需要即时确认的痛点。

---

## 一、背景与现状差距

当前长期记忆（`backend/data-agent-memory`）已实现两类自动写入与两类读取：
- **自动写入**：① 会话终态（`MemoryCaptureCollector` → `MemoryCaptureDispatcher`）按暖启动 `[1, 2, 4]` / 稳态每 `5` 轮触发蒸馏；② `MemorySweepJob` 每 `120s` 扫描空闲超 `600s` 的会话兜底。
- **读取召回**：① `MemoryPromptContributor` 开机注入 L3 画像 + Top-3 L2 目录；② `MemoryToolProvider` 挂载 `memory_search`、`memory_read_scene`、`memory_search_history` 三个只读工具。
- **人工管理**：`MemoryController`（`/api/memory/**`）支持画像编辑、L1 便签修改/删除、L2 场景删除与一键清空，但**缺少手动新增 L1 便签接口**。

**存在痛点**：
1. **稳态期时效延迟**：会话进入稳态后每 5 轮才蒸馏一次，用户第 5 轮明确表达“记住：老王一号就是南三高速”并立即新开窗口验证时，记忆尚未落库。
2. **缺少明确回执**：纯靠后台异步盲提，无法当场向用户确认“已记住并归类到某场景”。
3. **管理页 CRUD 不完整**：L1 原子便签列表目前仅支持查/改/删，不支持手动新增。

---

## 二、总体设计原则

| 维度 | 后台自动蒸馏（保留不变） | `memory_save` 主动存档（新增） | 管理页手动新增（新增） |
|---|---|---|---|
| **触发条件** | 隐含偏好、习惯、上下文自然沉淀 | 用户**显式要求记住/修改偏好** | 用户在 `/memory` 页面点击「新增记忆」 |
| **L1 写入方式** | 异步队列批量提取 + 冲突四决策 | **同步落库 L1**（复用冲突四决策） | **同步落库 L1**（复用同一写入逻辑） |
| **L2 / L3 维护** | 同批次流水线内完成 | **0ms 异步派发**到 `MemoryCaptureDispatcher` | **0ms 异步派发**到 `MemoryCaptureDispatcher` |
| **缓存一致性** | 蒸馏后按需清理 | 写入后立即 `evictByUser` | 写入后立即 `evictByUser` |
| **单轮限流** | 无（终态触发） | **独立计数器** `maxSaveCallsPerTurn = 2` | 不受对话轮次限流影响 |

---

## 三、核心交互时序

```mermaid
sequenceDiagram
    participant U as 用户
    participant A as 主路由 / 子Agent
    participant T as MemorySaveTool
    participant P as PgNativeLongTermMemory
    participant D as MemoryDistillPipeline
    participant Q as MemoryCaptureDispatcher(异步)

    U->>A: "记住：老王一号就是南三高速"
    A->>T: memory_save(content, atomType, sceneName, global)
    T->>T: 1. RunnableParams 提取可信 tenantId/userId/agentCode
    T->>T: 2. 独立限流校验 (MemoryToolGuard: save:<turnKey>, 上限 2)
    T->>T: 3. 热开关校验 & MemoryQualityFilter 合法性校验
    T->>P: saveAtom(scope, request)
    P->>D: saveExplicitAtom(...) [获取 64 分段用户锁]
    D->>D: 4. searchAtoms(topK) 召回相似旧便签
    D->>D: 5. applyConflictDecision (store/update/merge/skip) + op_log
    D-->>P: SaveAtomResult (含 action, atomId, touchedScene)
    P->>P: 6. bootstrapCache.evictByUser(tenantId, userId)
    P->>Q: 7. submitSceneMaintenance(tenantId, userId, scope, sceneName)
    P-->>T: SaveAtomResult
    T-->>A: JSON 回执
    A-->>U: "已记住，归类在【项目简称映射】，后续会自动识别。"
    Q-->>D: 后台异步执行 aggregateScene + enforceL2SceneBudget + maybeRewritePersona
```

---

## 四、后端详细设计

### 4.1 统一 SPI 与 DTO（`data-agent-memory/spi`）

1. **新增 `SaveAtomRequest.java`**（record）：
   - `String content`：便签正文（必填，截断上限 500 字符）
   - `String atomType`：`persona` / `instruction` / `episodic`（默认 `instruction`）
   - `String sceneName`：归属场景名（可选，空时默认 `"通用偏好"`，截断上限 80 字符）
   - `String background`：补充上下文说明（可选，截断上限 300 字符）
   - `int priority`：权重 `1..100`（`memory_save` 默认 `85`，手动新增默认 `90`）
   - `boolean runConflictCheck`：是否走 L1 冲突四决策（`memory_save` 为 `true`；管理页手动新增可选 `false` 直接落库或 `true` 智能去重，建议默认 `true` 防重复）
   - `String source`：来源标记（`"explicit_tool"` 或 `"manual_ui"`，用于 `op_log` 审计区分）
   - `String sourceConvId` / `String sourceSessionId`：来源会话 ID（工具调用时从 `MemoryScope` 带入，手动新增可为空）

2. **新增 `SaveAtomResult.java`**（record）：
   - `boolean saved`：是否实际发生写入/更新（`skip` 时也为 `true` 或通过 `action="skip"` 区分，建议 `saved = !"rejected".equals(action)`）
   - `String action`：`store` / `update` / `merge` / `skip`
   - `String atomId`：生效的便签 ID（`skip` 时为被命中的旧便签 `targetId`）
   - `String agentScope`：实际落库域（`global` 或具体 `agentCode`）
   - `String atomType`
   - `String sceneName`
   - `String content`
   - `String message`：可读回执摘要

3. **扩展 `LongTermMemoryPort.java` & `NoopLongTermMemory.java`**：
   - 新增方法：`SaveAtomResult saveAtom(MemoryScope scope, SaveAtomRequest request);`
   - `NoopLongTermMemory` 返回 `SaveAtomResult.disabled()`（`saved=false, action="disabled"`）。

---

### 4.2 配置扩展与单轮独立限流（`MemoryProperties` & `MemoryToolGuard`）

1. **`MemoryProperties.Recall` 新增字段**：
   ```java
   /** 单轮 memory_save 主动存档调用硬上限（独立计数，不与检索工具共用配额） */
   private int maxSaveCallsPerTurn = 2;
   ```
   对应 `application.yml` 补充：
   ```yaml
   data-agent:
     memory:
       recall:
         max-save-calls-per-turn: 2
   ```

2. **`MemoryToolGuard` 独立计数方式**：
   - 现有 `MemoryToolGuard.tryAcquire(turnKey, maxCalls)` 基于传入 `key` 分桶计数。
   - **检索工具**（`MemorySearchTool` / `MemoryReadSceneTool` / `MemorySearchHistoryTool`）继续使用 `"read:" + turnKey`（或保持原 `turnKey`），上限 `maxToolCallsPerTurn (3)`。
   - **`MemorySaveTool`** 使用独立 key `"save:" + turnKey`，上限 `maxSaveCallsPerTurn (2)`。
   - **效果**：检索与保存配额互不抢占，即使模型本轮已经调用了 3 次 `memory_search`，只要用户明确要求“记住这个结论”，仍可触发 `memory_save`。

---

### 4.3 `MemorySaveTool` 工具实现（`data-agent-memory/tools/MemorySaveTool.java`）

- **工具名称**：`memory_save`
- **工具描述**：
  > 将用户明确要求记住的个人偏好、统计口径、项目简称别名或工作约束立即存入长期记忆（L1）。仅在用户明确表达“记住/以后都/帮我存下/改一下习惯”时调用；严禁保存实时业务数值、合同金额、待办数量或他人隐私明细。
- **入参 JSON Schema**：
  - `content`（string，必填）
  - `atomType`（string，enum: `["persona", "instruction", "episodic"]`，可选，默认 `"instruction"`）
  - `sceneName`（string，可选，默认 `"通用偏好"`）
  - `background`（string，可选）
  - `global`（boolean，可选，默认 `true`；为 `false` 时按当前 `agentCode` 落入垂类域，若当前是 `router`/`single` 则仍为 `global`）
- **安全与降级校验顺序**：
  1. 解析 JSON 参数，校验 `content` 非空；
  2. 调用 `MemoryQualityFilter.isValidAtomCandidate(content)` 校验（拦截空串、`********` 脱敏符、过短/无意义文本）；
  3. 从 `ToolContext` 通过 `MemoryToolContextHelper.resolveScope(toolContext, tenantResolver, true)` 提取可信 `tenantId`、`userId`、`agentCode`、`convId`（**绝不信任 LLM 传入的身份字段**）；
  4. 校验 `memoryPort.isEffectiveEnabled(scope.tenantId(), scope.userId())`，关闭时返回 `{"saved":false,"disabled":true,"message":"长期记忆已关闭"}`；
  5. 校验 `guard.tryAcquire("save:" + MemoryToolContextHelper.resolveTurnKey(toolContext), properties.getRecall().getMaxSaveCallsPerTurn())`，超限时返回 `{"saved":false,"message":"本轮记忆保存次数已达上限"}`；
  6. 构造 `SaveAtomRequest` 调用 `memoryPort.saveAtom(...)`，返回结构化 JSON 回执；异常时 Fail-Open 返回 `{"saved":false,"error":"记忆保存降级失败"}`。

---

### 4.4 `MemoryDistillPipeline` 与 `PgNativeLongTermMemory` 写入逻辑

1. **在 `MemoryDistillPipeline` 新增两个方法**：
   - `public SaveAtomResult saveExplicitAtom(MemoryScope scope, SaveAtomRequest request)`：
     - 加用户分段锁 `lockFor(tenantId, userId)`；
     - 确定 `agentScope`（`global` 或具体子域）；
     - 若 `request.runConflictCheck()` 为 `true`，先调用 `memoryPort.searchAtoms(searchScope, content, conflictTopK)` 召回已有相似活跃便签，再复用 `applyConflictDecision(...)` 执行四决策（`store / update / merge / skip`）；
     - 为避免静默丢弃，需微调 `applyConflictDecision` 返回值（或新增内部结果记录 `ConflictOutcome(String action, String atomId, String sceneName, String finalContent)`），以便精确返回 `atomId` 和 `action` 给前端与工具回执；
     - 若 `applyConflictDecision` 返回空（例如 `skip`），返回被命中的相似便签 ID 与 `action="skip"`。
   - `public void maintainSceneAndPersona(String tenantId, String userId, String agentScope, String sceneName)`：
     - 加用户分段锁 `lockFor(tenantId, userId)`；
     - 依次调用现有的 `aggregateScene(...)`、`enforceL2SceneBudget(...)`、`maybeRewritePersona(...)`；
     - 在调用后执行 `bootstrapCache.evictByUser(tenantId, userId)`，确保新 L2/L3 摘要对后续新会话立即可见。

2. **在 `MemoryCaptureDispatcher` 新增异步维护方法**：
   - `public void submitSceneMaintenance(String tenantId, String userId, String agentScope, String sceneName)`：
     - 复用现有的有界线程池（`memory-distill`），0ms 异步提交 `pipeline.maintainSceneAndPersona(...)`，异常自吞不影响主对话。

3. **在 `PgNativeLongTermMemory` 实现 `saveAtom`**：
   - 检查 `isEffectiveEnabled` 和 `distillPipeline != null`；
   - 同步调用 `distillPipeline.saveExplicitAtom(scope, request)` 完成 L1 落库；
   - 立即 `bootstrapCache.evictByUser(scope.tenantId(), scope.userId())`；
   - 若产生了有效的 `store` / `update` / `merge` 且 `captureDispatcher != null`，异步投递 `captureDispatcher.submitSceneMaintenance(...)`。

4. **在 `MemoryAutoConfiguration` 完成注入**：
   - 在 `memoryDistillPipeline(...)` 或 `memoryCaptureDispatcher(...)` Bean 创建后，调用 `memoryPort.setDistillPipeline(pipeline)`（沿用现有 `setCaptureDispatcher` 的 Setter 模式，避免构造函数循环依赖）。

---

### 4.5 提示词与工具挂载（`MemoryToolProvider` & `MemoryPromptTemplates`）

1. **`MemoryToolProvider`**：
   - 在构造器中将 `MemorySaveTool` 加入 `tools` 列表（共 4 个工具），受 `isEffectiveEnabled` 与 `policy.isMountTools()` 统一控制。
2. **`MemoryPromptTemplates.formatBootstrapBlock`**：
   - 在 `if (toolsMounted)` 的工具指南区块补充：
     ```text
     - 仅当用户**明确要求记住**某个偏好、口径规范或项目简称（如“记住…/以后都按…”）时，调用 `memory_save` 立即存档并告知用户已记住；隐含习惯无需调用，后台会自动沉淀。
     ```
   - 保持同会话内 `MemoryBootstrapCache` 快照完全静态不变，不破坏 Prompt Cache。

---

### 4.6 管理端手动新增接口（`PgMemoryManagementService` & `MemoryController`）

1. **`PgMemoryManagementService` 新增 `createAtom(...)`**：
   - 参数：`tenantId, userId, agentScope, atomType, sceneName, content, background, priority`；
   - 校验 `content` 非空及质量过滤（拦截脱敏符 `********`）；
   - 通过 `memoryPort.saveAtom(scope, request)`（`source = "manual_ui"`，`priority` 默认 `90`）落库，复用冲突去重、向量化、`ContentTokens` 分词、审计日志及异步 L2/L3 刷新；
   - 查回新/更新后的 `AtomVO` 返回给前端。
2. **`MemoryController` 新增 `POST /api/memory/atoms`**：
   - 接收 `CreateAtomRequest(String agentScope, String atomType, String sceneName, String content, String background, Integer priority)`；
   - 返回 `R<PgMemoryManagementService.AtomVO>`（`IllegalArgumentException` 返回 `R.fail(...)`）。

---

## 五、前端详细设计（`frontend/src/api/memory.js` & `MemoryManageView.vue`）

1. **`frontend/src/api/memory.js`**：
   - 新增 `createMemoryAtom(payload, mock = false)`：
     - 真实模式：`request.post('/api/memory/atoms', payload)`；
     - Mock 模式：向 `mockState.atoms` 头部插入一条模拟便签（`id: 'atc_mock_' + Date.now()`），并追加一条 `opLogs` 记录。

2. **`frontend/src/views/MemoryManageView.vue`**：
   - **Tab 3「L1 原子便签」工具栏右侧**新增主按钮：`+ 新增记忆`；
   - **复用现有 `atomDialogVisible` 弹窗**，支持「新增 / 编辑」双模式（通过 `atomDialogMode: 'create' | 'edit'` 区分）：
     - 新增模式下展示「所属领域 (`agentScope`)」「记忆类型 (`atomType`)」「归属场景 (`sceneName`)」「便签正文 (`content`)」「背景说明 (`background`)」「优先级 (`priority`)」；
     - 编辑模式保持现有字段不变；
     - 提交保存后刷新 `loadAtoms()`、`loadOverview()`，并根据后端返回的 `action`（如合并/更新/新增）给出明确 `ElMessage.success` 提示。

---

## 六、精确改造文件清单

### 后端（`backend/data-agent-memory` & `backend/data-agent-server`）
1. `backend/data-agent-memory/.../spi/SaveAtomRequest.java`（新增）
2. `backend/data-agent-memory/.../spi/SaveAtomResult.java`（新增）
3. `backend/data-agent-memory/.../spi/LongTermMemoryPort.java`（新增 `saveAtom`）
4. `backend/data-agent-memory/.../adapter/noop/NoopLongTermMemory.java`（实现 `saveAtom`）
5. `backend/data-agent-memory/.../config/MemoryProperties.java`（`Recall` 新增 `maxSaveCallsPerTurn = 2`）
6. `backend/data-agent-memory/.../tools/MemorySaveTool.java`（新增）
7. `backend/data-agent-memory/.../hook/MemoryToolProvider.java`（注册 `MemorySaveTool`）
8. `backend/data-agent-memory/.../service/MemoryPromptTemplates.java`（补充 `memory_save` 使用指南）
9. `backend/data-agent-memory/.../adapter/pgnative/MemoryDistillPipeline.java`（新增 `saveExplicitAtom`、`maintainSceneAndPersona` 及结构化冲突返回）
10. `backend/data-agent-memory/.../adapter/pgnative/MemoryCaptureDispatcher.java`（新增 `submitSceneMaintenance`）
11. `backend/data-agent-memory/.../adapter/pgnative/PgNativeLongTermMemory.java`（注入 `pipeline` 并实现 `saveAtom`）
12. `backend/data-agent-memory/.../config/MemoryAutoConfiguration.java`（装配 `memoryPort.setDistillPipeline(pipeline)`）
13. `backend/data-agent-memory/.../adapter/pgnative/PgMemoryManagementService.java`（新增 `createAtom`）
14. `backend/data-agent-server/.../dataagent/memory/MemoryController.java`（新增 `POST /api/memory/atoms`）
15. `backend/data-agent-server/src/main/resources/application.yml`（补充 `max-save-calls-per-turn: 2`）

### 前端（`frontend`）
16. `frontend/src/api/memory.js`（新增 `createMemoryAtom` 及 Mock 支持）
17. `frontend/src/views/MemoryManageView.vue`（L1 列表增加「新增记忆」按钮与新增/编辑双态弹窗）

### 测试
18. `backend/data-agent-memory/src/test/.../PgNativeMemoryIntegrationH2Test.java`（补充 `saveAtom` 集成测试）
19. `backend/data-agent-memory/src/test/.../MemorySaveToolTest.java`（新增：独立限流、质量过滤、热开关关闭、正常落库回执单测）

---

## 七、验证与验收标准

1. **后端单元测试**：运行 `mvn test -pl data-agent-memory` 全绿，覆盖：
   - 显式 `saveAtom` 首次写入 `store` 落库 + `op_log` 审计记录；
   - 重复/冲突内容触发 `update` / `merge` / `skip`，终态自动蒸馏不重复写入；
   - `MemorySaveTool` 独立限流（`maxSaveCallsPerTurn = 2`），且不占用 `memory_search` 的 `3` 次检索配额；
   - 包含 `********` 脱敏符或空内容被 `MemoryQualityFilter` 拦截；
   - 个人/全局热开关关闭时返回 `disabled=true` 且不落库。
2. **前端构建与 Mock 验证**：运行 `npm run build` 无报错；`/memory?mock=1` 下「新增记忆」弹窗可正常创建并展示在 L1 列表。
3. **端到端对话验收**：
   - 在对话中发送“记住：老王一号项目就是南三高速公路项目”，模型调用 `memory_save` 并当场回复确认；
   - 立即新开对话窗口询问“老王一号项目进度”，无需等待 5 轮或 10 分钟兜底，即可通过 `memory_search` 命中映射并完成查询。
