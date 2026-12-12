# Design: §4.2 压缩收益守卫（技术实现方案）

> 状态：**待确认**。按流程：需求 → 方案 → 用户确认 → 开发 → E2E 自测 → 报告。**未确认不写码**。
> 需求来源：`tasks.md` 4.2 原始判据（快照 → 压缩 → 收益守卫还原）；`design-context-memory.md` D1（SDK 配置化替代三明治中间件）。
> 调研日期：2026-12-06。SDK 版本：agentscope-harness 2.0.4（源码核验，见 §6 证据）。

## 1. 为什么需要这个方案（对 D1 的修正）

D1 当时判断「SDK 内置等价物：压缩无收益 → 显式报错不静默」，把 4.2 的原始判据
「收益守卫还原」降级掉。经源码核验 + 主流调研，**这个前提不成立**：

- SDK 常规压缩路径：摘要空串 → `(Summary unavailable)` 占位串（`ConversationCompactor.java:375`）
  照常提交；**既不还原、也不报错**。这正是主流框架已修复的反模式
  （LangChain ≤1.3.13 的 `"Error generating summary"` 占位串）。
- SDK 的显式报错只在**爆窗应急压缩**路径（`HarnessAgent.java:1093`），触发条件与「压缩无收益」无关。
- SDK 没有「摘要不比原文短」「摘要被截断」「连续失败熔断」判定。

主流成熟做法（LangChain SummarizationMiddleware / OpenAI Agents SDK / Google ADK /
Anthropic Messages API / Claude Code）的一致共识：**摘要是有副作用的写操作，失败/无收益就不提交
状态变更——保留原上下文、告警、下轮重试，绝不伪造摘要**。

**本方案修正 D1**：保留「SDK `CompactionConfig` 配置化触发」这一成果，但在其外面补一层
**自研收益守卫**，把「失败/无收益不提交 + 保留原文」的语义加回来。D1 的其他结论不受影响。

## 2. 概念模型

```
每轮推理前（onReasoning）
   │
   ├─ SDK 默认压缩路径：disableCompaction() 关闭 ← 本方案改装配
   │
   └─ GuardedCompactionMiddleware（自研，实现 HarnessRuntimeMiddleware）
        1. 快照：记 originalTokenCount = token(input.messages 去掉 system)
        2. 调 SDK ConversationCompactor.compactIfNeeded(...)
           ├─ 返回 Optional.empty() → 未触发/安全 cutoff=0 → 直接 next(input)（原上下文不动）
           ├─ 抛异常 → onErrorResume → 不提交 + 告警 + 失败计数+1 → next(input)
           └─ 返回 compacted → 进入 3. 守卫校验
        3. 三道守卫（全部通过才提交）：
           G1 摘要非空：找到 name=__compaction_summary__ 的消息，提取 <summary> 正文
                        非 blank、且不是 SDK 占位串 "(Summary unavailable)"
           G2 确实收缩：compactedTokenCount < originalTokenCount × (1 - MIN_SHRINK_RATIO)
                        默认 MIN_SHRINK_RATIO=0.30（对应原判据「压缩后 ≥ 原 70% 则还原」）
           G3 无熔断：该 session 连续失败次数 < 3（Claude Code 生产数据确定的熔断阈值）
        4. 提交：通过 → applyToContext（clear + addAll compacted）+ 成功清零失败计数
           不通过 → **不调用 applyToContext**（原上下文完整保留）+ WARN 指标 + 失败计数+1
        5. next(通过 ? 新 messages : 原 input)
```

**关键**：SDK 的 `applyToContext` 是「提交点」。守卫拦住它，就等于本次压缩未发生——
这是与主流「不提交状态变更」等价的实现，不需要 fork SDK、不需要还原快照（原文从未被改）。

## 3. 可行性与接入点（源码核验事实）

| 事项 | 源码事实 | 结论 |
|---|---|---|
| 关闭 SDK 默认压缩 | `HarnessAgent.Builder.disableCompaction()`（L1880） | ✅ 可关 |
| 注册自定义中间件 | `Builder.middleware(MiddlewareBase)`（L1600），`HarnessRuntimeMiddleware extends MiddlewareBase`；`onReasoning` 钩子在推理前 | ✅ 可注册 |
| 复用 SDK 压缩器 | `ConversationCompactor` public 类 + public 构造（L60/L70），`compactIfNeeded` public（L92） | ✅ 可复用，不重写压缩逻辑 |
| 复用 SDK memory flush | `MemoryFlushManager` public 类 + public 构造（`memory/MemoryFlushManager.java:53/95`） | ✅ 可复用 |
| 识别摘要消息 | `ConversationCompactor.SUMMARY_MSG_NAME = "__compaction_summary__"` public（L65）；摘要正文包在 `<summary>...</summary>` 内（L454-473） | ✅ 可校验 |
| 提交点 | SDK 默认中间件 L132 `applyToContext` → `state.contextMutable().clear()+addAll`（L220-233） | ✅ 守卫拦此处即可 |

### 3.1 接入方式调整：保留 SDK 应急兜底（方案 B，实现路径优化）

源码核验发现 `disableCompaction()` 有隐藏代价：`HarnessAgent.java:2600-2609` 中，`compactionHook`
只在 `!disableCompaction` 时创建；而 overflow 应急恢复 `recoverFromOverflow`（L1047-1063）
以 `compactionHook != null` 为前提，关掉后爆窗直接抛 `"no compaction configured"`。
即方案 A（完全 `disableCompaction`）会**失去 SDK 的应急压缩兜底**。

主流框架（Claude Code / LangChain）在常规压缩之外都保留一层「爆窗强压」兜底，故改为方案 B：

- **SDK 侧**保留 `compaction(config)` 但传「常规永不触发」配置：
  `triggerMessages = Integer.MAX_VALUE`、`triggerTokens = Integer.MAX_VALUE`
  （`shouldCompact` L219-232 两个阈值都不可达 → 常规压缩恒不触发）。
  目的仅是让 `compactionHook != null`，从而保留 `forceCompactAndRetry`（L1065+）
  的应急兜底——它用硬编码 `CompactionConfig.builder().triggerMessages(1).build()`，
  **不受我们传入配置影响**，爆窗时仍强制压缩。
- **守卫侧** `GuardedCompactionMiddleware.order() = 4`（SDK 默认中间件 order=1），
  位于洋葱链外层、先于 SDK hook 执行；用真实 32k/8k 配置独占常规压缩路径。
  全链执行序：冷启动恢复(5) → **本守卫(4)** → 长期记忆召回(3) → 摘要注入(2) → SDK 兜底 hook(1)。
  SDK 语义是 order 越大越先执行（见 design-context-memory.md §7.2.1，2026-12-12 修复 6 核对并重排）。
- **为何不能简单叠加**：若 SDK 也用真实配置，守卫拒绝提交后（原消息 token 仍高），
  内层 SDK 中间件会看到同一份高 token 消息再压一次，绕过守卫。给 SDK 传「永不触发」
  配置后，SDK hook 常规路径恒 `Optional.empty()` → 直接 `next`，不存在二次压缩。

此调整不改变 §2 三道守卫语义、§5 E2E 矩阵，只是装配层优化；已获用户批准（2026-12-06）。

## 4. 改动清单

### 4.1 新增 `GuardedCompactionMiddleware`（`com.ai.agent.memory`）

实现 `HarnessRuntimeMiddleware.onReasoning`，结构对齐 SDK 默认中间件（L76-149），差异仅在提交前插守卫。
依赖注入：`WorkspaceManager`（从现有 workspace 配置获取）、`Model`（压缩模型，主模型）、
`CompactionConfig`、`RedisFailureCounter`（失败计数/熔断）。

伪代码边界（实现时严格按此，不扩大范围）：

```java
return compactor.compactIfNeeded(rc, conversation, effectiveConfig, agentId, sessionId)
    .map(opt -> opt.map(compacted -> guard(originalTokens, compacted, rc) ? compacted : null))
    .onErrorResume(e -> { warn + counters.increment(sessionKey); return Mono.just(Optional.empty()); })
    .flatMapMany(compacted -> {
        if (compacted == null || compacted.isEmpty()) return next.apply(input);   // 不提交
        applyToContext(state, compacted);                                        // 唯一提交点
        counters.reset(sessionKey);
        return next.apply(withNewMessages(input, compacted));
    });
```

### 4.2 新增 `CompactionFailureCounter`（失败计数/熔断，Redis 共享）

- key：`aics:agent:compaction:fail:{tenant}:{userId}:{sessionId}`，value=连续失败次数，TTL=24h；
- 每次失败 `INCR`（原子），成功 `DEL`；次数 ≥3 → 本会话**暂停自动压缩**直到 TTL 过期或人工干预；
- **多实例语义**：Redis 共享计数，7070 失败 1 次 + 7071 失败 1 次 = 计数 2（跨实例一致），
  绝不用 JVM 进程内 `AtomicInteger`（用户全局规则）；
- 熔断触发时记 WARN + 指标 `compaction_circuit_open_total`，对话本身照常继续（不阻断主链）。

### 4.3 装配改造（`HarnessAgentRuntime.java`）

- `.compaction(neverTriggerConfig)` 给 SDK 一个「常规永不触发」配置（triggerMessages/token 均
  设 `Integer.MAX_VALUE`），仅保留 `compactionHook` 供应急兜底（见 §3.1）；**不用 `disableCompaction()`**；
- `.middleware(new GuardedCompactionMiddleware(wsManagerRef, compactionModel, realConfig, counter))`
  注册守卫中间件（`order()=4`，在 SDK hook 外层先执行，独占真实 32k/8k 常规压缩）；
  `WorkspaceManager` 通过 `agent.getWorkspaceManager()` 在 build 后延迟注入（构造期拿不到）；
- `AiCsProperties.Compaction` 新增 `minShrinkRatio`（默认 0.30）、`maxConsecutiveFailures`（默认 3）、
  `failureTtlHours`（默认 24）；`application.yml` 同步，启动日志打印绑定值（自证参数生效）。

### 4.4 观测

- 指标：`compaction_guard_reject_total{reason=empty|placeholder|no_shrink|circuit}`、
  `compaction_success_total`、`compaction_failure_total`、`compaction_circuit_open_total`；
- 日志：每次守卫拒绝打 WARN（含 sessionId、originalTokens、compactedTokens、原因）；
- 现有 `AgentTraceMiddleware` 的 PRE/POST_REASONING 链路不变。

### 4.5 明确不做（范围边界）

- 不 fork SDK、不改 SDK jar；
- 不改 memory flush / offload / 摘要 prompt（继续复用 SDK）；
- 不动 M2 长期记忆链路；
- 不引入新存储（Redis 现有实例）。

## 5. E2E 自测矩阵（实现后执行，报告在 M4 汇总）

| 判据 | 方法 | 预期 | 多实例 |
|---|---|---|---|
| 触发与收缩（回归 M1） | 临时 triggerMessages=2 / keepTokens=500 真实压缩会话 23 | 39→9 条、指代接续正确 | 7070 写 → 7071 接管 |
| G1 摘要空占位 | 摘要 prompt 注入使模型返回空串（测试专用配置） | **不提交**，原上下文完整、指标+1 | 计数跨实例一致 |
| G2 无收益还原 | 构造摘要长于原文的测试输入 / MIN_SHRINK_RATIO=0.99 | **不提交**，原上下文完整、指标+1 | 同上 |
| G3 熔断 | 连续 3 次失败 | 第 4 轮不再尝试压缩、对话照常、指标 circuit_open | 7070 失败2次→7071 第3次开闸 |
| 成功后清零 | 失败 2 次后成功压缩 1 次 | 计数归零，下次正常压缩 | 跨实例 |
| 正常路径无回归 | 生产配置 32k/8k 冒烟 | 压缩正常、回答正常 | — |
| 异常路径不静默 | embed/模型调用抛错 | WARN 指标、不提交、对话照常完成 | — |

注入失败场景的方式：测试专用 `GuardedCompactionMiddleware` 子类覆盖校验输入（依赖可替换接口），
**不修改生产代码行为**；E2E 结束后恢复生产配置。

## 6. 调研证据（主流框架，2026-12-06）

- LangChain `SummarizationMiddleware`：重试 3 次后异常上抛、消息原封不动；≤1.3.13 的
  `"Error generating summary"` 占位串已被修复（PR #39268）；
- OpenAI Agents SDK `OpenAIResponsesCompactionSession`：替换失败 rollback 前一份历史，恢复也失败才抛；
- Google ADK Java 1.16：摘要 finish_reason/空文本校验，不通过则本次不压缩；Rust：摘要不比原文短就不采用；
- Anthropic Messages API compaction-on-demand：`stop_reason≠end_turn` → 200 空内容，调用方不带摘要继续；
- Claude Code：`MAX_CONSECUTIVE_AUTOCOMPACT_FAILURES=3` 熔断（来源为反编译/生产事故分析，非官方承诺数值）。

## 7. 决策与遗留

- 本方案若批准：4.2 判据恢复为「触发生效 + 收缩/指代接续 + **失败/无收益不提交并保留原文**」，
  与原始规格一致，D1 中「SDK 已等价」的表述以本方案修正；
- 遗留：摘要质量（语义层面）不在本方案范围，仍由 E2E 指代接续验证兜底；
- 后续：M4 统一勾选 4.2，并输出含上述 7 项证据的自测报告。
