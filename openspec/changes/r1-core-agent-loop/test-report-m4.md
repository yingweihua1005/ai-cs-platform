# M4 全量回归 自测报告（tasks 4.6）

> 执行时间：2026-12-07 11:01~11:20（本机真实运行，非 mock）。
> 环境：JDK 21 + MySQL 8.4 + Redis + ES 8.17.4 + 真实模型网关；双实例 7070 / 7071 共享同一套 MySQL/ES/Redis。
> 分支：`feat/r1-context-memory`。对应 `tasks.md` 4.6，方案见 `design.md §4.6` 与各阶段报告。

## 1. 范围与验收标准

4.6 原判据：**多轮指代接续、压缩无收益还原、跨会话召回、重复关闭幂等、双实例上下文共享**，
要求「五项均有真实运行证据；双实例下同一会话上下文一致」。

- 其中「跨会话召回 / 重复关闭幂等 / 双实例共享」在 M2/M3 已各自验证过，M4 作为**回归复跑**；
- 「多轮指代接续」属 M1 4.1、「压缩无收益还原」属 4.2，此前留在 M4；
- 「双实例下**同一会话**上下文一致」此前从未专门验证（M3 验的是蒸馏扫描互斥，不是会话上下文），本次重点补上；
- 本次额外落地用户 2026-12-07 新要求：**每个方法必须有方法级注释、方法体内重要逻辑要有注释**。

本报告同时补上 M3 实现的**代码/类清单**（§5），方便按图索骥查看与学习。

## 2. 校验结果

| 项 | 结果 |
|---|---|
| `mvn -o test`（最终，含注释改动） | **18/18 通过**（ArchUnit 分层门禁 3 项在内），`BUILD SUCCESS` |
| Flyway | V1/V2/V3 在双实例下均为 `success=1`，无重复迁移 |
| 双实例启动 | 7070 / 7071 均 `Started AiCsPlatformApplication`，同一 token 两边都可用 |
| `render-docs.py --check` | HTML 同步 |
| `openspec validate --all --strict` | 1 passed, 0 failed |
| 生产服务恢复 | 7070 默认配置，`/api/memory` 未带 token=401 / 带 token=200，蒸馏扫描异常 0 |

## 3. 五项判据真实 E2E 证据

| # | 判据 | 真实证据 | 结论 |
|---|---|---|---|
| ① | 多轮指代接续（M1 4.1 回归） | 会话 44：轮1「我叫张三，在杭州做木工，家里养了一只叫旺财的金毛犬」；轮2「我叫什么名字？在哪个城市工作？我的狗叫什么？」→ **「你叫张三，在杭州工作，你的狗叫旺财。」** 两轮均 `SUCCEEDED` | ✅ 端到端 |
| ② | 压缩无收益还原（4.2 回归） | 临时阈值 `trigger-tokens=600 / keep-tokens=150 / trigger-messages=4`。会话 52 四轮短消息：`160→330`（压后反而变长）→ G2 `reason=no_shrink` 拒绝、原文保留、4 轮全 `SUCCEEDED`；会话 53 三次拒绝 `246→367 / 338→417 / 384→458`；会话 54 先拒绝 `606→516`（收缩 14.9%）、再**放行** `654→455`（收缩 30.4%，`msgs=6→4`）。全量放行 1 次 / 拒绝 5 次 / 熔断 0 次 | ✅ 判据本身通过；⚠️ 放行后的指代接续未通过，见 §6 |
| ③ | 跨会话召回（M2 回归） | 新会话 49 问「我闲暇时爱做什么？别人给我发消息，什么时段回复我比较方便？」（**不含**「运动/羽毛球/游泳/晚间」字面）→ **「你闲暇时喜欢打羽毛球，也喜欢游泳；晚间回复你比较方便。」**；turn 110 `recalled_memory_ids=[8,52,6,7]`；`GET /api/memory?sessionId=49` 返回 4 条全部 `recalled=true` | ✅ 端到端 |
| ④ | 重复关闭幂等（M3 回归） | 会话 50 顺序关闭：`data:true` → `data:false`（均 HTTP 200）。会话 51 **双实例并发**关闭（7070/7071 同时 POST）两边都返回 `true`，但 `uk(session_id)` 保证最终各只有 1 条摘要；8s 扫描下 12s 内 50/51 均 `DISTILL_DONE`、`retry_count=0`，再等一个完整扫描周期仍各 1 条，日志各完成 1 次；摘要内容真实、`memories=[]` | ✅ 判据通过；⚠️ 并发返回值语义见 §6 |
| ⑤ | 双实例同一会话上下文一致 | 见下方专项 | ✅ 端到端 |

### ⑤ 专项：双实例同一会话上下文一致（此前未验证的一条）

**方法论要点**：答案正确并不足以证明上下文共享——M2 长期记忆每轮都会注入，必须排除「靠记忆答对」的可能。

1. **首次尝试发现干扰**：判据① 轮1 时模型主动调 `memory_save` 写入 id=57「张三/杭州/木工/旺财」，导致 45/46 四轮 `recalled_memory_ids` 非空。核对召回内容不含判据⑤ 的独占答案信息（苏州/B-17/展位/两天/姓林/打磨/三点）后，清理 id=57（MySQL 行 + ES 文档），**重跑**使证据干净。
2. **重跑组1**：轮1 打 **7070**「临时设定：这周我在成都调试一台编号 T-9 的带锯机」→ 轮2 打 **7071**「我在哪个城市？设备编号是什么？」→ **「成都，设备编号 T-9。」**
3. **重跑组2（反向）**：轮1 打 **7071**「临时设定：我今天的临时同事姓周，负责上漆工序，午饭约在十二点」→ 轮2 打 **7070**「我同事姓什么？负责哪道工序？午饭约几点？」→ **「姓周，负责上漆工序，午饭约十二点。」**
4. **排除干扰证据**：47/48 四轮 `recalled_memory_ids=[6,8,52,7]` 全是你原有的真实记忆（应惟华/游泳教练/羽毛球晚间回复/喜欢游泳），**不含**成都/T-9/周/上漆/十二点；长期记忆表始终 4 条、无新增 → 答案只能来自会话上下文。
5. **请求确实分发到两个实例**：7070 处理 turnId 106/109，7071 处理 107/108（同一个 7070 签发的 token 分别打到两个端口，顺带验证凭证跨实例可用）。
6. **共享状态证据**：Redis key `aics:agent:session:1:1/47:agent_state`、`.../48:agent_state` 按 `sessionId` 维度组织、**不含实例标识**，带 `:ver` 乐观版本键 → 两实例读写同一份状态，无 JVM 进程内内存。

## 4. 注释规范落地（本次唯一的实现代码改动）

用户要求：每个方法都要有注释讲清「做什么」，方法体内重要逻辑也要注释，否则看不懂、无法学习。

- **扫描口径**：`src/main/java` 共 89 个 Java 文件、识别 164 个方法；精确回溯检测出 23 个缺方法级注释（其中 `MemoryTools.save/search` 是脚本被多行 `@Tool` 注解误导的误判，实际已有 Javadoc）。
- **落地**：13 个文件插入 **29 个注释块 / 61 行**，覆盖构造器、`@PostConstruct init()`、getter/`equals`/`hashCode`、SDK 钩子方法、领域异常类，均为「讲清做什么 + 为什么」而非复述代码。
- **重点补用户截图指出的** `GuardedCompactionMiddleware.onReasoning`：新增方法级 Javadoc（链路位置、流程、失败降级语义），并在方法开头补两处逻辑注释——`ReActAgent` 分支为何放行、`ctx` 可能为 null 与 `default/anonymous` 兜底的用意。
- **自查**：重新扫描仅剩 2 个已知误判；全量单测 18/18 通过（注释不改变行为）。
- **边界**：Lombok 生成的方法无源码、无需注释；历史类的行内注释未对全部 89 个文件逐行审计，重点覆盖 M3 新增类与 4.2 守卫（用户查看学习的主要目标）。

## 5. 实现代码/类清单（按类，方便查看学习）

### 5.1 M3 会话蒸馏实现（提交 `6136005`，补上次交付未列出的清单）

| 文件 | 新增/修改 | 职责与关键方法 | 链路位置 |
|---|---|---|---|
| `com/ai/service/SessionDistillationService.java` | 新增 | **蒸馏核心**。`closeIdleSessions`（空闲置 CLOSED）、`listDistillCandidates`（退避扫描）、`closeSession`（显式关闭 API 委托）、`distill`（取 turn → 真实小模型 → JSON 强校验 → PII 双保险 → 写记忆 → 摘要 DONE）、`markFailed`、`createPlaceholder`（幂等占位）、`buildTranscript`、`callSmallForJson`、`parseStrict` | 触发 → 计算 → 落库的唯一编排点 |
| `com/ai/memory/SessionDistillationJob.java` | 新增 | **定时任务**。`run()` 取 Redis `SET NX PX` 锁 + Lua token 释放；`distillCandidates` 逐条蒸馏、单条失败不阻断 | 多 Pod 单执行的调度入口（不依赖 repository，遵守 ArchUnit） |
| `com/ai/controller/SessionController.java` | 新增 | `POST /api/session/{id}/close` 显式关闭 API，做归属校验后委托 service | 前端「新会话」按钮调用 |
| `com/ai/dto/DistillationResult.java` | 新增 | 小模型结构化 JSON 的 Jackson 绑定 DTO（`summary` + `memories[]{content,kind}`） | 强校验的输入契约 |
| `com/ai/config/AiCsProperties.java` | 修改 | 新增 `Distillation` 配置内部类（enabled / scan-interval / idle-timeout / batch-size / max-retries / retry-delays / failed-recheck-interval / max-input-tokens / max-memories） | 全部有默认值，非 fail-fast |
| `com/ai/common/RedisKeys.java` | 修改 | 新增 `SESSION_DISTILLATION_LOCK` | 分布式锁 key 单一事实源 |
| `com/ai/entity/SessionSummary.java` | 修改 | 新增 `user_id / status / retry_count / last_error` 字段 | 幂等状态机载体 |
| `com/ai/mapper/SessionMapper.java` | 修改 | 平台级扫描 `selectIdleActiveSessions` / `selectDistillCandidates`，`@InterceptorIgnore(tenantLine="true")`；空闲基准用 `MAX(turn.created_at)`（D-M3-10） | 跨租户后台扫描，走 `idx_ss_status` |
| `com/ai/repository/SessionRepository.java` | 修改 | 转发上述两个扫描方法 | repository 层 |
| `db/migration/V3__session_distillation.sql` | 新增 | Flyway V3：`session_summary` 加列 + `idx_ss_status`，保留 `uk(session_id)` | 数据模型 |
| `application.yml` | 修改 | `ai.cs.distillation.*` 配置项 | 运行配置 |
| `static/index.html` | 修改 | 「新会话」按钮调用关闭 API（旁路失败不阻断） | 前端联动 |
| `test/java/com/ai/service/M3DistillationUnitTest.java` | 新增 | 4 项单测：transcript 截断、JSON 强校验、配置默认值、退避 | 单元测试 |

### 5.2 M4 本次改动

| 文件 | 改动 | 说明 |
|---|---|---|
| `com/ai/agent/memory/GuardedCompactionMiddleware.java` | 注释 | 构造器 + `onReasoning` 方法级 Javadoc + 方法开头 2 处逻辑注释（用户截图指出） |
| `com/ai/agent/memory/CompactionFailureCounter.java` | 注释 | `key()` 方法级注释（Redis 计数 key 拼装规则） |
| `com/ai/common/TenantContext.java` | 注释 | `Identity` 构造器 + 2 个 getter + `equals`/`hashCode` 共 5 处 |
| `com/ai/memory/EmbeddingClient.java` | 注释 | `init` + `trimTrailingSlash` / `truncate` / 2 个异常构造器 / `getReason` 共 6 处 |
| `com/ai/memory/EsLtmStore.java`、`MemoryCompensationJob.java`、`MemoryRecallMiddleware.java`、`SessionDistillationJob.java` | 注释 | 各补 `init()` / `onReasoning()` 方法级注释 |
| `com/ai/service/LongTermMemoryService.java`、`ModelGateway.java`、`SessionDistillationService.java` | 注释 | `init()` / `isRetryable` / `createPlaceholder` / `nullToEmpty` 等共 7 处 |
| `com/ai/service/impl/TurnChatServiceImpl.java`、`TurnStreamServiceImpl.java` | 注释 | `chat()` / Pub/Sub `onMessage()` 方法级注释 |
| `openspec/changes/r1-core-agent-loop/test-report-m4.md` | 新增 | 本报告 |
| `openspec/changes/r1-core-agent-loop/tasks.md` | 修改 | 4.6 勾选 |
| `tools/render-docs.py` | 修改 | 渲染链纳入 `R1-M4全量回归报告.html` |
| `docs/R1-M4全量回归报告.html` 及既有 HTML | 修改 | 重新渲染（时间戳同步） |

> 说明：M4 除注释外**未改动任何实现逻辑**；`HarnessAgentRuntime.java` 是你自己的未提交注释改动，未纳入本次提交。

## 6. 未通过 / 未验证边界（如实标注，不掩盖）

| 项 | 状态 | 说明 |
|---|---|---|
| **压缩放行后的指代接续** | ❌ **本次回归未通过** | 会话 54 放行（`654→455`）后，第 3 轮问「商用旗舰/家用主打型号与价格」→ 答「当前对话摘要里未保留产品型号和价格明细，无法准确确认」。根因是 SDK `ConversationCompactor` 生成的摘要丢失明细，**不是守卫逻辑缺陷**（守卫按 G2 阈值正确放行）；且仅在人为把阈值压到 600/150 时触发，生产 32k/8k 下常规客服会话不触发。4.2 报告判据 2 当时验证通过，M4 未复现。是否调整摘要能力/keep-tokens 留待用户决定，本次**未改实现** |
| **并发关闭 API 返回值语义** | ⚠️ 语义边界 | 两个实例同时 close 同一会话都返回 `data:true`——`closeSession` 是 `getById` 校验 + `updateById`，非原子。但判据「不产生第二条摘要」由 `uk(session_id)` 保证、完全成立。若要严格返回值语义可改条件 UPDATE（`WHERE status='ACTIVE'`），属实现改动，未经确认不做 |
| 前端「新会话」按钮浏览器点击 | ⚠️ 未验证 | 无浏览器自动化环境，沿用 M2/M3 标注；API 侧已真实验证 |
| G1 真实 E2E 触发（摘要模型返回占位串/空串） | ⚠️ 未做 | 正常端点不可控；4.2 已用 6 项单测覆盖判定分支，M4 未构造 |
| 应急兜底 `forceCompactAndRetry` 真实触发 | ⚠️ 未做 | 需超长上下文自然爆窗，本次未构造 |
| 独立 metrics 后端暴露 | ⚠️ 部分 | 以结构化日志语义等价，未接 Prometheus（沿用 4.2 标注） |
| 方法体内注释全量审计 | ⚠️ 部分 | 重点覆盖 M3 新增类与 4.2 守卫，未对 89 个文件逐行审计 |

## 7. 多实例语义与故障降级

| 状态 | 存放位置 | 语义 |
|---|---|---|
| 会话上下文 | Redis `aics:agent:session:{tenant}:{uid}/{sid}` + `:ver` | 按 sessionId 维度、无实例标识；双实例读写同一份，⑤ 已验证 |
| 压缩失败计数/熔断 | Redis `aics:agent:compaction:fail:*` | 按会话隔离、跨 Pod 共享（4.2 判据 5 已验证） |
| 蒸馏扫描 | Redis `SET NX PX` + Lua token 释放 | 多 Pod 单执行（M3 已验证占锁期间两实例都让行） |
| 蒸馏状态机 | MySQL `session_summary` + `uk(session_id)` | PENDING→DONE / FAILED 长冷却可续，无进程内状态 |
| 长期记忆 | MySQL 事实源 + ES 派生向量索引 | 可全量重建，无进程内状态 |

**降级**：记忆召回、压缩、蒸馏任一子系统故障都只记 WARN 并原样放行，主对话链路 `SUCCEEDED`（②/③/④ 全部轮次均成功）。

## 8. 数据清理与生产恢复

- 清理：会话 44~54、`turn`、`session_summary` 全部删除（最终 `sessions=0 / turns=0 / summaries=0`）；Redis 删除 33 个测试会话 key + 2 个压缩失败计数 key + 蒸馏锁/召回键；ES 只保留 4 条真实记忆文档。
- **保留**：你原有的 4 条 MANUAL 记忆（id 6/7/8/52，含应惟华/游泳教练/羽毛球晚间回复等），ES 文档数 = 4，与 MySQL 一致。
- 恢复：7070 用**默认配置**启动（压缩 32k/8k/0.3、蒸馏 60s 扫描 / 10min 空闲），7071 已停；探活 401/200 正常，蒸馏扫描异常 0。日志中唯一 `ERROR` 是已知的 macOS Netty DNS 原生库警告，与业务无关。

## 9. 结论

4.6 五项判据中 **①③④⑤ 端到端通过**，② 的「无收益还原 + 守卫放行」通过、但「压缩放行后指代接续」本次未通过并已如实标注。
双实例同一会话上下文一致性首次得到真实证据（含排除长期记忆干扰的对照）。注释规范已落地到 13 个类、29 处，单测与规格校验全绿，测试数据清理完毕、生产服务恢复。
