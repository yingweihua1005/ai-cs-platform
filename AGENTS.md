# AGENTS.md — AI 编码助手入口导航

> 本文件是**入口导航层**，不是第二套方法论，也不复制规范正文。
> 规范事实源是 `CONSTITUTION.md` 与 `openspec/`；进度事实源是 `tasks.md`。
> 冲突时以事实源为准，并回写修正本文件的指针。

## 分支与工作目录

- 只在本项目原目录内切换和开发分支。除非用户明确要求，不创建额外的 Git worktree 或第二份项目目录。
- 切换分支前核对本地修改和未跟踪文件，保留用户原有工作。真实运行配置以原目录的 `.env` 为准，不覆盖、不入库，不以示例文件代替。

## 1. 开始任何工作前，按顺序读

1. `CONSTITUTION.md` —— 工程宪法：分层、注入、Lombok、日志、多实例、无替身等全部原则。
2. `openspec/config.yaml` —— SDD 门禁：技术栈事实、`context` 与 `rules`（工具可读约束）。
3. `openspec/changes/r1-core-agent-loop/proposal.md` + `overview.md` —— 交付边界与产品形态。
4. `openspec/changes/r1-core-agent-loop/design.md` —— 技术方案、失败降级矩阵、多实例语义。
5. `openspec/changes/r1-core-agent-loop/tasks.md` —— **实现进度的唯一事实源**，每条带判据。
6. 与本次改动相关的 `openspec/changes/r1-core-agent-loop/specs/<capability>/spec.md` —— 验收契约（Requirement / Scenario）。

**铁律**：改代码前先确认对应任务与验收场景；规格缺失先补工件，不要先写代码。

## 2. 怎么跑（真实命令，不要用臆测的替代命令）

- JDK：**21**。默认 JDK 17 会报「不支持发行版本 21」。
  本机：`export JAVA_HOME=/Users/yingweihua/Library/Java/JavaVirtualMachines/azul-21.0.9/Contents/Home`
- 构建/编译（全局 mirror 指向不可达的 `nexus.wanshifu.com`，必须带本地 settings）：
  `mvn -o -s tools/maven-settings.xml compile`
- 启动：`mvn -o -s tools/maven-settings.xml spring-boot:run`
  （密钥走环境变量，本地用 `.env`；`.env` 已被 gitignore，禁止入库）
- SDD 校验：`openspec validate --all --strict`
- 文档同步：改完 Markdown 工件后 `python3 tools/render-docs.py`，
  并用 `python3 tools/render-docs.py --check` 确认 HTML 与 Markdown 一致。
- 端口 **7070**；9090 归 Prometheus，不得占用。

## 3. 红线速查（出处见 CONSTITUTION.md / config.yaml，此处只提醒）

- **密钥不入库**：只放环境变量 / `.env`；API key、Secret、密码字段加 `@ToString.Exclude`。
- **禁止替身**：不用硬编码假数据、模拟模型、假 MCP、内存 Map 冒充数据库；
  环境阻塞就停下如实报告，不自造接口或占位实现。
- **fail-fast / fail-closed**：关键配置缺失即启动失败；共享存储故障拒绝服务；
  非关键依赖降级必须有告警，禁止静默降级成「无模型/无工具也能启动」。
- **多实例前提**：跨请求/轮次/会话状态一律在 MySQL / Redis / Kafka，
  不得用 JVM 内存承载需要全局一致的状态；全局资源必须分布式选主。
- **分层单向**：`controller → service → repository → mapper`；
  service 不得直接依赖 mapper；entity 不直接对外（对外用 dto）；构造器注入 + final 字段。
- **ThreadLocal 必清理**：`TenantContext`、`TraceContext`、`PageHelper.startPage`
  都要在 `finally` 清理，防止线程池复用串身份/串页。
- **分页**：统一 PageHelper 开源组件，不自造分页；分页查询必须带排序。
- **工具契约**：工具名/schema 以真实端点 `tools/list` 为唯一事实源，代码不维护清单；
  工具身份由平台注入，模型填的标识一律覆盖。
- **注释与规范**：详细中文注释（类/方法/关键分支）；遵守阿里 Java 规范；
  日志用占位符、不含密钥与未脱敏 PII。

## 4. 完成定义（每次交付都要过）

1. 改动反映到对应工件（spec/design/tasks），无 spec drift。
2. `openspec validate --all --strict` 通过。
3. `python3 tools/render-docs.py --check` 通过（工件与 HTML 同步）。
4. 对应任务的**判据**逐条有真实运行证据，区分「端到端验证 / 局部验证 / 未验证」，
   不以「测试通过」冒充「链路成立」。
5. 横切门禁组（tasks 第 11 组）在每一组交付前重跑，不是最后才做。

## 5. 当前状态

实现阶段进行中，进度以 `tasks.md` 的勾选状态为准，本文件不维护进度数字。
