## ADDED Requirements

### Requirement: V2 主 Agent 与领域子 Agent 协作
平台 SHALL 由主 Agent 首次推理提交结构化动作，Java 校验整批后按受信能力分派任务。禁止关键词分类、领域子 Agent 再委派及未经校验的调用。两入口共用会话租约、诊断与终态快照。

#### Scenario: AT-MA-01 并行与隔离
- **WHEN** 请求两个有效详情，包含同域两个不同对象或订单和投诉工单
- **THEN** 每项按主模型选择直调或委派并行执行，仅取得自己的核验回执，主 Agent 汇总一次，不生成可继承的多对象焦点

#### Scenario: AT-MA-02 缺号与否定
- **WHEN** 一项有编号而另一项缺号，或明确排除另一领域
- **THEN** 缺号只对本项追问，已排除项不得派发，单项直调不启动领域子 Agent

#### Scenario: AT-MA-03 分支失败
- **WHEN** 一项业务失败或超过独立时限
- **THEN** 不影响另一成功项，答复标明失败，失败不重派，禁止建立错误焦点

#### Scenario: AT-MA-04 授权与观测
- **WHEN** 调用越界、批次超限或任务被取消
- **THEN** 不得发起未批准调用，子任务不得扩权。执行诊断记录角色与状态，模型按轮计量，分支不得单独发布用户答复

### Requirement: 从受信配置发布领域能力
平台 SHALL 以配置驱动新增、禁用领域子 Agent 及其完整只读详情链路，工具以真实发现为准，禁止模型自行授权。

#### Scenario: AT-CAT-01 新增领域
- **WHEN** 在已有两领域外配置新领域子 Agent 和匹配的真实 MCP 来源并重启
- **THEN** 首次推理可以选择新领域，详情执行、领域子 Agent 身份和诊断使用该项配置，无须修改 Java 核心

#### Scenario: AT-CAT-02 错误配置
- **WHEN** 域或角色重名、来源不存在、工具契约缺失或不唯一、规则非法或无启用项
- **THEN** 拒绝启动，禁用项不得获得执行权限

#### Scenario: AT-CAT-03 检查证据及结果
- **WHEN** 编号匹配多域、越权指定领域或回执对象和状态不符合配置
- **THEN** 禁止根据歧义派发或继承未核实对象

#### Scenario: AT-CAT-04 跨实例接续
- **WHEN** 用户向新领域补号或追问
- **THEN** 按实际对象字段校验紧邻快照，领域停用或契约变化时不得复用

### Requirement: 领域自主选工具与多轮推理
主 Agent MUST 逐项自主选择直调受信只读工具或委派领域、目标对象和任务，禁止 Java 按复杂度或词语替模型选择，领域子 Agent SHALL 在隔离上下文内按受信契约自主选择工具，观察已核验结果后继续推理或结束。单任务与并行任务共用同一执行路径。

#### Scenario: AT-DELEGATE-01 工具隔离与委派
- **WHEN** 主模型为单项或多项详情提出委派
- **THEN** 主模型可见两种入口，委派时领域子 Agent 首次推理先于实际读取，末次推理后由主模型统一答复。两项各读一次时总计六次推理

#### Scenario: AT-DELEGATE-02 领域内多工具
- **WHEN** 配置同一对象的多个独立受信契约
- **THEN** 领域子 Agent 可按需连续选择不同工具，逐次读取和验证回执，工具集变化使旧焦点失效，不得自动执行所有工具

#### Scenario: AT-DELEGATE-03 无凭据或越权
- **WHEN** 领域子 Agent 试图换号、跨域、重复调用、透传身份、超限或未取得有效回执就结束
- **THEN** 不执行越权操作，分支不得以成功提交，无焦点。取消、超时、失租后不得继续发起新调用

#### Scenario: AT-HYBRID-01 同域双入口
- **WHEN** 主 Agent 为一个或两个独立详情选择直接读取
- **THEN** 每个动作只执行一次已授权的 MCP，成功路径仅主模型推理两次，无领域子 Agent 启动，结果统一审核

#### Scenario: AT-HYBRID-02 混合批次与预算
- **WHEN** 主 Agent 对不同对象同时提出直调和委派，或对同一对象重复选路、超出任务或委派预算
- **THEN** 合法动作并行，只有委派启动子模型。重复或超限整批拒绝，禁止静默换路，直调和委派都校验身份、对象、租约、取消与回执

#### Scenario: AT-HYBRID-03 取消后保留真实计量
- **WHEN** 主模型已报告用量，异步或合并式轮次在领域子 Agent 执行中取消
- **THEN** 终态 INTERRUPTED 且无快照，保存已收到的实际模型用量，同键重放不派发，未收到的用量不估算

## REMOVED Requirements


### Requirement: 领域 Agent 注册与 MCP server 绑定
**Reason**: 旧标签协议已由受控动作协议取代。
**Migration**: 使用 V2 领域子 Agent 契约与轮次快照。

### Requirement: 模型无派活权
**Reason**: 旧标签协议已由受控动作协议取代。
**Migration**: 使用 V2 领域子 Agent 契约与轮次快照。

### Requirement: 混合意图并行编排
**Reason**: 旧标签协议已由受控动作协议取代。
**Migration**: 使用 V2 领域子 Agent 契约与轮次快照。

### Requirement: 分支独立超时
**Reason**: 旧标签协议已由受控动作协议取代。
**Migration**: 使用 V2 领域子 Agent 契约与轮次快照。

### Requirement: 槽位门按分支拦截
**Reason**: 旧标签协议已由受控动作协议取代。
**Migration**: 使用 V2 领域子 Agent 契约与轮次快照。

### Requirement: 流式语义
**Reason**: 旧标签协议已由受控动作协议取代。
**Migration**: 使用 V2 领域子 Agent 契约与轮次快照。

### Requirement: 编排开关与回退
**Reason**: 旧标签协议已由受控动作协议取代。
**Migration**: 使用 V2 领域子 Agent 契约与轮次快照。

### Requirement: 意图与领域的配置映射
**Reason**: 旧标签协议已由受控动作协议取代。
**Migration**: 使用 V2 领域子 Agent 契约与轮次快照。

### Requirement: 落库与诊断
**Reason**: 旧标签协议已由受控动作协议取代。
**Migration**: 使用 V2 领域子 Agent 契约与轮次快照。

### Requirement: 多实例语义
**Reason**: 旧标签协议已由受控动作协议取代。
**Migration**: 使用 V2 领域子 Agent 契约与轮次快照。
