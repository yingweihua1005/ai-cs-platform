# Design: R3 意图路由与多智能体编排

> 状态：**技术方案，待确认**。确认前不进入实现阶段。
> 事实源：`proposal.md`（需求与边界）、`specs/intent-routing`、`specs/agent-orchestration`（验收契约）。

## 1. 总体形态与决策依据

**确定性意图路由 + 1 主 Agent + N 领域 Agent + 应用层混合意图并行编排**。

派活（意图识别、路由、并行、超时、汇总、槽位门）全部由代码决定；模型只在领域内做
工具选择与表达。**不引入动态 spawn、Agent 互调、辩论协同。**

依据（三类来源）：

| 来源 | 结论 |
|---|---|
| 业界调研（`research-intent-recognition.md`） | 头部平台（Decagon AOP / Sierra 星座 / 瓴羊分域）全是"流程驱动 + 专职 agent 节点"，自由多 agent 协商在生产客服环境几乎不存在 |
| 旧商用平台代码（customer-service-agent） | 该形态经真实流量验证；两个已知缺口：工具边界只靠 prompt（`DomainAgentRegistry.java:35-36`）、混合编排只判 `domainCount>1` 丢 GENERAL 诉求（`AgentTurnRunner.java:481-482`） |
| 本工程 R1 底座 | 轮次生命周期、幂等、事件落库、诊断树、多实例红线全部就位，编排是其上的一层，不需要动底座 |

**与旧平台的差异（本方案三处优化）**：

1. 工具边界动态化：域绑 server（连接级），工具集从 tools/list 动态全量注册——修正初版
   "yml 工具名白名单"的错误（它把 server 实现细节变成平台配置，见 §2 D-R3-1）；
2. GENERAL 作为并行子任务参与编排（补"领域+通用知识"缺口）；
3. 旧平台踩坑经验（槽位×意图 4 个耦合点）固化为 spec Scenario，不依赖注释口口相传。

## 2. 领域划分（基于 2026-12-07 16:26 实测 tools/list）

MCP server 实测 9 工具（证据：tools/list 响应全文已存档，示例订单号 ORD-202611-0014）：

| 领域 Agent | 绑定 server | 意图标签 |
|---|---|---|
| `order-agent` | main-mcp | ORDER（含物流轨迹：get_order 返回物流段） |
| `ticket-agent` | main-mcp | TICKET |
| `geo-agent` | main-mcp | GEO / WEATHER |
| 主 Agent（main） | main-mcp（全部） | GENERAL / CHITCHAT / 兜底 |

设计要点：

- **域绑 server、不绑工具名（D-R3-1 决策修正）**：领域的配置资产是路由知识
  （意图标签 → 域 → 哪些 server），工具清单是 server 的实现细节，不是平台配置。
  初版方案曾设计“yml 工具名白名单 + 缺失 fail-fast”，用户评审指出这把 server 的实现细节
  绑进平台部署配置：server 加工具 → 功能静默缺失；server 删工具 → 平台启动失败
  （可用性事故）。**已废弃，教训固化为红线：工具名不进配置、不进代码。**
- **工具层动态**：领域 Agent 启动时对所绑 server 的 tools/list 全量注册（SDK 原生能力：
  `McpClientManager.registerMcpClient(wrapper, includeList, excludeList)`）；
  server 增减工具 → 平台重启自动跟随，配置零变更。
- **fail-fast 锚连接不锚工具名**：所绑 server 不可达 → 启动失败（沿用 §6）；工具名存在性
  不参与启动校验；exclude-tools 引用不存在的工具名仅 WARN（配置过期提示）。
- **当前单 server 的域间边界如实交代**：3 个域绑同一个 server，域间工具边界当前由
  sysPrompt 约束（旧平台形态）；真实多 server 到来（订单/工单各自独立 server）后，
  域绑 server 自动获得物理边界，零改造。
- **物流不单列领域**：实测 get_order 返回已含物流轨迹，LOGISTICS 标签映射到 order-agent。
- **主 Agent 绑全部 server**：兜底角色必须能处理任何被错误路由或组合的问题。
- **maxIters**：领域 Agent 默认 6（查询类场景 2~3 轮工具调用足够，收紧止损）；主 Agent 维持 10。

## 3. 执行链路（单标签 vs 混合）

```text
                          ┌────────────────────────────────────────────┐
 用户输入 → 输入守卫 → INTENT 意图识别（规则多标签）                          │
                          │  └ 槽位解析：当前句正则 → 会话上下文 → 回写     │
                          ├ 单标签：寒暄短路？─是→ 模板话术收口（安全线：   │
                          │           仅 GENERAL 且无关键槽位）             │
                          ├ ROUTE：单标签直达                                     │
                          │   ORDER/TICKET/GEO→领域Agent；GENERAL→主Agent  │
                          └ 多标签：MixedIntentOrchestrator                      │
                              ├ 分支A: order-agent（缺号→分支澄清话术）        │
                              ├ 分支B: ticket-agent（虚拟线程并行）            │
                              └ 分支C: 主Agent（GENERAL 诉求）                 │
                              → 分支独立超时/降级 → 模板拼接 → 输出守卫(1次)   │
                              → 统一 final（子任务期不推 delta）               │
```

插入点：三条轮次链路（TurnService / TurnStreamService / TurnChatService）在守卫后、
Runtime 执行前统一插入路由层；总开关关闭时该层短路直通（行为逐字节回退 R1）。

## 4. 意图与槽位机制明细（6 项，含旧平台证据出处）

### 4.1 识别两层结构

- **第一层 规则多标签**：关键词有序表（yml 配置）匹配，一句可多标签；零命中 = GENERAL。
  规则命中即终判，不调模型——零成本零延迟。
- **第二层 小模型补判**：仅当「规则零命中 **且** 句子依赖上文」触发。触发判据：
  句含指代词（它/这个/那单/对/还有…）、承接词开头、极短句（≤10 字）且订单号来自上下文。
  补判只补标签不推翻规则；超时 2.5s 或失败退让规则结果。**这是兜底位，不是必经位**。

### 4.2 槽位与意图是同一结果对象的两个维度

`IntentResult { List<String> tags; String orderNo; Source orderNoSource; }`
（当前句 / 上下文 / 无）。解析顺序：当前句正则 → 会话上文兜底 → 回写。路由、编排、
Agent 注入（focusHint/orderNoHint）消费同一对象——不存在"意图层一份槽位、执行层另一份"
的双真相源。

### 4.3 会话上下文订单号

- 读取来源：本会话最近 N 轮（默认 5）用户消息，从 turn 表读（多实例一致，不驻 JVM）。
- 写入时机：每轮用户消息含订单号时由路由层顺手记录（不额外写路径），落 turn 表既有列。

### 4.4 寒暄短路安全线

允许跳过模型的三个条件**同时**成立：规则标签仅 GENERAL、无任何关键槽位、无订单号
（含上下文来源）。任一不满足 → 走正常链路。旧平台证据：`AgentTurnRunner.java:346-355`，
"到哪了"这种极短句误短路成寒暄就是这个坑。

### 4.5 双路槽位抽取

| 槽位 | 规则路径 | LLM 路径 | 权威 |
|---|---|---|---|
| 订单号（强格式） | 正则 | 允许但仅校验 | **正则**，LLM 不得覆盖（错一位查错单） |
| 城市名（弱格式） | 词典/关键词 | 结构化抽取 | LLM 优先（"上海那边"正则抓不住） |

LLM 抽取触发条件：规则抽取失败 **且** 句含槽位信号（问句含域关键词）。非每轮调用——
寒暄轮不得白烧 LLM。失败/超时回退正则/关键词结果。旧平台证据：`AgentTurnRunner.java:822-834`。

### 4.6 槽位门按分支拦截

混合轮缺订单号：只拦 requiresOrderNo 的分支（该分支回澄清话术参与汇总），其余分支照常。
单标签缺号且非列表意图：整轮前置澄清，不启动 Agent、不调 MCP、无模型调用。
旧平台证据：`AgentTurnRunner.java:683-700`（分支拦截）、`:563-580`（整轮拦截）。

## 5. 领域 Agent 与 Toolkit 构建

每个领域 Agent 独立 HarnessAgent（复用 R1 装配模式：stateStore / filesystem / middleware
全部同配置），差异只在：sysPrompt（领域话术+澄清策略）、所绑 server、maxIters。

构建流程（启动期一次性，D-R3-1 修正后）：

1. 逐个 mcp-client 握手注册：`toolkit.registerMcpClient(wrapper).block()`
   （任一不可达 → 启动失败，沿用 §6 fail-fast，锚定连接层）；
2. 领域 Agent 的 Toolkit = 其绑定 server 的**全部动态注册工具**（不含任何静态工具名判断）；
3. exclude-tools（默认空）在注册后过滤，引用不存在工具名仅 WARN——server 有权单边增删
   工具，配置过期不是启动事故；
4. 动态注册的全部工具保留 IdentityGuardedTool / TracedTool 包装（不绕过安全层）；
5. 工具集在启动期构建快照；server 运行期增减工具需重启生效（运行期热刷新留后续优化，
   McpClientManager 的 registerMcpClient/removeMcpClient 具备该能力）。

**多 MCP server 配置形态（第一天就绪）**：`ai.cs.mcp.clients[]` 列表，每项 id + base-url +
timeout + caller-secret；领域绑 client id，可绑多个；新增 server = 配置加一项，新增领域 =
配置加一段，均零代码。

**会话状态设计（对齐旧平台 DomainAgentRegistry）**：领域 Agent 与主 Agent **共享同一
AgentStateStore**（同一 sessionId 空间）——混合轮里"订单分支查到的上下文"主 Agent 后续轮次
可见，不产生分裂记忆。各 Agent 的 workspace/filesystem 同理共享（isolationScope=USER）。

**意图层上下文 vs 主模型会话状态**：意图层只读 turn 表（消息原文），不维护独立会话状态机；
补判的小模型调用是无状态单轮调用。不存在第二个"真相源"。

## 6. 混合编排器

- 虚拟线程并行（每分支一个，JDK21）；分支上限 3，超出截断并记诊断（防一句话无限放大）。
- 每分支独立超时 15s：超时分支取消、以降级话术参与汇总（不取消其他分支、不失败整轮）。
- 汇总：按标签顺序（配置顺序）模板拼接，**不调 LLM 润色**（可复现、可回归、省一次调用）。
- 子任务期间不推 text_delta，汇总后统一 final（多股流交错污染前端——旧平台实测教训）。
- 输出守卫只在汇总点执行一次（防多分支重复打码/复核导致指标翻倍）。

## 7. 流式与落库

- turn 表迁移：`intent`（多标签逗号分隔）、`routed_agent`、`slot_order_no` 列（V5 迁移）。
- 事件：`subtask_started` / `subtask_finished`（seq 续用全局单调，复用 TurnEventPublisher）。
- 诊断树：INTENT（标签+触发源）→ 槽位（来源）→ [INTENT_CTX（补判原因+结果）] → ROUTE
  （路由目标）→ [SUBTASK（分支标签+状态）→ TOOL …]。
- 指标：aics_intent_rule_hit_total{tag}、aics_intent_ctx_resolve_total{trigger}、
  aics_orchestration_branch_total{tag,status}、aics_slot_gate_total{tag}。

## 8. 失败降级矩阵

| 故障点 | 行为 | 依据 |
|---|---|---|
| 规则分类异常 | 捕获 → GENERAL + 告警，轮次继续 | 意图是增强不是门禁 |
| 小模型补判超时/失败 | 退让规则结果，不阻断 | 旁路降级 |
| LLM 槽位抽取失败/超时 | 回退正则/关键词结果 | 旁路降级 |
| 会话上下文订单号读取失败 | 视为无上下文号，走澄清 | 存储 DB，无 JVM 态 |
| 领域 Agent 执行异常 | 单标签轮：整轮失败收口；混合轮：分支降级话术 | 故障域隔离 |
| 分支超时 | 取消该分支，降级话术参与汇总 | 不拖累其他分支 |
| 汇总后输出守卫失败 | 按 R1 守卫拦截语义收口 | 沿用 §5 |
| MCP server 连接不可达 | 启动失败（沿用 §6 fail-fast） | 无工具静默启动是红线 |
| exclude-tools 引用缺失工具名 | WARN 日志，不阻断启动 | server 单边变更不是平台事故 |
| server 运行期增减工具 | 本次进程内快照不变，重启跟随 | 热刷新留后续（§5） |

## 9. 多实例语义

- 编排器状态 = 请求内（per-turn 虚拟线程 + 并发结构），随轮次生灭——不需要分布式锁；
- 会话上下文订单号、意图结果落库 → 跨实例可见；
- 工具集在启动期从所绑 server 动态构建快照，每实例各自握手 tools/list（与 R1 一致）；
- 无全局资源竞争（无选主新增、无 Redis 新键）；
- 双实例 E2E 为验收必测项（判据见 tasks）。

## 10. 易混机制对比

| 机制 | 谁决策 | 时机 | 本设计归属 |
|---|---|---|---|
| 意图路由 | 代码规则（+LLM 兜底） | 守卫后、进模型前，每轮 | IntentRouter |
| 上下文补判 | 触发判据=代码，结果=小模型 | 仅"零命中+依赖上文"轮 | IntentRouter 内 |
| 工具循环 | 模型 | 领域/主 Agent 内部 | HarnessAgent 原有能力 |
| 混合并行编排 | 代码 | 仅多标签轮 | MixedIntentOrchestrator |
| 子 Agent 派生 | 模型 | 运行时 | **禁用**（disableSubagents） |
| 槽位门 | 代码 | 分支启动前 | Orchestrator / 单标签链路 |
| 寒暄短路 | 代码 | 意图识别后 | 单标签链路（安全线四条件） |

## 11. 配置清单（AiCsProperties：Mcp 段升级 + Agent 嵌套段）

```yaml
ai.cs.mcp:
  clients:                          # 多 server 列表（替代单数 base-url，迁移任务见 tasks）
    - id: main-mcp
      base-url: ${AICS_MCP_BASE_URL:http://127.0.0.1:8081/mcp}
      endpoint: ${AICS_MCP_ENDPOINT:}
      timeout-ms: 15000
      caller-secret: ${AICS_MCP_CALLER_SECRET:}

ai.cs.agent:
  multi-agent:
    enabled: false                  # 总开关：false=R1 行为逐字节回退
    mixed-intent-enabled: false
    max-subtasks: 3
    subtask-timeout-seconds: 15
  intent:
    context-resolve-timeout-ms: 2500
    slot-llm-enabled: true
    context-order-window: 5         # 会话上文读最近 N 轮用户消息
  domains:                          # 路由知识：标签→域→server；不含工具名
    - id: order
      tags: [ORDER, LOGISTICS]
      mcp-clients: [main-mcp]
      exclude-tools: []             # 可选排除，默认空
    - id: ticket
      tags: [TICKET]
      mcp-clients: [main-mcp]
    - id: geo
      tags: [GEO, WEATHER]
      mcp-clients: [main-mcp]
```

**红线（D-R3-1）**：domains 配置里出现具体工具名 = 设计错误；工具集的唯一来源是所绑
server 的 tools/list。

## 12. 边界与不做

- 不做 RAG（R2 顺延；GENERAL 暂由主 Agent 上下文回答 + "不得编造平台政策/流程" prompt 硬约束）；
- 不做写操作工具与 HITL（现有 9 工具全只读；写操作+确认流留后续）；
- 不做意图置信度阈值路由（工具规模不需要；R5 金标集数据再评估）；
- 不做意图识别模型微调/训练；
- 前端不追求新交互形态（混合轮统一 final，现有对话页天然兼容）。

## 13. 预计代码落点（实现阶段以此为准绳）

新增包 `com.ai.agent.intent`（IntentRouter、IntentCategory、ContextIntentResolver、
SlotExtractor、IntentResult）、`com.ai.agent.DomainAgentRegistry`、
`com.ai.agent.MixedIntentOrchestrator`；修改：AiCsProperties（Agent 嵌套段）、
HarnessAgentRuntime（按角色构建多 Agent）、三条轮次链路（插入路由层）、
DiagnosticRecorder（新节点）、V5 迁移、application.yml。实现完成时交付按文件/类变更清单。
