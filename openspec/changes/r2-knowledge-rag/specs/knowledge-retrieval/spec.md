# knowledge-retrieval Specification

## ADDED Requirements

### Requirement: 知识检索以平台自研工具提供

系统 SHALL 以平台自研本地工具 `search_knowledge` 向模型提供知识检索能力，工具形态与既有
`memory_save` / `memory_search` 一致（`@Tool` 注解方法 + `RuntimeContext` 取身份）；
工具入参 SHALL **仅包含 `query`（必填）一个字段**，MUST NOT 接受模型传入 `topK`、租户、
用户、知识空间或任何身份字段；召回条数 SHALL 由平台配置 `ai.cs.knowledge.top-k` 固定决定，
模型不参与；工具 SHALL 标注为只读（`readOnly = true`）；工具
SHALL 注册进主 Agent 与全部领域 Agent 的 Toolkit；工具名 SHALL NOT 带 MCP 客户端前缀。

#### Scenario: 工具入参只有 query

- **WHEN** 读取 `search_knowledge` 的工具 schema
- **THEN** `properties` 只含 `query` 一个字段
- **AND** schema 中不含 topK、tenantId、userId、kb、callerToken 等任何召回条数、身份或空间字段

#### Scenario: 模型伪造身份或召回条数参数无效

- **WHEN** 模型在工具调用入参中填入 `tenantId`、`userId`、`kb` 或 `topK` 字段
- **THEN** 该字段被 SDK schema 丢弃，检索仍按平台配置与凭证绑定的范围执行

#### Scenario: 召回条数由平台配置固定

- **WHEN** 配置 `ai.cs.knowledge.top-k=5` 后模型调用 `search_knowledge(query="退货政策")`
- **THEN** 发往 8083 的请求体 `topK` 恒为配置值 5，与模型入参无关

#### Scenario: 主 Agent 与领域 Agent 均可见该工具

- **WHEN** 主 Agent 或任一领域 Agent（order / ticket / geo）被构建
- **THEN** 其 Toolkit 中存在名为 `search_knowledge` 的工具（无客户端前缀）

### Requirement: 检索调用复用既有 cs-client 凭证

系统 SHALL 以 HTTP 调用 8083 知识库服务的 `POST /api/v1/integration/context/pack`，
凭证 SHALL 复用 8083 已注册的 `cs-client`（`X-Client-Key` / `X-Client-Secret` 请求头），
MUST NOT 在 8083 新建调用方、MUST NOT 轮换或修改其密钥、MUST NOT 改动 8083 的任何
配置或数据；端点地址与凭证 SHALL 来自配置与环境变量，MUST NOT 硬编码；凭证缺失时
系统 SHALL 启动失败（fail-fast）；凭证字段 SHALL 加 `@ToString.Exclude` 且
MUST NOT 出现在日志、诊断或异常消息中。

#### Scenario: 凭证缺失启动失败

- **GIVEN** `ai.cs.knowledge.enabled=true`
- **WHEN** 客户端密钥环境变量未提供或为空白
- **THEN** 应用启动失败，错误信息只含配置项名称、不含配置值

#### Scenario: 凭证错误时检索失败可区分

- **WHEN** 配置的凭证在 8083 侧校验失败（HTTP 401）
- **THEN** 工具返回「检索不可用」语义（`ToolResultState.ERROR`），诊断节点记录
  `outcome=UNAVAILABLE` 与 `reason=AUTH_FAILED`
- **AND** 日志与诊断中不含密钥明文

#### Scenario: 8083 侧 ACL 决定可见范围

- **WHEN** 检索命中范围由 8083 按 `cs-client` 绑定的租户与数据权限裁决
- **THEN** 平台如实接受该范围，不在平台侧做任何二次放宽或过滤

### Requirement: 检索结果以证据块与判定原样透传

工具返回值 SHALL 包含 8083 返回的 `packed`（带 `[n]` 引用编号的拼装文本）、`decision`、
`confidence` 与 `guidance`；平台 MUST NOT 改写、裁剪或重排 8083 返回的引用块内容与
判定值，MUST NOT 对 `decision` 做二次解释或阈值覆盖；模型答复 SHALL 只依据引用块
内容作答并标注引用编号 `[n]`；`decision=ESCALATE` 时模型 SHALL NOT 凭引用块作答。

#### Scenario: 有依据时透传引用块与判定

- **WHEN** 8083 返回 `decision=ANSWER_FROM_EVIDENCE`、`confidence=HIGH` 与 3 个引用块
- **THEN** 工具返回值包含 8083 原样的 `packed` 文本、`decision`、`confidence` 与 `guidance`
- **AND** 最终答复标注引用编号 `[n]`，引用块正文与答复内容可对应

#### Scenario: 无依据时不编造

- **WHEN** 8083 返回 `decision=ESCALATE`（例如问「今天天气怎么样」）
- **THEN** 工具返回值如实携带 `decision=ESCALATE` 与空引用块
- **AND** 最终答复不含任何编造的平台政策，诊断节点记录 `decision=ESCALATE`

#### Scenario: 合规拦截判定原样透传

- **WHEN** 8083 返回 `decision=BLOCKED_BY_POLICY`
- **THEN** 工具返回值如实携带该判定与 8083 给出的 `guidance`，平台不覆盖为普通拒答

### Requirement: 检索失败与检索无命中必须可区分

工具在 8083 不可达、超时、熔断、限流、鉴权失败或返回非成功业务码时，SHALL 返回
`ToolResultState.ERROR` 的工具结果（检索不可用语义），MUST NOT 以空命中或
`ESCALATE` 判定回喂模型；「检索不可用」与「检索无命中」SHALL 在工具返回值、诊断节点
与指标三个层面均可区分；两种情况下模型答复都 MUST NOT 编造平台政策。

#### Scenario: 8083 不可达返回不可用语义

- **WHEN** 8083 连接被拒绝或域名不可达
- **THEN** 工具返回 `ToolResultState.ERROR`，返回值文本表明「知识检索暂不可用」
- **AND** 诊断节点 `outcome=UNAVAILABLE`，指标计入 `unavailable` 而非 `empty`

#### Scenario: 超时返回不可用语义

- **WHEN** 单次检索超过配置的超时预算
- **THEN** 工具返回 `ToolResultState.ERROR` 且诊断记录 `reason=TIMEOUT`
- **AND** 轮次不因检索失败而中断，模型据此如实告知用户

#### Scenario: 无命中与不可用在诊断上可区分

- **WHEN** 同一轮内先后发生一次「检索无命中」与一次「检索不可用」
- **THEN** 诊断节点分别记录 `outcome=EMPTY`（`decision=ESCALATE`）与
  `outcome=UNAVAILABLE`（`reason` 非空），两者不共用同一取值

### Requirement: 不做 Query 改写

平台 SHALL 把模型给出的 `query` 原样作为检索词送 8083，MUST NOT 在平台侧做 LLM 改写、
同义词扩展、多视角拆分或任何形式的查询变换；平台 MUST NOT 向 8083 传递任何与改写
相关的参数；8083 侧自带的规则视角扩展与 LLM 改写由 8083 自身开关控制，平台
SHALL NOT 感知其存在、SHALL NOT 依赖其行为。

#### Scenario: query 原样送达

- **GIVEN** 模型调用 `search_knowledge` 传入 `query="退货政策"`
- **WHEN** 平台发出检索请求
- **THEN** 请求体 `query` 字段与模型传入值逐字符相同
- **AND** 请求体不含任何改写、扩展或视角相关字段

#### Scenario: 平台侧无改写实现

- **WHEN** 检索链路代码被检索
- **THEN** 平台侧不存在对 query 的 LLM 调用或同义词/多视角扩展实现

### Requirement: 知识空间不由模型选择

平台 SHALL NOT 向模型暴露知识空间（`kb`）参数；检索范围 SHALL 由平台配置固定
（默认不传 `kb`，由 8083 按调用方凭证绑定的可见范围裁决）；MUST NOT 允许模型
或用户通过任何入参收窄或切换知识空间。

#### Scenario: 工具 schema 不含空间参数

- **WHEN** 读取 `search_knowledge` 的工具 schema
- **THEN** 不存在 `kb`、`space`、`knowledgeBase` 等空间相关字段

#### Scenario: 未配置空间时不传该字段

- **GIVEN** 平台未显式配置知识空间
- **WHEN** 平台发出检索请求
- **THEN** 请求体不含 `kb` 字段，检索范围完全由 8083 按凭证裁决

### Requirement: 检索调用韧性与配额保护

单次检索 SHALL 有独立超时预算；系统 SHALL 用 Resilience4j 熔断器隔离 8083 故障；
重试 SHALL 仅覆盖暂时性故障（连接失败、超时、5xx、429），MUST NOT 重放鉴权失败、
参数非法等不可恢复错误，且重试次数 SHALL 受配置上限约束；系统 SHALL 用 Redis 共享
计数实现检索频率上限与并发上限（多实例合并生效），超限时工具 SHALL 返回不可用语义
并计入独立指标；熔断器状态 SHALL 暴露为 Micrometer 指标。

#### Scenario: 暂时性故障有限重试

- **WHEN** 8083 返回 503 或连接超时，且重试次数未耗尽
- **THEN** 平台按配置退避重试，重试次数不超过配置上限
- **AND** 重试过程在诊断节点记录尝试次数

#### Scenario: 不可恢复错误不重试

- **WHEN** 8083 返回 401 或业务码 4100（参数不合法）
- **THEN** 平台不重试，直接返回不可用语义并记录 `reason`

#### Scenario: 多实例共享检索配额

- **GIVEN** 双实例部署且检索频率上限配置为 N 次/分钟
- **WHEN** 两个实例合计发起超过 N 次检索
- **THEN** 第 N+1 次被拒绝并返回不可用语义
- **AND** Redis 中的计数键带 TTL，键名前缀为 `aics:`

#### Scenario: 熔断状态可观测

- **WHEN** 8083 持续失败触发熔断
- **THEN** 后续检索直接返回不可用语义（不发出真实请求）
- **AND** `resilience4j.circuitbreaker.state` 指标反映熔断器状态

### Requirement: 检索可观测与脱敏

每次检索调用 SHALL 写入诊断节点（复用 `turn_diagnostic.detail_json`），内容包含
工具名、耗时、结果态（`HIT` / `EMPTY` / `UNAVAILABLE`）、`decision`、`confidence`、
引用块数量、引用文档 id 列表与降级原因；诊断节点 MUST NOT 记录引用块正文全文；
`query` 写入诊断前 SHALL 经 `PiiPatterns.mask` 打码；系统 SHALL 暴露检索调用量、
耗时、判定分布、降级计数与熔断状态的 Micrometer 指标，指标标签 SHALL 为有界集合
（MUST NOT 含 turnId / tenantId / userId）。

#### Scenario: 成功检索的诊断节点

- **WHEN** 一次检索返回 3 个引用块且 `decision=ANSWER_FROM_EVIDENCE`
- **THEN** `turn_diagnostic.detail_json` 中存在该次检索的诊断节点，含
  `outcome=HIT`、`decision`、`confidence`、`blockCount=3` 与 3 个引用文档 id
- **AND** 节点中不含引用块正文全文

#### Scenario: query 写入诊断前打码

- **WHEN** 模型传入的 `query` 含手机号
- **THEN** 诊断节点中的 query 字段为打码后的值，日志中亦为打码后的值

#### Scenario: 指标标签有界

- **WHEN** 抓取检索相关指标
- **THEN** 指标标签只含有界维度（如 outcome / decision / reason）
- **AND** 不含 turnId、tenantId、userId

### Requirement: 总开关与回退

系统 SHALL 提供 `ai.cs.knowledge.enabled` 总开关（默认 false）；关闭时
`search_knowledge` 工具 SHALL NOT 注册到任何 Agent 的 Toolkit，轮次行为 SHALL 与
本变更前逐字节一致；开关开启但凭证缺失时 SHALL 启动失败，不得静默以「无检索工具」
继续运行。

#### Scenario: 开关关闭时不注册工具

- **GIVEN** `ai.cs.knowledge.enabled=false`
- **WHEN** 应用启动并构建主 Agent 与领域 Agent
- **THEN** 任一 Agent 的 Toolkit 中不存在 `search_knowledge`
- **AND** 现有 E2E 用例行为不变

#### Scenario: 开关开启但凭证缺失拒绝启动

- **GIVEN** `ai.cs.knowledge.enabled=true`
- **WHEN** 客户端密钥未配置
- **THEN** 应用启动失败，不以「无检索工具」模式运行

### Requirement: 多实例语义

检索客户端 SHALL 无跨请求可变状态；限流与并发计数 SHALL 存放于 Redis 并带 TTL；
诊断写入 SHALL 遵循既有 `turn_diagnostic` 单行读-合并-写语义，SHALL NOT 在并行分支
线程中并发写入（由轮次执行线程收口）；任一实例 SHALL 能独立完成检索；单实例故障
SHALL NOT 影响其他实例的检索能力。

#### Scenario: 任一实例可独立检索

- **GIVEN** 双实例部署
- **WHEN** 请求分别落到两个实例
- **THEN** 两个实例均能成功调用 8083 完成检索并写入诊断

#### Scenario: 诊断写入不在分支线程并发执行

- **WHEN** 混合意图轮并行分支各自发生检索调用
- **THEN** 检索诊断节点由轮次执行线程在汇合后统一写入，不在分支线程并发写同一行

### Requirement: 不做检索结果缓存

平台 MUST NOT 缓存检索结果（不引入平台侧答案缓存或命中缓存）；缓存一致性由 8083
侧既有缓存负责，平台 SHALL 如实透传 8083 的每次真实响应。

#### Scenario: 平台侧无检索缓存

- **WHEN** 同一 query 连续发起两次检索
- **THEN** 平台向 8083 发出两次真实请求
- **AND** 平台侧不存在以 query 为键的检索结果缓存实现
