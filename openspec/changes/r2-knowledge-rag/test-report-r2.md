# R2 知识检索接入测试报告（tasks 6.1~6.10 / 8.x）

> 日期：2026-12-31 ｜ 分支 `feature/r2-knowledge-rag` ｜ 方案：`design.md`（D-R2-1~7）
> 结论先行：**服务层全链路已对真实 8083 + 真实 Redis 验证**（46 个 R2 用例 + 全量 319 单测全绿）；
> **真实模型对话（6.1/6.2/6.3）被环境阻塞**——主模型 API key 已过期、小模型网关 token 失效，
> 三项**如实标注为未验证**，不以「单测通过」冒充「链路成立」。
> 本轮实现期发现并修复 **2 个真实缺陷**（探活鉴权失败被吞掉重试、探活丢失运维提示）+ **1 个环境缺口**
> （`AICS_WECOM_TENANT_ID` 缺失导致平台起不来，与 R2 无关）。

## 1. 验收矩阵（6.1~6.10 逐项）

| # | 任务 | 验证层级 | 真实证据 | 结论 |
|---|---|---|---|---|
| 6.1 | 单标签主 Agent 检索 | **未验证** | 被环境阻塞：主模型 `gpt-6-luna` 返回 `expired_secret_key`（HTTP 401），小模型网关 `agnes-2.5-flash` 返回 `Invalid token`。**检索侧已独立验证**（见 6.4/6.7），缺的是「模型自主决定调用工具 + 答复标注 `[n]`」这一段 | ❌ 阻塞 |
| 6.2 | 拒答场景 | **未验证** | 同上阻塞。**8083 侧判定已验证**：`KnowledgeSearchServiceIT.unrelatedQueryYieldsKnownDecisionAndNoFabricatedEvidence` 断言 `decision` 在契约枚举内、`ESCALATE` 时 `blockCount=0`（不带证据块让模型误以为有依据） | ❌ 阻塞 |
| 6.3 | 领域 Agent 检索（D3） | **未验证** | 同上阻塞。**装配侧已验证**：`DomainAgentRegistry` 在 `registerDomain` 之后注册 `knowledgeTools`（不受 `exclude-tools` 影响）、sysPrompt 追加同源 `KnowledgePrompt.SEGMENT`（源码级单测断言两处装配点均引用共享常量、无内联副本） | ❌ 阻塞 |
| 6.4 | 失败可区分 | **真实 HTTP 层验证** | `fourFailureClassesAreDistinguishableAtHttpLayerAndCountedInMetrics`：① 端口 1 → `CONNECT`；② 桩服务接受连接但永不响应 → `TIMEOUT`；③ 真实 8083 + 错密钥 → `AUTH`；④ 桩 429 + `Retry-After` → `RATE_LIMITED`。四 reason 两两不同（`HashSet` size=4）；指标各留一条 `outcome=UNAVAILABLE, reason=<枚举>`；「无命中」走成功语义不进 UNAVAILABLE | ✅ |
| 6.5 | 双实例 E2E | **未验证** | 需起 7070 + 7071 双实例，当前环境模型凭证失效无法完成完整轮次。**配额跨实例合并的机制已验证**：计数落 Redis 键 `aics:knowledge:rate:{tenant}:{bucket}`（`KnowledgeSearchServiceIT` 断言键真实存在且计数 ≥ 2）——多实例合并的前提是「计数不在进程内」，这一点已证 | ❌ 阻塞 |
| 6.6 | 总开关回退对照 | **已验证** | 全量 `mvn test` **319 tests / 0 failures / 0 errors**（含 `ArchConventionsTest` 5 条）；3 个回退对照单测：开启时工具名 `search_knowledge` **不带 MCP 前缀**（反向断言无 `*__search_knowledge`）、关闭时工具集为空、关闭时 sysPrompt 与 R2 前逐字节一致且不含任何工具名提示 | ✅ |
| 6.7 | 无 Query 改写取证 | **已验证** | `queryIsForwardedVerbatimWithNoRewriteFields` 用本地桩捕获**真实 `KnowledgeClient` 代码路径**发出的字节；三类易诱发改写的输入（口语化 / 带标点空格 / 含全角空格）逐字符相等；请求体恰好 3 字段（`query`/`topK`/`budget`）；反向断言无 `rewrite`/`rewrittenQuery`/`expandedQuery`/`keywords`/`terms`/`synonyms`/`filter`/`stopwords` 任一字段 | ✅ |
| 6.8 | 容量压测 | **未验证** | 需按 design §8 施压 50 并发轮次，依赖真实模型（阻塞）。**已量化的容量相关事实**：8083 冷启动首调 `elapsedMs=4791`（端到端 4.93s）、热态 394~433ms（同一 query 连续 8 次实测）——据此把 `timeout-ms` 默认从 3000 改为 8000 | ❌ 阻塞 |
| 6.9 | 故障注入 | **部分验证** | 已在真实 HTTP 层注入：连接被拒 / 超时 / 401 / 429（见 6.4）、真实 8083 进程中途退出导致 `CONNECT`（`KnowledgeClientIT` 因此从「通过」变为「失败」——恰好证明「依赖不可达即失败而非跳过」的设计正确）。**未做**：kill 8083 后的降级矩阵逐行核对、断开 Redis 的 fail-closed 真实演练、注入 5xx（仅有桩单测） | ⚠️ 部分 |
| 6.10 | 优雅停机验证 | **未验证** | 依赖真实轮次在途（模型阻塞）。**收口设计已实现**：诊断 flush 放在两条链路的轮次 `finally`（`TenantContext.clear()` 之前），覆盖正常/取消/异常全部路径 | ❌ 阻塞 |

**R2 专项用例合计 46 个**：`KnowledgeUnitTest` 40（纯逻辑）+ `KnowledgeClientIT` 6（真实 8083 客户端层）
+ `KnowledgeSearchServiceIT` 6（真实 8083 + 真实 Redis 服务层全链路）。全量 319 全绿。

## 2. 实现期真实缺陷与修复

| 缺陷 | 现象 | 根因 | 修复 |
|---|---|---|---|
| 探活鉴权失败被吞掉重试 | 错密钥探活刷 3 条 `IllegalStateException` 告警、启动白等 3s（1s+2s 退避），最终异常消息只打 `IllegalStateException` | 401/403 的 `throw new IllegalStateException(...)` 写在 `try` 块**内**，被下面的 `catch (Exception e)` 捕获转成「可重试失败」。方法注释写着「凭证错误不重试」，实现却重试——注释与实现背离 | 把响应状态码判定移到 `try` 块**之外**（只有网络层故障才重试）；抽出 `sleepBetweenProbes` 让两条重试分支共用退避与中断处理；新增两条单测分别锁死「401 只打一次」与「500 重试满 3 次」两条相反边界 |
| 探活丢失运维提示 | 启动失败只看到 `IllegalStateException`，不知道该核对哪个配置键 | 最终抛出时只打 `last.getClass().getSimpleName()`，把「请核对 KB_CS_SECRET」这个唯一有用的线索丢了 | 鉴权失败立即抛出的消息里点明 `KB_CS_SECRET` 与 `ai.cs.knowledge.client-key`（只打键名不打值）；`KnowledgeClientIT` 加断言锁死 |
| 环境缺口：企微 tenant-id 缺失 | 平台启动失败：`ai.cs.wecom.tenant-id（缺失或非法，须为正整数）` | `.env` 停留在 2026-12-07，缺 tasks 7.4 之后加的必填项 `AICS_WECOM_TENANT_ID`（yml 注释写明 1 = 演示租户） | **与 R2 无关**，未改 `.env`；本次验证用启动脚本临时注入 `AICS_WECOM_TENANT_ID=1`（租户 1 已在 `V6__platform_user.sql` 种子数据中确认存在）。**用户需自行补进 `.env`** |

另有两处死代码清理：`KnowledgeClient` 的 `meterRegistry` / `metrics` 未使用字段、
`KnowledgeResilienceConfig` 无人消费的 `knowledgeRetryRegistry()` bean（重试由
`KnowledgeSearchService` 显式循环实现，为的是把 `attempts` 如实记进诊断——Resilience4j
`Retry` 装饰器会把 attempts 藏在内部）。

## 3. 环境阻塞详情（6.1/6.2/6.3/6.5/6.8/6.10 的共同根因）

```
# 主模型（走 7890 代理）
POST https://api.openai.com/v1/chat/completions  model=gpt-6-luna
→ 401 {"code":"expired_secret_key","message":"Your API key has expired. Create a new API key to continue."}

# 小模型网关（直连与走代理均失败）
POST https://aigw.hnygtx.com/v1/chat/completions  model=agnes-2.5-flash
→ {"code":"","message":"Invalid token (request id: ...)","type":"new_api_error"}
```

`AICS_PRIMARY_API_KEY` 与 `AICS_SMALL_API_KEY` 均已失效。**这不是 R2 引入的问题**——
M2 的 embedding 探活同样因同一个过期 key 拒绝启动（`embedding 探活 3 次均失败，拒绝启动`）。
换新 key 后可继续完成 6.1/6.2/6.3/6.5/6.8/6.10。

依赖服务状态（本次验证时）：MySQL 3306 UP ｜ Redis 6379 UP ｜ Kafka 9092 UP ｜
ES 9200 UP（HTTP 200）｜ MCP 8081 UP ｜ **8083 UP**（本次用 `knowledge-base-service/scripts/run-local.sh` 重新拉起）。

## 4. 如实标注的边界

1. **工具式 RAG 依赖模型主动判断**：漏调则本轮无知识依据。缓解手段是 sysPrompt 软约束 +
   领域 Agent 也挂（D3）+ 观测抽样复核；自动拦截（每轮强制检索）留 R5 金标集对比后决策。
2. **8083 单点故障导致全平台无知识**：显式接受，不做本地 ES 兜底——那会绕开 8083 的
   治理/版本/ACL 体系。熔断器状态是进程内的（多 Pod 行为不一致），已在 design §5 显式承认，
   全局一致性由 Redis 配额与 8083 侧限流保证。
3. **`cs-client` 配额与 8080 共享**：隔离方案（在 8083 新建独立调用方）与 D1 冲突，留作后续选项。
4. **检索 query 原文送 8083，含 PII 的 query 会离开本平台**：不做 query 脱敏后再检索——会破坏
   检索语义。诊断落库前经 `PiiPatterns.mask` 打码，引用块正文不入诊断。
5. **混合轮检索诊断节点不区分来自哪个分支**：`turnId` 天然跨分支汇聚，一次 flush 收齐；
   与 `tools` 节点挂 SUBTASK 下的粒度不同。检索记录本身带 `query` 与 `docIds`，排障定位不依赖分支归属。
6. **`.env` 未改动（沙箱阻止）**：R2 的 11 个键 + `AICS_WECOM_TENANT_ID` 需用户手动追加，
   内容见本次交付说明。本次验证通过启动脚本显式注入环境变量完成，**未验证「从 `.env` 加载」这条路径**。

## 5. 横切门禁结果（tasks 8.x）

| 项 | 结论 | 证据 |
|---|---|---|
| 8.1 三层中文注释 | ✅ | 10 个类逐个抽查，方法级 Javadoc 全覆盖（含私有与 `@Override`）；本轮修正一处注释与实现背离 |
| 8.2 阿里规范 | ⚠️ | 本变更引入的违规 **7 → 0**（401/403/429/500/`"decision"`/两个阈值全提为具名常量）。**全工程仍有 32 条历史违规**（`LongTermMemoryMapper` 13 / `MemoryEsDeleteOutboxMapper` 8 等 M2 代码），导致 `mvn verify` 的 PMD 门禁整体仍失败，需另开变更清理 |
| 8.3 Lombok 安全 | ✅ | `clientKey` / `clientSecret` 均带 `@ToString.Exclude`；单测双向断言（不含明文 + 非敏感字段保留） |
| 8.4 无替身 | ✅ | 主代码无 Fake/Mock；两个 IT 打真实 8083 + 真实 Redis；桩只用于取证与故障注入 |
| 8.4b 平台零 RAG | ✅ | `com.ai.knowledge` 无 ES/向量/embedding/rerank 依赖；无新增 SQL；`ai.cs.knowledge` 唯一地址字段是 `base-url` |
| 8.5 无 JVM 全局态 | ✅ | 配额落 Redis（IT 断言键真实存在）；熔断进程内已在 design §5 承认；诊断 per-turn + 512 上限有界自愈 |
| 8.6 fail-fast/closed | ✅ | 凭证缺失拒绝启动；Redis 不可用 fail-closed；不可达返回不可用语义；401 立即失败 + ERROR 告警 |
| 8.7 幂等与多实例 | ✅ | `retryable(Reason)` 单一事实源 + 12 个 Reason 逐个断言；只读工具，重试无副作用；诊断如实记 `attempts` |
| 8.8 安全隐私 | ✅ | 全包扫描无密钥入日志；异常消息只含枚举与状态码；诊断 `query` 打码；引用块正文不入诊断 |
| 8.9 规格追溯 | ❌ | 需在 6.1~6.3 解封后建立完整 `Scenario → 测试方法/运行记录` 对照表 |
| 8.10 分层门禁 | ✅ | `ArchConventionsTest` 5 tests / 0 failures |
| 8.11 文档同步 | ✅ | `openspec validate --all --strict` 4 passed / 0 failed；`render-docs.py --check` 同步 |

## 6. 未完成项清单（不得省略）

- **tasks 6.1 / 6.2 / 6.3 / 6.5 / 6.8 / 6.10**：模型凭证失效，未验证。
- **tasks 6.9 剩余部分**：kill 8083 后的降级矩阵逐行核对、断开 Redis 的 fail-closed 真实演练、注入 5xx。
- **tasks 1.2**：`.env` 追加（沙箱阻止，需用户手动）。
- **tasks 7.1 / 7.4**：`render-docs.py` R2 产物映射、`openspec archive`。
- **tasks 8.9**：规格追溯表（依赖 6.1~6.3）。
- **非 R2 遗留**：全工程 32 条 PMD 历史违规。
