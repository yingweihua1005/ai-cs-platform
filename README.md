# ai-cs-platform

公司级智能客服 Agent 平台。按**工业级商用线上应用标准**建设，不是 demo。

> 智能客服只是业务落地场景，真实目标是掌握工业级智能体应用开发技术。
> 技术选型以「工业级、主流、成熟」为唯一判据，不因业务场景简单而降级或自造轮子。

## 当前状态

**第一章（R1：商用级 Agent 最小闭环）处于「需求与方案已定稿，实现刚开始」阶段。**

| 阶段 | 状态 |
|---|---|
| 需求文档（proposal + 10 份规格） | 已完成，`openspec validate --all --strict` 通过（40 Requirement / 104 Scenario） |
| 技术实现方案（design + tasks） | 已完成，93 条带判据的任务清单 |
| 工程骨架（配置、fail-fast、traceId、统一响应、全局异常） | 已完成 |
| 数据层与租户、轮次与 SSE、模型网关、上下文记忆、输入守卫、工具调用、企微渠道、可观测、多实例高可用 | **未开始** |
| E2E 自测与测试报告 | 未开始 |

进度事实源是 [`openspec/changes/r1-core-agent-loop/tasks.md`](openspec/changes/r1-core-agent-loop/tasks.md)：
每条任务带**可机械验证的判据**（命令输出、表结构、接口响应、日志字段、指标可抓取），
做不到判据就不算完成。

## 五章规划

| 章节 | 范围 | 状态 |
|---|---|---|
| R1 | Agent 最小闭环（租户、对话轮次、SSE、模型网关、记忆、守卫、工具调用、企微接入、可观测基线） | 进行中 |
| R2 | RAG / 知识库（复用独立知识库服务，不直连 ES 建索引） | 未开始 |
| R3 | 多智能体协同 | 未开始 |
| R4 | 可观测 / Langfuse | 未开始 |
| R5 | 评测体系 / 金标集 | 未开始 |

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
├── CONSTITUTION.md              # 工程宪法：不可协商的原则（人读）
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
依赖注入一律构造器注入 + final 字段。

**Lombok**：数据载体类用 `@Data`；枚举 / 全 final 字段类 / 异常类只加 `@Getter`。
含密钥字段（`apiKey` / `secret` / `password` / `token`）**必须**加 `@ToString.Exclude`，
否则 `@Data` 生成的 `toString()` 会把密钥写进日志。

**日志**：统一 SLF4J + Logback（Spring Boot 默认），代码里用 `@Slf4j`，不引入 log4j2。

## 快速开始

### 前置

- JDK 21（macOS：`export JAVA_HOME=/opt/homebrew/opt/openjdk@21`）
- MySQL 8（3306）、Redis 7（6379）、Kafka（9092）
- MCP server（127.0.0.1:8081），按需启动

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
2. **工具选择权在 Agent + 模型**。工具名 / schema 的唯一事实源是 MCP `tools/list`，
   业务代码与前端不得维护工具名清单或映射层。
3. **验收标准是「真实链路是否成立」**，不是「测试是否通过」。
   汇报必须区分「已端到端验证 / 仅验证局部 / 未验证」。
4. **多实例为默认前提**。任何跨请求/跨轮次/跨会话状态一律放 MySQL/Redis/Kafka，
   **不得用 JVM 进程内内存**承载需要全局一致的状态；全局单例资源必须分布式选主。
5. **共享存储故障必须有显式决策**（fail-closed / fail-fast / 降级继续），
   禁止依赖框架默认行为。Redis/MySQL 不可达 fail-closed；Kafka/PubSub 不可达可降级；
   MCP/企微不可达 fail-fast。
6. **详细中文注释 + 阿里 Java 编程规范**。类、方法、方法体内重要逻辑都要有注释。
7. **规格可追溯**。每条实现任务对应 `specs/**/spec.md` 的验收场景。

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
