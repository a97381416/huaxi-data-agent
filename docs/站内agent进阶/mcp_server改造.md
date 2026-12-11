# `data-agent-server` 引入 MCP（Streamable HTTP）架构改造设计方案

## 1. 背景与改造目标

### 1.1 现状分析
* **技术栈**：前端 `data-agent-front`（Vue 3）+ 后端 `data-agent-server`（官方 Spring AI + 自封装 ReAct 循环）。
* **执行链路**：用户提问 → 主路由 Agent 意图识别与转发 → 子 Agent（`Sub-Agent as Tool`）→ 调用进程内 Java `@Tool` 方法 → 结果逐级汇总返回。
* **核心痛点**：工具实现与主服务强耦合在同一个 Java 进程内，工具的新增、修改与发布强依赖主服务重启发版，难以独立演进、跨项目复用或接入异构服务能力。

### 1.2 改造目标与架构决策
在**不破坏现有主路由与子 Agent 编排逻辑**的前提下，平滑引入 MCP（Model Context Protocol）携带 Tools 的标准架构：
1. **先行范围**：先拆出内部业务工具跑通端到端链路，暂不强依赖外部生态。
2. **演进策略**：采用**混合共存模式**（保留核心本地 `@Tool` + 迁移小部分工具至独立 MCP Server），跑通后再分批外迁。
3. **挂载方式**：由底座统一纳管所有本地与 MCP 工具，运行时按子 Agent 标识**动态装配**。
4. **安全鉴权**：采用**用户 Token 全链路透传**，保障工具调用具备与当前登录人一致的数据权限。
5. **通信协议**：采用 **Streamable HTTP** 独立微服务模式，一步到位适配生产集群环境。

---

## 2. 总体目标架构

核心改造思路是在“子 Agent 的 ReAct 循环”与“具体工具实现”之间引入一层**统一工具装配层（Tool Hub）**。在 Spring AI 体系下，本地 `@Tool` 与远程 MCP 工具均会被抽象为统一的 `ToolCallback`，从而实现**对 ReAct 推理循环完全透明**。

```text
[data-agent-front (Vue 3)]
         |  HTTP + Authorization: Bearer <User-Token>
         v
+------------------------------------------------------------------------+
|  data-agent-server (Spring AI + 自封装 ReActAgent)                       |
|                                                                        |
|  [Auth Filter] ---> 提取 Token 写入全链路上下文 (TransmittableThreadLocal)  |
|                                                                        |
|  [主路由 Agent] ---> 转发任务 ---> [业务子 Agent (ReAct 循环)]              |
|                                         |                              |
|                              1. 按 subAgentId 申请工具清单                |
|                                         v                              |
|                       +-----------------------------------+            |
|                       | 动态装配器 (AgentToolAssembler)    |            |
|                       |  (合并、按配置过滤、重名互斥、灰度切换) |            |
|                       +--------+-----------------+--------+            |
|                                |                 |                     |
|                       [本地 Tool 池]      [MCP Client 管理中心]          |
|                       (现有 @Tool)        (SyncMcpToolCallbackProvider) |
|                                                  |                     |
|                              2. 拦截出站请求注入 User-Token               |
|                              (McpSyncHttpClientRequestCustomizer)      |
+--------------------------------------------------|---------------------+
                                                   | Streamable HTTP
                                                   | (JSON-RPC 2.0 + Header Token)
                                                   v
+------------------------------------------------------------------------+
|  独立内部服务：data-mcp-server-biz (Spring Boot + MCP Server WebMVC)     |
|  [Token 鉴权过滤器] -> 解析 UserContext -> 执行业务 @Tool -> 返回结构化结果  |
+------------------------------------------------------------------------+
```

---

## 3. 核心模块详细设计

### 3.1 独立 MCP Server 拆分（Streamable HTTP）
新建独立微服务（如 `data-mcp-server-biz`），承接首批外迁的内部业务工具：
* **服务端配置**：引入 `spring-ai-starter-mcp-server-webmvc`，配置协议为 `spring.ai.mcp.server.protocol=STREAMABLE`。
* **代码平滑迁移**：直接将原有 `@Tool` Bean 迁移至该服务，通过 `MethodToolCallbackProvider` 注册暴露，原有参数注解、描述信息与返回结构几乎零改动。
* **客户端接入**：在 `data-agent-server` 引入 `spring-ai-starter-mcp-client`，通过配置集中管理各内部 MCP Server 的 Streamable HTTP 端点（`spring.ai.mcp.client.streamable-http.connections.<serverName>.url`）。

### 3.2 统一工具注册中心（`UnifiedToolRegistry`）
负责屏蔽底层工具来源差异，统一维护全局可用工具池：
* **本地来源（`source=LOCAL`）**：应用启动时扫描保留在 `data-agent-server` 内的 `@Tool` Bean，转换为 `Map<String, ToolCallback>`。
* **MCP 来源（`source=MCP`）**：通过 Spring AI 提供的 `SyncMcpToolCallbackProvider` 拉取各 MCP Server 暴露的工具列表，结合 `McpToolFilter` 按 Server 名称或工具域前缀进行分组归类。
* **热刷新能力**：提供主动刷新入口（如 `/internal/mcp/refresh`）及轻量级定时同步机制（或监听 `notifications/tools/list_changed` 事件），确保 MCP Server 发版新增/修改工具后，无需重启主服务即可生效。

### 3.3 动态装配器（`AgentToolAssembler`）
作为底座统一纳管与子 Agent 之间的核心枢纽，`AgentToolAssembler` 负责在每次会话或任务启动时，按需为指定子 Agent 装配最终的 `List<ToolCallback>`。

#### 1. 路由绑定表设计
维护一份轻量级映射配置（初期可置于 `application.yml`，后续平滑迁移至 Nacos/数据库实现可视化动态下发）：

```yaml
agent-tools:
  ledger-sub-agent:
    local:
      - "queryLocalCache"
    mcp:
      - "biz-server:queryProjectLedger"
      - "biz-server:checkNodeStatus"
  audit-sub-agent:
    local:
      - "runPreAuditRule"
    mcp:
      - "biz-server:*" # 支持通配符按域批量授权
```

#### 2. 核心装配职责
* **按需合并与权限裁剪**：根据 `subAgentCode` 及当前用户上下文，从 `UnifiedToolRegistry` 中精确提取允许使用的本地工具与 MCP 工具，避免将全量工具注入大模型上下文导致 Token 浪费与意图干扰。
* **灰度切换与一键回滚**：在混合迁移期，当某个本地 `@Tool` 迁移至 MCP Server 后，只需在绑定表中将其从 `local` 列表移至 `mcp` 列表，即可实现无代码修改的灰度切流与瞬时回滚。
* **重名冲突检测与互斥**：在装配阶段强制校验同一次请求内的工具名唯一性。若同时存在同名本地工具与 MCP 工具，严格按配置优先级取舍并输出告警日志，杜绝框架层报错或随机覆盖。
* **统一异常兜底包装**：在返回给子 Agent 前，为远程 MCP `ToolCallback` 统一套一层装饰器（Decorator），捕获网络超时、连接拒绝或 5xx 异常，转换为大模型可理解的结构化提示文本（如 `"工具 xxx 暂时不可用，请告知用户稍后重试，勿重复盲目调用"`），防止 ReAct 陷入死循环。

### 3.4 自封装 ReAct 循环的最小化改造
现有自封装 ReAct 循环无需重构推理逻辑，仅需调整工具注入入口：
1. **动态获取**：将原先直接注入的固定工具 Bean，替换为调用 `agentToolAssembler.assemble(subAgentCode, currentUser)`。
2. **注入配置**：将返回的 `List<ToolCallback>` 注入当次请求的 `ToolCallingChatOptions` 中。后续模型决策、工具回调执行、结果拼装与多轮迭代逻辑保持不变。

### 3.5 Token 全链路透传方案
采用**“入口捕获 + 跨线程上下文 + 出站拦截注入”**三段式设计：
1. **入口捕获（`data-agent-server`）**：在 Web Filter/Interceptor 中提取前端请求头中的 `Authorization`（及租户 ID、TraceId），存入 `AuthContextHolder`。**必须使用阿里 `TransmittableThreadLocal`（TTL）替代原生 `ThreadLocal`**，避免子 Agent 异步/线程池调度时丢失用户上下文。
2. **出站注入（MCP Client 侧）**：注册 `McpSyncHttpClientRequestCustomizer` Bean，在每次 MCP Client 发起 HTTP 请求前，从 `AuthContextHolder` 读取当前用户的 Token，动态写入 `Authorization` 请求头。
3. **服务端验权（MCP Server 侧）**：MCP Server 复用现有 JWT/Token 校验过滤器，解析当前登录人身份与数据权限范围，再执行具体业务逻辑。

---

## 4. 生产级工程治理与避坑指南

| 风险场景 | 根因分析 | 推荐解决方案 |
| :--- | :--- | :--- |
| **1. 启动握手报 401** | MCP Client 默认在主服务启动时发 `initialize` 和 `tools/list`，此时无用户登录请求，透传 Token 为空。 | 采用**双轨鉴权**：MCP Server 对 `initialize` 与 `tools/list` 放行或校验固定内部服务密钥（API Key），仅对 `tools/call` 强制校验用户 Token；同时可配置 `spring.ai.mcp.client.initialized=false` 避免启动强依赖。 |
| **2. 混合期工具重名冲突** | 迁移过渡期内，本地与 MCP Server 同时存在同名工具，导致 Spring AI 报错或覆盖。 | MCP 侧工具统一加域前缀（如 `biz__query_ledger`），并在 `AgentToolAssembler` 中做严格去重与配置优先级校验。 |
| **3. 多实例 Session 漂移** | Streamable HTTP 默认维护有状态的 `Mcp-Session-Id`，MCP Server 扩容多节点后负载均衡会导致 Session 失效。 | 内部工具型 MCP Server 若无需服务端主动推送通知，优先配置为 **Stateless（无状态）模式**；若需有状态，则在网关层基于 `Mcp-Session-Id` 做粘性路由。 |
| **4. 慢接口拖死 ReAct 循环** | 远程 HTTP 抖动或宕机导致子 Agent 长时间阻塞，甚至触发大模型反复重试。 | 显式配置短超时（如 connect 3s / read 15~30s），配合 `AgentToolAssembler` 的异常兜底装饰器将超时转为明确提示语返回给模型。 |
| **5. 工具变更无法热生效** | 主服务仅在启动时拉取一次 `tools/list` 并永久缓存，失去解耦发版优势。 | 在 `UnifiedToolRegistry` 中落地手动刷新接口 `/internal/mcp/refresh` + 定时刷新或事件监听机制。 |

---

## 5. 分阶段落地与验证计划

1. **阶段一：单点跑通（独立验证）**
   * 挑选 1~2 个**纯只读、且强依赖当前用户数据权限**的现有 `@Tool`，迁入新建的 `data-mcp-server-biz`。
   * 使用 Postman 或 MCP Inspector 验证 Streamable HTTP 端点的 `tools/list` 以及携带不同用户 Token 的 `tools/call` 权限隔离效果。
2. **阶段二：混合联调（端到端验证）**
   * 在 `data-agent-server` 落地 `UnifiedToolRegistry`、`AgentToolAssembler` 与 `McpSyncHttpClientRequestCustomizer`。
   * 选定一个业务子 Agent，同时为其装配“1 个本地 `@Tool` + 1 个远程 MCP Tool”，使用两个不同权限账号完成完整对话测试，验证路由、ReAct 多步推理及 Token 透传全链路正常。
3. **阶段三：治理加固与分批外迁**
   * 补齐超时兜底装饰器、全链路耗时与来源审计日志（区分 `LOCAL` / `MCP`）以及热刷新机制。
   * 运行稳定后，按业务域逐步将剩余工具外迁至对应的 MCP Server。