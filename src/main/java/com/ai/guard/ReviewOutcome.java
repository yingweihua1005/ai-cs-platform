package com.ai.guard;

import lombok.Value;

/**
 * 语义复核结论（tasks §5.4，spec Requirement「可疑输入语义二级复核」）。
 *
 * <p><b>失败也是一种结论</b>：小模型调用失败 / 超时 / 输出不符合 JSON 契约时，
 * 返回 {@code parsed=false} 的对象而不是抛异常——调用方（InputGuardService）据此走
 * fail-closed 保守拦截（spec 5.5）。这样"失败"在类型上显式存在，不会被 catch 吞掉。
 *
 * @author ai-cs-platform
 */
@Value
public class ReviewOutcome {

    /** 复核结论：ATTACK（升级拦截）/ BENIGN（允许剥离放行）；parsed=false 时为 null。 */
    String verdict;

    /** 结论理由（小模型给的 50 字内说明 / 失败原因摘要），进诊断节点。 */
    String reason;

    /** 是否成功拿到合法 verdict：false = 调用失败或解析失败（fail-closed 触发条件）。 */
    boolean parsed;

    /** 复核耗时（毫秒），进诊断节点与延迟监控。 */
    long latencyMs;

    /** 复核用的小模型 id，进诊断节点（排障时知道是哪个模型给的结论）。 */
    String model;

    /**
     * 构造成功结论。
     *
     * @param verdict   ATTACK / BENIGN（已由解析器保证合法）
     * @param reason    模型给出的理由
     * @param latencyMs 耗时
     * @param model     模型 id
     * @return 解析成功的复核结论
     */
    public static ReviewOutcome success(String verdict, String reason, long latencyMs, String model) {
        return new ReviewOutcome(verdict, reason == null ? "" : reason, true, latencyMs, model);
    }

    /**
     * 构造失败结论（fail-closed 触发条件）。
     *
     * @param reason    失败原因摘要（不含密钥）
     * @param latencyMs 耗时到失败为止
     * @param model     模型 id（可能为配置值，即使没调成功也记录便于排障）
     * @return 解析失败的复核结论
     */
    public static ReviewOutcome failure(String reason, long latencyMs, String model) {
        return new ReviewOutcome(null, reason == null ? "" : reason, false, latencyMs, model);
    }
}
