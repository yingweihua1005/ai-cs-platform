# Design: R1 商用级 Agent 最小闭环（技术实现方案）

> 状态：**技术实现方案，待确认**。确认前不写实现代码。
> 需求来源：`proposal.md` + `specs/**/spec.md`（11 个 capability，共 138 验收场景）。

## 1. 技术栈与版本（已核实的真实版本）

| 层 | 选型 | 说明 |
|---|---|---|
| 运行时 | JDK 21 | 虚拟线程用于并行旁路；`JAVA_HOME=/opt/homebrew/opt/openjdk@21` |
| 框架 | Spring Boot 3.5.x | parent 统一管理依赖版本 |
| Agent 框架 | AgentScope Java **2.0.4** | 本地 `~/.m2` 已有 jar，可离线编译；**不 import 其 BOM**（会覆盖 Spring Boot 的 Jackson/JUnit/Reactor 版本矩阵） |
| ORM | MyBatis-Plus | 构造器注入 Mapper；`tenant_id` 用统一租户处理器注入，禁止手写漏条件 |
| 存储 | MySQL 8.4（本机 3306） | 新库 `ai_cs_platform`，含账号表在内全部自建 |
| 缓存/状态 | Redis 7.2（本机 6379） | key 前缀 `aics:`，与 8080 的 `cs:` 完全隔离 |
| 消息 | Kafka 3.9.0（`gw-kafka`:9092） | topic 前缀 `aics.`；**不引入 RocketMQ**（本地无镜像，且无事务消息需求） |
| 检索 | ES 8.17.4 → 经 8083 知识库服务 | **R1 不接入**，R2 才调用；不直连 ES 索引 |
| SDD | OpenSpec CLI 1.4.1 | `spec-driven` schema，工件链 proposal→specs→design→tasks |
| 前端 | HTML + CSS + jQuery 3.7.1（webjars） | 静态页面随应用部署在 `src/main/resources/static/`；**不引入 React/Vue/构建链**——前端非本项目技术练习对象，详见 §4.9 |
| 交付 | Docker Compose v5.1.1 | 只编排本应用；外部中间件用 `external` 引用，不重启既有容器 |
| 端口 | **7070** | 已确认空闲；9090 归 Prometheus，不得占用 |

### 真实模型配置（curl 实测）

```yaml
ai:
  cs:
    model:
      primary:
        base-url: https://api.openai.com/v1
        model-id: gpt-6-luna
        api-key: <从现有 8080 平台 application.yml 复制，不在此文档明文>
      small:
        base-url: https://aigw.hnygtx.com/v1
        model-id: agnes-2.5-flash
        api-key: <用户 2026-12-06 提供的真实 key>
```

分工：`primary` 走对话主链路；`small` 走守卫语义复核、摘要、记忆蒸馏、意图旁路等同步旁路，
独立短超时（默认 1200ms 级，不复用主链路 45s 预算）。两个端点都是 OpenAI 兼容协议，共用一套
流式客户端实现、两套配置实例。

## 2. 工程结构与依赖方向

```
ai-cs-platform/
├── CONSTITUTION.md                 # 工程硬规则（含注释规范）
├── pom.xml                         # Spring Boot parent + 按需引 AgentScope artifact
├── docker-compose.yml              # 只编排 ai-cs-platform
├── openspec/                       # SDD 工件（事实源）
│   ├── config.yaml                 # context + rules（注释门禁、验收门禁）
│   ├── specs/                      # 归档后的主规格
│   └── changes/r1-core-agent-loop/ # 本次变更
└── src/main/java/com/ai/
    ├── config/       # 类型化配置、构造器装配、Redis/Kafka/线程池/租户处理器
    ├── agent/        # AgentScope 装配、模型网关、工具注册、上下文构建、守卫
    ├── common/       # 统一响应、错误码、常量、异常、上下文（traceId/租户）
    ├── utils/        # 无状态工具：脱敏、JSON、时间、签名、XML
    ├── controller/   # HTTP + SSE 入口（渠道无 HTTP 回调入口，长连接客户端在 service 层）
    ├── service/      # 业务编排：账号、会话、轮次、诊断、渠道、记忆
    ├── repository/   # 数据访问封装：业务化查询语义、Wrapper 条件构造、批量操作（基类 BaseRepository<T>）
    ├── mapper/       # MyBatis-Plus Mapper：仅单表 CRUD 与单条 SQL 映射，不含业务语义
    ├── entity/       # 与表一一对应
    └── dto/          # 请求/响应/事件对象
```

依赖方向单向：`controller → service → repository → mapper`；`service` 不得直接依赖 `mapper`；
`agent` 可依赖 `repository`；`common`/`utils` 不依赖 `service`/`controller`/`repository`/`mapper`；
`config` 只被依赖。全部构造器注入 + `final` 字段（见 CONSTITUTION §7.1）。
Lombok `@Data` 仅用于数据载体类；含密钥字段必须加 `@ToString.Exclude`（见 CONSTITUTION §7.3）。

## 3. 数据模型（新库 `ai_cs_platform`）

| 表 | 关键字段 | 约束/用途 |
|---|---|---|
| `tenant` | `id`, `name`, `status` | 租户主数据 |
| `tenant_app` | `id`, `tenant_id`, `app_key`, `app_secret_cipher`, `name`, `status`, `qps_limit`, `created_at` | `uk(app_key)`；接入方应用凭证，secret 加密存储 |
| `tenant_tool` | `id`, `tenant_id`, `app_id`(可空), `name`, `endpoint_type`(MCP/HTTP), `endpoint`, `schema_json`, `status`, `synced_at` | `uk(tenant_id, name)`；租户级工具端点配置，schema 以真实端点返回为准 |
| `account` | `id`, `tenant_id`, `username`, `password_hash`(BCrypt), `status` | `uk(tenant_id, username)`；**仅内部验证入口**，非开放接口身份来源 |
| `channel_identity` | `id`, `tenant_id`, `app_id`, `channel`, `external_user_id`, `external_chat_id`, `chat_type`, `user_id`, `session_id` | `uk(tenant_id, app_id, channel, external_user_id, external_chat_id)`；**三元组身份映射**，群聊/单聊会话隔离 |
| `session` | `id`, `tenant_id`, `user_id`, `title`, `status`, `closed_at` | 会话生命周期 |
| `turn` | `id`, `tenant_id`, `session_id`, `user_id`, `idempotency_key`, `user_message`, `status`, `answer`, `error_reason`, `trace_id`, `created_at`, `finished_at` | `uk(tenant_id, app_id, idempotency_key)` 幂等（幂等键按应用隔离） |
| `turn_event` | `id`, `turn_id`, `seq`, `type`, `payload` | `uk(turn_id, seq)`；SSE 续读、同步等待与渠道补偿的**同一事实源** |
| `turn_diagnostic` | `turn_id`(uk), `tenant_id`, `session_id`, `user_id`, `user_message_masked`, `status`, `total_ms`, `detail_json` | 诊断详情 JSON 树打码后落库 |
| `long_term_memory` | `id`, `tenant_id`, `user_id`, `content`, `source`, `status`, `expires_at` | 稳定偏好，排除 PII/一次性数据 |
| `session_summary` | `id`, `session_id`(uk), `tenant_id`, `summary_json` | 关闭会话异步蒸馏，幂等 |
| `channel_msg_dedup` | `tenant_id`, `channel`, `msg_id`, `turn_id`, `created_at` | 渠道重复投递去重，带 TTL 清理 |
| `channel_feedback` | `id`, `tenant_id`, `turn_id`, `feedback_id`, `rating`, `comment`, `created_at` | 企微用户反馈，R5 评测真实数据入口；`uk(feedback_id)` |

**身份三元组的落地方式**：`channel_identity` 是「租户 + 应用 + 外部用户 → 内部 `user_id`」的唯一映射表，
开放接口与企微渠道都走这张表（`channel` 区分来源）。企微机器人也登记为一条 `tenant_app` 记录
（`channel = WECOM_BOT`），这样唯一键中不会出现 NULL——MySQL 唯一索引对 NULL 不去重，会让企微去重失效。

**R2 及以后预留**：`message` 消息表（转人工后人工消息需与 AI 消息落同一会话）、`handoff` 系列表、
`audit_log` 审计表、`tenant_app.callback_url`（webhook 回调）、工具鉴权凭证字段。
R1 不建这些表，但 `turn` / `session` 的字段设计不阻碍其引入。

渠道层的**连接态与流式态不入库**（`req_id` / `stream.id` / 连接租约 / feedback 映射都在 Redis）：
它们是秒级生命周期的高频可变状态，落库会带来无意义写放大；Redis TTL 已覆盖 24h 回复窗口。
`channel_identity` 额外落 `external_chat_id` + `chat_type`，因为群聊与单聊必须视为独立会话。

所有业务表带 `tenant_id`；MyBatis-Plus 租户处理器统一注入条件，配合 `ThreadLocal` 租户上下文
（`config`+`common` 提供），请求入口设置、出口清理，避免线程池复用串租户。

## 4. 关键链路设计

### 4.1 提交 → 回复（异步 + SSE）

`POST /api/turns`（同步，立即返回）→ 鉴权/租户上下文 → 幂等键校验（唯一键冲突即返回已有 turnId）
→ Redis 限流（`aics:rl:turn:{tenant}:{user}`）→ 会话租约（`aics:lease:session:{id}`，SET NX PX）
→ 生成 turnId + traceId → 落 `turn`、`turn_event(seq=1, turn_started)` → 投递到独立线程池
→ 返回 turnId。线程池内：建诊断采集器（唯一时间原点）→ 绑定出向调用作用域
（try-with-resources，close 必须恢复上一层，防线程池复用串轮）→ 守卫 → 上下文构建 → 模型流式
→ 事件循环（一边写节点一边发 SSE 事件）→ 终态收口。

终态三条路径（成功/失败/中断）统一：落 `turn.status` → 写 `turn_event(turn_finished)`
→ **落诊断** → 发布 Kafka `aics.turn.terminal` → 释放租约。顺序是硬约束，否则消费侧读不到证据。

### 4.2 SSE（跨实例实时推送 + 持久化兜底）

`GET /api/turns/{turnId}/events?after=N`：

- **实时主路径**：执行实例把每个事件写入 `turn_event` 后，同时向 Redis Pub/Sub 频道
  `aics:turn:events:{turnId}` 发布；持有 SSE 连接的实例（可能是另一台）订阅该频道实时推给客户端。
  **轮次执行与 SSE 连接天然可能落在不同实例**，所以推送必须走共享通道，不能靠进程内回调。
- **兜底路径**：`after=N` 续读与 Pub/Sub 丢失补偿，统一从 `turn_event` 表按序号补齐。
  兜底轮询用低频（1s 级）+ 仅在无实时事件时触发，避免退化成高频轮询。
- 心跳 15s；收到 `turn_finished` 收尾；超时发合成终态。
- 事件持久化使断线续读与企微出站补偿共用同一事实源。

**为什么不能只靠轮询**：300ms 级 DB 轮询在 N 个并发订阅下会产生约 N×3.3 QPS 的查询放大，
订阅量一上来就把数据库打成瓶颈。实时走 Pub/Sub 后，数据库查询量与订阅数解耦，
这是高并发场景的硬要求（见 `specs/multi-instance-ha`）。

### 4.3 出向调用作用域

`OutboundCallTracer` 风格设计：`ThreadLocal<Scope>` 保存「本轮诊断写入口 + 时钟 + parentSeq + turnId」，
`ScopeHandle implements AutoCloseable` 只记住上一层作用域，`close()` 恢复。底层模型客户端/工具客户端
只认识 tracer，不认识诊断采集器，避免把采集器层层透传。混合并行场景每个虚拟线程各自 open，天然隔离。
R1 只做 traceId + 结构化日志 + 本地诊断落库，**不引入 Langfuse**，但 span 命名按 OTel `gen_ai.*` /
`execute_tool` 语义约定，R4 接 OTLP 时无需重命名。

### 4.4 工具调用（租户级注册）

**工具由租户注册，平台不内置任何业务工具、不硬编码任何端点地址。** 订单等业务数据属于接入方，
平台直连人家数据库既不现实也不合规——这是与旧 8080 平台最大的形态差异。

- `tenant_tool` 表存租户配置的工具端点（`endpoint_type` = MCP / HTTP）。
- 注册时对真实端点做一次 `tools/list`（MCP）或 schema 拉取（HTTP），**以端点返回的
  name / description / inputSchema 为准**写入 `schema_json`；租户提交的描述不采信。
  端点不可达即注册失败，不写「空工具」记录。
- 轮次执行时按当前租户加载其工具清单，注册为 Function Calling 定义。
  未注册工具的租户以「无工具」模式运行并正常落终态，不报错。
- **身份上下文注入是安全红线**：每次工具调用由平台注入 `{tenantId, appId, userId, externalUserId}`，
  模型在参数中填入的任何用户标识一律被覆盖。工具侧据此确定数据范围——
  这是「用户只能查自己的订单」的技术保证，不依赖模型自觉，也不依赖提示词约束。
- 单工具超时以「工具失败结果」回喂模型，不中断整轮。跨租户工具调用直接拒绝，不发请求。
- 工具鉴权凭证（接入方工具自身需要鉴权时）属接入治理能力，R1 不做，后期按需增强。
- AgentScope 2.0.4 已含 `io.modelcontextprotocol.sdk:mcp:0.17.2`，MCP 类型优先用其客户端能力，
  不自己拼协议帧。
- R1 本机验证：`http://127.0.0.1:8081/mcp`（`get_order`/`get_ticket`/`sum_amounts`，读本机
  `order-service` 库）作为**一个租户注册项**使用。它是独立测试服务，不是平台内置工具，
  也不是 8080 工程的替身。

### 4.5 守卫

规则组（确定性正则快筛）→ 三级判定。可疑才走 `small` 模型语义复核，只收紧不放松。
放行时用 `<user_input>` 标签包裹用户原文，注入的系统事实/记忆放标签外。输出事件落库前打码。
`DiagnosticPayloadSanitizer` 按 JSON 树打码，避免整串正则把长数字 ID 误判成银行卡破坏结构。

### 4.6 上下文/记忆

短期：按会话读最近 N 轮，token 预算超限触发真实模型压缩；三明治中间件（压缩前快照 → 框架压缩
→ 收益守卫校验：摘要失败占位串或压缩后 ≥ 压缩前 70% 则还原），状态存 Redis 多 Pod 共享。
长期：会话关闭后异步蒸馏 → 0~3 条稳定偏好，排除订单号/单笔金额/PII → 落 `long_term_memory`；
新轮次按 `tenant+user` 召回注入。摘要落 `session_summary`，`uk(session_id)` 幂等。

### 4.7 渠道接入（企微智能机器人 · 长连接）

**接入形态**：企业微信智能机器人 API 模式 + **长连接（WebSocket）**。本服务主动连接
`wss://openws.work.weixin.qq.com`，发送 `aibot_subscribe`（BotID + Secret）完成订阅。
相比 URL 回调模式：无需公网域名、无需 AES 加解密、无需验签、无需 access_token 体系，
本地开发与内网部署均可直接跑通。凭证只有 `bot-id` + `secret` 两项。

**为什么必须做连接单例**：官方约束「每个智能机器人同一时间只能保持一个有效长连接，
新连接完成订阅后会踢掉旧连接」。多 Pod 若各自建连会互相踢抢，渠道直接不可用。
因此必须分布式选主：Redis 租约 `aics:channel:conn:{botId}`（SET NX PX + 看门狗续期），
只有持租约的实例建连；主实例故障租约过期后待命实例接管。官方建议的正是主备切换而非多连接。

**为什么连接实例与执行实例必须解耦**：持连接的实例是单点，但轮次执行不该被它绑死——
否则该实例一挂，所有会话的执行能力全丢。设计：
1. 持连接实例收到 `aibot_msg_callback` → 去重 → 身份映射 → 创建轮次；
2. 通过 Kafka `aics.turn.dispatch` 把轮次分发给**任意实例**执行（consumer group 分担）；
3. 执行实例产出的流式内容经 Kafka `aics.channel.stream.{botId}` 回传；
4. 持连接实例消费回传内容，按 `req_id` + `stream.id` 调 `aibot_respond_msg` 推送。
`req_id` / `stream.id` / `turnId` 三者映射存 Redis（TTL 覆盖 24 小时回复窗口），不存 JVM 内存。

**流式适配层（与 SSE 链路的关键差异）**：
- 模型增量 `text_delta` **必须累加为全量**后再推送——`stream.content` 语义是「截至当前的完整文本」，
  不是增量；直接转发增量 token 会导致客户端显示错乱。
- `stream.id` 首次回复时生成，同一轮次内固定复用；`finish=true` 后不可再更新。
- **节流是硬需求**：渠道限流单会话 30 条/分钟、1000 条/小时，逐 token 推送会立刻打爆。
  按 800ms~1s 时间窗合并全量后推送一次。
- **10 分钟看门狗**：从首次推送起 10 分钟内必须 `finish=true`，否则流被服务端自动结束。
  独立看门狗在安全阈值处主动收口并把轮次标记为超时终态。
- 内容上限 20480 字节（UTF-8），按字节安全截断；`content` 支持 Markdown，RAG 引用/代码块可正常渲染。
- 终态四条路径（成功 / 失败 / 守卫拦截 / 超时）**都必须**发出 `finish=true`，不允许流永久悬挂。

**入站解析要点**：
- `chattype=group` 时带 `chatid`，正文需去掉开头的 `@机器人` 前缀；`single` 时以 `userid` 作会话标识。
- `body.msgid` 用于去重（`channel_msg_dedup`）。
- R1 只处理 `text`；image/voice/file/video/mixed 按 `req_id` 回一条「暂不支持」说明，不抛异常。
- `from.userid` 可能是加密标识（R1 只做稳定映射，不做明文转换；明文转换需自建应用对接，R1 不引入）。

**反馈事件**：`stream.feedback.id` 与 `turn_id` 的映射存 Redis，用户反馈事件按 id 反查后落库。
这是 R5 评测体系的真实数据入口，R1 就要把映射建好，不留到后面补。

**主动推送 `aibot_send_msg`**：能力保留但 R1 不作为主链路使用（前提是用户曾在该会话发过消息）。

### 4.9 网页控制台（web-console · 内部验证入口）

**定位**：本页是**平台内部验证入口**，供开发与运维人员以内部账号登录后验证链路，
不是面向终端用户的客服界面，也不是坐席工作台。终端用户提问走开放接口（§4.10）；
坐席接管会话属 R2 范围。因此本页只要求「能登录、能提问、能看流式回复、能确认当前身份」，
不追求功能完备——前端不是本项目的技术练习对象。

**技术选型与理由**：HTML + CSS + jQuery 静态页面，随应用部署在 `src/main/resources/static/`。
不引入 React/Vue/构建工具/包管理——本项目目标是掌握工业级智能体**后端**开发，
引入构建链会带来 Node 依赖、产物版本管理与部署复杂度，与项目目标不成比例。

**jQuery 来源**：Maven `org.webjars:jquery:3.7.1`，页面引 `/webjars/jquery/3.7.1/jquery.min.js`。
**不用 CDN**——CDN 会让页面依赖外部网络可达性，且版本漂移不可控。

**页面清单**：

| 路径 | 文件 | 职责 |
|---|---|---|
| `/login` | `login-page.html` | 登录表单（租户 + 账号 + 口令），成功后跳对话页 |
| `/` `/index.html` | `static/index.html` | 对话页骨架：左侧可收缩侧栏 + 主对话区 |
| `/changelog.html` | `static/changelog.html` | 版本更新记录页 |
| `/css/app.css` | 样式 | 侧栏收缩态、对话气泡、版本记录页 |
| `/js/app.js` | 逻辑 | 会话列表、提交、SSE 订阅、渲染、鉴权态处理 |
| `/js/login.js` | 逻辑 | 登录提交与错误提示 |
| `/js/releases.js` | 数据 | 版本数组（**唯一数据源**，侧栏版本号与记录页共用） |

**布局**（对齐参考平台的实际实现）：`<aside id="workspace-sidebar">` + `<main>` 左右结构，
侧栏内含品牌区（含版本号入口与收起按钮）、导航、会话列表、退出登录。

**侧栏收缩**：切 `body.sidebar-collapsed` class + 侧栏 `hidden` 属性，
主区域出现展开按钮；状态存 `sessionStorage`（键 `sidebarCollapsed`），刷新后保持。
收起/展开按钮必须可键盘操作（`aria-expanded` 同步、切换后焦点不丢失到不可见元素）。

**版本号机制**：
- 侧栏：`<a class="brand-version" href="/changelog.html" data-release-version>`，内容由 `releases.js` 填入数组首项。
- 记录页：`releases.js` 渲染全部版本（版本号 + 日期 + 更新内容列表）。
- **单一数据源**：新增版本只需在 `releases.js` 数组首位加一条，两处同时生效，不改页面结构与样式。
- 版本数据是**前端展示数据**，不进数据库——它是发布记录而非业务事实。

**身份链路（关键）**：

```
登录页提交 tenantId + username + password
  → POST /api/auth/login（后端 BCrypt 校验，写 Redis 共享会话，返回凭证）
  → 前端保存凭证（后续请求携带）
  → 后端从凭证解析 tenantId + userId（请求体中的身份字段一律忽略）
  → 轮次归属、会话列表、订单查询条件、记忆召回全部以解析出的身份为准
```

前端**不传**任何身份字段——`userId` / `tenantId` 由后端从凭证解析。
即使请求体伪造这些字段也无效（由 `web-console` 规格的「篡改身份参数无效」场景保证）。
这保证「用户只能查自己的订单」不是靠前端自觉，而是后端强制。

**凭证存放与传递**：凭证存 `localStorage`（键 `aics.token`），请求时放 `Authorization` 头。
**不放 URL query**——URL 会进浏览器历史、Referer 与访问日志。
收到 401 时清除本地凭证并跳登录页。

**SSE 订阅流程**（前端必须遵守的两段式）：

```
1. POST /api/turns  → 拿 turnId（幂等键由前端生成，保证网络重试不重复执行）
2. new EventSource(`/api/turns/{turnId}/events?after={lastSeq}`)
3. delta 事件 → 文本增量追加（不是整段替换）
4. 收到终态事件 → 关闭 EventSource，输入框恢复可用
5. 连接中断 → 以已收到的最大 seq 作为 after 重新订阅，不重复追加
```

`EventSource` 原生不支持自定义请求头，因此凭证传递需确认方案：
若后端鉴权走 `Authorization` 头，则改用 `fetch` + `ReadableStream` 手工解析 SSE 文本，
或由后端为 SSE 端点提供一次性订阅票据（`POST /api/turns/{turnId}/subscribe` 换短时效 ticket，
ticket 放 query）。**本项在实现阶段按后端鉴权方案二选一确定，不在前端硬编码绕过鉴权。**

**前端不持有业务事实**（CONSTITUTION §2 在前端的延伸）：
- 不维护工具名清单、模型名清单或任何业务映射——工具名称来自后端事件/诊断数据。
- 错误提示文案来自后端稳定错误码对应消息，前端不自行推断失败原因。
- 前端只按后端契约渲染，契约变更由后端单方面决定。

**与多实例的关系**：前端不依赖任何后端单实例内存态。
凭证与会话在 Redis，事件流经 Redis Pub/Sub 跨实例广播——
所以「提交在实例 1、事件由实例 2 产生」仍能收到完整流（由 `web-console` 规格的多实例场景保证）。

**登录页与鉴权的边界**：登录页本身是公开资源（`/login` 免鉴权），
其余页面与全部 `/api/**` 需凭证。未登录访问 `/` 直接跳 `/login`，不渲染业务数据。

### 4.10 开放 API 接入（open-api）

**这是本平台的主要接入面。** 接入方 App 的业务后端持应用凭证调用，终端用户在 App 里提问。
R1 只支持「接入方后端调用」，且只做**最简鉴权**——接入治理能力（签名防重放、密钥轮换、
API 版本、webhook 回调、App 直连 token 换发）全部后期按需增强，不进 R1。

**为什么身份模型必须在 R1 定对**：接入方 App 的终端用户不可能来平台注册账号，身份在接入方体系里。
若 R1 按「所有人都是平台账号」实现，App 一接入就要推翻身份模型，而 `turn.user_id`、
`long_term_memory`、`channel_identity` 全挂在它上面——这是最难改的部分。
所以 R1 保留三元组身份，但鉴权手段从简。

**凭证**：

```
appKey        公开标识，随请求传递
appSecret     仅接入方后端持有，平台侧加密存储（密钥来自环境变量，缺失即启动失败）
```

请求头：`X-App-Key` / `X-App-Secret` / `X-External-User-Id` / `Idempotency-Key`。

| 校验项 | 规则 | 失败响应 |
|---|---|---|
| 应用存在且启用 | `tenant_app.status = ENABLED` | 403 |
| 凭证一致 | 常量时间比较，防时序侧信道 | 401 |

`appSecret` 在日志、诊断、异常消息中一律不出现，只出现 `appKey`。
**后期增强路径**（不在 R1）：改为 HMAC-SHA256 签名 + 时间戳 + nonce 防重放 → 密钥轮换窗口
→ App 直连的 user-token 换发。

**外部用户身份映射**：

```
(tenant_id, app_id, external_user_id) → channel_identity.user_id
```

首次调用自动建立映射并创建内部用户，后续复用。**平台不校验 `external_user_id` 的真实性**
（信任边界在接入方：它是自己的用户体系），但严格保证不同租户、不同应用的同名外部用户互相隔离。
请求体中任何内部身份字段（`userId` / `tenantId`）一律忽略——身份只由凭证校验结果 +
`X-External-User-Id` 决定。

**幂等**：`Idempotency-Key` 请求头，作用域为 `(tenant_id, app_id)`，不同应用相同键互不命中。
- 相同键 + 相同请求体 → 返回原 `turnId`，不重复执行模型调用
- 相同键 + 不同请求体 → 409 冲突，不覆盖原轮次
- Redis 存 `key → turnId`，TTL 24h

**配额限流**：应用级令牌桶（Redis，多实例共享），超限返回 429 + `Retry-After`。
单应用打满配额不得影响其他应用与租户——多租户 SaaS 的基本要求。
**双实例下配额按应用维度全局累计**，不出现「每个实例各算一份」导致实际配额翻倍。

**返回方式**：R1 只提供事件流订阅（`POST /api/v1/turns` 拿 `turnId` →
`GET /api/v1/turns/{turnId}/events` 订阅）。接入方需要一次性结果时，自行订阅至终态或按
`turnId` 查询轮次状态。同步返回模式（服务端等待终态）后期按需补充——
它是接入便利性包装，不是 Agent 核心能力。

**网关层强制隔离**：网关完成凭证校验与身份解析后，把 `{tenantId, appId, userId, externalUserId}`
注入请求上下文；业务代码只从上下文对象取身份，**不得从请求体或请求头直接读身份字段**
（由 ArchUnit 门禁校验）。上下文在请求结束时必须清理，防止线程池复用串租户。

## 5. 多实例语义与故障降级

| 状态 | 存放 | 多实例保障 |
|---|---|---|
| 会话凭证、租约、限流、压缩状态 | Redis `aics:*` | SET NX PX / 原子递增；无 JVM 内存态 |
| **企微长连接持有权** | Redis `aics:channel:conn:{botId}` | SET NX PX + 看门狗续期；单 BotID 全局唯一连接 |
| **`req_id` / `stream.id` / `turnId` 映射** | Redis `aics:channel:stream:{turnId}` | TTL 覆盖 24h 回复窗口；跨实例可恢复 |
| 渠道反馈 id → `turn_id` | Redis `aics:channel:feedback:{id}` | 反馈事件可反查轮次 |
| 轮次、事件、诊断、记忆、账号 | MySQL | 唯一键幂等 + 租户条件 |
| 终态事件、异步蒸馏触发、**渠道轮次分发** | Kafka `aics.*` | consumer group 分担；消费侧幂等 |
| **渠道流式内容回传** | Kafka `aics.channel.stream.{botId}` | 按 botId 分区，保证同会话顺序 |
| 全局序号 | DB 自增 / Redis INCR | 不用进程内 AtomicLong |
| 定时清理（去重表、过期记忆） | 分布式锁或幂等批扫 | 单 Pod 执行或天然无竞态 |

**渠道层的单点语义（必须显式承认）**：长连接是全局单例，持连接实例故障到租约过期之间
渠道不可用（秒级窗口）。这是官方协议约束，不是本设计取舍。缓解手段：租约 TTL 取短 +
看门狗续期 + 待命实例快速接管；连接断开事件触发立即重连。执行能力不受影响——
非连接实例仍可正常处理 HTTP/SSE 链路的轮次。

### 5.1 共享存储故障降级矩阵（必须显式决策，禁止默认行为）

| 故障 | 降级行为 | 理由 |
|---|---|---|
| Redis 不可达 | **fail-closed**：提交直接拒绝并返回可重试错误；就绪探针转未就绪摘流量 | 幂等键、配额限流、会话租约、渠道连接选主都依赖 Redis，绕过会状态失控（重复执行、超发、并发同会话、连接互踢） |
| MySQL 不可达 | **fail-closed**：提交拒绝；就绪探针未就绪 | 轮次与事件是事实源，写不进去就不能对外承诺 |
| Kafka 不可达 | **降级继续**：轮次终态仍落库、SSE 仍可读终态；事件投递失败记诊断并告警 | 终态事实源是 DB，MQ 只是通知通道，不能因通知失败丢业务结果 |
| Redis Pub/Sub 不可用 | **降级继续**：SSE 退化为低频轮询 `turn_event` 表，延迟升高但内容完整 | 持久化事件表是兜底事实源 |
| 主模型/降级模型全不可用 | 推兜底话术 + 落失败终态 | 不把底层错误裸露给用户 |
| 小模型旁路超时 | 保守降级（守卫只收紧不放松；摘要/蒸馏跳过） | 旁路失败不阻断主链路 |
| MCP server 不可达 | **启动即失败**，不做「无工具」静默启动 | 工具能力是契约的一部分，静默缺失会让模型编造结果 |
| 企微长连接不可达 | 启动明确报错 + 持续重连告警，不静默降级成「渠道已就绪」 | 假就绪会让用户消息黑洞 |
| 单实例崩溃 | 其余实例继续服务；租约 TTL 到期后可接管；悬挂轮次由超时补偿收口 | 多实例高可用的基本要求 |

### 5.2 优雅停机与健康探针

- **优雅停机**（SIGTERM）：置「不再接收新轮次」→ 在途轮次在宽限期内收口到明确终态并发布事件
  → 主动释放会话租约与企微连接租约（**主动释放让备实例立即接管，不必等 TTL**）
  → 关闭 Kafka 消费者（触发 rebalance）→ 超出宽限期强制标记中断终态。
  强制 kill 场景靠租约 TTL + 超时补偿兜底，不留永久「处理中」轮次。
- **探针**：liveness 只反映进程自身（避免依赖抖动引发重启风暴）；
  readiness 反映 Redis/MySQL/Kafka/模型可达性，未就绪即从负载均衡摘除但不退出进程。

### 5.3 并发容量与背压

- 轮次执行池：有界线程池 + 有界队列 + 明确拒绝策略（返回可重试容量错误），禁止无界排队。
- 模型并发、DB 连接池、Redis 连接池、Kafka 消费者并发：全部有界配置，按实例独立生效。
- **租户级配额**：防止单一租户打满全局容量拖垮其他租户。
- 容量参数集中在配置里，扩容单机吞吐不改代码。
- 内存与连接数在高压下必须稳定在配置上限内，不允许持续增长至 OOM。

## 6. 可观测与配置

- Micrometer + Prometheus registry，指标名 `aics_turn_total`、`aics_model_call_ms`、
  `aics_tool_call_total`、`aics_guard_block_total`、`aics_rate_limit_total`、`aics_model_degraded_total`。
  现有 `cs-prometheus` 抓取 7070 的 `/actuator/prometheus`，**本工程不启动也不占用 9090**。
- 配置类：`AiCsProperties` 顶层 + `ModelProperties` / `ChannelProperties` / `McpProperties` /
  `GuardProperties` / `MemoryProperties` 等嵌套，全部 `@ConfigurationProperties(prefix="ai.cs")`，
  启动 `@Validated` + 显式 fail-fast 检查。后期 Apollo 迁移只换配置源，不动业务代码。
- `application.yml` 明文密钥仅本地；`.gitignore` 排除 `application-local.yml`，避免误提交。

## 7. 测试策略（实现后执行，本阶段不出报告）

1. **单元层**：守卫规则、脱敏、租户处理器、幂等键、压缩收益守卫。
2. **集成层**：MyBatis-Plus 真实 MySQL、Redis 租约/限流、MCP `tools/list` 与真实工具调用、
   两个真实模型的流式调用、SSE 断线续读。
3. **E2E 层**（真实链路，非 mock）：
   - 登录 → 提交 → SSE 逐字 → 终态 → 诊断可回查
   - 注入攻击被拦且无模型调用记录
   - 模型自主调用 `get_order` 并基于真实订单数据作答
   - 多轮指代接续、会话关闭蒸馏、新会话召回长期记忆
   - 幂等重提、并发租约、中断、模型全失败兜底
   - 渠道（企微长连接）：连接选主、订阅、入站解析与去重、身份映射、增量转全量节流推送、终态收口
4. **多实例 E2E**：起 2 个实例（7070 + 7071）共享同一 Redis/MySQL，验证凭证共享、租约互斥、
   事件不重不漏、跨实例 SSE 实时推送、企微连接选主与主备接管、故障转移。
5. **容量与高可用验收**（见 §9）：多实例压测 + 故障注入 + 优雅停机。
6. 通过后输出 `docs/R1-测试报告.md`，明确区分「已端到端验证 / 仅验证局部 / 未验证」。

## 8. 风险与待确认项

| # | 事项 | 影响 | 处理 |
|---|---|---|---|
| 1 | 企微长连接是全局单连接，持连接实例是单点 | 该实例故障到租约过期之间渠道不可用（秒级） | 官方协议约束，非设计取舍。短租约 TTL + 看门狗续期 + 待命实例接管；执行能力与连接解耦，不受影响 |
| 2 | 8081 MCP server 当前未启动 | 工具调用 E2E 无法执行 | 测试前按 README 拉起（JDK21 + Maven），不写替身 |
| 3 | `gpt-6-luna` key 明文在 8080 配置里 | 需复制到新工程 | 用户自行填入新 `application.yml`，不在此文档明文 |
| 4 | AgentScope 2.0.4 与 Spring Boot 3.5 依赖矩阵 | 可能版本冲突 | 不 import BOM；冲突用 `dependencyManagement` 显式收敛 |
| 5 | 第一章能力面较宽（9 capability） | 实现周期长 | 按 `tasks.md` 的增量顺序推进，每个增量结束都能跑通并留验证记录 |
| 6 | 企微 Secret 已在截图/对话中暴露 | 凭证泄露风险 | R1 上线前在企微后台刷新一次（旧 Secret 立即失效），同步更新配置 |
| 7 | 渠道限流 30 条/分钟与流式体验冲突 | 逐 token 推送会被限流 | 增量累加为全量 + 时间窗合并节流，这是硬需求不是优化项 |
| 8 | 10 分钟流式时限 vs 长工具链 | 流被服务端自动结束 | 独立看门狗在安全阈值强制 `finish=true` 收口并记超时终态 |
| 9 | **目标并发/吞吐/SLA 绝对值尚未给定** | 无法定义压测通过阈值 | 规格已按「有界容量 + 明确背压 + 压测验收」定义；绝对值待用户拍板后写入 §9 |
| 10 | SSE 原方案（300ms 轮询 DB）在高并发下会打爆数据库 | 订阅量上升即瓶颈 | 已改为 Redis Pub/Sub 实时主路径 + DB 低频兜底（§4.2） |
| 11 | **主模型端点境内直连不可达**（实测 `CONNECT tunnel failed 502`） | 不配代理则主链路全部失败 | 出向客户端按端点支持代理配置（`ai.cs.model.primary.proxy-host/port`）；生产网络可直连时留空即可，不写死在代码里 |
| 12 | **既有 Kafka 广播地址为 `127.0.0.1:9092`**（`KAFKA_ADVERTISED_LISTENERS`） | 容器内 `127.0.0.1` 不是宿主机，容器化运行无法完成元数据握手 | 不擅自改既有 Kafka 配置。R1 多实例 E2E 用宿主机双进程（7070/7071）验证；容器化消费 Kafka 需为其增加容器可达的广播监听器，属独立事项 |
| 13 | **Maven 全局 settings 把 `*` 镜像到不可达的公司 nexus** | 联网构建失败；离线构建时本地已缓存依赖被判 `present, but unavailable`（来源 id 不匹配） | 提供可选项目级 `tools/maven-settings.xml`（id=central 指向中央仓库），`mvn -s tools/maven-settings.xml` 兜底；不改全局配置，nexus 恢复后仍走公司治理 |
| 14 | 技术选型不得因「客服场景」降级 | 用场景当借口会选到简化实现，达不到工业级能力要求 | 见 CONSTITUTION §1.0：场景只是载体，选型以工业级主流成熟方案为唯一判据（如熔断重试用 Resilience4j 而非手写、追踪按 OTel 语义约定、架构约定用 ArchUnit 门禁） |
| 15 | **产品形态判断错误**：初版把平台当「带网页的客服系统」，身份模型假设所有提问者都是平台账号、工具硬编码 8081 | App 接入时身份模型要推翻，`turn.user_id` / `long_term_memory` / `channel_identity` 全部受影响 | 已改为三元组身份（租户 + 应用 + 外部用户）与租户级工具配置（§4.4 / §4.10）。**身份与数据模型按商用形态设计，鉴权手段从简** |
| 16 | **R1 范围过宽会冲掉学习重心**：接入治理（签名、轮换、版本、webhook、审计、计费）与运营功能（转人工、坐席、质检、报表）不是 Agent 技术 | 实现周期拉长，核心链路打磨不足 | R1 只做 Agent 技术栈 + 最小接入面；接入治理与运营功能全部移出，后期按需增强。取舍原则见 `proposal.md` 末尾 |
| 17 | 企微渠道属渠道适配，与 Agent 技术正交且工作量大（8 Requirement / 27 Scenario） | 占用 R1 大量实现与验证成本 | 待用户确认是否留在 R1；开放 API + 内部验证页已足够验证完整 Agent 链路 |

## 9. 容量与高可用目标

**设计原则**：容量能力靠「无状态 + 共享存储 + 有界资源 + 明确背压 + 水平扩容」实现，
不靠单机堆硬件。所有容量参数有界、可配、按实例独立生效。

**待用户拍板的绝对指标**（未定前不写入代码默认值，配置项先留占位）：

| 指标 | 建议值 | 说明 |
|---|---|---|
| 集群目标并发轮次 | 待定 | 同时在执行的轮次数（= 集群执行池总容量） |
| 提交吞吐 | 待定 | 每秒可接受的提问提交数 |
| 首字延迟 P95 | 待定 | 提交到首个 `delta` 事件 |
| 完整轮次 P95 | 待定 | 受模型耗时主导 |
| 可用性目标 | 待定 | 如 99.9%，需明确是否含模型供应商故障 |
| 实例数与扩容基线 | 待定 | 单实例可承载的并发轮次，用于反推实例数 |

**验收方式（不依赖具体数值即可执行）**：
1. 多实例压测：按目标并发施压，验证错误率、延迟分位、内存与连接数稳定在上限内，
   无状态错乱、无重复执行、无事件丢失。
2. 故障注入：随机 kill 实例，验证服务不中断、在途轮次收口、租约可接管。
3. 优雅停机：验证流量平滑转移、在途轮次收口、租约主动释放。
4. 订阅放大验证：并发 SSE 订阅数增长时，数据库查询量不随之线性增长。
5. 租户隔离验证：单租户打满容量时其他租户仍可用。

**未验证即未通过**：单实例测试结果不得作为高可用能力通过的依据。
