# 工程宪法（CONSTITUTION）

本文件是 `ai-cs-platform` 的不可协商工程原则，是所有 OpenSpec 工件（proposal / specs / design / tasks）
与实现代码的共同约束。任何提案与本文件冲突时，先修改提案，不得绕过。

## 1. 项目定位

- 面向公司级线上业务的智能客服 Agent 平台，按**工业级商用线上应用**标准建设，不是 demo、不是演示沙箱、不是教学玩具。
- 采用「5 次生产发布」逐步完善，每章（R1~R5）都是一次可独立上线的完整发布，含灰度、回滚、监控与 SLO。
- 现有 `customer-service-agent`(8080)、`knowledge-base-service`(8083) 是**既有线上资产，不得影响、不得复用其数据库/Redis 键空间/端口**。本工程只以 HTTP 客户端方式调用 8083 的能力。

### 1.0 场景只是载体，技术标准不因场景降级（最高优先级）

- **智能客服只是业务落地场景，不是目标本身**。本工程的真实目标是掌握工业级智能体应用开发技术，
  对齐行业岗位能力要求（Agent 架构、RAG、工程化、评测、Prompt、工具调用/MCP、记忆与上下文、
  可观测、成本治理、自我迭代等）。
- **技术选型以「工业级、主流、成熟」为唯一判据**：优先采用业界验证过的方案与模式
  （如 OpenTelemetry 语义约定、Resilience4j 熔断重试、虚拟线程、Testcontainers、ArchUnit 架构门禁、
  幂等/租约/背压/优雅停机等），不得因为「客服场景用不上」而选择简化实现或自造轮子。
- **禁止以场景为借口降低标准**：例如「客服对话短，不需要压缩」「只有单轮，不需要状态机」
  「内部使用，不需要降级矩阵」这类推理一律不成立——能力要按通用工业级 Agent 平台来建。
- 场景的作用是提供真实数据与真实链路（真实模型、真实 MCP、真实渠道），用来验证技术方案，
  而不是用来裁剪技术方案。业务复杂度可以刻意保持简单，工程复杂度必须完整。

### 1.1 反 demo 自检清单（每次交付前逐条核对，任一条不满足即未完成）

| # | demo 特征 | 本工程要求 |
|---|---|---|
| 1 | 硬编码假数据 / 写死返回 | 一律接真实组件；外部阻塞就停下如实报告 |
| 2 | 内存 Map 当数据库、静态变量当缓存 | 全局状态进 Redis/MySQL/Kafka（§4.1） |
| 3 | 单实例能跑就算过 | 多实例 E2E + 故障注入 + 压测（§4.5） |
| 4 | 异常直接 `printStackTrace` 或吞掉 | 结构化日志 + 明确降级策略（§4.3、§7.2） |
| 5 | 配置写死在代码里 | `@ConfigurationProperties` + fail-fast（§3） |
| 6 | 没有超时、没有上限、没有拒绝 | 全链路有界 + 背压 + 明确拒绝（§4.4） |
| 7 | 密钥硬编码进代码或日志 | 配置注入 + 不入日志/诊断（§3、§7.2） |
| 8 | 「测试通过」= 交付 | 区分已端到端验证 / 仅验证局部 / 未验证（§2） |
| 9 | 无优雅停机，kill 就丢状态 | 优雅停机 + 租约主动释放 + 自愈（§4.3） |
| 10 | 无限流、无幂等、无租户隔离 | 限流/幂等/租户条件为强制项 |
| 11 | 裸写代码无注释 | 三层中文注释（§6）+ 阿里规范（§7.2） |
| 12 | 需求在脑子里，代码即文档 | SDD：规格是事实源，代码与规格同 PR（§8） |

## 2. 真实链路优先（禁止自造替身）

- **禁止**为「让流程跑通」而引入硬编码假数据、本地工具翻译层、模拟模型、空返回、占位实现、内存替身。
- 模型、MCP 工具、ES/知识库、MySQL、Redis、Kafka、企业微信回调，一律接**真实组件**。
- 工具名 / schema / 描述的单一事实来源是 MCP `tools/list`。业务代码与前端不得维护工具名清单、映射或翻译层。
- 遇到外部阻塞（凭证缺失、服务未连通、契约不明），**停下来如实报告并等待真实契约**，不得编造接口或降级成假实现。
- 验收标准是「真实链路是否成立」，不是「测试是否通过」。汇报必须区分「已端到端验证 / 仅验证局部 / 未验证」。

## 3. 配置与 fail-fast

- 配置统一走 `@ConfigurationProperties` 类型化绑定，禁止散落 `@Value`（后期接 Apollo 时不返工）。
- 关键外部地址、密钥、MCP 地址、渠道凭证**必须显式提供，缺失即启动失败**，不得静默回落到空值、沙箱假数据或「无工具」还继续启动。
- 当前阶段密钥明文写 `application.yml` 可接受；密钥不入库、不进日志、不进诊断详情。PII 落库前统一打码或令牌化。
- 环境相关值（端口、库名、key 前缀、topic 前缀）集中定义并文档化，禁止散落魔法值。

## 4. 多实例高可用与高并发（默认前提，不可协商）

### 4.1 实例无状态

- 任何跨请求/跨轮次/跨会话状态（会话凭证、上下文、缓存、计数器、限流、去重、状态机、租约、序号、渠道连接持有权、渠道流式映射、反馈映射）一律放共享存储（MySQL / Redis / Kafka），**不得用 JVM 进程内内存**承载需要全局一致的状态。
- **禁止以「性能优化」为名引入需要跨实例一致的进程内缓存**。进程内可变状态的生命周期不得超过单次请求或单个轮次，且必须在结束时清理；超出该范围即违规。
- 任意实例必须能处理任意请求；扩容不得需要改配置或重启已有实例；实例重启不得丢业务状态。
- 全局唯一 ID 用 DB 自增 / Redis INCR / 分布式 ID，不用进程内 `AtomicLong` 冒充全局序号。

### 4.2 单例资源与执行能力解耦

- **外部协议规定全局单例的资源**（如企微智能机器人「同一 BotID 同时只能有一条有效长连接」），必须用分布式租约 + 看门狗续期选主，禁止多实例各自建连互相抢占；单点语义要在设计文档里显式承认并给出接管方案。
- 持连接的实例与执行轮次的实例必须分离，连接实例故障不得导致全部会话失去执行能力。
- 定时任务、扫描、清理、批量刷盘必须加分布式锁或 leader 选举，或天然幂等且无竞态。

### 4.3 高可用

- 必须实现**优雅停机**：停止接新轮次 → 在途轮次宽限期内收口到明确终态 → 主动释放全部租约（让备实例立即接管，不必等 TTL）→ 关闭消费者。超出宽限期强制标记中断终态，不留永久「处理中」。
- 强制 kill 场景必须有自愈：租约 TTL 到期可接管 + 悬挂轮次超时补偿收口。
- 必须提供**存活与就绪两类探针**：存活只反映进程自身（避免依赖抖动引发重启风暴），就绪反映依赖可达性（未就绪摘流量但不退出进程）。
- 每一类共享存储故障都必须有**显式定义的降级行为**（fail-closed / 降级继续 / fail-fast），禁止依赖框架默认行为；关键依赖不可用时不得静默返回错误结果或假装成功。

### 4.4 高并发

- 执行池、队列、模型并发、数据库与 Redis 连接池、消息消费并发**全部有界可配**，禁止无界排队；超容量必须明确拒绝并返回可重试错误。
- 必须有**租户级配额隔离**，单一租户不得打满全局容量拖垮其他租户。
- 高压下内存与连接数必须稳定在配置上限内，不允许持续增长至 OOM。
- **实时推送不得放大共享存储压力**：跨实例流式推送走共享发布订阅通道，数据库只做兜底与续读，禁止把高频轮询当实时主路径。
- 容量参数集中配置、按实例独立生效，扩容单机吞吐不改代码。

### 4.5 验证门槛

- 涉及共享状态、并发、可用性的改动，验证必须包含**多实例 E2E**（≥2 实例共享同一 Redis/DB/Kafka，验证聚合、去重、failover、跨实例推送），**单实例测试不算通过**。
- 高可用能力必须经**故障注入**（kill 实例、断开依赖）与**优雅停机**验证。
- 高并发能力必须经**压测**验证，并记录错误率、延迟分位、内存与连接数曲线。
- 设计文档与自测报告必须显式写明多实例语义、容量目标、故障降级行为，并逐项标注验证程度。

## 5. 可观测与验收基线（从 R1 起生效）

- 每轮/每请求有 `traceId`，全链路结构化日志；同步出向调用有耗时、状态、入参/返回摘要（脱敏后）记录。
- 指标走 Micrometer + Prometheus（现有 `cs-prometheus` 9090，**本工程不得占用 9090**）。
- Langfuse 属于 R4 范围；R1 只埋 OTel 语义约定与 traceId，不引入 Langfuse 依赖，也不做假监控。
- 验收场景用 Given/When/Then 描述并映射到可执行测试；测试名带 AT 编号，CI 检查双向追溯无孤儿。

## 6. 代码与注释规范（用户强制要求）

- **类**：必须写类级 Javadoc，说明职责边界、生命周期、并发语义、与外部组件的关系；不写「这是一个 XX 类」这类废话。
- **方法**：必须写 Javadoc，含 `@param` / `@return`、异常与降级行为、幂等性、是否跨线程/跨请求。
- **方法体内**：每个关键判断分支、降级与兜底理由、关键常量/阈值的由来、共享状态的归属与失效条件，都要有中文注释解释「为什么这么写」。
- 注释必须与代码同 PR 维护；改逻辑不改注释视为未完成。

## 7. 工程分层、依赖与编码规范

### 7.1 分层与依赖

- 包根 `com.ai`，一级包：`config` / `agent` / `common` / `utils` / `controller` / `service` / `repository` / `mapper` / `entity` / `dto`。
- **service 层「接口 + 实现类」规范（2026-12-06 用户强制要求）**：`service` 包只放业务接口，
  实现类一律放 `service/impl`，一个接口对应一个实现类（`XxxService` → `impl/XxxServiceImpl`）。
  实现类才是业务处理类，**只有 impl 允许依赖 repository/mapper 与 Redis 等中间件客户端**；
  接口只声明方法契约（接口上的嵌套 record/DTO 允许存在，供过滤器等跨层复用）。
  Controller 与过滤器依赖接口类型，Spring 按接口注入实现——依赖倒置，替换实现不动调用方。
  例外：`service` 包内的无状态基础设施组件（`SessionLease` / `TurnRateLimiter` / `TurnEventPublisher`）
  保持具体类，不接口化——单一实现、无多态需求，接口化只是空壳。
- **分层门禁可执行化**：`src/test/java/com/ai/arch/ArchConventionsTest`（ArchUnit）在构建期强制——
  controller 不得依赖 repository/mapper 层、不得直连 RedisTemplate/监听容器、
  repository 只允许被 service 层依赖。真实教训（2026-12-06）：TurnController 曾直接注入
  repository 做 SSE 补漏，人工 review 漏拦，此后以测试固化。新增分层规则必须同步加进门禁。
- 依赖方向单向：`controller → service → repository → mapper`；`service` **不得**直接依赖 `mapper`
  （跨层调用禁令）；`agent` 可依赖 `repository`，`config` 只被依赖不反向依赖业务；
  `common` / `utils` 不得依赖 `service` / `controller` / `repository` / `mapper`。
- `repository` 层职责：把「一组表访问方法」业务化封装——Wrapper 条件构造、批量操作、查询语义命名
  都收在这一层；`service` 只表达编排，不写 SQL 条件。
  基类为 `com.ai.repository.BaseRepository<T>`（封装 MyBatis-Plus 3.5.18 的 `AbstractRepository`，
  对外只暴露单泛型参数）；具体 Repository 必须显式声明构造器注入对应 mapper 并转发 `super(mapper)`。
- `mapper` 层职责：仅承载单表 CRUD 与单条 SQL 映射，不出现业务语义，不被 `service` 直接引用。
- 依赖注入统一**构造器注入 + `final` 字段**，禁止 `@Resource` / `@Autowired` 字段注入；注入接口而非实现类。
  允许用 Lombok `@RequiredArgsConstructor` 生成 final 字段构造器（等价于手写构造器注入）；
  **禁止**用 `@Data` 生成的 setter 做依赖注入——注入字段必须是 `final` 且无 setter。
- 多构造器时显式标注使用的构造器；可选依赖用构造器参数级注解，不用字段注入。

### 7.3 Lombok 与日志框架

**Lombok**（版本由 `spring-boot-starter-parent` 管理，`scope=provided`）：

- 数据载体类（`config` 配置类、`entity`、`dto`、`vo`、`bo`）用 `@Data` 消除 getter/setter 样板。
- 不可变或不应有 setter 的类只加 `@Getter`（如 `ErrorCode` 枚举、`ApiResponse` 全 final 字段、
  `BizException` 异常类）——`@Data` 会额外生成 `equals/hashCode`，对枚举、响应体、异常做值比较无意义。
- **安全硬约束**：凡含密钥/凭证的字段（`apiKey`、`secret`、`password`、`token`），
  必须加 `@ToString.Exclude`。`@Data` 生成的 `toString()` 默认包含全部字段，
  任何一次 `log.info("配置={}", properties)` 都会把密钥写进日志——这违反 §3「密钥不入日志」。
  新增敏感字段时必须同步加该注解，代码评审时逐字段核对。
- 工具类（如 `TraceContext`）与需要自定义 `toString/equals` 的类不使用 `@Data`。
- `maven-compiler-plugin` 必须显式声明 `annotationProcessorPaths`（含 lombok）——
  JDK 21 下不声明会导致 Lombok 注解静默失效、编译期报「找不到符号 getXxx」。

**日志**（统一 SLF4J + Logback，**不引入 log4j2**）：

- 代码里一律用 `@Slf4j` 声明 logger，禁止手写 `LoggerFactory.getLogger(...)`（与公司既有工程一致）。
- 理由：Logback 是 Spring Boot 3.5 默认实现，`logback-spring.xml` 原生支持 `<springProfile>`，
  且已配合 `logstash-logback-encoder` 输出结构化 JSON + MDC traceId。
  log4j2 的异步性能优势（Disruptor）在本项目不构成瓶颈——瓶颈在模型 IO（主模型 45s 超时预算），
  而换 log4j2 需要排除 `spring-boot-starter-logging` 并重写全部日志配置，收益与成本不匹配。
- 日志内容约束见 §3：禁止出现密钥与未脱敏 PII；异常对象按 §7.2 规则决定是否打堆栈。

### 7.2 编码规范：遵守《阿里巴巴 Java 开发手册》

本工程代码一律遵守《阿里巴巴 Java 开发手册》（最新版），与 §6 注释规范并行，二者不互相替代。
实现阶段必须接入静态检查（IDEA 插件或 Maven 插件二选一），**违规项清零后才算完成**，
不得以「以后再改」「不影响功能」为由留下违规。

重点强约束（手册中与本工程高相关的条目）：

- **命名**：类名 UpperCamelCase、方法/变量 lowerCamelCase、常量 UPPER_SNAKE_CASE；
  禁止拼音与英文混合、禁止下划线开头结尾、禁止单字母命名（循环变量除外）；布尔变量不加 `is` 前缀。
- **OOP**：覆写方法必须 `@Override`；禁止使用过时的类与方法；`equals` 与 `hashCode` 必须同时重写；
  包装数据类型相等判断用 `equals` 而非 `==`；浮点比较禁止直接用 `==`。
- **集合处理**：`Arrays.asList` 返回集合不可修改；`subList` 不可强转；`Collectors.toMap` 必须处理 key 冲突与 null；
  遍历时禁止直接增删元素（用 `Iterator.remove` 或新集合）；`Map` 的 `keySet/values/entrySet` 按场景选用。
- **并发处理**：线程池**禁止用 `Executors` 创建**（必须显式 `ThreadPoolExecutor` 指定有界队列与拒绝策略，
  这同时是 §4.4 背压要求）；不允许显式创建线程；`ThreadLocal` 必须回收（与 §4.1 无状态要求一致）；
  `SimpleDateFormat` 禁止作为静态变量；锁必须在 `finally` 释放；`volatile` 不保证原子性时必须用原子类或锁。
- **控制语句**：单方法不超过 80 行（超出必须拆分并说明理由）；`switch` 必须有 `default`；
  `if/else/for/while/do` 必须用大括号；避免深层嵌套（超过 3 层需重构）。
- **异常与日志**：捕获异常后不得吞掉（要么处理、要么抛出、要么记录并说明原因）；
  禁止 `catch (Exception e) {}` 空块；日志必须用占位符而非字符串拼接；**日志中禁止出现密钥与未脱敏 PII**；
  `finally` 中不得 `return`。
- **MySQL 规约**：表名/字段名小写下划线；必备三字段 `id` / `created_at` / `updated_at`；
  索引命名 `idx_` / `uk_`；禁止 `SELECT *`；分页查询必须带排序； varchar 必须指定长度。
- **分页**：统一用 PageHelper 开源分页组件，禁止自造分页逻辑；`PageHelper.startPage` 基于 ThreadLocal，
  必须在 `finally` 中调用 `PageHelper.clearPage()` 清理，与 `TenantContext` / `TraceContext` 同等对待，
  防止线程池复用串页（多实例前提）。
- **工程结构**：分层清晰，禁止跨层调用；`entity` 不直接对外暴露（对外用 `dto`）。

## 8. 发布与变更

- 每次变更走 OpenSpec：`propose → specs → design → tasks → apply → verify → archive`，归档后增量规格合入 `openspec/specs/` 成为事实源。
- 实现前必须完成需求文档与技术实现方案并获确认；实现后必须 E2E 自测，通过后才输出测试报告。
- 规格是活文档：实现中发现的新约束必须回写到正确工件，禁止只改代码造成 spec drift。

## 9. 文档产物（Markdown 唯一事实源 + HTML 单向生成）

- **唯一事实源是 Markdown**：`openspec/` 下的工件与 `CONSTITUTION.md` 是机器可校验、进版本库、可被 `openspec validate` 检查的规格本体。
- **HTML 是渲染产物，不是事实源**：`docs/` 下的导读、需求文档、技术实现方案、工程宪法 HTML 一律由 `tools/render-docs.py` 从 Markdown 生成，**禁止手工编辑 HTML**。手工改 HTML 会制造第二份事实源，正是 SDD 要防止的 spec drift。
- **讲解与规格分层，禁止混写**：`specs/**/spec.md` 只放 `Requirement` / `Scenario` 契约内容，不加讲解性正文——实测这类正文虽能通过 `validate`，但 `archive` 时会被丢弃，形成「四不像」。讲解放在 `proposal.md` 与 change 根目录的 `overview.md`（实测归档时随变更留档，且不进主规格）。
- **改内容的唯一路径**：改 Markdown 工件 → 重新执行 `python3 tools/render-docs.py` → 提交时 Markdown 与 HTML 同在一个提交里。
- **同步门禁**：`python3 tools/render-docs.py --check` 用于校验 `docs/` 是否已与 Markdown 同步；不一致视为变更未完成，不得提交。
- 渲染器零第三方依赖（仅 Python 标准库），不引入构建链复杂度；产物自包含（内联 CSS、无外链资源），可离线打开、可直接分享。
