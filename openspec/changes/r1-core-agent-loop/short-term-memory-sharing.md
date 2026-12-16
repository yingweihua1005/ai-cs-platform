# 短期记忆是怎么实现的？

**ai-cs-platform　/　Java 工程分享　·　约 25 分钟**　　AgentScope Java 2.0.4

第一轮，用户说「我想把订单 A17 的安装时间改到周日」。下一轮，用户只问「那它原来约的是哪天？」。这次请求落到了另一台服务器。**它从哪里知道“它”指的是 A17？**

```svg
<svg viewBox="0 0 800 159" xmlns="http://www.w3.org/2000/svg" role="img" aria-label="第一轮写入共享快照，第二轮从另一台实例读取" font-family="inherit" text-anchor="middle">
<defs><marker id="intro" markerWidth="8" markerHeight="8" refX="7" refY="4" orient="auto"><path d="M0 0L8 4L0 8Z" fill="#69828e"/></marker></defs>
<rect x="4" y="40" width="218" height="72" rx="11" fill="#e6effe"/>
<text x="113" y="69" fill="#245692" font-size="19" font-weight="700">实例 A · 第一轮</text>
<text x="113" y="95" fill="#245692" font-size="16" font-weight="500">用户提到订单 A17</text>
<rect x="291" y="40" width="218" height="72" rx="11" fill="#e0f6ef"/>
<text x="400" y="69" fill="#096953" font-size="19" font-weight="700">Redis · 会话快照</text>
<text x="400" y="95" fill="#096953" font-size="16" font-weight="500">保留第一轮的问答</text>
<rect x="578" y="40" width="218" height="72" rx="11" fill="#e6effe"/>
<text x="687" y="69" fill="#245692" font-size="19" font-weight="700">实例 B · 第二轮</text>
<text x="687" y="95" fill="#245692" font-size="16" font-weight="500">知道“它”指的是 A17</text>
<path d="M222 76H286" fill="none" stroke="#69828e" stroke-width="2" marker-end="url(#intro)"/>
<path d="M509 76H573" fill="none" stroke="#69828e" stroke-width="2" marker-end="url(#intro)"/>
<text x="255" y="60" fill="#466372" font-size="16" font-weight="500">写入</text>
<text x="543" y="60" fill="#466372" font-size="16" font-weight="500">读取</text>
<text x="400" y="144" fill="#466372" font-size="16" font-weight="500">同一租户、同一用户、同一会话  →  同一份短期记忆</text>
</svg>
```

先让大家猜一下，如果第一轮没提到原预约日期，助手能直接回答吗？历史可以帮它找到订单号，日期仍要以可信的订单信息为准。下面沿着这一次追问读代码。A17 是讲解用的代号。

## 01　消息存在哪儿

**把三个问题分开。** 用户过去说了什么，下一轮能接着用什么，这次实际发给模型什么，分别看不同的数据。

| 要回答的问题 | 看哪个对象 | 里面有什么 |
|---|---|---|
| 这轮实际记录了什么？ | MySQL 的 `turn` | 轮次状态、提问、经守卫允许的模型输入和最终答复等。冷恢复只使用符合条件的部分 |
| 下一轮拿什么继续？ | Redis 的 `AgentState.context` | 当前会话的消息列表。压缩成功后，较早部分变成一条摘要，后面接近期消息 |
| 模型此刻看见什么？ | 本次推理的 `ReasoningInput` | 系统提示、当前对话、按需追加的记忆提示，以及单独传入的工具定义 |

### 同一个 Key，如何认出摘要？

看一次成功压缩后的会话。下面是便于阅读的逻辑结构，花括号代表待替换的标识。示意省略 SDK 的内容块、元数据和消息包装。为了说明边界，假设已经谈过 A17，又确认了期望时段。

```text
aics:agent:session:{tenantId}:{userId}/{sessionId}:agent_state

context[0]  USER       name = "__compaction_summary__"
            较早对话提到订单 A17，用户想改约安装时间。
context[1]  USER       周日下午可以吗？
context[2]  ASSISTANT  我先确认一下可选时段。
```

摘要是一条由 SDK 生成的消息。它也使用 `USER` 角色，所以不能只看角色，更不能把所有第一条消息都当成摘要。`GuardedCompactionMiddleware.guard` 按 `ConversationCompactor.SUMMARY_MSG_NAME` 寻找它。短对话还没压缩时，列表中可以完全没有摘要。

> **一个 Key 的准确含义**　摘要与近期消息在同一个会话快照中。Redis 还单独维护版本、索引、租约和压缩失败计数。MySQL 的 `turn` 也不会因为这次压缩被删掉。

### 和 agent-learning 对照着看

| 项目 | 滚动摘要 | 近期原文 | 快照丢失后 |
|---|---|---|---|
| ai-cs-platform | Redis 快照中的标记消息 | 同一快照后面的消息 | 从 MySQL 恢复近期合格问答，旧滚动摘要不自动重建 |
| agent-learning | MySQL 的 `agent_conversation.memory_summary`，另存覆盖游标 | Redis 快照 | 读摘要，再恢复游标之后的近期问答 |

在本项目中，MySQL 的 `session_summary` 有另一个用途。会话关闭后异步生成的摘要，可在新会话开场时按需注入。它没有记录当前会话压缩到哪一条，不能代替丢失的滚动摘要。

## 02　追问如何找到历史

合并式入口 `POST /api/turns/stream` 由 `TurnChatServiceImpl.executeBound` 执行。分离式入口 `POST /api/turns` 经 `TurnServiceImpl.executeTurn` 执行。两个入口都能接续同一会话。以下只跟踪通过输入守卫、路由到主 Agent 的普通轮次。

```svg
<svg viewBox="0 0 800 286" xmlns="http://www.w3.org/2000/svg" role="img" aria-label="一次追问从入口到模型，再到下一轮" font-family="inherit" text-anchor="middle">
<defs><marker id="path" markerWidth="8" markerHeight="8" refX="7" refY="4" orient="auto"><path d="M0 0L8 4L0 8Z" fill="#69828e"/></marker></defs>
<rect x="4" y="9" width="218" height="72" rx="11" fill="#e6effe"/>
<text x="113" y="38" fill="#245692" font-size="19" font-weight="700">① 接收追问</text>
<text x="113" y="64" fill="#245692" font-size="16" font-weight="500">输入守卫放行</text>
<rect x="291" y="9" width="218" height="72" rx="11" fill="#e6effe"/>
<text x="400" y="38" fill="#245692" font-size="19" font-weight="700">② 确定会话</text>
<text x="400" y="64" fill="#245692" font-size="16" font-weight="500">构建 RuntimeContext</text>
<rect x="578" y="9" width="218" height="72" rx="11" fill="#e0f6ef"/>
<text x="687" y="38" fill="#096953" font-size="19" font-weight="700">③ 读取快照</text>
<text x="687" y="64" fill="#096953" font-size="16" font-weight="500">SDK 加入这次提问</text>
<path d="M222 45H286" fill="none" stroke="#69828e" stroke-width="2" marker-end="url(#path)"/>
<path d="M509 45H573" fill="none" stroke="#69828e" stroke-width="2" marker-end="url(#path)"/>
<path d="M687 81V169" fill="none" stroke="#69828e" stroke-width="2" marker-end="url(#path)"/>
<text x="743" y="133" fill="#466372" font-size="16" font-weight="500">进入推理</text>
<rect x="578" y="174" width="218" height="72" rx="11" fill="#fff1d9"/>
<text x="687" y="203" fill="#95540e" font-size="19" font-weight="700">④ 组装上下文</text>
<text x="687" y="229" fill="#95540e" font-size="16" font-weight="500">恢复、压缩、注入、准入</text>
<rect x="291" y="174" width="218" height="72" rx="11" fill="#143448"/>
<text x="400" y="203" fill="#ffffff" font-size="19" font-weight="700">⑤ 模型推理</text>
<text x="400" y="229" fill="#ffffff" font-size="16" font-weight="500">必要时调用工具再推理</text>
<rect x="4" y="174" width="218" height="72" rx="11" fill="#e0f6ef"/>
<text x="113" y="203" fill="#096953" font-size="19" font-weight="700">⑥ 保存会话快照</text>
<text x="113" y="229" fill="#096953" font-size="16" font-weight="500">校验租约和版本</text>
<path d="M578 210H514" fill="none" stroke="#69828e" stroke-width="2" marker-end="url(#path)"/>
<path d="M291 210H227" fill="none" stroke="#69828e" stroke-width="2" marker-end="url(#path)"/>
<path d="M113 174V126H603V85" fill="none" stroke="#69828e" stroke-width="2" marker-end="url(#path)"/>
<text x="325" y="115" fill="#466372" font-size="16" font-weight="500">下一轮用相同会话标识读取</text>
<text x="400" y="276" fill="#466372" font-size="16" font-weight="500">图中只跟踪会话状态。业务轮次另有 MySQL 落库流程。</text>
</svg>
```

### 关键代码 · 为什么只传一句话就够了？

看 `HarnessAgentRuntime.streamAgent`。下面摘取同一方法的几行，省略采集、取消和异常处理。

```java
String userKey = tenantId + ":" + userId;
RuntimeContext ctx = RuntimeContext.builder()
        .userId(userKey)
        .sessionId(sessionKey)
        .build();
// ……
Msg userMsg = new UserMessage(UserInputTag.wrap(userText == null ? "" : userText));
Flux<AgentEvent> events = target.streamEvents(userMsg, ctx);
```

`userKey` 把租户与用户组合起来，`sessionKey` 再选中这个用户的某一次对话。SDK 根据这两个值到已装配的 `RedisAgentStateStore` 读取状态。实例 B 拿到同一组标识，就能续上实例 A 写入的消息。`turnId` 区分每一次提问，不用于划分会话。

**现场提问**　如果改成 `streamEvents(userMsg)` 呢？单参重载会丢掉上述业务会话身份，存在不同用户复用默认会话的风险。把同一用户换会话、同一用户编号换租户，都应该作为隔离测试。

### 按实际执行顺序读中间件

`order()` 较大的先进入。先按下表找断点，再看构建器注册位置。一次工具调用后可能再次推理，这组检查也可能再次执行。

| 顺序 | 类名或组件 | 观察点 |
|---|---|---|
| 6 | `LeaseFencedStateStore` | 检查租约，把本轮写入许可绑定到 SDK 当前状态对象 |
| 5 | `ContextRecoveryMiddleware` | 除本轮问题外还有历史吗？没有才走恢复 |
| 4 | `GuardedCompactionMiddleware` | 先分离首条系统提示，对会话消息做常规压缩判断 |
| 3 | `MemoryRecallMiddleware` | 按需追加跨会话长期记忆提示 |
| 2 | `SessionSummaryInjectionMiddleware` | 按需追加先前已关闭会话的摘要，按会话去重 |
| 1 | SDK 压缩钩子 | 常规阈值设为极大值，保留上下文溢出的应急处理能力 |
| 0 | `InputTokenBudgetMiddleware` | 启用后，对所有消息和工具定义估算总量，超限拒绝调用 |

第 3、2 步向本次推理的消息副本追加提示。它们在常规压缩之后运行，新注入的内容不会被这一轮的常规摘要改写。排查模型输入时应看第 0 步，单看 Redis 会漏掉这些信息。

## 03　快照没了怎么恢复

假设 A17 的第一轮已成功落库。过了一段时间，Redis 中这个会话的状态键被清理了，用户又问「那它原来约的是哪天？」。

```svg
<svg viewBox="0 0 800 363" xmlns="http://www.w3.org/2000/svg" role="img" aria-label="热状态直接使用，缺失时有界恢复，最终合流" font-family="inherit" text-anchor="middle">
<defs><marker id="cold" markerWidth="8" markerHeight="8" refX="7" refY="4" orient="auto"><path d="M0 0L8 4L0 8Z" fill="#69828e"/></marker></defs>
<rect x="225" y="5" width="350" height="72" rx="11" fill="#143448"/>
<text x="400" y="34" fill="#ffffff" font-size="19" font-weight="700">除当前提问外，还有历史吗？</text>
<text x="400" y="60" fill="#ffffff" font-size="16" font-weight="500">仅讨论 Redis 服务可用的情况</text>
<path d="M400 77V98H189V137" fill="none" stroke="#69828e" stroke-width="2" marker-end="url(#cold)"/>
<path d="M400 77V98H611V137" fill="none" stroke="#69828e" stroke-width="2" marker-end="url(#cold)"/>
<text x="143" y="125" fill="#466372" font-size="16" font-weight="500">有</text>
<text x="670" y="125" fill="#466372" font-size="16" font-weight="500">没有</text>
<rect x="8" y="142" width="362" height="72" rx="11" fill="#e0f6ef"/>
<text x="189" y="171" fill="#096953" font-size="19" font-weight="700">热状态 · 沿用 Redis 消息</text>
<text x="189" y="197" fill="#096953" font-size="16" font-weight="500">跳过本次历史恢复查询</text>
<rect x="430" y="142" width="362" height="72" rx="11" fill="#e6effe"/>
<text x="611" y="171" fill="#245692" font-size="19" font-weight="700">冷启动 · 查 MySQL 的 turn</text>
<text x="611" y="197" fill="#245692" font-size="16" font-weight="500">最近成功轮次 → 过滤 → 整轮裁剪</text>
<path d="M189 214V242H400V269" fill="none" stroke="#69828e" stroke-width="2" marker-end="url(#cold)"/>
<path d="M611 214V242H400V269" fill="none" stroke="#69828e" stroke-width="2" marker-end="url(#cold)"/>
<rect x="176" y="274" width="448" height="72" rx="11" fill="#fff1d9"/>
<text x="400" y="303" fill="#95540e" font-size="19" font-weight="700">继续检查压缩条件</text>
<text x="400" y="329" fill="#95540e" font-size="16" font-weight="500">若没有合格历史，只带当前提问继续</text>
</svg>
```

### 陷阱一 · 列表非空，仍然可能没有历史

SDK 在执行中间件前，已经把这次提问加入了上下文。因此只判断 `context.isEmpty()` 会漏掉真实的冷启动。`ContextRecoveryMiddleware.needsRecovery` 还检查列表是否只有一条 `USER`。这条判断依赖当前入口每次传一条用户消息的约定。

```java
// 已排除 state 或 context 缺失的情况
return state.getContext().isEmpty() || (state.getContext().size() == 1
        && state.getContext().getFirst().getRole() == MsgRole.USER);
```

### 陷阱二 · 不能把数据库里所有问题直接塞回去

1. `TurnRepository.findRecentSucceeded` 按租户、会话和成功状态过滤，只取模型输入已记录的行。按创建时间和 ID 倒序取最近最多 10 轮，再翻转为时间正序。
2. `rebuildTurnMessages` 读取 `modelUserMessage` 和 `answer`，跳过缺少有效输入或答复的轮次。用户提问重新经过 `UserInputTag.wrap` 包装，避免绕过之前的守卫结果。
3. `applyTokenBudget` 从最新一轮向前累加，整轮保留，遇到放不下的轮次就停。恢复预算未指定时沿用 `keep-tokens`，当前为 8,000。连最近一整轮都放不下时，恢复结果为空。
4. 历史插到系统提示之后、当前提问之前。同时写入 SDK 原有的状态对象，供保存后下一轮接续。只改本轮输入，会出现「这轮想起来，下轮又忘了」。

```java
merged.addAll(historyIndex, history);          // 让本次推理看见
if (state != null) {
    state.contextMutable().addAll(0, history); // 让后续轮次接得上
}
```

**算一遍**　假设三轮从旧到新各占 4,000、3,000、2,000 token。恢复预算 8,000。先装最新的 2,000 和 3,000，再加最早一轮会达到 9,000，因此只保留后两轮，并按 3,000 → 2,000 的顺序还给模型。这里没有调用摘要模型。

> **恢复的边界**　如果 A17 只出现在很早的对话里，既不在最近的合格轮次里，也没有其他可信来源，模型就可能不知道订单号。恢复路径没有自动回放 SDK 归档或重建旧滚动摘要。

## 04　长对话如何变短

**裁剪决定哪些消息原样保留，摘要负责提炼较早的消息。** 冷恢复可以只裁剪。热会话常规压缩会先选出保留区，再用模型概括前面的内容。

```svg
<svg viewBox="0 0 800 354" xmlns="http://www.w3.org/2000/svg" role="img" aria-label="两次压缩中摘要覆盖范围向前推进，近期原文单独保留" font-family="inherit" text-anchor="middle">
<defs><marker id="roll" markerWidth="8" markerHeight="8" refX="7" refY="4" orient="auto"><path d="M0 0L8 4L0 8Z" fill="#69828e"/></marker></defs>
<rect x="5" y="6" width="468" height="72" rx="11" fill="#e6effe"/>
<text x="239" y="35" fill="#245692" font-size="19" font-weight="700">较早对话 · 第 1 至 6 轮</text>
<text x="239" y="61" fill="#245692" font-size="16" font-weight="500">提炼关键信息，例如订单 A17 和改约意图</text>
<rect x="498" y="6" width="297" height="72" rx="11" fill="#e0f6ef"/>
<text x="646.5" y="35" fill="#096953" font-size="19" font-weight="700">近期原文 · 第 7 至 8 轮</text>
<text x="646.5" y="61" fill="#096953" font-size="16" font-weight="500">先保留这两轮</text>
<path d="M171 78V140" fill="none" stroke="#69828e" stroke-width="2" marker-end="url(#roll)"/>
<path d="M643 78V107H430V140" fill="none" stroke="#69828e" stroke-width="2" marker-end="url(#roll)"/>
<text x="293" y="114" fill="#466372" font-size="16" font-weight="500">第一次压缩</text>
<rect x="5" y="145" width="253" height="72" rx="11" fill="#fff1d9"/>
<text x="131.5" y="174" fill="#95540e" font-size="19" font-weight="700">摘要 · 第 1 至 6 轮</text>
<text x="131.5" y="200" fill="#95540e" font-size="16" font-weight="500">已有摘要</text>
<rect x="273" y="145" width="253" height="72" rx="11" fill="#e6effe"/>
<text x="399.5" y="174" fill="#245692" font-size="19" font-weight="700">原文 · 第 7 至 8 轮</text>
<text x="399.5" y="200" fill="#245692" font-size="16" font-weight="500">这次进入待压缩区</text>
<rect x="541" y="145" width="254" height="72" rx="11" fill="#e0f6ef"/>
<text x="668" y="174" fill="#096953" font-size="19" font-weight="700">新增 · 第 9 至 10 轮</text>
<text x="668" y="200" fill="#096953" font-size="16" font-weight="500">新的近期原文</text>
<path d="M132 217V279" fill="none" stroke="#69828e" stroke-width="2" marker-end="url(#roll)"/>
<path d="M400 217V279" fill="none" stroke="#69828e" stroke-width="2" marker-end="url(#roll)"/>
<path d="M668 217V279" fill="none" stroke="#69828e" stroke-width="2" marker-end="url(#roll)"/>
<text x="263" y="253" fill="#466372" font-size="16" font-weight="500">合并生成新摘要</text>
<text x="733" y="253" fill="#466372" font-size="16" font-weight="500">原样保留</text>
<rect x="5" y="280" width="521" height="72" rx="11" fill="#fff1d9"/>
<text x="265.5" y="309" fill="#95540e" font-size="19" font-weight="700">滚动摘要 · 第 1 至 8 轮</text>
<text x="265.5" y="335" fill="#95540e" font-size="16" font-weight="500">替换旧摘要及本次压缩的第 7 至 8 轮</text>
<rect x="541" y="280" width="254" height="72" rx="11" fill="#e0f6ef"/>
<text x="668" y="309" fill="#096953" font-size="19" font-weight="700">原文 · 第 9 至 10 轮</text>
<text x="668" y="335" fill="#096953" font-size="16" font-weight="500">继续保留细节</text>
</svg>
```

图中按轮次示意。实际分界取决于消息和 token 数，近期原文不参加同一次的前段摘要。下一次压缩时，先前摘要与刚滑出保留区的原文一起成为新的摘要输入。旧摘要漏掉的细节，后一次压缩通常无法凭空补回。

### 什么时候真的会调用摘要模型？

- **先看是否暂停。** 本会话连续失败已经达到 3 次，守卫直接跳过常规压缩。否则分离首条系统提示，把对话部分交给 SDK。
- **再看触发条件。** `GuardedCompactionFactory.guardConfig` 设置 32,000 token 和 8,000 token 的保留目标。消息条数配置为空时，工厂不覆盖 SDK 2.0.4 的默认值 50。按当前构建路径，处理后的消息达到 50 条或估算达到 32,000 token，就进入分界计算。50 条消息和 50 轮问答是两回事。
- **找到安全切点。** SDK 从尾部选取原文，尽量控制在 8,000 token 内，至少保留一条，并避免拆开关联的工具调用和返回结果。没有可压缩前段时，直接跳过。例如 50 条短消息总计只有 5,000 token，仍能全部放入保留区。
- **生成候选结果。** SDK 尝试在远程工作区归档消息，归档失败也可能继续。主 Agent 的守卫使用主模型概括前段，构建「一条摘要 + 保留区」。此时还没有替换会话状态。

在 `GuardedCompactionFactory.guardConfig` 里，跟踪这个条件就能解释为什么条数配置留空时仍要看 SDK 默认值。

```java
CompactionConfig.Builder builder = CompactionConfig.builder()
        .triggerTokens(cc.getTriggerTokens())
        .keepTokens(cc.getKeepTokens());
if (cc.getTriggerMessages() != null) {
    builder.triggerMessages(cc.getTriggerMessages());
}
return builder.build();
```

> **读源码时留意**　`application.yml` 的注释把条数留空理解为只按 token 触发。核对时要跟到 `CompactionConfig.Builder` 的默认值及 `ConversationCompactor.shouldCompact` 的两个条件。这里按仓库依赖和默认配置讲解，具体环境还可能覆盖配置。

### 候选结果通过检查，才替换原列表

`guard` 先排除缺少标记、正文为空或包含失败占位串的摘要，再计算压缩后的总量。通过后才执行以下代码。

```java
List<Msg> ctxList = state.contextMutable();
ctxList.clear();
ctxList.addAll(compacted);
```

这三行改的是本轮使用的状态对象。中间件还会重新拼回系统提示，交给下游推理。真正把快照保存到 Redis，要经过第 06 节的租约和版本检查。

## 05　压缩效果怎么判断

假设摘要格式有效，且未熔断。看两个数字就能判断这一关能否通过。**压缩后总量必须严格小于原来的 70%**，刚好等于 70% 也会被拒绝。计算时要把摘要和保留的原文一起算进去。

### 现场演示 · 改变候选结果的大小

下面的计算只演示收益判断。前三个案例来自仓库已有测试报告，最后一行用于讲清边界。演示不发送请求，也不会修改 Redis。

| 压缩前 | 压缩后 | 守卫决定 | 后续观察 |
|---|---|---|---|
| 758 | 412 | 通过 | 9 条变为 3 条，追问型号和价格成功 |
| 634 | 541 | 拒绝 | 虽然变短，节省幅度仍不够，继续使用原文 |
| 654 | 455 | 通过 | 低阈值回归中丢失型号和价格，追问失败 |
| 1000 | 700 | 拒绝 | 恰好在边界上，改成 699 再试 |

---

### 为什么通过检查，模型仍可能答错？

`test-report-m4.md` 记录了一次真实反例。把触发和保留阈值临时调为 600 和 150 后，654 token 被压到 455，节省约 30.4%。摘要却漏掉了型号和价格。**守卫检查了格式和体积，无法保证事实完整。** 这个结果说明要测事实保留率，不能据此推断默认配置下的失败概率。

压缩调用异常或候选不合格时，守卫保留原上下文，记录失败，不在这次判断里循环重试。连续失败 3 次后暂停常规压缩，计数存 Redis，默认过期时间 24 小时，成功提交会清零。跳过压缩后仍须经过后面的输入检查。

### 三个预算分别管什么？

| 配置项（前缀 `ai.cs.`） | 仓库设置 | 超出时会发生什么 |
|---|---|---|
| `context.recovery-max-tokens` | 未指定时沿用 8,000 | 从 MySQL 恢复时舍弃装不下的整轮 |
| `compaction.trigger-tokens` 与 `keep-tokens` | 32,000 / 8,000 | 评估是否把旧消息压成摘要，近期消息尽量原样保留 |
| `token.max-input-tokens` | 默认留空，未启用 | 配置正值后，消息与工具定义的合计估算超限就拒绝本次模型调用 |

8,000 只约束近期保留区。即使近期消息正好占 8,000，加上摘要、系统提示、工具定义等，实际请求也会更大。每日额度又属于另一层计量。

## 06　两台实例怎么安全写回

共享 Redis 解决了跨实例读取。写入时还有另一个问题。假设实例 A 调模型太久，失去了会话租约，实例 B 已接管并写入新回答。A 随后才返回，能否把旧上下文覆盖回去？

```svg
<svg viewBox="0 0 800 253" xmlns="http://www.w3.org/2000/svg" role="img" aria-label="A 失去租约后，即使更晚返回也不能覆盖 B 的新状态" font-family="inherit" text-anchor="middle">
<defs><marker id="lease" markerWidth="8" markerHeight="8" refX="7" refY="4" orient="auto"><path d="M0 0L8 4L0 8Z" fill="#69828e"/></marker></defs>
<text x="43" y="30" fill="#466372" font-size="16" font-weight="700">时间</text>
<path d="M43 45V242" fill="none" stroke="#69828e" stroke-width="2" marker-end="url(#lease)"/>
<rect x="80" y="7" width="311" height="72" rx="11" fill="#e6effe"/>
<text x="235.5" y="36" fill="#245692" font-size="19" font-weight="700">实例 A · 先开始</text>
<text x="235.5" y="62" fill="#245692" font-size="16" font-weight="500">拿到租约，读到版本 7</text>
<path d="M144 79V165" fill="none" stroke="#69828e" stroke-width="2" marker-end="url(#lease)"/>
<text x="257" y="129" fill="#466372" font-size="16" font-weight="500">执行过久，丢失租约</text>
<rect x="424" y="89" width="368" height="72" rx="11" fill="#e0f6ef"/>
<text x="608" y="118" fill="#096953" font-size="19" font-weight="700">实例 B · 接管并成功保存</text>
<text x="608" y="144" fill="#096953" font-size="16" font-weight="500">持新令牌，版本 7 更新到 8</text>
<rect x="80" y="170" width="311" height="72" rx="11" fill="#fbe6e1"/>
<text x="235.5" y="199" fill="#a4362d" font-size="19" font-weight="700">实例 A · 迟到的写入</text>
<text x="235.5" y="225" fill="#a4362d" font-size="16" font-weight="500">旧令牌无效，拒绝保存</text>
<path d="M608 161V191" fill="none" stroke="#69828e" stroke-width="2" marker-end="url(#lease)"/>
<text x="608" y="218" fill="#096953" font-size="19" font-weight="700">Redis 仍保留 B 的版本 8</text>
</svg>
```

`SessionLease` 控制同一会话当前由谁执行，并在执行期间续租。`LeaseFencedStateStore.ProtectedStore.saveIfVersion` 负责最后一次把关。对于业务会话快照，它把两个问题放在同一个 Redis Lua 脚本里检查。

1. **租约令牌还匹配吗？** 即使状态版本尚未变化，已失去执行权的实例也不能写入。
2. **版本还是读取时的版本吗？** 即使令牌有效，也不能用旧副本覆盖更新的状态。

校验失败抛出 `SESSION_BUSY`，不会强行覆盖新快照。这里的原子性只覆盖脚本里的 Redis 操作。MySQL 轮次终态与 Redis 快照有各自的写入路径，排障时要分别核对。

### 多久不用，状态会被清理？

`AgentStateTtlJob` 默认每 300 秒尝试扫描，多个实例只由拿到分布式锁的一个执行。快照空闲达到清理条件（默认 48 小时）时，再检查会话是否有租约，跳过仍在处理的会话。清理范围包括状态、版本和索引项。MySQL 历史保留，下一轮可走冷恢复。这里的 48 小时和压缩失败计数的 24 小时是两套时钟。

### 扩展 · 多个 Agent 并行回答时怎么办？

普通主 Agent 与领域 Agent 使用同一套会话存储和压缩守卫。混合路由并行时，各分支用独立会话键，避免多个分支争写主列表。最终答复通过审核并成功落库后，`appendToHotSession` 向已有的主会话热状态追加通过审核的提问和用户实际看到的汇总。下一轮追问需要的是这份汇总。

## 07　现场如何看代码

**建议用同一会话连续问两次。** 第一次给出测试代号 A17，第二次只问「刚才提到的订单代号是什么？」。在隔离的开发环境用调试器观察下列变量，不把完整会话、真实订单或凭证打印到日志。源码路径相对于 `src/main/java/com/ai/`。

| 断点顺序 | 文件与方法 | 请团队先预测，再观察 |
|---|---|---|
| 1 | `agent/HarnessAgentRuntime.java` · `streamAgent` | 第二轮的 `userKey`、`sessionKey` 与第一轮相同，`turnId` 不同 |
| 2 | `agent/memory/ContextRecoveryMiddleware.java` · `needsRecovery` | 第一轮可能只有当前 USER，正常第二轮已有前一次问答。观察是否进入 `findRecentSucceeded` |
| 3 | `agent/memory/GuardedCompactionMiddleware.java` · `onReasoning` | 两次简短问答通常不触发压缩。比较 `conversation` 与 `input.messages()` 中的系统提示 |
| 4 | `agent/memory/InputTokenBudgetMiddleware.java` · `onReasoning` | 在方法入口查看 `input.messages()` 和 `input.tools()`，确认追问之前有 A17 的来源 |
| 5 | `agent/memory/LeaseFencedStateStore.java` · `saveIfVersion` | 观察业务会话的版本比较结果。下一轮再检查历史是否保留 |

### 三组对照，比只看回复更有用

- **换会话。** 同一用户开启新会话。新会话不应读到旧 `AgentState`。如果仍能说出相关信息，分别检查长期记忆召回与跨会话摘要，避免误判成串会话。
- **换实例。** 同一会话的两轮分别落在 A、B。比较会话键、版本和模型调用前的消息顺序。只看回答正确，无法证明用了哪条记忆路径。
- **看丢失后的下一轮。** 在已有冷恢复测试中，确认恢复结果同时进入本轮输入和状态。再看另一实例的后续追问，验证恢复的历史被保留下来。

### 出现异常，先查哪一层？

| 现象 | 首先检查 | 预期行为 |
|---|---|---|
| 追问突然接不上 | `aics.context.recovered`、`aics.context.recovery.truncated` | 看是否发生恢复、是否因预算舍弃历史。恢复查询异常会告警，本次恢复不追加历史 |
| Redis 整体不可用 | 会话租约与提交错误 | 关键共享存储不可用时拒绝服务，不能按单个快照缺失处理 |
| 会话很长却不压缩 | `aics.compaction.rejected` 的 `cause`、`aics.compaction.circuit_open`、`aics.compaction.exception` | 区分未触发、无安全切点、摘要无效、收益不足与失败暂停 |
| 压缩成功仍答错 | `aics.compaction.submitted` 和压缩前后关键事实 | 检查摘要有无遗漏、保留区是否太小。计数器无法证明语义正确 |
| 模型没有收到请求 | `aics.token.input.rejected` | 查看最终输入上限是否启用，检查消息和工具定义各自占用 |

表中为 Micrometer 注册名。它们是聚合指标，定位单轮问题还要结合脱敏日志和轮次追踪。恢复查询运行在线程池中，`ContextRecoveryMiddleware` 会临时设置租户身份并在 `finally` 恢复或清理。如果数据库明明有行，恢复查询却为空，先核对租户条件和已审核输入字段。

## 08　验证依据与讨论

**代码基线**　ai-cs-platform · `6f4206f` · 2026-12-13。讲解范围对应 `context-memory` 规格与任务 4.1、4.2、4.6、4.7、4.8、4.8a。项目参数见 `src/main/resources/application.yml`。报告相对路径从 `openspec/changes/r1-core-agent-loop/` 开始。

| 验证范围 | 可以复查的依据 |
|---|---|
| 本次局部核验 | `ContextRecoveryMiddlewareTest`、`GuardedCompactionMiddlewareTest`、`InputTokenBudgetMiddlewareTest`、`ArchConventionsTest`，共 28 项通过。未重新执行线上依赖或双实例端到端测试 |
| 既有真实压缩记录 | `test-report-4.2.md` 记录了成功、拒绝和连续失败。`test-report-m4.md` 保留了低阈值下遗漏明细的反例 |
| 既有双实例记录 | `test-report-codex-review-findings.md` 覆盖快照丢失后恢复、接管后旧写入被拒、混合汇总后的普通追问 |
| SDK 源码核对 | `agentscope-harness` 2.0.4 中的 `CompactionConfig`、`ConversationCompactor` 和 `MemoryFlushManager`。默认条数结论来自源码，未做 50 条临界值的模型实测 |

### 留给团队的三个问题

1. Redis 里只有一条 USER 消息，能断定当前会话有历史吗？
2. 50 条短消息总计 5,000 token，会生成新摘要吗？
3. 删掉当前会话的 Redis 快照后，能否从 `session_summary` 精确重建滚动摘要？

### 参考答案

1. 不能。SDK 可能刚把当前提问加入列表，需要检查是否还有历史。
2. 按默认配置会进入分界判断。全部消息都能放进 8,000 token 的保留区，切点为零，本次跳过。
3. 不能。两类摘要的生成时机和用途不同。当前恢复路径读取 `turn` 里的近期合格问答。

> **回到 A17**　要解释助手为什么知道订单号，先找到这轮推理输入里 A17 的来源，再追查它来自近期原文、滚动摘要、冷恢复还是另一次召回。这样才能判断短期记忆是否真的生效。
