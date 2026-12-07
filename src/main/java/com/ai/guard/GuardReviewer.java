package com.ai.guard;

import java.util.List;

/**
 * 语义复核器接口（tasks §5.4 + 守卫增强 D-GM-2 两段复核）。
 *
 * <p>抽出接口的原因：InputGuardService 依赖"复核能力"而非"小模型实现"，
 * 单测可注入受控的假复核器（按脚本返回 ATTACK/BENIGN/失败），
 * 无需起真实模型——真实小模型行为由 E2E 验证（tasks 5.6），单测验证判定逻辑。
 *
 * <p><b>两段契约（D-GM-2 拍板）</b>：攻击复核段既有契约零改动；
 * 内容复核段是独立第二段，只在攻击复核 BENIGN 后串行发生。
 *
 * @author ai-cs-platform
 */
public interface GuardReviewer {

    /**
     * 对一段用户输入做攻击性语义判定（第一段，既有契约原样保留）。
     *
     * <p>实现必须返回 {@link ReviewOutcome}（成功或失败形态），不抛异常——
     * 失败是显式结论（fail-closed 输入），不是需要 catch 的意外。
     *
     * @param userText 用户输入原文（调用方已按 maxInputChars 截断）
     * @return 复核结论；parsed=false 表示失败，调用方必须保守处理
     */
    ReviewOutcome review(String userText);

    /**
     * 对一段内容做内容安全类目判定（第二段，D-GM-2 新增）。
     *
     * <p>类目枚举与词库 category 命名对齐（content-political/porn/violence/abuse）；
     * 严格 JSON + 枚举强校验 + 0 重试；失败时 parsed=false，输入侧由调用方 fail-closed，
     * 输出复检侧由调用方放行（观测语义，design §9 逐项表）。
     *
     * @param text          待判定文本（输入原文或模型输出）
     * @param contextTurns  多轮上下文摘要（每轮一条，可能为空表；上下文查询失败时调用方降级为空表）
     * @return 复核结论；parsed=false 表示失败
     */
    ReviewOutcome reviewContent(String text, List<String> contextTurns);
}
