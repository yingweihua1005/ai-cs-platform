## ADDED Requirements

### Requirement: 内容安全类目守卫
系统 SHALL 对用户输入与模型输出做内容安全类目检测（涉政/暴恐/色情/辱骂等），类目词来自 **DB 敏感词库**（版本化、热更新、命中统计），命中处置分三级：涉政/暴恐类目 MUST 直接拦截（BLOCK 硬红线）；色情/辱骂类目进复核；输出侧 answer 落库前 MUST 复检，命中替换为安全话术。

#### Scenario: 内容命中经两段复核后处置
- **GIVEN** 输入命中色情/辱骂类词库词条（SUSPICIOUS）
- **WHEN** 攻击复核判 BENIGN 后追加内容复核
- **THEN** 内容复核判 ATTACK 则拦截（类目=content-*），判 BENIGN 则剥离命中片段放行；诊断记录两段复核结果与类目

#### Scenario: 输出复检落库前拦截
- **GIVEN** 模型 answer 含内容类目违规内容或系统提示词泄露锚点
- **WHEN** answer 落库前执行输出复检
- **THEN** answer 替换为安全话术，诊断标记 output_blocked=true；复检自身失败时放行不拦截（记诊断与指标）

#### Scenario: 语料回归门禁
- **GIVEN** 固定红队语料集（攻击样本 + 正常样本 + 期望判定，≥60 条）
- **WHEN** 规则集或词库发生任何改动后执行 `mvn test`
- **THEN** 语料回归测试逐条断言期望判定，任一样本不符即构建失败；正常样本零误杀是硬门槛
