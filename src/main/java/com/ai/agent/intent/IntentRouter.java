package com.ai.agent.intent;

import com.ai.config.AiCsProperties;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.springframework.stereotype.Component;

/**
 * 意图路由器（R3 intent-routing，每轮在输入守卫之后同步执行）。
 *
 * <p>职责边界（design §4.1）：
 * <ul>
 *   <li>规则多标签分类：按配置关键词有序表匹配，一句可多标签，零命中归 GENERAL；
 *       规则命中即终判，不调模型——零成本零延迟。</li>
 *   <li>当前句订单号正则提取：强格式槽位的唯一权威路径（LLM 结果不得覆盖，防改写数字）。</li>
 *   <li>不负责：上下文补判（{@link ContextIntentResolver}，触发判据满足时由调用方衔接）、
 *       会话上文订单号兜底（{@link SlotResolver}）——本类是无状态纯函数，不读存储。</li>
 * </ul>
 *
 * <p>线程安全：关键词表在构造期预编译为不可变结构；Pattern 线程安全可并发匹配。
 * @author ai-cs-platform
 */
@Component
public class IntentRouter {

    /** 平台类型化配置（意图规则与槽位参数的唯一来源）。 */
    private final AiCsProperties properties;

    /** 订单号正则（构造期编译，防运行期每轮重编译）。 */
    private final Pattern orderNoPattern;

    /**
     * 构造路由器。
     *
     * @param properties 平台配置（读取 ai.cs.agent.intent.*）
     */
    public IntentRouter(AiCsProperties properties) {
        this.properties = properties;
        this.orderNoPattern = Pattern.compile(properties.getAgent().getIntent().getOrderNoPattern());
    }

    /**
     * 规则层意图分类：多标签关键词匹配 + 当前句订单号提取。
     *
     * <p>匹配语义：句中任一关键词命中即打该标签；多标签按规则表顺序去重；
     * 零命中归 GENERAL（spec 契约：结果永远非空）。
     *
     * <p>订单号只取第一处匹配（多号轮次属异常输入，第一处为最强信号；
     * 会话上文兜底由 SlotResolver 负责）。
     *
     * @param message 用户消息（守卫后的净化文本或原文，匹配只读不改写）
     * @return 规则层结果（tags 可能为 [GENERAL]；orderNo 可能为 null）
     */
    public IntentResult classify(String message) {
        List<String> tags = new ArrayList<>();
        if (message != null && !message.isBlank()) {
            for (AiCsProperties.Agent.KeywordRule rule : properties.getAgent().getIntent().getRules()) {
                // 任一关键词命中即打标签（contains 语义：中文客服场景子串即语义命中）
                for (String keyword : rule.getKeywords()) {
                    if (keyword != null && !keyword.isBlank() && message.contains(keyword)) {
                        tags.add(rule.getTag());
                        break;
                    }
                }
            }
        }
        // 零命中归 GENERAL（spec 契约）；IntentResult 构造器再做去重保序归一
        if (tags.isEmpty()) {
            tags.add(IntentCategory.GENERAL.name());
        }
        String orderNo = null;
        if (message != null) {
            Matcher matcher = orderNoPattern.matcher(message);
            if (matcher.find()) {
                orderNo = matcher.group();
            }
        }
        // 城市槽位（弱格式）不在规则层抽取——LLM 优先路径由编排服务在含槽位信号轮触发
        return new IntentResult(tags, orderNo,
                orderNo != null ? IntentResult.OrderNoSource.CURRENT : IntentResult.OrderNoSource.NONE,
                null, false);
    }
}
