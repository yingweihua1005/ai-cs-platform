# agent-orchestration Specification

## MODIFIED Requirements

### Requirement: 领域 Agent 注册与 MCP server 绑定

系统 SHALL 按工具域注册领域 Agent：每个领域 Agent 是独立 HarnessAgent 实例，持有专属
system prompt 与独立 maxIters；领域与工具的绑定 SHALL 是 server 级（mcp-client id），
配置中不得出现任何具体工具名；领域 Agent 的工具集 SHALL 在启动时从所绑 server 的
tools/list 动态全量注册，server 端增减工具后平台重启自动跟随且配置零变更；动态注册的
全部 MCP 工具 SHALL 保留身份注入与追踪包装；所绑 server 连接不可达时系统 SHALL 启动失败
（fail-fast）；工具名存在性 SHALL NOT 参与启动校验。

领域 Agent 的工具集 SHALL 是「MCP 动态工具 + 平台自研本地工具」的并集：平台自研本地工具
（如 `search_knowledge`）SHALL 与主 Agent 用同一份实现注册进每个领域 Agent 的 Toolkit，
SHALL NOT 带 MCP 客户端前缀，SHALL NOT 受 `exclude-tools` 影响（该配置只作用于 MCP 工具）；
本地工具的身份 SHALL 取自 `RuntimeContext`（平台注入），MUST NOT 接受模型传参；
本地工具的注册 SHALL NOT 参与「所绑 server 不可达即启动失败」的判定——
其可用性由自身开关与配置决定；领域 Agent 的 system prompt SHALL 包含与主 Agent 同款的
知识引用与拒答约定段。

#### Scenario: 域绑 server 工具动态注册

- WHEN order-agent 被构建且绑定 mcp-client `main-mcp`
- THEN 其 Toolkit 注册 main-mcp tools/list 返回的全部工具
- AND server 新增工具后平台重启，新工具自动注册且配置文件零变更

#### Scenario: 所绑 server 不可达启动失败

- WHEN 配置的任一 mcp-client 连接不可达
- THEN 应用启动失败并报错指向该 server 地址

#### Scenario: 排除清单引用缺失工具仅告警

- WHEN 某领域配置 exclude-tools 含 tools/list 中不存在的工具名
- THEN 启动不失败，仅输出 WARN 日志提示配置项可能过期

#### Scenario: 动态注册工具保留身份注入

- WHEN 领域 Agent 调用动态注册的身份保护工具
- THEN 调用仍注入服务端签名的 callerToken 并覆盖模型填写值

#### Scenario: 领域 Agent 具备平台自研检索工具

- WHEN 任一领域 Agent（order / ticket / geo）被构建
- THEN 其 Toolkit 中存在名为 `search_knowledge` 的本地工具（无客户端前缀），
  实现与主 Agent 注册的是同一份

#### Scenario: 排除清单不影响本地工具

- WHEN 某领域配置 exclude-tools 含 `search_knowledge`
- THEN 该本地工具仍被注册（排除清单只作用于 MCP 工具），仅输出 WARN 提示配置项不适用

#### Scenario: 本地工具不参与 server 可达性判定

- WHEN 全部 mcp-client 可达但知识检索开关关闭
- THEN 领域 Agent 正常构建，Toolkit 中不含 `search_knowledge`
- AND 启动不因检索开关关闭而失败

#### Scenario: 领域 Agent 遵守知识引用与拒答约定

- WHEN 领域 Agent 的 system prompt 被读取
- THEN 其中包含与主 Agent 同款的知识引用与拒答约定段（只依据引用块作答、标注 `[n]`、
  无依据时不编造）
