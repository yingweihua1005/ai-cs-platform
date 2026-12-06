## ADDED Requirements

### Requirement: 工具清单以 MCP tools/list 为唯一事实源
系统 SHALL 在启动时通过真实 MCP 端点获取工具名、描述与 schema；业务代码与前端 MUST NOT 维护工具名清单、别名映射或翻译层，工具名不出现在面向用户的状态文案中。

#### Scenario: 工具发现
- **GIVEN** MCP server 8081 已启动且提供 `get_order` / `get_ticket` / `sum_amounts`
- **WHEN** 应用启动并连接 MCP
- **THEN** 注册的工具清单与 `tools/list` 返回一致，无需改代码即可感知服务端工具变化

#### Scenario: MCP 不可用即启动失败
- **GIVEN** 配置的 MCP 地址不可达
- **WHEN** 应用启动
- **THEN** 启动失败并明确指出 MCP 地址，不静默降级为「无工具」继续运行

### Requirement: 模型自主发起工具调用与结果回喂
系统 SHALL 支持 Function Calling 闭环：模型发起工具调用 → 执行真实工具 → 结果回喂模型 → 继续生成；单工具调用 MUST 有独立超时预算，失败以明确结果回喂而非中断整轮。

#### Scenario: 模型查询订单
- **GIVEN** 用户询问订单状态且给出订单号
- **WHEN** 模型决定调用 `get_order`
- **THEN** 对 8081 发起真实调用，工具结果回喂模型，最终答复包含该订单的真实状态

#### Scenario: 工具超时
- **GIVEN** 某工具调用超过单工具预算
- **WHEN** 超时发生
- **THEN** 向模型回喂明确的工具失败结果，轮次继续推进到终态而非整体崩溃

#### Scenario: 无工具调用时直接作答
- **GIVEN** 用户提问无需业务数据
- **WHEN** 模型未发起工具调用
- **THEN** 直接生成答复，链路中不出现工具执行节点

### Requirement: 工具调用可观测
系统 SHALL 把每次真实工具调用记为独立的诊断节点，含工具名、耗时、状态与脱敏后的入参/返回摘要；出向调用作用域 MUST 在轮次结束时恢复，防止线程池复用导致节点串轮。

#### Scenario: 线程池复用的作用域隔离
- **GIVEN** 同一工作线程先后执行轮次 T1 与 T2 的出向调用
- **WHEN** 两轮各产生工具/上游节点
- **THEN** 节点分别归属 T1 与 T2，无串轮、无残留作用域
