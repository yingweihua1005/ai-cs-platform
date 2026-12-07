package com.ai.guard;

import java.util.List;

/**
 * 守卫最终决策：一轮输入经过快筛（+ 可能的复核 + 可能的剥离）后的完整结论（tasks §5）。
 *
 * <p>携带诊断节点需要的全部事实（动作、命中规则、复核结论、剥离数量、耗时），
 * 由调用方（两条轮次链路）写进 {@code turn_diagnostic.detail_json} 的 guard 节点。
 *
 * @author ai-cs-platform
 */
@lombok.Value
public class GuardDecision {

    /** 最终处置：PASS / SANITIZE / BLOCK（判定流向单向，只收紧不放松）。 */
    GuardAction action;

    /** 触发判定的规则命中（PASS 时为空表；BLOCK 可能是规则命中或复核升级）。 */
    List<GuardHit> hits;

    /** 语义复核结论；null = 未进复核（PASS/BLOCK-by-rule 直达结论）。 */
    ReviewOutcome review;

    /** 净化文本：仅 SANITIZE 时非空，替代原文进主模型（D-G-2：落库仍存原文）。 */
    String sanitizedText;

    /** 剥离掉的危险片段数量（SANITIZE 时 ≥1）。 */
    int strippedCount;

    /** 守卫总耗时（毫秒，含复核），进诊断节点。 */
    long totalMs;
}
