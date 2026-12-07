package com.ai.guard;

import java.util.List;

/**
 * 规则快筛结论：{@code GuardRuleEngine.evaluate} 的返回值（tasks §5.1）。
 *
 * <p>action 语义：{@code PASS} 无命中；{@code SANITIZE} 表示存在 SUSPICIOUS 命中、
 * 待复核定夺（此时还不是最终结论）；{@code BLOCK} 表示存在 BLOCK 级命中、直接拦截。
 *
 * @author ai-cs-platform
 */
public record GuardVerdict(GuardAction action, List<GuardHit> hits) {

    /** 构造放行结论（无命中）。 */
    public static GuardVerdict pass() {
        return new GuardVerdict(GuardAction.PASS, List.of());
    }

    /** 构造可疑结论（含 SUSPICIOUS 命中，进复核）。 */
    public static GuardVerdict sanitize(List<GuardHit> hits) {
        return new GuardVerdict(GuardAction.SANITIZE, List.copyOf(hits));
    }

    /** 构造拦截结论（含 BLOCK 命中）。 */
    public static GuardVerdict block(List<GuardHit> hits) {
        return new GuardVerdict(GuardAction.BLOCK, List.copyOf(hits));
    }
}
