package com.ai.common;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

/**
 * {@link PiiPatterns} 单测：两个语义集合（打码集 / 记忆拒写集）的行为边界（tasks §5 D-G-5）。
 *
 * <p>重点验证"集合分离"这一设计决策：订单号/金额属于记忆拒写集而<b>不属于</b>打码集
 * ——客服答复里的正常业务内容不能被打码破坏。
 *
 * @author ai-cs-platform
 */
class PiiPatternsTest {

    @Test
    void maskShouldPartiallyMaskPhoneNumber() {
        // 手机号保留前 3 后 4：138****5678
        String masked = PiiPatterns.mask("联系方式的号码是 13812345678。");
        assertEquals("联系方式的号码是 138****5678。", masked);
    }

    @Test
    void maskShouldPartiallyMaskIdCard() {
        // 18 位身份证（末位 X）保留前 4 后 4，中间 10 位掩码
        String masked = PiiPatterns.mask("身份证号 11010119900101123X 请核对");
        assertEquals("身份证号 1101**********123X 请核对", masked);
    }

    @Test
    void maskShouldMaskLuhnValidBankCardOnly() {
        // 4111111111111111 是 Luhn 有效的测试卡号：只留后 4 位
        String masked = PiiPatterns.mask("卡号 4111111111111111 已失效");
        assertEquals("卡号 ************1111 已失效", masked);
    }

    @Test
    void maskShouldNotTouchLuhnInvalidLongDigits() {
        // Luhn 不通过的 16 位数字串视为普通业务数字（订单序号/时间戳），不打码防误杀
        String text = "批次 4111111111111112 生成于 20260101120000";
        assertEquals(text, PiiPatterns.mask(text));
    }

    @Test
    void maskShouldKeepOrderNumberAndAmountReadable() {
        // 打码集刻意不含订单号/金额：客服答复的正常业务内容（D-G-5 集合分离的核心判据）
        String text = "您的订单 ORD-202601-0014 已发货，运费 ¥12.50。";
        assertEquals(text, PiiPatterns.mask(text));
    }

    @Test
    void maskShouldHandleNullAndEmptyAndCleanText() {
        assertEquals(null, PiiPatterns.mask(null));
        assertEquals("", PiiPatterns.mask(""));
        String plain = "您好，请问有什么可以帮您？";
        assertEquals(plain, PiiPatterns.mask(plain));
    }

    @Test
    void memoryRejectShouldCatchPhoneAndOrderAndAmount() {
        // 记忆拒写集 = 打码集 + 订单号 + 金额（跨会话存储政策更严）
        assertTrue(PiiPatterns.containsMemoryReject("我的手机号是13812345678"));
        assertTrue(PiiPatterns.containsMemoryReject("订单号 ORD-202601-0014 出问题了"));
        assertTrue(PiiPatterns.containsMemoryReject("这单金额 ¥1250 不对"));
        assertTrue(PiiPatterns.containsMemoryReject("身份证 11010119900101123X"));
    }

    @Test
    void memoryRejectShouldPassPlainPreferenceText() {
        // 稳定偏好类内容不含拒写集元素，应放行（M2 正常写入路径不受重构影响）
        assertFalse(PiiPatterns.containsMemoryReject("用户最喜欢的颜色是藏青色"));
        assertFalse(PiiPatterns.containsMemoryReject(null));
    }
}
