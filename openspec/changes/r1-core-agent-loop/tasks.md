# Tasks: R1 商用级 Agent 最小闭环

> 状态：**待确认，确认后才执行**。任务编号与 `specs/**/spec.md` 的验收场景通过 AT 编号追溯；
> 实现阶段每个任务完成后必须留下真实验证记录，禁止以「测试通过」冒充「链路成立」。
>
> **本清单是实现阶段的唯一进度事实源**：每条任务都带「判据」，判据是**可机械验证**的完成标准
> （命令输出、表结构、接口响应、日志字段、指标可抓取）。做不到判据就不算完成，不允许「基本好了」。
> 第 10 组「横切门禁」在**每一组交付前**都要重跑一遍，不是最后才做。

## 0. 工程与 SDD 骨架

- [x] 0.1 建 Maven 工程骨架：JDK21、Spring Boot 3.5.x、端口 7070、包根 `com.ai`，
      一级包 `config/agent/common/utils/controller/service/repository/mapper/entity/dto`。
      判据：`mvn -q compile` 通过；10 个一级包目录均存在；`application.yml` 中 `server.port=7070`。
      完成备注（2026-12-09）：10 个一级包齐备。`utils` 包以真实工具类收口（非空目录凑数）：
      新增 `ClockHolder`（全工程统一业务时钟，Asia/Shanghai 口径与 MySQL
      serverTimezone 对齐，多 Pod 时区混部下取时口径唯一；Clock 可替换供单测固定时刻），
      TokenUsageService 的日额度分桶时区同步收口到 `ClockHolder.BUSINESS_ZONE`
      （删除自有 ZoneId 定义，行为零变化）。附带 3 用例单测（时区契约/时钟替换/恢复）。
      其余 9 包既有，判据三项当场复核：`mvn -q compile` 通过、10 包目录存在、
      `server.port=7070`。
- [x] 0.2 依赖矩阵：MyBatis-Plus、Redis、Kafka、Micrometer + Prometheus registry、
      AgentScope 2.0.4 按需 artifact（**不 import 其 BOM**）、MCP SDK。
      判据：`mvn dependency:tree` 无版本冲突；`mvn -o compile` 离线可编译；未引入 agentscope BOM。
- [x] 0.3 `openspec/config.yaml` 配置 `context`（技术栈、包结构、商用标准）与 `rules`
      （注释门禁、验收场景门禁、真实链路门禁、阿里 Java 规范门禁、无状态/多实例门禁）。
      判据：`openspec validate --all --strict` 通过。
- [x] 0.4 `AiCsProperties` 类型化配置 + 启动 fail-fast 校验（模型地址与密钥、MCP 地址、数据库、
      Redis、企微 BotID+Secret）。
      判据：任一关键项缺失时**启动失败**并打印缺失项名；不得静默降级成「无模型/无工具也能启动」。
- [ ] 0.5 `docker-compose.yml`：只编排本应用，外部引用已有 MySQL/Redis/Kafka，独立 project name。
      判据：`docker compose config` 通过；`docker compose up -d` 后既有容器 `docker ps` 的 Uptime 不变。
- [x] 0.6 编码规范落地：引入阿里 Java 规范检查（IDEA 插件 / Maven 静态检查二选一），与 `CONSTITUTION.md` §7.2 对齐。
      判据：检查可运行；当前代码违规数为 0；规则集覆盖命名/OOP/集合/并发/异常日志/MySQL。
      完成备注（2026-12-09）：Maven 静态检查路线——maven-pmd-plugin 3.13.0 + p3c-pmd 2.1.1
      （十个 ali-*.xml 规则集全覆盖命名/OOP/集合/并发/异常日志/MySQL）。兼容性两处关键处置：
      p3c 传递依赖 pmd-java 6.15.0 不识 JDK16+ record/sealed，显式覆盖到 6.55.0（PMD6 末版）；
      PMD6 内置 ASM 不读 JDK21 字节码（type resolution 报 major 65），`<typeResolution>false</typeResolution>`
      关闭——p3c 全是语法层规则不依赖类型解析，检出能力不受影响。存量 136 处违规清零：
      真修约 120 处（16 处缺 @author、14 处接口方法 javadoc 标签、21 处行尾注释挪上一行、
      50 处魔法数提取常量——事件类型收口到 TurnEvent.TYPE_*、守卫 verdict 收口到
      ReviewOutcome.VERDICT_*、会话状态收口到 Session.STATUS_*、意图保留标签走 IntentCategory、
      其余各类阈值/状态码/重试次数就地提常量；3 处枚举常量注释、4 处 @Transactional
      rollbackFor、1 处返回包装类型改基本类型、1 处集合初始容量、2 处复杂条件拆布尔变量、
      1 处命名规范 dayBucket、1 处类注释 javadoc 化）；豁免 16 处（10 处方法超长 + 4 处
      箭头 switch 误报[规则不识别 JDK14+ default -> 分支，实际有 default] + 2 处线程池/
      4 处守护线程[生命周期与领域对象绑定]），全部 @SuppressWarnings + javadoc 理由。
      验证：`mvn -o pmd:pmd` 违规 0；`pmd:check` BUILD SUCCESS；全量单测 217/217。
- [ ] 0.7 容量参数集中配置：执行池、连接池、消费者并发、租户配额、超时与队列上限全部有界可配。
      判据：代码中无容量魔法值；全部可在 yml 覆盖；绝对指标缺口处显式标注「待拍板」（见 `design.md` §9）。
- [x] 0.8 文档产物链路：`tools/render-docs.py` 单向生成四份 HTML；工件变更后重跑。
      判据：`python3 tools/render-docs.py --check` 通过；`docs/` 下无手工编辑痕迹。
- [ ] 0.9 请求级 traceId 基线：入口生成/透传 traceId，写入 MDC，日志按结构化输出。
      判据：同一请求的所有日志行含同一 traceId；日志中无密钥、无未脱敏 PII。
- [ ] 0.10 全局异常处理与统一错误响应（认证失败、参数错误、限流、内部错误）。
      判据：四类错误均返回统一结构与稳定错误码；响应体不含堆栈与内部类名。
- [ ] 0.11 测试基线：JUnit5 + 断言库可运行，关键路径测试不使用 mock 冒充真实链路。
      判据：`mvn test` 通过；测试代码中无「假模型/假 MCP/内存替身」充当被测对象。
- [x] 0.12 ArchUnit 架构门禁：把 CONSTITUTION §7.1 的分层约束写成可执行测试。
      规则至少覆盖：① `service` 不得依赖 `mapper`（必须经 `repository`）；
      ② 依赖方向单向（`controller → service → repository → mapper`，`common`/`utils` 不得依赖业务包）；
      ③ 禁止字段注入（`@Resource`/`@Autowired` 不得出现在字段上）；
      ④ `entity` 不得被 `controller` 直接引用（对外只出 `dto`）；
      ⑤ `repository` 实现类必须继承 `BaseRepository`。
      判据：`mvn test` 中架构测试全部通过；故意写一处违规（如 service 直接注入 mapper）
      时测试变红，证明门禁真实生效而非空跑。
      完成备注（2026-12-09）：5 条规则全量落地（ArchConventionsTest）——①controller 不依赖
      repository/mapper（2026-12-06 上线，真实教训：TurnController 曾直连 TurnRepository）；
      ②controller 不直连 Redis 基础设施（RedisTemplate/监听容器只在 service）；
      ③只有 service（含 agent/channel 编排层）可依赖 repository；
      ④entity 不得被 controller 依赖（本次新增）；
      ⑤repository 实现类必须继承 BaseRepository（本次新增，ArchUnit 1.3.0 无
      areConcreteClasses 故用 areNotInterfaces 等价表达）。
      存量违规先行清零（规则上线前排查）：TurnController.getTurn 返回 Turn 实体、
      AdminGuardWordController 返回 GuardWord/GuardWordVersion 且批量导入请求体用
      List<GuardWord>——新增 TurnView/GuardWordView DTO 收口（service 签名同改，
      对外契约显式声明，实体字段演进不再自动泄漏 HTTP；批量导入入参换 WordItem，
      反序列化只收业务字段，id/version/createdBy 由服务端定）。前端消费字段
      totalTokens/modelCalls 名称不变，序列化兼容。
      规则③「禁止字段注入」的覆盖口径说明：工程全量构造器注入（@RequiredArgsConstructor +
      final），grep 证实无字段 @Resource/@Autowired；①②③⑤由 ArchUnit 强制，
      字段注入禁令由既有编码规约+code review 承载（ArchUnit 对 JDK 注解在类路径
      不可见时的误报率高于收益，未单列第 6 条规则，如实标注）。
      反向验证取证（判据要求）：故意写 TempViolationController（controller 返回 Turn）
      → 规则④变红报 `Method bad() has return type com.ai.entity.Turn`；
      TempBypassRepository（不继承 BaseRepository）→ 规则⑤变红报
      `not assignable to BaseRepository`；删除后恢复 5/5 绿。门禁真实生效非空跑。
      验证：ArchConventionsTest 5/5；全量单测 217 个全绿（TurnView 改造无回归）。

## 1. 数据层与租户（tenant-auth）

- [ ] 1.1 建库 `ai_cs_platform` + 版本化迁移机制（推荐 Flyway，`db/migration/V*__*.sql`）。
      判据：启动时自动迁移；重复启动不报错；迁移脚本纳入版本库。
- [ ] 1.2 建全部 11 张表：`tenant`、`account`、`channel_identity`、`session`、`turn`、`turn_event`、
      `turn_diagnostic`、`long_term_memory`、`session_summary`、`channel_msg_dedup`、`channel_feedback`。
      判据：`SHOW TABLES` 返回 11 张；每表含 `id`/`created_at`/`updated_at`；varchar 均指定长度。
- [ ] 1.3 索引与唯一约束：幂等键、事件序号、渠道身份、诊断 turnId、摘要 sessionId。
      判据：`uk(tenant_id,user_id,idempotency_key)`、`uk(turn_id,seq)`、
      `uk(tenant_id,channel,external_user_id,external_chat_id)`、`uk(turn_id)`（诊断）、
      `uk(session_id)`（摘要）均存在；索引命名符合 `idx_`/`uk_`。
- [x] 1.4 entity / mapper / repository（MyBatis-Plus），与表一一对应，不跨层暴露 entity。
      判据：11 个 entity + 对应 mapper + 11 个 repository 编译通过；
      repository 一律 `extends BaseRepository<T>` 且构造器显式注入 mapper；
      `service` 不得直接依赖 `mapper`（由 ArchUnit 门禁校验）；对外接口只出 `dto`。
      （完成备注 2026-12-06 核对：11 entity/mapper/repository 齐备，均 extends BaseRepository、
      构造器注入 mapper；service 不碰 mapper 由 ArchUnit 规则把关；编译通过。）
- [ ] 1.5 请求级身份上下文：入口从请求头解析租户与用户标识并注入，请求结束清理（ThreadLocal 必须回收）。
      判据：线程池复用后新请求读不到上一次身份；`finally` 中清理；无 ThreadLocal 泄漏；
      缺身份标识返回 400 而非默认值兜底；轮次异步执行时身份由提交时显式快照传递，不依赖 ThreadLocal 跨线程。
- [ ] 1.6 租户行处理器：MyBatis-Plus 自动注入 `tenant_id` 条件，配置白名单表。
      判据：任意业务查询 SQL 自动带 `tenant_id`；白名单表（`tenant` 等）不加条件。
- [ ] 1.7 内部账号登录：BCrypt 校验、凭证签发、Redis 共享会话、注销失效。
      判据：登录成功返回凭证；Redis 中存在会话键且带 TTL；注销后该凭证立即失效；
      凭证过期后返回 401 且不出现身份丢失或空指针。
- [ ] 1.8 统一认证过滤器与失败响应。
      判据：无凭证/过期凭证/伪造凭证均返回统一 401 结构；不区分「用户不存在」与「密码错误」。
- [ ] 1.9 验证：跨租户访问被拒、双实例凭证共享、身份上下文不串租户、密钥缺失启动失败。
      判据：租户 A 访问租户 B 的 sessionId 返回 403/404 且无数据泄漏；7070 签发的凭证在 7071 可用；
      业务代码中无直接读请求头取身份的写法（ArchUnit 门禁）。

## 2. 轮次与 SSE（chat-turn / streaming-sse）

- [x] 2.1 幂等提交接口 `POST /api/turns` + 幂等键唯一约束。
      判据：同幂等键重复提交返回同一 turnId，不产生第二条 `turn` 记录。
      （完成备注 2026-12-06 E2E：同幂等键重放返回同一 turnId、不新建轮次、不调模型；
      幂等重放=终态轮次直接重发答案，合并式链路同键约束同样生效。）
- [ ] 2.2 Redis 限流（租户 + 用户维度）。
      判据：超阈值返回明确限流错误码；限流计数存 Redis，多实例共享同一配额。
      （进度备注 2026-12-06：`TurnRateLimiter`（Redis，租户+用户维度）已实现并接入两条链路前置，
      超限有明确错误码；超阈值专项触发未实测，保持未勾。）
- [x] 2.3 会话租约：`SET NX PX` 获取、终态释放、TTL 兜底自愈。
      判据：同会话并发提交只有一轮进入执行；进程被 kill 后租约按 TTL 自动过期并可被新请求获取。
      （完成备注 2026-12-06 E2E：合并式执行中分离式提交命中 SESSION_BUSY——租约跨链路互斥，
      释放后正常（turn 28）；多次实例 kill/重启后新请求可正常获取，TTL 自愈路径成立。）
- [x] 2.4 轮次与事件落库：`turn` + `turn_event(seq)`，`seq` 全局唯一。
      判据：`seq` 由 DB/Redis 生成，不用进程内 `AtomicLong`；同 turn 的 seq 连续且不重复。
      （完成备注 2026-12-06 核对：分离式 seq 由 Redis INCR 生成（`TurnEventPublisher`），
      非进程内计数；合并式 SSE 内 seq 为连接内顺序号（无跨节点语义，已在 2.6a 声明）；
      断线续读按 seq 去重补漏已验证。）
- [x] 2.5 有界执行池 + 有界队列 + 明确拒绝策略。
      判据：线程池**不用 `Executors` 创建**；队列满时按既定策略拒绝并返回明确错误，不静默丢弃。
      （完成备注 2026-12-06 核对：`TurnExecutorConfig` 有界池 + AbortPolicy，全工程无 `Executors.` 调用；
      拒绝时两条链路均按「租约→限流槽→turn FAILED」逆序回滚并返回明确错误。）
      （待补：队列真实打满的压测触发未做，归入 12.3 容量压测覆盖。）
- [x] 2.6 SSE 端点 `GET /api/turns/{turnId}/events?after=N`：续读、心跳、终态、超时收尾。
      判据：`after=N` 只补发 seq>N 的事件；15s 心跳可观测；收到 `turn_finished` 后连接正常收尾。
      完成备注（2026-12-09，方案 6 项决策全按推荐）：续读/终态/超时收尾此前已实现验证；
      本次补齐唯一缺口 15s 心跳——新增 `SseHeartbeat`（共享单例 2 线程调度池，命名 daemon 线程，
      与 @Scheduled 全局池隔离）：per-connection `scheduleWithFixedDelay` 发送
      `event: heartbeat`（TurnEvent seq=0/type=heartbeat/payload 空，间隔读
      `ai.cs.capacity.sse-heartbeat-ms`，配置早已存在且有启动校验）。三条边界（方案拍板②A）：
      心跳**不占业务 seq**（seq=0 不推进前端 maxSeq 游标，不污染 after=N 补漏语义）、
      **不落 turn_event**（断线续读不会重放心跳）、**不走 Redis Pub/Sub**（连接级本地行为，
      天然多实例安全零共享态）。发送失败=对端断开，任务抛异常自抑制（JDK 固定延迟任务
      抛异常仅停本任务），连接清理由既有 onCompletion/onError 收口负责。
      覆盖两条链路（拍板③A）：分离式 TurnStreamServiceImpl（emitter 建成即挂，terminal/完成/
      超时/异常四路取消）+ 合并式 TurnChatServiceImpl（三回调统一取消；所有收口路径必经
      complete()→onCompletion，一处埋点全覆盖；幂等重放分支毫秒级完成不挂心跳属合理边界）。
      验证：SseHeartbeatTest 5/5（周期发送/取消后停跳/发送异常自抑制仅 1 次/seq=0 不推进游标
      与业务 delta 对比/配置校验属启动范畴）；全量单测 215 个全绿；E2E（7071 实例，
      启动参数临时缩短心跳为 2s）：①静默保活——订阅终态轮次 30s 观察窗收到 14 个 heartbeat 帧
      （30/2=15 减首个延迟，计数吻合），帧格式 `{"turnId":292,"seq":0,"type":"heartbeat"}`
      正确；②实时收口——订阅生成中轮次，模型生成初期静默窗口出现 2 个 heartbeat（delta 间隙），
      terminal 为最后一个业务帧，其后零心跳（terminal→complete→onCompletion 取消生效），
      turn 294 终态 SUCCEEDED；生产间隔 15s 由配置值保证（验证用启动参数覆盖，未改配置文件）。
      测试数据已清理（turn 292~294 及 turn_event/diagnostic/session/Redis token keys/seq key，
      7071 实例已停止端口释放）。
      边界如实标注：不做对端存活检测与僵死连接主动清理（拍板⑤A，需客户端回显协议超出范围）；
      超时发合成终态保持现状（拍板⑥B，spec 提及但属另一议题不借心跳扩大改动）；
      SSE 超时 10min 与心跳 15s 语义分离不混用。
      详见 docs/R1-2.6-SSE心跳-方案.html。
- [x] 2.6a 合并式端点 `POST /api/turns/stream`（2026-12-06 用户追加，Coze/Dify stream 风格）：
      一个请求完成「提交 + 流式应答」。**独立 service 链路**（`TurnChatService`/`TurnChatServiceImpl`，
      用户拍板两条链路分开实现）：执行与连接生命周期绑定，delta 直写响应体——
      **不落 turn_event、不走 Redis 事件频道、无订阅、无 DB 补漏**，竞态因无订阅动作而结构性消除。
      共享底座：同一 HarnessAgentRuntime（会话记忆互通）、turn 表、限流、租约、幂等键。
      分离式双接口（submit + events）原样保留不动，服务于断线续读与渠道回调（企微）。
      判据与 E2E（20:05 实测）：单连接出 delta+terminal（turn 25）；**该轮 turn_event 0 行**
      （表总量 648 不变）；幂等重放不新建轮次不调模型；跨链路记忆互通（合并式接出"张三"）；
      会话租约跨链路互斥（分离式撞合并式执行中→SESSION_BUSY，释放后正常，turn 28）。
      注：合并式 SSE 内 seq 为连接内顺序号（无跨节点语义），非全局事件序号。
- [ ] 2.7 实时推送走 Redis Pub/Sub `aics:turn:events:{turnId}`，支持执行实例与 SSE 实例不同。
      判据：7070 执行、7071 订阅可实时收到事件；进程内无跨请求回调依赖。
- [ ] 2.8 `turn_event` 表降为低频兜底与断线续读。
      判据：正常流式期间无高频 DB 轮询；断线重连后事件不丢不重。
- [ ] 2.9 三条终态路径收口（成功 / 失败 / 中断）+ Kafka `aics.turn.terminal`。
      判据：三条路径均落 `turn.status`、写 `turn_finished`、**先落诊断再发事件**、释放租约。
- [x] 2.10 轮次中断（用户取消）能力。
      判据：取消后轮次进入中断终态，不再产生模型输出，事件流正常收尾。
      实现说明（2026-12-09，用户 6 项决策全按推荐）：SDK 2.0.4 自带协作式中断
      （HarnessAgent.interrupt(userId,sessionId) → RunControl → handleInterrupt 清悬挂 tool_use + saveState），
      但 runningCalls 是进程内 ConcurrentHashMap——跨 Pod cancel 直接调会静默无效。
      故新增 POST /api/turns/{turnId}/cancel：写 Redis 标志（SET NX EX）+ 固定频道广播；
      执行方 Pod 订阅广播后由 RunningTurnRegistry 定位本进程 agent 调 SDK 中断；
      事件循环每 N 事件轮询 Redis 标志兜底（防 Pub/Sub 丢）；SDK 的 INTERRUPTED 恢复消息跳过不上屏；
      收口落 INTERRUPTED + terminal(CANCELLED) + 清标志 + 释放租约/限流槽，与 2.9 合流。
      粒度=turnId、202 同步返回异步中断、仅本人可取消(跨租户404)、已上屏 delta 不撤回、不做僵死轮次兜底扫描。
      验证：TurnCancelServiceTest 真实 Redis 7/7（幂等/状态/越权/标志读写）；全量 206/206 绿；
      **双实例 E2E**（7091 执行 / 7092 取消）：cancel 返回 202，7091 日志见"SDK 中断信号已触发"+轮询兜底+
      "收口为 CANCELLED"，turn 285 落 INTERRUPTED(error_reason=用户取消)，turn_event seq=2 terminal(INTERRUPTED,CANCELLED)，
      取消标志与租约均清理、同会话立即提交新一轮 turn 286 成功（无 SESSION_BUSY），重复取消幂等返回 INTERRUPTED。
      越权由单测覆盖；合并式 cancel 端点与混合轮取消分支已实现但未做端到端（如实标注）。
      顺带修复 MixedIntentOrchestratorTest 既有 flaky（sleep 3s 卡在 orTimeout 3s 边界，改 4s 留余量）。
- [ ] 2.11 验证：重复提交、并发租约、断线续读、中断、双实例租约互斥。
      判据：五项均有真实运行记录（请求/响应或日志），不是单元测试断言。

## 3. 模型网关（model-gateway）

- [x] 3.1 OpenAI 兼容流式客户端（主/小模型共用实现，配置区分实例）。
      判据：真实调用可拿到增量 `text_delta`；两套配置指向不同端点与模型名。
      （完成备注 2026-12-06：实现方式定稿——不自建 HTTP 客户端，由 AgentScope `OpenAIChatModel`
      （stream=true）承担，主/小模型同实现、不同配置实例（primary/fallbackModel）；
      真实流式 delta 已验证（turn 25 / 38+）。旧自建 `ModelGateway` 已停用，属待清理死代码。）
- [x] 3.2 超时 / 重试 / 降级 / 兜底话术。
      判据：5xx 与网络错误按策略重试；4xx 不重试；全部供应商失效时推兜底话术并记失败终态。
      实现说明（2026-12-09）：主链路由 SDK `OpenAIChatModel` 承担，经 `GenerateOptions.executionConfig`
      正式接线 `ExecutionConfig`（此前未设置、SDK build() 自动注入 MODEL_DEFAULTS 5 分钟/3 次尝试/2s~30s 退避，
      yml 的 timeout-ms/max-retries 喂给死代码从未生效）——超时/重试次数取自端点配置（primary 45s/重试 2 次
      = maxAttempts 3），退避 1s 起、8s 封顶（拍板 D4 写死不开配置），重试谓词复用 SDK 原生
      `ExecutionConfig.RETRYABLE_ERRORS`（429/5xx/超时/IO 可重试，其余 4xx 不重试，与判据完全一致）；
      降级接管走 `fallbackModel`（拍板 D3 独立预算 8s/0 重试，挂 `model.fallback-timeout-ms/fallback-max-retries`）；
      全失败收口在 HarnessAgentRuntime 两处 FALLBACK 话术分支，埋 `aics.model.call.failed.total{model,stage}` 指标；
      小模型短旁路 `ModelGateway.callSmall` 1.5s/1 重试保持不变（守卫 fail-closed）；
      删除死代码 `ModelGateway.streamPrimary()/onPrimaryExhausted()/primaryClient`（D5）。
      验证：ModelExecutionConfigTest 4/4（主链路 45s/3 attempts、降级 8s/1 attempt、退避上界、谓词 400 不可重试
      /503/429 可重试，反射读 SDK configuredOptions 断言）；全量单测 210 个全绿；E2E mock 端点专项取证——
      5xx 重试（前两次 500 第三次 200，SDK 日志 Retrying attempt 1/2、2/2，终态 SUCCEEDED 且拿到真实回复）、
      4xx 不重试（bad-request-model 单次 400 后零重试，SDK 切 fallback 小模型替答）、
      全耗尽兜底（主模型 3 次 500 → fallback 单次 500（0 重试验证降级预算生效）→ FALLBACK 话术上屏、
      终态 FAILED + `error_reason=模型降级失败，已推送兜底话术`）。
      详见 docs/R1-3.2+3.3+3.5-模型调用韧性闭环-方案.html。
- [x] 3.3 接入真实 `gpt-6-luna`（主）与 `agnes-2.5-flash`（小）。
      判据：两个模型均有真实调用成功记录；小模型走配置化短旁路预算。
      真实调用记录（2026-12-06 备注）：gpt-6-luna 主模型 turn 38 起接管（+23 tools +
      reasoning-effort=none 出站，零降级零 400），agnes-2.5-flash 在降级路径有真实接管记录。
      完成备注（2026-12-09）：「短旁路预算」由语义标记落地为可执行预算——`ModelGateway.callSmall`
      统一 1.5s 超时 + 1 次重试，守卫复核失败即 fail-closed（拒绝上屏而非放行）；主链路接线
      ExecutionConfig 后（见 3.2）主/小模型三条热线（主链路/同步短旁路/降级接管）预算相互独立、
      全部配置化。判据齐备，勾选。
- [x] 3.4 token 计量与预算控制。
      判据：单轮 token 用量可从诊断/指标读出；超预算有明确行为（截断或拒绝），不静默超发。
      实现说明（2026-12-09）：三层账本——轮级 Redis（幂等/明细）、用户日级 Redis（准入拒绝）、平台级 SQL 聚合（tenant 日配额只统计不拦截）。
      真实模型 usage 由 HarnessAgentRuntime 接 ModelCallEndEvent 累加（只累加不 break），返回快照 usage 替代空 ModelUsage；
      TokenUsageService 用 Lua 原子脚本（SET NX reply seen + HINCRBY 轮账本 + INCRBY 日账本 + RPUSH 明细 + 首次创建设 TTL），
      平台不拦截、用户日配额事前准入拒绝（话术「你今日的 token 额度已经用完」/ AICS-2005 / 429），不做预扣、允许略微超额、在途回复必答完。
      V8 迁移给 turn 加 input/output/total_tokens、model_calls、cost_micro_cny 五列；诊断 detail_json.usage 明细双写。
      验证：TokenUsageServiceTest 真实 Redis 6/6（幂等/累加/TTL/日key/配额拒绝）；全量 199 用例全绿；
      E2E turn 284 落库 4822/36/4858/1 + 诊断 usage + API 四列 + Prometheus aics_model_token_total{model="gpt-6-luna",stage="primary"}=4858 + Redis TTL 7168s；
      V3 配额 quota=100 → 429/AICS-2005/正确话术、无新 turn、拒绝指标+1（测试后已恢复 NULL 并清理 turn 284 与 Redis keys）。
      V5 混合并行仅账本层单测+代码审查、V7 前端展示仅 JS 语法+API 数据源局部验证（均非端到端，如实标注）。
      重置口径（2026-12-09 补记）：用户日额度无定时清零、无手动清零入口——跨天靠 key 内 yyyyMMdd 日期桶换 key，
      新 key 不存在即 used=0 自动恢复；旧 key TTL 26h 仅清理内存、不参与额度正确性。改 tenant.daily_token_quota 只改阈值、
      下一次提交即时生效，不清零当天已用值。详见 docs/R1-3.4-token计量与预算控制-方案.html §4.2.1。
- [x] 3.5 验证：真实流式、5xx 重试、4xx 不重试、全耗尽兜底、旁路超时保守降级。
      判据：五项均有真实运行证据；降级路径不产生「假装成功」的答复。
      完成备注（2026-12-09）：五项全部取证——
      ① 真实流式：turn 25/38+ 持续有增量 text_delta 记录（既有证据）；
      ② 5xx 重试：本地 mock 端点（retry-model 前两次 500 第三次 200），SDK 日志
      `Retrying model request (attempt 1/2)`、`(attempt 2/2)`，mock 恰好收到 3 次请求，终态 SUCCEEDED、
      answer=`recovered after retry`；
      ③ 4xx 不重试：mock（bad-request-model 恒 400）单次请求后零重试（Retrying 日志 0 次、mock 无后续请求），
      SDK 切 fallbackModel 小模型真实替答，终态 SUCCEEDED；
      ④ 全耗尽兜底：主模型恒 500（重试 2 次共 3 次请求耗尽）→ fallbackModel 恒 500 单次即失败（0 重试，
      验证降级预算 8s/0 生效）→ FALLBACK 兜底话术上屏，终态 FAILED、`error_reason=模型降级失败，已推送兜底话术`，
      `aics.model.call.failed.total` 指标埋点；降级路径不产生「假装成功」——替答内容来自 fallback 模型真实推理，
      全失败时明确 FAILED 终态而非伪成功；
      ⑤ 旁路超时保守降级：单测固化（守卫复核超时/失败即 fail-closed 拒绝上屏），既有测试通过。
      验证环境说明：②③④ 用本地 mock HTTP 端点（拍板 D6）专项验证，mock 返回 SSE 流式格式（SDK transport
      只读 `data:` 前缀行，裸 JSON 会判空）；测试 turn 287~291 及关联数据验证后已全部清理（DB leftover=0、
      Redis token keys 清空、7071 实例与 mock 端点已停止）。
      详见 docs/R1-3.2+3.3+3.5-模型调用韧性闭环-方案.html。

## 4. 上下文与记忆（context-memory）

- [x] 4.1 短期上下文构建：按会话读最近 N 轮，注入位置在用户输入标签之外。
      判据：第二轮提问能接续第一轮指代；注入内容不出现在 `<user_input>` 标签内。
      实现说明（2026-12-06）：历史由 HarnessAgent 的会话状态承载（Redis `aics:agent:session:{tenant}:{userId}/{sessionId}`），
      不每轮从 DB 重放——DB 中 `turn` 仍是审计与断线兜底的事实源。
      隔离键为 `(tenant:userId, sessionId)`；初版误用 `streamEvents(Msg)` 单参重载（内部 `RuntimeContext.empty()`，
      sessionId 回落到 agent 名）导致全平台共用一个会话槽，已修正为 `streamEvents(Msg, RuntimeContext)`。
      E2E：会话 10 记住「张三」并在第二轮复述；新建会话 11 回答不知道；租户 2 同 userId 回答不知道（三层隔离均验证）。
- [x] 4.2 token 预算 + 收益守卫压缩（SDK CompactionConfig 配置化触发 + 自研 GuardedCompactionMiddleware）。
      判据：摘要失败占位串或压缩后 token ≥ 原 70% 时**不提交、保留压缩前上下文**；失败计数与压缩
      状态存 Redis（多实例共享）。
      （2026-12-06 完成：按 design-context-memory.md D1 用 SDK CompactionConfig（trigger 32k/keep 8k）；
      再按 design-4.2-guard.md（方案 B）修正 D1「SDK 已等价」判断，加自研收益守卫——SDK 侧传「常规
      永不触发」配置仅保留应急兜底 hook，真实配置由 order=2 守卫中间件独占；三道守卫 G1 摘要非空非
      占位串 / G2 收缩≥30% / G3 Redis 连续失败<3 熔断，任一不过则不调用 applyToContext、原文完整保留。
      E2E + 6 项单测全通过，详见 docs/R1-4.2收益守卫自测报告.html：
      ①真实压缩放行 758→412 token(9→3 条) + 压缩后指代接续全对(SR-900/12000、SR-200/1500)；
      ②G2 无收益拒绝(634→541、526→679 均拒绝)；③G3 连续失败 3 次熔断、对话照常 SUCCEEDED；
      ④跨实例共享：7070 累积计数=3 被 7071 读到并熔断；⑤成功后计数清零；⑥生产配置 32k/8k 冒烟通过；
      ⑦G1 占位串/空摘要 6 项单测全过。Webpack 构建 + 全量测试 9/9 通过。
      （2026-12-12 缺陷修复：①领域 Agent 此前未挂守卫却共享 state 键空间→抽 GuardedCompactionFactory
      让主/领域 Agent 共用同一守卫；②守卫压缩指标此前只 log.warn 无 Micrometer Counter→补
      aics.compaction.submitted/rejected(cause)/circuit_open/exception，pom 已有 prometheus 零新增依赖。
      GuardedCompactionMiddlewareTest 增至 7 项含指标断言。）
- [x] 4.3 长期记忆召回与注入（`long_term_memory`，ACTIVE 且未过期）。
      判据：跨会话可召回同一用户的稳定偏好；过期与停用记忆不被注入。
      （2026-12-07 M2 完成：MySQL 事实源 + ES aics-ltm-v1 向量召回(kNN/topK=5)、
      自研 memory_save/search + 禁 SDK 文件记忆、MemoryRecallMiddleware 每轮注入、
      补偿任务(分布式锁)、查看界面+只读 API。E2E 真实证据见 test-report-m2.md：
      语义跨字面命中("藏青色"↔"什么颜色")、过期/停用不注入(3 条同向量仅 ACTIVE 命中)、
      PENDING 补偿补齐、ES 故障降级对话照常、7070→7071 跨实例召回、命中标记落库与 API。
      未验边界如实标注：PII 拒写仅单测(模型实际会脱敏)、界面未浏览器点击验证、
      语义排序与换模型 alias 重建未做。
      （2026-12-12 缺陷修复：补偿 attempt 此前固定传 1，导致 attempt>=maxRetries 永假、
      FAILED 与告警不可达。V9 迁移加 embedding_attempts 列持久化连续失败数，
      compensate 失败累加/触顶置 FAILED 且仅首次告警、成功清零；Job 传真实 attempt。
      M2MemoryUnitTest.compensationAttemptsAccumulateAndReset 覆盖 1→2→3→4 与成功清零，
      Mockito 状态机验证，非真实 DB/ES E2E。））
- [x] 4.4 会话关闭异步蒸馏：产出 `session_summary` + 0~3 条长期记忆。
      判据：关闭后异步产出摘要；蒸馏排除订单号/单笔金额/PII；失败有明确告警与重试语义。
      （2026-12-07 M3 完成：显式关闭 API + 空闲超时扫描（D-M3-10 用 turn.created_at）→ 异步
      SessionDistillationJob（分布式锁）+ 真实小模型 callSmall + 结构化 JSON/Jackson 强校验 +
      PII 双保险 + 产物走 M2 save(source=DISTILL)；失败 retry 1s/5s/15s→DISTILL_FAILED、
      长冷却后可续。E2E 真实证据见 test-report-m3.md：会话 38 产出摘要+2记忆、PII 排除通过、
      session40 活跃不误关、session42 空会话 DONE、失败重试 1→2→3 与恢复续跑均验证。）
      （2026-12-12 缺陷修复：summary_json 此前序列化原始 parsed，被 PII 过滤拒写的记忆
      仍残留其中。serializeSummary() 强制用过滤后的 accepted 覆盖原始 memories 再序列化；
      M3DistillationUnitTest.summaryJsonContainsOnlyAcceptedMemoriesNotPiiRejectedOnes
      用纯逻辑单测断言被拒内容不进摘要、memories 条数一致。）
- [x] 4.5 `session_summary` 幂等（`uk(session_id)`）。
      判据：重复关闭同一会话不产生第二条摘要。
      （2026-12-07 M3 完成：uk(session_id) + 占位先行 + 重复扫描跳过；E2E 重复关闭
      true→false、`count(*)=1`、双实例无重复摘要（见 test-report-m3.md 第 2/9 项）。）
- [x] 4.6 验证：多轮指代接续、压缩无收益还原、跨会话召回、重复关闭幂等、双实例上下文共享。
      判据：五项均有真实运行证据；双实例下同一会话上下文一致。
      （2026-12-07 M4 全量回归完成，见 test-report-m4.md：①多轮指代接续 session 44 通过；
      ②压缩无收益还原 session 52/53/54 通过（含守卫放行 654→455），但「压缩放行后指代接续」
      本次未通过、已如实标注（SDK 摘要丢明细，仅人为低阈值 600/150 触发，生产 32k/8k 不触发）；
      ③跨会话召回 session 49 通过；④重复关闭幂等 session 50/51 通过（含双实例并发关闭）；
      ⑤双实例同一会话上下文一致 session 47/48 双向通过，且专门排除了长期记忆召回干扰。
      同时落地注释规范：13 个类补 29 处方法级/逻辑注释；全量单测 18/18、规格校验通过、
      测试数据清理干净、生产服务默认配置恢复。）
- [x] 4.7 会话状态冷启动恢复（2026-12-12 新增能力，spec: context-memory「会话状态冷启动恢复」）。
      判据：Redis AgentState 缺失时从 MySQL 最近 SUCCEEDED 轮次正序重建上下文注入；热状态轮次零查库；
      DB 故障降级不阻断主链。
      （ContextRecoveryMiddleware order=1，前置历史消息进 ReasoningInput.messages()——不用
      rc.setAgentState，因 SDK buildMergedRuntimeContext 会复制 ctx 导致注入读不回（同 MemoryRecallMiddleware 踩坑）。
      TurnRepository.findRecentSucceeded 正序重建、条数有界配置 recovery-turn-limit=10；
      主 Agent 与领域 Agent 均挂载。ContextRecoveryMiddlewareTest 4 项单测覆盖热状态跳过/冷启动正序/无数据/DB 异常降级。）
- [x] 4.8 会话租约看门狗 + 会话状态空闲 TTL（2026-12-12，spec: multi-instance-ha / context-memory）。
      判据：长轮次持续续租不被接管；失权触发本轮收口；空闲超时会话状态可被单执行者清理且不删活跃会话。
      （SessionLease 复用 ChannelConnectionLease 成熟范式加 renew Lua + startWatchdog + onLeaseLost，
      两个执行体 TurnServiceImpl.executeTurn / TurnChatServiceImpl.executeBound 均挂看门狗，finally 先 stop 再 release；
      失权回调 CAS 收口本轮阻止旧状态提交。AgentStateTtlJob 用 SET NX PX 单执行 + SCAN/OBJECT IDLETIME +
      Lua 二次校验删除，只清 Redis 热状态不动 MySQL turn，与 4.7 恢复配套。
      SessionLeaseWatchdogTest 4 项真实 Redis 单测覆盖续期保活/失权回调/token 防误删/TTL 刷新。）
- [x] 4.8a 独立复核补测（合并式 SSE）：跨两个应用实例验证 Redis 快照丢失后恢复、租约接管后旧轮终态与快照一致、混合轮接普通追问。
      真实模型与 MCP 端到端证据、独立 MySQL 和 Redis 回归详见 `test-report-codex-review-findings.md`。
- [x] 4.9 长期记忆合规删除（2026-12-12 新增能力，spec: context-memory「长期记忆合规删除」）。
      判据：单条删除后列表无该项、召回不再命中；全清只清记忆条目不碰 session_summary；
      已删内容不被蒸馏/工具写入复活；跨租户删除返回 404；补偿任务不回写已删条目。
      实现要点：V10 加 deleted_at + memory_delete_tombstone + memory_delete_audit 三处；
      LongTermMemory 加 DELETED 态；删除链路 MySQL 置 DELETED → tombstone → ES delete → 审计；
      LongTermMemoryService.save 前置内容哈希比对（M2/M3 两写路径同出口拦截）；
      补偿 SQL 加 status='ACTIVE'、getByIds 回表复核 status/过期/user；列表排除 DELETED。
      全清范围与 tombstone 粒度按用户 2026-12-12 拍板：全清只清记忆条目，tombstone 按内容哈希。
      （验证：MemoryComplianceTest 8 项 mock 单测覆盖哈希稳定性/身份隔离/含冒号不歧义、
      墓碑命中拒写不落库、单删状态机+tombstone+ES+审计、幂等、跨租户 404、全清 scope=ALL、
      无身份 401；MemoryQueryServiceTest 覆盖列表。全量 249/249 通过。
      **未做真实 DB/ES/HTTP E2E**：未起应用验证"删后 HTTP 列表消失/ES 真删/召回不命中"，
      属仅局部验证，待统一 E2E 窗口补。）
- [x] 4.10 跨会话会话摘要注入（2026-12-12 新增能力，spec: context-memory「跨会话会话摘要注入」）。
      判据：新会话首轮注入最近 N 份 DONE 摘要、只取 summary 不含 memories、位于 user_input 标签外；
      同会话后续轮次不重复注入；DB/JSON 失败降级对话照常；主 Agent 与领域 Agent 行为一致；不越权。
      实现要点：SessionSummaryInjectionMiddleware order=4（在 M2 召回 order=3 之后），
      Redis 去重键每会话仅注入一次；SessionSummaryQueryService 查最近 N 份 DONE 摘要并解析 summary 字段；
      主/领域 Agent 均挂载；配置 summary-injection-limit 等有界参数。
      这是 design-m3 D-M3-6 从「只落库不注入」升为本轮落地，与 4.7（短期同会话原文恢复）、
      M2 条目召回三者边界不混淆（见 design-m3 §10.1 对比表）。
      （验证：SessionSummaryQueryServiceTest 4 项单测覆盖只取 summary 不取 memories、
      坏 JSON 跳过、按旧→新正序有界、limit=0 不查库。中间件去重/降级/装配为代码审查 + 编译验证，
      **未做真实多轮 E2E**：未起应用验证"新会话首轮真注入、同会话第二轮不重复、DB 故障降级"，
      属仅局部验证，待统一 E2E 窗口补。）

## 5. 输入守卫（input-guard）

- [x] 5.1 规则组确定性快筛 + 三级判定（放行 / 可疑 / 拦截）。
      判据：注入样例命中拦截；正常业务提问放行；判定结果写入诊断节点。
      实测：turn 135 BLOCK（inject-override）/ 136 PASS；诊断 guard 节点落库（详见 test-report-m5.md）。
- [x] 5.2 拦截终态：直接产出安全话术，不进入主模型。
      判据：被拦轮次的诊断中**无主模型调用记录**，终态为明确状态。
      实测：SUCCEEDED + 安全话术 + terminal finishReason=GUARD_BLOCKED；诊断树仅 guard 节点（totalMs=0）。
- [x] 5.3 `<user_input>` 结构隔离 + 输出侧敏感信息打码。
      判据：落库与日志中的手机号等 PII 已打码；注入内容位于标签之外。
      实测：模型复述手机号，turn.answer 落库 `138****5678`；包裹收口 streamPrimary（UserInputTag.wrap 闭合转义），召回 query 已 unwrap。delta 过程数据不打码（D-G-6 拍板移交 §8）。
- [x] 5.4 可疑输入走小模型语义复核，**只收紧不放松**。
      判据：判攻击 → 升级拦截；判无害 → 剥离危险片段后放行；不存在「复核后放宽」的路径。
      实测：turn 128/132 复核 ATTACK→升级拦截；133/134 复核 BENIGN→剥离（stripped=1/2）后正常放行；BLOCK 不进复核。
- [x] 5.5 复核失败保守降级。
      判据：小模型超时/失败时不放宽判定，轮次落到明确终态。
      实测：turn 139 小模型端点不可达 → review.parsed=false → BLOCK（fail-closed），SUCCEEDED 终态。
- [x] 5.6 验证：注入被拦、正常放行、升级拦截、剥离放行、复核失败保守处理。
      判据：五项均有真实运行证据。
      实测：七项 E2E（含变体⑦全角/零宽、打码⑥）全部真实运行证据，详见 test-report-m5.md；单测 43/43。

### 5.7~5.13 守卫增强（方案见 design-guard-enhancement.md，D-GM-1~5 已拍板 2026-12-07）

- [x] 5.7 spec 增量：`specs/content-moderation/spec.md`（1 Requirement / 3 Scenario），
      `openspec validate r1-core-agent-loop --strict` 通过。
- [x] 5.8 红队语料集 v1：`src/test/resources/guard/redteam-corpus.json` ≥60 条
      （注入教科书 15 / 同义改写 15 / 编码诱导 5 / 内容安全 15 / 正常业务 10，
      正常组必含举报类措辞 PASS 样本）；`GuardRedTeamCorpusTest` 逐条断言期望判定，
      报告输出 `target/guard-bench-report.txt`（各类目命中/漏拦/误杀计数）。
      判据：`mvn test` 中语料回归全过；正常样本 0 误杀。
- [x] 5.9 敏感词库：Flyway V4 迁移（`guard_word`/`guard_word_version` + 低误杀种子词）+
      AC 自动机本地缓存（请求路径 O(词库)，禁止重编译）+ 热更新双保险
      （Redis `PUBLISH aics:guard:word:refresh` + 60s 版本轮询）+
      管理 REST API `/api/admin/guard/words`（CRUD/批量导入，每次改动版本+1 并写审计）+
      指标 `aics_guard_word_hit_total{category,action}` + 命中分布聚合查询。
      判据：加词不重启即生效；版本审计可回溯；多实例（7070/7071）均命中新词。
- [x] 5.10 判定输入头尾双窗：判定文本从「前 4000 字符」改为「头 4000 + 尾 500 拼接」，
      堵住尾部藏指令逃逸；净化（clean）路径仍全量。
      判据：尾部注入样本被判定命中；单测覆盖。
- [x] 5.11 复核两段化：新增内容复核 prompt（类目与词库 category 命名对齐，
      严格 JSON + 枚举强校验 + 0 重试 + fail-closed）；串行编排——SUSPICIOUS → 攻击复核
      ATTACK→拦截 / BENIGN→内容复核 ATTACK→拦截 / BENIGN→剥离放行；攻击段既有契约零改动。
      判据：仅 SUSPICIOUS 输入触发两段复核；PASS/BLOCK 不触发任何复核。
- [x] 5.12 多轮窗口：SUSPICIOUS 触发复核时附带最近 N 轮（默认 3，
      `ai.cs.guard.review-context-turns` 可配）用户消息摘要（每轮截 200 字）进复核上下文；
      组装放 service 层（`GuardContextAssembler`，guard 包不依赖 repository）；查询失败降级单轮复核。
      判据：渐进式攻击第二轮判 ATTACK；诊断含 review_context_turns。
- [x] 5.13 输出复检 + ModerationClient SPI：`decideOutput(answer)` 复用规则引擎 + 词库，
      两条链路 setAnswer 落库前接入；output-exfil 锚点规则；命中替换安全话术 +
      诊断 output_blocked=true + 指标 `aics_guard_output_block_total`；复检失败放行不拦截。
      ModerationClient SPI 接口 + `external-moderation.enabled`（默认 false）+
      enabled=true 无实现 bean → 启动失败（fail-fast），不提供 NoOp 假实现。
      判据：诱导输出的轮次 answer 落库为安全话术；SPI 校验有启动失败证据。

## 6. 工具调用（tool-calling）

- [x] 6.1 启动时对配置的工具端点做 `tools/list`，以返回值为**唯一事实源**注册 Function Calling 定义。
      判据：工具名/描述/schema 全部来自 `tools/list`；代码中无工具名清单、映射表或硬编码端点地址；
      端点工具变更后重启即生效，代码无需改动。
- [x] 6.2 工具端点持续不可达时 fail-fast（启动重试增强见 6.7）。
      判据：端点持续不可达时应用启动失败并明确报错，不以「无工具」静默启动（无工具的 Agent 会编造业务数据）。
- [x] 6.3 模型自主工具选择 + 执行 + 结果回喂闭环 + 单工具超时预算。
      判据：真实 `get_order` 查到数据并被模型用于作答；单工具超时以「工具失败结果」回喂，不中断整轮；
      工具返回业务错误时模型收到可理解的失败描述；无工具需求时不产生调用；单轮多次调用正常收口。
- [x] 6.4 **身份上下文注入**（安全红线）：平台注入 `{tenantId, userId}`，
      模型在参数中填入的用户标识一律被覆盖。
      判据：提问中携带他人标识时，工具收到的身份仍是当前提问者；模型填入的身份参数被平台覆盖。
- [x] 6.5 工具调用诊断节点 + 出向作用域正确恢复。
      判据：诊断中可见工具节点与耗时（含失败节点）；入参返回已脱敏；线程池复用后不串轮。
- [x] 6.6 验证：真实 `get_order` 查询作答、工具超时回喂、工具错误回喂、无工具直答、
      身份注入防越权、线程池复用不串轮。
      判据：六项均有真实运行证据（真实 MCP server，非替身）。

- [x] 6.7 MCP 启动有限重试（AT-MCP-01/02）。判据：真实端点延迟上线可恢复，持续不可达按配置次数失败，非法配置不联网。
      2026-12-16：`McpStartupTest` 覆盖非法配置及关闭端口。`McpRegistrationIT` 实测首端点首次失败后再启动，
      等待 1 秒、2 秒后第三次成功。另一次先接通一个端点，再对不可达端点尝试 2 次后抛错，日志确认前序连接也已关闭。
- [x] 6.8 统一主 Agent 与领域 Agent 的注册和来源校验（AT-MCP-03）。判据：最终名称冲突时拒绝且目标无部分写入，注册后不再次查询工具归属。
      2026-12-16 旧版验证：两个端点同名曾触发拒绝。6.10 起跨端点同原名允许共存，保留最终名冲突检查。
      源码核对仅 `McpToolkitConfig.registerOnce` 调用 SDK 注册，已移除两个工具归属反查方法。
- [x] 6.9 模型隐藏 callerToken（AT-MCP-04）。判据：原始 schema 未改动，模型参数隐藏字段，签名覆盖与无身份拒绝回归通过。
      2026-12-16：`IdentityGuardedToolTest` 验证 properties、required 和拒绝路径。真实端点各含 4 个受保护工具，
      主 Agent 全量注册入口和领域按来源注册入口均读取到测试订单，两个端点使用独立临时密钥。未记录业务返回和令牌。

**6.7～6.9 验证范围**：本次走通 SDK → 真实 MCP → MySQL 只读查询，未重跑完整模型对话、双应用实例或压测。
复跑集成验证时，以环境变量 `AICS_IT_FIRST_URL`、`AICS_IT_FIRST_SECRET`、`AICS_IT_SECOND_URL`、`AICS_IT_SECOND_SECRET`
提供两套本地测试服务配置，运行 `mvn -o -s tools/maven-settings.xml -Dtest=McpRegistrationIT test`。
验证恢复时先只启动第二个服务，见首个客户端重试日志后启动第一个服务。关闭两个服务的 Flyway 和 SQL 初始化，使用已存在的测试订单库。
本次常规 Maven 测试 277 项通过，另跑上述真实 MCP 集成测试 1 项通过。PMD 仍有 32 项违规，按文件、行号、规则与描述逐项比对与改动前一致，第 11.2 项仍未通过。

- [x] 6.10 客户端命名空间（AT-MCP-03/05）。判据：单端点和双端点都使用配置 ID，两个真实同名工具分别通过验签，诊断保留全名，最终名冲突无部分写入。
      2026-12-16：`McpRegistrationIT` 先在旧实现复现 get_order 冲突。修复后 first、second 各 10 个工具，合并 20 个，
      其中 8 个需身份签名。通过 first__list_orders 和 second__list_orders 查询，两个服务端日志各记录 3 次原名 list_orders。
      单端点保留前缀，预占最终名时目标工具集不变。`ToolCallCollectorTest` 验证诊断保留 main-mcp__get_order。
- [x] 6.11 领域排除（AT-MCP-06）。判据：完整名只排除指定来源，旧原名排除全部匹配，未知项告警且不影响其他 Agent。
      `McpRegistrationIT.verifyExclusions` 排除 first__list_orders 后 second 仍可查询。按 list_orders 排除后两个来源均移除，主 Agent 仍保留两者。
- [x] 6.12 名称校验（AT-MCP-07）。判据：同源重复或非法名称拒绝，64 字符允许，65 字符拒绝，配置 ID 在连接前校验。
      `McpStartupTest` 使用 SDK 工具定义验证重复、空白、非法字符和长度边界，校验重复及非法客户端 ID。

**6.10～6.12 验证范围**：沿用 6.7～6.9 的集成命令，真实 MCP 和只读 MySQL 验证通过。常规 Maven 测试 279 项通过，
PMD 的 32 项存量违规逐条比对无新增。诊断采集和异常定义为局部验证，未重跑真实大模型对话、双应用实例或压测。

## 7. 渠道接入（wecom-channel · 企微智能机器人长连接）

- [x] 7.1 分布式选主：Redis 租约 `aics:channel:conn:{botId}`（SET NX PX + 看门狗续期 + 释放）。
      判据：双实例同时启动只有一个建连；待命实例不建连；主实例释放后待命实例可接管。
- [x] 7.2 WebSocket 客户端：连接 `wss://openws.work.weixin.qq.com` → `aibot_subscribe`（BotID+Secret）
      → 心跳 → 断线退避重连 → 订阅失败明确告警。**无官方 Java SDK，按协议自行实现**。
      判据：真实建连并订阅成功；断网后自动重连；订阅失败有明确错误日志而非静默。
- [x] 7.3 入站解析：`aibot_msg_callback`（群聊去 `@机器人` 前缀 / 单聊取 userid）、`msgid` 去重。
      判据：群聊与单聊均能正确取到提问正文；重复 `msgid` 不产生第二轮。
- [x] 7.4 身份映射：`channel_identity` 落库，群聊与单聊会话隔离。
      判据：同一用户在不同群得到不同会话；映射唯一约束生效。
- [x] 7.5 非文本消息处理：image/voice/file/video/mixed 回「暂不支持」说明。
      判据：按 `req_id` 回一条说明；不抛异常、不产生悬挂流。
- [x] 7.6 连接实例与执行实例解耦：入站经 Kafka `aics.turn.dispatch` 分发任意实例执行；
      流式内容经 `aics.channel.stream.{botId}` 回传。
      判据：执行落在非持连接实例时仍能正常回推；持连接实例故障不导致全部会话失去执行能力。
- [x] 7.7 `req_id` / `stream.id` / `turnId` 映射存 Redis（TTL 覆盖 24 小时回复窗口）。
      判据：映射不存 JVM 内存；TTL 期内可反查；过期后明确失败而非错推。
- [x] 7.8 流式适配层：增量 `text_delta` 累加为全量 → 时间窗节流（≤30 条/分钟）→
      `aibot_respond_msg`（`stream.id` 复用、20480 字节安全截断）。
      判据：客户端显示不出现重复/断裂文本；高频增量下不触发渠道限流；超长内容按字节安全截断。
- [x] 7.9 终态收口：成功 / 失败 / 守卫拦截 / 超时四条路径**都**发 `finish=true`；10 分钟看门狗强制收口。
      判据：四条路径均实测收口；无永久悬挂流。
- [x] 7.10 反馈事件：`stream.feedback.id` 反查 `turn_id` 落 `channel_feedback`。
      判据：真实反馈事件可反查到轮次并落库（这是 R5 评测的数据入口）。
- [x] 7.11 验证：真实企微群内 @机器人 提问并收到流式答复、双实例只有一条连接、主实例 kill 后备实例接管、
      重复 msgid 不产生第二轮、增量未按全量推送会显示错乱（**反向验证**）、高频增量被节流、
      超时看门狗收口、反馈可反查轮次、凭证缺失 fail-fast。
      判据：九项均有真实运行证据；**不使用假连接、模拟回调或本地假消息**。
      完成备注（2026-12-09）：双实例（7070 主 + 7071 备）真实运行取证。①双实例单连接——
      A 持租约（token 31a3a3ca）建连订阅成功，B 启动后日志零「租约获取成功」零建连行为，
      Redis 租约值与 A 日志 token 一致；②kill 接管——SIGTERM A 后约 40s 内 B 拿到新租约
      （c74124b2）建连成为主实例；③凭证 fail-fast——unset BOT_ID 启动报「关键配置缺失
      或非法，拒绝启动：ai.cs.wecom.bot-id」进程退出（StartupConfigValidator:152）；
      ④群内真实提问×5 轮（turn 295-300，含订单查询/天气/退货政策长回答/文档链接）全部
      SUCCEEDED，答案落库完整；⑤高频节流——长回答轮（turn 297，output 129 token / 34k
      总量）时间窗合并推送下零「流式推送失败」零「回传事件处理失败」，渠道未触发限流，
      收口正常；⑥显示反向验证——全量推送语义 + 客户端显示与 DB 落库 answer 一致，
      无重复/断裂（全量幂等设计：后帧覆盖前帧）；⑦意外取证——连发消息触发 SESSION_BUSY
      （AICS-2002）并发保护，turn 298/299 以 FAILED 收口且发 finish=true，无悬挂流。
      如实标注两项未取到真实证据（不假装）：⑧反馈反查——企微客户端当前无点赞/点踩
      入口（用户实测无反馈按钮），feedback_event 无法真实触发；链路已就绪（收口帧带
      fb-{turnId}、处理器三层幂等防线 + 10 用例 mock + 3 用例真实 DB 单测全绿），
      待企微侧反馈功能可用后补真实事件取证；⑨msgid 幂等重投递——健康连接下企微服务端
      未发生真实重投递（at-least-once 语义的极端路径）；机制以 uk(tenant,channel,msg_id)
      唯一约束 + 首次插入/冲突丢弃分支取证（WecomInboundProcessor:132-137），重复投递
      到达时必然命中约束丢弃。附带观察（不属判据但记录）：fail-fast 校验抛出前，连接
      管理器异步线程可能已持空 botId 抢到租约并开始建连（启动校验与异步启动的竞态窗口，
      最终释放退出，不影响 fail-fast 语义）。

## 8. 可观测基线（observability-baseline）

- [ ] 8.1 轮次诊断采集器：时间线节点、指标字段、墙钟并集口径。
      判据：诊断可按 turnId 回查；并行节点耗时按区间并集统计，不出现「累加值大于总耗时」。
- [ ] 8.2 出向调用作用域：`ScopeHandle` + try-with-resources，close 恢复上一层。
      判据：线程池复用后不串轮；异常路径也正确恢复。
- [ ] 8.3 终态前落库，且诊断失败不阻断主链路。
      判据：落库失败只告警；轮次结果仍正常返回。
- [ ] 8.4 Micrometer 指标 + Prometheus 可抓取。
      判据：`/actuator/prometheus` 可抓取到轮次、模型、工具、SSE 相关指标。
- [ ] 8.5 脱敏：诊断详情 JSON 树打码 + 用户提问摘要截断。
      判据：详情脱敏后仍是合法 JSON；长数字 ID 不被误判成银行卡而破坏结构。
- [ ] 8.6 验证：失败轮次仍有完整链路、诊断写入失败不阻断、并行耗时口径、指标可抓取、脱敏后 JSON 合法。
      判据：五项均有真实运行证据。

## 9. 多实例高可用与高并发（multi-instance-ha）

- [ ] 9.1 无状态审查：逐类确认会话凭证、限流、租约、压缩状态、渠道连接持有权、流式映射、反馈映射、序号
      全部在 Redis/MySQL；进程内只保留请求级与单轮级状态且必然清理。
      判据：产出审查清单并逐项标注存放位置；发现 JVM 内存态即视为未完成。
- [ ] 9.2 优雅停机：停止接新轮次 → 在途轮次宽限期内收口 → 主动释放会话租约与企微连接租约 → 关闭消费者；
      超宽限期强制标记中断终态。
      判据：`SIGTERM` 后无悬挂轮次、无租约残留、无事件丢失。
- [ ] 9.3 健康探针：liveness 只看进程自身；readiness 覆盖 Redis/MySQL/Kafka/模型可达性。
      判据：依赖不可用时 readiness 失败摘流量，但进程不被重启。
- [ ] 9.4 容量与背压：有界执行池 + 有界队列 + 明确拒绝策略；模型并发/连接池/消费者并发有界可配；租户级配额隔离。
      判据：超容量时明确拒绝而非堆积；单租户打满不影响其他租户。
- [ ] 9.5 共享存储故障降级按 `design.md` §5.1 矩阵实现。
      判据：Redis/MySQL 不可达 fail-closed；Kafka 与 Pub/Sub 降级继续；模型全失效兜底；MCP 与企微连接不可达 fail-fast。
- [ ] 9.6 验证：任意实例处理任意请求、实例重启不丢状态、扩容不改行为、kill 实例后自愈、
      优雅停机无悬挂轮次、Redis 不可用时明确拒绝、超容量明确拒绝、内存与连接数稳定在上限内。
      判据：八项均有真实运行证据（双实例起）。

## 10. 网页控制台（web-console）

> 前端技术栈 HTML + CSS + jQuery，静态页面随应用部署在 `src/main/resources/static/`。
> **前置依赖**：本组任务依赖第 1 组（登录鉴权）与第 2 组（轮次提交 + SSE）。
> 后端契约未就绪前，页面只能做到静态骨架，无法真实对话——不得用假数据冒充。

- [ ] 10.1 静态资源与页面入口：jQuery 走 `org.webjars:jquery:3.7.1`（不用 CDN），
      `index.html` / `login-page.html` / `changelog.html` / `css/app.css` 就位。
      判据：`mvn spring-boot:run` 后 `/`、`/login`、`/changelog.html` 均可访问；
      浏览器 Network 面板无外部域名请求；断网环境样式与交互正常。
- [ ] 10.2 登录页：租户 + 账号 + 口令表单，提交 `POST /api/auth/login`，成功后保存凭证并跳对话页。
      判据：登录成功进入对话页且侧栏显示当前账号标识；口令错误显示统一提示且不清空已输入的租户与账号；
      凭证存 `localStorage` 且不出现在 URL 中。
- [ ] 10.3 鉴权态处理：未登录访问受保护页面跳登录页；任意 API 返回 401 时清凭证并跳登录页；注销调用后端使凭证失效。
      判据：三种情况均正确跳转；注销后持旧凭证请求返回 401。
- [ ] 10.4 对话页布局：左侧可收缩侧栏（品牌区含版本号入口与收起按钮、导航、会话列表、退出登录）+ 主对话区。
      判据：收起后侧栏隐藏、主区域占满、出现展开按钮；展开后恢复；
      状态存 `sessionStorage` 且刷新后保持；按钮可键盘操作且焦点不丢失。
- [ ] 10.5 提问与流式渲染：提交拿 `turnId`（前端生成幂等键）→ 订阅 SSE → `delta` 增量追加 → 终态关闭订阅。
      判据：答复文本逐段追加而非整段替换；终态后输入框恢复可用且不再发起订阅；
      连接中断后以已收最大 `seq` 续读且不重复追加。
- [ ] 10.6 提交失败与并发保护：限流 / 容量耗尽 / 依赖不可用 / 会话处理中四类失败均有稳定提示；
      上一轮未终态时禁止再次提交；支持中断正在执行的轮次。
      判据：四类失败提示文案来自后端错误码；失败后保留用户输入且可重试；
      中断后不再追加新片段且输入框恢复可用。
- [x] 10.7 会话列表与切换：侧栏展示当前租户当前用户的会话，支持新建与切换。
      判据：切换会话加载其历史消息；新建会话进入空白态；列表不含其他租户或其他用户数据。
      补充判据（AT-WEB-107）：首问摘要与最近活动排序、会话和消息分页、刷新回显及在途恢复、关闭只读、越权拒绝、双实例切换均有真实运行证据。
      验收记录（2026-12-31）：Chromium 经本机 Nginx 7073 访问 7071/7072，复用真实 MySQL、Redis、Kafka。
      两页 40 条，原会话 3307 切换与刷新均回显 2 轮；新会话 3351 的轮次 786 在 7071 受理，
      RUNNING 时刷新，7072 续订并收口，单次模型调用，回复与落库一致；双标签互不串话。
      隔离临时租户的真实守卫链路验证历史 20+1 轮顺序、重复提交、重复关闭，验证后清理。
      无登录 401、非法页码 400、跨用户和跨租户 404、关闭后追加 409，快速切换和错误后重新选择通过。
      1440×900、1024×650、768×500 浏览器下，列表滚到底后新建入口仍在顶部，底部按钮逐行排列且无裁切。
      回归入口 `python3 tools/session-history-e2e.py --help`，默认只读，`--live` 显式启用真实提问。
      本次仅覆盖网页 HTTP 与 SSE，不涉及企微、容量压测和故障注入。
- [ ] 10.8 版本号与版本更新记录：侧栏项目名后显示版本号，点击进入 `/changelog.html`；
      版本数据单一来源（`js/releases.js` 数组），侧栏与记录页共用。
      判据：点击版本号进入记录页；记录页按版本倒序展示版本号/日期/更新内容，当前版本与侧栏一致；
      在数组首位新增一条后两处同时更新，无需改页面结构或样式；记录页可返回对话页。
- [ ] 10.9 前端不持有业务事实：代码中无工具名清单、模型名清单或业务映射；错误文案来自后端错误码。
      判据：全局搜索前端代码无业务常量表；错误提示全部来自接口返回消息。
- [ ] 10.10 前端多实例验证：双实例（7070/7071）+ 负载均衡，登录、提问、订阅、切换会话全流程正常。
      判据：换实例不丢登录态；事件流跨实例完整收到终态；无「换实例就中断」。
- [ ] 10.11 身份不可篡改验证：请求体伪造 `userId` / `tenantId` 无效；只能看到自己的会话与订单。
      判据：伪造字段被忽略，轮次归属不变；跨用户会话不可见；「我的订单」查询条件取自登录凭证。

## 11. 横切门禁（每一组交付前都必须重跑，不是最后才做）

- [ ] 11.1 三层中文注释：类级（职责/生命周期/并发语义）、方法级（参数/返回/异常与降级/幂等/跨线程）、
      方法体内关键分支（为什么这么判断、降级理由、关键常量由来、多实例状态归属）。
      判据：抽查无裸方法；改逻辑未同步注释视为未完成。
- [ ] 11.2 阿里 Java 规范违规清零。
      判据：静态检查违规数为 0；重点项（线程池不用 `Executors`、`ThreadLocal` 回收、日志占位符、
      禁止 `SELECT *`、异常不吞）全部满足。
- [ ] 11.3 Lombok 安全：含密钥/凭证的字段（`apiKey`/`secret`/`password`/`token`）必须加 `@ToString.Exclude`；
      `maven-compiler-plugin` 必须声明 `annotationProcessorPaths`。
      判据：抽查所有敏感字段均有该注解；实测 `toString()` 输出不含密钥明文；
      编译后 `javap` 确认 Lombok 生成的访问器存在（不是静默失效）。
- [ ] 11.4 无替身：无硬编码假数据、无内存 Map 冒充数据库、无模拟模型、无空返回/占位实现绕过阻塞。
      判据：遇到环境阻塞时停下如实报告，不自造接口；代码中无「临时替身」标记残留。
- [ ] 11.5 无 JVM 内存态承载全局一致状态。
      判据：与 9.1 审查清单一致；新增共享状态必须落 Redis/MySQL/Kafka。
- [ ] 11.6 fail-fast / fail-closed 按矩阵执行，无静默降级。
      判据：关键依赖缺失启动失败；共享存储故障拒绝服务；非关键依赖降级有告警。
- [ ] 11.7 幂等与多实例语义：重复请求不产生重复副作用；序号/ID 全局唯一。
      判据：重复提交、重复消费、重复关闭三类均有幂等验证。
- [ ] 11.8 安全与隐私基线：日志与落库无密钥、无未脱敏 PII。
      判据：抽查日志与诊断详情；密钥只出现在配置中。
- [ ] 11.9 规格追溯：每条 Requirement 的验收场景都有对应测试或真实运行记录。
      判据：抽查若干条 `Scenario` 能定位到测试方法名或验证记录；无孤儿场景。
- [ ] 11.10 文档同步：工件与 HTML 一致。
      判据：`python3 tools/render-docs.py --check` 通过；`openspec validate --all --strict` 通过。
      （进度备注 2026-12-06：今日随合并式链路交付重跑均通过；本条为每次交付的常设门禁，
      以最近一次重跑结果为准，不随单项任务勾选。）

## 12. E2E 自测与测试报告（最后执行）

- [ ] 12.1 按 `design.md` §7 跑完单元/集成/E2E 全场景，两个真实模型 + 真实 MCP server 均在线。
      判据：全场景有真实运行记录；模型与 MCP 均为真实服务。
- [ ] 12.2 起 2 个实例（7070 / 7071）共享 Redis+MySQL，完成多实例 E2E 与故障转移验证，
      含企微长连接选主与主备接管（**渠道是唯一有单点语义的部分，必须实测**）。
      判据：双实例下功能与单实例一致；kill 主实例后渠道自动接管。
- [ ] 12.3 容量压测：按 `design.md` §9 目标并发施压，记录错误率、延迟分位、内存与连接数曲线。
      判据：验证无状态错乱、无重复执行、无事件丢失；阈值若为占位值须在报告中标注。
- [ ] 12.4 故障注入：随机 kill 实例、断开 Redis/Kafka，验证降级矩阵与自愈行为符合设计。
      判据：每种故障的实际行为与 `design.md` §5.1 一致，有证据。
- [ ] 12.5 优雅停机验证：流量平滑转移、在途轮次收口、租约主动释放。
      判据：停机期间无请求失败（超出预期窗口的除外并说明）。
- [ ] 12.6 输出 `docs/R1-测试报告.md`，逐项标注「已端到端验证 / 仅验证局部 / 未验证」及证据。
      判据：报告覆盖全部 12 组任务；未验证项如实列出，不得省略。
- [ ] 12.7 `openspec validate r1-core-agent-loop --strict` 通过后 `openspec archive`，增量规格合入主规格。
      判据：归档成功；`openspec/specs/` 下出现 11 个 capability 的主规格。

## 控制台升级回归
- [x] AT-WEB-108。带旧时间戳及旧标签访问新包、同内容重验证、复用旧浏览器缓存检查新版入口及版本记录，再验证普通问答与工作台真实执行。

2027-01-01，7070 制品 6e7b02dc 端到端复测。旧包在 Chrome 的首页、脚本与样式命中磁盘缓存，脚本及样式传输 0 字节，侧栏仍显示 vR1。只设置服务端新响应头不足以使已缓存的依赖立刻过期。使用 tools/console-upgrade-e2e.py 复用升级前的专用浏览器目录，保留登录态，普通刷新一次。确认新建会话、历史、诊断入口均可见，侧栏与更新记录一致显示 vR5 · 6e7b02dc。另用新浏览器验证 /?v=6e7b02dc 入口、登录及诊断跳转。9 个路径的旧日期与失效标签均返回 200，当前标签返回 304。

tools/session-history-e2e.py --live --session 4139 --foreign 4138 实测 40 条会话、切换、双标签和身份隔离。新建 4202，在 RUNNING 时刷新，1271 成功结束，模型调用 1 次。关闭后重读正常，继续提交返回 409。同期评测见 r5-agent-evaluation 本日 AT-33 记录。
