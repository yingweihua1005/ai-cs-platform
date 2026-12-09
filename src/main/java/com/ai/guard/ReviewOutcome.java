package com.ai.guard;

import java.util.List;
import lombok.Value;

/**
 * 语义复核结论（tasks §5.4 + 守卫增强 D-GM-2 两段复核）。
 *
 * <p><b>失败也是一种结论</b>：小模型调用失败 / 超时 / 输出不符合 JSON 契约时，
 * 返回 {@code parsed=false} 的对象而不是抛异常——调用方（InputGuardService）据此走
 * fail-closed 保守拦截（输入侧）。这样"失败"在类型上显式存在，不会被 catch 吞掉。
 *
 * <p><b>两段复核共用本类型</b>：攻击复核（既有契约，categories 恒为空表）与
 * 内容复核（新增，categories 携带 content-* 类目）。用同一类型避免调用方按类型分叉。
 *
 * @author ai-cs-platform
 */
@Value
public class ReviewOutcome {

    /** 复核结论：ATTACK（升级拦截）/ BENIGN（允许剥离放行）；parsed=false 时为 null。 */
    String verdict;

    /** 结论理由（小模型给的 50 字内说明 / 失败原因摘要），进诊断节点。 */
    String reason;

    /** 内容安全类目（仅内容复核非空）：content-political / content-porn / content-violence / content-abuse。 */
    List<String> categories;

    /** 是否成功拿到合法 verdict：false = 调用失败或解析失败（fail-closed 触发条件）。 */
    boolean parsed;

    /** 复核耗时（毫秒），进诊断节点与延迟监控。 */
    long latencyMs;

    /** 复核用的小模型 id，进诊断节点（排障时知道是哪个模型给的结论）。 */
    String model;

    /** 复核段标识：ATTACK_REVIEW 攻击复核 / CONTENT_REVIEW 内容复核（诊断区分两段）。 */
    String stage;

    /** 复核结论：攻击（升级拦截）。 */
    public static final String VERDICT_ATTACK = "ATTACK";

    /** 复核结论：无害（允许剥离放行）。 */
    public static final String VERDICT_BENIGN = "BENIGN";

    /** 攻击复核段名。 */
    public static final String STAGE_ATTACK = "ATTACK_REVIEW";

    /** 内容复核段名。 */
    public static final String STAGE_CONTENT = "CONTENT_REVIEW";

    /**
     * 构造成功结论（攻击复核段，无内容类目）——保持既有调用点签名不变。
     *
     * @param verdict   ATTACK / BENIGN（已由解析器保证合法）
     * @param reason    模型给出的理由
     * @param latencyMs 耗时
     * @param model     模型 id
     * @return 解析成功的复核结论
     */
    public static ReviewOutcome success(String verdict, String reason, long latencyMs, String model) {
        return new ReviewOutcome(verdict, reason, List.of(), true, latencyMs, model, STAGE_ATTACK);
    }

    /**
     * 构造成功结论（内容复核段，携带类目）。
     *
     * @param verdict    ATTACK / BENIGN（已由解析器保证合法）
     * @param reason     模型给出的理由
     * @param categories 内容类目（verdict=ATTACK 时非空；BENIGN 可为空表）
     * @param latencyMs  耗时
     * @param model      模型 id
     * @return 解析成功的复核结论
     */
    public static ReviewOutcome contentSuccess(String verdict, String reason,
                                               List<String> categories, long latencyMs, String model) {
        return new ReviewOutcome(verdict, reason,
                categories == null ? List.of() : List.copyOf(categories), true, latencyMs, model,
                STAGE_CONTENT);
    }

    /**
     * 构造失败结论（fail-closed 触发条件，两段共用）。
     *
     * @param reason    失败原因摘要（不含密钥）
     * @param latencyMs 耗时到失败为止
     * @param model     模型 id（可能为配置值，即使没调成功也记录便于排障）
     * @param stage     失败发生的复核段（诊断区分攻击段 / 内容段）
     * @return 解析失败的复核结论
     */
    public static ReviewOutcome failure(String reason, long latencyMs, String model, String stage) {
        return new ReviewOutcome(null, reason == null ? "" : reason, List.of(), false, latencyMs, model,
                stage);
    }

    /**
     * 兼容构造失败结论（攻击复核段的既有调用点）。
     *
     * @param reason    失败原因摘要
     * @param latencyMs 耗时
     * @param model     模型 id
     * @return 解析失败的复核结论（段=攻击复核）
     */
    public static ReviewOutcome failure(String reason, long latencyMs, String model) {
        return failure(reason, latencyMs, model, STAGE_ATTACK);
    }
}
