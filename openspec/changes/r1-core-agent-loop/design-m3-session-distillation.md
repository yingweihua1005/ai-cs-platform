# Design: M3 会话蒸馏与摘要（技术实现方案，待用户确认）

> 状态：**待确认（2026-12-07 09:2x）**。流程：需求 → 方案 → 确认 → 开发 → E2E 自测 → 自测报告。
> 本轮只出方案，**未写任何实现代码**。
> 上游依据：`tasks.md` 4.4 / 4.5 / 4.6；`design-context-memory.md` §3.3 / §3.4 / §4 / §5；
> `design-m2-long-term-memory.md`（蒸馏产物复用 M2 写路径入 ES）。
>
> 全局硬约束（用户规则）：商用级/工业级/主流成熟为唯一判据，不因量级降级；多实例（K8s 多 Pod）
> 为前提，跨请求状态一律共享存储，定时/扫描任务加分布式锁；关键外部依赖缺失即启动失败（fail-fast），
> 禁止静默降级成「无工具/无记忆还能跑」。**每个 M 单独批准**，本轮不越权写 M3 实现代码。

## 1. 需求与判据

| 编号 | 需求 | 判据（验收场景） | 来源 |
|---|---|---|---|
| 4.4 | 会话关闭异步蒸馏 | 关闭后异步产出 `session_summary` + 0~3 条长期记忆；蒸馏排除订单号/单笔金额/PII；失败有明确告警与重试语义 | tasks.md / §3.3 |
| 4.5 | `session_summary` 幂等 | `uk(session_id)`；重复关闭同一会话不产生第二条摘要 | tasks.md / §3.3 |
| 4.6（M3 部分） | 蒸馏相关验证 | 重复关闭幂等 E2E、PII 排除 E2E、多实例单执行验证 | §5 矩阵 |
| 联动 | 蒸馏产物走 M2 写路径 | 蒸馏出的 0~3 条记忆复用 `LongTermMemoryService.save`，落 MySQL PENDING → embed → ES upsert → DONE | design-m2 §3 |

## 2. 核心概念与机制边界（先把概念说清，避免术语混淆）

> 本节是应「方案必须写到无需事后追问」的要求补充：把「会话蒸馏是什么、属于哪里、和压缩摘要/三道守卫
> 有什么区别、和 M2 现有长期记忆是什么关系、边界在哪」一次讲透。

### 2.1 什么是「会话蒸馏」

**一句话定义**：会话结束后，异步地用真实小模型把整段对话「提纯」一遍，产出两类高价值信息——**一份结构化会话摘要（`session_summary`）+ 0~3 条值得长期记住的稳定事实**（写入长期记忆）。

**为什么叫「蒸馏」**：原始对话里绝大部分是低价值内容——寒暄、重复、一次性的订单号/金额、PII。蒸馏就是把这些「杂质」滤掉，只留下能跨会话复用的精华（稳定偏好、事实）。

**归属**：会话蒸馏属于**长期记忆**能力，是 §4「上下文与记忆」中 M3 的主体；它和短期记忆的 token 压缩是两套独立机制。

### 2.2 术语归属澄清：「三道守卫」不是长期记忆的

- **「三道守卫」（G1 摘要非空非占位串 / G2 收缩率 ≥30% / G3 连续失败 <3）属于 §4.2 短期记忆的压缩收益守卫**，由 `GuardedCompactionMiddleware` 实现，作用是防止「压缩摘要失败或没收益时反而破坏上下文」。
- 长期记忆（M2/M3）**没有**这三道守卫。M3 蒸馏**不复制、不复用**压缩守卫逻辑——二者作用对象不同：压缩守卫作用于短期上下文（token 超限时压缩并替换原文），蒸馏作用于长期记忆写入（会话结束后只读提取）。
- 两者唯一共同点是都用真实小模型，但调用入口不同：压缩走 SDK `ConversationCompactor`，蒸馏走 `ModelGateway.callSmall`。

### 2.3 会话蒸馏 vs 压缩摘要（对比表）

| 维度 | 压缩摘要（M1 / §4.2 三道守卫） | 会话蒸馏（M3） |
|---|---|---|
| 属于 | 短期记忆 | 长期记忆 |
| 目的 | 上下文 token 太多，省 token | 会话结束，提炼长期事实 |
| 时机 | 对话进行中，token 超阈值触发 | 会话关闭后，异步触发 |
| 原文 | 被摘要替换掉 | 原样保留，只读不改写 |
| 产物 | 一条 `__compaction_summary__` 消息 | 一份 `session_summary` + 0~3 条记忆 |
| 实现 | SDK `ConversationCompactor` + `GuardedCompactionMiddleware` | `SessionDistillationService` + `ModelGateway.callSmall` |
| PII 处理 | 无专门过滤（短期上下文内） | 正则硬过滤（手机号/身份证/订单号/金额） |

### 2.4 与 M2 长期记忆的关系：兜底 + 增量

- **M2 现有机制**：模型在对话中**自主判断**并调用 `memory_save` 工具写入长期记忆。代码事实：全工程只有 `MemoryTools.java:53` 一处调 `longTermMemoryService.save()`，工具经 `toolkit.registerTool(memoryTools)`（`HarnessAgentRuntime.java:176`）注册给模型，由模型自主决定何时调用；SDK 自带文件式记忆工具已 `disableMemoryTools()`（`HarnessAgentRuntime.java:192`）关闭。**不是系统每轮自动跑记忆化流程**。
- **为什么需要兜底**：靠模型主动就必然有遗漏。真实 E2E 发现模型把手机号脱敏后就没写记忆——该记的偏好被漏掉。M3 在会话结束后用真实小模型整体回顾一遍，把漏掉的补回来。这是确定性的补位。
- **M3 的定位 = 长期记忆兜底 + 新增会话摘要**：
  - 兜底部分：0~3 条记忆，复用 M2 写路径；
  - 增量部分：`session_summary` 是 M2 完全没有的产物（整段会话的结构化摘要）。
- **两条写入路径汇合到同一出口**：

```
路径 A（M2 实时）：模型对话中调用 memory_save ──┐
路径 B（M3 蒸馏）：异步任务调用 save(DISTILL) ──┼──> LongTermMemoryService.save()
                                                │      → PII 正则过滤
                                                │      → MySQL PENDING
                                                │      → embed → ES upsert → DONE
                                                └── source 仅用于审计：MANUAL / DISTILL
```

  `source="MANUAL"`（M2 手工）与 `source="DISTILL"`（蒸馏）仅用于审计区分；写入链路、PII 规则、向量化、补偿任务**完全共用**，不新建任何存储基建。

### 2.5 触发机制与边界

| 问题 | M2 长期记忆 | M3 会话蒸馏 |
|---|---|---|
| 谁触发 | 模型自主调工具 | 系统定时任务（含显式关闭 API 置位） |
| 时机 | 对话中，逐条 | 会话结束后，整段回顾一次 |
| 同步/异步 | 同步于模型决策 | 完全异步，不阻塞主对话 |
| 幂等键 | 无（每条独立写） | `uk(session_id)`，同一会话只产一份摘要 |
| 漏记风险 | 有（靠模型自觉，真实 E2E 已出现） | 无（确定性扫描） |

**明确不在 M3 范围**：
- 摘要 `summary_json` 只落库，**不注入**下一会话开场——消费方留给 M4/后续（见 §9 D-M3-6）。
- 不改写任何原始 turn / 对话历史，蒸馏是只读提取。
- 不碰 M1 压缩守卫、M2 写路径与召回链路、SDK jar、8083 知识库服务。

## 3. 现状事实（调研核实，非假设）

| 项 | 事实 | 证据 |
|---|---|---|
| session 表 | 有 `status (ACTIVE/CLOSED)` + `closed_at` + `updated_at`，索引 `idx_session_tenant_user(tenant_id,user_id,status)` | `V1__init.sql:65-76` |
| **会话关闭入口** | **不存在**。全量 grep 无任何代码把 session 置 `CLOSED`；前端「新会话」按钮只是前端清空 sessionId（index.html:342），无 `/api/session/*/close` 接口。**"关闭"这个动作目前没有任何落库语义** | 全量 grep `CLOSED` 仅命中实体注释 |
| **session 时间基准（D-M3-10 修正）** | `session.updated_at` **不随每轮更新**：全工程对 session 表仅 2 处 `save`，都在 `resolveSession()` 的 `sessionId==null` 新建分支；对已有会话只 `getById` 校验后 return，无任何 update。空闲基准改用**该会话最新 turn 的 `created_at`**（空会话用 `session.created_at` 兜底） | 全量 grep `sessionRepository` 写操作仅 `TurnServiceImpl:262` / `TurnChatServiceImpl:308` |
| session_summary 表 | 现有列：`id / session_id(uk) / tenant_id / summary_json / created_at / updated_at`。**无 user_id、无状态字段、无重试计数字段、无错误字段** | `V1__init.sql:157-166` |
| session_summary 实体 | `SessionSummary` 与表一一对应，字段同上；`SessionSummaryRepository`/`Mapper` 已存在但**无任何业务代码读写摘要** | 源码 |
| 小模型旁路 | `ModelGateway.callSmall(List<ModelMessage>)` 已就绪，非流式、短超时、有限重试，返回 `ModelCallResult(text, usage, finishReason)`，失败如实抛 `ModelCallException`（不造假结果） | `ModelGateway.java:141-145` |
| M2 写路径 | `LongTermMemoryService.save(tenantId, userId, content, source, sourceTurnId)` 已就绪，返回 `WriteResult(OK/DEGRADED/REJECTED_PII/REJECTED_EMPTY/REJECTED_DISABLED)`；内部已做 PII 正则硬过滤 + MySQL PENDING + embed + ES upsert | `LongTermMemoryService.java:67` |
| **M2 写入触发方式** | 全工程仅 `MemoryTools.java:53` 一处调 `save()`；`@Tool(name="memory_save")` 经 `toolkit.registerTool` 注册，**由模型自主调用，非系统每轮自动**；SDK 文件式记忆已 `disableMemoryTools()` 关闭。这正是「会漏、需要兜底」的因果起点 | `MemoryTools.java:46-53`、`HarnessAgentRuntime.java:176,192` |
| M2 召回触发方式 | 与写入不同：召回由 `MemoryRecallMiddleware`（order=3）**每轮自动** embed + kNN 注入，不做缓存。勿把「召回自动」误认为「写入也自动」 | `MemoryRecallMiddleware.java` |
| 分布式锁范式 | `MemoryCompensationJob` 已有成熟范式：`SET NX PX`（token=UUID）+ 业务处理 + Lua 校验 token 释放（防误删他人锁），TTL = 扫描间隔×2 | `MemoryCompensationJob.java:58-99` |
| 锁键空间 | `RedisKeys` 集中定义，M2 补偿锁 `aics:memory:compensation:lock` 已有；M3 需新增蒸馏锁键 | `RedisKeys.java` |
| 定时任务 | `@EnableScheduling` 已在启动类开启；现有唯一定时任务即 M2 补偿任务 | `AiCsPlatformApplication.java:33` |
| Embedding/ES | M2 已完成：ES `aics-ltm-v1` bootstrap + 探活 + fail-fast；蒸馏记忆无需新增存储基建 | M2 已提交 `72875d7` |

**必须如实交代的事实**：
1. **会话关闭入口不存在**——这是 M3 的前置缺口。上游 §3.3 写的是"会话空闲超时后异步蒸馏"，但当前工程既没有显式关闭 API，也没有自动关闭逻辑，session 会永远停在 `ACTIVE`。M3 必须先补一个触发机制（见 §9 D-M3-1），否则蒸馏无从触发。
2. `session_summary` 表缺蒸馏状态/重试/错误字段——要落"失败告警 + 重试语义"必须加列（Flyway V3，见 §9 D-M3-2）。
3. 摘要产物目前**无消费方**——`summary_json` 没有任何读取代码。M3 只负责产出与幂等落库；"摘要用于下一会话开场注入"属 M4 验证或后续项，不在 M3 强行接线（见 §9 D-M3-6）。
4. **写入靠模型主动 ⇒ 必然有遗漏 ⇒ 这是 M3 兜底的存在理由**（因果链必须写清，见 §2.4）：若未来把写入改成系统每轮自动做，兜底的必要性就要重新评估。
5. **空闲超时基准不能用 `session.updated_at`**（D-M3-10，实现期核准发现）：该列只在新建时设置，之后不随对话更新。若照原假设用它判断 10 分钟空闲，一个"15 分钟前创建、刚刚还在对话"的会话会被误判为空闲并错误蒸馏。改用**该会话最新 turn 的 `created_at`**（空会话回退 `session.created_at`），语义正是"N 分钟无新轮次"。

## 4. 架构与数据流

三层存储职责完全沿用 M2，**不引入新基建**（§3.4：不扩 Kafka topic、不扩 Redis 结构）。M3 只新增"蒸馏生产者"和"摘要事实源状态"。

```
触发（二选一或并用，见 §9 D-M3-1）
  显式关闭 API  POST /api/session/{id}/close → session.status=CLOSED, closed_at=now
  定时扫描     每 60s 扫 status=ACTIVE 且「最后活动时间」< now-N 分钟 → 置 CLOSED
               最后活动时间 = MAX(turn.created_at of this session)，空会话回退 session.created_at
               （D-M3-10：不用 session.updated_at，它不随每轮更新）
        │
        ▼
蒸馏任务 SessionDistillationJob（@Scheduled，Redis SET NX PX 分布式锁，多 Pod 单执行）
        │
        ├─ 扫描候选：session CLOSED 且无 DONE 摘要 / 摘要 FAILED 且 retry<3
        │           （扫描 SQL 走 idx_session_tenant_user 索引）
        ├─ 取该会话全部 SUCCEEDED turn 的 (user_message, answer)，按 id 升序
        ├─ token 预算截断（超长取最近 N 轮，避免撑爆小模型上下文）
        ├─ ModelGateway.callSmall：结构化 prompt → JSON { summary, memories:[0~3] }
        ├─ 代码侧强校验：JSON 解析失败 / 字段缺失 / memories>3 → 判失败重试
        ├─ PII 双保险：prompt 约束 + 对 summary 与每条 memory 跑正则
        │           （命中即丢弃该条并告警；summary 命中则该轮蒸馏判失败）
        ├─ 写长期记忆：每条 memory 调 LongTermMemoryService.save(..., source="DISTILL")
        │           → 复用 M2 写路径（PENDING→embed→ES upsert→DONE），DEGRADED 也算成功落库
        ├─ 写摘要：session_summary INSERT（uk(session_id) 幂等），逐次 UPDATE 状态/重试/错误
        └─ 状态推进：session 已是 CLOSED；turn 终态 M1/M2 已处理，不重复
        │
   失败：retry_count+1，间隔递增重试（1m/5m/15m）；3 次超限 status=DISTILL_FAILED + WARN 告警
```

## 5. 实施子项（M3-a ~ M3-e）

### M3-a 触发机制与数据模型（Flyway V3）
- **D-M3-1 触发**：以**定时扫描空闲超时为主路径**（默认 10 分钟无新轮次视为可关闭，覆盖"用户直接离开不点关闭"的真实场景），同时提供**显式关闭 API** `POST /api/session/{id}/close`（前端「新会话」按钮点击时调用，让关闭语义立即生效）。二者都只做"置 CLOSED + closed_at"，**不直接蒸馏**——蒸馏统一由异步任务消费，保证触发与计算解耦、多实例安全。
- **D-M3-10 空闲基准**：扫描判定"空闲"用**该会话最新一轮 turn 的 `created_at`**（即最后活动时间），空会话回退 `session.created_at`；**不用 `session.updated_at`**（它只在建会话时写入，不随每轮更新，会误判活跃会话）。SQL 用 `LEFT JOIN (SELECT session_id, MAX(created_at) AS last_active FROM turn GROUP BY session_id)` 关联，`COALESCE(last_active, s.created_at) < now - idleTimeout`，索引 `idx_turn_session(tenant_id, session_id, created_at)` 可支撑聚合。
- **Flyway V3** 给 `session_summary` 补列：
  - `user_id VARCHAR(128)` —— 摘要归属用户（与 session 一致，便于按租户+用户隔离查询）
  - `status VARCHAR(16) NOT NULL DEFAULT 'DISTILL_PENDING'` —— `DISTILL_PENDING / DISTILL_DONE / DISTILL_FAILED`
  - `retry_count INT NOT NULL DEFAULT 0` —— 已重试次数
  - `last_error VARCHAR(512) NULL` —— 最近一次失败原因（脱敏，不存原始 PII）
  - 索引 `idx_ss_status (status, id)` —— 供失败重试扫描走索引
  - `uk(session_id)` 保留不动（幂等基石）
- 新增/补齐对应实体字段与 `SessionRepository` 的"查可蒸馏候选"方法（Wrapper 封装在 repository，service 不直接拼 SQL）。

### M3-b 蒸馏服务（真实小模型 + 结构化输出）
- `SessionDistillationService.distill(long sessionId, ...)`：
  1. 身份从 session 行取（tenant/user），**不信任外部传参**；跨线程显式快照 `TenantContext`（沿用 M2 教训）。
  2. 取该会话 SUCCEEDED turn 的问答对，按 id 升序；超限按 token 预算截最近 N 轮（预算走配置 `ai.cs.distillation.max-input-tokens`）。
  3. 组装结构化 prompt：要求小模型严格返回 JSON `{"summary":"...","memories":[{"content":"...","kind":"PREFERENCE|FACT|..."}]}`，`memories` 长度 0~3；prompt 明确禁止写入订单号/单笔金额/PII。
  4. 调 `ModelGateway.callSmall`（真实模型，禁止本地模拟/固定返回）；解析 JSON，用 Jackson 绑定 DTO；字段缺失、`memories>3`、空 summary → 判失败。
  5. **PII 双保险**：对 summary 全文与每条 memory.content 跑与 M2 同一套正则（手机号/身份证/订单号/金额）；memory 命中即丢弃该条并 WARN，summary 命中则本轮判失败重试。prompt 只是约束，代码正则才是合规防线（§3.3）。
- 蒸馏产物**不复制压缩守卫逻辑**——压缩守卫是短期上下文的，蒸馏是长期记忆写入，两者独立（见 §2.2 / §2.3 的归属澄清）。

### M3-c 幂等落库与状态推进
- **幂等**：`session_summary` 以 `uk(session_id)` 为基石。首次写入 `INSERT`（`status=DISTILL_PENDING`）；重复关闭/重复扫描时先按 session_id 查，已 `DISTILL_DONE` 直接跳过（不再调模型、不再写记忆），`DISTILL_PENDING/FAILED` 才进入处理。并发下靠唯一键兜底（`DuplicateKeyException` 视为已存在，转为更新语义），不产生第二条摘要。
- **顺序**：先落摘要占位（PENDING）→ 再写 0~3 条记忆 → 最后置摘要 `DISTILL_DONE`（写 `summary_json`）。这样中途崩溃留下 PENDING/FAILED 行，下轮扫描可续，不会"摘要成功但记忆没写"。
- **记忆写路径**：逐条调 `LongTermMemoryService.save(tenantId, userId, content, "DISTILL", sourceTurnId)`；返回 `REJECTED_PII/REJECTED_EMPTY` 的条目丢弃并告警（正常路径不应发生，因服务前已正则过滤），`DEGRADED` 视为成功（M2 补偿会补齐向量）；与 M2 手工 `MANUAL` 共用同一出口（见 §2.4）。

### M3-d 定时任务与多实例
- `SessionDistillationJob`：`@Scheduled(fixedDelayString="${ai.cs.distillation.scan-interval-ms:60000}")`，启动时延迟 5s 先跑一次。
- **分布式锁**：沿用 `MemoryCompensationJob` 范式——`SET NX PX`（token=UUID）获取 `aics:session:distillation:lock`（加入 `RedisKeys`），TTL=扫描间隔×2；业务处理在 try 内，finally 用 Lua 校验 token 释放（防误删他人锁）。多 Pod 只有一个实例执行扫描。
- **扫描 SQL 走索引**：候选 = `session.status=CLOSED AND (无摘要 OR 摘要.status IN (DISTILL_PENDING,DISTILL_FAILED) AND retry_count<3)`，按 `updated_at` 升序 + LIMIT 批处理（配置 `ai.cs.distillation.batch-size`）。
- **多实例语义**：session/summary/记忆全在 MySQL；锁在 Redis；无进程内共享状态；`TenantContext` 请求级 ThreadLocal 用完即清；蒸馏服务本身无状态、单例可并发。

### M3-e 配置、可观测与降级
- **新增配置**（`AiCsProperties.Distillation` + `application.yml`，全部有默认值、非 fail-fast 项）：
  `enabled=true`、`idle-timeout-ms=600000`（10 分钟）、`scan-interval-ms=60000`、
  `batch-size=20`、`max-input-tokens=8000`、`max-memories=3`、`max-retries=3`、
  重试间隔 `1000/5000/15000`（递增）。
  **复用** M2 的 ES/embedding 配置与小模型端点，不新增外部依赖；蒸馏 `enabled=false` 时任务直接跳过（与 M2 memory.enabled 语义一致）。
- **可观测**（沿用 M2 的 Micrometer + 结构化日志，不引新后端）：
  `aics.distillation.scanned / distilled / memories_written / failed / rejected_pii / retried` 计数器；
  每次蒸馏成功/失败打 INFO/WARN（含 sessionId、tenant、记忆条数、失败原因）；告警走 WARN 日志（与 M2 一致，暂不接独立告警后端）。
- **降级语义**：
  - 小模型调用失败 / JSON 解析失败 / summary PII 命中 → retry_count+1，按 1m/5m/15m 递增重试；3 次超限 `DISTILL_FAILED` + WARN，等下个窗口或人工介入。**不回滚、不造假摘要**（fail-closed）。
  - 单条 memory 写失败（`DEGRADED`）不阻断其余条目与摘要落库；M2 补偿兜底向量化。
  - 蒸馏故障**绝不影响主对话链路**（完全异步）。

## 6. 多实例语义（强制）

| 状态 | 载体 | 多 Pod 行为 |
|---|---|---|
| session 关闭标记 | MySQL `session.status/closed_at` | 共享事实源，显式关闭与扫描置位都落库 |
| session_summary | MySQL（`uk(session_id)`） | 共享，唯一键保证幂等，无重复摘要 |
| 蒸馏产物记忆 | MySQL → ES（M2 写路径） | 共享，`_id=memory_id` upsert 幂等 |
| 蒸馏扫描锁 | Redis `SET NX PX` + Lua token 释放 | 多 Pod 单执行，TTL 兜底自愈 |
| 重试计数/状态 | MySQL `session_summary.retry_count/status` | 共享，跨实例续跑不重复 |
| 蒸馏服务/任务对象 | 无状态 | 单例可并发，实例可水平扩 |

## 7. 降级与失败语义（汇总）

- **空会话**：无 SUCCEEDED turn → 产出空 summary + 0 条记忆，置 `DISTILL_DONE`（不算失败，符合 0~3 条）。
- **摘要无消费方**：M3 只落库，不注入下一会话（见 §9 D-M3-6）。
- **不碰**：SDK jar、M1/M2 既有语义、8083 知识库服务、模型网关协议（边界详见 §2.5）。

## 8. E2E 自测矩阵（M3 实现后执行，M3 自测报告出证据）

| 判据 | 方法 | 多实例 |
|---|---|---|
| 异步蒸馏产出 | 多轮对话后关闭 → 等待扫描 → 断言 `session_summary` 1 条 `DISTILL_DONE` + summary_json 非空 + 0~3 条记忆落 MySQL/ES | 7070 关 → 7071 扫到并蒸馏 |
| 重复关闭幂等 | 同会话连点关闭/重复扫描 → `SELECT count(*) FROM session_summary WHERE session_id=?` = 1；模型调用次数不增加 | 双实例并发关闭仅 1 条 |
| PII/订单号/金额排除 | 对话含手机号/订单号/金额 → 断言 summary 与记忆内容均不含；被拒条目计数+1 WARN | — |
| 失败重试语义 | 篡改小模型端点使其报错 → retry_count 递增、1m/5m/15m 间隔、3 次后 `DISTILL_FAILED` + WARN；**恢复端点后下个窗口可续** | 双实例只有一个在跑 |
| 空闲超时触发 | 配置 `idle-timeout-ms` 调小 → 对话后静置 → 断言 session 被置 CLOSED 并蒸馏 | 双实例仅一个执行 |
| 活跃会话不误关（D-M3-10） | 建会话后等待超过 idle-timeout，再发一轮对话 → 断言该 session 仍 ACTIVE（用 turn.created_at 基准，不是 session.updated_at） | — |
| 空会话蒸馏 | 新建会话不对话直接关闭 → 0 条记忆、summary 空串、`DISTILL_DONE` | — |
| 主链不受影响 | 蒸馏失败期间正常对话 → turn SUCCEEDED（异步隔离） | — |
| 蒸馏记忆可召回 | 蒸馏产出偏好 → 新会话语义提问 → 召回命中（复用 M2 召回链路） | 7070 蒸馏 → 7071 召回 |

## 9. 待用户拍板的决策点

| # | 决策 | 方案推荐 | 影响 |
|---|---|---|---|
| D-M3-1 | 蒸馏触发入口 | **空闲超时扫描为主 + 显式关闭 API 为辅**；二者都只置 CLOSED，异步任务统一消费 | 当前无任何关闭入口，必须补；纯空闲扫描覆盖"直接离开"，显式关闭让"新会话"立即生效 |
| D-M3-2 | session_summary 加列 | Flyway V3 加 `user_id/status/retry_count/last_error` + `idx_ss_status`，保留 `uk(session_id)` | 不加列无法落失败/重试语义；uk 不动保证幂等 |
| D-M3-3 | 蒸馏输入范围 | 该会话全部 SUCCEEDED turn 的问答对，超长按 `max-input-tokens` 截最近 N 轮 | 失败/中断轮次不进蒸馏，避免脏数据 |
| D-M3-4 | 蒸馏模型与输出 | 复用 `ModelGateway.callSmall`（agnes 真实模型）+ 结构化 JSON prompt + Jackson 强校验；禁本地模拟 | 商用级判据：真实模型、结构化输出、失败不造假 |
| D-M3-5 | PII 双保险 | prompt 约束 + 代码侧复用 M2 正则；memory 命中丢弃该条、summary 命中判失败 | prompt 不作唯一防线（§3.3 硬要求） |
| D-M3-6 | 摘要消费范围 | **M3 只落库不注入**；"下轮开场用摘要"列 M4/后续 | 摘要目前无消费方，强行接线会引入未验证行为 |
| D-M3-7 | 记忆写路径 | 复用 `LongTermMemoryService.save(source="DISTILL")`，不另起写入逻辑 | 单一写路径，PII/向量化/补偿全复用 M2 |
| D-M3-8 | 失败告警通道 | 沿用 Micrometer 计数器 + WARN 结构化日志，暂不接独立告警后端 | 与 M1/M2 一致，R1 不扩 observability 基建 |
| D-M3-9 | 蒸馏开关 | `ai.cs.distillation.enabled`，默认 true；关闭时任务跳过 | 便于灰度/故障隔离，与 memory.enabled 语义一致 |
| D-M3-10 | 空闲超时基准（实现期核准修正，用户已确认） | 用**该会话最新 turn 的 `created_at`**（空会话回退 `session.created_at`），**不用 `session.updated_at`** | 原方案误判 `updated_at` 随每轮更新，实测只在建会话时写入；照原假设会把"刚对话过但创建较久"的活跃会话错误蒸馏。改用 turn 时间语义才是"N 分钟无新轮次" |

## 10. 跨会话摘要注入（2026-12-12 新增，D-M3-6 从「后续项」升为本轮实现）

### 10.1 核心概念与归属（先厘清，避免和已有的两个"注入"混淆）
"跨会话摘要注入"= 新会话首轮把当前用户最近若干份**已完成蒸馏**的 `session_summary` 摘要文本注入模型上下文，
支撑"隔几天回来接着聊"的连续性体验。归属**长期记忆**消费侧（M3 产出的消费方）。

三个容易混淆的概念对比：
| 机制 | 读什么 | 跨会话？ | 归属 |
|---|---|---|---|
| `ContextRecoveryMiddleware`（4.7 短期，已做） | 同一会话 `turn` 表 user/answer 原文 | 否（同 sessionId） | 短期记忆 |
| `MemoryRecallMiddleware`（M2，已做） | 长期记忆**条目**向量召回 | 是 | 长期记忆 |
| **SessionSummaryInjectionMiddleware（本轮）** | `session_summary.summary_json` 的 **summary 字段** | 是（换 sessionId） | 长期记忆消费 |

### 10.2 触发机制与时机
- **触发方**：系统自动，每轮推理前由中间件判定；**不是**模型主动调用。
- **时机**：仅新会话**首轮**注入一次。用 Redis 去重键 `aics:memory:summary:injected:{tenant}:{user}:{sessionId}`
  （SET NX + 短 TTL）保证每会话仅一次；同会话后续轮次命中去重键直接跳过。
- **同步/异步**：同步于推理前的 `onReasoning`，但只读、无写库副作用。
- **幂等键**：上述 Redis 去重键；TTL 到期后同会话理论上可再注入一次，可接受（摘要内容稳定，重复注入无副作用）。

### 10.3 注入内容与边界
- 查 `session_summary`：`tenant_id + user_id` 匹配、`status=DISTILL_DONE`、按 `created_at/id` 倒序取最近 N 份
  （默认 3，配置 `ai.cs.memory.summary-injection-limit`）。
- **只取 JSON 里的 `summary` 字段**，绝不取 `memories` 明细——后者已走 M2 向量召回，重复注入会双份且挤占 token。
- 注入形式复用 `MemoryRecallMiddleware` 的合成 USER 消息（`name="system"`、metadata `METADATA_SYNTHETIC=true`）
  追加进 messages，位于 `<user_input>` 标签之外，不改写任何原文。
- **不做什么**：不生成摘要（那是 M3 蒸馏）、不跨会话回放原文（那是 4.7）、不写库、不做向量召回。

### 10.4 装配点（沿用"共用同语义"教训）
主 Agent `HarnessAgentRuntime` 与领域 Agent `DomainAgentRegistry` **都挂**该中间件（order=4，在
`MemoryRecallMiddleware`（order=3）之后）——此前领域 Agent 漏挂守卫/恢复已踩过两次坑，本轮一次性对齐。
去重键只依赖 `(tenant,user,sessionId)`，两种 Agent 天然共享同一去重语义。

### 10.5 失败降级与多实例
- DB 查询 / JSON 解析失败 → WARN + Micrometer counter（`aics.memory.summary.injection.failed`），本轮不注入、
  对话照常，绝不把摘要子系统故障传染主链（与 M2 召回降级同款语义）。
- 中间件无状态、只读共享 MySQL、去重键在 Redis，多 Pod 行为一致；身份从 `RuntimeContext` 复合键解析
  （同 `ToolIdentity`），查询按 tenant+user 隔离，注入不越权。

### 10.6 改动清单
- 新增：`SessionSummaryInjectionMiddleware`、`SessionSummaryQueryService`（查最近 N 份 DONE 摘要 + 解析 summary 字段）、
  `RedisKeys.summaryInjected(...)`；对应单测。
- 修改：`AiCsProperties.Memory`（+summaryInjectionLimit 等配置）、`application.yml`、
  `HarnessAgentRuntime` + `DomainAgentRegistry`（挂载中间件 order=4）、本 design / spec / tasks。
- 不碰：M3 蒸馏写路径、M2 召回链路、ES 索引、8083 知识库服务。

## 10. 改动清单（批准后才动）

- 新增：`V3__session_distillation.sql`；`SessionDistillationService` / `SessionDistillationJob` /
  `DistillationResult`（JSON DTO）/ `SessionCloseController`（显式关闭 API）；对应单测。
- 修改：`SessionSummary` 实体（补字段）、`SessionRepository`（候选查询方法）、
  `RedisKeys`（蒸馏锁键）、`AiCsProperties` + `application.yml`（蒸馏配置）、
  `index.html`（「新会话」按钮调关闭 API）、`design.md` 4.6（M3 状态）。
- 不碰：SDK jar、M1 压缩守卫语义、M2 记忆写路径/召回链路、8083 知识库服务。
- 交付顺序：用户确认本方案 → 实现 → E2E 自测 → 自测报告 → 提交 → 体验 → 合并 main。M4（§4.6 五项全量回归 + HTML 自测报告）待 M3 之后单独走。
