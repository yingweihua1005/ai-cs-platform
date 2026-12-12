## ADDED Requirements

### Requirement: 短期上下文与预算控制
系统 SHALL 按会话加载最近若干轮真实历史构建模型上下文，并对总 token 设预算上限；超预算时 MUST 用真实模型生成压缩摘要，且压缩后 token 不得高于压缩前。

#### Scenario: 多轮指代可接续
- **GIVEN** 同一会话上一轮讨论过某个订单
- **WHEN** 用户问「它现在到哪了」
- **THEN** 送往模型的上下文包含上一轮相关信息，答复能对应到该订单

#### Scenario: 压缩无收益则还原
- **GIVEN** 触发上下文压缩
- **WHEN** 摘要生成失败返回占位串，或压缩后 token ≥ 压缩前的规定比例
- **THEN** 还原压缩前上下文，本轮不重试，下一轮再评估

#### Scenario: 多实例共享会话状态
- **GIVEN** 2 个实例共享同一 Redis 与数据库
- **WHEN** 同一会话的连续两轮分别落在不同实例
- **THEN** 第二轮能读到第一轮的完整上下文与压缩状态

#### Scenario: 领域 Agent 同样受收益守卫保护
- **GIVEN** 混合路由把一轮分发到领域 Agent，该 Agent 与主 Agent 共享会话状态键空间
- **WHEN** 领域 Agent 的对话上下文增长到压缩触发阈值
- **THEN** 与主线程走同一套收益守卫（摘要非空非占位串、确实收缩、未熔断），失败或无收益时不提交并保留原上下文

### Requirement: 会话状态冷启动恢复
系统 SHALL 在 Redis 会话 AgentState 缺失或上下文为空时，从 MySQL 最近的 SUCCEEDED 轮次按时间正序重建模型上下文后注入；MUST NOT 在正常热状态轮次多做数据库查询；Redis 整体不可用时 MUST fail-closed，不得降级为无状态对话。

#### Scenario: Redis 单键丢失后冷启动恢复
- **GIVEN** 某会话 Redis AgentState 被驱逐，但 MySQL 中存在该会话最近的 SUCCEEDED 轮次
- **WHEN** 该会话发起新一轮提问
- **THEN** 系统按时间正序取最近若干轮 userMessage/answer 重建上下文并注入，模型答复能接续丢失前的话题

#### Scenario: 热状态轮次不额外查库
- **GIVEN** 某会话 Redis AgentState 存在且上下文非空
- **WHEN** 该会话发起新一轮提问
- **THEN** 不触发 MySQL 历史轮次查询，直接使用 Redis 中的会话状态

### Requirement: 会话状态空闲过期
系统 SHALL 对长期无活动的 Redis 会话 AgentState 设置应用级空闲 TTL，超期清理热状态；清理 MUST 由多实例中选出的单一执行者完成，MUST NOT 删除仍在租约持有期内的活跃会话；MySQL 历史轮次 MUST NOT 因热状态过期而丢失。

#### Scenario: 空闲会话热状态过期
- **GIVEN** 某会话 AgentState 超过配置的空闲时长未被读写，且无会话租约持有
- **WHEN** TTL 清理任务扫描到该会话
- **THEN** 仅删除 Redis 热状态及其配套索引键，MySQL turn 历史完整保留

#### Scenario: 多实例单执行者清理
- **GIVEN** 2 个实例同时运行会话状态清理任务
- **WHEN** 到达清理周期
- **THEN** 仅取得分布式锁的实例执行扫描删除，另一实例让行，不产生重复清理

#### Scenario: 活跃会话不被误删
- **GIVEN** 某会话正处于租约持有期（轮次执行中）
- **WHEN** 清理任务扫描到该会话
- **THEN** 跳过该会话，不删除其 AgentState

### Requirement: 长期记忆召回与写入
系统 SHALL 按 `tenant_id + userId` 召回有效长期记忆并注入上下文；写入 MUST 只沉淀稳定偏好/事实，排除一次性业务数据、订单号、单笔金额与 PII。

#### Scenario: 跨会话召回
- **GIVEN** 用户在先前会话中形成的稳定偏好已入库
- **WHEN** 用户开启新会话提问
- **THEN** 注入内容包含该偏好，且注入位置在用户输入标签之外

#### Scenario: 敏感信息不入库
- **GIVEN** 会话内容包含手机号与订单号
- **WHEN** 会话关闭触发记忆蒸馏
- **THEN** 生成的长期记忆条目不含这些一次性数据与 PII

### Requirement: 会话摘要异步蒸馏
系统 SHALL 在会话关闭后异步生成会话摘要并幂等落库；同一会话重复触发 MUST 不产生重复摘要。

#### Scenario: 关闭会话生成摘要
- **GIVEN** 一个含多轮对话的会话
- **WHEN** 会话关闭
- **THEN** 异步生成结构化摘要并落库，可按会话唯一键查询

#### Scenario: 重复关闭幂等
- **GIVEN** 该会话摘要已存在
- **WHEN** 再次触发关闭或蒸馏
- **THEN** 不产生第二条摘要记录，也不重复调用摘要模型
