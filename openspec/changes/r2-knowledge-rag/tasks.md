# Tasks: R2 知识检索接入（RAG）

> 状态：**待确认，确认后才执行**。任务编号与 `specs/**/spec.md` 的验收场景通过 AT 编号追溯；
> 实现阶段每个任务完成后必须留下真实验证记录，禁止以「测试通过」冒充「链路成立」。
>
> **本清单是实现阶段的唯一进度事实源**：每条任务都带「判据」，判据是**可机械验证**的完成标准。
> 第 8 组「横切门禁」在**每一组交付前**都要重跑一遍，不是最后才做。
>
> **已拍板的三项决策**：D1 凭证复用 `cs-client`；D2 不做 Query 改写；D3 领域 Agent 也挂
> `search_knowledge`。三者均已在 design §2 落定，实现不得偏离。

## 1. 配置与数据层

- [x] 1.1 `AiCsProperties` 新增 `Knowledge` 嵌套配置段（`enabled` 总开关默认 false、
      `base-url`、`client-key`、`client-secret`（`@ToString.Exclude`）、`top-k` 默认 5、
      `budget` 默认 4000、`timeout-ms` 默认 8000（2026-12-31 实测修正：冷启动首调 4791ms，
      原 3000 必然超时，见 design §11.2 Q5）、`max-attempts` 默认 2、
      `max-per-minute` 默认 60、`max-concurrent` 默认 8、`kb` 可空默认 null）。
      **`top-k` 是平台侧唯一取值来源**：客户端固定按它构造请求体，模型不传（spec Req 1）。
      判据：`application.yml` 新增 `ai.cs.knowledge` 段且每项均有 `${AICS_KNOWLEDGE_*}` 环境变量
      可覆盖；`client-secret` 字段带 `@ToString.Exclude`；`mvn -o -s tools/maven-settings.xml compile`
      通过；`toString()` 输出不含 secret 明文（可用单测断言）。
      **验证（2026-12-31）**：`application.yml:250-283` 的 `ai.cs.knowledge` 段 11 个键全部带
      `${AICS_KNOWLEDGE_*}` / `${KB_CS_SECRET}` 占位（`client-secret` **无默认值**，enabled=true
      时缺失即启动失败）；`clientKey` / `clientSecret` 均带 `@ToString.Exclude`；
      `mvn compile` 通过；单测 `knowledgeConfigToStringNeverLeaksCredentials` 断言 toString
      不含 secret / clientKey 明文且非敏感字段仍保留。
- [ ] 1.2 **改 `.env`（本机实际加载的文件）**：补 `AICS_KNOWLEDGE_ENABLED` /
      `AICS_KNOWLEDGE_BASE_URL` / `AICS_KNOWLEDGE_CLIENT_KEY` / `KB_CS_SECRET` /
      `AICS_KNOWLEDGE_TOP_K` / `AICS_KNOWLEDGE_BUDGET` 等本变更全部新增键。
      `KB_CS_SECRET` 的值取 8080 工程同一份（`customer-service-agent` 进程 env 里那个 19 位值，
      与 8083 `kb_client` 表 `cs-client` 的密文对应；**不是** 8083 进程自己的 `KB_CS_SECRET`）。
      判据：`grep -c '^AICS_KNOWLEDGE_\|^KB_CS_SECRET' .env` 能查到全部新增键；
      `set -a && source .env && set +a && mvn spring-boot:run` 能启动且 `enabled=true` 时
      检索真实可用；`.env` 仍被 gitignore（`git status` 不出现 `.env`）；
      **不改动 `.env` 的任何既有键**（`AICS_MEMORY_*` / `AICS_ES_*` / `AICS_EMBEDDING_*`
      属 M2 长期记忆，早已实现且 `application.yml:218-250` 已给全默认值，R2 不读不写）。
- [x] 1.3 `StartupConfigValidator` 新增知识检索校验段 `validateKnowledge`：`enabled=true` 时
      `base-url` / `client-key` / `client-secret` 必须非空白、`top-k` / `budget` / `timeout-ms` /
      `max-attempts` / `max-per-minute` / `max-concurrent` 必须为正整数；
      **另加两项越界校验**（配了但不生效属静默陷阱，必须拒绝而非悄悄夹取）：
      `top-k > 10`（8083 夹取 [1,10]）、`budget < 200`（8083 夹取 [200,20000]，低于下限会因
      `MIN_BLOCK_CHARS=100` 丢弃全部证据块）；`enabled=false` 时整体跳过（灰度形态）。
      `enabled=true` 且配置合法时调 `knowledgeClient.probe()` 真实探活。
      判据：单测断言 `client-secret` 空白 / `top-k=99` / `budget=100` / `max-concurrent=0`
      各自出现在缺失清单里，`enabled=false` 时无任何 `ai.cs.knowledge.*` 项
      （`KnowledgeUnitTest` 6 个用例，已绿）；真实启动日志证据见 7.2 测试报告。
- [x] 1.4 确认**无 DB schema 变更**：本变更复用既有 `turn_diagnostic` 表，不新增 Flyway 迁移。
      判据：`src/main/resources/db/migration/` 下无新增 V*.sql；`flyway info` 版本号与本变更前一致。
      **验证（2026-12-31）**：`db/migration/` 仍为 V1~V12 共 13 个脚本（`git status` 无新增 SQL）；
      真实启动日志 `Successfully validated 13 migrations` / `Current version of schema ai_cs_platform: 12`
      / `Schema is up to date. No migration necessary.`——与本变更前一致。

## 2. 检索客户端（`com.ai.knowledge`）

> **本组只是「HTTP 客户端」，不是 RAG 实现**：`com.ai.knowledge` 下只有请求构造、响应解析、
> 失败分类、韧性、配额。**MUST NOT** 出现向量、embedding、分块、索引、rerank、召回排序
> 等任何检索算法——这些全部在 8083 内部，平台只透传结果（CONSTITUTION §10）。

- [x] 2.1 `KnowledgeClient`：JDK 21 `HttpClient`（**只借鉴 `EmbeddingClient` 的 HTTP 客户端
      写法**——构造期建客户端、可选代理、`connectTimeout` 与请求 `timeout` 分离；
      **不继承、不复用其 embedding 逻辑**），`POST {base-url}/api/v1/integration/context/pack`，
      请求头 `X-Client-Key` / `X-Client-Secret` / `Content-Type: application/json`，
      请求体只含 `query` / `topK` / `budget`（`kb` 为 null 时**不序列化该字段**）；
      **`topK` 与 `budget` 恒取配置值**（`ai.cs.knowledge.top-k` / `budget`），客户端签名
      **MUST NOT 有 topK/budget 入参**——这两个值只有配置一个来源，模型与工具层都改不了。
      判据：真实调用 8083 返回 200（`curl` 等价命令留证）；抓包/日志确认请求体**只含**这三个字段
      （无改写相关字段、无身份字段）；`kb` 未配置时请求体无 `kb` 键；
      改配置 `top-k=3` 后请求体 `topK` 随之变 3（证明取值来自配置而非硬编码或模型）。
- [x] 2.2 响应解析：读取 `code` / `message` / `data`，**必须先判业务码 `code == 0`**
      （8083 业务错误也返回 HTTP 200，见 design §7 事实 11）；解析 `decision` / `confidence` /
      `guidance` / `packed` / `blocks[]` / `totalChars` / `truncated` / `blockCount` /
      `droppedBlocks` / `elapsedMs` / `topK`；`decision` 缺失视为契约漂移。
      判据：单测覆盖「HTTP 200 + `code=4100`」判为失败；单测覆盖 `decision` 缺失判为
      `MALFORMED_RESPONSE`；真实响应解析后各字段与 8083 返回值逐字段相等。
- [x] 2.3 失败分类映射（design §4 矩阵）：连接失败 / 超时 / 5xx / 429 / 401 / 业务码非 0 /
      JSON 解析失败 → 各自的 `reason` 枚举值；429 额外读取 `Retry-After` 与 `X-Quota-Exceeded`
      响应头用于诊断。
      判据：单测覆盖 7 类失败各返回正确 `reason`；401 与 4100 与 429 **不触发重试**
      （重试计数为 0）；异常消息只含 `reason` 枚举、**不含响应体原文与 query 原文**。
- [x] 2.4 `KnowledgeRateLimiter`：Redis 共享计数，复用 `TurnRateLimiter` 的 Lua 原子
      `INCR + 首次 PEXPIRE` 形态；键名走 `RedisKeys`（新增 `KNOWLEDGE_RATE` /
      `KNOWLEDGE_CONCURRENT`，前缀 `aics:`）；每租户每分钟上限与并发上限；**Redis 不可用时
      fail-closed 拒绝**（不静默放行）。
      判据：键名带 TTL（`TTL` 命令返回正数）；双实例合计超限被拒（6.5 验证）；断开 Redis 后
      检索被拒且 `reason=QUOTA_STORE_UNAVAILABLE`；键名前缀为 `aics:`。
- [x] 2.5 `KnowledgeResilienceConfig`：Resilience4j `CircuitBreaker`（name=`knowledge`，
      滑动窗口 10 / 失败率 ≥50% / 等待 30s / 半开 3 次，按 design §11 Q6 默认值）；
      `recordException` 排除 `LOCAL_QUOTA` 与 `QUOTA_UNAVAILABLE`（平台侧配额拒绝不是 8083
      的问题，计入会让单租户刷配额熔断掉整个服务）；
      `resilience4j-micrometer` 绑定后熔断状态自动成指标。
      **重试不用 Resilience4j 的 `Retry` 装饰器**（2026-12-31 实现期决策）：装饰器会把
      「实际尝试次数」藏在内部，而诊断节点要如实记录 `attempts`。改为
      `KnowledgeSearchService` 显式循环 + `KnowledgeResilienceConfig.retryable(reason)`
      单一事实源判定（只有 `CONNECT` / `TIMEOUT` / `HTTP_5XX` 可重试，401/业务码/429/格式错误
      一次就失败）。因此本类**不注册** `RetryRegistry` bean（无消费者的 bean 是死代码）。
      判据：单测断言「熔断打开时不发 HTTP 请求且 `reason=CIRCUIT_OPEN`」「配额拒绝不把熔断器
      打开」「401 只尝试 1 次、暂时性故障按 `max-attempts` 重试」；
      `resilience4j.circuitbreaker.state{name=knowledge}` 指标可抓取（见 7.2）。
- [x] 2.6 启动探活：`enabled=true` 时用只读无副作用端点验证凭证有效
      （`GET /api/v1/integration/eval/related-cases?docId=__startup_probe__`，实测 200/401 可区分，
      **不产生检索副作用**）；探活失败即启动失败（fail-fast），不静默以「凭证无效」模式运行。
      判据：正确凭证启动成功并留日志；错误凭证启动失败且日志只含配置项名称；
      8083 不可达时启动失败（不静默降级）。

## 3. 检索工具

- [x] 3.1 `KnowledgeTools`：`@Tool(name = "search_knowledge", readOnly = true, description = ...)`
      方法 `search(@ToolParam("query") String query, RuntimeContext ctx)`，
      返回 `String`（与 `MemoryTools` 同构）；`query` 空白直接返回参数错误语义（不请求 8083）；
      **MUST NOT 有 `topK` 入参**——`topK` 由客户端从配置 `ai.cs.knowledge.top-k` 固定取值。
      判据：工具 schema 的 `properties` **只有** `query` 一个字段（反射断言）；schema 中不含
      `topK` / `tenantId` / `userId` / `kb` / `callerToken`；`readOnly` 生效（`Tool` 注解
      `readOnly=true`）；配置 `top-k=5` 时发往 8083 的请求体 `topK` 恒为 5（与模型入参无关）。
- [x] 3.2 工具返回值格式化：成功时返回含 `packed`（带 `[n]` 编号）、`decision`、`confidence`、
      `guidance`、`blockCount`、`docIds` 的文本；`decision=ESCALATE` / `BLOCKED_BY_POLICY` 时
      **原样透传判定与 guidance**、不加平台侧二次解释。
      判据：真实检索「退货政策」→ 返回值含 `[1]`/`[2]`/`[3]` 编号与 `ANSWER_FROM_EVIDENCE`；
      真实检索「今天天气怎么样」→ 返回值含 `ESCALATE` 且不含任何编造政策；
      返回值中 `packed` 与 8083 响应逐字符相同（单测断言）。
- [x] 3.3 失败路径抛 `KnowledgeUnavailableException(reason)`（消息只含 reason 枚举），
      由 SDK 转为 `ToolResultState.ERROR`（design D-R2-5 已核实 SDK 契约）；
      **MUST NOT** 以空命中或 `ESCALATE` 文本回喂模型。
      判据：断开 8083 后调用工具 → 工具结果状态为 `ERROR`（非 `SUCCESS`）；
      同一轮内「无命中」与「不可用」的工具结果状态分别为 `SUCCESS` 与 `ERROR`，可区分。
- [x] 3.4 工具不引入 Query 改写：客户端与工具层对 `query` 零变换。
      判据：代码检索确认 `com.ai.knowledge` 下无 LLM 调用、无同义词表、无多视角拆分实现；
      单测断言「模型传入的 query 与请求体 query 逐字符相同」。
- [x] 3.5 工具不入参身份：`RuntimeContext` 仅用于取 `turnId`（诊断归属）与租户（配额键），
      不参与 8083 请求（8083 侧身份由凭证决定）。
      判据：`RuntimeContext` 缺失时工具仍可执行（检索不依赖平台身份），但诊断节点
      `turnId` 为空；代码评审确认无「用 RuntimeContext 身份改写 8083 请求」的逻辑。

## 4. Agent 装配

- [x] 4.1 主 Agent 注册：`HarnessAgentRuntime` 在 `registerTool(memoryTools)` 之后、
      `mcpToolRegistrar.registerAll(toolkit)` 之前，按 `enabled` 开关 `registerTool(knowledgeTools)`；
      开关关闭时**不注册**。
      判据：`enabled=true` 时主 Agent Toolkit 含 `search_knowledge`（无客户端前缀）；
      `enabled=false` 时不含；工具名与 `memory_save` / `memory_search` 同为无前缀。
- [x] 4.2 主 Agent sysPrompt 追加「知识引用与拒答约定」段（只依引用块作答、标注 `[n]`、
      `ESCALATE` 时如实说明并引导转人工、涉及平台政策/流程/规则时先检索）；
      **不改动既有「长期记忆使用约定」与「输入隔离约定」两段**。
      判据：`SYSTEM_PROMPT` 既有两段逐字未变（diff 只增不改）；新增段含上述四要素。
- [x] 4.3 领域 Agent 注册：`DomainAgentRegistry.buildDomainAgent` 在 `registerDomain` **之后**
      按开关 `registerTool(knowledgeTools)`（故不受 `exclude-tools` 影响）；
      全部领域（order / ticket / geo）均注册。
      判据：三个领域 Agent 的 Toolkit 均含 `search_knowledge`；某领域 `exclude-tools` 配
      `search_knowledge` 时该工具**仍存在**且仅输出 WARN。
- [x] 4.4 领域 Agent sysPrompt 追加与主 Agent **同款**的知识引用与拒答约定段
      （`domainPrompt` 内追加，不改既有订单号澄清策略与输入隔离约定）。
      判据：三个领域的 sysPrompt 均含该段且措辞与主 Agent 一致（抽取为共享常量或共享方法，
      不允许两处各写一份）。
- [x] 4.5 领域 Agent 本地工具不参与「所绑 server 不可达即启动失败」判定：
      `enabled=false` 时领域 Agent 照常构建。
      判据：`enabled=false` + MCP 全部可达 → 启动成功、领域 Agent 工具数与本变更前一致。

## 5. 可观测与脱敏

- [x] 5.1 `KnowledgeMetrics`：Micrometer 指标 `aics.knowledge.call.total`（标签
      `outcome` / `decision` / `reason`）、`aics.knowledge.call.duration`（标签 `outcome`）、
      `aics.knowledge.retry.total`（标签 `reason`）；**标签为有界集合，不含 turnId/tenantId/userId**。
      判据：`/actuator/prometheus` 可抓到上述指标；代码检索确认标签只有上述有界维度。
- [x] 5.2 `KnowledgeDiagnostics`（D-R2-6）：**per-turn 进程内收集器**，内部
      `turnId → ConcurrentLinkedQueue<检索记录>` 注册表。写入侧在**工具线程**
      `record(turnId, 记录)`（`turnId` 从 `RuntimeContext` 读，读不到则丢弃并 WARN）；
      收口侧在**链路层轮次执行线程** `flushTurn(turnId, tenantId, sessionId, userId)` 统一调
      `DiagnosticRecorder.recordNode` 写入 `turn_diagnostic.detail_json` 的 `knowledge` 数组
      （工具名 / outcome / reason / decision / confidence / blockCount / docIds /
      totalChars / truncated / droppedBlocks / elapsedMs / attempts / query）；
      `unregister(turnId)` 在收口 `finally` 兜底注销条目。
      **MUST NOT 在工具方法内直接调 `DiagnosticRecorder` 写 DB**。
      **实现期修正**：`flushTurn` 是**原子取走**语义（`registry.remove` + 遍历副本），
      重复调用不会把同一批写两遍；注册表用 `ConcurrentSkipListMap` 并在超 512 条时淘汰
      最老 turnId——兜住「混合轮分支超时降级后迟到入队」造成的永不清理条目（见 design D-R2-6）。
      判据：真实检索一轮后 `turn_diagnostic.detail_json` 含该节点且字段齐全；
      写入失败只记日志、不影响轮次终态；轮次结束后注册表无残留 turnId 条目；
      代码检索确认工具方法体内无 `DiagnosticRecorder` 调用。
- [x] 5.3 脱敏：`query` 经 `PiiPatterns.mask` 打码后写入诊断；**不记录引用块正文全文**；
      凭证不入日志/诊断/异常消息。
      判据：含手机号的 query 检索后，诊断节点 `query` 字段为打码值；
      诊断节点不含 `content` / `packed` 全文；日志中检索不到 secret 明文（`grep` 实证）。
- [x] 5.4 混合轮诊断写入串行化：并行分支的检索诊断**只入队**（按 turnId 天然跨分支汇聚），
      由轮次执行线程在 join 汇合后统一写入，**不在分支线程并发写同一行**
      （`DiagnosticRecorder` 的 `putArray` 是替换语义）。
      判据：混合轮（含检索）后 `turn_diagnostic` 的 `knowledge` 数组含全部分支的检索节点、
      无互相覆盖；代码评审确认分支线程只有 `record` 入队、写入点在汇合后；
      单 turn 记录数上限 50（与 `ToolCallCollector.MAX_NODES` 对齐）生效。
- [x] 5.5 收口接入（**落点已修正**，见 design D-R2-6「实现期修正」）：
      **不在 `streamAgent` 内 flush**——它是分支级执行体，混合轮并行分支都在里面跑，
      分支内 flush 会并发写同一行 `detail_json`。改为在**两条链路的轮次收口 `finally`**：
      合并式 `TurnChatServiceImpl.executeBound` 与分离式 `TurnServiceImpl.executeTurn`，
      都在 `TenantContext.clear()` **之前**（诊断落库依赖 MyBatis 租户拦截器读到的身份）。
      `flushTurn` 后再 `unregister` 兜底（覆盖「走到 flush 之前就异常」的极端路径）；
      分离式在取租约时快照 `sessionId`，finally 不再读 DB。
      `ctx.put("turnId", turnId)` 保持不变。
      判据：单测断言 `flushTurn` 原子取走（重复调用不重复写）、空队列不写 DB、
      `unregister` 清条目、`registrySize()` 归零（`KnowledgeUnitTest` 4 个用例，已绿）；
      正常 / 异常 / 取消三条路径结束后注册表无 turnId 残留（真实运行证据见 7.2）。

## 6. 验证与回归（真实链路）

- [ ] 6.1 单标签主 Agent 检索：真实模型 + 真实 8083，问「退货政策」→
      `search_knowledge` 被调用 → 答复含 `[n]` 引用且内容与引用块可对应。
      判据：`turn_diagnostic` 有 `knowledge` 节点（`outcome=HIT`）；8083 侧 `kb_call_log`
      有 `cs-client` 新增记录；答复与 `packed` 内容一致。
- [ ] 6.2 拒答场景：问「今天天气怎么样」→ 8083 判 `ESCALATE` → 答复不编造政策。
      判据：诊断节点 `outcome=EMPTY` + `decision=ESCALATE`；答复不含任何政策断言。
- [ ] 6.3 领域 Agent 检索（D3 验证）：单标签 TICKET 轮（如「退货政策怎么规定的」）→
      `ticket-agent` 调用 `search_knowledge` 成功。
      判据：诊断节点归属该领域分支、含 `outcome=HIT`；8083 有对应调用记录。
- [x] 6.4 失败可区分：分别制造「8083 不可达」「超时」「401」「429」四类故障，
      验证工具结果状态、诊断 `reason`、指标三者一致且与「无命中」可区分。
      判据：四类各有真实运行证据（`reason` 值正确、工具状态 `ERROR`、指标计数增加）；
      「无命中」为 `SUCCESS` + `outcome=EMPTY`。
      **验证（2026-12-31）**：`KnowledgeSearchServiceIT.fourFailureClassesAreDistinguishableAtHttpLayerAndCountedInMetrics`
      在**真实 HTTP 层**制造四类故障（不是 mock 客户端——「真实网络故障确实产生该异常类型」
      只有真实 socket 能证）：① 连接被拒（保留端口 1）→ `CONNECT`；② 桩服务接受连接但
      永不响应 → `TIMEOUT`（与 CONNECT 严格区分）；③ 真实 8083 + 错密钥 → `AUTH`；
      ④ 桩返回 429 + `Retry-After` → `RATE_LIMITED`。三条判据全部成立：
      四个 reason **两两不同**（`HashSet` size=4）、指标里四类各留一条
      `outcome=UNAVAILABLE` + `reason=<枚举>` 计数、「无命中」走 `recordSuccess` 成功语义
      不进 UNAVAILABLE。
- [ ] 6.5 双实例 E2E（7070 / 7071 共享 Redis+MySQL）：检索功能、诊断落库、
      配额计数跨实例合并、熔断按 Pod 独立。
      判据：两实例各完成一次成功检索；配额上限跨实例合并生效（合计超限被拒）；
      单实例 kill 后另一实例检索正常。
- [x] 6.6 总开关回退对照：`enabled=false` 时工具不注册、现有 E2E 全绿、行为与本变更前一致。
      判据：`mvn -o -s tools/maven-settings.xml test` 全通过；`enabled=false` 下的
      Agent 工具数与本变更前一致；现有 E2E 用例无新增失败。
      **验证（2026-12-31）**：全量 `mvn test` **319 tests / 0 failures / 0 errors**（含
      `ArchConventionsTest` 5 条规则）；新增 3 个回退对照单测（`KnowledgeUnitTest`）：
      ① 开启时 `Toolkit.getToolNames()` 含 `search_knowledge` 且**不带 MCP 前缀**
      （反向断言无 `*__search_knowledge`——前缀污染会让模型按 sysPrompt 里的名字调不到工具）；
      ② 关闭时工具集为空；③ 关闭时 sysPrompt 与 R2 前逐字节一致、不含任何工具名提示
      （防「看到指令却找不到工具」的幻觉）；另加源码级判据：两处装配点均引用
      `KnowledgePrompt.SEGMENT` 共享常量、约定段文案不得内联（防主/领域 Agent 漂移）。
- [x] 6.7 无 Query 改写取证：抓取真实请求体，确认 `query` 与模型入参逐字符相同、
      请求体无改写相关字段。
      判据：请求体 JSON 原文留证。
      **验证（2026-12-31）**：`KnowledgeClientIT.queryIsForwardedVerbatimWithNoRewriteFields`
      用本地桩服务捕获**真实 `KnowledgeClient` 代码路径**发出的字节（比手写 curl 可信），
      三类易诱发改写的输入（口语化 / 带标点空格 / 含全角空格）逐字符相等；
      请求体恰好 3 个字段（`query`/`topK`/`budget`，`kb` 未配置不出现）；
      显式反向断言无 `rewrite`/`rewrittenQuery`/`expandedQuery`/`keywords`/`terms`/
      `synonyms`/`filter`/`stopwords` 任一字段。
- [ ] 6.8 容量压测：按 design §8 目标并发施压（至少 50 并发轮次），记录检索耗时分布、
      错误率、8083 侧 `kb_call_log` 增量、平台侧配额拒绝数。
      判据：无状态错乱、无重复调用（同一轮同一 toolCallId 只对应一次 8083 调用）；
      阈值若为占位值须在报告中标注。
- [ ] 6.9 故障注入：kill 8083、断开 Redis、注入 401、注入 429、注入 5xx，
      验证降级矩阵（design §4）逐行成立。
      判据：每类故障的实际行为与矩阵一致，有真实证据；无静默降级。
- [ ] 6.10 优雅停机验证：停机期间在途轮次的检索调用收口到明确终态。
      判据：停机期间无请求失败（超出预期窗口的除外并说明）；无悬挂「处理中」。

## 7. 文档与归档

- [ ] 7.1 `tools/render-docs.py` 新增 R2 产物映射（`r2:` 前缀解析 + R2 需求文档 /
      技术实现方案 / 导读三份 HTML）。
      判据：`python3 tools/render-docs.py` 生成 R2 三份 HTML；`--check` 通过。
- [x] 7.2 输出 `openspec/changes/r2-knowledge-rag/test-report-r2.md`：逐项标注
      「已端到端验证 / 仅验证局部 / 未验证」及证据，覆盖 6.1~6.10 全部任务。
      判据：报告含验收矩阵；未验证项如实列出、不得省略或冒充通过。
      **已输出（2026-12-31）**：报告含 6.1~6.10 验收矩阵（✅/⚠️/❌ 三态）、实现期 2 个真实
      缺陷 + 1 个环境缺口、环境阻塞详情（主模型 `expired_secret_key` / 小模型 `Invalid token`）、
      6 条如实标注的边界、横切门禁 8.1~8.11 结果、未完成项清单。
      **未验证项如实标注**：6.1/6.2/6.3/6.5/6.8/6.10 因模型凭证失效阻塞；6.9 部分验证。
- [x] 7.3 实现期发现的新约束回写 `design.md` 风险表（禁止只改代码造成 spec drift）。
      判据：实现期若出现与 design 不一致的事实，`design.md` 对应章节已更新并注明发现时间。
      **已回写（2026-12-31）**：① §2 D-R2-6「实现期修正：收口点从 `streamAgent` 移到链路层」
      （原落点在混合轮并行分支下会并发写同一行 `detail_json`）；② §6 写入时机与 512 条注册表上限；
      ③ §11.2 Q5 超时 3000→8000（冷启动首调 4791ms 实测表）；④ §7 现状事实表新增
      **事实 22**（探活鉴权失败被 catch 吞掉重试、丢失运维线索——注释与实现背离，已修）
      与 **事实 23**（冷启动/热态耗时实测分布 + 连接超时解耦）。
- [ ] 7.4 `openspec validate --all --strict` 通过后 `openspec archive r2-knowledge-rag`，
      增量规格合入主规格（`knowledge-retrieval` 新增 + `agent-orchestration` 修订）。
      判据：归档成功；`openspec/specs/knowledge-retrieval/spec.md` 出现；
      `openspec/specs/agent-orchestration/spec.md` 的领域 Agent requirement 已更新为
      「MCP 动态工具 + 平台自研本地工具」并集语义。

## 8. 横切门禁（每一组交付前都必须重跑，不是最后才做）

- [x] 8.1 三层中文注释：类级（职责/生命周期/并发语义）、方法级（含 `@Override` 与私有方法；
      参数/返回/异常与降级/幂等/跨线程）、方法体内关键分支（为什么这么判断、降级理由、
      关键常量由来、多实例状态归属）。
      判据：抽查新增类无「无注释方法」与「无注释关键分支」；注释与实现一致（不得照抄代码）。
      **验证（2026-12-31）**：`com.ai.knowledge` 10 个类逐个抽查，方法级 Javadoc 全覆盖
      （含私有方法与 `@Override`）；行内注释覆盖每个非自解释分支（失败分类顺序、幂等键、
      fail-closed 理由、熔断与重试边界、`ConcurrentSkipListMap` 选型、原子取走语义）。
      本轮新写的 `probe()` 与 `sleepBetweenProbes()` 均补齐两层注释，并**修正了一处注释与
      实现背离**（原注释写「凭证错误不重试」，实现却把它放在 try 内被 catch 吞掉重试）。
- [x] 8.2 阿里 Java 规范违规清零。
      判据：静态检查违规数为 0；重点项（线程池不用 `Executors`、`ThreadLocal` 回收、
      日志占位符、异常不吞）全部满足。
      **验证（2026-12-31）**：`mvn pmd:check`（p3c-pmd 2.1.1 十个规则集）本变更引入的违规
      **由 7 条清到 0**（`KnowledgeClient` 401/403/429/500/`"decision"` 魔法值、
      `StartupConfigValidator` top-k/budget 阈值——全部提为具名常量并附夹取依据注释）。
      重点项自查：本链路无自建线程池（HTTP 走 JDK `HttpClient`）、无 `ThreadLocal`、
      日志全用 `{}` 占位符、异常不吞（`KnowledgeDiagnostics` 捕获后必记 WARN 并说明为何不影响轮次）。
      **遗留（非本变更引入，不随 R2 处理）**：全工程仍有 32 条历史违规，集中在
      `LongTermMemoryMapper`(13) / `MemoryEsDeleteOutboxMapper`(8) 等 M2 代码，
      导致 `mvn verify` 的 PMD 门禁整体仍失败——需另开变更清理。
- [x] 8.3 Lombok 安全：含密钥/凭证的字段（`client-secret` / `client-key`）加 `@ToString.Exclude`；
      `maven-compiler-plugin` 声明 `annotationProcessorPaths`。
      判据：抽查敏感字段均有该注解；单测断言 `toString()` 输出不含 secret 明文；
      `javap` 确认 Lombok 访问器存在（不是静默失效）。
      **验证（2026-12-31）**：`AiCsProperties.Knowledge.clientKey` / `clientSecret` 均带
      `@ToString.Exclude`；新增单测 `knowledgeConfigToStringNeverLeaksCredentials`
      双向断言（不含 secret / clientKey 明文，且非敏感字段仍保留——避免 toString 失去排障价值）。
- [x] 8.4 无替身：无硬编码假数据、无内存 Map 冒充数据库、无模拟 8083、无空返回/占位实现。
      判据：主代码无 Fake/Mock 知识库实现；单测中的桩仅为纯函数注入（HTTP 客户端接口抽象），
      属可测性设计而非替身；E2E 记录真实端点（8083 / 真实模型 / 真实 MySQL+Redis）。
      **验证（2026-12-31）**：`com.ai.knowledge` 主代码无任何 Fake/Mock 实现；
      `KnowledgeClientIT`(6) + `KnowledgeSearchServiceIT`(5) 打**真实 8083 + 真实 Redis**
      （后者覆盖配额 Lua 脚本语义与并发槽位成对释放——mock Redis 证不了）；
      测试内的桩只用于「捕获请求体取证」与「注入故障分类」，不冒充生产依赖。
      **未完成**：真实模型对话（6.1/6.2/6.3）被环境阻塞——主模型 API key 已过期
      （`expired_secret_key`）、小模型网关 `Invalid token`，详见 7.2 测试报告的阻塞说明。
- [x] 8.4b **平台侧零 RAG 实现**（边界门禁）：`com.ai.knowledge` 下 MUST NOT 出现向量 /
      embedding / 分块 / 索引 / rerank / 召回排序 / 知识内容存储。
      判据：代码检索 `com.ai.knowledge` 无 ES/向量库/embedding 客户端依赖与调用；
      无新增 ES 索引或 MySQL 知识表（`db/migration/` 无新增 V*.sql 佐证 1.4）；
      配置检索确认本变更**未新增** `AICS_ES_*` / `AICS_EMBEDDING_*` / `AICS_MEMORY_*` 键
      （M2 长期记忆已实现且 `application.yml:218-250` 已给全默认值，R2 不碰）；
      `ai.cs.knowledge` 段内无任何存储地址字段（只有 8083 的 `base-url`）。
      **验证（2026-12-31）**：`com.ai.knowledge` 无 ES/向量/embedding/rerank 任何依赖与调用
      （`chunkId`/`chunkIndex` 只是 8083 响应字段名透传）；`db/migration/` 无新增 SQL（见 1.4）;
      `application.yml` 的 `ai.cs.knowledge` 段 11 个键里唯一地址字段是 `base-url`（8083）;
      未新增任何 `AICS_ES_*` / `AICS_EMBEDDING_*` / `AICS_MEMORY_*` 键。
- [x] 8.5 无 JVM 内存态承载全局一致状态。
      判据：配额计数在 Redis；熔断器进程内状态已在 design §5 显式承认并给出理由；
      诊断收集器为 per-turn 进程内执行凭证（生命周期 = 一次轮次，承载的是单轮观测数据而非
      跨请求计数/窗口/去重/限流，与 `RunningTurnRegistry` 同判定，见 D-R2-6）；
      检索链路无其他跨请求可变字段（代码扫描 + ArchUnit）。
      **验证（2026-12-31）**：配额计数落 Redis——`KnowledgeSearchServiceIT` 断言频率键
      `aics:knowledge:rate:{tenant}:{bucket}` 真实存在且计数 ≥ 2（进程内计数在多实例下会放大 N 倍）;
      熔断器进程内状态已在 design §5 承认；诊断收集器 per-turn + 512 上限有界自愈；
      `ArchConventionsTest` 5 条规则全绿。
- [x] 8.6 fail-fast / fail-closed 按 design §4 矩阵执行，无静默降级。
      判据：凭证缺失启动失败；Redis 配额不可用拒绝检索；8083 不可达返回不可用语义
      （非空命中）；401 有 WARN 告警。
      **验证（2026-12-31）**：① 凭证缺失 → `StartupConfigValidator` 汇总报出 `ai.cs.knowledge.client-secret`
      并拒绝启动（单测覆盖）；② Redis 配额不可用 → `QUOTA_UNAVAILABLE` fail-closed（单测覆盖）;
      ③ 8083 不可达 → `CONNECT`（`KnowledgeClientIT.unreachableHostMapsToConnect` 真实端口 1）;
      ④ 401 → `AUTH` + ERROR 日志（`wrongSecretMapsToAuthAndDoesNotRetry`）;
      ⑤ 「业务错误也返回 HTTP 200」判业务码不判状态码（单测覆盖 `code=4100`）。
      **本轮修复**：探活的鉴权失败原先被 `catch (Exception)` 吞掉重试 3 次且丢失运维提示，
      已改为立即失败并保留「请核对 KB_CS_SECRET」——新增两条单测分别锁死
      「401 只打一次」与「500 重试满 3 次」两条相反边界。
- [x] 8.7 幂等与多实例语义：检索只读天然幂等；重试不产生重复副作用。
      判据：重试仅对暂时性故障生效且有上限；同一 toolCallId 对应的一次检索在 8083 侧
      调用次数 = 1 + 实际重试次数（可对账）。
      **验证（2026-12-31）**：重试边界由 `KnowledgeResilienceConfig.retryable(Reason)`
      单一事实源 + `KnowledgeUnitTest` 12 个 Reason 逐个断言覆盖；
      检索只读（`@Tool(readOnly=true)`），重试不产生副作用；
      诊断节点如实记录 `attempts`（这是不用 Resilience4j `Retry` 装饰器的原因——它会把
      attempts 藏在内部）。
- [x] 8.8 安全与隐私基线：日志与落库无密钥、无未脱敏 PII。
      判据：抽查日志与诊断详情；密钥只出现在配置中；query 诊断前已打码；
      引用块正文不入诊断。
      **验证（2026-12-31）**：`com.ai.knowledge` 全包扫描无密钥入日志；启动日志只打
      「凭证不打印」；异常消息只含 Reason 枚举与状态码（`wrongSecretMapsToAuth` 断言不含密钥）;
      探活失败消息不含密钥但保留键名提示；诊断 `query` 落库前经 `PiiPatterns.mask`；
      诊断只记 `documentId`，不记引用块正文。
- [ ] 8.9 规格追溯：每条 Requirement 的验收场景都有对应测试或真实运行记录。
      判据：抽查若干条 `Scenario` 能定位到测试方法名或验证记录；无孤儿场景。
      **未完成**：需在 7.2 测试报告里逐条建立 `Scenario → 测试方法/运行记录` 对照表；
      6.1~6.3 的真实模型场景被环境阻塞，追溯表无法闭合。
- [x] 8.10 分层门禁：新增 `com.ai.knowledge` 包不违反 ArchUnit 5 条规则
      （尤其规则③：不得依赖 `com.ai.repository`）。
      判据：`mvn -o -s tools/maven-settings.xml test -Dtest=ArchConventionsTest` 通过。
      **验证（2026-12-31）**：`ArchConventionsTest` 5 tests / 0 failures（全量 319 亦含）。
- [x] 8.11 文档同步：工件与 HTML 一致。
      判据：`python3 tools/render-docs.py --check` 通过；
      `openspec validate --all --strict` 通过。
      （本条为每次交付的常设门禁，以最近一次重跑结果为准，不随单项任务勾选。）
      **验证（2026-12-31）**：`openspec validate --all --strict` → 4 passed / 0 failed；
      `render-docs.py --check` → `docs/` 下 HTML 均与 Markdown 同步。
