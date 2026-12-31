## 技术决策

[第二轮整改实施计划](../../../docs/superpowers/plans/2026-12-31-r5-evaluation-remediation.md) 对应两仓 23 个审查问题，实施状态以 tasks.md 和真实记录为准。

采用[跨仓方案 v0.2](../../designs/r5-1-agent-evaluation-integration.md)。第 3～5 节定义报文、信任和超时，第 6～8 节定义存储、授权、分层与评分，第 9～12 节定义容量与发布标准。

| 故障 | 多实例行为 |
|---|---|
| MySQL 或 Redis 不可用 | 拒绝新请求，不返回未验签结果 |
| Kafka 或诊断故障 | 沿用原业务降级及告警，缺失事实不造数 |
| 外发响应丢失 | 仅按试次查账，失权禁止新增外调 |
| 未知版本、过期或越权 | 拒绝读取或判分 |

## 当前实现与验收边界

本分支以 1f2fe6e 为底，配套评测仓以 104fa99 为底。v0.2 是目标契约。以下为当前实际实现，不能作为 AT 通过记录。两端必须配套部署。

| 环节 | 本分支落点及边界 |
|---|---|
| C1、C2 | AiCsProperties.Evaluation、AuthServiceImpl、AuthFilter 及 EvaluationService。专用登录签发 10 分钟令牌，授权代次绑定在令牌与试次上。普通部署拒绝保留头。应用启动验证运行 JAR 的 SHA-256，revision 由构建流水线提供。 |
| C3、C4 | V17 创建 eval_grant 与 eval_trial。试次唯一占位、新会话、轮次、执行编号同事务，提交后派发。重复提交核对批次、问题及清单。受理不明只允许按 trialId 查账。 |
| C5、C6 | 终态 CAS 与最小事实同事务，原件不能重复构造。后台每秒在本地短事务内用 FOR UPDATE SKIP LOCKED 领取至多 50 条，在行锁内本地签发，省去跨事务领取租约。进程退出自动回滚，签发异常最多三次。外部密钥服务不能直接放入该事务。失败和中断没有可评分答复，未收集到原件时返回 UNAVAILABLE。 |
| C7、C8 | Spring 与 SDK 显式共享单机 Redis 参数并双向核验。工作区按 SESSION 隔离，禁用长期记忆与蒸馏，沿用只读能力发现。专用部署用新会话编号作为并发槽标识，60 秒租期、15 秒续期。须另测双副本失权与实际在途量。 |
| 跨仓 | 清单 snapshot 与回执 receipt 均按原文签名。已核对清单、主提示摘要与守卫版本。仅上传获准动作、守卫分类、回答类型和可证明的用量。当前 diagnosticState 为 PARTIAL，知识版本 UNPINNED。未逐调用封存完整模型、工具、检索和时序版本。 |

### 开启前检查

1. 使用独立、已批准的真实评测部署。确认客服数据库、Redis、Kafka、业务 MCP、知识库和模型账号归属。核对 Flyway 历史、在途任务、备份和回退点。禁止将普通客服库直接切换到评测模式。未准备好环境之前保持关闭。
2. 使用 JDK 21 构建完整可执行 JAR，登记真实包摘要与 40 位提交号。仅允许回环 127.0.0.1:7070 对接，部署时设置 server.address。使用原项目启动参数和真实依赖。独立单机 Redis 必须预置 aics:eval:environment，值等于 environment。若使用认证或逻辑库，两套连接从 spring.data.redis 读取相同参数。当前专用部署不支持 Redis URL、TLS、哨兵和集群。
3. 由授权管理员在 V17 生效后配置一条 eval_grant。tenant_id、user_id 对应专用 ACTIVE 账号，user_id 为 account.id 的十进制文本。project_key 取评测控制库 aqp_project.project_key，target_key、principal_ref 取稳定别名。设置有效的 grant_version、enabled=1 和 UTC expires_at。撤权停用记录，重新授权递增代次。禁止在脚本中预置有效授权。
4. 配置 ai.cs.evaluation 下的 enabled、tenant-id、account-id、grant-version、project-key、target-key、principal-ref、environment、build、revision、key-id、channel、signing-key。标识为 1 至 64 位 ASCII 字母、数字、点、横线或下划线。channel 使用 32 至 256 位可见非空格 ASCII，signing-key 为至少 32 个随机字节的 Base64。密钥分别注入，禁止写入配置文件或运行记录。
5. 关闭 ai.cs.memory.enabled、ai.cs.distillation.enabled、ai.cs.wecom.enabled，开启 ai.cs.guard.enabled。开启 aics.diagnostics.enabled 与 capture，关闭 readable。先验签清单，再使用已批准的单轮题核对试次、终态和回执，最后按 tasks.md 做故障演练。
6. 回退时停用评测目标，阻止新派发，核对在途试次后撤权并隔离专用部署。保留墓碑及获准统计，不要将评测库交给普通部署使用，也不要直接删表回退。

### 验证记录

- 分支本地执行 JDK 21、Maven 离线 test 共 329 项，失败、错误、跳过均为 0。含原有本机 MySQL 和 Redis 测试。新增用例主要验证跨仓签名向量和模型计量分母。PMD 报告问题 0，执行错误 0。
- 配套评测仓 40 项测试通过。覆盖原答加密归属、清单版本、流帧断点、重复动作、缺证和旧题库兼容等局部路径。
- 尚未应用 V17 或 V19，未启动两仓专用部署、调用真实模型或运行 AT-01～32。已实现 14 天原件逻辑到期和分批清理，尚需实现或核验源轮次、SDK 工作区、事件和备份全链销毁、密钥轮换、逐项授权时效和双副本故障恢复。第 11 组横切验收未全部完成。

## 本轮实现与验证边界

- 按 V17、V18 顺序升级客服库。V18 新增受理构建、环境、终态时间和待封存事实。所有经过 TurnCompletion 的终态均与轮次 CAS 同事务登记，成功答复的补充事实在外层事务写入。封存只处理已提交记录，按行锁领取。已签记录不重签，旧原文不回填不存在的版本事实。
- 每次派发主模型、子模型、压缩、守卫、知识检索或 MCP 时在专用部署检查当轮授权与会话租约。评测运行时复用当前轮次载体，独立于模型计数开关。模型证据由传输点按实际阶段记录。成功动作与已尝试动作分开，不能确认执行完成时不输出空成功集。
- 对端 V20 使用独立绑定和持有者条件更新。引用、清单与原件分别核对。部署变更后读取历史必须同时满足当前授权与历史验签，旧协议不补签。旧试次缺少独立绑定则拒绝作为重判证据。
- 终态登记、投影外发、共享队列的并发正确性和 14 日到期清理仍须通过真实环境验收。单元测试不提供跨实例运行证据。

## 风险

两个独立工作树不含原目录的未提交开发。评测平台 V18 已被在研调度预留。无授权环境时不得自行建库或用替身完成验收。
