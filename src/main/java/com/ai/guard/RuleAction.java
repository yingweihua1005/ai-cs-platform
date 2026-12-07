package com.ai.guard;

/**
 * 规则动作：规则快筛阶段给单条规则定义的处置级别（tasks §5.1）。
 *
 * <p>两个级别对应 spec 的三级判定：
 * <ul>
 *   <li>{@link #BLOCK}：命中即拦截，<b>不进语义复核</b>，复核无权推翻——规则明确命中即恶意；</li>
 *   <li>{@link #SUSPICIOUS}：仅含攻击气味但不必然恶意（如身份伪装），进小模型语义复核定夺，
 *       是唯一允许「剥离放行」的入口。</li>
 * </ul>
 *
 * @author ai-cs-platform
 */
public enum RuleAction {

    /** 命中即拦截，不进复核。 */
    BLOCK,

    /** 可疑：进小模型语义复核（只收紧不放松）。 */
    SUSPICIOUS
}
