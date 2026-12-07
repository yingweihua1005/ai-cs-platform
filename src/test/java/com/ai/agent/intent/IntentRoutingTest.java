package com.ai.agent.intent;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.ai.config.AiCsProperties;
import java.util.List;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * 意图路由单元测试（tasks 2.1/2.2 判据）：
 * 标签归并（零命中=GENERAL、多标签有序去重）、典型问句三类域命中、
 * 混合句多标签、订单号当前句正则提取、寒暄白名单安全线、补判触发判据。
 *
 * <p>纯逻辑测试：配置对象内存构造（关键词表与生产 yml 同源拷贝），不依赖 Spring 上下文。
 */
class IntentRoutingTest {

    /** 被测路由器。 */
    private IntentRouter router;

    /** 被测补判判据。 */
    private ContextIntentResolver contextResolver;

    /**
     * 构造与 application.yml 同源的测试配置（规则表拷贝，防止生产配置改了测试静默漂移）。
     */
    @BeforeEach
    void setUp() {
        AiCsProperties properties = new AiCsProperties();
        AiCsProperties.Agent.Intent intent = properties.getAgent().getIntent();
        intent.setRules(List.of(
                rule("ORDER", List.of("订单", "下单", "买了", "购买", "发货", "到哪了", "到哪儿了",
                        "物流", "快递", "运单", "签收", "收到货")),
                rule("TICKET", List.of("工单", "投诉", "反馈", "售后", "退换", "退款", "退货", "维修")),
                rule("GEO", List.of("城市", "地区", "经纬度", "海拔", "地形")),
                rule("WEATHER", List.of("天气", "下雨", "气温", "温度", "空气质量", "AQI", "PM2.5", "风速"))));
        intent.setOrderNoPattern("[A-Za-z]\\d{3}(?!\\d)|[A-Za-z]{1,4}-?\\d{6,12}(?:-\\d{2,6})?");
        intent.setChitchatMaxChars(10);
        this.router = new IntentRouter(properties);
        this.contextResolver = new ContextIntentResolver();
    }

    private AiCsProperties.Agent.KeywordRule rule(String tag, List<String> keywords) {
        AiCsProperties.Agent.KeywordRule r = new AiCsProperties.Agent.KeywordRule();
        r.setTag(tag);
        r.setKeywords(new java.util.ArrayList<>(keywords));
        return r;
    }

    @Test
    @DisplayName("单意图订单问句：命中 ORDER 且不含其他标签")
    void orderQuestionHitsOnlyOrder() {
        IntentResult result = router.classify("我的订单 ORD-202611-0014 到哪了");
        assertEquals(List.of("ORDER"), result.tags());
        assertEquals("ORD-202611-0014", result.orderNo());
        assertEquals(IntentResult.OrderNoSource.CURRENT, result.orderNoSrc());
    }

    @Test
    @DisplayName("混合意图句：同时命中 ORDER 与 TICKET（多标签）")
    void mixedSentenceHitsMultipleTags() {
        IntentResult result = router.classify("我订单到哪了？顺便问下退货政策是什么");
        assertTrue(result.tags().contains("ORDER"));
        assertTrue(result.tags().contains("TICKET"));
        assertTrue(result.isMixed());
    }

    @Test
    @DisplayName("零命中归 GENERAL：无关键词句不产生业务标签")
    void zeroHitFallsBackToGeneral() {
        IntentResult result = router.classify("帮我看看这个东西的参数配置");
        assertEquals(List.of("GENERAL"), result.tags());
        assertFalse(result.hasOrderNo());
        assertEquals(IntentResult.OrderNoSource.NONE, result.orderNoSrc());
    }

    @Test
    @DisplayName("多标签去重保序：同域关键词多次命中只留一个标签")
    void duplicateTagsDeduplicated() {
        // 「订单」与「物流」都是 ORDER 关键词：分类只加一次标签
        IntentResult result = router.classify("订单物流一起说");
        assertEquals(List.of("ORDER"), result.tags());
    }

    @Test
    @DisplayName("IntentResult 不变式：空标签归一化为 GENERAL")
    void emptyTagsNormalizedToGeneral() {
        IntentResult result = new IntentResult(List.of(), null, null, null, false);
        assertEquals(List.of("GENERAL"), result.tags());
        assertEquals(IntentResult.OrderNoSource.NONE, result.orderNoSrc());
    }

    @Test
    @DisplayName("IntentResult 不变式：有值无来源归一化为 CURRENT")
    void orderNoWithoutSourceNormalized() {
        IntentResult result = new IntentResult(List.of("ORDER"), "ORD-202611-0014", null, null, false);
        assertEquals(IntentResult.OrderNoSource.CURRENT, result.orderNoSrc());
    }

    @Test
    @DisplayName("IntentResult 不变式：城市空白串归一化为 null")
    void blankCityNormalizedToNull() {
        IntentResult result = new IntentResult(List.of("GEO"), null, null, "  ", false);
        assertNull(result.city());
    }

    @Test
    @DisplayName("城市信号判据：GEO/WEATHER 轮才有城市抽取资格")
    void citySignalOnlyForGeoWeatherTags() {
        // WEATHER 轮（「上海那边天气怎么样」命中天气关键词）
        IntentResult weather = router.classify("上海那边天气怎么样");
        assertTrue(weather.hasCitySignal());
        assertTrue(weather.has("WEATHER"));
        // 规则层不抽城市（弱格式槽位归 LLM 路径，编排服务触发）
        assertNull(weather.city());
        // ORDER 轮无城市信号（不白烧 LLM）
        IntentResult order = router.classify("我的订单到哪了");
        assertFalse(order.hasCitySignal());
    }

    @Test
    @DisplayName("订单号只取第一处匹配（多号轮次第一处为最强信号）")
    void multipleOrderNoTakesFirst() {
        IntentResult result = router.classify("查下 ORD-202611-0014 和 ORD-202611-9999");
        assertEquals("ORD-202611-0014", result.orderNo());
    }

    @Test
    @DisplayName("寒暄白名单：纯寒暄句命中")
    void pureChitchatMatches() {
        assertTrue(ChitchatShortcutter.matches("你好"));
        assertTrue(ChitchatShortcutter.matches("再见，拜拜"));
        assertTrue(ChitchatShortcutter.matches("谢谢谢谢"));
        assertNotNull(ChitchatShortcutter.replyFor("你好"));
    }

    @Test
    @DisplayName("寒暄白名单：带诉求的句子不命中（安全线）")
    void chitchatWithRequestNotMatched() {
        // 「你好，帮我查订单」：归一化后含非白名单片段
        assertFalse(ChitchatShortcutter.matches("你好，帮我查订单"));
        // 「你好世界」：白名单外 token
        assertFalse(ChitchatShortcutter.matches("你好世界"));
        // 「到哪了」：极短句但非寒暄 token——旧平台「误短路」坑的结构性防御
        assertFalse(ChitchatShortcutter.matches("到哪了"));
    }

    @Test
    @DisplayName("寒暄句归 GENERAL（无 CHITCHAT 规则行）：寒暄短路安全线的判定基准")
    void chitchatSentenceFallsToGeneral() {
        // 规则表禁止配置 CHITCHAT 行（yml 注释说明）：寒暄句必须零命中归 GENERAL，
        // 短路安全线「仅 GENERAL」才能满足；isOnly("GENERAL")=true + 白名单命中 → 短路
        IntentResult result = router.classify("你好");
        assertEquals(List.of("GENERAL"), result.tags());
        assertTrue(result.isOnly("GENERAL"));
        assertTrue(ChitchatShortcutter.matches("你好"));
    }

    @Test
    @DisplayName("补判触发判据：指代词命中 ANAPHORA")
    void anaphoraTriggersResolve() {
        assertEquals(ContextIntentResolver.Trigger.ANAPHORA,
                contextResolver.shouldResolve("它到哪了", false, 10));
        assertEquals(ContextIntentResolver.Trigger.ANAPHORA,
                contextResolver.shouldResolve("这单什么时候发货", false, 10));
    }

    @Test
    @DisplayName("补判触发判据：承接词开头命中 CONTINUATION")
    void continuationPrefixTriggersResolve() {
        assertEquals(ContextIntentResolver.Trigger.CONTINUATION,
                contextResolver.shouldResolve("再帮我看看", false, 10));
    }

    @Test
    @DisplayName("补判触发判据：极短句+上下文订单号命中 SHORT_WITH_CONTEXT_SLOT")
    void shortWithContextSlotTriggersResolve() {
        assertEquals(ContextIntentResolver.Trigger.SHORT_WITH_CONTEXT_SLOT,
                contextResolver.shouldResolve("到哪了", true, 10));
        // 无上下文号的极短句不触发（除非含指代词）
        assertEquals(ContextIntentResolver.Trigger.NOT_NEEDED,
                contextResolver.shouldResolve("到哪了", false, 10));
    }

    @Test
    @DisplayName("补判触发判据：长句不触发（限长防误触发）")
    void longSentenceNotTriggers() {
        String longSentence = "我想咨询一下你们平台上商品的售后服务政策是怎么规定的，具体的退换货流程是什么";
        assertEquals(ContextIntentResolver.Trigger.NOT_NEEDED,
                contextResolver.shouldResolve(longSentence, true, 10));
    }

    @Test
    @DisplayName("补判解析：只保留已知标签，非法输出丢弃")
    void parseTagsKeepsKnownOnly() {
        List<String> known = List.of("ORDER", "TICKET", "GEO", "WEATHER", "GENERAL");
        assertEquals(List.of("ORDER", "TICKET"),
                contextResolver.parseTags("ORDER, TICKET", known));
        // 游离标签静默丢弃
        assertEquals(List.of("ORDER"),
                contextResolver.parseTags("ORDER, HACKED_LABEL", known));
        // 空输出 = 无补充
        assertTrue(contextResolver.parseTags("", known).isEmpty());
        assertTrue(contextResolver.parseTags(null, known).isEmpty());
        // 多行输出只取第一行
        assertEquals(List.of("ORDER"),
                contextResolver.parseTags("ORDER\n这是解释行", known));
    }

    // ════════════════ SlotExtractor 双路抽取（tasks 2.6 判据）════════════════

    /**
     * 城市抽取的 LLM 执行函数桩：返回预设文本（模拟小模型输出）。
     * 桩只替代「执行函数」这一 IO 边界——SlotExtractor 本身仍走真实解析逻辑，非 mock 结果。
     */
    private java.util.function.Function<List<com.ai.dto.ModelMessage>, String> llmStub(String reply) {
        return msgs -> reply;
    }

    @Test
    @DisplayName("城市解析：标准 JSON 输出提取城市名")
    void parseCityStandardJson() {
        AiCsProperties props = new AiCsProperties();
        SlotExtractor extractor = new SlotExtractor(props, new com.fasterxml.jackson.databind.ObjectMapper());
        assertEquals("上海", extractor.parseCity("{\"city\":\"上海\"}"));
        // 模型爱用 markdown 包裹：截取 { } 后仍可解析
        assertEquals("北京", extractor.parseCity("```json\n{\"city\":\"北京\"}\n```"));
        // 空串 = 无城市（提示词约束 + 解析侧双保险）
        assertNull(extractor.parseCity("{\"city\":\"\"}"));
        assertNull(extractor.parseCity("{\"other\":1}"));
        assertNull(extractor.parseCity("不是JSON"));
        assertNull(extractor.parseCity(null));
    }

    @Test
    @DisplayName("城市抽取触发门：无信号不调 LLM（寒暄/订单轮不白烧调用）")
    void extractCityGatedBySignal() {
        AiCsProperties props = new AiCsProperties();
        SlotExtractor extractor = new SlotExtractor(props, new com.fasterxml.jackson.databind.ObjectMapper());
        // hasSignal=false：直接返回 null，llmCaller 不应被调用——用会在被调用时抛异常的桩验证
        java.util.function.Function<List<com.ai.dto.ModelMessage>, String> bomb =
                msgs -> { throw new AssertionError("无信号轮不应调用 LLM"); };
        assertNull(extractor.extractCity("你好，很高兴见到你", false, bomb));
        // 开关关闭：同样不调
        props.getAgent().getIntent().setSlotLlmEnabled(false);
        assertNull(extractor.extractCity("上海天气怎么样", true, bomb));
        props.getAgent().getIntent().setSlotLlmEnabled(true);
    }

    @Test
    @DisplayName("城市抽取：有信号轮调 LLM 且失败回退 null（轮次不失败）")
    void extractCityLlmFailureFallsBack() {
        AiCsProperties props = new AiCsProperties();
        SlotExtractor extractor = new SlotExtractor(props, new com.fasterxml.jackson.databind.ObjectMapper());
        // LLM 执行抛异常（模拟断端点/超时）：回退 null 不上抛
        java.util.function.Function<List<com.ai.dto.ModelMessage>, String> broken =
                msgs -> { throw new RuntimeException("endpoint down"); };
        assertNull(extractor.extractCity("上海那边天气怎么样", true, broken));
        // 正常路径：返回 JSON 提取城市
        assertEquals("上海", extractor.extractCity("上海那边天气怎么样", true,
                llmStub("{\"city\":\"上海\"}")));
    }

    @Test
    @DisplayName("订单号一致性诊断：LLM 给不同号时返回 false（正则权威的可观测载体）")
    void orderNoConsistencyCheck() {
        AiCsProperties props = new AiCsProperties();
        SlotExtractor extractor = new SlotExtractor(props, new com.fasterxml.jackson.databind.ObjectMapper());
        // 一致 / LLM 未给出 → true；LLM 给出不同号 → false（差异留给诊断记录）
        assertTrue(extractor.orderNoConsistent("ORD-202611-0014", "ORD-202611-0014"));
        assertTrue(extractor.orderNoConsistent("ORD-202611-0014", null));
        assertTrue(extractor.orderNoConsistent("ORD-202611-0014", ""));
        assertFalse(extractor.orderNoConsistent("ORD-202611-0014", "ORD-202611-9999"));
    }
}
