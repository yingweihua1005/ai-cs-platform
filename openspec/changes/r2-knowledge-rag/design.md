# Design: R2 知识检索接入（RAG）

> 状态：**技术方案，待确认**。确认前不进入实现阶段。
> 事实源：`proposal.md`（需求与边界）、`specs/knowledge-retrieval`、`specs/agent-orchestration`（验收契约）。

## 1. 术语与归属（先定义，避免与既有概念混淆）

本变更引入 **3 个新术语**。它们与工程里已有的相似概念必须区分清楚——R1/R3 已经出现过
「记忆工具」「召回」「注入」等多个近义机制，混淆会直接导致实现错位。

| 术语 | 精确定义 | 归属子系统 | 与相似术语的区分 |
|---|---|---|---|
| **知识检索**（knowledge retrieval） | 按 query 调用 8083 取得知识库证据块的过程。**只读、无状态、跨进程** | 本变更新增 `com.ai.knowledge` | 与**长期记忆召回**（`MemoryRecallMiddleware`，M2）是两条完全独立的通道：记忆召回读本工程自己的 ES 索引 `aics-ltm-v1`、按 `(tenantId,userId)` 隔离、内容是「这个用户过去说过什么」；知识检索读 8083 的知识库、内容是「平台政策/流程/规则」、按 8083 凭证的租户与 ACL 可见范围。两者不共用存储、不共用客户端、不共用配置段 |
| **证据块**（evidence block） | 8083 `context/pack` 返回的 `blocks[]` 元素，含 `citation`（引用编号）、`documentId`、`chunkId`、`title`、`section`、`score`、`content`、`excerpt` | 8083 产出的契约对象，平台只透传 | 与长期记忆的「召回条目」（`LongTermMemory` 实体）不同：证据块是 8083 的 chunk 级对象，带引用编号与溯源三元组（documentId/chunkId/chunkIndex），平台不落库、不改写 |
| **检索判定**（retrieval decision） | 8083 单点裁决的三元组 `decision` / `confidence` / `guidance`。取值：`ANSWER_FROM_EVIDENCE`（HIGH/MEDIUM）、`ESCALATE`（LOW）、`BLOCKED_BY_POLICY` | 8083 `ContextPackService.verdictOf` + `QueryGuardService.blockedData` | 与本工程输入守卫的**输出侧判定**（`com.ai.guard`，判定模型答复是否违规）是两个不同环节：检索判定发生在**工具返回值**上、决定模型能不能用引用块；输出守卫发生在**最终答复**上、决定答复能不能出去。两者串联、互不替代 |

**本变更不引入**「会话蒸馏」「压缩摘要」「知识缓存」等任何新机制——不与 M1/M2/M3 产生交叉。

## 2. 关键决策（含被否方案与理由）

### D-R2-1 接入形态：检索工具（agentic retrieval），不做预注入

**决策**：知识检索作为**模型可自主调用的工具**暴露，不做「每轮先检索再拼进 system prompt」的预注入。

**理由**：

1. **与 R3 已交付的形态自洽**。R3 的领域 Agent 是「域内自主选工具」的设计，预注入会绕过
   这层自主权——同一轮里模型可能既不需要知识（纯订单查询）、也需要知识（政策咨询），
   预注入无法按需裁剪，只会把无关证据塞进上下文。
2. **成本与延迟可控**。实测 8083 单次 `context/pack` 耗时 440ms~1105ms（`elapsedMs` 实测值，
   含 rerank 856ms）。预注入意味着**每一轮**都付这个成本，哪怕用户只是问「我订单到哪了」；
   工具形态只在模型判断需要时付费。
3. **拒答语义可判定**。工具形态下「检索不可用」是工具调用失败，模型能明确区分并如实告知；
   预注入形态下检索失败会退化成「prompt 里没有知识段」，模型无法区分「没检索到」与
   「检索挂了」——这正是本变更 spec 明确禁止的混淆。

**被否方案**：预注入（每轮固定检索后注入）。**不否决其价值**——它在对答准确率上可能更稳
（不会漏调工具）。留待 R5 金标集给出「工具式 vs 预注入式」在真实问答上的命中率/幻觉率对比
数据后再决策。届时两种形态可共存（预注入作为工具外的兜底通道），本变更的工具契约不需改动。

**已知代价（必须如实交代）**：工具形态依赖模型**主动判断**「这个问题需要查知识」。模型漏判
时，本轮就没有知识依据——这是工具式 RAG 的固有风险。缓解手段有三：
(a) system prompt 显式写「涉及平台政策/流程/规则时必须先调用 `search_knowledge`」
（软约束，会漏）；(b) 领域 Agent 也挂该工具（D-R2-3），使分域轮次同样具备检索能力；
(c) 观测侧记录「未调用检索但答复含政策类断言」的抽样人工复核（留 R5 评测闭环，
本阶段只保证可观测、不做自动拦截——自动拦截会误伤正常回答）。

### D-R2-2 不做 Query 改写（用户拍板）

**决策**：平台把模型给出的 `query` **原样**送 8083。平台侧不做 LLM 改写、不做同义词扩展、
不做多视角拆分；请求体不含任何改写相关字段。

**为什么这是对的（不是省略）**：

- **职责边界清晰**。8083 内部已有完整的多视角能力：规则视角扩展（`QueryEnhancerService`：
  并列问拆分 + ≤4 字短 query 同义词扩写，原 query 恒在首位、总量 ≤3）与 LLM 改写
  （`QueryRewriteService`，`KB_QUERY_REWRITE_ENABLED` 开关，默认 **false**，本机 8083 进程
  环境变量中未出现该键 = 实测未启用）。平台再加一层改写等于**同一个问题改写两次**，
  语义漂移叠加、无法归因。
- **改写归属 8083 的开关，不是平台的开关**。8083 改写开着，平台就吃到改写效果；
  8083 关掉，平台就退化为原 query。平台如果自己也改写，就出现「两套开关、两种行为、
  一个结果」——排障时无法判断某个召回失败是谁造成的。
- **不感知 = 不耦合**。平台 MUST NOT 依赖 8083 是否启用改写：无论它开或关，平台行为
  逐字节相同（只发 `query`/`topK`/`budget`）。

**实测确认的现状（避免误判）**：8083 的 `SearchPipelineService.run` 中 `abSkip` 仅对
`source` 以 `ab-` 开头的请求跳过 LLM 改写；平台传的是 `context-pack`（由 8083 的
`ContextPackController` 内部固定），**不会**触发 abSkip。因此 8083 侧改写若开启，平台会
正常吃到；平台不需要为此做任何事。

### D-R2-3 领域 Agent 也挂 `search_knowledge`（用户拍板）

**决策**：工具注册进**主 Agent 与全部领域 Agent**，共用同一份实现（同一个 Spring Bean）。

**理由**：R3 的路由是按意图关键词判的，「退货政策」这类问题会被 `TICKET` 标签（关键词含
「退货」「退款」）捕获并路由到 `ticket-agent`。如果只有主 Agent 有检索工具，
`ticket-agent` 面对政策类问题就会**没有知识可用**——这是 R3 路由形态下的真实缺口，
不是理论风险。

**连带的设计后果（必须处理）**：

1. 领域 Agent 的工具集从「MCP 动态全量」变成「MCP 动态全量 + 平台自研本地工具」。
   已在 `specs/agent-orchestration` 的 MODIFIED requirement 中显式改写，并明确
   **`exclude-tools` 只作用于 MCP 工具、不影响本地工具**——否则领域配置里写
   `search_knowledge` 会静默禁用知识能力，语义反直觉。
2. 领域 Agent 的 system prompt 必须加与主 Agent 同款的知识引用与拒答约定段
   （`DomainAgentRegistry.domainPrompt` 追加一段，不改既有段落）。
3. 领域 Agent 本地工具**不参与**「所绑 server 不可达即启动失败」的判定——检索开关关闭
   时领域 Agent 照常构建。

### D-R2-4 端点选型：`POST /api/v1/integration/context/pack`（不是 `/search`，不是 MCP）

三个候选，逐个用实测事实排除：

| 候选 | 实测结论 | 裁决 |
|---|---|---|
| `GET /api/v1/knowledge/search` | 200 可用，但返回 `excerpt`（`Hit.preview()`：content 超 `PREVIEW_CHARS` 即截断加省略号）、**无 `packed`、无引用编号**；只读检索虽不强制登录，但 `SessionFilterConfig` 对带 `X-Session-Id` 的请求会走会话解析——服务间调用不带会话，语义上可行但拿不到可直接注入的证据 | **不选**：平台要自己做拼装与引用编号，等于把 8083 已有的 `ContextPackService` 逻辑在平台侧复制一份，必然漂移 |
| 8083 的 MCP 通道（`/mcp`，工具 `policy_search` / `kb_search`） | `cs-client` 在 `kb_client` 表中 **`mcp_token_hash` 为 NULL、`mcp_token_cipher` 为 NULL**（2026-12-31 实测）——MCP 通道要求 Bearer token 反查 `kb_client`，无 token 即 401。要走 MCP 必须**在 8083 签发新 token**，违反「复用既有凭证、不改 8083」的约束 | **不选**：与 D1（凭证复用）冲突 |
| `POST /api/v1/integration/context/pack` | 200 实测：`decision` / `confidence` / `guidance` / `packed`（带 `[n]` 编号的拼装文本）/ `blocks[]`（含 documentId、chunkId、title、section、chunkIndex、score、content、excerpt）/ `conflicts` / `totalChars` / `truncated` / `blockCount` / `droppedBlocks` / `candidateCount` / `filteredCount` / `elapsedMs` / `topK` 全部返回；走 `ApiKeyFilter`（client-key 鉴权），**不被 `SessionFilter` 拦截**（后者只管 `/api/v1/admin`、`/eval`、`/chunk-ab`、`/chunk-attribution` 与 `/knowledge` 非 `/search` 部分） | **选它** |

**顺带核实的一条**：`GET /api/v1/knowledge/{docId}`（读单文档原文）用服务间凭证实测返回
**401**——被 `SessionFilter` 拦（要求管理会话）。因此平台**没有**「按 docId 补读原文」
的能力，证据块只能来自 `context/pack` 一次返回的 `blocks[].content`。这决定了
`budget` 参数的取值必须留足余量（见 §4）。

**`budget` 与 `topK` 取值**：`topK` 走 8083 夹取 `[1,10]`（实测传 99 返回 `topK=10`）；
`budget` 走夹取 `[200, 20000]`（实测传 99999 返回 `budget=20000`）。平台默认 `topK=5`、
`budget=4000`（8083 的 `DEFAULT_BUDGET`），配置可调。**注意 `MIN_BLOCK_CHARS=100`**：
预算不足以容纳一个完整块（header + 100 字符正文）时该块被丢弃而非截断，所以预算不能设太小。

**`topK` 与 `budget` 只有配置一个来源（用户拍板：topK 用默认值即可）**：工具 schema 不暴露
`topK`、客户端方法签名也不收 `topK`/`budget` 入参，两者恒取 `ai.cs.knowledge.top-k` 与
`ai.cs.knowledge.budget`。**注意 `topK` 本身不能删**——它是 8083 `context/pack` 的语义参数，
平台仍要在请求体里传，只是取值不由模型决定。这样做换来的是：工具 schema 只剩 `query`
一个字段（少一个可幻觉参数），召回体积与 token 成本完全可预算，行为对同一 query 恒定
（便于 R5 金标集做可复现评测）。

**被否方案**：暴露 `topK` 给模型（1~10 自选）。**不否决其价值**——「简单问题少召回、
复杂问题多召回」在理论上更省 token，但代价有三：模型对「该给几条」没有可靠判断依据
（它不知道知识库里有多少相关块）、同一 query 可能因模型状态不同得到不同召回集
（破坏可复现性）、多一个可幻觉参数。留待 R5 金标集拿到「固定 topK vs 模型自选」的
命中率/成本对比数据后再议；届时放开只需在工具方法加一个可选参数，客户端与 spec 的
其余部分不需改动。

### D-R2-5 工具返回值用 `String`（SDK 默认转换器），失败抛异常 → `ToolResultState.ERROR`

**决策**：`search_knowledge` 方法签名返回 `String`，与既有 `MemoryTools.save/search` 完全一致
（`MemoryTools.java:52/77` 返回 `String`）。检索失败时**抛异常**，由 SDK 转为
`ToolResultBlock.error(...)`。

**SDK 契约核实（反编译 `agentscope-core-2.0.4.jar`）**：

- `ToolMethodInvoker.handleInvocationError`：捕获工具方法抛出的异常（`ToolSuspendException`
  除外），取 `ExceptionUtils.getErrorMessage` 拼成文本，调用 `ToolResultBlock.error(String)`
  → `ToolResultState.ERROR`。
- `DefaultToolResultConverter.convert`：普通返回值序列化为文本块，状态为 `SUCCESS`。
- `ToolResultState` 取值：`SUCCESS` / `ERROR` / `INTERRUPTED` / `DENIED` / `RUNNING`。

**为什么这是关键**：这让「检索不可用」与「检索无命中」在**工具结果状态层面天然可区分**——
不可用 = `ERROR`（抛异常），无命中 = `SUCCESS` + 文本里明确写着 `decision=ESCALATE`。
如果两者都返回 `SUCCESS` 文本，模型只能靠读文本措辞判断，不可靠。

**异常消息的脱敏约束**：抛出的异常消息**只含原因分类**（如 `KNOWLEDGE_TIMEOUT`、
`KNOWLEDGE_UNAVAILABLE`、`KNOWLEDGE_AUTH_FAILED`），MUST NOT 含 8083 响应体原文、
URL 中的凭证、query 原文（query 可能含 PII）。原因分类与诊断节点的 `reason` 字段同源。

### D-R2-6 诊断回传：per-turn 进程内收集器（工具线程 → 轮次线程）

**问题（实现期必然踩到的坑，先在设计里定死）**：工具方法运行在 SDK 的
`Schedulers.boundedElastic()` 线程（反编译 `ToolExecutor` 的 `subscribeOn` 确认），
**不在轮次执行线程上**；且 SDK 会复制 `RuntimeContext`（`HarnessAgentRuntime.java:606`
既有注释已实证：「SDK 会复制 RuntimeContext，ctx.put 无法回传」）。因此
**工具方法里 `ctx.put(...)` 写不回轮次线程**——诊断数据必须有独立回传通道。

**决策**：新增 `KnowledgeDiagnostics` 组件，内部维护 `turnId → ConcurrentLinkedQueue<记录>`
的进程内注册表：

- **写入侧**（工具线程）：`record(turnId, 记录)`——从 `RuntimeContext` 取 `turnId`
  （`HarnessAgentRuntime.java:520` 已 `ctx.put("turnId", turnId)`，工具线程读得到），
  入队。无 `turnId`（离线工具调试）时丢弃并 WARN，不影响检索本身。
- **收口侧**（**链路层轮次执行线程**，2026-12-31 实现期修正落点）：在链路层的
  轮次收口 `finally` 里调 `flushTurn(turnId, tenantId, sessionId, userId)`，
  取出全部记录交 `DiagnosticRecorder.recordNode` 写入 `knowledge` 数组，随后 `unregister`。
  **不在 `streamAgent` 内收口**——见下方「实现期修正：收口点从 `streamAgent` 移到链路层」。
- **混合轮**：分支线程只入队（按 turnId，天然跨分支汇聚），**不写 DB**；
  写入由链路层在 join 汇合后统一执行——满足 §5「不在分支线程并发写同一行」。
- **生命周期与容量**：条目随轮次注册/注销；单 turn 记录数上限 50（与
  `ToolCallCollector.MAX_NODES` 同款防御性上限）；`finally` 中必须注销
  （正常/异常/取消三路径，与 `RunningTurnRegistry.unregister` 同款纪律）。

**实现期修正：收口点从 `streamAgent` 移到链路层（2026-12-31）**

原设计写「与 `ToolCallCollector.flush()` 同一收口点（`HarnessAgentRuntime.java:616-623`）」，
实现期核实后**该落点不成立**：`streamAgent` 是**分支级**执行体——混合轮的并行分支
（`TurnChatServiceImpl.executeMixedSse` / `TurnServiceImpl.executeMixedTurn` 的
`SubtaskExecutor`）全都在它里面跑。若在 `streamAgent` 内 flush，并行分支会并发写同一行
`detail_json`，正好踩中被否方案里那条「`putArray` 是替换语义、互相覆盖」。

修正后的落点（两条链路一致）：

| 链路 | 收口位置 | 为什么安全 |
|---|---|---|
| 合并式 `TurnChatServiceImpl.executeBound` | `finally`，在 `TenantContext.clear()` **之前** | 单标签轮同步返回后；混合轮在 `executeMixedSse` 内 join 之后；两条路径都必经 `finally` |
| 分离式 `TurnServiceImpl.executeTurn` | `finally`，在 `TenantContext.clear()` **之前** | 同上；`sessionId` 在取租约时快照，finally 不再读 DB |

放在 `finally` 而非各终态分支的三个理由：① 覆盖正常/取消/异常/CAS 未命中**全部**路径
（各终态分支都有提前 `return`，逐处埋点必漏）；② 混合轮天然在 join 之后；
③ 必须在 `TenantContext.clear()` 之前——诊断落库依赖 MyBatis 租户拦截器读到的身份。

**残留条目的有界自愈**（实现期补）：混合轮分支超时被编排器降级后，底层任务可能仍在跑并
**迟到入队**（此时链路层已 flush + unregister）。迟到的记录会重新建出一个没人清理的条目，
因此注册表用 `ConcurrentSkipListMap` 按 turnId 有序存放，超过 512 条时**淘汰最小（最老）的
turnId**——turnId 自增，最小即最老，淘汰它不会误伤在途轮次。有这道上限后，最坏情况只是
丢诊断（观测降级），不会内存泄漏。

**为什么不违反「无 JVM 内存态」红线**：CONSTITUTION §4.1 禁止的是「需要全局一致的状态放进程内存」。
本收集器的条目生命周期 = 一次轮次执行，不承载跨请求的计数/窗口/去重/限流；
Pod 崩溃时随进程消失，诊断数据本就只是观测证据（DB 里的 `turn_diagnostic` 才是持久事实源）。
这与 `RunningTurnRegistry` 被既有代码显式认定为「进程内执行凭证」是同一判定
（`RunningTurnRegistry.java:14-26` 有完整论证）。

**被否方案**：

| 方案 | 否决理由 |
|---|---|
| 工具内直接调 `DiagnosticRecorder.recordNode` 写 DB | 混合轮并行分支会并发写同一行 `detail_json`，`putArray` 是替换语义、互相覆盖（`DiagnosticRecorder.java:302-310` 已明确此风险）；且工具线程无 turn 归属上下文时容易写错行 |
| 工具内 `ctx.put` 回传 | SDK 复制 RuntimeContext，实证无法回传 |
| 用 ThreadLocal | 工具跑在 boundedElastic 线程池上，ThreadLocal 跨线程不传播、且线程复用会串轮——正是 CONSTITUTION 明令禁止的模式 |
| 诊断写 Redis 再由轮次线程读 | 可行但引入额外往返与 TTL 管理成本；诊断是观测数据，进程内队列足够，且失败只影响观测不影响业务 |

## 3. 总体形态与执行链路

```text
 用户提问 → 输入守卫 → [R3] 意图路由 → Agent（主 / 领域）
                                          │
                                          ├ 工具循环（ReAct，maxIters 主 10 / 领域 6）
                                          │    └ 模型判断需要政策/流程知识
                                          │         → search_knowledge(query)   ← 只有 query，无 topK
                                          │              │
                                          │              ├ 配额闸门（Redis 共享计数）
                                          │              ├ Resilience4j 熔断器
                                          │              ├ 重试（仅暂时性故障）
                                          │              └ HTTP POST 8083 /api/v1/integration/context/pack
                                          │                   X-Client-Key / X-Client-Secret
                                          │                   {query, topK, budget}  ← topK/budget 恒取配置
                                          │              ↓
                                          │         成功 → 格式化文本（packed + decision + guidance）
                                          │                → String 返回 → ToolResultState.SUCCESS
                                          │         失败 → 抛 KnowledgeUnavailableException(原因分类)
                                          │                → SDK 转 ToolResultState.ERROR
                                          ↓
                            模型据返回值作答（只依引用块、标 [n]、ESCALATE 不编造）
                                          ↓
                            工具诊断采集（ToolCallCollector）+ KNOWLEDGE 诊断节点
                                          ↓
                            输出守卫 → SSE / 终态
```

**插入点（精确到文件:行）**：

| 位置 | 现状 | 本变更改动 |
|---|---|---|
| `HarnessAgentRuntime.java:233-237` | `new Toolkit()` → `registerTool(memoryTools)` → `mcpToolRegistrar.registerAll(toolkit)` | 在 `registerTool(memoryTools)` 之后、`registerAll` 之前，按开关 `registerTool(knowledgeTools)` |
| `HarnessAgentRuntime.java:165-175` | `SYSTEM_PROMPT` 常量（含长期记忆使用约定、输入隔离约定两段） | 追加「知识引用与拒答约定」段（不改既有段落） |
| `HarnessAgentRuntime.java:515-520` | 构造 `RuntimeContext` 并 `ctx.put("turnId", turnId)` | **不改**：工具线程从该 ctx 读 `turnId` 做诊断归属（D-R2-6） |
| `HarnessAgentRuntime.java:616-623` | `toolCollector.flush()` 后落工具诊断节点 | 在同一收口点追加 `knowledgeDiagnostics.flush(turnId)` 落检索诊断节点 |
| `HarnessAgentRuntime.java` 收口 `finally` | 注销 `RunningTurnRegistry` 句柄 | 追加 `knowledgeDiagnostics.unregister(turnId)`（防条目残留） |
| `DomainAgentRegistry.java:133-134` | `new Toolkit()` → `registerDomain(toolkit, domain)` | 在 `registerDomain` 之后按开关 `registerTool(knowledgeTools)`（**在排除之后**，故不受 `exclude-tools` 影响） |
| `DomainAgentRegistry.java:207-219` | `domainPrompt(domain)` 拼装领域 sysPrompt | 追加与主 Agent 同款的知识引用与拒答约定段 |
| `AiCsProperties.java:73` 附近 | 顶层字段（model / mcp / memory / agent / token …） | 新增 `private Knowledge knowledge = new Knowledge();` |
| `StartupConfigValidator.java:125-137` 之后 | memory / wecom / 基础设施 / 容量 / token / guard 各段校验 | 新增「知识检索：enabled=true 时凭证与端点必须齐全」段 |
| `application.yml` | `ai.cs.memory` / `ai.cs.agent` 等段 | 新增 `ai.cs.knowledge` 段（全部环境变量可覆盖） |

**工具名为什么无前缀**：`toolPrefix()`（`AiCsProperties.java:623`）返回 `id + "__"`，
只作用于 MCP 工具注册（`McpToolkitConfig.registerOnce` 的 `mcpToolNamePrefix`）；
`toolkit.registerTool(bean)` 注册的本地工具沿用 `@Tool(name=...)` 原名。所以
`search_knowledge` 在主 Agent 与领域 Agent 里都叫 `search_knowledge`，与
`memory_save` / `memory_search` 同款。

## 4. 失败降级矩阵（逐项显式决策，不依赖框架默认）

| 故障 | 检测方式 | 平台行为 | 工具结果 | 诊断 `outcome` / `reason` | 指标 |
|---|---|---|---|---|---|
| 8083 连接拒绝 / DNS 失败 | `HttpConnectTimeoutException` / `ConnectException` | 重试（暂时性），耗尽后降级 | `ERROR` | `UNAVAILABLE` / `CONNECT_FAILED` | `unavailable{reason=connect}` |
| 单次请求超时 | `HttpTimeoutException`（客户端 `timeout`） | 重试，耗尽后降级 | `ERROR` | `UNAVAILABLE` / `TIMEOUT` | `unavailable{reason=timeout}` |
| 8083 返回 5xx | HTTP 状态码 | 重试，耗尽后降级 | `ERROR` | `UNAVAILABLE` / `SERVER_ERROR` | `unavailable{reason=5xx}` |
| 8083 返回 429（qps 或日/月配额） | HTTP 429 + `Retry-After` / `X-Quota-Exceeded` 响应头 | **不重试**（重试只会加剧限流），直接降级 | `ERROR` | `UNAVAILABLE` / `RATE_LIMITED`（记录 quota 类型） | `unavailable{reason=rate_limited}` |
| 8083 返回 401（凭证失效/被吊销） | HTTP 401 | **不重试**，降级 + **WARN 日志告警**（凭证问题是运维事件，不是普通抖动） | `ERROR` | `UNAVAILABLE` / `AUTH_FAILED` | `unavailable{reason=auth}` |
| 8083 返回业务码 4100（参数非法，如空 query） | 响应体 `code != 0` | **不重试**，降级。平台侧前置校验已拦空 query，走到这说明契约漂移 | `ERROR` | `UNAVAILABLE` / `BAD_REQUEST` | `unavailable{reason=bad_request}` |
| 响应体 JSON 解析失败 / 缺 `decision` 字段 | Jackson 异常 / 字段缺失 | **不重试**，降级（契约漂移不可靠重试修好） | `ERROR` | `UNAVAILABLE` / `MALFORMED_RESPONSE` | `unavailable{reason=malformed}` |
| 熔断器打开 | Resilience4j `CallNotPermittedException` | **不发真实请求**，直接降级 | `ERROR` | `UNAVAILABLE` / `CIRCUIT_OPEN` | `resilience4j.circuitbreaker.state` |
| 平台侧配额超限（Redis 计数） | 计数 > 上限 | 不发请求，降级 | `ERROR` | `UNAVAILABLE` / `LOCAL_RATE_LIMITED` | `unavailable{reason=local_limit}` |
| Redis 不可用（配额计数读失败） | Redis 异常 | **fail-closed**：拒绝检索（不静默放行成「无限制」） | `ERROR` | `UNAVAILABLE` / `QUOTA_STORE_UNAVAILABLE` | `unavailable{reason=quota_store}` |
| 8083 返回 `decision=ESCALATE` | 正常响应 | **不是故障**：如实透传，模型不得凭引用块作答 | `SUCCESS` | `EMPTY` / `decision=ESCALATE` | `empty{decision=ESCALATE}` |
| 8083 返回 `decision=BLOCKED_BY_POLICY` | 正常响应 | **不是故障**：如实透传 8083 的 `guidance` | `SUCCESS` | `EMPTY` / `decision=BLOCKED_BY_POLICY` | `empty{decision=BLOCKED}` |

**总原则**：**只有「8083 正常返回了一个判定」才算成功**。任何拿不到判定的路径一律
`ToolResultState.ERROR`——**绝不把「拿不到判定」伪装成「判定为无依据」**。这两者的业务
含义完全不同：前者是平台故障（要告警、要修），后者是知识库里真没有（正常业务）。
混淆会让「8083 挂了」表现为「知识库没这条政策」，用户与运营都无从判断。

**与 R1 既有降级口径的一致性**：主模型有 `fallbackModel` 小模型接管；本检索链路
**没有**「降级到本地 ES」这类备选——CONSTITUTION §2 禁止自造替身，8083 是唯一知识来源。
检索不可用就是不可用，如实告知用户。

## 5. 多实例语义

| 关注点 | 语义 | 落点 |
|---|---|---|
| 客户端状态 | 无状态单例：`HttpClient` 线程安全、配置构造期固化；无任何跨请求可变字段 | `KnowledgeClient` |
| 配额计数 | Redis 共享（`aics:knowledge:rate:{tenantId}:{minuteBucket}`、`aics:knowledge:concurrent:{tenantId}`），Lua 原子 `INCR + 首次 PEXPIRE`（复用 `TurnRateLimiter` 的脚本形态）；**多 Pod 合并生效** | `KnowledgeRateLimiter` |
| 熔断器状态 | **进程内**（Resilience4j 注册表）——各 Pod 独立判定。**显式承认这是有意的局部状态**：熔断的职责是「本 Pod 保护自身下游连接与线程」，不需要全局一致；全局一致由 8083 自己的限流与平台 Redis 配额两层保证。熔断状态变化通过 Micrometer 暴露，运维按 Pod 观察 | `KnowledgeResilienceConfig` |
| 重试 | 逐请求、逐调用，无共享状态；重试不跨 Pod 协调 | Resilience4j `Retry` |
| 诊断收集 | **per-turn 进程内收集器**（`turnId → ConcurrentLinkedQueue<检索记录>`）：工具线程写入、轮次执行线程收口时 flush。生命周期严格 = 一次轮次执行（进入 `streamAgent` 注册、收口注销），不承载跨请求计数/窗口/去重——与 `RunningTurnRegistry`（`RunningTurnRegistry.java:14-26`）同性质，属「进程内执行凭证」而非需要全局一致的业务状态 | `KnowledgeDiagnostics` |
| 诊断写入 | 复用 `turn_diagnostic` 单行读-合并-写语义；**MUST NOT 在并行分支线程并发写**——混合轮的检索诊断由轮次执行线程在 join 汇合后统一写入（与 `DiagnosticRecorder.recordSubtasks` 的既有纪律一致，`DiagnosticRecorder.java:302-310` 已明确说明 `putArray` 是替换语义、并发写会互相覆盖） | `KnowledgeDiagnostics`（写入时机见 §6） |
| 实例故障 | 任一 Pod 挂掉不影响其他 Pod 检索；无租约、无选主（检索是纯请求-响应，无单例资源） | — |

## 6. 可观测与脱敏

**诊断节点**（复用 `DiagnosticRecorder.recordNode`，写入 `turn_diagnostic.detail_json` 的
`knowledge` 数组）：

**写入时机（与 D-R2-6 一致，不得在工具线程直接写 DB）**：工具方法跑在 SDK 的
`Schedulers.boundedElastic()` 线程上，且 SDK 会复制 `RuntimeContext`（`ctx.put` 写不回轮次
线程，`HarnessAgentRuntime.java:606` 既有注释已实证）。因此诊断数据分两段：

1. **工具线程**：`KnowledgeDiagnostics.record(turnId, 记录)` 只把记录入队到 per-turn 的
   `ConcurrentLinkedQueue`；`turnId` 从 `RuntimeContext` 读（`HarnessAgentRuntime.java:520`
   已 `ctx.put("turnId", turnId)`）；读不到 turnId 时丢弃该条并 WARN。
2. **链路层轮次执行线程**：`finally` 里调 `flushTurn(turnId, tenantId, sessionId, userId)`
   统一写 `DiagnosticRecorder.recordNode`，随后 `unregister(turnId)` 兜底清理
   （正常/异常/取消三路径都经 `finally`，逐终态分支埋点必漏）。
   **不在 `streamAgent` 内 flush**——它是分支级执行体，混合轮并行分支并发写会互相覆盖
   （落点修正理由见 §2 D-R2-6「实现期修正」）。

混合轮（多分支并行）的并行分支线程**只入队、不写 DB**——`turnId` 天然跨分支汇聚，join 汇合
后由链路层一次性写入，规避 `DiagnosticRecorder.putArray` 的替换语义导致的互相覆盖
（`DiagnosticRecorder.java:302-310` 已明确该风险）。单 turn 记录数上限 50，与
`ToolCallCollector.MAX_NODES` 对齐；注册表条目数上限 512（超限淘汰最老 turnId）。

```json
"knowledge": [
  {
    "tool": "search_knowledge",
    "outcome": "HIT",
    "reason": null,
    "decision": "ANSWER_FROM_EVIDENCE",
    "confidence": "HIGH",
    "blockCount": 3,
    "docIds": ["acl-e2e-public-001", "kb-aft-return-001", "kb-rule-dispute-002"],
    "totalChars": 317,
    "truncated": false,
    "elapsedMs": 890,
    "attempts": 1,
    "query": "退货政策"
  }
]
```

**脱敏口径**：

- `query` 写入前经 `PiiPatterns.mask` 打码（`PiiPatterns.java:101`，手机号/身份证/银行卡）——
  与 `DiagnosticRecorder.recordToolNodes` 的既有口径一致。订单号、金额**不打码**（客服场景
  正常业务内容，`PiiPatterns` 类注释已明确这两个集合的区别）。
- **不记录引用块正文全文**：正文可能含业务敏感内容，且 8083 侧 `kb_call_log` 与 RAG trace
  已有完整审计；平台诊断只留 `docIds` + `blockCount` + `totalChars` 供排障定位。
- 凭证（`clientSecret`）加 `@ToString.Exclude`，不入日志、不入诊断、不入异常消息。
- 诊断写入失败只记日志、不影响轮次终态（观测降级，与既有 `DiagnosticRecorder` 口径一致）。

**Micrometer 指标**（标签全部有界，不含 turnId/tenantId/userId）：

| 指标 | 类型 | 标签 |
|---|---|---|
| `aics.knowledge.call.total` | Counter | `outcome`（HIT/EMPTY/UNAVAILABLE）、`decision`（ANSWER_FROM_EVIDENCE/ESCALATE/BLOCKED_BY_POLICY/NA）、`reason` |
| `aics.knowledge.call.duration` | Timer | `outcome` |
| `aics.knowledge.retry.total` | Counter | `reason` |
| `resilience4j.circuitbreaker.state` | Gauge（resilience4j-micrometer 自动） | `name=knowledge` |

按租户/用户的检索量统计走 `turn_diagnostic` SQL 聚合，**不走指标标签**（防高基数，
与 `TokenMetrics` 的既有纪律一致）。

## 7. 现状事实（逐条核实，含证据）

| # | 事实 | 证据 |
|---|---|---|
| 1 | 8083 `POST /api/v1/integration/context/pack` 用 `cs-client` 返回 200 | 2026-12-31 实测：`decision=ANSWER_FROM_EVIDENCE`、`confidence=HIGH`、3 块、`elapsedMs=890` |
| 2 | 8083 `GET /search` 无 `packed`、无引用编号，只有 `excerpt` | 实测响应 `hits[0]` 字段：`id/title/section/excerpt/score/category`；`Hit.preview()` 在 `KnowledgeRetrievalService.java:852` 做 `PREVIEW_CHARS` 截断 |
| 3 | `cs-client` 无 MCP token，MCP 通道不可用 | `kb_client` 表实测：`mcp_token_hash IS NULL`、`mcp_token_cipher IS NULL` |
| 4 | 服务间凭证读单文档 401 | 实测 `GET /api/v1/knowledge/{docId}` → 401（`SessionFilter` 要求管理会话） |
| 5 | `cs-client` 绑定 `tenant_id=vendor-a`、`data_scopes='*'`、`qps=100`、日/月配额 0（不限） | `kb_client` 表实测 |
| 6 | `data_scopes='*'` 语义是「仅公开文档」而非「全部可见」 | `DataScopeContext` 类注释 + `visibilityFilter()` 实现；实测命中均为 `tenant_id=platform` + `visibility='*'` |
| 7 | 受限文档不在可见范围 | `kb_knowledge_doc` 实测：`FINANCE` 1 篇、`HR_ONLY` 1 篇（`platform` 租户）；公开 315 篇 |
| 8 | 可见知识共 317 篇（`platform` 租户 PUBLISHED），`vendor-a` 租户下 0 篇 | `kb_knowledge_doc` 分组统计 |
| 9 | `kb` 空间参数影响检索范围；不传 = 全范围 | 实测：不传 → 3 块；`kb_public` → 2 块（ESCALATE）；`kb_policy` → 1 块；`kb_batch8` → 0 块；不存在的空间 → 0 块 ESCALATE（**不报错**） |
| 10 | 8083 侧 LLM 改写未启用 | 8083 进程环境变量无 `KB_QUERY_REWRITE_*`；`application.yml:181` 默认 `false` |
| 11 | 8083 业务错误也返回 HTTP 200 | 实测空 query → HTTP 200 + `code=4100`；因此**平台必须判业务码，不能只看 HTTP 状态** |
| 12 | 8083 限流 Redis 故障时 fail-open（默认） | `DistributedRateLimiter.java:35-40,89` |
| 13 | 8083 查询守卫有内置兜底规则（DB/Redis 全挂仍拦核心违禁意图） | `QueryIntentGuardService.java:43-48` |
| 14 | SDK 工具方法抛异常 → `ToolResultState.ERROR` | 反编译 `ToolMethodInvoker.handleInvocationError` |
| 15 | 本地工具注册无 MCP 前缀 | `toolPrefix()` 只在 `McpToolkitConfig.registerOnce` 用于 `mcpToolNamePrefix` |
| 16 | `Tool` 注解 `readOnly` 默认 false、`concurrencySafe` 默认 true | 反编译 `io.agentscope.core.tool.Tool` 的 `AnnotationDefault` |
| 17 | SDK 工具执行在 `Schedulers.boundedElastic()`（无 executorService 时） | 反编译 `ToolExecutor` 的 `subscribeOn` |
| 18 | 混合轮诊断写入必须串行（`putArray` 是替换语义） | `DiagnosticRecorder.java:302-310` |
| 19 | ArchUnit 规则③：`com.ai.knowledge` 若依赖 repository 会违规 | `ArchConventionsTest.java:81-84`（白名单为 service / repository / agent / channel / config） |
| 20 | 8083 检索有 L5 答案缓存（`trace.cacheHit` 可观测） | `KnowledgeRetrievalService.java:119-125` |
| 21 | R3 已合入 main | `git log`：`e984e90 merge: 合并 R3 意图路由与多智能体编排` |
| 22 | **探活端点的鉴权失败必须立即终止、不得进重试循环**（2026-12-31 实现期实测发现） | 初版把 401/403 的 `throw` 写在 `try` 块内，被 `catch (Exception)` 吞掉转成「可重试失败」——注释写「凭证错误不重试」而实现重试 3 次，且最终异常只打 `getClass().getSimpleName()`，把「请核对 KB_CS_SECRET」这个唯一运维线索丢了。已改为：状态码判定移出 `try`（只有网络层故障才重试），并抽出 `sleepBetweenProbes` 让两条重试分支共用退避与中断处理。两条单测分别锁死「401 只打一次」与「500 重试满 3 次」 |
| 23 | 8083 冷启动首调耗时远超热态（2026-12-31 连续 8 次实测） | 冷启动首调 `elapsedMs=4791`（端到端 4.93s），热态第 2~8 次 394~433ms。据此把 `timeout-ms` 默认由 3000 改为 8000，并把 TCP 连接超时与请求超时解耦（`CONNECT_TIMEOUT_MS=2000` 固定），理由见 §11.2 Q5 |

**前置缺口（需在实现期处理，非阻塞）**：

- **G1**：`render-docs.py` 的产物映射（`tools/render-docs.py:725-775`）目前只有 R1 / R3 的
  条目，没有 R2 入口。tasks 里含一条「文档同步」任务：新增 `r2:` 前缀解析 + R2 三份 HTML
  产物（需求文档 / 技术实现方案 / 导读），否则 `render-docs.py --check` 覆盖不到 R2 工件。
- **G2**：**本机实际加载的是 `.env`**（`README.md:150` 的 `set -a && source .env && set +a`）。
  实现期必须改 `.env` 才能让 `enabled=true` 的验证任务跑起来。**本变更只新增两类键**：
  `AICS_KNOWLEDGE_*`（`enabled` / `base-url` / `client-key` / `top-k` / `budget` /
  `timeout-ms` / `max-attempts` / `max-per-minute` / `max-concurrent` / `kb`）与
  `KB_CS_SECRET`。**不改动 `.env` 的任何既有键**。
- **G3**：`KB_CS_SECRET` 取值有陷阱——必须取 **8080 `customer-service-agent` 进程 env
  里那个 19 位值**（与 8083 `kb_client` 表 `cs-client` 的 `enc:v1:` 密文对应）。
  曾用 8083 进程自己的 `KB_CS_SECRET`（64 位）探测 → 401 `{"code":4001,"message":"客户端鉴权失败"}`：
  `ApiKeyFilter.secretMatches` 先 `crypto.decrypt(stored)` 再与输入做常量时间比较，
  8083 进程 env 那个值用于 yml 兜底注册表、DB 优先，与 DB 密文不匹配。

**本变更不引入任何平台侧 RAG 能力（边界重申，防误读）**：R2 只是**以 HTTP 客户端方式
调用 8083 的检索能力**（CONSTITUTION §10：本工程只以 HTTP 客户端方式调用 8083）。
平台**不做**向量化、**不做** embedding、**不建**任何向量索引或全文索引、**不做**分块、
**不存**任何知识内容——这些全部在 8083 内部（`SearchPipelineService` / `ContextPackService`）。
`com.ai.knowledge` 包里只有请求构造、响应解析、失败分类、韧性、配额。

**与 M2 长期记忆的隔离（两者都已存在，互不相干）**：本工程已实现的 M2 长期记忆
（`com.ai.memory` 下 11 个类，已合入 main：`8eb1024` / `56dbf3b` / `8c8cf8b` 等提交）
使用自己的 ES 索引 `aics-ltm-v1` 与 embedding 客户端（`EmbeddingClient` / `EsLtmStore`），
配置段为 `ai.cs.memory`（`application.yml:218-250`）。**R2 不读不写该段、不碰该索引、
不新增任何 `AICS_MEMORY_*` / `AICS_ES_*` / `AICS_EMBEDDING_*` 键**——R2 的知识来源
只有 8083 一个。M2 的键在 `.env` 中是否显式声明属 M2 自己的配置形态（`application.yml`
已给全默认值，不声明也能跑），**与本变更无关，不构成 R2 的缺口**。

## 8. 容量核算（8083 侧 qps=100 与 8080 共享）

**现状**：`cs-client` 近 24h 共 26 次调用（`kb_call_log` 实测，8080 平台产生），峰值小时 15 次。
`qps=100`、日/月配额 0（不限）。

**本变更增量**：每轮最多 `maxIters` 次工具调用（主 Agent 10、领域 6），但检索是**按需**的——
正常轮次 0~2 次。保守按「每轮 1 次检索」估算：

| 平台规模 | 检索 QPS | 对 8083 的占用 |
|---|---|---|
| 10 并发轮次（当前量级） | < 1 | 可忽略 |
| 100 并发轮次 | ~10（按每轮 3s、1 次检索） | 占 qps=100 的 10% |
| 500 并发轮次 | ~50 | 占 50%，需与 8080 协调 |

**保护措施（三层）**：

1. **平台侧每租户检索频率上限**（Redis 共享计数，配置项 `max-per-minute`，默认 60）——
   保证单租户异常不会打满 8083 配额；
2. **平台侧每租户并发检索上限**（`max-concurrent`，默认 8）——防止慢查询堆积；
3. **429 不重试 + 熔断**——8083 限流时平台立刻退让，不加剧压力。

**告警阈值（Prometheus）**：`unavailable{reason=rate_limited}` 5 分钟 > 10 次即告警
（说明与 8080 抢占配额）；`unavailable{reason=auth}` > 0 即告警（凭证问题）。

## 9. 风险与权衡

| 风险 | 缓解 |
|---|---|
| 模型漏调 `search_knowledge`，直接凭 prompt 硬约束拒答或幻觉 | system prompt 显式要求「涉及平台政策/流程/规则必须先检索」；领域 Agent 同挂工具；观测侧记录检索调用率，抽样人工复核（自动拦截留 R5） |
| 模型在 `ESCALATE` 判定下仍编造政策 | system prompt 硬约束 + 输出守卫既有防线；诊断节点留 `decision` 供事后审计；不引入「判定为 ESCALATE 就替换成固定话术」的硬拦截——那会误伤「检索没命中但模型能从上下文合理回答」的场景 |
| `cs-client` 配额与 8080 共享，突发流量互相影响 | 平台侧双层配额 + 429 不重试 + 熔断 + 告警；容量核算见 §8；如需隔离，走「在 8083 新建独立调用方」——**本变更不做**（与 D1 冲突），留作后续选项 |
| 8083 单点故障导致全平台无知识 | 显式接受（唯一知识来源，CONSTITUTION §2 禁止自造替身）；降级为「检索不可用」如实告知；熔断 + 告警；不做本地 ES 兜底（那会绕开 8083 的治理/版本/ACL） |
| 工具返回值过大挤占上下文（`budget` 最大 20000 字符） | 默认 `budget=4000`（约 2~3k token）；配置可调；`truncated` 与 `droppedBlocks` 字段进入诊断，超预算可观测 |
| 检索 query 原文送 8083，含 PII 的 query 会离开本平台 | 8083 是既有线上资产、已有 `kb_call_log` 审计与查询守卫；平台侧诊断打码；不额外做 query 脱敏后再检索（脱敏会破坏检索语义——用户问「手机号 138… 那个订单」时脱敏后检索必然失败） |
| 熔断器状态是进程内的，多 Pod 行为不一致 | 显式承认（§5）；熔断是局部保护，全局一致性由 Redis 配额与 8083 限流保证；指标按 Pod 观察 |

## 10. 迁移与回滚

**上线**：本变更是**纯增量**——无 DB schema 变更（复用 `turn_diagnostic`）、无 8083 改动、
无 8080 影响。总开关 `ai.cs.knowledge.enabled` 默认 **false**。

**灰度路径**：
1. `enabled=false`（默认）：行为与本变更前逐字节一致，现有 E2E 不变；
2. `enabled=true` + 单实例验证：完成定义 1~4 项；
3. `enabled=true` + 双实例 E2E：完成定义 6；
4. 全量。

**回滚**：`AICS_KNOWLEDGE_ENABLED=false` 重启即回退（工具不注册，Agent 工具集回到
本变更前形态）。无需数据回滚（无 schema 变更、无落库新表）。回滚后 8083 侧 `kb_call_log`
里的历史调用记录保留（那是 8083 的审计数据，不动）。

## 11. 待确认项

### 11.1 已拍板（2026-12-31 用户确认）

| # | 项 | 结论 | 落点 |
|---|---|---|---|
| Q1 | `topK` 取值 | **固定用配置默认值 5**，模型不参与 | spec Req 1、design §2 D-R2-4、tasks 1.1 / 2.1 / 3.1 |
| Q7 | 是否给模型暴露 `topK` 入参 | **不暴露**——工具入参只有 `query` | 同上；被否方案与理由见 §2 D-R2-4 末段 |

> Q1 与 Q7 是同一件事的两面：topK 恒取 `ai.cs.knowledge.top-k`（默认 5），改配置即改行为，
> 不需要改代码。留待 R5 金标集拿到对比数据后再议是否放开给模型自选。

### 11.2 仍待确认（均有默认值，不阻塞实现）

| # | 待确认 | 本方案默认取值 | 影响 |
|---|---|---|---|
| Q2 | `budget` 默认值 | 4000 字符（8083 `DEFAULT_BUDGET`） | 单次注入的上下文体积 |
| Q3 | 平台侧每租户检索频率上限 | 60 次/分钟 | 与 8083 qps=100 的关系（§8） |
| Q4 | 平台侧每租户并发检索上限 | 8 | 慢查询堆积保护 |
| Q5 | 单次检索超时 | **8000ms**（2026-12-31 实测修正，见下） | 与轮次整体延迟预算的关系 |
| Q6 | 熔断器阈值 | 滑动窗口 10 次、失败率 ≥50%、等待 30s、半开 3 次 | 故障收敛速度 |

**Q5 实现期修正（2026-12-31 实测取证）**：原定 3000ms 的依据是「实测 440~1105ms」，
但那是**热态**数据。同 query 连续 8 次实测（`POST /api/v1/integration/context/pack`）：

| 次序 | 8083 `elapsedMs` | 端到端 |
|---|---|---|
| 冷启动首调 | **4791** | 4.93s |
| 热态第 2~8 次 | 394~433 | 0.40~0.43s |

3000ms 默认值会在**冷启动首调必然超时**——而那一调正好是最需要知识的第一问，打掉等于
「重启后首问必无依据」，且模型会按 `KnowledgeUnavailableException` 如实告知「检索不可用」，
表现为「每次重启后第一问都答不上政策」。改为 8000ms 的三条依据：

1. 覆盖冷启动首调 4791ms 并留 1.6 倍余量；
2. 上界受混合轮分支超时 15s（`multi-agent.subtask-timeout-seconds`）约束：
   一次检索最多 `max-attempts=2` 次尝试 + 退避 200ms，8000×2+200 仍远小于 15s；
3. **TCP 连接超时与请求超时解耦**（`CONNECT_TIMEOUT_MS=2000` 固定）：请求超时放大后若仍取
   一半作连接超时，端口不通这类硬失败会被拖成 4 秒才发现，而它在熔断统计里与「8083 慢」
   同权重，会拖慢熔断收敛。

**说明**：Q2~Q6 均有默认值，不阻塞实现；如需调整，改配置即可（全部进 `application.yml`，
环境变量可覆盖）。
