# Design: §4 上下文与记忆（技术实现方案）

> 状态：**已确认（2026-12-06 22:10 用户拍板）**。流程：需求 → 方案 → 确认 → 开发 → E2E 自测 → 自测报告。
> 确认记录：
> - **D1** 4.2 压缩 = SDK 配置化（判据重解读接受：触发阈值生效 + 压缩后上下文收缩 + 无收益显式失败）；
> - **D2** 4.3/4.4 长期记忆 = **方案 C 替换**（disableMemoryTools + 平台自研 save/search 工具读写 long_term_memory 表）；
> - **D3** 实施节奏 = **每个 M 单独批准**（M1→M2→M3→M4 逐项：实现→自测→体验→合并）；
> - **D4**（2026-12-06 22:27 用户拍板）：长期记忆召回按**主流语义向量检索**实现，**在本工程内直连自建 ES**（本机 docker `es8-wanshifu`，8.17.4 实测可用），**不经过 8083**（独立工程不混用）。召回策略不因量级降级——商用级 agent 工程，不是 demo。
> 需求来源：`specs/**/spec.md` + `tasks.md` §4.2~4.6；追加约束：多实例（K8s 多 Pod）强制语义（用户全局规则）。
>
> **诚实声明**：调研期曾未经批准直接实现并提交（c4b5afa），已 revert（cdb8394），补丁存档
> `.workbuddy/drafts/c4b5afa-context-memory-draft.patch`。调研期的源码核验与探索性 E2E
> 只作本文档的「调研验证」证据引用，**交付自测将在批准实现后正式重跑并出报告**。

## 1. 需求与判据

| 编号 | 需求 | 判据（验收场景） |
|---|---|---|
| 4.2 | token 预算 + 上下文压缩 | 超预算触发压缩；压缩无收益时还原压缩前上下文；压缩状态存 Redis（多实例一致） |
| 4.3 | 长期记忆召回与注入 | 跨会话可召回同一用户稳定偏好；**过期与停用记忆不被注入** |
| 4.4 | 会话关闭异步蒸馏 | 产出 summary + 0~3 条长期记忆；**排除订单号/单笔金额/PII**；失败有告警与重试语义 |
| 4.5 | session_summary 幂等 | `uk(session_id)`；重复关闭同一会话不产生第二条摘要 |
| 4.6 | 验证 | 多轮指代接续、压缩无收益还原、跨会话召回、重复关闭幂等、**双实例上下文一致** |

规格之外叠加的全局硬约束：跨请求状态一律共享存储（Redis/DB），不得进程内存；定时/扫描任务必须分布式锁或天然幂等，多 Pod 只有一个执行。

## 2. 概念模型（两套记忆的职责边界）

| | 短期记忆（会话上下文） | 长期记忆（用户事实） |
|---|---|---|
| 存储 | `agent_state`（Redis，session 粒度） | 长期记忆条目（本方案：平台表） |
| 内容 | 完整消息历史 + tool_use/tool_result | 结构化事实（偏好、约束、画像） |
| 生命周期 | 会话内 | 跨会话，带过期/停用 |
| 写入方 | SDK 每轮自动 | 蒸馏任务 + 记忆工具 |

SDK 现状（源码核验，agentscope-harness 2.0.4）：
- 短期：`agent_state.context[]` 全历史托管，`summary` 字段预留未启用；compaction **默认开启**（Builder L1227/1869），动态触发 = contextWindow−20k 或 fallback 160k token / 50 条消息；
- 长期：`memory_save`→WorkspaceManager→**文件型** MEMORY.md + 每日台账，`MemoryConsolidator` 后台合并；配 `RemoteFilesystemSpec` 后文件落 Redis（USER 隔离命名空间已实测）；
- 文件型长期记忆的缺陷（规格判据无法满足）：PII 由 LLM 自由决定写入无法硬排除、无过期/停用字段、无结构化审计、不能作为多平台共享底座。

## 3. 技术方案

### 3.1 M1：workspace 远程化 + 显式压缩（4.2）

**改动点**（`HarnessAgentRuntime.init()` 装配处）：
0. **stateStore 显式化**（2026-12-06 22:42 确认）：现状 `.distributedStore()` 内部隐式 auto-wire `RedisAgentStateStore`（源码 L50/L91 佐证，Redis 实测 key 结构 `agent_state`+`:ver`+`_keys` 吻合）。改为显式 `.stateStore(RedisAgentStateStore.builder().jedisClient(jedis).keyPrefix("aics:agent:session:").build())`——行为零差异，关键存储路径自解释（工业级要求）。同时保留 `distributedStore`（提供 filesystem 所需 BaseStore）。
1. `.filesystem(new RemoteFilesystemSpec(store.baseStore()).isolationScope(IsolationScope.USER))`——workspace（含 MEMORY.md/台账/transcript）全量落 Redis。调研期 E2E 已验证：实例1 写入 → 实例2(7071) 全新会话召回成功，本地盘停写。
2. 显式 `CompactionConfig(triggerTokens=32_000, keepTokens=8_000)`——替代默认「接近爆窗才压」。参数可配置化进 `AiCsProperties`（商用要求：阈值不硬编码）。
3. 摘要模型暂用主模型（CompactionConfig.model=null）；agnes 窗口验证足够后切小模型降成本（独立小项，不阻塞 M1）。

**规格判据重解读（需确认）**：规格 4.2 的「快照→真实模型压缩→收益守卫还原」自研中间件**取消**——SDK 已内置等价物：
- 压缩无收益 → 显式报错不静默（HarnessAgent L1098）；
- 爆窗应急压缩兜底（L1047-1098）；
- 压缩状态在 agent_state（Redis），多实例天然一致。
判据改为：①触发阈值生效（32k）；②压缩后上下文收缩且指代接续；③无收益显式失败不静默。**这是对规格实现路径的变更，不是放松验收**。

**E2E 方案**：临时 `triggerMessages=2` 对测试会话跑真实压缩（真实模型、真实压缩 prompt，非 mock），验证触发/收缩/指代接续/双实例 agent_state 一致；验证后恢复 32k 生产配置。

### 3.2 M2：长期记忆（4.3）——三选一，待拍板

| 方案 | 内容 | 优点 | 缺点/风险 |
|---|---|---|---|
| A 分工 | SDK 文件记忆保留；平台表另起一套蒸馏+召回 | 改动最小 | 两套记忆并行，注入点分裂，模型可见两源数据可能矛盾 |
| B 桥接 | 保留 memory_save/search 工具接口，存储指向平台表 | 用户体验不变，数据归表 | 需验证 SDK 支持同名工具替换（未验证，前置 spike）；不可行则退化 C |
| C 替换 | `disableMemoryTools()` 禁内置；平台自研 save/search 工具（HarnessAgent 工具注册机制）读写 `long_term_memory` 表 | 判据全覆盖：PII 硬排除、过期/停用、审计、跨平台共享 | 工作量最大；工具行为需自行调优 |

**推荐 C（B 作为优先验证项，可行则选 B）**。理由：4.3 判据「过期与停用不注入」和 4.4「PII 排除」只有平台表+代码侧过滤能硬保证；文件型记忆的蒸馏 prompt 无法作为合规防线。落地后同时删除系统提示词中 SDK 默认记忆工具的依赖。

**召回注入设计（D4 定稿：语义向量召回）**：`streamPrimary` 装配期执行**每轮召回**——当前用户消息 → embedding → ES kNN topK（默认 5，可配置）→ 命中条目（ACTIVE 且未过期，过滤条件在 ES query 内）拼入系统提示词装配区（与 sysPrompt 同层，不进 `<user_input>`）。语义检索解决「字面不同、意思相同」的召回（用户问「我上次说喜欢那种深蓝色调？」→ 命中「最喜欢的颜色是藏青色」），这是 Mem0/Zep 标配做法。过期/停用过滤在 ES query filter + MySQL 双层硬保证。

**注入缓存修订**：原 cache-aside（用户→记忆列表）设计依附于结构化 topN 注入；向量召回的注入结果是**随查询文本变化**的，主流实现（Mem0/Zep）每轮 embed+search、不做注入缓存。M2 同样不做注入缓存（跟随主流实现，不是省略）；若后续实测召回链路 P95 明显（embedding 经代理约 200~500ms），再按量化条件加 query-embedding 缓存（按 query 哈希短 TTL）。

**存储职责定位（对照市场主流，2026-12-06 补充确认）**：
- **DB（MySQL `long_term_memory`）= 长期记忆唯一事实源**——持久性、过期/停用过滤、审计、合规删除、跨平台共享（8083 知识库/其它 agent 平台可读）都只能在 DB 层保证；
- **Redis = 工作记忆（agent_state）**，不是长期记忆归宿（缓存级持久化、只能 key 扫描）。注入读缓存：跟随主流向量召回实现不做（见上方「注入缓存修订」，原 cache-aside 设计随 D4 作废）；
- ~~与主流差距~~（D4 后消除）：语义向量检索已纳入 M2，本工程直连 ES 实现（见 §3.2a）；
- 遗忘机制对标：expires_at（TTL 归档）+ status（停用）+ 蒸馏时 conflict 提示（同义新记忆覆盖旧记忆的语义由蒸馏 prompt 处理，物理保留 audit 历史符合 mem0 add-only 惯例）。

### 3.2a M2 核心：ES 语义向量召回（D4，2026-12-06 环境实测定稿）

**环境事实（已实测，非假设）**：
- ES：本机 docker `es8-wanshifu`，**8.17.4**，`127.0.0.1:9200` 可用；
- Embedding：主模型端点（OpenAI 兼容，走 127.0.0.1:7890 代理）`text-embedding-3-small` **真实调通**（1536 维向量）；小模型网关无 embedding 通道（model_not_found 实测）。

**存储架构（对标 Mem0/Zep 生产架构）**：

| 层 | 存储 | 职责 |
|---|---|---|
| 事实源 | MySQL `long_term_memory` | 结构化条目：tenant/user/content/status/expires_at/source、embedding_status、embedding_model、PII 过滤在写入前 |
| 向量索引 | ES index `aics-ltm-v1` | dense_vector(1536) + kNN 检索；字段含 memory_id/tenant_id/user_id/status/expires_at/embedding_model；**派生索引**，可随时全量重建 |
| 工作记忆 | Redis agent_state | 会话上下文（M1 范围） |

**写路径（两个来源：M2 的 memory_save 工具 + M3 的蒸馏）**：
1. PII/订单号/金额正则硬过滤（命中即拒写并告警）→ 2. MySQL INSERT（embedding_status=PENDING）→ 3. 异步 embed → ES upsert（`_id=memory_id` 天然幂等）→ 4. 成功置 DONE；
- **补偿**：embed/ES 失败不回滚 MySQL（事实源为准），行留 PENDING，后台重试任务（分布式锁，多 Pod 单执行，扫描 PENDING 行重推）；
- ES 挂了：写入路径降级为「MySQL 已存、向量暂缺」，重试任务在 ES 恢复后补齐——记忆不丢，召回延迟生效；
- embedding 模型版本写入索引文档（`embedding_model` 字段），换模型时按版本差全量重建索引（alias 预留 `aics-ltm-write/read`）。

**读路径（每轮召回）**：用户消息 → embed（同一 embedding 服务，保证向量空间一致）→ ES kNN topK=5 `filter: [tenant_id, user_id, status=ACTIVE, expires_at 未过期]` → 命中注入系统提示词装配区。
- **降级语义**：embed 或 ES 查询失败 → 本轮**不带记忆注入**、照常回答（记忆是增强不是阻断），记 WARN + 告警指标；不因记忆子系统故障打断主对话链路。

**客户端与配置**：
- ES 客户端：官方 `elasticsearch-java` 8.17.x（co.elastic.clients），不用 Spring Data ES 封装层（kNN 原生查询更直接）；
- 索引模板代码侧 bootstrap（启动时 PUT index template + 判断 alias 是否存在，幂等）；
- 新增配置（全部 fail-fast：缺失即启动失败，关键外部依赖不静默降级）：`AICS_ES_BASE_URL`、`AICS_EMBEDDING_BASE_URL/API_KEY/MODEL/DIMS`；启动时 ping ES + 探活 embedding 端点；
- 多实例：ES/MySQL/Redis 全部共享存储，无进程内状态；重试任务分布式锁。

### 3.3 M3：会话蒸馏与摘要（4.4/4.5）


- **触发**：会话空闲超时（默认 10 分钟无新轮次，可配置）后异步蒸馏。多实例实现：**定时扫描 + Redis 分布式锁**（SET NX PX + 持锁续期），保证多 Pod 单执行；扫描 SQL 按索引走，扫描间隔 1 分钟。
- **蒸馏**：真实小模型（agnes）+ 结构化输出约束（JSON：summary + 0~3 条记忆条目）；PII/订单号/单笔金额**双保险**：prompt 约束 + 代码侧正则兜底过滤（命中即丢弃该条目并告警），prompt 不作为唯一防线。
- **幂等**：`uk(session_id)` + INSERT IGNORE；重复关闭/重扫不产生第二条摘要。
- **失败语义**：重试 3 次（间隔递增），超限标记 DISTILL_FAILED 并告警，等待人工或下次窗口重试。
- 蒸馏完成后：长期记忆条目入库（ACTIVE）、`session_summary` 入库、`turn`/`session` 状态推进。

### 3.4 数据模型变更

- `long_term_memory` / `session_summary` 表已建（核对现有列，补齐 status/expires_at/source_turn_id/**embedding_status(PENDING/DONE/FAILED)/embedding_model** 等缺失列，走 Flyway 迁移）；
- ES 索引 `aics-ltm-v1` 不走 Flyway（代码侧 bootstrap 幂等创建），MySQL 为唯一事实源、ES 为派生索引；
- 新增 `aics.` Kafka topic 或 Redis 结构不引入（蒸馏用 DB 扫描，R1 不扩消息基建）。

## 4. 实施步骤与流程

每个 M 独立走「实现 → E2E 自测 → 通过 → 提交 → 你体验 → 合并 main」：

- **M1** stateStore 显式化 + workspace 远程化 + 压缩配置（含压缩触发 E2E + 遗留数据清理）
- **M2** 长期记忆表体系 + 自研 memory_save/search 工具 + **ES 向量召回**（含跨会话/跨实例召回 E2E、语义跨字面命中 E2E、过期/停用不注入 E2E、embed/ES 故障降级 E2E）
- **M3** 蒸馏 + 摘要 + 幂等（含 PII 排除 E2E、重复关闭幂等 E2E、多实例单执行验证；蒸馏产物走 M2 写路径入 ES）
- **M4** §4.6 五项全量回归 + 输出**自测报告**（HTML，含每项判据的真实运行证据）

## 5. E2E 自测矩阵（M4 出报告）

| 判据 | 方法 | 多实例 |
|---|---|---|
| 压缩触发与收缩 | triggerMessages=2 临时配置真实压缩会话 | 双实例 agent_state 一致 |
| 压缩无收益不静默 | 源码行为 + 异常路径日志证据 | — |
| 跨会话召回（同字面） | 会话 A 存偏好 → 新会话 B 直接问 | 7070 存 → 7071 召回（ES 共享） |
| 跨会话召回（**语义跨字面**） | 存「最喜欢的颜色是藏青色」→ 问「我上次说喜欢那种深蓝色调？」→ 命中 | 双实例 |
| 语义排序 | 多条记忆下 topK 相关性排序合理（相关的排前） | — |
| 过期/停用不注入 | 构造过期/停用数据 → ES query filter + MySQL 双层断言不注入 | 双实例 |
| 写路径补偿 | 停 ES 后 memory_save → MySQL 有行(PENDING)、召回暂无 → ES 恢复 → 重试任务补齐 → 召回生效 | 双实例 |
| 记忆子系统故障降级 | embed/ES 查询失败 → 本轮无注入但对话正常完成 + WARN 日志 | — |
| 蒸馏产出 | 关闭会话后断言 summary + 记忆条数与内容 | 扫描锁单执行验证（起 2 实例观察） |
| PII 排除 | 蒸馏输入含订单号/手机号 → 断言产物不含 | — |
| 幂等 | 同会话重复关闭 → 仅 1 条摘要 | — |
| 回归 | 双对话链路（分离式/合并式）正常 | — |

## 6. 决策记录与遗留

**已拍板（2026-12-06）**：
- D1 压缩走 SDK 配置化；D2 长期记忆走方案 C 替换；D3 每个 M 单独批准；
- **D4 召回按主流语义向量检索**，本工程直连自建 ES（8.17.4 实测）+ OpenAI embeddings（text-embedding-3-small/1536 维实测），不经过 8083。原「结构化 topN 注入 + cache-aside」设计随 D4 作废。

**遗留（不阻塞 M1，逐项跟踪）**：
1. agnes 上下文窗口未知（影响摘要模型降本切换，不阻塞主链）；
2. ~~SDK 同名工具替换可行性~~（D2 选 C 后不再依赖此验证；工具注册机制在 M2 实现时核对）；
3. 探索期遗留数据：会话 18/20 的 agent_state 与 Redis workspace 试验数据，M1 开工前清理；
4. 压缩摘要质量（真实压缩后指代接续）在 M1 E2E 中验证。

## 7. 短期记忆正确性修复（2026-12-12，分支 fix/short-term-memory-correctness）

**背景**：中立评审（agent-learning/short-term-memory-comparison.md）指出 6 条短期记忆问题，逐条回源码核实后：
1/3/5 属 correctness/可观测性必修；2/4 属能力缺失（先补 spec 再实现）；6（摘要语义丢型号/价格）是 SDK
`ConversationCompactor` 行为、仅人为压阈值到 600/150 触发、生产 32k/8k 不触发，**本轮不改**（列为独立专项）。

### 7.1 领域 Agent 挂载收益守卫（correctness）

- **事实**：主 Agent 在 `HarnessAgentRuntime:217/301` 构造并挂 `GuardedCompactionMiddleware`；领域 Agent
  `DomainAgentRegistry.buildDomainAgent:168-182` 无 middleware、无 compaction 配置，却共享同一 Redis state
  键空间（`DomainAgentRegistry:259-263`）→ 领域轮次累积上下文永不压缩。
- **设计**：抽 `GuardedCompactionFactory`（主/领域共用）收拢 CompactionConfig + 中间件构造，保证守卫语义
  逐字节一致；`DomainAgentRegistry` 补注入 `CompactionFailureCounter`/`JedisPooled`/`MeterRegistry`；
  领域 builder 加 `.compaction(neverTrigger).middleware(guard)`。
- **失败降级**：守卫本身故障一律 `next.apply(input)` 放行（既有语义不变）；熔断器仍按 `(tenant,user,session)`
  从 Redis 读，领域轮次与主轮次共享同一会话的失败计数。
- **多实例**：守卫无状态、计数在 Redis，领域 Agent 单例可安全并发。

### 7.2 MySQL 轮次冷启动恢复（能力，spec 已补）

- **事实**：全仓无「turn → AgentState」恢复代码；SDK 2.0.5 `RedisAgentStateStore` 无内置恢复钩子，但有
  `get/class`、`save`、`AgentState.builder()`、`RuntimeContext.setAgentState()` 可用。
- **触发**：`ContextRecoveryMiddleware`（order=5，全链最外层、**最先**执行，先于守卫 order=4），
  **仅**当 `needsRecovery(state, input)` 为真时执行：state 为 null，或 context 中除本轮输入外没有历史。
  **⚠️ 不能用 `context.isEmpty()` 判定**（修复 7，E2E 证伪）：SDK 2.0.4 的 `doCallInner` 在进入中间件链
  **之前**就 `addToContext(msgs)` 把本轮 user 消息写进 state.context，实测 `ctxSize=1`（只有本轮问题），
  所以 `context.isEmpty()` 恒为 false，恢复功能在真实链路上从未生效过。单测因直接构造空 context 而漏检。
  正常热状态轮次（context 含历史）零 DB 查询。
- **取数**：`TurnRepository.findRecentSucceeded(sessionId, tenantId, limit)`——`status='SUCCEEDED'` +
  时间倒序取最近 N 条（N 配 `ai.cs.context.recovery-turn-limit`，默认 10，显式排序）；`Collections.reverse`
  后按 created_at **正序**用 `Msg.builder().role(USER/ASSISTANT).textContent(...)` 重建 userMessage/answer。
  **注入方式是前置进 `ReasoningInput.messages()` 并把新 input 传给 `next`**——不能用 `rc.setAgentState()`，
  SDK 的 `buildMergedRuntimeContext` 会复制 RuntimeContext，middleware 对 ctx 的修改读不回来。
- **token 硬预算（修复 6）**：条数上限防不住爆窗（客服单轮答复可很长，10 轮累积可超压缩触发阈值）。
  另有 `ai.cs.context.recovery-max-tokens`（留空则回落 `compaction.keep-tokens`），从最新轮往旧累加，
  **整轮**丢弃超预算轮次（不劈开问答对）；连最新一轮都超预算则完全不注入并告警。
  与压缩守卫是两道独立防线：守卫只在超 trigger-tokens 才动手，阈值以下靠本预算约束。
- **失败降级**：DB 查询异常 → WARN + 不注入，走正常空上下文（不阻断主链）；恢复只补上下文不改 turn 表。
- **多实例 / fail-closed**：Redis 整体不可用时会话锁也取不到，维持 fail-closed，不做「无 Redis 也能聊」的假链路。
- **边界**：恢复不做事后改写、不做摘要、不写长期记忆；条数与 token 双上限防注入超限。

### 7.2.1 中间件执行序（修复 6，SDK 语义核对）

- **SDK 事实**：`MiddlewareBase` Javadoc 原文 "A larger number means a higher priority and places the
  middleware closer to the outside of the onion chain: for example, `2` runs before `1`, and `0` runs
  after `1`"；`ReActAgent.build()` 以 `middlewares.sort(comparingInt(order).reversed())` 排序，
  `MiddlewareChain.build()` 首项为最外层。结论：**order 越大越先执行**（已由单测用 SDK 真实链路验证）。
- **设计序**：冷启动恢复(5) → 收益守卫(4) → 长期记忆召回(3) → 跨会话摘要注入(2) → SDK 应急兜底 hook(1)。
- **为什么必须如此**：① 恢复注入的历史须先于守卫可见，才能纳入 token 保护；② 两个注入器须在压缩**之后**
  注入，注入内容才不被本轮摘要改写、不被 keep 带挤出。
- **历史缺陷**：初版按「数字大 = 靠后」的直觉写成 恢复(1)/守卫(2)/召回(3)/摘要(4)，与注释声明的意图
  完全相反，导致冷启动那一轮恢复的历史绕过压缩守卫、单轮可撑爆窗口。已重排并修正三处 Javadoc
  与两处装配注释。

### 7.2.2 Reactor 线程的租户身份传递（修复 8，E2E 证伪）

- **事实**：轮次执行跑在 Reactor 线程池（E2E 实测线程 `boundedElastic-2`），Web 过滤器在请求线程
  写入的 `TenantContext` 是 ThreadLocal，**不跨线程传播**；而 `MybatisPlusConfig` 的
  `TenantLineInnerInterceptor.getTenantId()` 正是从该 ThreadLocal 取值。结果：中间件里调
  `turnRepository.findRecentSucceeded()` 时租户条件异常，实测 `dbTurns=0`（同一 session 直查 SQL 有 7 条），
  恢复即便判为冷启动也查不到数据。
- **设计**：恢复查询期间显式 `TenantContext.set(resolvedTenantId, rc.getUserId())`；**finally 恢复旧值**
  （有旧身份则 set 回去、否则 clear），不盲目 clear 以免覆盖上层身份。符合 CONSTITUTION「ThreadLocal
  必须在 finally 清理」红线，防线程池身份泄漏导致越权。
- **为什么不放在入口快照**：入口 `Identity` 快照随 Turn 提交传给执行线程，但中间件 SDK 链路只拿到
  `RuntimeContext`（userId 是 `tenantId:userId` 复合串，可解析），不直接传 Identity；在中间件内重建
  身份上下文是最小改动，且局限在一次查询内，生命周期可控。
- **验证**：单测用 Mockito Answer 在 repository 调用瞬间采样 ThreadLocal（tenant=1）+ 返回后断言
  `current()==null`；E2E 判据 A/C 真实恢复出历史并答对指代问题。
- **同类坑**：`MemoryQueryService:68` 注释曾记录 MyBatis-Plus 租户拦截器改写 `last()` 的类似问题，
  本条是该系列的第二个实例——凡在异步线程里查业务表，都要显式建立租户上下文。

### 7.3 会话租约看门狗续租 + 失权检测（correctness）

- **事实**：`SessionLease` 仅 tryAcquire/release，固定 TTL 60s（`application.yml:365`）；超 60s 生成未结束时
  另一实例可取锁 → 旧轮仍提交旧状态。工程内已有成熟范式 `ChannelConnectionLease`（renew Lua + startWatchdog
  + onLeaseLost），直接复用不自造。
- **设计**：`SessionLease` 加 `renew(sessionId,token,ttl)`（Lua `pexpire` 校验 token）+ `startWatchdog(...)`
  （daemon 线程、周期 = TTL × `renew-interval-ratio`，默认 1/3）+ `Watchdog.stop()`；两个执行体
  （`TurnServiceImpl.executeTurn:214`、`TurnChatServiceImpl:171` 后的 `executeBound`）在 tryAcquire 成功后
  start、finally release 前 stop。续期失败回调把本轮收口为 `INTERRUPTED`，阻止旧轮提交旧状态。
- **失败降级**：续租异常即视为失权（fail-closed），回调收口；不持锁线程 sleep。
- **多实例**：Lua 校验 token 保证只有持锁者能续；失权后旧轮不再写状态，新轮可安全接管。

### 7.4 会话状态空闲 TTL + 单执行者清理（能力，spec 已补）

- **事实**：24h 是摘要失败计数 TTL、2h 是取消标志/账本，均非 AgentState TTL；SDK builder 无 TTL 参数。
- **设计**：`AgentStateTtlJob` 定时扫描 Redis `aics:agent:session:*` 主 key，用 `OBJECT IDLETIME` 判断空闲，
  超过 `ai.cs.context.agent-state-idle-ttl-hours`（默认 48h）且**无会话租约**时 Lua 校验仍空闲再 DEL
  （连同 `:ver`/`_keys`）；分布式锁复用 `MemoryCompensationJob` 的 `SET NX PX` + token 释放模式，单执行者扫描。
- **失败降级**：扫描/删除异常只 WARN，不影响主链；删除只清 Redis 热状态，MySQL turn 事实源不动。
- **多实例**：分布式选主单执行；Lua 防删活跃会话（租约存在则跳过）。
- **配合**：与 §7.2 恢复机制配套——热状态过期后下次提问从 MySQL 冷启动重建。

### 7.5 收益守卫指标接 Micrometer（可观测性）

- **事实**：守卫仅 log.warn + Redis 失败计数，无 Micrometer Counter；pom 已有
  `micrometer-registry-prometheus` + actuator（`/actuator/prometheus`），零新增依赖。
- **设计**：构造器注入 `MeterRegistry`，加 `aics.compaction.submitted/rejected(cause)/circuit_open/exception`
  四个 counter，在 onReasoning 各分支 increment；标签只带 bounded 的 cause，不带 turn/session（防高基数）。


### 7.6 调用前输入 token 准入（修复 9，fail-closed）

- **事实**：既有 `TokenUsageService` 三层账本管的是「累计已花多少」（用量配额），量纲与
  「这一轮要发多少」（输入体积准入）不同——它防不住单轮爆窗。压缩(4)/恢复(5)的预算都只约束
  历史那一段，覆盖不到 system prompt、本轮问题、工具定义。对照 agent-learning 的
  `TokenBudgetMiddleware` 已验证 fail-closed 思路，本工程按其口径移植，不引入 jtokkit 新依赖
  （复用 SDK 自带 `TokenCounterUtil.calculateToken(Msg)`）。
- **设计**：新增 `InputTokenBudgetMiddleware`，挂 `onReasoning`，**order=0**（比 SDK 兜底
  hook=1 更内层、全链最后执行），因此看到的是恢复→压缩→召回→摘要全部注入后的最终输入。
  计数 = `messages()`（SDK 同款计数）+ `tools()`（ToolSchema 序列化字符数保守上界估算）。
  配置 `ai.cs.token.max-input-tokens`（留空=禁用透传，便于灰度）；超限返回
  `Flux.error(InputTokenBudgetExceededException)`、**不调用 next**——绝不把超限输入发给模型。
- **错误语义**：超限是「用户输入可自行修正」而非「系统故障」。streamAgent 的 catch 特判该异常：
  不记模型失败、推送 `input-budget-exceeded-text` 专用提示（默认「输入内容过长，请精简提问
  或开启新会话后重试」），走 FALLBACK 收口但仍带明确语义。指标 `aics.token.input.rejected`。
- **多实例**：纯本地计算，同一输入在任意 Pod 得到相同结果，无共享状态/ThreadLocal；配置启动期注入。
- **边界**：输出预留不在本准入扣（由模型侧 maxCompletionTokens 控制，配置时留余量）；本准入
  只拒绝、不裁剪（裁剪由压缩/恢复预算负责），两者是「预防 + 兜底」关系。

### 7.7 短期记忆独立复核修复

冷恢复只选已成功且有已审核输入的轮次。正常轮次在调用 Agent 前记录通过守卫的实际文本，拦截和模板短路不进入恢复集。V11 仅回填有 `PASS` 诊断且记录过模型调用的历史，旧净化文本缺失时跳过。恢复消息按时间和轮次 ID 排序，在系统提示之后、本轮问题之前注入，同时回填 SDK 正在使用的 AgentState。

清理任务以秒为配置单位，从 Redis 状态键中先分离用户段再提取会话 ID。对同一主会话的普通键和混合分支，使用同一租约。在一个 Lua 操作中复查租约和空闲时间，然后删除状态、版本和对应索引项。压缩失败计数在同一个脚本中累加并设置过期时间，已有无期限的计数键也能修复。

合并与分离两条入口都把同一会话租约令牌传入主 Agent 和混合分支。租约到期或被接管后，执行实例请求中断所有本轮分支。业务快照保存时用 Redis Lua 原子核对租约和 SDK 版本，拒绝失权后的写入；条件更新获胜后才对外发布对应终态。已拒绝的输入超限轮次不写入快照，用户收到输入过长提示。`AICS_MAX_INPUT_TOKENS` 按模型窗口和输出预留配置，最终准入覆盖系统提示、历史、本轮问题、记忆注入和工具定义。

混合分支保留各自的细节状态。混合轮最终答复经过输出审核并由 MySQL 条件更新成功后，在当前租约下将用户实际看到的一问一答追加到主会话热状态。如果主快照本来就不存在，下一轮按 MySQL 的成功轮次完整恢复窗口。Redis 写入异常记录告警并保留 MySQL 的成功终态。
