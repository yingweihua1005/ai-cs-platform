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

#### Scenario: 冷恢复只使用经守卫允许的历史
- **GIVEN** 某会话同时包含通过、净化和拦截的轮次，Redis 热状态缺失
- **WHEN** 新轮次恢复会话
- **THEN** 恢复只使用持久化的经守卫放行或净化的提问与最终答复，拦截及来源未确认的原文不得进入上下文；系统提示保持首位，恢复消息写入本轮状态供下轮使用

#### Scenario: 混合轮后可以接续已经展示的汇总
- **GIVEN** 主会话已有热状态，混合分支在各自独立状态中执行
- **WHEN** 混合轮最终答复完成输出审核并成功落库
- **THEN** 主会话状态在当前租约保护下追加审核通过的用户提问和实际展示的答复；下一轮无论在哪个实例执行都可以读取它们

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

### Requirement: 长期记忆合规删除
系统 SHALL 提供当前用户长期记忆的单条删除与全量清空能力；身份 MUST 只从 `TenantContext` 取，请求参数不得携带 tenant/user。删除 MUST 以 MySQL 事实源置 `DELETED` 软删状态为权威动作、随后删 ES 派生文档、并写 append-only 审计（who/when/which/scope，不存记忆正文）。对已删除内容 MUST 以 `tenant+user+内容哈希` tombstone 阻止后续写入路径（含 M3 蒸馏）原样复活；补偿任务 MUST NOT 把已删除条目重新 upsert 回 ES；召回注入 MUST NOT 命中已删除条目。

#### Scenario: 单条删除后不可见且不可召回
- **GIVEN** 某条长期记忆存在且此前可被召回
- **WHEN** 当前用户删除该条
- **THEN** 该行 status 置 DELETED、列表不再返回该条、后续 kNN 召回不再命中它，且写入一条 scope=SINGLE 的审计记录

#### Scenario: 全清只清记忆条目不碰会话摘要
- **GIVEN** 当前用户有多条长期记忆与多份 session_summary 摘要
- **WHEN** 用户执行全量清空
- **THEN** 全部长期记忆置 DELETED 且 ES 文档被删、写入一条 scope=ALL 的审计记录，session_summary 摘要保持不变

#### Scenario: 已删除内容不被蒸馏复活
- **GIVEN** 用户曾删除内容为「我偏好藏青色」的记忆，tombstone 已记录其内容哈希
- **WHEN** 后续会话蒸馏或模型再次调用 memory_save 写入内容完全相同的记忆
- **THEN** 写入被 tombstone 拦截并返回拒写结果，MySQL 不新增 ACTIVE 行，ES 不出现该文档

#### Scenario: 跨租户删除被拒
- **GIVEN** 某条记忆属于租户 A 的用户
- **WHEN** 租户 B 的用户按 id 请求删除该条
- **THEN** 返回 404（不泄漏资源存在性），不修改任何数据，不产生审计记录

#### Scenario: 删除后补偿不再回写 ES
- **GIVEN** 一条记忆已置 DELETED，但其 embedding_status 仍为 PENDING
- **WHEN** 向量化补偿任务扫描到该行
- **THEN** 补偿扫描 SQL 过滤掉 DELETED 行，不会把它重新 upsert 回 ES

### Requirement: 跨会话会话摘要注入
系统 SHALL 在新会话首轮把当前用户最近若干份已完成蒸馏的 `session_summary` 摘要拼接注入模型上下文，作为跨会话连续性的增强；只取摘要文本、MUST NOT 注入 `memories` 明细（避免与 M2 条目召回双份）。注入 MUST 复用 synthetic USER 消息且位于 `<user_input>` 标签之外；MUST 用 Redis 去重键保证每会话仅注入一次；DB/JSON 失败 MUST 降级为本轮不注入、对话照常，不得把摘要子系统故障传染给主链路。

#### Scenario: 新会话开场注入最近摘要
- **GIVEN** 当前用户已有 3 份 status=DISTILL_DONE 的历史会话摘要
- **WHEN** 用户开启新会话并在首轮提问
- **THEN** 注入段包含这 3 份摘要文本，位于 `<user_input>` 标签之外，且不含 memories 明细

#### Scenario: 同一会话只注入一次
- **GIVEN** 某会话首轮已注入过历史摘要
- **WHEN** 同一会话后续轮次继续提问
- **THEN** 不再重复注入摘要段（Redis 去重键命中即跳过），但 M2 每轮条目召回不受影响

#### Scenario: 摘要查询或解析失败降级
- **GIVEN** 查询 session_summary 的 DB 不可用，或 summary_json 解析失败
- **WHEN** 用户在新会话首轮提问
- **THEN** 本轮不注入摘要、对话照常完成，记录 WARN 与可观测计数，不抛异常打断主链

#### Scenario: 主 Agent 与领域 Agent 行为一致
- **GIVEN** 首轮被路由到领域 Agent
- **WHEN** 该轮执行摘要注入
- **THEN** 与主 Agent 使用同一中间件与同一去重键语义，注入行为一致

#### Scenario: 摘要注入不越权
- **GIVEN** 当前用户 A 与另一用户 B 各有历史摘要
- **WHEN** 用户 A 开启新会话
- **THEN** 注入段只含用户 A 的摘要，不含用户 B 的任何摘要内容
