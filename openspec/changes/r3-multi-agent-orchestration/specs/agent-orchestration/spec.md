# agent-orchestration Specification

## ADDED Requirements

### Requirement: 领域 Agent 注册与工具白名单

系统 SHALL 按工具域注册领域 Agent：每个领域 Agent 是独立 HarnessAgent 实例，持有专属
system prompt、独立 maxIters 与工具白名单子集；工具白名单 SHALL 在注册时按 Agent 角色从
tools/list 结果中过滤，是代码层真实边界（非提示词约束）；白名单中配置的工具名在
tools/list 中不存在时系统 SHALL 启动失败（fail-fast），不得静默降级；白名单过滤后的工具
SHALL 保留身份注入与追踪包装，不得绕过。

#### Scenario: 白名单隔离生效

- WHEN order-agent 被构建且 MCP tools/list 返回 9 个工具
- THEN order-agent 的 Toolkit 中仅含订单域白名单工具（如 get_order、list_orders）
- AND 模型在 order-agent 的工具循环中不可见城市域工具

#### Scenario: 白名单配置错误启动失败

- WHEN 配置中某领域 Agent 白名单含工具名 `get_order2` 而 tools/list 无此工具
- THEN 应用启动失败并明确报错指向该白名单项

#### Scenario: 白名单工具保留身份注入

- WHEN 领域 Agent 调用白名单内的身份保护工具
- THEN 调用仍注入服务端签名的 callerToken 并覆盖模型填写值

### Requirement: 模型无派活权

所有 Agent（主 Agent 与领域 Agent）SHALL 禁用子智能体派生能力（disableSubagents）；
任务分发只由应用层代码执行；Agent 之间 SHALL 不得互相调用或协商。

#### Scenario: 模型无法派生子任务

- WHEN 任一 Agent 运行工具循环
- THEN 其工具清单中不存在 agent_spawn 类派生工具

### Requirement: 混合意图并行编排

多标签轮次 SHALL 由编排器并行执行子任务：每个非 GENERAL 标签路由到对应领域 Agent，
GENERAL 标签作为并行子任务交给主 Agent；分支数超过上限（默认 3）时 SHALL 截断并记录；
分支间 SHALL 互不阻塞，单分支失败只降级该分支（回固定话术），其余分支照常返回；
汇总 SHALL 按标签顺序模板拼接，不额外调用 LLM 润色；单标签轮次 SHALL 不进入编排器。

#### Scenario: 领域加通用知识并行执行

- WHEN 意图结果为 `ORDER,GENERAL` 且用户问"我订单到哪了？顺便问下退货政策"
- THEN 编排器并行启动 order-agent 分支与主 Agent 通用分支
- AND 最终答复同时包含订单信息与通用知识回答两部分

#### Scenario: 单分支失败降级不拖累其他分支

- GIVEN 混合轮两个分支在执行中
- WHEN 其中一个分支抛出异常或超时
- THEN 仅该分支回固定降级话术，另一分支结果正常出现在汇总答复中

#### Scenario: 单标签不进编排器

- WHEN 意图结果仅一个标签
- THEN 轮次直接路由到对应 Agent 执行，不创建并行子任务

#### Scenario: 分支数超上限截断

- WHEN 意图结果包含 4 个标签且上限为 3
- THEN 仅执行前 3 个分支并在诊断树记录截断

### Requirement: 分支独立超时

每个并行子任务 SHALL 有独立超时（默认 15 秒）；超时分支 SHALL 以降级话术参与汇总，
不取消其他分支，不使整轮失败。

#### Scenario: 分支超时降级

- WHEN 一个分支执行超过 15 秒
- THEN 该分支取消并以固定话术参与汇总，轮次整体仍成功收口

### Requirement: 槽位门按分支拦截

缺订单号槽位时 SHALL 仅拦截需要订单号的分支（该分支回前置澄清话术，不启动该分支 Agent、
不调工具），不需要订单号的分支 SHALL 照常执行；澄清话术 SHALL 作为该分支的汇总贡献返回。

#### Scenario: 混合轮缺号只拦订单分支

- WHEN 意图结果为 `ORDER,GENERAL` 且无任何订单号可用
- THEN 订单分支回"请提供订单号"类澄清话术，通用知识分支照常执行并返回回答

#### Scenario: 单标签缺号前置澄清

- WHEN 意图结果仅 `ORDER` 且无任何订单号可用且非列表类问题
- THEN 不启动领域 Agent、不产生模型调用，轮次以澄清话术收口

### Requirement: 流式语义

单标签轮次 SHALL 保持现有 text_delta 流式推送不变；混合轮次 SHALL 在子任务执行期间不推送
增量、汇总完成后统一推送 final，不得出现多分支文本交错。

#### Scenario: 单标签保持流式

- WHEN 单标签轮次执行
- THEN 前端持续收到 text_delta 事件，行为与 R1 一致

#### Scenario: 混合轮统一收口

- WHEN 混合轮次子任务执行期间
- THEN 无 text_delta 事件推送
- AND 汇总完成后一次推送 final 事件

### Requirement: 编排开关与回退

混合编排 SHALL 受独立开关控制（默认关闭）；开关关闭时多标签轮次 SHALL 退回单 Agent
串行处理（与 R1 行为一致）；总开关关闭时整个多智能体层不加载。

#### Scenario: 混合开关关闭退回单 Agent

- WHEN 混合编排开关关闭且意图结果为多标签
- THEN 轮次由主 Agent 单循环串行处理全部诉求，不并行派发

### Requirement: 落库与诊断

混合轮次 SHALL 落库：turn 表记 routed_agent 为编排标识与 intent 多标签；子任务 SHALL
产生 subtask_started / subtask_finished 轮次事件（含分支标签与结果状态）；诊断树 SHALL
包含 ROUTE 节点与 SUBTASK 父子节点，工具调用 SHALL 挂在所属 SUBTASK 下；输出守卫 SHALL
只在汇总点执行一次。

#### Scenario: 子任务事件可查

- WHEN 混合轮次完成
- THEN turn_event 表存在该轮的 subtask_started 与 subtask_finished 事件且分支标签正确
- AND 诊断树可见 SUBTASK 节点及其下挂的 TOOL 调用节点

#### Scenario: 输出守卫单次执行

- WHEN 混合轮次汇总完成
- THEN 输出守卫对最终汇总文本执行且仅执行一次

### Requirement: 多实例语义

编排器 SHALL 不持有跨请求状态（子任务生命周期在轮次请求内完成）；意图与槽位数据 SHALL
通过数据库/Redis 跨实例可见；双实例部署下混合轮次行为 SHALL 与单实例一致。

#### Scenario: 双实例混合轮正确执行

- GIVEN 双实例部署共享 MySQL/Redis
- WHEN 混合轮请求落在任一实例
- THEN 并行编排、事件落库、诊断树与单实例行为一致
