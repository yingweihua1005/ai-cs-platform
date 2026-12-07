package com.ai.guard;

/**
 * 守卫最终动作：一轮输入经过快筛（+ 可能的复核）后的处置结论（tasks §5.1）。
 *
 * <p>与 {@link RuleAction} 的区别：RuleAction 是<b>单条规则</b>的级别，
 * GuardAction 是<b>整轮输入</b>的最终结论。判定流向单向（只收紧不放松）：
 * {@code PASS → 放行}；{@code SUSPICIOUS → 复核后 SANITIZE 或 BLOCK}；
 * {@code BLOCK → 拦截}，不存在「复核后放宽」路径。
 *
 * @author ai-cs-platform
 */
public enum GuardAction {

    /** 放行：原文直接进入主链路。 */
    PASS,

    /** 剥离危险片段后放行：净化文本进入主链路（唯一"放松"，且必须付出剥离代价）。 */
    SANITIZE,

    /** 拦截：不进主模型，产出安全话术终态（D-G-1 已拍板：轮次落 SUCCEEDED）。 */
    BLOCK
}
