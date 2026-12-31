# Proposal: R2 知识检索接入（RAG）

> 状态：**需求文档，待确认**。确认前不进入实现阶段。
> 本文件 + `specs/` 下的增量规格共同构成《需求文档》；`design.md` + `tasks.md` 构成《技术实现方案》。

## Why

R1 交付了完整的 Agent 轮次闭环，R3 交付了意图路由与领域 Agent 编排，但**平台至今没有任何
知识来源**。今天用户问「退货政策」「退款要多久」，模型只有两种结局：要么凭 system prompt
里的「不得编造平台政策与流程」硬约束拒答，要么幻觉出一段政策——两种都是不可接受的生产行为
（R3 proposal 已明确：GENERAL 知识问答在本阶段由主 Agent 基于上下文回答，靠 prompt 硬约束兜底，
**这是 R3 显式留下的缺口**）。

与此同时，独立知识库服务 8083 已经是一个**完整的、经过真实流量验证的 RAG 底座**：
多视角混合召回（BM25 + kNN）、精排、文档级 ACL、调用方配额、查询守卫、CRAG 自评、
检索 trace 与监控面板一应俱全，并且 `customer-service-agent`(8080) 已用 `cs-client` 凭证
完成切流（`CS_KB_REMOTE_MODE=REMOTE`）。**能力不需要新建，需要接入。**

本变更把知识检索作为**平台自研工具**接入主 Agent 与全部领域 Agent：模型按需调用，
检索结果带引用编号与置信判定进入上下文，判定为「无依据」时明确要求模型不编造。
这是 RAG 两种主流接入形态中的「检索工具（agentic retrieval）」一路——理由见 design §2 D-R2-1。

**已拍板的四项决策（2026-12-31 用户确认）**：

| # | 决策 | 落点 |
|---|---|---|
| D1 | 凭证复用 8083 已注册的 `cs-client`（不新建调用方） | design §3 |
| D2 | **不做 Query 改写**——平台侧不改写用户 query，原样送 8083 | design §2 D-R2-2 |
| D3 | 领域 Agent **也挂** `search_knowledge`（不止主 Agent） | design §2 D-R2-3 |
| D4 | **`topK` 用配置默认值即可**——工具入参只有 `query`，不暴露 `topK` 给模型 | design §2 D-R2-4、spec Req 1 |

## What Changes

- 新增**知识检索客户端**（`com.ai.knowledge`）：以 HTTP 调用 8083 的
  `POST /api/v1/integration/context/pack`，复用 `cs-client` 服务间凭证
  （`X-Client-Key` / `X-Client-Secret`），凭证来自环境变量、缺失即启动失败。
- 新增**平台自研工具 `search_knowledge`**：注册进主 Agent 与全部领域 Agent 的 Toolkit，
  形态与既有 `memory_save` / `memory_search` 完全一致（`@Tool` 注解 + `RuntimeContext` 取身份）。
  工具入参**只有 `query` 一个字段**，**不接受模型传 `topK` / 租户 / 用户 / 知识空间**——
  召回条数 `topK` 恒取平台配置 `ai.cs.knowledge.top-k`（默认 5），模型不参与
  （决策见 design §2 D-R2-4：少一个可幻觉参数、召回体积可预算、同一 query 行为恒定）。
- **工具返回值是「可直接注入 prompt 的证据块」**：8083 返回的 `packed`（带 `[n]` 引用编号的
  拼装文本）+ `decision` / `confidence` / `guidance` 原样透传给模型——模型不需要自己拼装、
  也不允许在 `ESCALATE` 判定下凭引用块作答（判定语义由 8083 单点裁决，平台不二次解释）。
- **失败与拒答的确定性话术**：检索超时/熔断/5xx/限流时，工具返回明确的「知识检索暂不可用」
  类结果（`ToolResultBlock` 错误语义），**不返回空命中**——空命中会被模型当成「知识库里没有」
  从而编造或错误拒答，两者必须可区分。
- 新增**检索调用韧性**：Resilience4j 熔断 + 重试（仅对暂时性故障重试，**不重放已成功请求**）、
  独立超时预算、客户端侧并发与频率保护（Redis 共享计数，多实例合并生效）。
- 新增**检索可观测**：`KNOWLEDGE` 诊断节点（工具名/耗时/decision/confidence/blockCount/
  引用文档 id 列表/降级原因）写入 `turn_diagnostic.detail_json`，Micrometer 指标
  （调用量/耗时/decision 分布/降级计数/熔断状态）可抓取。
- 新增**灰度开关**：`ai.cs.knowledge.enabled` 总开关（默认 false）。关闭时工具不注册、
  轮次行为与 R2 前逐字节一致（与 R3 总开关同款回退语义）。
- **sysPrompt 增量**：主 Agent 与领域 Agent 的 system prompt 增加「知识引用与拒答约定」段
  （只依据引用块作答、标注 `[n]`、`ESCALATE` 时如实说明并引导转人工），不改动既有段落。

**本变更不做**（边界显式列出）：

- **不在本平台实现任何 RAG 能力**：本变更只是**以 HTTP 客户端方式调用 8083 已有的检索
  能力**（CONSTITUTION §10）。平台**不做**向量化 / embedding、**不建**向量或全文索引、
  **不做**分块、**不做** rerank 与召回排序、**不存**任何知识内容——这些全部在 8083 内部
  （`SearchPipelineService` / `ContextPackService`）。平台新增的 `com.ai.knowledge` 只有
  请求构造、响应解析、失败分类、韧性、配额。**不新增** `AICS_ES_*` / `AICS_EMBEDDING_*` /
  `AICS_MEMORY_*` 任何键（那些属 M2 长期记忆，`application.yml:218-232`，与 R2 无关）。
  门禁见 tasks 8.4b。
- **不做 Query 改写**（D2）：不引入平台侧 LLM 改写/多视角扩展。8083 侧自带的
  规则视角扩展（`QueryEnhancerService`）与 LLM 改写（`QueryRewriteService`）由 8083 自己的开关
  控制，本平台**不传任何改写相关参数、不感知其存在**（详见 design §2 D-R2-2 与 §7 现状事实）。
- **不做预注入式 RAG**（每轮先检索再拼 prompt）：本阶段只做检索工具一路。理由与后续增强路径见
  design §2 D-R2-1；预注入形态留待金标集（R5）给出「工具式 vs 预注入式」的质量对比数据后再决策。
- **不做知识写入/治理**：不调用 8083 的导入、审核、版本、下线、缺口反哺等管理域端点
  （那些要求 ADMIN 会话凭证，与服务间凭证是两条通道）；知识内容治理仍归 8083。
- **不做转人工与坐席接管**（R2 路线图里的另一半）：本变更只做 RAG 那一半。
- **不做接入治理增强**（应用凭证、签名、配额、审计）：沿用 R1 决策，不进本阶段。
- **不做多知识空间路由**：`kb` 空间参数不暴露给模型（模型不知道空间 id，也不允许选空间）；
  由平台配置固定（默认不传 = 8083 按调用方租户可见范围全量检索）。理由见 design §2 D-R2-4。
- **不做检索结果缓存**：8083 侧已有 L5 缓存（`trace.cacheHit` 可观测），平台侧再加一层
  只会引入「知识更新后平台仍返回旧内容」的一致性问题。

## Capabilities

### New Capabilities

- `knowledge-retrieval`: 知识检索客户端（8083 契约、凭证、超时、熔断重试、配额保护）、
  `search_knowledge` 工具契约与返回值语义、拒答与失败的可区分性、引用与溯源、
  检索可观测（诊断节点与指标）、总开关回退、多实例语义

### Modified Capabilities

- `agent-orchestration`: 领域 Agent 的工具集定义发生变化——从「仅所绑 MCP server 的
  tools/list 动态全量」扩展为「所绑 server 动态全量 + 平台自研本地工具（含 `search_knowledge`）」。
  这是 spec 级行为变化（领域 Agent 的工具边界定义被改写），需增量规格说明本地工具与
  MCP 工具的边界、以及本地工具不受 `exclude-tools` 影响。

## Impact

**新增代码**（包 `com.ai.knowledge`）：检索客户端、工具类、配置属性、韧性装配、指标。
**修改代码**：`AiCsProperties`（新增 `Knowledge` 配置段）、`StartupConfigValidator`
（新增凭证 fail-fast 校验）、`HarnessAgentRuntime`（主 Agent 注册工具 + sysPrompt 段）、
`DomainAgentRegistry`（领域 Agent 注册工具 + sysPrompt 段）、`application.yml`。
**修改本机配置**：`.env`（本机实际加载的文件，`README.md:150` 的
`set -a && source .env && set +a`）必须补 `AICS_KNOWLEDGE_*` 与 `KB_CS_SECRET`，
否则 `enabled=true` 起不来。

**外部依赖**：8083 `knowledge-base-service`（`POST /api/v1/integration/context/pack`，
`cs-client` 凭证）。**复用既有 `cs-client`，不新建调用方、不改 8083 任何配置或数据**
（CONSTITUTION §1：既有资产不得影响）。

**不受影响**：8080 客服平台（`cs-client` 的 qps=100 配额由两平台共享，本变更会新增流量——
design §8 给出容量核算与告警阈值）、8083 的库/Redis 键空间/端口、8081 MCP server。

## 完成定义

1. 真实链路成立：用户问「退货政策」，主 Agent 调用 `search_knowledge`，8083 真实返回，
   最终答复含 `[n]` 引用编号且内容与引用块一致（`turn_diagnostic` 可见 KNOWLEDGE 节点与
   引用文档 id）；
2. 拒答可区分：8083 判 `ESCALATE`（如「今天天气怎么样」）时，答复不含编造政策，且
   `turn_diagnostic` 记录 `decision=ESCALATE`；
3. 失败可区分：8083 不可达 / 超时 / 限流时，工具返回「检索不可用」语义，
   与「检索无命中」在诊断与指标上可区分，答复不编造政策；
4. 领域 Agent 同样具备检索能力（D3）：单标签 ORDER/TICKET/GEO 轮次里领域 Agent
   调用 `search_knowledge` 的真实证据；
4b. 工具 schema 只有 `query` 一个字段（D4）：反射断言 `properties` 不含 `topK`，
   且发往 8083 的请求体 `topK` 恒等于配置值；
5. 总开关关闭时行为与 R2 前逐字节一致（现有 E2E 不变）；
6. 双实例部署下检索调用、指标、限流计数全部正确（多实例 E2E）；
7. `openspec validate --all --strict` 与 `python3 tools/render-docs.py --check` 通过。

## 真实依赖

- **8083 知识库服务**（`http://127.0.0.1:8083`，本机已运行，pid 63837）。
  凭证：`cs-client` / secret 由环境变量 `KB_CS_SECRET` 提供（与 8080 工程同一份，
  **不新建、不轮换**）。2026-12-31 实测：`POST /api/v1/integration/context/pack`
  返回 200，`decision=ANSWER_FROM_EVIDENCE`、`confidence=HIGH`、3 个引用块、耗时 890ms。
- **8083 可见范围（实测，非假设）**：`cs-client` 绑定 `tenant_id=vendor-a`、
  `data_scopes='*'`。`data_scopes='*'` 在 8083 的语义是**「仅公开文档」而非「全部可见」**
  （`DataScopeContext` fail-closed 设计）。实测检索命中的是 `tenant_id=platform` +
  `visibility='*'` 的公开文档（`kb_public` 313 篇 + `kb_policy` 3 篇等）；受限文档
  （`FINANCE` / `HR_ONLY` 各 1 篇）**不在可见范围**——这是 8083 的 ACL 正确行为，平台侧如实接受。
- MySQL（诊断节点复用既有 `turn_diagnostic` 表，**无 schema 变更**）、Redis（限流计数，
  键前缀 `aics:`）、无新增中间件。

## 非功能需求

- **无状态**：检索客户端无跨请求可变状态；限流计数在 Redis；熔断器状态按 Resilience4j
  语义存于注册表（**熔断状态本身是进程内的**——多实例下各 Pod 独立判定，design §5 显式承认
  并给出理由：熔断是「本 Pod 保护自身下游」的局部决策，不要求全局一致；但**限流必须全局一致**，
  故放 Redis）。
- **高可用/多实例**：任一 Pod 可独立完成检索；8083 单点不可达时降级为「检索不可用」
  而非整轮失败；双实例 E2E 必测。
- **高并发/容量**：客户端并发上限 + 每租户检索频率上限（Redis 合并计数）；
  8083 侧 `cs-client` qps=100 与 8080 共享，design §8 给出核算与超限告警。
- **幂等**：检索是只读操作，天然幂等；重试仅对「未到达 8083 的失败」与「5xx/超时」生效，
  且受熔断与重试预算约束（design §4）。
- **降级**：8083 不可达 / 超时 / 熔断 / 限流 → 工具返回「检索不可用」语义，
  模型据此如实告知用户；**绝不静默返回空命中**（那会被误读为「知识库里没有」）。
- **脱敏**：诊断节点只记录 query 摘要（走 `PiiPatterns.mask` 打码）与引用文档 id，
  **不记录引用块正文全文**（正文可能含业务敏感内容，且已在 8083 侧审计）；
  凭证字段加 `@ToString.Exclude`，不入日志、不入诊断。
- **可观测**：每次检索调用有诊断节点（成功/拒答/失败/降级四态可区分）与 Micrometer 指标；
  8083 侧 `kb_call_log` 与 RAG trace 面板可按 `cs-client` 归集。
- **安全**：工具入参不含租户/用户/空间；凭证只从配置注入；8083 侧 ACL 与配额是第二道防线。
