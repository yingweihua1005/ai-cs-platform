package com.ai.agent.intent;

import java.util.List;
import org.springframework.stereotype.Component;

/**
 * 上下文意图补判器（R3 intent-routing 第二层，兜底位）。
 *
 * <p>解决的问题（design §4.1）：规则只看当前句关键词，遇到省略句与指代句
 * （"它到哪了""到哪了"）会零命中——这类句子的语义依赖上文，必须结合会话近况补标签。
 *
 * <p>触发判据（{@link #shouldResolve}，全部代码判定，不调模型）：
 * 规则零命中 且 句子依赖上文——依赖上文的信号三选一：
 * 含指代词（它/这个/那单/对/还有…）、承接词开头（那/再/帮/顺便…）、
 * 极短句（≤配置上限）且订单号来自上文。
 *
 * <p>降级语义（spec「补判超时退让」）：小模型超时/失败退让规则结果（[GENERAL]），
 * 绝不阻断主链路；补判只补标签不推翻规则（本层仅在规则零命中时被调用，天然满足）。
 *
 * <p>多实例：无状态——会话近况由调用方从 turn 表读取后传入，本类不查存储。
 * @author ai-cs-platform
 */
@Component
public class ContextIntentResolver {

    /** 触发原因枚举：诊断树 INTENT_CTX 节点的可观测字段。 */
    public enum Trigger {
        /** 句中含指代词（它、这个、那单、对、还有…）：语义必然依赖上文。 */
        ANAPHORA,
        /** 承接词开头（那、再、帮、顺便…）：明显接着上文诉求。 */
        CONTINUATION,
        /** 极短句且订单号来自上文：典型"到哪了"形态。 */
        SHORT_WITH_CONTEXT_SLOT,
        /** 不触发（规则已有标签 / 句子不依赖上文）。 */
        NOT_NEEDED
    }

    /** 指代词表：出现即说明这句的语义依赖上文（旧平台 ContextIntentResolver 同款判据）。 */
    private static final String[] ANAPHORA_WORDS = {"它", "他", "她", "这个", "那个", "这单", "那单",
            "这票", "那票", "对", "是的", "还有", "上面", "刚才", "之前"};

    /** 承接词表：句首出现表示接着上文诉求继续。 */
    private static final String[] CONTINUATION_PREFIXES = {"那", "再", "帮", "顺便", "然后", "接着",
            "还要", "继续", "另外"};

    /** 补判触发文本长度上限：长句通常自带完整语义，指代词在长句中多指句内成分（限长防误触发）。 */
    private static final int MAX_TRIGGER_TEXT_LEN = 30;

    /** 标签行分隔符：模型返回的标签串按逗号类符号拆分（中英文逗号、顿号）。 */
    private static final String TAG_SEPARATOR = "[,，、]";

    /**
     * 判定本轮是否需要上下文补判（纯代码判据，零模型调用）。
     *
     * <p>前置：调用方已保证规则零命中（hasRuleHit=false）——规则有标签时不存在"补"的对象。
     * 这里只判"句子是否依赖上文"。
     *
     * @param message           用户消息
     * @param orderNoFromCtx    订单号是否来自会话上文（SlotResolver 兜底命中的信号）
     * @param maxShortChars     极短句阈值（配置 intent.chitchat-max-chars 复用同一句长口径）
     * @return 触发原因；NOT_NEEDED 表示不触发
     */
    public Trigger shouldResolve(String message, boolean orderNoFromCtx, int maxShortChars) {
        if (message == null || message.isBlank()) {
            return Trigger.NOT_NEEDED;
        }
        String trimmed = message.trim();
        int len = trimmed.length();
        // 长文本默认不补判：长句通常自带完整语义，指代词在长句中多指句内成分（限长防误触发）
        if (len > MAX_TRIGGER_TEXT_LEN) {
            return Trigger.NOT_NEEDED;
        }
        // 指代词：出现即依赖上文（长句已在前面临界返回 NOT_NEEDED，此处命中都属短句）
        for (String word : ANAPHORA_WORDS) {
            if (trimmed.contains(word)) {
                return Trigger.ANAPHORA;
            }
        }
        // 承接词开头：接着上文诉求
        for (String prefix : CONTINUATION_PREFIXES) {
            if (trimmed.startsWith(prefix)) {
                return Trigger.CONTINUATION;
            }
        }
        // 极短句 + 上文订单号：典型"到哪了"（spec「短句加上下文订单号触发补判」场景）
        if (orderNoFromCtx && len <= maxShortChars) {
            return Trigger.SHORT_WITH_CONTEXT_SLOT;
        }
        return Trigger.NOT_NEEDED;
    }

    /**
     * 组装补判提示词并让调用方执行小模型调用（本类不直接依赖 ModelGateway——
     * 保持纯逻辑可单测；调用方负责超时与降级）。
     *
     * <p>提示词约定：输出逗号分隔的标签列表（或空表示无补充）；近况摘要由调用方
     * 从 turn 表组装（最近几轮用户消息 + 已识别标签），保证意图层只读事实、不自持状态
     * （design §5「意图层上下文 vs 主模型会话状态」）。
     *
     * @param recentSummary 会话近况摘要（最近几轮用户消息拼接，已截断）
     * @param message       当前用户消息
     * @param knownTags     标签全集提示（配置定义的业务标签，供小模型选择题式的输出约束）
     * @return 补判提示消息列表（system + user 两条）
     */
    public List<com.ai.dto.ModelMessage> buildPrompt(String recentSummary, String message,
                                                     List<String> knownTags) {
        String system = "你是客服意图分类器。根据会话近况判断用户当前这句话在问哪类业务，"
                + "只能从这些标签中选择：[" + String.join(", ", knownTags) + "]，"
                + "或输出 GENERAL 表示与业务无关。"
                + "只输出逗号分隔的标签，不要输出任何解释、标点以外的内容。";
        String user = "会话近况（最近几轮用户消息）：\n" + recentSummary
                + "\n\n用户当前消息：" + message;
        return List.of(com.ai.dto.ModelMessage.system(system), com.ai.dto.ModelMessage.user(user));
    }

    /**
     * 解析小模型补判输出为标签列表。
     *
     * <p>防御性解析：截取首个非空行、剔除空白与顿号、只保留已知标签与 GENERAL——
     * 模型输出游离标签时静默丢弃（只补不推翻：非法输出不能凭空造路由目标）。
     *
     * @param raw       小模型原始输出
     * @param knownTags 合法标签全集
     * @return 补充标签列表（空列表=无有效补充，调用方保持规则结果）
     */
    public List<String> parseTags(String raw, List<String> knownTags) {
        List<String> result = new java.util.ArrayList<>();
        if (raw == null || raw.isBlank()) {
            return result;
        }
        // 只取第一行：模型偶尔输出多行解释时第一行是标签行
        String firstLine = raw.strip().split("\n")[0];
        for (String part : firstLine.split(TAG_SEPARATOR)) {
            String tag = part.strip().toUpperCase();
            if (!tag.isEmpty() && knownTags.contains(tag) && !result.contains(tag)) {
                result.add(tag);
            }
        }
        return result;
    }
}
