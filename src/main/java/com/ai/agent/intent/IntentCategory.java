package com.ai.agent.intent;

/**
 * 意图标签（R3 intent-routing）。
 *
 * <p>标签与领域解耦：领域映射在配置 ai.cs.agent.domains（标签 → 领域 → server），
 * 业务标签（ORDER/TICKET/GEO/WEATHER 等）由配置定义，路由层按字符串匹配，
 * 不在此枚举硬编码（与 D-R3-1 同源：路由知识是运营资产）。
 *
 * <p>本枚举只承载一个代码内语义固定的保留标签——GENERAL 兜底：
 * 零命中归 GENERAL 是 spec intent-routing「多标签意图识别」的契约（识别结果永远非空），
 * 也是寒暄短路安全线「标签为且仅为 GENERAL」的判定基准。
 *
 * <p><b>设计澄清（E2E 实测修正）</b>：不存在 CHITCHAT 路由标签。寒暄句必须规则零命中
 * 归 GENERAL，再由 {@link ChitchatShortcutter} 白名单 + 安全线四条件判定短路——
 * 若配置了 CHITCHAT 关键词规则行，「你好」会命中 CHITCHAT 而非 GENERAL，
 * 短路安全线永不满足（旧平台同款结论：IntentCategory 无 CHITCHAT 枚举）。
 * application.yml 的 rules 里禁止配置 CHITCHAT 行（yml 内有注释说明）。
 * @author ai-cs-platform
 */
public enum IntentCategory {

    /** 兜底标签：规则零命中且补判未补充时的唯一标签；路由到主 Agent；寒暄短路的安全线基准。 */
    GENERAL;

    /**
     * 判断标签是否为保留标签（代码语义）而非业务标签（配置定义）。
     *
     * @param tag 意图标签字符串
     * @return true 表示 GENERAL
     */
    public static boolean isReserved(String tag) {
        return GENERAL.name().equals(tag);
    }
}
