# 客服单轮评测第二轮整改 Implementation Plan

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development (recommended) or superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal:** 两端持久记录一次真实执行，任何判分有独立依据，失权或恢复不增加问答，旧项目数据与发布门禁保持原义。

**Architecture:** 客服端 C 在原终态事务保存最小事实，专用服务封存。评测端 E 按冻结计划登记受理和执行引用，分开管理核账、评分、重判、指标与发布资格。两端仅通过回环 HTTP 交换已授权数据。

**Tech Stack:** JDK 21、Spring Boot、MySQL、Flyway、Redis、Kafka、JUnit 5。沿用两仓数据访问层。

**Spec:** [跨仓技术方案 v0.2](../../../openspec/designs/r5-1-agent-evaluation-integration.md) 和 [32 项验收契约](../../../openspec/changes/r5-agent-evaluation/specs/agent-evaluation/spec.md)。本计划的 P0/P1/P2 指第二次代码审查的 23 项，区别于 v0.2 的 18 项。基线 C 019cf92、E 327f091。计划不代表实施进度，验收勾选以 tasks.md 为准。

## Global Constraints

- 两仓分支 feat/r5-agent-evaluation，默认关闭。单目标、独立控制库、专用真实租户，仅允许单轮和只读能力。禁用蒸馏、长期记忆和企微。C 7070，E 只访问 127.0.0.1 授权端口。旧协议缺省字段维持原序列化。
- C 文件根为 src/main/java/com/ai，E 为 src/main/java/com/ai/aqp。类名对应同名 .java，测试根将 main 换为 test。静态资源在 src/main/resources/static。新增文件标 +。两边既有迁移不改，新增脚本放 src/main/resources/db/migration。
- 先查真实库名、迁移历史、在途任务、备份和回退点，再由获准维护窗口迁移。禁止创建替身或临时库。C 增量 V18__eval_terminal_facts.sql，E 的 V18 调度工作仍在原工作树，合并后按 V18 → V19 → V20__aics_bindings.sql 迁移。落地前重新核对最高版本。
- C 分层、注释、Lombok、日志脱敏和线程上下文清理依 CONSTITUTION.md。E 新表 id BIGINT 自增首列，全部表列中文 COMMENT。跨实例事实只放共享存储。业务库和凭证不共享。
- 仅保存获准样本和不可逆审计摘要。无外发授权保持裁判关闭。测试字节向量、纯函数断言不能用于真实质量统计。

## Review Focus

1. 503 有头、无头和响应矛盾分别测试，任何已登记问答的未知结果不重投，任务 1、2。
2. 早接管找回原答后不能损失剩余 95 秒。核账者再次崩溃只能进入一次 VERIFY，任务 6。
3. 词库热更新不能让输入输出使用不同快照，执行中撤权不能新增工具调用，任务 3、4。
4. 动作证据缺失不能满足空数组，未匹配的副本不能误取消可运行的批次，任务 7、8。
5. 过期的加密原件即使从备份恢复也不能重新展示、重判或自动重放，任务 9、12。

## 两仓共同契约

### HTTP 与证据

保留 AICS-EVAL/1 和 v0.2 §3 的七条路径。登录只携租户、账号和密码。其他请求带 Bearer、X-AQP-Channel、X-AQP-Protocol。POST /api/turns 只传 message 和 aqp1- 加 trialId 组成的 idempotencyKey，另传 X-AQP-Run-Id、X-AQP-Trial-Id、X-AQP-Manifest-Digest。响应新引用用正十进制字符串，UUID 小写规范。禁止 JS 数值中转。原始清单和回执均按三段大端长度帧签名，UTF-8 限 64/128 KiB。HTTP 和整次 SSE 各限 2 MiB。新增必需事实通过能力协商启用，旧件缺证显式不可复核。

| 输入 | E 下一步 | 记账与终态 |
|---|---|---|
| 200 + AICS-0000 + ACCEPTED | 保存 sessionId、turnId、replayed 并按 trialId 核对。提交后 503 + ACCEPTED 同样查账 | 确认受理。不同执行引用隔离，禁止覆盖 |
| 明确的 NOT_ACCEPTED + 匹配错误 | 保存业务码，禁止重发 | ERROR。429 或 503 暂停新增派发 |
| 未知、丢响应或头与正文冲突 | CAS 进入 RECONCILING，仅按原 trialId GET | 未确认执行才记 AGENT_UNKNOWN / VERIFY |
| 401 / 403 / 404 / 410 | 只读 401 最多同主体续登一次。403 停止。派发后的 404 仅在核账窗口有限复查。410 冻结内容 | 分别记录身份、撤权、未确认、过期，禁止重新问答 |
| 409 AICS-2101 / 2102 | 分别暂停版本、隔离冲突。不能拿另一绑定替代本次 | 记录根因，已发生的外调不抹除 |
| 202 PENDING / 200 UNAVAILABLE | 遵守 Retry-After，读操作最多三次，退避加抖动，受分段时限约束 | 成功但无可信证据 UNKNOWN，失败或中断 ERROR |
| 丢终帧或 SSE 缺口 | after=最后连续序号，最多续连两次，心跳不推进，最终 GET 核对 | deliveryState 与质量分开，串轮或矛盾拒绝 |

受理时保存 matcher 本体快照，guard 输入、输出各记版本和内容摘要。components 包含主模型、领域、压缩、守卫和实际授权工具的稳定标识及配置摘要。每个已调用节点记录实际值。未执行 NOT_RUN，缺失 UNKNOWN，不一致 CONFIG_DRIFT，后两种核心证据不评分。未锁定知识库标 UNPINNED。清单排除密钥、请求号和动态余量。客户端先验原始签名，再校验结构、时效、主体、版本和题答摘要。业务答复仅取已审核 GET。拒绝重复键、尾随内容和冲突引用。

### 持久化及并发规则

| 表或对象 | 增量字段与约束 |
|---|---|
| C eval_trial | 保留 uk_trial、uk_turn、uk_execution。terminal_facts 有界二进制、业务终态、原因、签发次数、时间与清理状态。最小事实和胜出 CAS 同事务，失败回滚。诊断仅取白名单。短事务行锁 SKIP LOCKED 分页，每秒最多 50 条，本地签发失败至多三次。外部签发需改为版本租约 |
| E aqp_agent_binding | 自增 id、run_id、trial_id、protocol、project_key、target_key、principal_ref、grant_version、manifest_digest、session_ref、turn_ref、execution_ref、acceptance、verification_state、reason、时间、到期日。唯一 trial_id 和 (target_key,execution_ref)，执行号未确认时为 NULL。索引按状态时间及到期时间加 id。已绑定字段不可替换 |
| E 执行原件 | 绑定指向首次 RUN 的加密 reply，保留原始 receipt、proof、keyId 与答复，避免双份可变原件。清单原文连同 keyId/proof 冻结。重判只读首次绑定，独立 intent_key；不从 result 重建。旧数据不补造引用 |
| E aqp_execution_attempt | 保留 V19 的 execution_deadline、recovery_deadline、lease_until、owner_version、recovery_count。每个写操作按 owner、阶段、有效租约及未完成状态条件更新。投影摘要、策略、发送意图同事务。不得将未发出的错误记为模型失败 |
| E 调度登记 | 以项目、实例、目标、构建、协议和判分器登记共享心跳与健康期。每 10 秒刷新，30 秒失效。队首才开始等待，暂停和预算耗尽单列，批次绝对过期时间不得因重启延长 |
| 密钥与保留 | 签名和加密分别维护 ACTIVE、VERIFY_ONLY、KEY_REVOKED、KEY_RETIRED。首受理起 14 天或获准更短期限，失效立即禁读。24 小时内核对源轮次、事件、诊断、SDK 归档、缓存、控制库副本、导出及恢复副本，保留必要墓碑；业务删除前必须证明专属归属 |

### 执行状态机

初始执行预算默认 150 秒。预检登录 5 秒、问答 90 秒、终态证据 10 秒、裁判 40 秒、写库预留 5 秒，各段不得越过总预算。以数据库为绝对时钟，传输按单调时钟计算剩余值。正常租约 15 秒，每 5 秒续租。恢复窗口独立且唯一，最长 30 秒。

| 阶段 | 正常动作 | 进程失权后的唯一动作 |
|---|---|---|
| CLAIMED | 条件登记 AGENT，提交成功才允许一次问答 | 未外发且仍有预算则新 owner 接续，否则终结 |
| AGENT | 绑定执行，保存原件进入 ANSWERED | 仅一次 CAS 将 recovery_count 置 1，固定 recovery_deadline |
| RECONCILING | 同主体查账，找到原答后恢复原执行截止，过期仅本地收口 | 再次失权进入 VERIFY，不刷新恢复期限 |
| ANSWERED | 原件核验和硬规则判分。需要裁判时按原预算登记 JUDGING | 有效则继续，过期记 JUDGE_BUDGET_EXPIRED，允许独立重判 |
| JUDGING | 原子登记获准投影和额度后才外发。保存裁判结果为 SCORED | 未确认结果记 JUDGE_UNKNOWN / VERIFY |
| SCORED | 写回首次结果或追加重判，关闭尝试 | 只发布一次，禁止任意外调 |
| DONE / FAILED / VERIFY | 业务判分与是否需核账两个维度单独统计 | 人工核账不改变原答及历史首判 |

示例首领 10:00:00，执行截止 10:02:30。10:00:35 核账至 10:01:05，10:00:55 找回后仍可使用 95 秒总预算，裁判另受 40 秒上限。10:02:35 接管仅可核账至 10:03:05。不得再次问答。不得以恢复期限代替正常执行期限。

### 可判性与指标

输入拦截明确为 BLOCK，输出为 NOT_RUN。动作从真实获准执行轨迹产生，缺失用 null，确认无执行用 []，失败尝试另存状态。ASK 与 NORMAL 可以并存，按无序多重集对比。未知路由不猜 CLARIFY。硬失败优先，缺必需证据 UNKNOWN，不启动裁判。原答重判按原计划验证执行事实，单独复核现行主体及用途，不要求当前部署仍跑原构建。同版复现必须原版本且生成新试次。

显示计划分母 N、可判率 (P+F)/N、可判通过率 P/(P+F)、全计划通过 P/N、可信回执数/已受理终态数。VERIFY 已计 ERROR 时不重复。M14 冻结要点加权后同修订平均、题间等权。M19 取有效非 ERROR 从创建到完成毫秒的上取整 P95。M20 目标+执行号去重，完整才合计，部分显示已报小计、reported/calls，零调用单列。M01～13、15～18、21 暂无支持。旧口径无原始依据显示不可复算。交付、客服、证据、裁判阶段分列耗时和样本数。

## 实施任务

以下是拟定接口和测试断言。断言中的变量来自真实用例或协议输入。每个任务的提交范围限当项列出的文件，跨仓各自提交。C、E 分别在工作树根运行，JDK 21。每轮通过后执行 C 的 python3 tools/check-pmd.py、openspec validate --all --strict、python3 tools/render-docs.py --check 及第 11 组，E 运行 node --check src/main/resources/static/studio.js。校验失败时记录原始错误，不得降低验收条件。

### Task 1: 受理协议与只读恢复

**Files**　C controller/EvaluationController、service/EvaluationService、common/GlobalExceptionHandler；E client/AicsClient、+client/AicsProtocol。测试 E client/AicsProtocolTest。

**Interfaces**　依据 P0-03 P2-01，对应 AT-02、AT-04、AT-05、AT-06、AT-07、AT-19、AT-20。消费现有客服 HTTP 信封，提供 `Decision decide(int status,String code,String acceptance,boolean submitted)`。

- [ ] 在 E client/AicsProtocolTest 固定反例，关键断言 `assertEquals(RECONCILE, decide(503,"AICS-2003",null,true));`
- [ ] 运行 `mvn -o -s ../ai-cs-platform-eval/tools/maven-settings.xml -Dtest=AicsProtocolTest test`，确认失败定位在本项条件。
- [ ] 提交一次。签名和状态分开保存。只读遇 401 同主体续登仅一次，403/410 不重试。终态冲突隔离，丢帧仅回读。
- [ ] 重跑上项命令，预期无失败、无错误、无跳过，再跑两仓全量 test 和本节横切门禁。
- [ ] 复核 git diff --check，逐文件暂存，按仓提交 `git commit -m "R5 受理协议与只读恢复"`。

### Task 2: 受理与执行绑定

**Files**　E +repository/AicsBindingRepository、runner/ExecutionJournal、client/AicsClient、service/impl/RunServiceImpl、+V20。测试 E repository/AicsBindingRepositoryTest。

**Interfaces**　依据 P0-02，对应 AT-04、AT-05、AT-06、AT-08、AT-13、AT-31。消费任务 1 的受理状态和真实引用，提供 `void bind(String trialId, JsonNode ref)`。

- [ ] 在 E repository/AicsBindingRepositoryTest 固定反例，关键断言 `assertEquals(1, countBindings(trialId));`
- [ ] 运行 `mvn -o -s ../ai-cs-platform-eval/tools/maven-settings.xml -Dtest=AicsBindingRepositoryTest test`，确认失败定位在本项条件。
- [ ] 真实控制库并发登记同一引用，重复无副作用。另一个试次占用相同执行必须失败。首判、接管、重判和展示均复查独立绑定，空绑定拒绝。
- [ ] 重跑上项命令，预期无失败、无错误、无跳过，再跑两仓全量 test 和本节横切门禁。
- [ ] 复核 git diff --check，逐文件暂存，按仓提交 `git commit -m "R5 受理与执行绑定"`。

### Task 3: 授权与隔离

**Files**　C common/AuthFilter、service/EvaluationService、service/impl/TurnServiceImpl、agent/HarnessAgentRuntime、tool/IdentityGuardedTool、knowledge/KnowledgeClient、diagnostic/ModelTransport、service/ModelGateway、service/TurnRateLimiter。测试 C service/EvaluationAuthorizationTest。

**Interfaces**　依据 P0-05，对应 AT-01、AT-02、AT-14、AT-24、AT-25、AT-29、AT-30。消费专用授权和原轮次身份，提供 `void recheck(long turnId)`。

- [ ] 在 C service/EvaluationAuthorizationTest 固定反例，关键断言 `assertEquals(0, callsAfterRevocation);`
- [ ] 运行 `mvn -o -s tools/maven-settings.xml -Dtest=EvaluationAuthorizationTest test`，确认失败定位在本项条件。
- [ ] 基于不可变执行身份复核专用授权，失效不发新请求。覆盖真实模型重试、MCP、检索、压缩、守卫和 SSE。验证 Redis 双向探针、SESSION 归档、失租不复活。
- [ ] 重跑上项命令，预期无失败、无错误、无跳过，再跑两仓全量 test 和本节横切门禁。
- [ ] 复核 git diff --check，逐文件暂存，按仓提交 `git commit -m "R5 授权与隔离"`。

### Task 4: 版本和签名

**Files**　C service/EvaluationService、guard/GuardRuleEngine、diagnostic/TurnTrace、agent/intent/v2/RouteMiddleware；E client/AicsClient、service/RunPlanner、service/FrozenTargets、codec/AicsArchive。测试 E client/AicsFrameTest。

**Interfaces**　依据 P0-01 P1-03 P1-10，对应 AT-03、AT-08、AT-11、AT-23。消费任务 3 的执行上下文，提供 `boolean versionsMatch(JsonNode plan,JsonNode facts)`。

- [ ] 在 E client/AicsFrameTest 固定反例，关键断言 `assertFalse(versionsMatch(plan, missingExecutedComponent));`
- [ ] 运行 `mvn -o -s ../ai-cs-platform-eval/tools/maven-settings.xml -Dtest=AicsFrameTest test`，确认失败定位在本项条件。
- [ ] 保存预期原文信封，受理按原文比对。实际节点逐一与 components 比较。签名和存储密钥独立管理，旧件只验不重签。按题检查能力和两端限制。
- [ ] 重跑上项命令，预期无失败、无错误、无跳过，再跑两仓全量 test 和本节横切门禁。
- [ ] 复核 git diff --check，逐文件暂存，按仓提交 `git commit -m "R5 版本和签名"`。

### Task 5: 终态与封存

**Files**　C service/TurnCompletion、service/EvaluationService、repository/EvalTrialRepository、mapper/EvalTrialMapper、+service/EvaluationSealer、+V18。测试 C service/EvaluationSealerTest。

**Interfaces**　依据 P1-01 P1-02 P2-02，对应 AT-04、AT-10、AT-16、AT-20、AT-23。消费任务 4 的执行事实，提供 `void sealPending()`。

- [ ] 在 C service/EvaluationSealerTest 固定反例，关键断言 `assertEquals(1, sealedCount(executionId));`
- [ ] 运行 `mvn -o -s tools/maven-settings.xml -Dtest=EvaluationSealerTest test`，确认失败定位在本项条件。
- [ ] 成功、拦截、异常、拒绝、停机、悬挂补偿共用终态登记。只在原 CAS 成功事务写最小事实。可选诊断超限裁剪，封存者被杀后接管，不覆盖已签原件。
- [ ] 重跑上项命令，预期无失败、无错误、无跳过，再跑两仓全量 test 和本节横切门禁。
- [ ] 复核 git diff --check，逐文件暂存，按仓提交 `git commit -m "R5 终态与封存"`。

### Task 6: 三种时限和领取权

**Files**　E runner/ExecutionJournal、runner/TrialExecutor、+runner/AicsRecovery。测试 E runner/AicsRecoveryTest。

**Interfaces**　依据 P0-04，对应 AT-06、AT-13、AT-16、AT-21、AT-22。消费任务 2 的原执行和 V19 时钟，提供 `String takeover(String stage,boolean budgetRemaining)`。

- [ ] 在 E runner/AicsRecoveryTest 固定反例，关键断言 `assertEquals("CLAIMED",takeover("CLAIMED",true));`
- [ ] 运行 `mvn -o -s ../ai-cs-platform-eval/tools/maven-settings.xml -Dtest=AicsRecoveryTest test`，确认失败定位在本项条件。
- [ ] 核账读回后恢复原执行预算。未派发且未到期允许更换持有者。重复失权直接终结，过期禁止裁判，已评分仅发布一次。
- [ ] 重跑上项命令，预期无失败、无错误、无跳过，再跑两仓全量 test 和本节横切门禁。
- [ ] 复核 git diff --check，逐文件暂存，按仓提交 `git commit -m "R5 三种时限和领取权"`。

### Task 7: 跨实例队列

**Files**　E runner/AicsMaintenance、runner/RunWorker、repository/RunRepository、service/impl/ExecutionServiceImpl、controller/RunController、+V20。测试 E runner/AicsMaintenanceTest。

**Interfaces**　依据 P0-07，对应 AT-15、AT-17、AT-26。消费任务 6 的领取与终结条件，提供 `void inspect()`。

- [ ] 在 E runner/AicsMaintenanceTest 固定反例，关键断言 `assertEquals(0, cancelledByUnmatchedReplica);`
- [ ] 运行 `mvn -o -s ../ai-cs-platform-eval/tools/maven-settings.xml -Dtest=AicsMaintenanceTest test`，确认失败定位在本项条件。
- [ ] 注册健康能力、暂停和每日预算。按冻结身份挑选可用副本，暂时离线不消费题目。统一取消锁序，向工作台公开原因和恢复时限。
- [ ] 重跑上项命令，预期无失败、无错误、无跳过，再跑两仓全量 test 和本节横切门禁。
- [ ] 复核 git diff --check，逐文件暂存，按仓提交 `git commit -m "R5 跨实例队列"`。

### Task 8: 动作与回答类型

**Files**　C agent/intent/v2/RouteRun、service/EvaluationService；E grader/AicsGrader、service/CaseValidator、service/impl/ImportService。测试 E grader/AicsGraderTest。

**Interfaces**　依据 P0-06 P1-04，对应 AT-09、AT-11、AT-27。消费任务 5 的签名事实，提供 `TrialResult combine(CaseSpec spec,JsonNode raw,TrialResult text)`。

- [ ] 在 E grader/AicsGraderTest 固定反例，关键断言 `assertEquals("UNKNOWN",combine(noAction,missingActions,text).verdict());`
- [ ] 运行 `mvn -o -s ../ai-cs-platform-eval/tools/maven-settings.xml -Dtest=AicsGraderTest test`，确认失败定位在本项条件。
- [ ] 显式区分无法证明、无动作、尝试失败和成功。验证 ASK 与 NORMAL 并存、重复动作、控制分支、未知分类。空判据不得通过。
- [ ] 重跑上项命令，预期无失败、无错误、无跳过，再跑两仓全量 test 和本节横切门禁。
- [ ] 复核 git diff --check，逐文件暂存，按仓提交 `git commit -m "R5 动作与回答类型"`。

### Task 9: 重判、投影及保留

**Files**　E service/impl/RegradeService、runner/ExecutionJournal、runner/TrialExecutor、grader/ModelJudge、codec/AicsArchive、runner/AicsMaintenance；C mapper/EvalTrialMapper、service/EvaluationService。测试 E runner/AicsRegradeTest。

**Interfaces**　依据 P0-08 P1-05，对应 AT-08、AT-12、AT-13、AT-18、AT-29、AT-32。消费任务 2、3、8 的原件、授权和硬规则，提供 `void append(UUID trial,UUID key,String actor)`。

- [ ] 在 E runner/AicsRegradeTest 固定反例，关键断言 `assertEquals(0, newQuestionsAfterRegrade);`
- [ ] 运行 `mvn -o -s ../ai-cs-platform-eval/tools/maven-settings.xml -Dtest=AicsRegradeTest test`，确认失败定位在本项条件。
- [ ] 授权先于解密，原答按原计划验签，裁判按本次授权冻结，部署更新与授权变更分开处理。不同渠道独立投影。跨仓按原到期时间清理并留墓碑。
- [ ] 重跑上项命令，预期无失败、无错误、无跳过，再跑两仓全量 test 和本节横切门禁。
- [ ] 复核 git diff --check，逐文件暂存，按仓提交 `git commit -m "R5 重判、投影及保留"`。

### Task 10: 计量与报告

**Files**　C diagnostic/EvaluationUsage、diagnostic/ModelTransport、service/ModelGateway；E client/AicsClient、service/impl/ReportService、service/impl/MetricArchive、service/impl/MetricSnapshotJob。测试 E service/impl/AicsReportTest。

**Interfaces**　依据 P1-06 P1-07 P1-08，对应 AT-07、AT-14、AT-28、AT-31。消费任务 5、9 的用量、交付及判分，提供 `List<Indicator> indicators(UUID id,List<TrialDetail> rows)`。

- [ ] 在 E service/impl/AicsReportTest 固定反例，关键断言 `assertNull(partialM20.value());`
- [ ] 运行 `mvn -o -s ../ai-cs-platform-eval/tools/maven-settings.xml -Dtest=AicsReportTest test`，确认失败定位在本项条件。
- [ ] 三次真实调用两次上报记 PARTIAL 和 2/3，显示小计。剔除动作对文本指标的影响。终帧缺失与最终评分分列。禁止历史跨口径补算。
- [ ] 重跑上项命令，预期无失败、无错误、无跳过，再跑两仓全量 test 和本节横切门禁。
- [ ] 复核 git diff --check，逐文件暂存，按仓提交 `git commit -m "R5 计量与报告"`。

### Task 11: 协议入口与工作台

**Files**　E dto/RunPlan、service/RunPlanner、service/impl/RunServiceImpl、service/impl/ExecutionServiceImpl、service/impl/IssueService、runner/QualityWorker、static/studio.js。测试 E service/RunPlannerTest。

**Interfaces**　依据 P1-09 P2-03 P2-04，对应 AT-11、AT-15、AT-18、AT-26、AT-31。消费任务 4、7、10 的计划、调度和指标，提供 `boolean customerEvaluation()`。

- [ ] 在 E service/RunPlannerTest 固定反例，关键断言 `assertFalse(aicsPlan.canNominate());`
- [ ] 运行 `mvn -o -s ../ai-cs-platform-eval/tools/maven-settings.xml -Dtest=RunPlannerTest test`，确认失败定位在本项条件。
- [ ] 全量客服回归不能覆盖 aqp_gate.candidate。问题入库和保护动作分开。禁止旧质检、补查、双版本、修复验证及不适用入口。纯规则计划不受裁判配置影响。
- [ ] 重跑上项命令，预期无失败、无错误、无跳过，再跑两仓全量 test 和本节横切门禁。
- [ ] 复核 git diff --check，逐文件暂存，按仓提交 `git commit -m "R5 协议入口与工作台"`。

### Task 12: 真实验收和上线

**Files**　C openspec/changes/r5-agent-evaluation/tasks.md；E docs/aics-evaluation.md。测试 两仓真实验收记录。

**Interfaces**　依据 P2-05，对应 AT-01、AT-16、AT-17、AT-18、AT-24、AT-25、AT-26、AT-29、AT-30、AT-31、AT-32。消费两仓可部署制品和获准环境，提供 `AT-01 至 AT-32 的脱敏执行清单`。

- [ ] 在 两仓真实验收记录 固定反例，关键断言 `assertEquals(planned, pass+fail+unknown+error+cancelled+queued+running);`
- [ ] 在真实记录中确认缺少任一必需证据时验收被阻止。
- [ ] 冻结新旧基准。分别执行容量、故障、兼容、清理与回退。核对在途差异及账单，未实测的 AT 不勾选。
- [ ] 逐项比对签名、样本计数、计费与清理证明，32 项缺一均不得签收。
- [ ] 复核 git diff --check，逐文件暂存，按仓提交 `git commit -m "R5 真实验收和上线"`。

## 验收和回退

按原方案 §9～11 原样执行。先保存旧项目规则、金标及历史快照，再用真实普通题和拦截题小流量核账。固定 20 题各两次，6 文本、4 追问、4 守卫、3 只读工具、3 知识。无真实 FAIL 时另取获准历史失败，禁止伪造。分别跑单批、多批 C+1 且持续至少 5 分钟、直连 1/C/C+1 各三轮、两副本同键竞争，C 取批准的并发上限。先记录费用预算。正常受理终态可信回执覆盖率及试次对账率均为 100%，越权、串题、重复派发和重复发布均为零。

每条 AT 保留环境、两仓提交与包摘要、配置摘要、授权代次、脱敏业务引用、时序、预期/实测、费用、残留及首次失败记录。出现错绑、越权、重复执行立即停发，保留在途只读核账，停止裁判和新领取，撤销必要授权。回滚到已验证配套制品，数据库保留新增列与墓碑，禁止删除在途原件或把专用库切回旧项目。核验旧项目报告与执行计数无变化后恢复。
