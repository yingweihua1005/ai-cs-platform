# 轮次追踪值班手册

## 安装与边界

监控接入同一 ai-cs-platform。Prometheus 和 Alertmanager 使用现有运维设施。应用只通过原端口暴露健康检查与受控抓取，没有诊断服务或额外监听器。以下示例以 Prometheus 2.53.0、Alertmanager 0.28.1 验证。

1. 停止旧调度器并摘流，应用 Flyway V16 前核对进度表行数、锁预算、备份和未交付数。升级会把当前待交付的时间与已用次数迁移到独立列，不重置重试预算。禁止 V15 旧调度器和 V16 同时接流。
2. 各副本一致设置 AICS_DIAGNOSTICS_ENABLED、AICS_DIAGNOSTICS_CAPTURE、AICS_DIAGNOSTICS_READABLE。面板随内部控制台登录开放，覆盖本租户普通会话。READABLE 和 diagnostic_grant 仅用于本人临时模型原文调试。设 AICS_DIAGNOSTICS_SCRAPETOKEN 为随机生成的 32 至 128 位字母、数字、下划线或短横线。用密钥管理系统把相同值作为文件挂载给 Prometheus，仅抓取进程可读。不要通过命令行、JVM 参数或仓库传递。启用诊断时，缺凭证则关闭抓取。配置错误需修正后重启。
3. 参考 [抓取样例](scrape.example.yml)，按环境替换目标、集群、文件路径和 Alertmanager 地址。跨主机走可信 TLS，限制来源。每个 cluster 对应一个共享数据库。集群内实例使用唯一 instance。规则依赖 job 为 ai-cs-platform，不能删除 cluster 标签。切换令牌时按批次更换凭证和对应副本，监视 up。
4. 上传 [规则](rules.yml) 前在本目录运行 `promtool check rules rules.yml`、`promtool test rules tests.yml`。合并配置后检查完整文件和凭证可读性，在现有平台按 severity 配置受控的值班路由、分组与升级策略。现场验收需核实最终接收人和恢复通知。隔离演练只接入本地 Alertmanager，禁用外发。不要把本地空接收器复制到生产。
5. 抓取周期 2 秒、评估周期 2 秒为演练配置。调整时确保窗口含足够样本并重新验证误报和时延。监控系统本身需独立心跳。若目标从服务发现列表消失，up 不再产生样本，需对照部署系统的预期副本数。

## 研判

先检查两个目标均可抓取、依赖采样时间新鲜、补偿水位推进，再看积压。统计时间为 UTC 秒。短时告警在五分钟窗口内保留，超期和耗尽保留 30 秒以跨过短暂抓取间隙。进程首次抓取前的事件不能只靠 increase 判断。共享积压在副本间取最大值，快照和交付可以属于同一轮，不能相加推算轮数。PUBLISHED 表示已提交并完成发布尝试，渠道回执和用户已读另查。

### TargetDown

检查进程、抓取路径和只读凭证。对比 up、应用存活及网络策略。认证失败先核对凭证文件和轮换顺序。不可把集群全部失联时的其他告警消失视为恢复。

### MetricsMissing

检查版本、指标注册与抓取配置。检查抓取响应是否有 aics_diagnostic_enabled。确认抓取的实际版本和指标过滤器，不允许仅凭 HTTP 200 判断正常。

### DependencyDown

检查依赖连通性和就绪状态，禁止绕过鉴权。按 dependency 区分数据库和 Redis。确认两个副本就绪返回 503，存活仍为 200。恢复后检查每个副本的第一次新对话、诊断查询和续读。

### KafkaDown

排查 Kafka 元数据请求及渠道消息积压。核对 broker、网络及消费组滞后。HTTP 可用不能说明渠道已送达。核实实际渠道回执后再解除业务事件。

### ProbeStalled

核查依赖采样线程和连接超时。查看采样时间、水位和连接等待。先排除抓取中断，再查线程与依赖超时。不要用历史成功值恢复流量。

### RecoveryStalled

核查补偿调度及数据库，恢复前不可认定积压清零。核对数据库、调度线程和进度表的两个索引。最后成功时间超过一分钟需排查，恢复后至少观察一个完整批次。

### ModeMismatch

对齐集群终态、明细和调试开关。逐个核对 enabled、capture、readable 和构建版本。停止不一致副本接流，按同一配置恢复，核验历史查询和新轮采集。

### Overdue

检查待补记与待交付量，禁止重放业务。按下方 SQL 识别快照或交付超时。两副本观测的是同一个库，只能取最大值。等待两次采样确认清零。

### Exhausted

人工核对重试耗尽进度及唯一事件。停止自动重试并保留进度证据。先核对终态、原始正文是否完成输出审核、渠道幂等键和真实回执。处置流程见下文。

### WriteUnconfirmed

核对写入等待、队列及数据库异常。检查 write_failure_total 的 reason、write_time_seconds_max 和队列。核实原始快照是否迟到提交，不能直接认定丢失。

### Recovered

核对补记原因，原始明细无法复原。确认原始执行代次和进度中的 RECOVERED。禁止二次生成或将未知耗时填零。

### DeliveryRetry

检查终态持久化及发布连接。先核对事件唯一键和当前交付时间。已落库事件必须保留原始序号，检查 Redis 与下游渠道的去重。

### ExecutionLost

检查实例退出与会话租约，不重做工具调用。核对进程退出、租约和业务终态。尚有有效租约时禁止人工抢占。确认无悬挂轮次或重复计费。

### Truncated

检查节点数与字节预算。检查节点数、序列化字节与截断趋势。连续十分钟超过 1% 时排查节点膨胀，不能临时取消上限。

### Late

检查异步分支超时及封存顺序。检查超时回调、异步取消及关闭顺序。不得修改已经封存的快照。

## 核对和恢复

限有权限的值班人员在对应库只读执行，禁止输出正文、邮箱、令牌和用户参数。共享库先按授权租户限定范围，以下全局聚合不返回个人标识。

```sql
SELECT snapshot_state, delivery_state, COUNT(*) AS pending,
       MAX(attempts) AS snapshot_attempts, MAX(delivery_attempts) AS delivery_attempts,
       MAX(TIMESTAMPDIFF(SECOND,created_at,NOW())) AS oldest_seconds
FROM turn_completion
WHERE retry_at IS NOT NULL OR delivery_retry_at IS NOT NULL
GROUP BY snapshot_state, delivery_state;
```

每个步骤独立等待 30 秒后首次领取，失败后间隔 30、60、120、300、300 秒，最多六次。耗尽时保留原行，禁止直接删除、全量重置、修改业务状态或重放对话。由值班负责人建单，查原租户、轮次、执行代次、已发布序号和下游去重能力。根因解除且确认补发安全后，按变更审批在事务中锁定单行，逐项核对原状态和次数，只恢复故障步骤的重试预算与到期时间，保留 claim_version 和原终态序号。影响行数不为一时回滚。若渠道不能去重且结果未知，暂停自动补发，先人工核实。复核双实例均恢复、积压归零、事件与计量无重复。记录处置人与审计工单。

临时关闭明细只调整 capture，保留进度和脱敏历史。readable 只控制临时模型原文调试，关闭后管理面板仍可查脱敏历史。回滚旧包须先停止受理、排空两个索引中的待处理项，并禁止两个版本并行调度。不可逆删除列前需另行评审。

## 复验

在独占测试环境用相同构建的两个副本与独立 MySQL、Redis、Kafka。观察脚本只读。依赖注入和进程控制由隔离环境执行，禁止在共用开发环境或生产集群直接演练。

- 在工程根目录执行 `python3 src/test/diagnostics/verify_alerts.py`，默认检查本机 19417、19418 及 aics-local，可用 AICS_TRACE_PROM_PORT、AICS_TRACE_AM_PORT、AICS_TRACE_CLUSTER 调整。
- 先启动 `python3 src/test/diagnostics/verify_alerts.py AicsDependencyDown --dependency redis --instances 2`，再断开独占 Redis。分别检查就绪、存活、指标、诊断读取、提交响应和恢复后的首次对话。MySQL 使用 mysql，Kafka 使用 AicsKafkaDown 和 kafka。采集凭证访问业务接口应为 401。普通会话、匿名和 POST 访问指标应为 401。
- 单独拒绝快照插入，确认回答交付、告警接收和最小补记。单独阻止终态插入超过 60 秒，确认正文和终态同时回滚、已有快照不变，解除后确认单次补发。分别观察 AicsWriteUnconfirmed、AicsRecovered、AicsDeliveryRetry、AicsOverdue。压测和告警单测不可替代实际演练。
- 两次强杀前核对进度分别为 PENDING/PENDING、SAVED/PENDING，记录脱敏摘要哈希、调用次数与 token 计量。在另一副本同键重放并续读，断言序号唯一、正文与已审核答案一致、终态一条。关闭明细后运行 `python3 src/test/diagnostics/verify_resilience.py --capture-off-history 本租户历史轮次号`。重新启用后运行不带参数的同一脚本和 verify_live.py，账号配置见脚本文件头。
