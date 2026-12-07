# 主流商业化 Agent 平台意图识别方案调研

> 定位：**调研报告，非实施方案**。本文回答「主流成熟的商业化 Agent 平台是怎么做意图识别的」，
> 给出逐平台机制拆解、跨平台共性提炼、技术路线对比，以及映射到本工程的事实性挂载点。
> **不包含任何实现拍板**——若后续决定做意图识别，走 SDD 流程另立 spec 增量 + design 文档。
>
> 现状事实（2026-12-07 核实）：本工程**没有意图识别**。全工程源码搜「意图 / intent」零命中；
> 11 个 capability spec 与 tasks.md 均无对应条目。仅两处预留性提及：
> `design.md` 模型分工处写「`small` 走守卫语义复核、摘要、记忆蒸馏、**意图旁路**等同步旁路」；
> `specs/input-guard/spec.md` 写「系统 SHALL **在意图处理之前**对用户输入做确定性规则匹配」——
> 即规格假设未来存在意图处理环节、守卫排在它前面，但 R1 未定义意图处理本身。
>
> 2026-12-07 补充：§6 增加既有系统（用户提供的生产系统截图）诊断节点树先验与对照——
> 五平台共性构件在真实内部系统中的落地形态。

## 1. 意图识别在商用平台里解决什么问题

意图识别（Intent Recognition / Intent Detection）= 把用户一句自然语言归类到预定义的
「用户想干什么」集合中的一个（或判定不属于任何一个）。商用平台引入它解决三个问题：

1. **路由**：不同意图走不同处理路径——不同知识库、不同子流程、不同子 Agent、或转人工。
   Coze / Dify 的意图节点本质就是「用语义理解替代手写 if-else 分支」。
2. **收窄解空间**：能力多了以后，让模型在全部工具/知识/指令里自由选择会导致延迟与准确率
   双双恶化。Salesforce Agentforce 用「主题（Topic）」先把消息归入技能组，再只考虑该组
   挂载的 3~7 个动作——官方原话：没有主题，引擎要对每条消息评估所有 action，延迟和
   准确率都会被摧毁。
3. **不确定时不猜**：所有平台都有「识别不出就兜底」的显式机制（兜底分支 / no-match 事件 /
   off-topic 路径 / 澄清问句），而不是硬塞一个最接近的意图。

一个容易混淆的边界（本工程口径，沿用 2026-12-07 的结论）：

| 能力 | 判什么 | 不是什么 |
|---|---|---|
| 输入守卫三级判定（本工程 M5 已实现） | 输入是攻击 / 可疑 / 正常（**安全判定**） | 不判业务意图 |
| 意图识别 | 用户想干什么业务（订单查询 / 售后 / 闲聊…） | 不判攻击性 |
| 工具选择（Function Calling，第 6 组未实现） | 主模型在推理循环里**隐式**选工具 | 不是前置显式分类模块 |

三者顺序（业界一致 + 本工程 spec 已定）：**守卫在前，意图在后，工具选择在主模型循环里**。
被守卫拦截的输入根本不该进意图分类，更不该进主模型。

## 2. 五家代表性平台逐一拆解

选样覆盖三类形态：工作流节点派（Coze / Dify）、编排引擎派（Copilot Studio / Agentforce）、
传统判别式 NLU 派（Lex / Dialogflow）。

### 2.1 Coze（字节）——意图识别节点

来源：coze.cn 官方文档《意图识别节点》+ 官方教程《识别用户意图》《扣子智能客服模板》（官方）。

**机制**：低代码工作流（对话流）里的一个节点，替代此前「大模型节点 + 选择器节点」的组合实现。
官方定位是客服场景典型能力：识别问题类型 → 转交不同知识库 / 子流程，未匹配则兜底。

**两种运行模式**：

| 维度 | 极速模式 | 完整模式 |
|---|---|---|
| 目标 | 速度优先 | 准确优先 |
| 意图数量上限 | 10 个 | 50 个 |
| 系统提示词 | **不支持**（要求意图名称之间区分度明确、交叉语义少） | 支持：可追加提示词 + 每个意图的分类示例（few-shot） |
| 模型 | 任选（仅 Chat API 调用） | 任选，官方建议用意图识别能力强的模型 |

**输入**：`query`（默认引用开始节点的用户输入）；可开启**对话历史**并设置带入的会话轮数
（官方教程用默认 3 轮）——轮数越多多轮指代越好，token 消耗越大。

**输出（固定两个参数）**：
- `classificationId`：意图按配置顺序编号 1..N；**未命中任何意图时为 0，走「其他」分支**（兜底）。
- `reason`：模型自动生成的分类依据（可审计、可调试）。

**官方最佳实践**（扣子智能客服模板，workflow-as-agent）：
第一步意图识别二分类「扣子产品相关问题 / 不相关问题」→ 相关：大模型改写 query → 知识库检索 →
大模型总结回复，并记录到多维表格做分析；不相关：直接大模型回复，不记录。
官方售后客服教程同样是二分类（售前咨询 / 售后问题）+「其他」统一转人工兜底，分类规则
（什么算售前、什么算售后、错误码算哪类）写进系统提示词。

**关键设计选择**：意图未匹配不是异常而是**一等公民出口**（classificationId=0 的兜底分支，
编排时必须连线，否则流程中断）；reason 输出把「为什么这么分」暴露给编排者和调试者。

### 2.2 Dify——问题分类器节点

来源：docs.dify.ai 官方文档《问题分类器》（官方）。

**机制**：Chatflow / Workflow 中的节点，用 LLM 语义理解把输入归类，替代复杂条件逻辑，
每个分类对应一条输出路径，连到不同下游（专门的知识库、响应模板、处理流程）。

**配置结构**：
- 输入变量：通常 `sys.query`，也可选任意上游文本变量（支持文件变量）。
- 模型选择：官方明示「简单分类用速度较快的模型即可；分类边界细微时，更强的模型表现更好」
  ——即分类模型按分类难度分级选型，与主对话模型解耦。
- **分类定义两段式**（这是 Dify 的特色设计）：
  - `class_name`（分类描述）：模型选择分支时**读**的内容，要求写出区分性描述，
    官方建议用「与……相关」「不包括……」这类边界表述；
  - `class_label`（分类标题）：画布上**给人看**的标签。
  - 两段独立编辑，画布保持简洁、模型拿到具体描述。下游通过 class_name 引用分类结果。
- 高级配置：Instructions 字段补充边界案例、模棱两可情况与业务规则。
- 记忆：开启后每次分类携带聊天历史（记忆窗口可精确控制轮数），提高多轮对话中的理解。

**官方示例**：售后服务（保修 / 退货 / 维修 / 购后支持）、产品使用（安装 / 故障排查 / 功能解释）、
其他问题三个分类；「如何在 iPhone 14 上设置联系人」→ 产品使用，「保修期多长」→ 售后服务，
「今天天气如何」→ 其他——各自路由到不同知识库与响应策略。

**关键设计选择**：意图资产的「描述质量」被官方放在首位（边界表述直接写进文档指导）；
分类结果只做路由信号，不改变对话主链路的记忆与生成方式。

### 2.3 Microsoft Copilot Studio——从主题 NLU 到生成式编排

来源：learn.microsoft.com《应用生成式编排功能》《Explore AI capabilities》《按主题监控用户问题》（官方）。

**演进背景（官方自己给出的对比）**：传统主题驱动设计 = 手工打造大量主题 + 严格分支 + 手动填槽，
导致主题库庞大重叠、难以处理模糊与多意图语句、措辞变化体验不一致、API / 规则变更维护成本高。
生成式编排（Generative Orchestration）= 引入 LLM 驱动的规划层：解读意图、拆解复杂请求、
选择合适的工具与知识、执行多步计划，并有安全合规护栏。

**机制要点**：
- **多意图 + 多实体**：官方明确「用 LLM 取代传统 NLU 模型，能识别单句中的多个意图并提取
  多个实体（含同类型多个）」。例：查询「营业时间并找最近门店」这类复合请求可拆开串行处理。
- **上下文继承**：调阅**最近 10 轮**对话记录填充输入参数——官方例：用户先问 Kirkland 门店位置，
  再问当地天气，编排层推断问的是 Kirkland 的天气。
- **组件模型**：主题（可复用对话逻辑）、动作（API / 流 / 连接器）、知识源、子代理、自主触发，
  由编排层组合成工作流；细节缺失或模糊时**主动向用户追问**。
- **运营闭环（分析面板）**：新问题自动分类到现有主题；**每周生成建议主题列表**（触发条件：
  过去 7 天内至少 50 个来自 50 个不同会话的生成式回答问题）；未分类问题进「未分类」主题；
  每个主题有总问题数、回答率、响应质量、赞踩指标，可下钻到会话转录。
- 官方策略表态：不再依赖「数百个僵化主题覆盖每个问题」，转向「精选主题（业务关键、需严格
  流程的）+ 生成式回答（知识源直答）兜底」的混合。

**关键设计选择**：意图识别不再是独立的「分类节点」，而是**规划层的内部步骤**；主题仍在，
但角色从「路由目标」变成「给规划的技能封装 + 运营分析的聚类口径」。

### 2.4 Salesforce Agentforce——Atlas 推理引擎的主题分类

来源：salesforce.com《Atlas 推理引擎》+ help.salesforce.com《Understanding the Atlas Reasoning Engine
Workflow》（官方）；salesforcedictionary.com（第三方词典，用于补充细节，已标注）。

**机制**：Atlas 是 Agentforce 每轮的决策者，官方工作流文档给出的执行序列：

1. **主题分类**：读用户消息，与所有活跃主题的名称 + 分类描述比对，选最匹配主题；
   **没有任何主题达到置信阈值 → 判 off-topic → 走拒绝路径**（升级人工，或回复预设的
   「我帮不了这个」话术）。阈值每 agent 可调；官方与第三方均指出多数团队保持默认阈值、
   靠打磨分类描述来改善（阈值低 → 乱捞；阈值高 → 该接的不接）。
2. **上下文组装**：选中主题的 Scope / Instructions / Actions 与原始消息 + **最近 6 轮**对话
   历史一起注入 prompt。
3. **Agent 决策（ReAct 循环）**：决定跑动作还是直接回复；动作输出回喂 LLM 再评估，循环到
   信息足够为止。
4. **接地检查（Grounding Check）**：最终回复前校验——是否锚定来源信息、是否遵守主题指令
   与范围、无幻觉无未验证信息、防提示注入；失败则重试，仍失败则回标准话术。
5. 回复用户。全程有 Plan Trace（决策日志）供管理员在会话预览中调试。

**主题（Topic）结构**——意图资产的完整形态：
- **分类描述（classification description）是最高杠杆字段**：要同时写正例（哪些问法该进本主题）
  与**负例（明确排除项）**，第三方词典指出「负例绑定很硬，值得花与正例同样的功夫」。
  示例：订单主题描述要写「不要用于退款、退货标签、价格问题——那些属于 Returns 主题」。
- 主题指令（agent instruction）只影响选中后的行为风格（语气 / 确认规则 / 升级规则），
  **不影响分类本身**。
- 每主题挂 3~7 个动作（读 1~2 个、写 1~2 个、相邻帮助 1~2 个）；「20 个动作的主题几乎总是
  该拆成两个主题的两个主题」。
- 标准模板：Agentforce for Service 自带 Case Triage / Knowledge Search / Escalation 起步。

**混合推理（官方架构文档口径）**：Atlas 不是把一切都丢给模型的包装器，而是状态机执行器——
能被逻辑指令确定解决的走**确定性路径（零模型调用）**，带 prompt 指令的节点才触发模型。

**关键设计选择**：主题的首要价值是**收窄搜索空间**（分类先行，避免全量动作评估）；
拒绝路径（off-topic）是一等出口；分类描述质量 > 阈值调参。

### 2.5 AWS Lex V2 / Google Dialogflow CX——传统判别式 NLU 路线

来源：docs.aws.amazon.com《使用意图置信度分数改善 Lex V2 的意图选择》《通过置信评分构建高质量
对话服务》（官方）、Dialogflow CX 文档口径（经第三方转述汇总，已标注）。

这一派比 Agent 平台早十年，机制完全不同：**意图 = 训练短语（Training Phrases）集合**，
由判别式 NLU 分类器打分，不是 LLM 语义理解。

**Lex V2 机制**：
- 每个意图配 10~20 条训练短语（Dialogflow 官方建议量级）；分类器对输入打分排序。
- `interpretations` 结构返回**最可能意图 + 最多 4 个备选意图**，各自带 `nluConfidence` 分数。
- **官方警告（值得所有平台借鉴）**：「这些分数是比较值，不是绝对分数；可能随 Amazon Lex V2
  的改进而变化」——即分数只可用于同一次请求内的横向比较，不可跨请求 / 跨时间当绝对置信度用。
- `nluIntentConfidenceThreshold`（0.00~1.00，按语言设置，CreateBotLocale 参数；控制台默认 0.4）：
  所有意图分数低于阈值 → 返回 `AMAZON.FallbackIntent` 兜底意图。
- 歧义处理：官方博客示例 top1=0.75 / top2=0.72 视为真歧义，由 Lambda 逻辑触发澄清分支。

**Dialogflow CX 口径**：最高分意图达到分类阈值才算匹配，否则触发 no-match 事件；
匹配后进入填槽（slot filling）逐槽追问缺失参数。

**Rasa（同路线开参照）**：`FallbackClassifier` 有两个阈值——fallback 阈值（源码默认 0.3）
与**歧义阈值（top1 与 top2 差 < 0.1 时同样进 fallback）**。后者常被忽视但设计优秀：
「对两个矛盾结论都很有信心的机器人，一半时间会错——不如反问一句」。

**关键设计选择**：分数三件套（绝对阈值 + top1-top2 边际 + 兜底意图）全部显式参数化；
新意图 = 收集样本 + 重训练（对比 LLM 路线 = 改一段描述文字）。

## 3. 跨平台共性提炼：意图识别的八个通用构件

五家平台表层形态各异（画布节点 / 推理引擎 / NLU 服务），拆到底层是同一套构件：

### 3.1 意图资产的定义结构趋同

| 平台 | 意图载体 | 定义字段 |
|---|---|---|
| Coze | 意图匹配项 | 意图名称（+ 完整模式下系统提示词里的分类规则与示例） |
| Dify | 分类定义 | class_name 描述（含正负边界表述）+ class_label 标签 |
| Copilot Studio | 主题 | 名称 + 描述 + 触发方式（精选主题）或由编排层动态匹配 |
| Agentforce | 主题 | 名称 + 分类描述（正例 + 硬绑定负例）+ 行为指令 + 动作集 |
| Lex / Dialogflow | 意图 | 名称 + 训练短语 10~20 条 + 填槽定义 |

共性：**意图名（人看的）与意图描述（机器判的）分开维护**；描述必须同时写「包括什么」和
「不包括什么」；示例（few-shot 或训练短语）是准确率的第一杠杆。

### 3.2 执行器三条路线

| 路线 | 代表 | 判定方式 | 新意图成本 | 泛化能力 |
|---|---|---|---|---|
| 判别式分类器 | Lex / Dialogflow / Rasa | 训练短语打分排序 | 收集样本 + 重训练 | 仅限接近训练表述 |
| LLM 单选分类 | Coze / Dify 意图节点 | LLM 从 N 个描述里选一个 | 改描述文字即可 | 对新表述通常更好 |
| LLM 编排规划 | Copilot Studio / Agentforce | 规划层内部匹配主题，可多意图、可追问、可串行 | 改描述 + 调编排 | 复合请求也能拆解 |

趋势事实：**新一代 Agent 平台全部走 LLM 路线**；Copilot Studio 官方明确把传统主题 NLU 定位为
被生成式编排「取代」的旧形态；Agentforce 把主题保留但降级为「收窄空间的技能组 + 运营聚类口径」。

### 3.3 置信度三件套：阈值 / 边际 / 兜底

所有平台都有「不确定时不猜」机制，只是置信度的来源不同：

| 平台 | 阈值 | 边际（top1-top2） | 兜底 |
|---|---|---|---|
| Lex V2 | nluIntentConfidenceThreshold（默认 0.4，显式数值） | 官方示例 0.75/0.72 需澄清 | AMAZON.FallbackIntent |
| Dialogflow CX | 分类阈值，未达 → no-match 事件 | —（no-match 兜底） | no-match 路径 |
| Rasa | 0.3（源码默认） | 0.1（歧义阈值，差值小于即 fallback） | nlu_fallback 意图 |
| Coze | —（LLM 输出直接选） | — | classificationId=0 → 「其他」分支 |
| Agentforce | 每 agent 可调（多数团队不调，调描述） | — | off-topic → 升级人工 / 拒绝话术 |
| Copilot Studio | 编排层内部 | — | 生成式回答兜底（知识源直答） |

工程要点（Lex 官方口径）：阈值没有绝对最优值，**按答错代价定**——路由决策（进哪个队列）
错一次只损失一次重定向，可以容忍低阈值；自动化动作（退款 / 注销）错一次代价高，要高阈值
或加确认步骤。

### 3.4 兜底路径谱系（按用户成本从低到高）

1. 通用 LLM 直答（Copilot Studio 生成式回答）；
2. 通用队列 + 附带 top-2 猜测（人工接手时有提示）；
3. 澄清问句 / 按钮二选一（「您是想退款还是取消订单？」）；
4. 转人工并携带完整上下文。

### 3.5 多轮上下文全部支持且轮数可配

Coze 教程默认 3 轮、Agentforce 取最近 6 轮、Copilot Studio 取最近 10 轮。原因一致：
单轮「它呢？」「那第二个呢？」必须靠历史消解指代。轮数是成本-收益旋钮（token vs 准确率）。

### 3.6 路由下游四种形态

不同知识库（Coze / Dify 客服模板）、不同子流程 / 提示词模板（Agentforce 主题）、
不同子 Agent（Copilot Studio 子代理编排）、转人工（所有平台）。

### 3.7 运营闭环是被低估的半壁江山

Copilot Studio 的主题分析（自动归类 + 每周建议主题 + 未分类监控 + 每主题解决率/赞踩）、
Agentforce 的 Plan Trace、扣子模板的「咨询记录写多维表格做分析」——商用平台都把意图体系
当**运营资产**而非一次性配置：意图命中率、未分类占比、误路由反馈是迭代意图库的输入。

### 3.8 混合分层是规模化后的收敛形态

- 分类器 + LLM 分层（行业常见）：判别式分类器扛 top 15~20 个高频稳定意图（快、便宜、可控），
  LLM 兜底长尾与多语言（改定义即可）。
- Agentforce 混合推理：能确定的路走确定性路径（零模型调用），带 prompt 的节点才调模型。
- Copilot Studio：精选主题（业务关键、要严格流程）+ 生成式回答（长尾）。

## 4. 技术路线对比与选型逻辑

| 维度 | 训练分类器（Lex 路线） | LLM 分类（Coze / Dify 路线） | LLM 编排（Copilot Studio / Agentforce 路线） |
|---|---|---|---|
| 设置成本 | 每意图 10~20 条训练短语 | 每意图一段书面定义（正负例） | 定义 + 动作 + 指令的技能组 |
| 新表述泛化 | 仅当接近训练短语 | 通常较好 | 最好（可拆解复合请求） |
| 新意图周转 | 收集样本、重训练、重新评估 | 改定义文字 | 改定义 + 挂动作 |
| 置信度 | 内建数值分数（但官方警告勿当绝对值） | 无原生分数（靠兜底出口兜住） | 阈值可调 + off-topic 路径 |
| 长期一致性 | 高（直到重训练） | 随模型 / 提示词升级漂移 | 同左，且有接地检查对冲 |
| 单次成本 | 极低（打分） | 一次 LLM 调用（小模型即可） | 编排层多次调用 |
| 最适合 | 高频稳定意图、量极大 | 长尾、多语言、快速迭代 | 能力多、流程复杂的企业 Agent |
| 意图数量级 | 数十~数百 | ≤10（极速）/ ≤50（完整） | 主题制，每主题 3~7 动作 |

选型判据（从五家产品行为反推）：意图数 < 50 且迭代快 → LLM 分类节点；意图数大且稳定、
QPS 极高 → 分类器；工具 / 知识 / 子代理多到需要收窄空间 → 主题 + 编排。

意图分类学（taxonomy）工程实践（行业通则）：
- 从真实工单 / 会话数据出发做分类，不从组织架构出发；
- 粒度测试：「这个意图会改变下一步动作吗？」不会就合并；
- 两级结构：少量父类（管理报告用）+ 20~60 子类（路由自动化用）；
- 动词优先命名（request_refund / report_login_problem），避免内部流程名与「其他问题」这类空名；
- 每意图一行定义 + 2~3 条示例 + 明确边界案例；
- **必须保留 other / unknown 桶并持续监控占比**——域外输入是真实流量的常态（CLINC150 数据集
  专门为此设计：在已知意图上表现好的分类器遇到域外请求会崩）。

## 5. 通用架构一图流

```svg
<svg viewBox="0 0 680 640" width="680" height="640" xmlns="http://www.w3.org/2000/svg" font-family="-apple-system, PingFang SC, sans-serif">
  <!-- 用户输入 -->
  <rect x="230" y="10" width="220" height="40" rx="6" fill="#E6F1FB" stroke="#185FA5" stroke-width="1.5"/>
  <text x="340" y="35" text-anchor="middle" font-size="14" fill="#0C447C">用户输入（自然语言）</text>

  <!-- 守卫层 -->
  <rect x="230" y="80" width="220" height="46" rx="6" fill="#FAEEDA" stroke="#854F0B" stroke-width="1.5"/>
  <text x="340" y="100" text-anchor="middle" font-size="13" fill="#854F0B">安全守卫（攻击/可疑判定）</text>
  <text x="340" y="118" text-anchor="middle" font-size="11" fill="#854F0B">拦截 → 安全话术出口，不进意图</text>
  <line x1="340" y1="50" x2="340" y2="80" stroke="#444441" stroke-width="1.5" marker-end="url(#arr)"/>

  <!-- 意图资产库 -->
  <rect x="20" y="170" width="200" height="120" rx="6" fill="#E1F5EE" stroke="#0F6E56" stroke-width="1.5"/>
  <text x="120" y="193" text-anchor="middle" font-size="13" font-weight="bold" fill="#085041">意图资产库（人工运营）</text>
  <text x="120" y="215" text-anchor="middle" font-size="11" fill="#085041">意图名（人看）+ 描述（机器判）</text>
  <text x="120" y="233" text-anchor="middle" font-size="11" fill="#085041">正例 + 负例边界 + 示例短语</text>
  <text x="120" y="251" text-anchor="middle" font-size="11" fill="#085041">Coze ≤10/50 · Agentforce 主题+动作</text>
  <text x="120" y="269" text-anchor="middle" font-size="11" fill="#085041">Lex 训练短语 10~20 条/意图</text>

  <!-- 分类器 -->
  <rect x="270" y="180" width="300" height="100" rx="6" fill="#E1F5EE" stroke="#0F6E56" stroke-width="2"/>
  <text x="420" y="205" text-anchor="middle" font-size="14" font-weight="bold" fill="#085041">意图分类执行器</text>
  <text x="420" y="228" text-anchor="middle" font-size="12" fill="#085041">判别式分类器（Lex/DF）· 速度快、需训练</text>
  <text x="420" y="248" text-anchor="middle" font-size="12" fill="#085041">LLM 单选分类（Coze/Dify）· 改描述即生效</text>
  <text x="420" y="268" text-anchor="middle" font-size="12" fill="#085041">LLM 编排规划（Atlas/Copilot）· 多意图可拆</text>
  <line x1="340" y1="126" x2="340" y2="180" stroke="#444441" stroke-width="1.5" marker-end="url(#arr)"/>
  <line x1="220" y1="230" x2="270" y2="230" stroke="#0F6E56" stroke-width="1.5" marker-end="url(#arr)"/>
  <text x="245" y="222" text-anchor="middle" font-size="10" fill="#0F6E56">喂给</text>

  <!-- 多轮上下文 -->
  <rect x="270" y="300" width="300" height="34" rx="6" fill="#F2F4F7" stroke="#4A515B" stroke-width="1"/>
  <text x="420" y="322" text-anchor="middle" font-size="11" fill="#444441">多轮上下文注入（Coze 3 轮 / Atlas 6 轮 / Copilot 10 轮，可配）</text>
  <line x1="420" y1="280" x2="420" y2="300" stroke="#444441" stroke-width="1.5"/>

  <!-- 置信度判定 -->
  <polygon points="420,350 520,392 420,434 320,392" fill="#E6F1FB" stroke="#185FA5" stroke-width="1.5"/>
  <text x="420" y="387" text-anchor="middle" font-size="12" fill="#0C447C">top1 ≥ 阈值？</text>
  <text x="420" y="404" text-anchor="middle" font-size="12" fill="#0C447C">top1−top2 ≥ 边际？</text>
  <line x1="420" y1="334" x2="420" y2="350" stroke="#444441" stroke-width="1.5" marker-end="url(#arr)"/>

  <!-- 命中分支下游 -->
  <rect x="500" y="452" width="170" height="96" rx="6" fill="#E1F5EE" stroke="#0F6E56" stroke-width="1.5"/>
  <text x="585" y="473" text-anchor="middle" font-size="12" font-weight="bold" fill="#085041">命中意图 → 路由</text>
  <text x="585" y="493" text-anchor="middle" font-size="11" fill="#085041">知识库 A / 子流程 B</text>
  <text x="585" y="511" text-anchor="middle" font-size="11" fill="#085041">子 Agent / 提示词模板</text>
  <text x="585" y="529" text-anchor="middle" font-size="11" fill="#085041">Agentforce：主题只看自家 3~7 动作</text>
  <line x1="470" y1="405" x2="585" y2="452" stroke="#0F6E56" stroke-width="1.5" marker-end="url(#arr)"/>
  <text x="530" y="420" font-size="11" fill="#085041">双过 → 命中</text>

  <!-- 澄清问句 -->
  <rect x="290" y="452" width="170" height="46" rx="6" fill="#FAEEDA" stroke="#854F0B" stroke-width="1.5"/>
  <text x="375" y="471" text-anchor="middle" font-size="12" fill="#854F0B">边际不足 → 澄清问句</text>
  <text x="375" y="489" text-anchor="middle" font-size="11" fill="#854F0B">「退款还是取消？」按钮二选一</text>
  <line x1="400" y1="434" x2="380" y2="452" stroke="#854F0B" stroke-width="1.5" marker-end="url(#arr)"/>

  <!-- 兜底 -->
  <rect x="60" y="452" width="200" height="66" rx="6" fill="#FDEBEC" stroke="#8C3A3F" stroke-width="1.5"/>
  <text x="160" y="473" text-anchor="middle" font-size="12" font-weight="bold" fill="#8C3A3F">阈值不过 → 兜底路径</text>
  <text x="160" y="493" text-anchor="middle" font-size="11" fill="#8C3A3F">classificationId=0 / FallbackIntent</text>
  <text x="160" y="510" text-anchor="middle" font-size="11" fill="#8C3A3F">off-topic / 通用 LLM 直答 / 转人工</text>
  <line x1="355" y1="412" x2="260" y2="452" stroke="#8C3A3F" stroke-width="1.5" marker-end="url(#arr)"/>
  <text x="290" y="432" font-size="11" fill="#8C3A3F">不过 → 不猜</text>

  <!-- 运营闭环回边 -->
  <path d="M 160 518 L 160 590 L 120 590 L 120 292" fill="none" stroke="#0F6E56" stroke-width="1.2" stroke-dasharray="5,4" marker-end="url(#arrG)"/>
  <text x="300" y="583" text-anchor="middle" font-size="11" fill="#0F6E56">运营闭环：命中统计 / 未分类占比监控 / 每周建议新意图（Copilot 主题分析）→ 修正意图资产库</text>

  <defs>
    <marker id="arr" markerWidth="8" markerHeight="8" refX="7" refY="4" orient="auto">
      <path d="M0,0 L8,4 L0,8 z" fill="#444441"/>
    </marker>
    <marker id="arrG" markerWidth="8" markerHeight="8" refX="7" refY="4" orient="auto">
      <path d="M0,0 L8,4 L0,8 z" fill="#0F6E56"/>
    </marker>
  </defs>
</svg>
```

## 6. 既有系统先验：一张真实生产诊断节点树（2026-12-07 补充）

> 来源：用户提供的既有客服系统截图（「之前的一个系统」）。这是意图识别调研的**内部先验**：
> §3 的通用构件在一套真实生产系统里的落地形态，同时给出了本工程诊断能力的扩展目标形态。

### 6.1 节点树转录（按截图顺序）

顶部异常横幅：「本轮 1 个节点异常：get_order(ERROR…)」——异常节点聚合到轮顶提示。

| # | 节点标识 | 名称 | 族 | 说明 |
|---|---|---|---|---|
| 1 | TURN | 整轮对话 | 轮次 | 根节点，覆盖全轮 |
| 2 | GUARD | 输入守卫 | 安全 | 输入侧安全判定，拦截不进后续 |
| 3 | INTENT | 意图识别 | 意图 | 本轮显式意图分类 |
| 4 | GUARD | 订单号槽位校验 | 安全（参数级） | 意图命中后的槽位校验 |
| 5 | INTENT_CTX | 上下文意图判定 | 意图 | 多轮上下文的意图继承/切换 |
| 6 | ROUTE | 路由决策 | 路由 | 意图 + 上下文 → 处理路径 |
| 7 | RETRIEVAL | 知识检索 | 检索 | 知识库召回 |
| 8 | MEMORY | 记忆召回 | 记忆 | 用户长期记忆注入 |
| 9 | MODEL | 模型 / Agent 执行 | 执行 | 主模型循环 |
| 10 | TOOL | get_order | 工具 | 工具调用，本轮 ERROR |

### 6.2 三个设计洞察（比五平台公开文档更细的做法）

1. **INTENT 与 INTENT_CTX 是两个独立节点**。首轮新意图走显式分类（INTENT）；追问轮
   （「那第二个呢？」）由上下文判定意图继承或切换（INTENT_CTX），不重复跑分类。
   五平台的通用做法是把历史塞进同一次分类调用（Coze 3 轮 / Atlas 6 轮 / Copilot 10 轮）；
   这套系统把「新意图判定」与「上下文意图判定」拆成两条路径、两种节点——诊断时能区分
   「分类错了」还是「上下文继承错了」，归因粒度更细。
2. **槽位校验归 GUARD 族，不归意图族**。意图命中（如查订单）后对关键槽位（订单号）做
   格式 / 有效性校验，校验失败走守卫口径处理，不让模型带着坏参数硬答。等价于
   Lex / Dialogflow 的 slot filling + validation，但把「参数校验」升格为安全族一等节点——
   **意图决定校验什么，守卫决定怎么拦**。
3. **意图是控制面信号，不只是分类标签**。INTENT 产出直接驱动下游三件事：触发槽位校验
   （GUARD 订单号）、进入上下文判定（INTENT_CTX）、产出路由决策（ROUTE）。与 Agentforce
   「主题收窄动作空间」同一思想：意图命中后，校验规则、检索目标、路由与可用工具集
   全部按意图收窄。

### 6.3 节点树图

```svg
<svg viewBox="0 0 680 644" width="680" height="644" xmlns="http://www.w3.org/2000/svg" font-family="-apple-system, PingFang SC, sans-serif">
  <!-- 顶部异常横幅 -->
  <rect x="40" y="8" width="600" height="30" rx="6" fill="#FDEBEC" stroke="#8C3A3F" stroke-width="1.2"/>
  <text x="340" y="28" text-anchor="middle" font-size="12" fill="#8C3A3F">⚠ 本轮 1 个节点异常：get_order(ERROR) —— 异常聚合到轮顶</text>

  <!-- 主链（左列，自上而下） -->
  <rect x="60" y="56" width="250" height="34" rx="6" fill="#EEF1F5" stroke="#4A515B" stroke-width="1.5"/>
  <text x="185" y="78" text-anchor="middle" font-size="13" font-weight="bold" fill="#2B313B">TURN · 整轮对话</text>

  <rect x="60" y="122" width="250" height="34" rx="6" fill="#FDEBEC" stroke="#8C3A3F" stroke-width="1.5"/>
  <text x="185" y="144" text-anchor="middle" font-size="13" font-weight="bold" fill="#8C3A3F">GUARD · 输入守卫</text>

  <rect x="60" y="178" width="250" height="34" rx="6" fill="#E6F1FB" stroke="#185FA5" stroke-width="1.5"/>
  <text x="185" y="200" text-anchor="middle" font-size="13" font-weight="bold" fill="#0C447C">INTENT · 意图识别</text>

  <rect x="60" y="234" width="250" height="34" rx="6" fill="#FDEBEC" stroke="#8C3A3F" stroke-width="1.5"/>
  <text x="185" y="256" text-anchor="middle" font-size="13" font-weight="bold" fill="#8C3A3F">GUARD · 订单号槽位校验</text>

  <rect x="60" y="290" width="250" height="34" rx="6" fill="#E6F1FB" stroke="#185FA5" stroke-width="1.5"/>
  <text x="185" y="312" text-anchor="middle" font-size="13" font-weight="bold" fill="#0C447C">INTENT_CTX · 上下文意图判定</text>

  <rect x="60" y="346" width="250" height="34" rx="6" fill="#F1EAFB" stroke="#6B3FA0" stroke-width="1.5"/>
  <text x="185" y="368" text-anchor="middle" font-size="13" font-weight="bold" fill="#4A2E7A">ROUTE · 路由决策</text>

  <rect x="60" y="402" width="250" height="34" rx="6" fill="#E1F5EE" stroke="#0F6E56" stroke-width="1.5"/>
  <text x="185" y="424" text-anchor="middle" font-size="13" font-weight="bold" fill="#085041">RETRIEVAL · 知识检索</text>

  <rect x="60" y="458" width="250" height="34" rx="6" fill="#E1F5EE" stroke="#0F6E56" stroke-width="1.5"/>
  <text x="185" y="480" text-anchor="middle" font-size="13" font-weight="bold" fill="#085041">MEMORY · 记忆召回</text>

  <rect x="60" y="514" width="250" height="34" rx="6" fill="#EEF1F5" stroke="#4A515B" stroke-width="1.5"/>
  <text x="185" y="536" text-anchor="middle" font-size="13" font-weight="bold" fill="#2B313B">MODEL · 模型 / Agent 执行</text>

  <rect x="60" y="570" width="250" height="40" rx="6" fill="#F5EAFB" stroke="#C0392B" stroke-width="2"/>
  <text x="185" y="588" text-anchor="middle" font-size="13" font-weight="bold" fill="#7A3E9D">TOOL · get_order</text>
  <text x="185" y="603" text-anchor="middle" font-size="10" font-weight="bold" fill="#C0392B">ERROR</text>

  <!-- 主链箭头 -->
  <line x1="185" y1="90" x2="185" y2="120" stroke="#444441" stroke-width="1.4" marker-end="url(#arrD)"/>
  <line x1="185" y1="156" x2="185" y2="176" stroke="#444441" stroke-width="1.4" marker-end="url(#arrD)"/>
  <line x1="185" y1="212" x2="185" y2="232" stroke="#444441" stroke-width="1.4" marker-end="url(#arrD)"/>
  <line x1="185" y1="268" x2="185" y2="288" stroke="#444441" stroke-width="1.4" marker-end="url(#arrD)"/>
  <line x1="185" y1="324" x2="185" y2="344" stroke="#444441" stroke-width="1.4" marker-end="url(#arrD)"/>
  <line x1="185" y1="380" x2="185" y2="400" stroke="#444441" stroke-width="1.4" marker-end="url(#arrD)"/>
  <line x1="185" y1="436" x2="185" y2="456" stroke="#444441" stroke-width="1.4" marker-end="url(#arrD)"/>
  <line x1="185" y1="492" x2="185" y2="512" stroke="#444441" stroke-width="1.4" marker-end="url(#arrD)"/>
  <line x1="185" y1="548" x2="185" y2="568" stroke="#444441" stroke-width="1.4" marker-end="url(#arrD)"/>

  <!-- 右列注释 -->
  <text x="330" y="78" font-size="11" fill="#444441">轮次根节点，全链路耗时与状态的聚合口径</text>
  <text x="330" y="144" font-size="11" fill="#8C3A3F">安全族：本工程 M5 已实现同级能力（guard 诊断节点）</text>
  <text x="330" y="200" font-size="11" fill="#0C447C">意图族：Coze/Dify 意图节点等价物，本轮显式分类</text>
  <text x="330" y="256" font-size="11" fill="#8C3A3F">参数级守卫：Lex/DF 填槽校验等价物，意图触发、守卫拦</text>
  <text x="330" y="312" font-size="11" fill="#0C447C">意图族：追问轮继承/切换，不重跑分类（比单次带历史的分类更细）</text>
  <text x="330" y="368" font-size="11" fill="#4A2E7A">路由显式化可审计：Agentforce 主题路由等价物</text>
  <text x="330" y="424" font-size="11" fill="#085041">按意图收窄检索目标；R1 未含知识检索（知识库为独立服务 8083）</text>
  <text x="330" y="480" font-size="11" fill="#085041">本工程 M2 已实现召回注入 + 命中标记，非独立诊断节点</text>
  <text x="330" y="536" font-size="11" fill="#444441">主模型循环；执行诊断随 tasks 8.1 诊断采集器</text>
  <text x="330" y="592" font-size="11" fill="#8C3A3F">工具族：异常即节点 ERROR 并聚合轮顶；对应 tasks 6.5 工具诊断节点</text>

  <defs>
    <marker id="arrD" markerWidth="8" markerHeight="8" refX="7" refY="4" orient="auto">
      <path d="M0,0 L8,4 L0,8 z" fill="#444441"/>
    </marker>
  </defs>
</svg>
```

### 6.4 与本工程现状对照

| 既有系统节点 | 本工程现状 | 差距归属 |
|---|---|---|
| TURN / GUARD | M5 已实现：诊断树 guard 节点落库（turn 135/136 实测） | 无 |
| INTENT / INTENT_CTX / ROUTE | 无 | 未来意图识别能力 + 诊断节点（本文档调研范围） |
| RETRIEVAL | R1 未含知识检索（知识库为独立服务 8083） | 跨工程链路，暂缺 |
| MEMORY | M2 已实现召回注入 + 命中标记落库，但非独立诊断节点 | 形态差异，8.1 落地时对齐 |
| MODEL | 主模型执行已实现（3.x）；执行级诊断未落 | tasks 8.1 诊断采集器 |
| TOOL + 轮顶异常聚合 | 6.5 已规划工具诊断节点（未实现）；异常聚合展示未定义 | tasks 6.5 + 8.1 |

结论：既有系统这张节点树 ≈ 本工程 **8.1（诊断采集器）+ 6.5（工具诊断）+ 未来意图识别**
三者叠加后的目标形态截图——它验证了两件事：一是五平台共性构件的排列（守卫在前、意图随后、
路由显式化、检索/记忆按意图收窄）在生产上可行；二是本工程诊断体系（8.1）设计时应把
节点族划分（轮次 / 安全 / 意图 / 路由 / 检索 / 记忆 / 执行 / 工具）作为预设扩展位。

## 7. 映射到 ai-cs-platform（事实陈述，不拍板）

### 6.1 现有挂载点（已核实存在，非假设）

| 挂载点 | 事实 | 与意图识别的关系 |
|---|---|---|
| 守卫之后 | M5 已实现三级判定 + 小模型复核；input-guard spec 明文「在意图处理之前先做规则匹配」 | 意图识别的位置在守卫 PASS/放行之后，被拦截输入不进意图分类 |
| 小模型旁路 | `design.md` 模型分工明文预留：`small` 走「守卫语义复核、摘要、记忆蒸馏、意图旁路等同步旁路」，独立短超时 | LLM 分类执行器的天然载体（Coze/Dify 路线：小模型单选分类） |
| 诊断节点 | `turn_diagnostic` 已有 guard 节点先例（M5 落库） | 意图分类结果 + reason 落诊断，对标 Coze 的 classificationId/reason 与 Agentforce 的 Plan Trace |
| 意图资产存储 | 5.9（未实现）已设计 `guard_word` + 版本表 + Redis 广播热更新 + 管理 REST API 的完整模式 | 意图库（名称/描述/正负例/示例）可复用同一套「DB 事实源 + 热更新 + 多实例广播 + 审计」骨架 |
| 多实例约束 | 工程宪法：跨请求状态一律 Redis/MySQL，禁 JVM 内存承载全局一致状态 | 意图库本地缓存须走 5.9 同款双保险（广播 + 版本轮询），分类计数 / 命中统计落指标 |
| 诊断节点目标形态 | 既有系统截图（§6）已生产化 INTENT / INTENT_CTX / ROUTE / RETRIEVAL / TOOL 全族节点 | 意图识别若立项，诊断输出有内部先验可循；8.1 诊断采集器按节点族预留扩展位 |

### 6.2 为什么 R1 没做（合理性回看）

R1 只有单工具（get_order）+ 单知识链路，路由价值低——与五家平台的选型判据一致：
意图识别的收益随「可路由目标数量」增长（Agentforce 用主题收窄动作空间的动机在
动作数达到几十上百个时才成立）。R1 不做是正确取舍，不是缺口。

### 6.3 若未来做的 SDD 路径（仅列路径，不展开方案）

1. 新增 capability spec 增量（意图资产 / 分类执行 / 置信度与兜底 / 诊断落库 / 运营指标）；
2. `design-intent-recognition.md` 论证执行器路线（小模型 LLM 分类为默认候选）与
   守卫、长期记忆召回、工具调用的顺序关系；
3. tasks.md 增组，沿用「可机械验证判据 + 真实 E2E 证据」标准。

## 8. 来源清单

官方文档（机制事实的直接来源）：
- Coze 意图识别节点：https://www.coze.cn/open/docs/guides/intent_recognition_node
- Coze 教程·识别用户意图（售后客服示例）：https://docs.coze.cn/tutorial/workflow_intent_recognition
- Coze 智能客服模板（意图分发实践）：https://docs.coze.cn/tutorial_template_customer_service
- Dify 问题分类器：https://docs.dify.ai/zh/cloud/use-dify/nodes/question-classifier
- Copilot Studio 生成式编排：https://learn.microsoft.com/zh-tw/microsoft-copilot-studio/guidance/generative-orchestration
- Copilot Studio AI 能力总览：https://learn.microsoft.com/en-nz/microsoft-copilot-studio/guidance/ai-capabilities
- Copilot Studio 主题分析（每周建议主题）：http://www.learn.microsoft.com/zh-cn/power-virtual-agents/analytics-themes
- Agentforce Atlas 推理引擎：https://www.salesforce.com/tw/agentforce/what-is-a-reasoning-engine/atlas
- Atlas 工作流官方帮助：https://help.salesforce.com/s/articleView?id=005134880&language=en_US&type=1
- Lex V2 意图置信度分数：https://docs.aws.amazon.com/zh_cn/lexv2/latest/dg/using-intent-confidence-scores.html
- Lex 置信评分构建对话服务（AWS 官方博客）：https://aws.amazon.com/cn/blogs/china/build-more-effective-conversations-on-amazon-lex-with-confidence-scores-and-increased-accuracy/

第三方分析（细节补充，文中已标注）：
- Salesforce Dictionary（主题/Atlas 细节）：https://salesforcedictionary.com/terms/agent-topic 、https://salesforcedictionary.com/terms/atlas-reasoning-engine
- Rework《Customer Intent Detection》（分类学通则 / 分类器+LLM 混合 / CLINC150）：https://resources.rework.com/libraries/ai-for-customer-service/customer-intent-detection
- Botnation《How chatbots work》（Dialogflow/Rasa 阈值与歧义阈值口径）：https://botnation.ai/en/how-chatbots-work
