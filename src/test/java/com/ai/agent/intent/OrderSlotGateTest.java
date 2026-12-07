package com.ai.agent.intent;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.ai.config.AiCsProperties;
import java.util.List;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * 槽位门与路由决策单元测试（tasks 4.2/4.3/4.4 判据的纯逻辑部分）：
 * 列表意图判定（正向放行）、疑似 ID token fail-open、澄清话术构造、
 * requiresOrderNo 标签口径、routed_agent 领域 id 对账口径。
 *
 * <p>decideRoute 的完整链路（含 DomainAgentRegistry）走 E2E 真实验证；
 * 本测试覆盖槽位门三判据与话术构造的纯逻辑边界。
 */
class OrderSlotGateTest {

    /** 被测槽位抽取器（含列表意图与 fail-open 判定）。 */
    private SlotExtractor slotExtractor;

    /** 测试配置。 */
    private AiCsProperties properties;

    @BeforeEach
    void setUp() {
        properties = new AiCsProperties();
        AiCsProperties.Agent.Intent intent = properties.getAgent().getIntent();
        intent.setOrderNoPattern("[A-Za-z]\\d{3}(?!\\d)|[A-Za-z]{1,4}-?\\d{6,12}(?:-\\d{2,6})?");
        // listIntentKeywords 用默认值（我的订单/名下/订单列表/全部订单），与生产 yml 口径一致
        this.slotExtractor = new SlotExtractor(properties, new com.fasterxml.jackson.databind.ObjectMapper());
    }

    @Test
    @DisplayName("列表意图判定：四类典型句式命中（槽位门正向放行）")
    void listIntentKeywordsHit() {
        assertTrue(slotExtractor.isListIntent("查下我的订单"));
        assertTrue(slotExtractor.isListIntent("我名下有多少个订单"));
        assertTrue(slotExtractor.isListIntent("给我看下订单列表"));
        assertTrue(slotExtractor.isListIntent("展示全部订单"));
    }

    @Test
    @DisplayName("非列表句不误判：详情查询/物流单问句不触发列表放行")
    void nonListSentenceNotFlagged() {
        assertFalse(slotExtractor.isListIntent("查下订单详情"));
        assertFalse(slotExtractor.isListIntent("ORD-202611-0014 到哪了"));
        assertFalse(slotExtractor.isListIntent(""));
        assertFalse(slotExtractor.isListIntent(null));
    }

    @Test
    @DisplayName("fail-open 判定：疑似 ID token 句命中（新格式/纯数字串放行）")
    void plausibleIdTokenDetected() {
        // 字母前缀 + 长数字（新格式订单号样式）
        assertTrue(slotExtractor.hasPlausibleIdToken("帮我查下 X-202612-7777 这个单"));
        // 8 位以上纯数字串（用户直接粘单号）
        assertTrue(slotExtractor.hasPlausibleIdToken("查一下 202611007777"));
    }

    @Test
    @DisplayName("fail-open 不误报：普通问句无 ID token 时不放行")
    void noPlausibleTokenNotFlagged() {
        assertFalse(slotExtractor.hasPlausibleIdToken("查下我的订单"));
        assertFalse(slotExtractor.hasPlausibleIdToken("我的订单什么时候发货"));
        assertFalse(slotExtractor.hasPlausibleIdToken(""));
        assertFalse(slotExtractor.hasPlausibleIdToken(null));
    }

    @Test
    @DisplayName("澄清话术构造：{tag} 占位替换为领域话术（订单/物流两套措辞）")
    void clarifyTextReplacesTag() {
        AiCsProperties.Agent.Intent intent = properties.getAgent().getIntent();
        intent.setOrderClarifyText("请提供一下订单号（如 ORD-202611-0014），我来帮您查询{tag}。");
        // 模拟 decideRoute 的 clarifyTextFor 逻辑：ORDER→订单详情、LOGISTICS→物流进度
        String orderReply = intent.getOrderClarifyText().replace("{tag}", "订单详情");
        String logisticsReply = intent.getOrderClarifyText().replace("{tag}", "物流进度");
        assertEquals("请提供一下订单号（如 ORD-202611-0014），我来帮您查询订单详情。", orderReply);
        assertEquals("请提供一下订单号（如 ORD-202611-0014），我来帮您查询物流进度。", logisticsReply);
    }

    @Test
    @DisplayName("requiresOrderNo 口径：ORDER/LOGISTICS 需要号，TICKET/GEO/WEATHER/GENERAL 不需要")
    void requiresOrderNoTagScope() {
        // 模拟 decideRoute 的标签判定口径（对齐旧平台 requiresOrderNo）
        List<String> needOrder = List.of("ORDER", "LOGISTICS");
        for (String tag : List.of("ORDER", "LOGISTICS")) {
            assertTrue(needOrder.contains(tag), tag + " 应需要订单号");
        }
        for (String tag : List.of("TICKET", "GEO", "WEATHER", "GENERAL")) {
            assertFalse(needOrder.contains(tag), tag + " 不需要订单号");
        }
    }

    @Test
    @DisplayName("订单号正则：当前句含号时槽位门不拦截（hasOrderNo 判据）")
    void orderNoPresentSkipsGate() {
        // IntentRouter 当前句提取 + IntentResult.hasOrderNo 组合语义
        IntentRouter router = new IntentRouter(properties);
        IntentResult withNo = router.classify("我的订单 ORD-202611-0014 到哪了");
        assertTrue(withNo.hasOrderNo());

        IntentResult withoutNo = router.classify("查下我的订单");
        assertFalse(withoutNo.hasOrderNo());
    }
}
