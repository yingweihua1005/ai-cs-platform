package com.ai.common;

import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * PII 与敏感信息的统一正则事实源（tasks §5 决策 D-G-5）。
 *
 * <p><b>两个语义集合，故意分开，不要合并</b>：
 * <ul>
 *   <li>{@link #MASK_PATTERNS}（输出侧打码集）：手机号 / 身份证 / 银行卡——模型答复中出现时，
 *       必须在落库与写日志前掩码。注意订单号、金额<b>不属于</b>本集合：客服答复里
 *       「您的订单 ORD-202601-0014 已发货」是正常业务内容，打码它们反而破坏可用性；</li>
 *   <li>{@link #MEMORY_REJECT_PATTERNS}（记忆拒写集）：M2 长期记忆写入拒绝集，在打码集之上
 *       额外包含订单号 / 单笔金额——记忆是跨会话长期存储，临时业务数据入库会产生过期污染，
 *       所以政策比输出侧更严。</li>
 * </ul>
 *
 * <p>提取为公共类的原因：原先四条正则私有在 {@code LongTermMemoryService} 里，
 * 输出打码（§5）需要同一套能力却无法复用，各自维护必然漂移。M2 行为零变化（正则逐字平移）。
 *
 * @author ai-cs-platform
 */
public final class PiiPatterns {

    /** 银行卡判定最小长度：Luhn 校验只对 16 位以上数字串执行（防订单序号/时间戳误杀）。 */
    private static final int BANK_CARD_MIN_LEN = 16;

    /** 掩码保留尾部位数：银行卡保留后 4 位。 */
    private static final int MASK_KEEP_TAIL = 4;

    /** 命中模式的分组数（分组1=头段 + 分组2=尾段）：身份证与手机号的 2 分组模式。 */
    private static final int GROUPED_PATTERN_GROUPS = 2;

    /**
     * 记忆拒写集（M2 语义，正则从 LongTermMemoryService 逐字平移）：
     * 手机号 / 身份证 / 订单号 / 单笔金额（带货币符号）。任一命中即拒绝写入长期记忆。
     */
    private static final Pattern[] MEMORY_REJECT_PATTERNS = {
            // 中国大陆手机号
            Pattern.compile("1[3-9]\\d{9}"),
            // 身份证号
            Pattern.compile("\\d{17}[\\dXx]"),
            // 订单号
            Pattern.compile("(ORD|ORDER)-?\\d{6,}"),
            // 单笔金额
            Pattern.compile("[¥￥$]\\s?\\d{3,}(?:\\.\\d{1,2})?")
    };

    /** 身份证（18 位，末位可为 X）：保留前 4 后 4，中间 10 位掩码。 */
    private static final Pattern ID_CARD =
            Pattern.compile("(?<!\\d)(\\d{4})\\d{10}(\\d{3}[0-9Xx])(?!\\d)");

    /** 银行卡候选（16~19 位数字）：Luhn 校验通过才打码，只留后 4 位；降低对普通长数字串的误杀。 */
    private static final Pattern BANK_CARD =
            Pattern.compile("(?<!\\d)(\\d{12,15})(\\d{4})(?!\\d)");

    /** 中国大陆手机号：保留前 3 后 4（138****5678 形态）。 */
    private static final Pattern PHONE =
            Pattern.compile("(?<!\\d)(1[3-9]\\d)\\d{4}(\\d{4})(?!\\d)");

    /** 输出侧打码集：顺序有讲究——先长串（身份证 18 位）再银行卡（16~19 位）最后手机号（11 位），避免短模式先吃掉长串的片段。 */
    private static final Pattern[] MASK_PATTERNS = {ID_CARD, BANK_CARD, PHONE};

    /** 工具类禁止实例化。 */
    private PiiPatterns() {
    }

    /**
     * 判断文本是否命中「记忆拒写集」（M2 写路径政策）。
     *
     * <p>语义与重构前 {@code LongTermMemoryService.containsPii} 完全一致：
     * 任一正则（手机号/身份证/订单号/金额）命中即返回 true。
     *
     * @param content 待检测文本，null 按"不含"处理（调用方另有空值分支）
     * @return true 表示含敏感/临时业务信息，应拒绝写入长期记忆
     */
    public static boolean containsMemoryReject(String content) {
        if (content == null) {
            return false;
        }
        for (Pattern p : MEMORY_REJECT_PATTERNS) {
            // 逐条匹配：集合小（4 条）且输入短，朴素循环足够，无需合并模式牺牲可读性
            if (p.matcher(content).find()) {
                return true;
            }
        }
        return false;
    }

    /**
     * 输出侧打码：把文本中的手机号 / 身份证 / 银行卡替换为掩码形态。
     *
     * <p>掩码策略（保留部分前缀/后缀便于人工核对，中间全遮）：
     * 手机号 {@code 138****5678}；身份证 {@code 1101**********012X}；
     * 银行卡 Luhn 校验通过时只留后 4 位。订单号 / 金额<b>不</b>在本集合（见类注释）。
     *
     * @param text 模型答复等即将落库/写日志的文本，null 原样返回
     * @return 打码后的文本；无命中时返回等值字符串
     */
    public static String mask(String text) {
        if (text == null || text.isEmpty()) {
            return text;
        }
        String result = text;
        for (Pattern p : MASK_PATTERNS) {
            // 逐集合替换；银行卡在替换函数内做 Luhn 校验，不通过则原样保留
            result = p.matcher(result).replaceAll(PiiPatterns::maskOne);
        }
        return result;
    }

    /**
     * 单次命中掩码回调：按模式类型返回掩码文本。
     *
     * <p>判定顺序：先按「长度 ≥16 且 Luhn 通过」识别银行卡（整段只留后 4）；
     * 其余命中（身份证 / 手机号，均为 2 分组模式）保留分组 1 + 掩码 + 分组 2。
     * 身份证（18 位）先于银行卡执行（见 {@link #MASK_PATTERNS} 顺序），所以走到这里
     * 的 18 位命中必然已被身份证模式处理过，不会误入银行卡分支。
     *
     * @param m 正则命中结果
     * @return 掩码后的替换文本
     */
    private static String maskOne(java.util.regex.MatchResult m) {
        String matched = m.group();
        // 银行卡：Luhn 不通过视为普通数字串（订单序号、时间戳等），不打码防误杀
        if (matched.length() >= BANK_CARD_MIN_LEN && isLuhnValid(matched)) {
            // 除后 4 位全遮，长度不变不破坏排版
            return "*".repeat(matched.length() - MASK_KEEP_TAIL) + matched.substring(matched.length() - MASK_KEEP_TAIL);
        }
        // 身份证（分组1=前4）与手机号（分组1=前3）：保留分组1 + 掩码 + 分组2（后4）
        if (m.groupCount() == GROUPED_PATTERN_GROUPS) {
            String head = m.group(1);
            String tail = m.group(2);
            int maskLen = matched.length() - head.length() - tail.length();
            return head + "*".repeat(maskLen) + tail;
        }
        return matched;
    }

    /**
     * Luhn 算法校验（银行卡号有效性）：从右往左偶数位翻倍、超 9 减 9，总和能被 10 整除。
     *
     * <p>用途：把「4111111111111111」这类真卡号与「20260101120000」这类业务时间戳区分开，
     * 避免对普通长数字串误打码。
     *
     * @param digits 纯数字串
     * @return true 表示通过 Luhn 校验
     */
    private static boolean isLuhnValid(String digits) {
        int sum = 0;
        boolean doubleIt = false;
        // 从最低位开始，交替翻倍
        for (int i = digits.length() - 1; i >= 0; i--) {
            int d = digits.charAt(i) - '0';
            if (doubleIt) {
                d *= 2;
                if (d > 9) {
                    d -= 9;
                }
            }
            sum += d;
            doubleIt = !doubleIt;
        }
        return sum % 10 == 0;
    }
}
