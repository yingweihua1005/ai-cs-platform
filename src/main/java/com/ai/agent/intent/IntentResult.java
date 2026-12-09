package com.ai.agent.intent;

import java.util.List;

/**
 * 意图识别结果：标签与槽位是同一结果对象的两个维度（design §4.2）。
 *
 * <p>不存在「意图层一份槽位、执行层另一份」的双真相源——路由、编排、Agent 注入
 * （orderNoHint / 澄清判断）全部消费本对象。
 *
 * <p>不可变值对象（record，符合 CONSTITUTION Lombok 约定）。
 *
 * @param tags       有序标签列表，永远非空（零命中时为 [GENERAL]）
 * @param orderNo    订单号槽位；null 表示本轮与会话上文均无订单号
 * @param orderNoSrc 订单号来源：CURRENT（当前句正则）/ CONTEXT（会话上文兜底）/ NONE（无）
 * @param city       城市槽位（弱格式，LLM 抽取优先）；null 表示本轮无城市槽位
 * @param ctxResolved 本轮是否触发了小模型上下文补判（false=纯规则结果）
 * @author ai-cs-platform
 */
public record IntentResult(List<String> tags, String orderNo, OrderNoSource orderNoSrc,
                           String city, boolean ctxResolved) {

    /**
     * 订单号槽位来源。
     *
     * @author ai-cs-platform
     */
    public enum OrderNoSource {
        /** 当前句正则提取（强格式槽位唯一权威路径）。 */
        CURRENT,
        /** 会话上文兜底读取（最近 N 轮用户消息）。 */
        CONTEXT,
        /** 本轮与会话上文均无订单号。 */
        NONE
    }

    /**
     * 构造并做不变式校验：标签列表非空、去重保序、无 null 元素。
     *
     * @param tags       标签列表（至少一个；空/null 归一化为 [GENERAL]）
     * @param orderNo    订单号（可 null）
     * @param orderNoSrc 来源（null 时按 orderNo 是否存在归一化）
     * @param city       城市名（可 null）
     * @param ctxResolved 是否触发过补判
     */
    public IntentResult {
        if (tags == null || tags.isEmpty()) {
            tags = List.of(IntentCategory.GENERAL.name());
        }
        // 去重保序：多标签归并（ORDER+ORDER 只留一个），null 元素剔除
        tags = tags.stream().filter(t -> t != null && !t.isBlank()).distinct().toList();
        if (tags.isEmpty()) {
            tags = List.of(IntentCategory.GENERAL.name());
        }
        // 来源与槽位值的一致性归一：有值无来源 → CURRENT（规则路径默认）；无值 → NONE
        if (orderNoSrc == null) {
            orderNoSrc = orderNo != null ? OrderNoSource.CURRENT : OrderNoSource.NONE;
        }
        if (orderNo == null) {
            orderNoSrc = OrderNoSource.NONE;
        }
        // 城市槽位空白归一（LLM 输出空串统一为 null，消费方只判 null）
        if (city != null && city.isBlank()) {
            city = null;
        }
    }

    /**
     * 是否多标签轮（混合意图，进编排器的判据）。
     *
     * @return true 表示标签数大于 1
     */
    public boolean isMixed() {
        return tags.size() > 1;
    }

    /**
     * 是否仅命中单一标签（寒暄短路安全线之一）。
     *
     * @param tag 待判断标签
     * @return true 表示标签列表为且仅为该标签
     */
    public boolean isOnly(String tag) {
        return tags.size() == 1 && tags.contains(tag);
    }

    /**
     * 是否含指定标签。
     *
     * @param tag 待判断标签
     * @return true 表示标签列表包含该标签
     */
    public boolean has(String tag) {
        return tags.contains(tag);
    }

    /**
     * 订单号是否存在（槽位门判据：requiresOrderNo 分支是否可执行）。
     *
     * @return true 表示当前句或上文存在订单号
     */
    public boolean hasOrderNo() {
        return orderNo != null && !orderNo.isBlank();
    }

    /**
     * 是否含城市类标签（GEO/WEATHER 轮才值得触发城市弱格式抽取的判据）。
     *
     * @return true 表示 GEO 或 WEATHER 在标签列表中
     */
    public boolean hasCitySignal() {
        return tags.contains("GEO") || tags.contains("WEATHER");
    }
}
