## ADDED Requirements

### Requirement: SSE 流式输出
系统 SHALL 通过 `GET /api/turns/{turnId}/events` 提供 SSE 事件流，模型产出的文本 MUST 以增量事件逐段推送，并支持按事件序号续读。

#### Scenario: 逐段输出
- **GIVEN** 主模型以流式方式返回多个文本片段
- **WHEN** 客户端订阅 SSE
- **THEN** 客户端依次收到多个 `delta` 事件，每个事件带单调递增序号，拼接后等于完整答复

#### Scenario: 断线续读
- **GIVEN** 客户端已收到序号 1~5 的事件后断开
- **WHEN** 以 `after=5` 重新订阅
- **THEN** 只补发序号 6 及之后的事件，不重复已收内容

### Requirement: 事件持久化与心跳
系统 SHALL 将轮次事件持久化到数据库以支持断线续读与渠道侧补偿；SSE 连接 MUST 有心跳保活与超时终态。

#### Scenario: 心跳保活
- **GIVEN** SSE 连接空闲中
- **WHEN** 达到心跳间隔
- **THEN** 推送心跳事件且连接不关闭

#### Scenario: 超时收尾
- **GIVEN** 轮次长时间无终态事件
- **WHEN** 达到 SSE 最大等待时长
- **THEN** 连接发送明确的终态/超时事件后关闭，不无限挂起

### Requirement: 终态事件顺序
系统 SHALL 在落库诊断记录之后再发布终态事件，且 `turn_finished` MUST 是 SSE 流的最后一个业务事件。

#### Scenario: 诊断先行
- **GIVEN** 轮次执行完毕准备收口
- **WHEN** 依次执行落库与事件发布
- **THEN** 事件消费者被触发时，按 `turnId` 可查到已落库的诊断记录
