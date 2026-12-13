# Design: M2 长期记忆（技术实现方案，待用户确认）

> 状态：**待确认（2026-12-06 23:46）**。流程：需求 → 方案 → 确认 → 开发 → E2E 自测 → 自测报告。
> 本轮只出方案，**未写任何实现代码**。
> 上游依据：`design-context-memory.md`（D1~D4 已拍板）、`design-4.2-guard.md`（M1 守卫已完成）。
> 新增需求（2026-12-06 23:44 用户提出）：**界面增加查看长期记忆内容的功能**，点击可见记忆内容，
> 让人直观感受长期记忆能力。本方案把它作为 M2-f 纳入，并指出它必须在 M2 内一起设计的数据链路。
>
> 全局硬约束（用户规则）：商用级/工业级/主流成熟为唯一判据，不因量级降级；多实例（K8s 多 Pod）
> 为前提，跨请求状态一律共享存储，定时/扫描任务加分布式锁；关键外部依赖缺失即启动失败（fail-fast），
> 禁止静默降级成「无工具/无记忆还能跑」。

## 1. 需求与判据

| 编号 | 需求 | 判据（验收场景） |
|---|---|---|
| 4.3 | 长期记忆召回与注入 | 跨会话召回同一用户稳定偏好；**语义跨字面命中**；**过期与停用记忆不被注入** |
| 4.3+ | 记忆可观测（新增） | 界面有入口，点击可见该用户长期记忆列表与内容；能看出本轮召回命中了哪条 |
| 写入 | 记忆写入与向量化 | memory_save 写入 MySQL 事实源 → embed → ES upsert；失败留 PENDING，补偿重试 |
| 降级 | 记忆子系统故障 | embed/ES 故障时本轮不注入但**主对话照常完成**，告警不静默；ES 恢复后补齐 |

## 2. 现状事实（调研核实，非假设）

| 项 | 事实 | 证据 |
|---|---|---|
| 表结构 | `long_term_memory` 现有 9 列，**缺** `embedding_status` / `embedding_model` / `source_turn_id`；`session_summary` 有 `uk(session_id)` | `SHOW COLUMNS` + `V1__init.sql:140` |
| 表数据 | `long_term_memory` **0 行**（至今无一条真实记忆） | `SELECT COUNT(*)` |
| ES | 本机 docker `es8-wanshifu` 8.17.4，`127.0.0.1:9200` 可用；**无** `aics-*` 索引 | `curl _cat/indices` |
| Embedding | 主网关（走 127.0.0.1:7890 代理）`text-embedding-3-small` 1536 维**实测调通**；小模型网关无 embedding 通道 | 上游 D4 实测记录 |
| pom 依赖 | **无** ES 客户端、无 embedding SDK；有 WebClient（webflux）、MyBatis-Plus、Flyway、Redis、Kafka | `pom.xml` |
| 配置 | 无 ES/embedding 配置段；MCP 仅配置 fail-fast 校验，**代码未实际装配 Toolkit/MCP 客户端** | `application.yml` + 全量 grep |
| SDK 工具注册 | `Toolkit.registerTool(Object)` + `@Tool` 注解；工具方法可声明 `RuntimeContext` 参数**自动注入**，从中取 userId/sessionId | SDK `Toolkit.java:159`、`ToolMethodInvoker.java:134` |
| SDK 禁用开关 | `disableMemoryTools()` / `disableMemoryHooks()` 存在；**filesystem 与之独立**，删记忆工具不影响 workspace 文件通道 | SDK `HarnessAgent.java:2232/2243` |
| 注入接入点 | 自定义 middleware 的 `onReasoning` 可重建 messages 传给下游；SDK 自带 `TaskReminderMiddleware` 即此范式（注入 synthetic USER 消息，metadata `METADATA_SYNTHETIC=true`） | SDK `TaskReminderMiddleware.java:74-99`、`MiddlewareBase.java:101` |
| 请求上下文 | `streamPrimary` 把 `userId=tenantId:userId`（复合键）、`sessionId` 放进 `RuntimeContext`；中间件用 `rc.getUserId()` / `getSessionId()` 即可拿到隔离键 | `HarnessAgentRuntime.java:234-248` |

**两个必须如实交代的事实**：
1. 当前工程 MCP 工具装配尚未落地（只有配置校验）。M2 注册的记忆工具是**本工程基础设施工具**，
   与未来 MCP 业务工具共存于同一 Toolkit、不共享工具名命名空间，不与「工具名事实源是 MCP tools/list」的约定冲突。
2. `filesystem(RemoteFilesystemSpec)` **M2 后仍保留**——它承载 AGENTS.md / skills / 压缩归档，
   与长期记忆是两条通道。禁用的是 SDK 的**文件式记忆工具**，不是 filesystem 本身。

## 3. 架构分层（三层存储职责）

| 层 | 存储 | 职责 | 是否事实源 |
|---|---|---|---|
| 事实源 | MySQL `long_term_memory` | 结构化条目：tenant/user/content/status/expires_at/source、embedding 状态；PII 在写入前硬过滤 | ✅ 唯一事实源 |
| 向量索引 | ES `aics-ltm-v1` | dense_vector(1536) + kNN topK；带 tenant/user/status/expires_at 过滤字段 | 派生索引，可全量重建 |
| 工作记忆 | Redis `agent_state` | 会话上下文（M1 已完成） | 会话级 |

写路径（两个来源：M2 的 memory_save 工具 + M3 的蒸馏产物）：
`PII/订单号/金额正则硬过滤（命中即拒写+告警）→ MySQL INSERT(embedding_status=PENDING)
→ 异步 embed → ES upsert(_id=memory_id 幂等) → 置 DONE`。

读路径（每轮）：`用户消息 → embed（同一 embedding 端点，保证向量空间一致）
→ ES kNN topK=5 + filter[tenant,user,status=ACTIVE,expires_at 未过期] → 注入`。

## 4. 实施子项（M2-a ~ M2-f）

### M2-a 数据模型与索引 bootstrap
- **Flyway V2 迁移**：`long_term_memory` 补 `embedding_status VARCHAR(16) DEFAULT 'PENDING'`、
  `embedding_model VARCHAR(64)`、`source_turn_id BIGINT NULL`；加 `idx_embedding_status(embedding_status)` 供补偿扫描走索引。
  （2026-12-12 追加 Flyway V9：补 `embedding_attempts INT DEFAULT 0`，用于补偿失败计数闭环，见 M2-e。）
- **ES 索引幂等 bootstrap**（代码侧，非 Flyway）：`aics-ltm-v1`，mapping 含
  `memory_id(keyword) / tenant_id(long) / user_id(keyword) / content(text) / status(keyword) /
  expires_at(date) / embedding_model(keyword) / embedding(dense_vector, dims=1536, index=true, similarity=cosine)`。
  别名 `aics-ltm-write` / `aics-ltm-read` 预留，换模型时按 alias 原子切换全量重建。
- **启动探活**：ping ES + 探 embedding 端点，任一不可达即启动失败（fail-fast），不静默降级。

### M2-b 外部依赖客户端 + fail-fast 配置
- **ES 客户端**：官方 `elasticsearch-java` 8.17.x（`co.elastic.clients`），直接用原生 kNN 查询，
  不经 Spring Data ES 封装层。
- **Embedding 客户端**：复用 WebClient 调 OpenAI 兼容 `/v1/embeddings`（`text-embedding-3-small`），
  不引新 SDK；走与模型一致的代理配置。
- **新增配置**（`AiCsProperties` + `application.yml`，全部 fail-fast）：
  `AICS_ES_BASE_URL`、`AICS_EMBEDDING_BASE_URL`、`AICS_EMBEDDING_API_KEY`、
  `AICS_EMBEDDING_MODEL`、`AICS_EMBEDDING_DIMS=1536`、`AICS_MEMORY_TOP_K=5`。
- **边界**：ES/embedding 配置缺失 → 启动失败；**运行时**调用失败 → 降级（见 §6），两者语义不同，不混淆。

### M2-c 自研记忆工具 + 禁用 SDK 文件记忆
- `HarnessAgent.builder()` 加 `.disableMemoryTools().disableMemoryHooks()`：关闭 SDK 文件式记忆的
  工具与 MEMORY.md 注入；**保留** `.filesystem(...)`（workspace 通道）。
- 平台自研工具（`@Tool`，注册进 Toolkit）：
  - `memory_save(content, kind)`：写 `long_term_memory`（status=ACTIVE，source=MANUAL）→ 触发 M2-e 写路径；
    方法参数声明 `RuntimeContext ctx`，从 `ctx.getUserId()`（即 `tenantId:userId`）拆出租户与用户，
    **强制按调用者身份写入**，不让模型自己传 userId（防越权）。
  - `memory_search(query)`：走 M2-d 同一路 kNN 召回，返回命中条目供模型参考（与自动注入互补）。
- 系统提示词补充记忆工具使用约定（何时该记、何时不该记、PII 禁写）——**2026-12-07 已落地**，
  见 `HarnessAgentRuntime.SYSTEM_PROMPT` 的「长期记忆使用约定」段。
- **触发语义修订（2026-12-07，A 方案）**：原 `memory_save` 沿用 SDK 文件式记忆工具的措辞
  「当用户明确表示希望以后都记住某件事时调用」，与真实客服交互错位——用户几乎不会下这类指令，
  稳定事实通常藏在自我介绍/习惯描述里，应由 Agent 自主提炼。实测已证模型执行得比原描述宽
  （M4 会话 44 用户只说「我叫张三，在杭州做木工…」，模型仍主动写入 id=57）。
  现统一为：**从对话中识别出可跨会话复用的稳定信息即主动写入，无需用户明说「记住」**；
  一次性问答、寒暄、带时间限定的临时安排、PII 不写。三处口径保持一致：
  `MemoryTools.save` 的 @Tool description、`SYSTEM_PROMPT`、M3 蒸馏 prompt
  （`SessionDistillationService`：「只提炼可跨会话复用的稳定信息；一次性问答、寒暄、临时任务不要写入」）。
- **已知边界**：临时/一次性信息的排除目前是提示词软约束，代码侧只有 PII 正则硬拒写；
  放宽触发后过写风险上升，硬防线（如时间限定词拦截）存在误杀风险，留待单独确认，本轮未实现。
- **真实 E2E 验证（2026-12-07 11:42，重启 7070 加载新 prompt 后）**：
  - 轮次 124，用户说「我姓林，是苏州的展位搭建师傅，平时习惯用 B-17 型号的打磨机」——**无「记住」字样**。
    日志 `POST_REASONING | tool_call: name=memory_save`（id=call_81Rpu1nFOr0Na08zwjKaRpuT）→
    `长期记忆入库：id=58` → 落库「用户姓林，居住或工作于苏州，从事展位搭建，平时习惯使用 B-17 型号的打磨机。」
    → 轮次 124 `SUCCEEDED`。证明新语义下模型会自主提炼，无需用户明说。
  - 轮次 125，用户说「临时设定：这周我在成都调试一台编号 T-9 的带锯机」——带时间限定的临时信息。
    `long_term_memory` 无新增（仍为 6/7/8/52/58），轮次 125 `SUCCEEDED`。证明「临时任务不写」的软约束本次生效。
  - **边界**：各一次样本，软约束非硬保证，不能据此断言模型在所有措辞下都遵守。
  - 数据已清理：MySQL `session`/`turn`/`session_summary` 归零、`long_term_memory` 恢复 4 条真实记忆
    （6/7/8/52）、ES `_doc/58` 已删、Redis 测试会话键清除；7070 保持默认配置健康运行。

### M2-d 每轮召回注入中间件（核心）
- 新增 `MemoryRecallMiddleware`（`HarnessRuntimeMiddleware`，order 需与 `GuardedCompactionMiddleware` 协同，
  在推理前、压缩守卫之后注入）：
  1. 从 `ctx.getUserId()` / `getSessionId()` 取隔离键；
  2. 取 `input.messages()` 中最后一条 USER 消息文本 → embed → ES kNN topK；
  3. 命中条目拼成 `<long_term_memory>` 段，仿 `TaskReminderMiddleware` 造一条 synthetic USER 消息
     （`name="system"`、metadata `METADATA_SYNTHETIC=true`）追加进 messages →
     `next.apply(new ReasoningInput(rebuilt, input.tools(), input.options()))`。
- **注入走每轮动态 middleware，不改构造期固定的 sysPrompt**——这是"每轮按当前问题召回"的前提。
- **缓存决策**：跟随 Mem0/Zep 主流，每轮 embed+search，**不做注入缓存**（注入随查询文本变化，
  缓存按 query 哈希短 TTL 仅在实测 P95 明显后加，属独立后续项）。

### M2-e 写路径补偿任务（多实例）
- 后台补偿：定时扫描 `embedding_status=PENDING/FAILED` 的行 → 重新 embed → ES upsert → 置 DONE。
- **分布式锁**：Redis `SET NX PX` + 持锁续期（复用工程现有 JedisPooled），多 Pod 只有一个实例执行扫描；
  失败重试 3 次递增间隔，超限保持 FAILED + 告警，等下个窗口重试。
- **失败计数持久化（2026-12-12 缺陷修复）**：attempt 此前由 Job 固定传 1，
  `attempt>=maxRetries` 永假，FAILED/告警分支不可达（无限重试且无感知）。
  V9 迁移加 `long_term_memory.embedding_attempts` 列：失败 +1、成功清零、触顶置 FAILED
  且仅在 `attempt==maxRetries` 告警一次（避免下个窗口重复刷警）；Job 从实体读累计值 +1 传入。
  计数落 MySQL 事实源，多实例共享；「递增间隔」由 30s 调度窗口天然满足，不在持锁线程内 sleep。
- **ES 挂时**：MySQL 已存（事实源不丢），行留 PENDING，ES 恢复后补偿补齐——记忆不丢，召回延迟生效。
- **换模型**：`embedding_model` 版本不一致的行纳入重建队列，走 alias 切换。

### M2-f 记忆查看界面 + 只读查询 API（本轮新增需求）
- **后端**：新增只读 `GET /api/memory?tenantId&userId`（分页用 PageHelper，遵循宪法 §7）：
  从 MySQL 事实源查 `long_term_memory`，返回 `id / content / source / status / expires_at /
  created_at / embedding_status / embedding_model`。**按登录态 `TenantContext` 强制过滤 tenant+user**，
  不接受前端传入的越权参数；只读，不在 M2 提供删除（合规删除列后续项）。
- **"本轮召回命中"标记的数据链路（必须在 M2-d 内一起设计，事后补要回头改注入链路）**：
  M2-d 每轮把命中条目的 `memory_id` 列表通过 `RuntimeContext.builder().put("recalledIds", ids)` 带出，
  `streamPrimary` 收敛terminal 时写入 `turn` 表新增列 `recalled_memory_ids`（V2 迁移加列），
  查询 API 用 `LEFT JOIN` 标出每条记忆是否在本轮命中。
- **前端**（单文件 `src/main/resources/static/index.html`，原生 JS）：对话页顶部加
  「长期记忆 N」入口 → 点击展开侧面板：列表展示内容/来源/生效状态/本轮命中标记/时间，
  点单条展开详情（完整内容、来源轮次、创建时间、过期/停用、向量化状态）。
  配色/交互沿用现有页面风格，不引前端框架。

## 5. 多实例语义（强制）

| 状态 | 载体 | 多 Pod 行为 |
|---|---|---|
| 长期记忆条目 | MySQL | 共享事实源，天然一致 |
| 向量索引 | ES | 共享，`_id=memory_id` upsert 幂等 |
| 本轮召回命中 | turn 表新列 | 随轮次落库，跨实例可读 |
| 补偿扫描锁 | Redis `SET NX PX` | 多 Pod 单执行，续期防死锁 |
| 注入中间件 | 无状态（每轮从 ctx 取键） | 无进程内存，实例可水平扩 |

## 6. 降级与失败语义

- **启动期**：ES/embedding 配置缺失或探活失败 → 启动失败（fail-fast），不静默变「无记忆模式」。
- **运行期 embed/ES 查询失败**：M2-d 捕获异常 → 本轮不注入记忆、对话照常完成 → WARN + 告警指标
  （记忆是增强不是阻断）。
- **写路径失败**：MySQL 事实源已存优先，PENDING 留给补偿；绝不因 ES 失败回滚事实源。
- **PII 命中**：拒写并告警，不进 MySQL 也不进 ES。

## 7. E2E 自测矩阵（M2 实现后执行，M4 出报告）

| 判据 | 方法 | 多实例 |
|---|---|---|
| 跨会话召回（同字面） | 会话 A 存偏好 → 新会话 B 直接问 | 7070 存 → 7071 召回（MySQL+ES 共享） |
| **语义跨字面命中** | 存「最喜欢藏青色」→ 问「上次说喜欢那种深蓝色调？」→ 命中 | 双实例 |
| 语义排序 | 多条记忆下相关条目排前 | — |
| 过期/停用不注入 | 构造过期/停用数据 → 断言不进注入段 | 双实例 |
| 写路径补偿 | 停 ES → memory_save → MySQL 有行(PENDING)、召回暂无 → ES 恢复 → 补偿补齐 → 召回生效 | 双实例 |
| 故障降级 | embed/ES 失败 → 本轮无注入但对话 SUCCEEDED + WARN | — |
| **记忆查看界面** | 浏览器打开入口 → 列表/详情/本轮命中标记正确；越权参数被拒 | 双实例查同一用户一致 |
| PII 拒写 | memory_save 含订单号/手机号 → 拒写告警 | — |

## 8. 待用户拍板的决策点

| # | 决策 | 方案推荐 | 影响 |
|---|---|---|---|
| D-M2-1 | SDK 文件记忆 | `disableMemoryTools()+disableMemoryHooks()`，**保留 filesystem** | 长期记忆单一走平台表，避免双轨矛盾；workspace 文件通道不受影响 |
| D-M2-2 | 注入方式 | 每轮动态 middleware synthetic 消息（§4 M2-d），**不改构造期 sysPrompt** | 才能按当前问题召回；改 sysPrompt 无法每轮变化 |
| D-M2-3 | 本轮命中标记 | 做，`RuntimeContext.put` → `turn.recalled_memory_ids` → 查询 API JOIN 标注 | 界面价值核心；不做则界面只能列记忆、看不出"这一答用了哪条" |
| D-M2-4 | Embedding 端点 | 独立配置，指向主网关 embedding 通道（实测可用），走同一代理 | 向量空间一致；小模型网关无此通道不可用 |
| D-M2-5 | 查看界面能力范围 | **只读 + 详情 + 命中标记**；删除/编辑列后续 | 用户提的是"查看"；合规删除需单独设计审计，不夹带进 M2 |
| D-M2-6 | M2 边界 | 只做写入/召回/补偿/界面；**蒸馏（M3）不在本轮** | M2 阶段记忆靠 memory_save 工具由模型主动写入；自动蒸馏是 M3 |

> **2026-12-12 追加：合规删除落地（D-M2-5 从「后续项」升为本轮实现）。**
> 用户数据主权（完整删除权）是工业级智能体的必备能力，不是"轻量实现"的代价。本轮在不牺牲
> 任何既有能力的前提下增量补上，详见 §10。跨会话摘要注入（D-M3-6）同步在 design-m3 §10 落地。

### 8.1 范围裁定：两项 P2 从长期记忆移出（2026-12-13）

**背景**：2026-12-12 codex 复核长期记忆方案，给出 7 条完善建议并按 P0/P1/P2 分级。其中 P2 两项为
「记忆效果评测闭环 / 金标集」与「"停止记忆"产品语义拍板」。P0（删除竞态 / 删除事务 / ES 删除重试 /
Redis catch 故障隔离）与 P1 技术项（注入诊断真实化 / 来源与更正语义 / 相关性门槛 / 补偿可恢复）
已在 `fix/ltm-codex-review` 分支实现并提交（`6f4206f`），含后续补齐的有效期 TTL 与更正/替代语义。

**裁定（2026-12-13 用户确认）**：上述两项 P2 **不属于长期记忆能力本身**，从长期记忆交付范围中移出，
归位到各自的能力域。长期记忆技术线至此闭环，这两项不构成长期记忆欠账。

| 移出项 | 核心概念与归属 | 为什么不属于长期记忆 | 边界 / 不做什么 |
|---|---|---|---|
| 记忆效果评测闭环（金标集、rubric、CI 门禁） | 平台级「评测与反馈闭环」能力域（R5 规划）。记忆只是被测对象之一，横切短期记忆、RAG、意图编排、工具调用全链路 | 它是度量机制（量尺）而非存储能力；卡点是金标集与真实反馈数据，项目未上线、无流量，属**数据/场景依赖**，非长期记忆技术缺口 | 不在 M2/M3 建评测集、不做 LLM-as-judge、不改记忆读写链路；留 R5 统一设计 |
| "停止记忆"产品语义 | 意图编排 + 记忆治理策略域。落地时触达长期记忆写入路径，同时触达短期记忆与会话状态 | 技术上"屏蔽写入"简单，难的是语义边界：什么表述算停止指令、作用范围（用户级/会话级/单条）、有效期、可否恢复——这些是**产品定义**，不是存储能力 | 本轮不定义语义、不新增意图、不改写入开关；待产品拍板后按意图编排域立项 |

**与既有能力的关系**：两项移出不改变记忆写入/召回/补偿/合规删除主链，不新增实现任务，
不调整 `tasks.md` 任何已有勾选状态。评估口径仍沿用项目根本定位：先问这是智能体平台技术还是客服业务——
两项均为智能体平台技术（评测闭环 / 意图编排+记忆治理），不是客服业务噪音，故不丢弃、只归位。

## 10. 合规删除（2026-12-12 新增）

### 10.1 核心概念与归属
"合规删除"= 用户对自己长期记忆的**完整删除权**：单条删除 + 全量清空，且删除后不得被自动流程复活。
归属长期记忆子系统，作用于事实源 MySQL `long_term_memory` 与派生索引 ES；**不碰** `session_summary`
（那是会话存档，不是"用户记忆条目"，全清范围按用户拍板只清记忆条目）。

### 10.2 现状事实（调研核实）
| 项 | 事实 | 证据 |
|---|---|---|
| 删除入口 | `MemoryController` 只有 GET，无任何 DELETE | `MemoryController.java:34` |
| 状态模型 | `LongTermMemory.status` 只有 ACTIVE/INACTIVE，**无 DELETED** | `LongTermMemory.java:39` |
| ES 删除能力 | `EsLtmStore.delete(long)` 已实现但**全仓无调用点** | `EsLtmStore.java:158` |
| 回写漏洞 1 | 补偿扫描 SQL 只按 `embedding_status IN ('PENDING','FAILED')`，**无 status 条件** | `LongTermMemoryMapper.java:32-35` |
| 回写漏洞 2 | `getByIds` 只按 id+租户查，**不复核 status/过期/user** | `LongTermMemoryService.java:192-203` |
| 审计表 | 工程现有 audit 表均为敏感词库，与记忆无关 | 全量 grep |

### 10.3 删除链路与幂等
```
DELETE /api/memory/{id}             DELETE /api/memory（全清）
   │ 身份只取 TenantContext.current()（请求参数无 tenant/user）
   ▼
MemoryDeleteService
   ├─ 归属校验：跨租户 id → 404（不泄漏存在性）
   ├─ ① MySQL 事实源：命中的 ACTIVE/INACTIVE 行置 DELETED + deleted_at（事实源优先）
   ├─ ② tombstone：每行内容算 SHA-256(tenant+user+content) 落 memory_delete_tombstone
   ├─ ③ ES 派生索引：逐条 delete(id)；失败记 ERROR + counter，不回滚 MySQL
   └─ ④ 审计：append-only 写 memory_delete_audit（who/when/scope/count，不含正文）
```
- **幂等键**：单条删除以 `(id, status=DELETED)` 判重（重复删返回已删数量 0，不重复审计）；
  全清以本轮扫描到的非 DELETED 行为准；tombstone 表唯一键 `(tenant_id,user_id,content_hash)` 天然幂等。
- **删除顺序**：先 MySQL 置 DELETED（事实源权威）→ tombstone → ES → 审计。ES 失败不影响 MySQL
  权威状态；召回侧 `getByIds` 复核 status 拦截延迟窗口内的 ES 残留文档。

### 10.4 tombstone 防复活（关键）
`LongTermMemoryService.save()` 在 PII 过滤之后、MySQL 落库之前增加 tombstone 比对：
算 `SHA-256(tenant+user+content.trim())`，命中 `memory_delete_tombstone` 即返回
`WriteResult.REJECTED_DELETED`。这样 M2 工具与 M3 蒸馏两条写路径在**同一出口**被统一拦截，
用户删过的内容不会被下次蒸馏原样写回。

### 10.5 两个回写漏洞同步堵住
- 补偿扫描 SQL 加 `AND status = 'ACTIVE'`：DELETED 行不再进入补偿，杜绝删了又被 upsert 回 ES。
- `getByIds` 增加 `eq(status,'ACTIVE')` + `user_id` 复核 + 过期过滤：ES 物理删延迟窗口内也
  不会把已删/过期/他人条目注入上下文。

### 10.6 多实例与失败语义
| 状态 | 载体 | 多 Pod 行为 |
|---|---|---|
| DELETED 状态 | MySQL | 事实源，删除事务落库后全局可见 |
| tombstone | MySQL 唯一键 | 并发写入靠唯一键兜底，命中即拒 |
| 审计 | MySQL append-only | 多个删除并发各写各的记录 |
| ES 删除失败 | MySQL 权威 + counter | 记 ERROR 不静默；MySQL 已是 DELETED，召回侧复核拦截 |
- 身份 fail-closed：`TenantContext.current()==null` 时拒绝删除并抛 401，不删任何数据。
- 全清有界：按用户扫描，条数由该用户实际记忆数决定（无全表扫，租户拦截器 + user 条件走索引）。

### 10.7 改动清单
- 新增：`V10__memory_compliance.sql`（deleted_at + tombstone 表 + audit 表）、`MemoryDeleteService`、
  `MemoryDeleteController`（或并入 MemoryController）、tombstone/audit 的实体+repository+mapper；对应单测。
- 修改：`LongTermMemory`（+deletedAt、+STATUS_DELETED）、`LongTermMemoryService`（save 前置 tombstone 比对、
  getByIds 复核）、`LongTermMemoryMapper`（补偿 SQL 加 status）、`MemoryQueryService`（列表排除 DELETED）、
  `ErrorCode`（如需专用码）。
- 不碰：M2 写/召回/补偿主链、M3 蒸馏、ES 索引 mapping、8083 知识库服务。

## 9. 改动清单（批准后才动）

- 新增：`V2__memory_embedding.sql`；`EmbeddingClient` / `EsLtmStore` / `MemoryRecallMiddleware` /
  `MemoryTools` / `MemoryCompensationJob` / `MemoryQueryController`；对应单测。
- 修改：`pom.xml`（ES 客户端）、`application.yml` + `AiCsProperties`（配置）、`HarnessAgentRuntime`
  （禁 SDK 记忆 + 注册工具 + 注册召回中间件 + context put）、`index.html`（查看面板）、
  `design.md` 4.6（M2 状态）。
- 不碰：SDK jar、M1 压缩守卫语义、8083 知识库服务。
