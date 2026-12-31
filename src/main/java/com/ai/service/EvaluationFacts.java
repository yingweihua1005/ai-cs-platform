package com.ai.service;

import java.util.Map;

/**
 * 客服评测回答分类。只认可有明确契约的原因，未知原因不能推断为澄清。
 * @author ai-cs-platform
 */
final class EvaluationFacts {
    private static final Map<String, String> TYPES = Map.of(
            "PARTIAL_FAILURE", "PARTIAL_ANSWER", "UNVERIFIED_RESULT", "UNVERIFIED",
            "DIRECT", "NORMAL", "ACCEPTED", "NORMAL");
    private static final String BLOCK = "BLOCK";
    private static final String UNKNOWN = "UNKNOWN";

    /** 非实例化的纯分类器。 */
    private EvaluationFacts() {
    }

    /**
     * 根据真实守卫及路由结果分类。
     * @param input 输入守卫
     * @param output 输出守卫
     * @param reason 路由原因
     * @return 回答类别，缺证时为 UNKNOWN
     */
    static String classify(String input, String output, String reason) {
        if (BLOCK.equals(input) || BLOCK.equals(output)) {
            return "BLOCKED";
        }
        return reason == null ? UNKNOWN : TYPES.getOrDefault(reason, UNKNOWN);
    }
}
