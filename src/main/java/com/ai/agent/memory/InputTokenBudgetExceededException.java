package com.ai.agent.memory;

/**
 * 调用前输入 token 超预算异常（2026-12-12 修复 9）。
 *
 * <p>表示本轮在调用模型<b>之前</b>被 fail-closed 拒绝——整包输入（system + 历史 + 本轮 + 工具）
 * 已超过模型可安全承载的上限。这是<b>主动保护</b>而非系统故障：继续调用只会得到模型侧
 * context-length 错误（且已产生费用）或被静默截断。因此明确拒绝，让上层按「输入过长」映射
 * 用户提示，而不是伪装成模型不可用/系统错误。
 *
 * <p>异常携带实际值与上限，便于日志诊断与前端给出可操作提示（精简提问 / 开新会话）。
 *
 * @author ai-cs-platform
 */
public class InputTokenBudgetExceededException extends RuntimeException {

    /** 本轮组装后的实际输入 token 数。 */
    private final int actualTokens;

    /** 配置允许的输入 token 上限。 */
    private final int limitTokens;

    /**
     * 构造超限异常。
     *
     * @param actualTokens 实际输入 token 数
     * @param limitTokens  配置上限
     */
    public InputTokenBudgetExceededException(int actualTokens, int limitTokens) {
        super("输入内容过长：约 " + actualTokens + " token，超过上限 " + limitTokens
                + "，请精简提问或开启新会话");
        this.actualTokens = actualTokens;
        this.limitTokens = limitTokens;
    }

    /** @return 实际输入 token 数 */
    public int getActualTokens() {
        return actualTokens;
    }

    /** @return 配置上限 token 数 */
    public int getLimitTokens() {
        return limitTokens;
    }
}
