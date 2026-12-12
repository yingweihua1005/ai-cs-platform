# 短期记忆 order 修复 + 冷启动恢复 E2E 自测报告

> 执行日期：2026-12-12　|　SDK：agentscope-core/harness 2.0.4　|　分支：feat/r1-context-memory
> 对应方案：`design-context-memory.md` §7.2.1（order 语义订正）、`design-4.2-guard.md`（守卫 order=4）
> 报告口径：如实区分「端到端验证 / 单元测试 / 未验证」。以下证据均为本机真实运行产物，非模拟数据。

## 1. 本轮修了什么（三个叠加的真实缺陷）

上午补齐的「冷启动恢复」能力在代码层存在三层缺陷，单测全部通过但真实链路从未生效。本轮逐一修复并端到端验证：

| # | 缺陷 | 根因 | 修法 |
|---|---|---|---|
| 1 | 四个中间件 order 语义与设计意图写反 | 误以为 order 越小越先执行；SDK 实际 `order 越大越外层越先执行` | 恢复 1→5、守卫 2→4、召回 3、摘要 4→2；同步 3 处 Javadoc + 2 处装配注释 |
| 2 | 冷启动判定永远不成立 | SDK 在进入中间件链**之前**就把本轮 user 消息写进 state.context，"context 非空即热状态" 恒为真 | 改为 `needsRecovery()`：context 中除本轮输入外无历史才判冷启动 |
| 3 | 即使判为冷启动也查不到数据 | 恢复查询跑在 Reactor 线程（实测 `boundedElastic-2`），Web 过滤器的 `TenantContext` ThreadLocal 不跨线程传播；MyBatis-Plus `TenantLineInnerInterceptor.getTenantId()` 读该 ThreadLocal → 租户条件异常 → `dbTurns=0`（直查 SQL 有 7 条） | 查询期间显式 `TenantContext.set(tenantId, userId)`，`finally` 恢复旧值（非盲目 clear），避免线程池身份泄漏 |
| 4 | 恢复历史无体积上限 | 只有条数上限 `recovery-turn-limit=10`，无 token 上限，长答复可单轮撑爆窗口 | 新增 `recovery-max-tokens`（留空回落 `compaction.keep-tokens`）；按轮分组、从最新往旧累加、超预算整轮丢弃、问答对不劈开 |

## 2. E2E 判据与结果

环境：本地 MySQL + Redis + 真实模型 + MCP stub(8081) + **三个** Spring Boot 实例（7070/7071/7072）共享存储。
临时配置：`trigger-tokens=1500 / keep-tokens=400 / trigger-messages=4 / recovery-turn-limit=10`，
预算判据分别用 `recovery-max-tokens=3000/500/100/1`。**测后已停所有实例、清理测试数据；配置只经启动参数临时覆盖，源码生产配置未改动。**

| # | 判据 | 方法 | 结果 | 证据等级 |
|---|---|---|---|---|
| A | 冷启动恢复生效 + 历史受守卫保护 | session 1356 造 4 轮长历史 → 删 Redis 热状态 → 7070 发问「订单号是什么」 | ✅ `dbTurns=8 / restoredMsgs=16`，守卫 `originalTokens=451→1181` 并压缩提交 `msgs=18->2`；模型答出 `ORD-2026-8899`（来自 MySQL 历史） | **端到端** |
| A′ | 恢复指标计数 | 判据 A 后查 prometheus | ✅ `aics_context_recovered_total=1`、`aics_compaction_submitted_total=1` | **端到端** |
| B1 | token 预算整轮裁剪 | 预算=100，冷启动（历史 10 轮） | ✅ `droppedMsgs=14 keptMsgs=6`（保留最近 3 轮整问答对）；模型仍答对订单号 | **端到端** |
| B2 | 预算极小时整批放弃 | 预算=1，冷启动 | ✅ `droppedMsgs=20 keptMsgs=0`，完全不注入；模型如实答「没有你的订单信息」；`aics_context_recovery_truncated_total=1` | **端到端** |
| C | 跨实例冷启动恢复 | 7070 造历史 → 删 Redis → **7071** 冷启动问「收货地址和收货人」 | ✅ 7071 从 MySQL 恢复 20 条消息，答出「杭州市西湖区文三路 100 号 / 王女士」 | **端到端** |
| D | order 语义（真实 SDK 链路） | 单测用 SDK 真实 `MiddlewareChain` + 复刻 `sort(comparingInt(order).reversed())` | ✅ 执行序 `recovery→compaction→recall→summary→model` | **单元测试** |
| E | ThreadLocal 身份建立与清理 | 单测用 Mockito Answer 在 repository 调用瞬间采样 `TenantContext.currentTenantId()` | ✅ 查询时 tenant=1、返回后 `current()==null`（不泄漏） | **单元测试** |
| F | 全量回归 | `mvn test` | ✅ **256/256 通过** | **单元测试** |

### 关键日志原文（真实产物）

```
# 判据 A：修复前 dbTurns=0 / recovered=0；修复后：
"message":"[E2E-DIAG] dbTurns=8 rebuiltMsgs=16 afterBudget=16 dropped=0"
"message":"会话状态冷启动恢复完成：session=1356 tenant=1 restoredMsgs=16 droppedMsgs=0"
"message":"压缩守卫通过并提交：session=1356 originalTokens=1181 compactedTokens=... msgs=18->2"

# 判据 B1 / B2：
"message":"冷启动恢复受 token 预算裁剪：session=1356 tenant=1 droppedMsgs=14 keptMsgs=6"
"message":"冷启动恢复受 token 预算裁剪：session=1356 tenant=1 droppedMsgs=20 keptMsgs=0"

# 判据 C：
"message":"会话状态冷启动恢复完成：session=1356 tenant=1 restoredMsgs=20 droppedMsgs=0"
```

> 注：`[E2E-DIAG]` 为临时诊断日志，验证完成后已从源码删除；上述原文取自删除前的真实运行日志 `/tmp/e2e-7070e.log` 等。

## 3. 未验证项（如实标注）

- **生产配置下的真实冷启动**：本轮压缩判据用临时低阈值（1500/400）触发，生产配置 32k/8k 下的长历史场景未单独跑（但恢复与压缩逻辑与阈值无关，已用真实模型验证链路成立）。
- **Redis 真驱逐 / 多 Pod 网络分区**：本次用 `redis-cli del` 模拟键驱逐、双实例共享同一 Redis，未模拟 Redis 整体宕机或跨机房分区；fail-closed 语义依赖上层会话锁（既有能力，本轮未改动）。
- **领域 Agent 的冷启动**：本轮判据均在主 Agent（session 1356）上跑；`DomainAgentRegistry` 挂了同款中间件，但领域 Agent 的冷启动 E2E 未单独验证。

## 4. 清理状态

- 实例 7070 / 7071 / 7072 / MCP stub(8081) 全部停止。
- E2E 会话 1354/1355/1356 及其 turn、Redis 热状态键全部删除（真实企微用户会话 1365-1371 未触碰）。
- 源码生产配置未改动（低阈值仅经启动参数传入）；临时诊断日志已删除。
- 全量单测 256/256；`openspec validate --all --strict` / `render-docs --check` 见文末门禁记录。

## 5. 门禁

- `mvn -o -s tools/maven-settings.xml test`：256 tests, 0 failures, 0 errors。
- `openspec validate --all --strict`：见任务记录。
- `python3 tools/render-docs.py --check`：见任务记录。
