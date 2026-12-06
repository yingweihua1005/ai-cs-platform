## ADDED Requirements

### Requirement: 租户隔离的数据边界
系统 SHALL 为所有业务表设置 `tenant_id`，并在每一次数据库读写中携带当前租户条件；跨租户读取 MUST 被拒绝且不得返回任何数据。

#### Scenario: 跨租户访问他人会话
- **GIVEN** 租户 A 的用户已登录并持有有效会话凭证
- **WHEN** 该用户以租户 B 的 `sessionId` 发起请求
- **THEN** 系统返回 404 或 403，且响应体不含该会话的任何字段

#### Scenario: 列表查询自动带租户条件
- **GIVEN** 数据库中同时存在租户 A 与租户 B 的会话记录
- **WHEN** 租户 A 用户请求会话列表
- **THEN** 返回结果仅包含 `tenant_id = A` 的记录

### Requirement: 账号登录与凭证
系统 SHALL 使用本地账号表 + BCrypt 校验口令，登录成功后签发凭证并写入 Redis 共享存储；凭证 MUST 有明确过期时间，且注销后立刻失效。

#### Scenario: 口令正确签发凭证
- **GIVEN** 账号表中存在已启用账号，口令为 BCrypt 哈希
- **WHEN** 提交正确的 `tenantId` / `username` / `password`
- **THEN** 返回凭证，Redis 中存在该凭证与用户身份的映射，且设置了 TTL

#### Scenario: 口令错误不泄露账号存在性
- **GIVEN** 提交的账号不存在或口令错误
- **WHEN** 发起登录
- **THEN** 返回统一的认证失败响应，不区分「账号不存在」与「口令错误」

#### Scenario: 多实例共享凭证
- **GIVEN** 服务以 2 个实例运行，共享同一 Redis
- **WHEN** 在实例 1 登录后用同一凭证请求实例 2
- **THEN** 实例 2 正常识别身份，不要求重新登录

### Requirement: 关键配置缺失即启动失败
系统 MUST 在启动阶段校验模型地址、模型密钥、数据库连接、渠道凭证等必要配置；缺失时 SHALL 启动失败并给出明确错误，不得静默降级为「无模型」或「无渠道」继续运行。

#### Scenario: 主模型密钥为空
- **GIVEN** `application.yml` 中主模型 `api-key` 为空
- **WHEN** 启动应用
- **THEN** 应用启动失败，日志明确指出缺失的配置项名称
