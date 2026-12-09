package com.ai.agent.intent;

import com.ai.config.AiCsProperties;
import com.ai.dto.ModelMessage;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

/**
 * 双路槽位抽取器（R3 intent-routing 2.6，design §4.5）。
 *
 * <p><b>双路语义</b>：
 * <ul>
 *   <li>强格式槽位（订单号）：正则提取是<b>唯一权威</b>，LLM 结果不得覆盖——
 *       错一位就查错单（旧平台 {@code AgentTurnRunner.java:822-834} 同款判据）；</li>
 *   <li>弱格式槽位（城市名）：LLM 结构化抽取优先——「上海那边天气怎么样」正则抓不住
 *       「上海」，但 LLM 可以；失败/超时回退关键词结果。</li>
 * </ul>
 *
 * <p><b>触发条件</b>：仅当正则抽取失败<b>且</b>句含槽位信号（域关键词）时才调 LLM——
 * 非每轮调用，寒暄轮不得白烧 LLM（spec「LLM 抽取失败回退」与「不得每轮固定调用」判据）。
 *
 * <p><b>降级</b>：LLM 超时/失败/非法输出 → 回退正则/关键词结果（可能为空），轮次不失败。
 *
 * <p><b>无替身红线</b>：LLM 路径调真实小模型（调用方传入执行函数），本类不 mock 结果；
 * 纯逻辑部分（提示词组装、防御性解析）与 IO 分离，可单测。
 * @author ai-cs-platform
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class SlotExtractor {

    /** 平台配置（正则与开关）。 */
    private final AiCsProperties properties;

    /** JSON 解析器（LLM 结构化输出解析）。 */
    private final ObjectMapper objectMapper;

    /**
     * 城市名提取提示词：输出 JSON {"city":"..."}；无城市输出空串。
     *
     * <p>只抽城市、不编造：模型未见城市名时返回空串（提示词显式约束），
     * 解析侧再防御一次（空串=无槽位）。
     */
    private static final String CITY_SYSTEM = """
            你是客服槽位抽取器。从用户消息中提取城市名（若无则填空字符串）。
            只输出 JSON，格式：{"city":"城市名"}，不要输出任何解释。城市名必须是消息中真实出现的。
            """;

    /**
     * 抽取城市槽位（弱格式）：正则关键词先试，失败且含槽位信号才调 LLM。
     *
     * <p>订单号不走本方法——它由 {@link IntentRouter#classify} 在规则层正则提取（权威路径），
     * 本类只负责弱格式槽位；这样「强格式权威、弱格式 LLM 优先」两条路互不纠缠。
     *
     * @param message    用户消息
     * @param hasSignal  句含槽位信号（调用方用意图标签判断：GEO/WEATHER 轮才值得抽城市）
     * @param llmCaller  LLM 执行函数（messages → 文本；由调用方传入 ModelGateway.callSmall 的包装，
     *                   便于单测注入纯函数；生产路径传真实网关调用）
     * @return 城市名；无则 null
     */
    public String extractCity(String message, boolean hasSignal,
                               java.util.function.Function<List<ModelMessage>, String> llmCaller) {
        if (message == null || message.isBlank()) {
            return null;
        }
        // 触发门：无槽位信号直接返回（寒暄轮/订单轮不白烧 LLM）
        if (!hasSignal || !Boolean.TRUE.equals(
                properties.getAgent().getIntent().getSlotLlmEnabled())) {
            return null;
        }
        try {
            // LLM 结构化抽取（弱格式优先路径）
            String raw = llmCaller.apply(List.of(
                    ModelMessage.system(CITY_SYSTEM),
                    ModelMessage.user("用户消息：" + message)));
            return parseCity(raw);
        } catch (Exception e) {
            // 降级（design §8）：LLM 失败回退 null（无关键词字典可回退——城市开放词表，
            // 关键词路径只覆盖常见大城市，得不偿失；回退空槽位由 Agent 追问）
            log.warn("城市槽位 LLM 抽取失败，回退为空槽位：err={}", e.getClass().getSimpleName());
            return null;
        }
    }

    /**
     * 防御性解析 LLM 城市输出：JSON {"city":"..."}；空串/缺失/解析失败返回 null。
     *
     * @param raw LLM 原始输出
     * @return 城市名；无效返回 null
     */
    String parseCity(String raw) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        try {
            // 模型偶尔用 ```json 包裹：截取首个 { 到最后一个 } 再解析
            String trimmed = raw.strip();
            int start = trimmed.indexOf('{');
            int end = trimmed.lastIndexOf('}');
            if (start < 0 || end <= start) {
                return null;
            }
            JsonNode node = objectMapper.readTree(trimmed.substring(start, end + 1));
            JsonNode city = node.get("city");
            if (city == null || city.isNull()) {
                return null;
            }
            String value = city.asText().strip();
            return value.isEmpty() ? null : value;
        } catch (Exception e) {
            // 非法结构 = 无有效抽取，不算失败（轮次照常继续）
            return null;
        }
    }

    /**
     * 校验 LLM 抽取的订单号与正则结果的一致性（强格式权威的可观测载体）。
     *
     * <p>本方法不参与主链路判定（正则结果已是终判），仅用于诊断记录差异——
     * LLM 返回不同订单号时记录「LLM 曾试图给出不同号」的证据，供离线分析模型改写率。
     *
     * @param regexOrderNo 正则提取的订单号（权威）
     * @param llmOrderNo   LLM 抽取的订单号（可 null）
     * @return true 表示两者一致或 LLM 未给出（无冲突）
     */
    public boolean orderNoConsistent(String regexOrderNo, String llmOrderNo) {
        // LLM 未抽取或抽取为空 = 无冲突信号
        if (llmOrderNo == null || llmOrderNo.isBlank()) {
            return true;
        }
        return regexOrderNo != null && regexOrderNo.equals(llmOrderNo.strip());
    }

    /**
     * 从消息中正则提取订单号（供路由层之外的复用点使用；主路径在 IntentRouter）。
     *
     * @param message 用户消息
     * @return 订单号；无则 null
     */
    public String extractOrderNo(String message) {
        if (message == null || message.isBlank()) {
            return null;
        }
        Pattern pattern = Pattern.compile(
                properties.getAgent().getIntent().getOrderNoPattern());
        Matcher matcher = pattern.matcher(message);
        return matcher.find() ? matcher.group() : null;
    }

    /**
     * 判断句中是否有疑似订单号 token（fail-open 判据，对齐旧平台 OrderNoPatterns）。
     *
     * <p>用途：缺号前置澄清门的放行分支——严格正则没认出、但句中确有「号一样的东西」
     * （新格式/花式写法）时放行 Agent，让模型自己读号调工具、库是权威裁决。
     * 误放行最坏结果是一次「查无此号」；硬拦最坏结果是把给了号的用户挡在门外。
     *
     * @param message 用户消息
     * @return true 表示句中存在疑似 ID token
     */
    public boolean hasPlausibleIdToken(String message) {
        if (message == null || message.isBlank()) {
            return false;
        }
        // 宽松信号：字母开头 + 数字混合、长度 6+ 的 token（覆盖 ORD-xxx / 单字母前缀 / 纯长数字）
        return message.matches(".*[A-Za-z][-A-Za-z0-9]*[0-9][-A-Za-z0-9]{5,}.*")
                || message.matches(".*(?<![0-9])[0-9]{8,}(?![0-9]).*");
    }

    /**
     * 「我的订单」列表意图判定（槽位门例外，对齐旧平台 OrderNoPatterns.isListIntent）。
     *
     * <p>用途：订单号槽位门的<b>正向放行</b>——用户问「查下我的订单」这类列表诉求时，
     * list_orders 类工具按登录身份归属过滤，无需订单号；命中时缺号门放行该轮，
     * 让 Agent 调列表工具回答。
     *
     * <p><b>判定只用于正向放行</b>：漏判的后果是退回「请提供订单号」的澄清（安全），
     * 误判的后果是多给一次名下订单列表（也安全），不会导致错误数据返回。
     * 关键词表配置化（ai.cs.agent.intent.list-intent-keywords，默认对齐旧平台四词）。
     *
     * @param message 用户消息
     * @return true 表示列表意图（槽位门放行）
     */
    public boolean isListIntent(String message) {
        if (message == null || message.isBlank()) {
            return false;
        }
        // 配置的关键词表：任一子串命中即列表意图（与旧平台 contains 语义一致）
        java.util.List<String> keywords = properties.getAgent().getIntent().getListIntentKeywords();
        if (keywords == null) {
            return false;
        }
        for (String keyword : keywords) {
            if (keyword != null && !keyword.isBlank() && message.contains(keyword)) {
                return true;
            }
        }
        return false;
    }
}
