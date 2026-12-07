# §4.2 压缩收益守卫自测报告

> 执行日期：2026-12-06　|　SDK：agentscope-harness 2.0.4　|　分支：feat/r1-context-memory
> 对应方案：`design-4.2-guard.md`（方案 B：保留 SDK 应急兜底 + 自研守卫独占常规压缩）
> 报告口径：如实区分「端到端验证 / 单测验证 / 未验证」，证据均为本机真实运行产物，非模拟数据。

## 1. 本次交付了什么

对 4.2 判据的实现从「D1 用 SDK 配置化替代」升级为「SDK 配置化触发 + 自研收益守卫」：

| 项 | 实现 | 文件 |
|---|---|---|
| 守卫中间件 | `GuardedCompactionMiddleware`（`order()=2`，复用 SDK `ConversationCompactor`，提交点前三道守卫） | `src/main/java/com/ai/agent/memory/GuardedCompactionMiddleware.java` |
| 失败计数/熔断 | `CompactionFailureCounter`（Redis INCR/DEL/TTL，跨实例共享） | `src/main/java/com/ai/agent/memory/CompactionFailureCounter.java` |
| 装配 | SDK 侧传「常规永不触发」config（保应急兜底）；守卫用真实 32k/8k config | `HarnessAgentRuntime.java` |
| 配置 | `min-shrink-ratio=0.3` / `max-consecutive-failures=3` / `failure-ttl-hours=24` | `AiCsProperties.java` + `application.yml` |
| 单测 | 6 项守卫判定单测 | `src/test/java/com/ai/agent/memory/GuardedCompactionMiddlewareTest.java` |

**三道守卫**：G1 摘要非空且非 SDK 占位串；G2 压后 token < 原 ×(1−0.30)；G3 该会话连续失败 < 3（Redis）。
任一不过 → **不调用 applyToContext**，原上下文从未被改（无需快照还原），WARN + 失败计数 +1，下轮重试。

## 2. E2E 判据与结果

环境：本地 MySQL + Redis + 真实模型（主 gpt-6-luna / 小 agnes-2.5-flash）+ 两个 Spring Boot 实例（7070 / 7071）。
为可控触发压缩，测试期用临时配置（trigger-messages=4 / keep-tokens=500 或 200 / trigger-tokens=600）；
**测试结束后已恢复生产配置 32k/8k 并重新启动验证**。

| # | 判据 | 方法 | 结果 | 证据等级 |
|---|---|---|---|---|
| 1 | 触发与收缩（M1 回归） | session 28 三条长消息，trigger-tokens=600/keep=150 | ✅ `758→412 token / 9→3 条`，收缩 45.6% > 30% | **端到端** |
| 2 | 压缩后指代接续 | 上述压缩后问「商用旗舰型号/家用主打型号及价格」 | ✅ 答出 `SR-900 / 12000 元`、`SR-200 / 1500 元`（均来自被压缩的历史） | **端到端** |
| 3 | G2 无收益拒绝 | session 26/27：短历史压缩后反而变长或收缩不足 | ✅ `526→679`、`634→541`、`480→355(26%<30%)` 全部拒绝、原文保留 | **端到端** |
| 4 | G3 连续失败熔断 | session 26 连续 3 次被拒 | ✅ 第 4 轮起「压缩熔断中(3>=3)，跳过本轮压缩」，对话 SUCCEEDED | **端到端** |
| 5 | 跨实例共享计数 | 7070 累积计数=3 后，7071 对同 session 发一轮 | ✅ 7071 日志读到「连续失败 3>=3」并熔断，对话照常成功 | **端到端** |
| 6 | 成功后清零 | session 28 第 2 次压缩成功后，第 3 次失败计数从 1 重新起 | ✅ 计数归零得到验证（否则第 3 次应为 2） | **端到端** |
| 7 | 生产配置冒烟 | 恢复 32k/8k/0.3 后 session 25 单轮对话 | ✅ SUCCEEDED，守卫不误伤常规路径 | **端到端** |
| 8 | G1 空摘要/占位串拒绝 | 单测喂入 `(Summary unavailable)` / `(Summarization failed:...)` / 空串 / 缺摘要 | ✅ 6 项全过（含 G2 无收益、放行对照） | **单元测试** |

### 关键日志原文（真实产物）

```
# 判据1/6：真实压缩放行 + 成功后清零
"message":"压缩守卫通过并提交：session=28 originalTokens=758 compactedTokens=412 msgs=9->3"

# 判据3：无收益拒绝
"message":"压缩守卫拒绝提交（保留原上下文）：session=26 reason=no_shrink originalTokens=526 compactedTokens=679 consecutiveFailures=1"
"message":"压缩守卫拒绝提交（保留原上下文）：session=28 reason=no_shrink originalTokens=634 compactedTokens=541 consecutiveFailures=1"

# 判据4/5：熔断 + 跨实例（7071 日志同样命中）
"message":"压缩熔断中（连续失败 3 >= 3），跳过本轮压缩：tenant=1 user=1 session=26"

# 判据7：装配自证（生产配置）
"message":"HarnessAgent 装配完成：... compaction=trigger32000tk/keep8000tk/triggerMsgs=null guard=minShrink0.3/maxFail3/ttl24h"
```

## 3. 未验证 / 已知边界（如实标注）

| 项 | 状态 | 说明 |
|---|---|---|
| G1 的**真实 E2E**触发 | ❌ 未做 | 需摘要模型真实返回空串/失败，正常端点不可控；已用 6 项单测直接验证判定分支（等价输入），生产行为不变 |
| 爆窗应急压缩兜底（`forceCompactAndRetry`） | ⚠️ 仅源码核实 | 方案 B 保留 `compactionHook != null` 即保留此路径；爆窗需超长上下文自然触发，本次未构造。源码确认其用硬编码 `triggerMessages=1`，不受我们传入的「永不触发」config 影响 |
| 可观测指标（MeterRegistry 计数器） | ⚠️ 部分 | 当前以结构化 WARN/INFO 日志落地（含 reason/session/token 数/失败次数），**未接入独立 metrics 后端**。方案 §4.4 的 `compaction_guard_reject_total` 等为日志语义等价，未做 Prometheus 暴露 |
| 摘要语义质量 | 不在范围 | 由判据 2 指代接续 E2E 兜底验证 |

## 4. 构建与测试

```
mvn -o clean compile              → BUILD SUCCESS
mvn -o test                        → Tests run: 9, Failures: 0, Errors: 0, Skipped: 0
  ├─ GuardedCompactionMiddlewareTest  6/6
  └─ ArchConventionsTest              3/3
openspec validate --all --strict   → 1 passed, 0 failed（见提交前复核）
```

## 5. 结论

4.2 判据在「触发生效 + 收缩/指代接续 + 失败无收益不提交并保留原文 + 多实例共享熔断」意义上**已达成并端到端验证**。
D1 中「SDK 已等价」的表述由 `design-4.2-guard.md` 修正为本方案。任务清单 4.2 复选框已勾。

遗留（不属 4.2 判据、不影响勾选）：G1 真实 E2E 触发、应急兜底真实触发、独立 metrics 暴露——已在 §3 如实标注，
后续 M4 全量回归时可补 strong 覆盖。生产环境已恢复 32k/8k/0.3，测试期失败计数已清理。
