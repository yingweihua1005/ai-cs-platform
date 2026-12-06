## ADDED Requirements

### Requirement: 长连接订阅与连接单例
系统 SHALL 以企业微信智能机器人「长连接（WebSocket）」模式接入：由本服务主动连接
`wss://openws.work.weixin.qq.com` 并发送 `aibot_subscribe`（携带 BotID 与 Secret）完成订阅；
同一 BotID 在全局 MUST 只有一条有效长连接，多实例部署下 MUST 通过分布式选主保证，
MUST NOT 出现多个实例互相踢连接导致渠道不可用。

#### Scenario: 主实例建立连接并完成订阅
- **GIVEN** BotID 与 Secret 已配置，且当前实例获得该 BotID 的连接租约
- **WHEN** 启动渠道接入组件
- **THEN** 建立到 `wss://openws.work.weixin.qq.com` 的 WebSocket 连接，发送 `aibot_subscribe`
  并收到 `errcode=0`，随后进入消息接收状态

#### Scenario: 订阅凭证错误快速失败
- **GIVEN** 配置的 Secret 与 BotID 不匹配或已失效
- **WHEN** 发送 `aibot_subscribe`
- **THEN** 记录明确的订阅失败原因并持续告警，MUST NOT 进入「假装已连接」状态，
  也不得用本地模拟消息顶替真实回调

#### Scenario: 多实例下只有主实例持连接
- **GIVEN** 2 个实例（7070 / 7071）共享同一 Redis，且配置同一 BotID
- **WHEN** 两个实例同时启动
- **THEN** 只有一个实例持有长连接；另一个实例处于待命状态，不发起连接，不产生互相踢连接

#### Scenario: 主实例故障后备实例接管
- **GIVEN** 持连接的实例进程终止或失去心跳
- **WHEN** 连接租约过期
- **THEN** 待命实例获得租约并建立新连接，渠道恢复可用；原实例若仍在运行 MUST 主动释放连接

#### Scenario: 心跳与断线重连
- **GIVEN** 长连接已建立
- **WHEN** 距上次心跳达到 30 秒
- **THEN** 发送 ping 保活；连接被服务端断开后按退避策略重连，重连成功后重新订阅

### Requirement: 入站消息解析与去重
系统 SHALL 解析 `aibot_msg_callback` 回调，把「会话类型 + 会话标识 + 发送者标识 + 文本内容」
转换为统一入站模型；群聊场景 MUST 去掉内容开头的 `@机器人` 前缀；
`body.msgid` MUST 用于去重，重复投递 MUST NOT 产生第二个轮次。

#### Scenario: 群聊 @机器人 触发轮次
- **GIVEN** 用户在群聊中 @机器人 发送文本
- **WHEN** 收到 `aibot_msg_callback`（`chattype=group`）
- **THEN** 解析出 `chatid`、发送者 `userid` 与去除 @ 前缀后的正文，创建轮次

#### Scenario: 单聊消息触发轮次
- **GIVEN** 用户在单聊中直接发送文本
- **WHEN** 收到 `aibot_msg_callback`（`chattype=single`）
- **THEN** 以 `userid` 作为会话标识创建轮次，不要求存在 `chatid`

#### Scenario: 消息去重
- **GIVEN** 渠道因重试重复投递同一 `msgid`
- **WHEN** 再次收到该消息
- **THEN** 不创建第二个轮次，也不重复推送答复

#### Scenario: 非文本消息不中断渠道
- **GIVEN** 收到 R1 未纳入范围的 `msgtype`（image / voice / file / video / mixed）
- **WHEN** 解析该消息
- **THEN** 按该会话的 `req_id` 回复一条明确的「暂不支持该消息类型」说明，
  MUST NOT 抛异常导致连接异常或用户无任何反馈

### Requirement: 渠道身份与租户映射
系统 SHALL 把「渠道 + 会话标识 + 发送者标识」映射到本地 `tenant_id + userId`，
映射状态 MUST 存共享存储以支持多实例；会话续接 MUST 依据会话标识而非连接实例。

#### Scenario: 首次接入自动建号
- **GIVEN** 某外部用户首次从渠道发消息
- **WHEN** 完成身份映射
- **THEN** 在对应租户下生成本地账号与会话，后续消息续接同一会话

#### Scenario: 跨实例身份一致
- **GIVEN** 2 个实例共享同一 Redis/数据库
- **WHEN** 同一外部用户的两条消息分别由不同实例处理
- **THEN** 映射到同一个本地用户与同一会话

#### Scenario: 群聊与单聊会话隔离
- **GIVEN** 同一用户在群聊与单聊分别发消息
- **WHEN** 分别完成映射
- **THEN** 视为两个独立会话，上下文互不串扰

### Requirement: 连接实例与执行实例解耦
系统 SHALL 把「持有长连接的实例」与「执行轮次的实例」解耦：入站消息 MUST 通过共享消息通道
分发到任意实例执行，执行产出的流式内容 MUST 能回到持连接的实例完成渠道推送；
`req_id` 与 `stream.id` 的对应关系 MUST 存共享存储，MUST NOT 只存 JVM 内存。

#### Scenario: 非连接实例执行轮次
- **GIVEN** 实例 A 持有长连接，实例 B 不持有
- **WHEN** 用户在企微发消息，轮次被分发到实例 B 执行
- **THEN** 实例 B 产出的流式内容经共享通道回到实例 A，由实例 A 按 `req_id` 推送到企微，
  用户收到完整答复

#### Scenario: 执行实例故障不影响渠道连接
- **GIVEN** 轮次执行过程中实例 B 进程终止
- **WHEN** 轮次未在预算内完成
- **THEN** 长连接保持可用，实例 A 按 `req_id` 推送兜底话术并 `finish=true` 收口，
  MUST NOT 让该会话的流永久悬挂

#### Scenario: 跨实例 req_id 恢复
- **GIVEN** 实例 A 持连接，实例 B 正在执行某轮次并已产生部分流式内容
- **WHEN** 实例 A 重启并重新建立连接
- **THEN** 从共享存储读回未完成轮次的 `req_id` 与 `stream.id`，可继续推送或按兜底收口

### Requirement: 流式回复的增量转全量与节流
系统 SHALL 把模型产出的增量 `text_delta` 累加为全量文本后再通过 `aibot_respond_msg` 推送；
`stream.id` MUST 在首次回复时生成并在同一轮次内固定复用；
推送频率 MUST 受渠道限流约束（单会话 30 条/分钟）并做合并节流；
`finish=true` MUST 在首次推送起 10 分钟内发出，发出后 MUST NOT 再更新同一 `stream.id`。

#### Scenario: 增量累加为全量推送
- **GIVEN** 模型持续产出增量文本片段
- **WHEN** 向渠道推送流式更新
- **THEN** 每次 `stream.content` 均为截至当前的完整文本，MUST NOT 直接转发增量片段

#### Scenario: 同一 stream.id 复用
- **GIVEN** 某轮次已首次回复并生成 `stream.id`
- **WHEN** 后续推送流式更新
- **THEN** 使用相同 `stream.id`，内容为更新后的全量文本

#### Scenario: 高频增量被节流合并
- **GIVEN** 模型在短时间内产出大量增量片段
- **WHEN** 到达推送窗口
- **THEN** 合并为一次全量推送，推送频率不超过渠道限流阈值，不产生限流报错

#### Scenario: 超长内容按字节上限处理
- **GIVEN** 全量文本超过渠道 20480 字节上限
- **WHEN** 推送流式更新
- **THEN** 按 UTF-8 字节安全截断并保证 `finish=true` 收口，MUST NOT 推送非法超长报文

#### Scenario: 收口后不再更新
- **GIVEN** 某轮次已推送 `finish=true`
- **WHEN** 后续仍有迟到的模型片段或补偿逻辑触发
- **THEN** MUST NOT 再对同一 `stream.id` 推送更新

#### Scenario: 十分钟看门狗
- **GIVEN** 某轮次已首次推送但因工具链耗时未自然结束
- **WHEN** 距首次推送达到渠道允许时限前的安全阈值
- **THEN** 主动推送当前全量内容并置 `finish=true`，同时把该轮次标记为超时收口

### Requirement: 终态兜底与渠道侧收口
系统 SHALL 保证每个入站轮次在渠道侧都有明确终态：成功、失败、用户中断、超时四种路径
MUST 都发出 `finish=true`（或等价的渠道侧终态），MUST NOT 留下永久悬挂的流。

#### Scenario: 模型全失效时的兜底答复
- **GIVEN** 所有模型供应商均不可用
- **WHEN** 轮次失败收口
- **THEN** 按 `req_id` 推送兜底话术并置 `finish=true`，终态记为失败且可检索

#### Scenario: 守卫拦截时给出明确话术
- **GIVEN** 入站内容被输入守卫判定为拦截
- **WHEN** 轮次以守卫终态收口
- **THEN** 按 `req_id` 推送安全话术并置 `finish=true`，不调用主模型

### Requirement: 用户反馈事件接入
系统 SHALL 解析渠道推送的反馈事件回调（`aibot_event_callback` 中的反馈类型），
把用户对某条答复的反馈与本地 `turn_id` 关联并落库，作为后续评测体系的真实数据入口。

#### Scenario: 反馈关联到轮次
- **GIVEN** 推送流式答复时设置了 `stream.feedback.id`，且该 id 与 `turn_id` 的映射已存共享存储
- **WHEN** 用户在企微对该答复做出反馈
- **THEN** 收到反馈事件并按 feedback id 反查到 `turn_id`，反馈结果落库且可按轮次检索

#### Scenario: 未知 feedback id 不得污染数据
- **GIVEN** 收到的反馈事件无法反查到任何本地轮次
- **WHEN** 处理该事件
- **THEN** 记录告警并丢弃，MUST NOT 写入无归属的反馈记录

### Requirement: 凭证缺失时 fail-fast
企微智能机器人凭证未配置时，系统 SHALL 在启动阶段明确报出缺失项；
MUST NOT 用假连接、模拟回调、固定 token 或本地假消息顶替真实渠道。

#### Scenario: BotID 或 Secret 为空
- **GIVEN** 启用企微渠道但 `bot-id` 或 `secret` 未配置
- **WHEN** 启动应用
- **THEN** 启动失败并逐项列出缺失凭证，不进入「假接入」可用状态

#### Scenario: 连接地址不可达
- **GIVEN** 渠道地址配置为不可达端点
- **WHEN** 启动并尝试建立长连接
- **THEN** 明确报错并持续重连告警，MUST NOT 静默降级成「渠道已就绪」
