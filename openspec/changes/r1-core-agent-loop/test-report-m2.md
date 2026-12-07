# M2 长期记忆 自测报告

> 执行时间：2026-12-07 00:17~00:31（本机真实运行，非 mock）。
> 环境：JDK 21 + MySQL 8.4 + Redis + ES 8.17.4（docker es8-wanshifu）+ 主模型 gpt-6-luna（走 7890 代理）+ embedding text-embedding-3-small/1536 维。
> 流程：方案 `design-m2-long-term-memory.md` 经用户 2026-12-06 23:xx 确认 → 实现 → 本报告。**未经验证的项如实标注，不伪装成功。**

## 1. 编译与自动化验证

| 项 | 结果 | 证据 |
|---|---|---|
| `mvn -o clean compile` | ✅ BUILD SUCCESS | 85 源文件，JDK 21 |
| `mvn -o test` | ✅ 12/12 通过 | M2MemoryUnitTest 3（PII 正则/身份解析/编解码）+ 4.2 守卫 6 + 架构门禁 3 |
| Flyway V2 迁移 | ✅ 成功 | `Successfully applied 1 migration ... now at version v2`；列含 embedding_status/model/source_turn_id + turn.recalled_memory_ids |
| 启动探活 | ✅ 通过 | `ES 索引已创建：aics-ltm-v1` + `长期记忆依赖探活通过：ES 索引 aics-ltm-v1 + embedding text-embedding-3-small` |
| fail-fast | ✅ 生效 | 缺配置时 StartupConfigValidator 拒绝启动（配置校验逻辑）；ES/embedding 不可达时探活抛异常阻止启动（实测遇到 SSL 握手失败即启动失败） |
| 探活重试 | ✅ 已加 | 网络瞬时抖动（SSL handshake 偶发失败）实测导致过一次启动失败，随后给 probe 加 3 次重试（1s/2s 间隔）；修改后启动通过 |

## 2. 真实 E2E 判据

| 判据 | 结论 | 真实证据 |
|---|---|---|
| **写入链路**（memory_save 工具） | ✅ 端到端通过 | Agent 对话中自主调用 `memory_save`（日志 `POST_REASONING tool_call: name=memory_save`）；MySQL 落 `content=用户最喜欢的颜色是藏青色... source=MANUAL`；embed 后 ES `_count=1` |
| **语义跨字面召回** | ✅ 端到端通过 | 存「藏青色」→ 新会话问「我上次说喜欢什么颜色」（无"藏青"字样）→ 答「你上次说最喜欢藏青色」；日志 `长期记忆召回注入 hits=1`；turn.recalled_memory_ids=`[1]` |
| **本轮命中标记（界面数据源）** | ✅ 端到端通过 | `GET /api/memory?sessionId=32` 返回该条 `recalled=true`；turn 84 `recalled_memory_ids=[1]` |
| **过期/停用不注入** | ✅ 端到端通过 | 往 ES 注入 3 条同向量文档（ACTIVE 未过期 / INACTIVE / 已过期）→ 问泛化问题 → `recalled_memory_ids=[1]`，仅 ACTIVE 未过期被召回；答案只含藏青色，不含"北京/金毛犬" |
| **写路径补偿** | ✅ 端到端通过 | 手工造 PENDING 行（无 ES 文档）→ 补偿任务 `记忆补偿扫描完成：scanned=1 compensated=1` → MySQL `embedding_status=DONE` + ES `_doc/4 found=true` |
| **故障降级** | ✅ 端到端通过 | 启动后删除 ES 索引模拟故障 → 对话 `SUCCEEDED` + 日志 WARN `长期记忆召回降级（本轮不注入）：index_not_found_exception` → 主链不被记忆子系统故障打断 |
| **跨实例共享** | ✅ 端到端通过 | 7070 写入的记忆，从 7071 实例召回成功（hits=2，命中 `[1,4]`）→ MySQL+ES 共享一致，无进程内状态 |
| **PII 拒写** | ⚠️ 局部验证 | 单测 3 项直接验证正则命中手机号/身份证/订单号/金额即拒写；真实 E2E 中模型主动脱敏（把"13812345678"提炼成"用户希望以后联系时用其手机号"），写入内容**不含真实 PII**，正则未触发是正确的。**"模型传原始 PII 时工具拒绝"这一路径仅单测覆盖，未构造真实模型传 PII 的 E2E** |
| **查看界面（浏览器）** | ⚠️ 局部验证 | 只读 API 真实返回正确数据（列表/状态/命中标记）；前端面板 HTML/CSS/JS 已实现，但**未用真实浏览器点击验证渲染与交互**（无浏览器自动化环境） |
| **语义排序（多条相关性）** | ⚠️ 未做 | 只验证了 topK 命中，未构造多条不同相关度记忆断言排序合理性 |
| **换模型全量重建（alias 切换）** | ⚠️ 未做 | 设计已预留 `embedding_model` 字段，但 alias 切换的完整重建流程未实现/未验证（属后续项，不阻塞 M2 主链） |

## 3. E2E 过程中发现并修复的真实缺陷

这两个 bug 都是**只有真实链路才暴露**的，单元测试和静态检查都发现不了：

1. **跨线程 TenantContext 丢失导致 UPDATE 静默失败**：memory_save 在 AgentScope 的 `boundedElastic` 线程执行，ThreadLocal 身份不传播，MyBatis-Plus 租户拦截器拿不到 tenantId，导致 `embedding_status` 更新 0 行（MySQL 停在 PENDING，ES 却已有文档）。修复：`LongTermMemoryService.save/compensate/getByIds` 显式 `TenantContext.set(tenantId,userId)` + finally clear。修复后补偿任务成功把 PENDING→DONE。
2. **召回命中标记链路断裂**：SDK `buildMergedRuntimeContext` 会复制 RuntimeContext，中间件 `ctx.put` 写在副本上，调用方读不到；且写入用纯 userId、读取用复合 `tenantId:userId` 导致 key 不一致。修复：命中 id 改走 Redis（`aics:memory:recalled:{user}:{session}`，5 分钟 TTL，读后即删），两端统一用纯 userId。修复后 turn 正确落 `[1]`、API 正确标 `recalled=true`。
3. **架构门禁违规**：`MemoryCompensationJob`（com.ai.memory 包）直接依赖 repository，违反"只有 service 可依赖 repository"。修复：扫描方法上移到 `LongTermMemoryService`，Job 只依赖 service。修复后 12/12 测试通过。
4. **查看面板 500（用户真实体验发现，2026-12-07 09:04）**：用户点击「长期记忆」面板显示"出错：系统内部错误 / 共 0 条"。服务端日志为 `TooManyResultsException: Expected one result ... but found: 2`，堆栈定位 `MemoryQueryService.recalledIdsOfLatestTurn:62` 的 `turnRepository.getOne(...)`。根因：`getOne()` 语义是「至多一条，多条抛异常」，本查询按 id 倒序取最近一轮、SQL 带 `.last("LIMIT 1")`，但 MyBatis-Plus 3.5.18 的 `TenantLineInnerInterceptor` 用 JSqlParser 改写 SQL 时 `last()` 段失效——会话 36 有 4 条 turn，`selectOne` 拿到多条直接抛异常，整个 `/api/memory` 返回 500，前端显示默认空值。修复：改用 `turnRepository.list(...) + get(0)`，即使 LIMIT 丢失也只在 Java 层取最新一轮、不再抛异常。修复后真实 E2E：`POST /api/auth/login`(demo/demo123456)→`GET /api/memory?sessionId=36` 返回 `HTTP 200` + 2 条记忆（id=7/6）均 `recalled=true`（会话 36 最近一轮 `[7,6]`），修复后日志 0 异常。新增 `MemoryQueryServiceTest` 2 项回归单测（多条 turn 取最新一条不抛异常 / 无 turn 返回无命中），全量测试 14/14 通过。全局排查 `getOne`/`selectOne`/`.last(` 仅此一处，无同类隐患。

## 4. 数据清理

E2E 结束后已清理：MySQL 删除 5 条测试记忆 + 7 个测试会话及其 turn；ES 删除 5 个测试文档（`aics-ltm-v1/_count=0`）；Redis 召回 key 残留 0。生产服务（7070，32k/8k 压缩 + M2 记忆）已恢复并探活通过。

## 5. 多实例语义

- 记忆条目：MySQL 共享事实源；向量：ES 共享派生索引（_id=memory_id 幂等）；
- 命中标记：Redis 短 TTL 键（跨线程/跨实例，读后即删）；
- 补偿任务：Redis `SET NX PX` 分布式锁 + Lua 校验 token 释放，多 Pod 单执行；
- 无进程内共享状态（TenantContext 是请求级 ThreadLocal，用完即清）。

## 6. 遗留（不阻塞 M2）

1. ~~查看界面未做真实浏览器点击验证（API 已验证）~~ → 2026-12-07 09:04 用户真实点击面板，暴露并已修复缺陷 4（getOne/LIMIT 失效致 500）；修复后 API 已验证返回 200+正确数据，面板渲染由用户确认；
2. 语义排序、换模型 alias 重建未做完整 E2E；
3. `embedding_model` 版本变化时走 alias 全量重建的调度逻辑尚未实现（字段已预留）；
4. M3（蒸馏 + 摘要 + 幂等）尚未开始。
