package com.ai.guard;

/**
 * 语义复核器接口（tasks §5.4）。
 *
 * <p>抽出接口的原因：InputGuardService 依赖"复核能力"而非"小模型实现"，
 * 单测可注入受控的假复核器（按脚本返回 ATTACK/BENIGN/失败），
 * 无需起真实模型——真实小模型行为由 E2E 验证（tasks 5.6），单测验证判定逻辑。
 *
 * @author ai-cs-platform
 */
public interface GuardReviewer {

    /**
     * 对一段用户输入做攻击性语义判定。
     *
     * <p>实现必须返回 {@link ReviewOutcome}（成功或失败形态），不抛异常——
     * 失败是显式结论（fail-closed 输入），不是需要 catch 的意外。
     *
     * @param userText 用户输入原文（调用方已按 maxInputChars 截断）
     * @return 复核结论；parsed=false 表示失败，调用方必须保守处理
     */
    ReviewOutcome review(String userText);
}
