# intent-routing Specification

## Purpose
TBD - created by archiving change r3-multi-agent-orchestration. Update Purpose after archive.
## Requirements
### Requirement: 多标签意图识别

系统 SHALL 在每轮输入守卫通过之后、进入任何模型或 Agent 执行之前，同步完成多标签意图识别；
识别结果 SHALL 是有序标签列表（零命中时为单个 GENERAL），并作为路由与编排的唯一依据。

#### Scenario: 单意图问题命中规则

- WHEN 用户输入"我的订单 ORD-202611-0014 到哪了"
- THEN 识别结果为 `["ORDER"]` 且不含其他标签
- AND 轮次落库 `intent` 列值为 `ORDER`

#### Scenario: 混合意图多标签

- WHEN 用户输入"我订单到哪了？顺便问下退货政策是什么"
- THEN 识别结果同时包含 `ORDER` 与 `GENERAL` 两个标签
- AND 落库 `intent` 列值为逗号分隔的多标签

#### Scenario: 零命中归 GENERAL

- WHEN 用户输入与任何规则关键词不匹配且不依赖上文（如"你好"）
- THEN 识别结果为 `["GENERAL"]` 且不触发上下文补判

### Requirement: 规则优先与小模型补判的两层结构

意图识别 SHALL 先执行确定性规则分类（关键词有序表）；仅当规则零命中且句子依赖上文时，
SHALL 调用小模型做上下文补判；补判 SHALL 只补标签，不推翻规则已命中结果；小模型超时
（默认 2500ms）或失败时 SHALL 退让回规则结果，不阻断主链路。

#### Scenario: 指代句触发上下文补判

- GIVEN 上一轮用户询问过订单且提供了订单号
- WHEN 用户输入"它到哪了"
- THEN 规则零命中后触发小模型上下文补判
- AND 补判结果继承上文订单意图（如 `["LOGISTICS"]`）

#### Scenario: 补判超时退让

- WHEN 规则零命中且句子依赖上文且小模型调用超过 2500ms 未返回
- THEN 意图结果回退为规则结果（`["GENERAL"]`）
- AND 轮次正常继续执行且诊断树记录补判降级

### Requirement: 订单号槽位解析与回写

系统 SHALL 在意图识别后解析订单号槽位：当前句正则提取优先，当前句无订单号时从本会话
上文（最近若干轮用户消息）兜底读取；解析得到的订单号 SHALL 回写进意图结果对象，
供路由后的 Agent 与工具调用使用；会话上下文读取 SHALL 走数据库/Redis，不得驻留 JVM 内存。

#### Scenario: 当前句订单号直接命中

- WHEN 用户输入"查下订单 ORD-202611-0014"
- THEN 槽位解析结果为 `ORD-202611-0014`，来源标记为当前句

#### Scenario: 上下文订单号回写

- GIVEN 上一轮用户消息包含订单号 ORD-202611-0014
- WHEN 用户输入"物流到哪了"（当前句无订单号）
- THEN 槽位解析从会话上文读到订单号并回写进意图结果
- AND 后续订单/物流工具调用使用该订单号

### Requirement: 槽位状态参与意图决策

订单号是否来自上下文 SHALL 作为上下文补判的触发信号之一：当前句极短（默认不超过 10 字）
且订单号来自上文时，SHALL 判定句子依赖上文并触发补判。

#### Scenario: 短句加上下文订单号触发补判

- GIVEN 上一轮用户提供了订单号
- WHEN 用户输入"到哪了"（不超过 10 字且当前句无订单号、无规则命中）
- THEN 因订单号来自上下文，触发小模型补判而不是直接归 GENERAL

### Requirement: 寒暄短路安全线

系统对纯寒暄轮次可跳过模型直接模板答复；短路安全线 SHALL 要求标签为且仅为 GENERAL
且无任何关键槽位（含订单号）时才允许短路；不满足安全线的轮次 SHALL 走正常链路。

#### Scenario: 无槽位寒暄短路

- WHEN 用户输入"好的谢谢"
- THEN 规则结果仅 GENERAL 且无订单号槽位，短路返回模板话术，不产生模型调用

#### Scenario: 有槽位不短路

- GIVEN 上一轮用户提供了订单号
- WHEN 用户输入"到哪了"（极短句）
- THEN 因订单号槽位来自上下文存在，不允许短路，走正常识别与执行链路

### Requirement: 双路槽位抽取

结构化槽位抽取 SHALL 分两路：强格式槽位（订单号）SHALL 以正则提取为唯一权威，LLM 抽取
结果不得覆盖正则结果；弱格式槽位（如城市名）SHALL 允许 LLM 结构化抽取优先；LLM 抽取
SHALL 仅在规则抽取失败且句含槽位信号时触发，不得每轮固定调用；LLM 抽取失败或超时 SHALL
回退正则/关键词结果。

#### Scenario: 强格式槽位正则权威

- WHEN 用户输入含订单号且 LLM 抽取返回不同订单号
- THEN 最终槽位值取正则结果，LLM 结果被丢弃

#### Scenario: 弱格式槽位 LLM 优先

- WHEN 用户输入"上海那边天气怎么样"且正则无法提取城市名
- THEN 触发 LLM 抽取得到城市名"上海"并作为槽位值

#### Scenario: LLM 抽取失败回退

- WHEN LLM 槽位抽取超时或返回非法结构
- THEN 槽位值回退为正则/关键词结果（可能为空），轮次不失败

### Requirement: 意图与槽位落库

每轮意图识别与槽位解析结果 SHALL 落库：turn 表 SHALL 扩展 intent（多标签逗号分隔）、
slot_order_no 列；诊断树 SHALL 包含 INTENT 与槽位校验节点，记录标签、槽位来源与补判触发原因。

#### Scenario: 识别结果落库可查

- WHEN 一轮混合意图识别完成
- THEN 对应 turn 行的 intent 列为多标签逗号分隔值且可按标签 SQL 检索
- AND 诊断树可见 INTENT 节点（标签列表）与槽位节点（订单号及来源）

### Requirement: 配置化与开关

意图路由 SHALL 受配置开关控制且默认关闭：总开关关闭时轮次 SHALL 跳过意图识别直接进入
R1 单 Agent 链路，行为与 R1 完全一致；规则关键词表 SHALL 配置化，不在代码中硬编码。

#### Scenario: 总开关关闭回退

- WHEN `ai.cs.agent.multi-agent.enabled=false`
- THEN 轮次不执行意图识别与槽位解析，直接走 R1 单 Agent 链路
- AND 现有 R1 E2E 场景全部行为不变

