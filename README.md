# ai-cs-platform

公司级智能客服 Agent 平台。按**工业级商用线上应用标准**建设，不是 demo。

> 智能客服只是业务落地场景，真实目标是掌握工业级智能体应用开发技术。
> 技术选型以「工业级、主流、成熟」为唯一判据，不因业务场景简单而降级或自造轮子。

## 产品形态

平台是**可被其他平台接入的 Agent 能力服务**，不是「一个带网页的客服系统」：

| 调用方 | 接入方式 | 身份来源 |
|---|---|---|
| 接入方 App 业务后端（主要） | HTTP + SSE | 请求头声明租户与用户标识 |
| 企微智能机器人 | WebSocket 长连接 | 企微外部用户标识 |
| 内部开发/运维 | 网页控制台（内部验证入口） | 内部账号 BCrypt |

**重心是智能体开发技术本身**——身份怎么传、接入怎么鉴权都是接入面的事，用最简方式实现即可：

1. **身份传递从简**：请求头声明租户与用户标识，入口校验后注入上下文；业务代码只从上下文取身份。
   应用凭证、签名、配额、审计属接入治理，不进 R1。
2. **工具端点来自配置**，代码不硬编码；工具定义以真实端点 `tools/list` 为唯一事实源；
   工具调用的身份上下文由平台注入，模型填入的用户标识一律被覆盖（安全红线）。
3. **网页控制台只是内部验证入口**——不是面向终端用户或坐席的界面。

## 当前状态

**第一章（R1：商用级 Agent 最小闭环）处于「需求与方案已定稿，实现刚开始」阶段。**

| 阶段 | 状态 |
|---|---|
| 需求文档（proposal + 11 份规格） | 已完成，`openspec validate --all --strict` 通过（51 Requirement / 157 Scenario） |
| 技术实现方案（design + tasks） | 已完成，106 条带判据的任务清单 |
| 工程骨架（配置、fail-fast、traceId、统一响应、全局异常、repository 基类、Lombok） | 已完成 |
| 数据层与租户、轮次与 SSE、模型网关、上下文记忆、输入守卫、工具调用、企微渠道、可观测、多实例高可用 | **未开始** |
| E2E 自测与测试报告 | 未开始 |

进度事实源是 [`openspec/changes/r1-core-agent-loop/tasks.md`](openspec/changes/r1-core-agent-loop/tasks.md)：
每条任务带**可机械验证的判据**（命令输出、表结构、接口响应、日志字段、指标可抓取），
做不到判据就不算完成。

## 章节规划

| 章节 | 范围 | 状态 |
|---|---|---|
| R1 | Agent 最小闭环：租户隔离、对话轮次、流式推送、模型网关、记忆、守卫、工具调用、可观测基线、多实例高可用 | 进行中 |
| R2 | RAG / 知识库（复用独立知识库服务）+ 转人工与坐席接管 + 接入治理增强 | 未开始 |
| R3 | 多智能体协同 | 未开始 |
| R4 | 可观测 / Langfuse | 未开始 |
| R5 | 评测体系 / 金标集 | [进行中，含 7070 双通道验收](openspec/changes/r5-agent-evaluation/tasks.md) |
| R6 | 运营与商业化：质检、报表、计费 | 未开始 |

**R1 的取舍原则**：重心是**智能体开发技术**（轮次闭环、模型网关、上下文记忆、输入守卫、
工具调用、流式推送、可观测、多实例高可用）。身份传递用最简方式实现即可；
接入治理（应用凭证、签名、轮换、版本、webhook、配额、审计、计费）与运营功能（转人工、
坐席工作台、质检、报表）不属 Agent 技术，R1 一律不做，后期按需增强。

## 技术栈

| 组件 | 选型 |
|---|---|
| JDK | 21 |
| 框架 | Spring Boot 3.5.16 |
| Agent 框架 | AgentScope Java 2.0.4（不 import 其 BOM） |
| 数据库 | MySQL 8.4 + MyBatis-Plus 3.5.18 + Flyway |
| 缓存 / 共享状态 | Redis 7.2 |
| 消息 | Kafka 3.9.0（spring-kafka） |
| 熔断重试 | Resilience4j 2.4.0（禁止手写重试） |
| 工具协议 | MCP SDK 0.17.2 |
| 指标 | Micrometer + Prometheus |
| 架构门禁 | ArchUnit 1.3.0 |

- 服务端口 **7070**（9090 已被 Prometheus 占用，不得使用）
- 包根 `com.ai`，独立库 `ai_cs_platform`，Redis 键前缀 `aics:`，Kafka topic 前缀 `aics.`
- 与既有 8080 / 8083 平台完全隔离：不复用其库、键空间、端口

## 工程结构

```
ai-cs-platform/
├── AGENTS.md                    # AI 编码助手入口导航：先读顺序 / 真实命令 / 红线速查（指针，不复制规范）
├── CONSTITUTION.md              # 工程宪法：不可协商的原则（人读，事实源）
├── openspec/
│   ├── config.yaml              # SDD 门禁：context + rules（工具读）
│   └── changes/r1-core-agent-loop/
│       ├── proposal.md          # 需求文档
│       ├── design.md            # 技术实现方案
│       ├── tasks.md             # 任务清单（进度事实源）
│       ├── overview.md          # 讲解性正文
│       └── specs/               # 10 份增量规格（纯契约）
├── src/main/java/com/ai/        # 包根 com.ai
├── src/main/resources/
├── docs/                        # 可分享 HTML（由 tools/render-docs.py 单向生成）
├── notes/                       # 项目交流记录
└── tools/
    ├── render-docs.py           # Markdown → HTML 渲染器（零依赖）
    └── maven-settings.xml       # 可选：离线/内网构建用
```
一级包：`config` / `agent` / `common` / `utils` / `controller` / `service` / `repository` / `mapper` / `entity` / `dto`。
依赖方向单向：`controller → service → repository → mapper`，`service` 不得直接依赖 `mapper`。
**service 层为「接口 + impl」结构**：`service/` 只放接口（`TurnService` / `TurnStreamService` /
`TurnChatService` / `AuthService`），实现类在 `service/impl/`，实现类是唯一允许依赖
repository/mapper/Redis 客户端的业务层（CONSTITUTION §7.1，由 ArchUnit 门禁
`ArchConventionsTest` 在构建期强制）。
依赖注入一律构造器注入 + final 字段。

**两种对话入口并存**（2026-12-06 起，按场景选用，实现互相独立）：

| 入口 | service 链路 | 特点 |
|---|---|---|
| `POST /api/turns` + `GET /api/turns/{id}/events?after=N` | `TurnService` + `TurnStreamService` | 分离式：异步执行 + 事件落库 + Pub/Sub + 断线续读，服务企微渠道与多消费者 |
| `POST /api/turns/stream` | `TurnChatService` | 合并式（Coze/Dify stream 风格）：单请求提交+流式应答，执行绑连接、无事件设施，服务网页/App |

**Lombok**：数据载体类用 `@Data`；枚举 / 全 final 字段类 / 异常类只加 `@Getter`。
含密钥字段（`apiKey` / `secret` / `password` / `token`）**必须**加 `@ToString.Exclude`，
否则 `@Data` 生成的 `toString()` 会把密钥写进日志。

**日志**：统一 SLF4J + Logback（Spring Boot 默认），代码里用 `@Slf4j`，不引入 log4j2。

## 快速开始

### 前置

- JDK 21（macOS：`export JAVA_HOME=/opt/homebrew/opt/openjdk@21`）
- MySQL 8（3306）、Redis 7（6379）、Kafka（9092）
- 已配置的 MCP Server 必须在启动重试预算内可达。本地默认端点为 `http://127.0.0.1:8081/mcp`。
  在 `.env` 中设置 `AICS_MCP_CALLER_SECRET`，与本地服务端的 `CALLER_SECRET` 保持一致。
  启动握手或发现工具时遇到暂时性网络故障，默认最多尝试 4 次，依次等待 1、2、4 秒。
  `AICS_MCP_STARTUP_MAX_ATTEMPTS` 取 1～6，设为 1 关闭重试。
  `AICS_MCP_STARTUP_BACKOFF_MS` 指定首次等待毫秒数，范围 1～10000。此策略不会重放业务调用。

### MCP 工具命名

模型和诊断统一使用 `clientId__原始工具名`。例如配置的 `ai.cs.mcp.clients[].id` 为 `main-mcp` 时，
模型看到 `main-mcp__get_order`，服务端仍收到 `get_order`。同一工具由多个客户端提供时可以分别调用。
单端点同样使用前缀，本地记忆工具保留原名。部署时保持客户端 ID 唯一且跨实例稳定。

- 客户端 ID 限 1～61 位英文字母、数字、下划线或连字符。完整工具名限相同字符集且最长 64 位。
- 领域配置 `exclude-tools` 可指定完整名排除一个来源，也可沿用原名排除本领域内全部同名工具。
- 切换版本后，诊断查询和按完整名配置的规则需要使用新名称，服务端无需改名。

### 配置密钥

密钥**不写入版本库**。`application.yml` 中 `api-key` 只有环境变量占位、无默认值，
缺失时进程启动失败（fail-fast），不会静默降级成「无模型也能启动」。

```bash
cp .env.example .env
# 编辑 .env 填入真实密钥
set -a && source .env && set +a
```

### 构建与运行

```bash
mvn -o compile          # 离线编译
mvn test                # 单元测试
mvn spring-boot:run     # 启动，默认 7070
```

如遇全局 Maven mirror 不可达，可用项目内 settings：

```bash
mvn -s tools/maven-settings.xml clean package
```

### 在 7070 同时运行客服与评测

本机使用 JDK 21。准备好两个工程各自的真实 `.env`、Redis 环境标记和专用授权，详见[评测设计](openspec/changes/r5-agent-evaluation/design.md)。普通账号从 [7070 登录页](http://127.0.0.1:7070/login) 进入。工作台界面在 [8091](http://127.0.0.1:8091/)，向同一个 7070 提交评测。启动前先确认没有在途任务和端口冲突。

```bash
# 在客服工程中，仅构建已提交的客服源码并记录真实制品摘要。
python3 tools/evaluation.py build-cs
# 若原 .env 开启企微且缺少租户绑定，先显式导出已确认的 AICS_WECOM_TENANT_ID。
python3 tools/evaluation.py cs
```

工作台已有可运行制品时，在客服工程的另一终端按以下方式传入新摘要，保留工作台自己的目标配置。若工作台的 `.env` 已显式固定 `AQP_AICS_BUILD`，须核对其与本次制品一致。每次更新客服包后重新预检，旧计划不能跨版本复用。

```bash
AQP_AICS_BUILD="$(python3 -B -c 'import sys; sys.path.insert(0,"tools"); import evaluation as e; print(e.verified(e.CS)["artifact"]["digest"])')" && (
  cd ../agent-eval-platform && AQP_AICS_BUILD="$AQP_AICS_BUILD" python3 scripts/start.py --env .env
)
```

在客服工程中用 `python3 tools/check-coexistence.py --help` 查看回归参数。普通测试身份从 `AICS_E2E_TENANT_ID`、`AICS_E2E_USERNAME`、`AICS_E2E_PASSWORD` 环境变量读取。传入与当前版本匹配的工作台单题批次、版本和普通分离式轮次。默认核对已执行记录，`--live` 会额外发起一次真实合并式问答。

### 文档产物

`docs/` 下的 HTML 由脚本从 Markdown **单向生成**，禁止手工编辑：

```bash
python3 tools/render-docs.py          # 生成
python3 tools/render-docs.py --check  # 校验
```

## 核心工程约束

这些约束来自 [`CONSTITUTION.md`](CONSTITUTION.md) 与 `openspec/config.yaml`，不可协商：

1. **禁止为「能跑通」自造替身**。不得用硬编码假数据、模拟模型、空返回绕过环境阻塞。
   遇到阻塞如实报告，等真实契约（接口文档、地址、鉴权、幂等语义）。
2. **工具端点来自配置，代码不硬编码**。工具名 / schema 的唯一事实源是真实端点的 `tools/list` 返回，
   业务代码与前端不得维护工具名清单或映射层。同一来源重复定义或最终名称冲突时拒绝启动。
   平台从模型可见的参数定义中移除 `callerToken`，执行时使用来源客户端的密钥为认证用户签名并覆盖传入值。
3. **身份传递从简但必须注入上下文**。请求头声明租户与用户标识，入口校验后注入；
   业务代码只从上下文取身份，不直接读请求头；请求结束必须清理，防线程池复用串租户。
4. **验收标准是「真实链路是否成立」**，不是「测试是否通过」。
   汇报必须区分「已端到端验证 / 仅验证局部 / 未验证」。
5. **多实例为默认前提**。任何跨请求/跨轮次/跨会话状态一律放 MySQL/Redis/Kafka，
   **不得用 JVM 进程内内存**承载需要全局一致的状态；全局单例资源必须分布式选主。
6. **共享存储故障必须有显式决策**（fail-closed / fail-fast / 降级继续），
   禁止依赖框架默认行为。Redis/MySQL 不可达 fail-closed；Kafka/PubSub 不可达可降级；
   MCP 启动重试耗尽后拒绝启动，企微连接失败时明确告警。
7. **详细中文注释 + 阿里 Java 编程规范**。类、方法、方法体内重要逻辑都要有注释。
8. **规格可追溯**。每条实现任务对应 `specs/**/spec.md` 的验收场景。
9. **范围服务学习目标**。Agent 技术进 R1；接入治理与运营功能移出并说明后期增强路径，
   但身份模型与数据模型必须按商用形态设计，避免后续推翻重来。

## 开发流程

严格采用 OpenSpec SDD：

```
需求文档 → 技术实现方案 → 确认 → 实现 → E2E 自测 → 测试报告
```

规格变更用 OpenSpec 校验把关：

```bash
openspec validate --all --strict
```

## 交流记录

围绕本项目的技术问答沉淀在 [`notes/项目交流记录.md`](notes/项目交流记录.md)，
同步存档于 ima 知识库。
