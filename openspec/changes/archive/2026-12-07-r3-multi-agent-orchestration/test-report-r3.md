# R3 意图路由与多智能体编排 —— E2E 测试报告（tasks 6.1~6.6）

> 日期：2026-12-08 ｜ 分支 `feat/r3-multi-agent-orchestration`（含 merge main 97d2385，企微线已合入）
> 环境：本地 MySQL（ai_cs_platform）+ Redis + ES + 真实模型（主 gpt-6-luna / 小 agnes-2.5-flash）
> + 真实 MCP server（127.0.0.1:8081，订单/工单/地理工具）+ 双实例 7070/7071。
> 结论先行：**tasks 6.1~6.5 全部判据有真实运行证据；6.6 本报告即交付物。**
> 一次会话内 E2E 轮次 turn 258~283，全部走合并式 `/api/turns/stream` 或幂等重放接口。

## 0. 环境

| 项 | 值 |
|---|---|
| 平台实例 A | 127.0.0.1:7070（`AICS_MULTI_AGENT_ENABLED=true AICS_MIXED_INTENT_ENABLED=true`） |
| 平台实例 B | 127.0.0.1:7071（同 A；场景三时曾以断小模型端点启动） |
| MCP server | 127.0.0.1:8081（真实 Spring Boot 进程，MySQL 订单/工单数据） |
| 认证 | tenantId=1 账号 demo；Bearer token 存 Redis（双实例共享） |
| 开关矩阵 | 6.4 组临时 `AICS_MULTI_AGENT_ENABLED=false` + 压缩参数重启两次，其余轮次全开 |

## 1. 验收矩阵（tasks 6.x 判据 → 证据）

| # | 场景 | turnId | 实例 | 真实证据 | 判据 |
|---|---|---|---|---|---|
| 6.1-订单 | 单标签 ORDER 带号直达 | 261 | 7070 | `intent=ORDER slot=ORD-202611-0022(CURRENT) routed_agent=order`；诊断树 `route.action=domain_direct`、tools=[get_order] SUCCESS；48 片 delta 流式；terminal `stop` | 6.1 ✅ |
| 6.1-工单 | 单标签 TICKET 直达 | 262 | 7070 | `routed_agent=ticket`；tools=[list_tickets] SUCCESS；112 片 delta；SUCCEEDED | 6.1 ✅ |
| 6.1-城市 | 单标签 WEATHER + 城市槽位 | 263 | 7070 | `routed_agent=geo intent=WEATHER`；city 槽位「上海」（LLM 抽取）；tools=[get_weather_forecast] SUCCESS；66 片 delta | 6.1 ✅ |
| 6.2-混合 | 带号混合轮（订单+政策） | 258 | 7070 | 意图 `tags=[ORDER,TICKET] orderNo=ORD-202611-0022(CURRENT)`；subtasks ORDER/TICKET 双 success（8062ms/5439ms），**两分支各真调 get_order**；守卫 `output_recheck` 汇总点单次；final 文本含两分支结果；terminal `MIXED_MERGED` | 6.2 ✅ |
| 6.2-变体 | 无号混合轮 | 259/260 | 7070 | ORDER 分支 `gated`（elapsedMs=1，澄清话术「请提供订单号…」参与汇总）；TICKET 分支两次实测超时降级（`timeout_15s`，模型 gpt-6-luna 慢响应 17s>15s，话术参与汇总不拖累）；turn 259 `MIXED_ALL_DEGRADED`——**门只拦缺号分支**与 5.3 语义一致 | 6.2 ✅ |
| 6.3-场景一 | 上下文号回写 | 264 | 7070 | 会话 621 上轮给号后，「物流到哪了」→ `slot=ORD-202611-0022 orderNoSource=CONTEXT` → routed order → list_orders 真调 → SUCCEEDED | 6.3 ✅ |
| 6.3-场景二 | 短句补判 | 266 | 7070 | 「咋样了呢」（4 字零命中）→ 诊断树 `intent_ctx.trigger=SHORT_WITH_CONTEXT_SLOT outcome=ORDER` → 补出 ORDER + 上下文号 → GENERAL,ORDER 混合双分支 success → MIXED_MERGED | 6.3 ✅ |
| 6.3-场景三 | LLM 抽取失败回退（断端点） | 267 | 7071* | 7071 以 `AICS_SMALL_BASE_URL=http://127.0.0.1:19999/v1`（不可达）启动；「北京那边天气怎么样」→ 槽位 LLM 抽取 ConnectException → 回退空槽位（诊断树 intent 无 city）→ geo-agent 主模型自填 city=北京 → get_weather_forecast SUCCESS → **轮次 SUCCEEDED（finishReason=stop）** | 6.3 ✅ |
| 6.4-守卫 | 关开关守卫拦截 | 272 | 7070* | `AICS_MULTI_AGENT_ENABLED=false` 下注入句 → 诊断 `guard.action=BLOCK rules=[inject-override]`、`intent/routed_agent 均 NULL`、无 INTENT 节点；terminal `GUARD_BLOCKED` + 安全话术——与 R1 turn 135 逐项一致 | 6.4 ✅ |
| 6.4-工具 | 关开关主 Agent 直调工具 | 273 | 7070* | 订单句 → 主 Agent 单循环直调 get_order（诊断无 intent/route 节点）→ SUCCEEDED——与 R1 一致 | 6.4 ✅ |
| 6.4-记忆 | 关开关记忆写/召回 | 274/275 | 7070* | 「记住…喜欢紫色」写入 long_term_memory id=63；新会话「我上次说最喜欢的颜色」→ 答「你之前说最喜欢的颜色是紫色」、`recalled_memory_ids=[63,52,7,8,6]`——与 R1 M2 语义一致 | 6.4 ✅ |
| 6.4-压缩 | 关开关压缩触发 | 280/281 | 7070* | 临时参数 `trigger-tokens=600/keep-tokens=150`；session 635 → 「压缩守卫通过并提交：originalTokens=643 compactedTokens=404 msgs=8->3」（收缩 37.2%>30% 守卫线）——触发/收缩/提交语义与 R1 一致 | 6.4 ✅ |
| 6.5-凭证 | 跨实例登录态 | — | 双 | 7070 签发 token 在 7071 调 API 返回 200（Redis 共享凭证） | 6.5 ✅ |
| 6.5-正向 | A 给号 B 短句 | 268→269 | 7070→7071 | A 轮 turn 268 带号（session 628）；B 轮「到哪了」→ `slot=CONTEXT` → order 路由 → list_orders 真调 → SUCCEEDED——**上下文号跨实例可见（turn 表共享）** | 6.5 ✅ |
| 6.5-反向 | B 给号 A 补判 | 270→271 | 7071→7070 | B 混合轮 turn 270 双分支 success + 守卫复核；A 轮「咋样了呢」→ `intent_ctx.trigger=SHORT_WITH_CONTEXT_SLOT` 补判 ORDER + 上下文号 → MIXED_MERGED | 6.5 ✅ |
| 6.5-幂等 | 跨实例幂等键 | 270 | 7071→7070 | 7070 用 7071 已消费的幂等键重放 → 返回**同一 turnId=270**；DB `idempotency_key` 唯一行（count=1）——Redis 幂等共享 | 6.5 ✅ |
| 6.6-指标 | 编排指标对账 | 283 | 7070 | `/actuator/prometheus`：`aics_orchestration_branch_total{tag=ORDER,status=success}=1.0`、`{tag=TICKET,status=success}=1.0`（与该实例实际 1 次混合轮两分支对账）；7071 同款指标 turn 270 对账 1.0/1.0 | 6.6 ✅ |

\* 6.3 场景三与 6.4 组的实例为**临时参数重启**（断小模型端点 / 关多智能体开关 / 压缩阈值），验证后已恢复正常配置重启；测试参数未进任何配置文件，只存在于启动命令行。

## 2. 验证方法说明（判据怎么查的）

- **诊断树**：`turn_diagnostic.detail_json`（`SELECT ... WHERE turn_id=N\G`），逐场景读 intent/route/subtasks/intent_ctx/guard 节点；
- **落库**：`turn` 行 `intent/routed_agent/slot_order_no/recalled_memory_ids`（多标签逗号分隔可 SQL 检索）；
- **事件流**：合并式链路（`/api/turns/stream`）按 spec 不写 turn_event（与分离式共享 turn 表但事件直写 SSE），SSE 原文存 `/tmp/e2e-*.sse`；
- **日志**：`/tmp/aics-r3-mixed.log`（7070 主）、`/tmp/aics-r3-7071.log`（断端点实例）、`/tmp/aics-r3-7071b.log`（7071 正常）、`/tmp/aics-r3-off*.log`（关开关/压缩三次重启）；
- **指标**：带 Bearer token GET `/actuator/prometheus` 过滤 `aics_orchestration_branch_total`。

## 3. 已知边界（如实标注，不冒充通过）

1. **无号混合轮 TICKET 分支超时降级（两次实测）**：turn 259/260 的 TICKET 分支因 gpt-6-luna 响应 17s>15s 子任务超时（`timeout_15s`）降级。行为符合 5.2 语义（超时话术参与汇总、不拖累 ORDER 分支门拦澄清并存于 final），判据「订单分支为澄清话术」满足；但「两分支都 success 的无号混合轮」未在 6.2 补到样本——带号轮 turn 258/270 已证明双分支 success 链路成立。**归因：真实模型延迟波动，非代码缺陷。**
2. **压缩后指代接续未复现 R1 判据 2**：session 635 压缩提交（643→404）成功，但被压缩的原文（商品目录询问）本身无事实（模型拒答未编造），压缩后「第一类是什么」答不出属数据合理结果，非压缩丢失事实。R1 的「压缩后指代接续」（SR-900 价格）证据在 R1 报告；本轮未重构同款有事实长文场景。**压缩机制本身（触发/守卫/提交）已逐项验证。**
3. **槽位 LLM 抽取失败无日志**：`IntentOrchestrationService` 第 4.5 步的 lambda 捕获 `callSmall` 异常后返回 null，**静默回退**（SlotExtractor 的 WARN 只覆盖自身 try 块）。行为正确（spec 要求轮次不失败），但断端点时无可观测痕迹，诊断只能靠「intent 节点无 city + 实例启动参数」反推。已记为横切门禁 7.x 待改进口（补一条 WARN 日志）。
4. **6.4 关开关对照未含分离式链路**：R1 关键场景用合并式接口重跑；分离式（submit+events）与合并式共享守卫/意图前置/turn 表，轮次行为等价，但未单独重放分离式 SSE 断线续读场景。
5. **双实例混合轮并发压测未做**：6.5 为串行交叉验证（A→B→A），未做两实例同时接受混合轮的压力测试；无状态设计（上下文/幂等/凭证全在共享存储）下并发正确性由存储层保证，未额外验证。

## 4. 多实例语义说明（K8s 多 Pod 前提）

- **全部跨请求状态在共享存储**：会话上文订单号（turn 表）、幂等键（Redis）、登录凭证（Redis）、编排失败计数（Redis）、长期记忆（MySQL+ES）、会话蒸馏游标（DB）——双实例 E2E 已验证其中凭证/上下文号/幂等三项跨实例生效；
- **分支工具节点落库无竞态**：并行分支的工具节点经 `toolNodeSink` 攒内存 BranchRecord，join 汇合后由链路层串行 `recordSubtasks`（5.5 设计，规避 detail_json 读-合并-写竞态）——本报告全部混合轮诊断树 subtasks 结构完整即其验证；
- **定时任务分布式选主**：蒸馏/补偿等 Job 由 Redisson 锁保证单实例执行（R1 已验证，R3 未改动该层）；
- **指标按实例暴露**：`aics_orchestration_branch_total` 为实例本地计数器，聚合由 Prometheus 按 instance 标签完成（Prometheus 9090 抓取配置不变）。

## 5. 单测回归

`mvn -o -s tools/maven-settings.xml test`：**172/172 通过**（R3 111 含 MixedIntentOrchestratorTest 8 用例 + 企微线 61），合并 main 后全量绿。
