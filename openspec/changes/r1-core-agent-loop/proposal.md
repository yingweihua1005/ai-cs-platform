# Proposal: R1 商用级 Agent 最小闭环

> 状态：**需求文档，待确认**。确认前不进入实现阶段。
> 本文件 + `specs/` 下的增量规格共同构成第一章《需求文档》；`design.md` + `tasks.md` 构成《技术实现方案》。

## Why

公司需要一个可独立上线、可演进的智能客服 Agent 平台。第一章要交付的不是骨架或演示，而是
**一次完整生产发布**：真实模型驱动的「提问 → 回复」闭环，具备租户隔离、流式输出、上下文记忆、
输入守卫、真实工具调用、企业微信接入，以及线上运行必需的可观测、幂等、限流与降级能力。
后续 R2~R5（RAG / 多智能体 / Langfuse / 评测）在此之上增量发布，不推翻本层。

## What Changes

- 新建独立 Maven 工程 `ai-cs-platform`，包根 `com.ai`，服务端口 **7070**，独立数据库与 Redis 键空间，
  不影响现有 8080 / 8083 及其中间件。
- 建立租户 + 账号登录体系：所有业务数据带 `tenant_id`，账号密码 BCrypt，会话凭证 Redis 共享。
- 建立网页控制台：登录页 + 对话页（左侧可收缩侧栏、历史会话、SSE 流式渲染）+ 版本号与版本更新记录页；
  静态页面随应用部署在 `src/main/resources/static/`，采用 HTML + CSS + jQuery，不引入前端构建链。
  登录是身份链路起点：提问归属、会话列表、订单查询、记忆召回全部依赖「当前是谁」。
- 建立一轮对话的完整执行链路：幂等提交 → 限流 → 会话租约 → 异步执行 → SSE 事件流 → 终态收口。
- 接入两个**真实**模型：主模型 `gpt-6-luna`（对话主链路），小模型 `agnes-2.5-flash`
  @ `https://aigw.hnygtx.com/v1`（守卫语义复核、摘要、记忆蒸馏等旁路）。
- 实现短期记忆（多轮上下文 + token 预算压缩）、长期记忆（跨会话偏好召回）、会话摘要（会话关闭异步蒸馏）。
- 实现输入守卫：敏感词/注入规则的确定性快筛 + 小模型语义二级复核（只收紧不放松）。
- 实现工具调用：Function Calling 与真实 MCP server（8081，工具 `get_order` / `get_ticket` / `sum_amounts`），
  工具名/schema 以 MCP `tools/list` 为唯一事实源。
- 实现 HTTP + SSE 接入，并接入企业微信智能机器人渠道（**长连接模式**：主动 WebSocket 订阅、
  分布式选主保单连接、增量转全量节流推送、终态强制收口、用户反馈事件落库）。
- 建立 R1 可观测基线：`traceId`、结构化日志、Micrometer 指标、轮次诊断落库（脱敏）。
  本发布**不引入 Langfuse**（R4 范围），但埋好 OTel 语义约定与 traceId。
- 提供 Docker Compose 编排（只编排本应用，外部引用既有 MySQL/Redis/Kafka/ES）。
- 建立 E2E 自测与测试报告流程，含**多实例 E2E、容量压测与故障注入**。

## Capabilities

### New Capabilities

- `tenant-auth`: 租户隔离、账号登录、会话凭证与鉴权
- `web-console`: 网页控制台——登录页、对话页（侧栏可收缩 + 会话列表 + SSE 流式渲染）、
  版本号入口与版本更新记录页；身份链路起点，所有提问与数据归属当前登录身份
- `chat-turn`: 一轮对话的提交、幂等、限流、租约、异步执行与终态收口
- `streaming-sse`: HTTP + SSE 流式回复、断线续读、心跳与终态事件
- `model-gateway`: 主/小模型分级调用、超时重试、失败降级与兜底话术
- `context-memory`: 短期上下文、长期记忆召回、会话摘要蒸馏
- `input-guard`: 敏感词与提示词注入的规则快筛 + 语义二级复核
- `tool-calling`: Function Calling 与真实 MCP 工具发现/调用/结果回喂
- `wecom-channel`: 企微智能机器人长连接接入、连接选主、入站解析去重、身份映射、流式全量推送与反馈事件
- `observability-baseline`: traceId、结构化日志、指标、诊断落库与脱敏
- `multi-instance-ha`: 实例无状态、优雅停机、健康探针、并发容量与背压、共享存储故障降级、高并发流式推送、容量与高可用验收

### Modified Capabilities

（无。本工程为新建，`openspec/specs/` 当前为空。）

## Impact

- **新增系统**：`ai-cs-platform`（7070）、独立 schema、独立 Redis key 前缀 `aics:`、独立 Kafka topic 前缀 `aics.`。
- **外部依赖（真实，非替身）**：
  - OpenAI 兼容主模型端点（`api.openai.com/v1`，`gpt-6-luna`）
  - 小模型端点 `https://aigw.hnygtx.com/v1`（`agnes-2.5-flash`，已 curl 实测可用）
  - MCP server `http://127.0.0.1:8081/mcp`（`/Users/yingweihua/Documents/ChatGPT/AI/mcp-test-server`，用时启动）
  - MySQL 8.4（本机 3306）、Redis 7.2（本机 6379）、Kafka 3.9.0（Docker `gw-kafka`:9092）
  - Prometheus `cs-prometheus`:9090（**只作为指标抓取方，本工程不占用 9090**）
  - 知识库服务 8083（R2 才调用，R1 不依赖）
- **不影响**：现有 8080 客服平台、8083 知识库服务、其数据库与 Redis 键空间、所有已运行容器。
- **待补真实契约（阻塞对应能力，不造替身）**：无。企微智能机器人 BotID / Secret 已提供，
  长连接模式**不需要公网域名、不需要 AES 加解密、不需要 access_token**，本地即可闭环验证。
  真实约束是官方「同一机器人同时只能有一条有效长连接」，已用分布式选主解决（见 `design.md` §4.7）。
- **非目标（本发布不做）**：RAG 检索（R2）、多智能体编排（R3）、Langfuse（R4）、金标集评测（R5）、
  Apollo 配置中心（后期接入，但配置形态已按可迁移设计）。
  前端**不追求**现代前端工程化（不引入 React/Vue/构建工具/包管理），
  采用 HTML + CSS + jQuery 静态页面随应用部署——本项目目标是掌握工业级智能体后端开发，
  前端只需满足「能提问、能看流式回复、能确认当前身份」的使用需求，不作为技术练习对象。

## 非功能需求（商用线上标准）

| 项 | 要求 |
|---|---|
| 部署形态 | K8s 多 Pod / 至少 2 实例共享同一 Redis+MySQL，无 JVM 内存态承载全局状态 |
| **无状态** | 实例不持有任何跨请求/跨轮次/跨会话的进程内状态；全局一致状态一律 Redis/MySQL/Kafka |
| **高可用** | 单实例故障不中断服务；优雅停机主动释放租约；强制 kill 靠 TTL + 超时补偿自愈；探针存活与就绪解耦 |
| **高并发** | 执行池/连接池/消费者并发全部有界 + 明确背压；租户级配额隔离；实时推送走 Redis Pub/Sub 不放大 DB 压力 |
| 渠道单例 | 企微长连接全局单条，Redis 租约选主 + 看门狗续期 + 待命接管；连接与执行解耦 |
| 容量验收 | 多实例压测 + 故障注入 + 优雅停机；单实例测试不算高可用通过 |
| 编码规范 | 遵守《阿里巴巴 Java 开发手册》，与三层中文注释规范并行（`CONSTITUTION.md` §7） |
| 配置 | `@ConfigurationProperties` 类型化；关键地址/密钥缺失即启动失败（fail-fast） |
| 注释 | 类、方法、方法体内关键逻辑三层中文注释，与实现同 PR（`CONSTITUTION.md` §6） |
| 幂等 | 客户端提交带幂等键；同会话同一时刻只允许一轮执行（Redis 租约） |
| 降级 | 模型全失效推兜底话术并记终态失败；旁路能力失败不阻断主链路 |
| 脱敏 | PII 落库/日志/诊断详情前打码或令牌化 |
| 可观测 | 每请求 traceId；核心指标可抓取；每条诊断可按 turnId 回查 |
| 交付 | Docker Compose 一键起本应用；E2E 自测通过后输出测试报告 |
