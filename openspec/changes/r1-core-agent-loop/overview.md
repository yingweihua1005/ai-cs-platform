# R1 导读：商用级 Agent 最小闭环

> **本文件是讲解性导读，不是规格。** 规格的唯一事实源是 `specs/**/spec.md`；
> 本文件不参与规格校验，但在 `openspec archive` 时随变更一起留档。
> HTML 由 `tools/render-docs.py` 从本文件与 `proposal.md` 生成，禁止手工编辑 HTML。

## 为什么有这一章

公司要的智能客服平台不是一次性 demo，而是按五次生产发布逐步演进的线上系统。R1 是第一次发布，
目标是交付一个**能独立上线的最小闭环**：用户提一个问题，系统经过完整守卫与上下文处理后，
由真实模型流式回答；必要时自主调用真实工具；全程可观测、可追溯、可在多实例下稳定运行。

这一章刻意**不做** RAG（R2）、多智能体编排（R3）、Langfuse（R4）、金标集评测（R5）。
能力界面收窄，是为了把工程底座一次做对——后面四章都在这个底座上增量，不推翻重来。

| | R1 的范围 |
|---|---|
| **交付** | 租户登录、异步轮次、SSE 流式、主/小模型网关、短期+长期记忆、会话摘要、输入守卫、Function Calling + MCP、企微智能机器人长连接、traceId+诊断落库、多实例高可用高并发 |
| **不交付** | RAG 检索、多智能体编排、Langfuse 面板、评测金标集、Apollo 配置中心 |
| **完成定义** | `tasks.md` 的 0~10 组全部完成，E2E 自测通过并输出测试报告，`openspec archive` 合入主规格 |
| **真实依赖** | 主模型 `gpt-6-luna`、小模型 `agnes-2.5-flash`、MCP server 8081、MySQL、Redis、Kafka、企微机器人 BotID+Secret |

## 能力地图：10 个 capability 怎么咬合

这 10 项不是 10 个并列功能，而是三层：

- **入口与身份** — `tenant-auth` 决定"你是谁、能看什么"；`wecom-channel` 把企微群里的 @ 提问变成同一套轮次提交。
- **执行主干** — `chat-turn` 管一轮的生命周期，`streaming-sse` 管怎么把过程推给客户端，
  `input-guard` 把住第一道门，`context-memory` 提供上下文，`model-gateway` 调模型，
  `tool-calling` 让模型能查真实业务数据。
- **横切底座** — `observability-baseline` 记录"这一轮到底怎么走的"；
  `multi-instance-ha` 不是第 10 个功能，而是**约束前面所有功能**的前提：任何跨请求状态必须共享存储，
  任何单例资源必须选主，任何容量边界必须有界并背压。

## 一轮对话的用户旅程

下面这张图把跨 capability 的主链路串起来。注意三个容易看错的地方：

1. **流式推送可能不在执行实例上**——SSE 连接和执行线程天然可能落在不同 Pod，所以实时事件走 Redis Pub/Sub，不是进程内回调。
2. **企微长连接的持连接实例只有一个**——但轮次执行经 Kafka 分发给任意实例，连接与执行解耦。
3. **终态顺序是硬约束**——先落库、再落诊断、最后发 Kafka 事件，否则消费侧读不到证据。

```svg
<svg viewBox="0 0 680 410" xmlns="http://www.w3.org/2000/svg" width="100%" role="img" aria-label="R1 一轮对话主链路">
  <defs>
    <marker id="ovArrow" viewBox="0 0 10 10" refX="9" refY="5" markerWidth="7" markerHeight="7" orient="auto-start-reverse">
      <path d="M 0 0 L 10 5 L 0 10 z" fill="#185FA5" stroke="none"/>
    </marker>
  </defs>
  <text x="24" y="20" font-family="sans-serif" font-size="15" font-weight="700" fill="#1f2329">R1 一轮对话主链路</text>

  <text x="24" y="40" font-family="sans-serif" font-size="11" fill="#4a515b">请求线程 · 同步</text>
  <rect x="24" y="48" width="176" height="54" rx="6" fill="#E6F1FB" stroke="#185FA5" stroke-width="1.5"/>
  <text x="112" y="70" text-anchor="middle" font-family="sans-serif" font-size="12" font-weight="700" fill="#0C447C">用户提问</text>
  <text x="112" y="88" text-anchor="middle" font-family="sans-serif" font-size="10.5" fill="#185FA5">HTTP / 企微 @机器人</text>
  <rect x="232" y="48" width="196" height="54" rx="6" fill="#E6F1FB" stroke="#185FA5" stroke-width="1.5"/>
  <text x="330" y="70" text-anchor="middle" font-family="sans-serif" font-size="12" font-weight="700" fill="#0C447C">鉴权 · 幂等 · 限流 · 租约</text>
  <text x="330" y="88" text-anchor="middle" font-family="sans-serif" font-size="10.5" fill="#185FA5">tenant-auth / chat-turn</text>
  <rect x="460" y="48" width="196" height="54" rx="6" fill="#E6F1FB" stroke="#185FA5" stroke-width="1.5"/>
  <text x="558" y="70" text-anchor="middle" font-family="sans-serif" font-size="12" font-weight="700" fill="#0C447C">落轮次 + 首事件</text>
  <text x="558" y="88" text-anchor="middle" font-family="sans-serif" font-size="10.5" fill="#185FA5">返回 turnId，异步执行</text>
  <line fill="none" x1="200" y1="75" x2="232" y2="75" stroke="#185FA5" stroke-width="1.5" marker-end="url(#ovArrow)"/>
  <line fill="none" x1="428" y1="75" x2="460" y2="75" stroke="#185FA5" stroke-width="1.5" marker-end="url(#ovArrow)"/>

  <text x="24" y="142" font-family="sans-serif" font-size="11" fill="#4a515b">后台执行线程 · 异步</text>
  <rect x="24" y="158" width="150" height="54" rx="6" fill="#E1F5EE" stroke="#0F6E56" stroke-width="1.5"/>
  <text x="99" y="180" text-anchor="middle" font-family="sans-serif" font-size="11.5" font-weight="700" fill="#085041">诊断采集器</text>
  <text x="99" y="198" text-anchor="middle" font-family="sans-serif" font-size="10" fill="#0F6E56">traceId + 出向作用域</text>
  <rect x="190" y="158" width="150" height="54" rx="6" fill="#E1F5EE" stroke="#0F6E56" stroke-width="1.5"/>
  <text x="265" y="180" text-anchor="middle" font-family="sans-serif" font-size="11.5" font-weight="700" fill="#085041">输入守卫</text>
  <text x="265" y="198" text-anchor="middle" font-family="sans-serif" font-size="10" fill="#0F6E56">规则快筛 + 语义复核</text>
  <rect x="356" y="158" width="150" height="54" rx="6" fill="#E1F5EE" stroke="#0F6E56" stroke-width="1.5"/>
  <text x="431" y="180" text-anchor="middle" font-family="sans-serif" font-size="11.5" font-weight="700" fill="#085041">上下文构建</text>
  <text x="431" y="198" text-anchor="middle" font-family="sans-serif" font-size="10" fill="#0F6E56">短期 / 长期 / 摘要</text>
  <rect x="522" y="158" width="134" height="54" rx="6" fill="#FAEEDA" stroke="#854F0B" stroke-width="1.5"/>
  <text x="589" y="180" text-anchor="middle" font-family="sans-serif" font-size="11.5" font-weight="700" fill="#633C06">模型流式</text>
  <text x="589" y="198" text-anchor="middle" font-family="sans-serif" font-size="10" fill="#854F0B">MCP 工具循环</text>
  <line fill="none" x1="174" y1="185" x2="190" y2="185" stroke="#185FA5" stroke-width="1.5" marker-end="url(#ovArrow)"/>
  <line fill="none" x1="340" y1="185" x2="356" y2="185" stroke="#185FA5" stroke-width="1.5" marker-end="url(#ovArrow)"/>
  <line fill="none" x1="506" y1="185" x2="522" y2="185" stroke="#185FA5" stroke-width="1.5" marker-end="url(#ovArrow)"/>
  <path d="M 558 102 V 130 H 99 V 158" fill="none" stroke="#185FA5" stroke-width="1.5" marker-end="url(#ovArrow)"/>

  <text x="24" y="252" font-family="sans-serif" font-size="11" fill="#4a515b">终态与推送</text>
  <rect x="24" y="268" width="190" height="54" rx="6" fill="#E6F1FB" stroke="#185FA5" stroke-width="1.5"/>
  <text x="119" y="290" text-anchor="middle" font-family="sans-serif" font-size="11.5" font-weight="700" fill="#0C447C">终态收口</text>
  <text x="119" y="308" text-anchor="middle" font-family="sans-serif" font-size="10" fill="#185FA5">落库 → 诊断 → Kafka</text>
  <rect x="240" y="268" width="190" height="54" rx="6" fill="#E6F1FB" stroke="#185FA5" stroke-width="1.5"/>
  <text x="335" y="290" text-anchor="middle" font-family="sans-serif" font-size="11.5" font-weight="700" fill="#0C447C">实时推送</text>
  <text x="335" y="308" text-anchor="middle" font-family="sans-serif" font-size="10" fill="#185FA5">Redis Pub/Sub + SSE</text>
  <rect x="456" y="268" width="200" height="54" rx="6" fill="#FAEEDA" stroke="#854F0B" stroke-width="1.5"/>
  <text x="556" y="290" text-anchor="middle" font-family="sans-serif" font-size="11.5" font-weight="700" fill="#633C06">企微流式适配</text>
  <text x="556" y="308" text-anchor="middle" font-family="sans-serif" font-size="10" fill="#854F0B">全量累加 · 节流 · finish</text>
  <line fill="none" x1="214" y1="295" x2="240" y2="295" stroke="#185FA5" stroke-width="1.5" marker-end="url(#ovArrow)"/>
  <line fill="none" x1="430" y1="295" x2="456" y2="295" stroke="#185FA5" stroke-width="1.5" marker-end="url(#ovArrow)"/>
  <path d="M 589 212 V 240 H 119 V 268" fill="none" stroke="#185FA5" stroke-width="1.5" marker-end="url(#ovArrow)"/>

  <rect x="24" y="342" width="632" height="52" rx="6" fill="#F3E8FD" stroke="#6B21A8" stroke-width="1.5"/>
  <text x="340" y="362" text-anchor="middle" font-family="sans-serif" font-size="11.5" font-weight="700" fill="#581C87">共享状态（任何跨实例一致的状态都在这里，不在 JVM 内存）</text>
  <text x="340" y="381" text-anchor="middle" font-family="sans-serif" font-size="10" fill="#6B21A8">MySQL：轮次/事件/诊断/记忆/账号　·　Redis：限流/租约/凭证/Pub-Sub/渠道映射　·　Kafka：终态事件/轮次分发/流式回传</text>
</svg>
```

## 四个关键设计取舍

**1. 为什么提交和回答分开？**
`POST /api/turns` 立即返回 turnId，真正的模型执行丢进有界线程池。这样 HTTP 连接不会被长推理占住，
流式过程通过 SSE 单独订阅。代价是链路变长，所以必须有事件持久化和断线续读——这正是 `turn_event` 表存在的原因。

**2. 为什么不用数据库轮询推 SSE？**
300ms 级轮询在 N 个并发订阅下会产生约 N×3.3 QPS 的查询放大。实时走 Redis Pub/Sub，
数据库只在断线续读时低频兜底，查询量与订阅数解耦。这是高并发硬要求，不是性能优化选项。

**3. 为什么企微渠道要选主 + 解耦？**
官方规定同一机器人同时只能有一条有效长连接，多 Pod 各自建连会互相踢抢。所以用 Redis 租约选主。
但持连接实例是单点，若它一挂就把执行也绑死，整个渠道就废了——因此入站经 Kafka 分发给任意实例执行，
流式结果再回传给持连接实例推送。

**4. 为什么区分 fail-fast 和 fail-closed？**
平台用配置的客户端 ID 区分同名工具。模型和诊断看到 `main-mcp__get_order`，服务端收到 `get_order`。
MCP 启动连接允许在有限次数内恢复，耗尽后启动失败。企微连接不可达必须明确报错，静默降级会让模型编造结果或用户消息黑洞；
Redis / MySQL 不可达必须 **fail-closed**（拒绝提交并摘流量），因为限流、租约、幂等都依赖它们，绕过就状态失控；
Kafka / Pub-Sub 不可达可以**降级继续**，因为终态事实源是数据库，MQ 只是通知通道。

**5. 为什么有两条对话入口（分离式 + 合并式）？**
两种形态各有不可替代的场景，平台**并存两条独立链路**，按客户端选用：

- **分离式**（`POST /api/turns` + `GET /events?after=N`）：异步执行 + 事件落库 + Pub/Sub + 补漏。
  服务于断线续读、多消费者、渠道回调（企微入站根本没有"等答案的连接"可绑）。
- **合并式**（`POST /api/turns/stream`，Coze/Dify stream 风格）：执行与连接生命周期绑定，
  delta 直接写响应体，**无事件设施**——没有订阅动作，"订阅落后于发布"的竞态从结构上消除。
  服务于网页 / App 的低延迟极简入口。

两条链路共享同一智能体与会话记忆（交替提问可互相接续）、`turn` 表终态落库、限流、租约、
幂等键；实现上完全独立（`TurnService`/`TurnStreamService` vs `TurnChatService`），互不影响。
详细的形态对照见 `design.md` §4.2a。

## 怎么读这套文档

建议按这个顺序，不要从规格开始：

1. **本文（导读）** — 先建立整体心智模型。
2. **`proposal.md`** — 看 Why、改动范围、影响面、非功能需求。
3. **`specs/`** — 按依赖顺序读：`tenant-auth` → `chat-turn` → `streaming-sse` → `model-gateway`
   → `context-memory` → `input-guard` → `tool-calling` → `wecom-channel` → `observability-baseline`
   → `multi-instance-ha`。重点看每条 Requirement 下的 Given/When/Then 场景。
4. **`design.md`** — 看具体怎么实现、表结构、多实例语义、降级矩阵、风险。
5. **`tasks.md`** — 看可执行任务与验收追溯关系。
6. **`docs/R1-测试报告.md`** — 实现完成后才生成，逐项标注"已端到端验证 / 仅验证局部 / 未验证"。

## 术语速查

| 术语 | 含义 |
|---|---|
| `Capability` | OpenSpec 的能力分组，一个 capability 对应一份规格文件 |
| `Requirement` | 一条规范性要求，正文用 SHALL / MUST 表达强制程度 |
| `Scenario` | 一条 Given/When/Then 验收场景，每条 Requirement 至少一条 |
| `AT-*` | 验收场景编号，用于把需求追溯到可执行测试 |
| **fail-fast** | 关键依赖缺失时启动即失败，不静默降级成"可用"假象 |
| **fail-closed** | 共享存储故障时拒绝服务而非放行，避免状态失控 |
| **墙钟并集** | 并行节点耗时按区间并集统计，避免累加值误导"哪一段慢" |

## 还没定的事

`design.md` §9 的容量绝对值（集群并发轮次数、提交吞吐、首字与完整轮次 P95、可用性目标、
单实例并发基线）需要拍板后才能做压测验收。规格与验收方式已按"有界容量 + 明确背压 + 压测验收"写好，
不依赖具体数值就能执行；但测试报告的通过阈值需要这些数字。
