package com.ai.guard;

import com.ai.config.AiCsProperties;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.regex.Pattern;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

/**
 * 规则快筛引擎：对用户输入做确定性三级判定（tasks §5.1，spec Requirement「规则快筛三级判定」）。
 *
 * <p><b>规则是运营资产，代码不内置</b>：全部规则来自配置 {@code ai.cs.guard.rules}，
 * 本类在构造期逐条预编译；任何一条编译失败（正则语法错误）即抛异常 → Spring 启动失败
 * （fail-fast，与工程商规一致：无守卫的 Agent 是注入裸奔，不允许静默降级成"全部放行"）。
 *
 * <p><b>判定顺序</b>：BLOCK 级规则优先——任一命中即拦截（不进复核）；
 * 否则 SUSPICIOUS 命中 → 可疑待复核；全无命中 → 放行。
 *
 * <p><b>多实例</b>：无状态纯函数（规则在启动期编译、运行期只读），各实例行为一致。
 *
 * @author ai-cs-platform
 */
@Slf4j
@Component
public class GuardRuleEngine {

    /** 编译后的单条规则：id + 预编译 Pattern。 */
    private record CompiledRule(String id, Pattern pattern) {
    }

    private final AiCsProperties.Guard cfg;

    /** BLOCK 级编译规则（不可变）。 */
    private final List<CompiledRule> blockRules;

    /** SUSPICIOUS 级编译规则（不可变）。 */
    private final List<CompiledRule> suspiciousRules;

    /**
     * 构造期编译全部规则：正则非法即抛 {@link IllegalArgumentException}，启动失败。
     *
     * <p>enabled=false 时允许空规则表（守卫关闭、全部直通），引擎仍可构造但不会被调用。
     * 注意注入的是父对象 {@link AiCsProperties}——嵌套的 {@code AiCsProperties.Guard}
     * 是配置绑定对象，不是 Spring bean，直接注入会启动失败。
     *
     * @param properties 平台类型化配置（从中取守卫段）
     * @throws IllegalArgumentException 规则 action 非法或 pattern 编译失败
     */
    public GuardRuleEngine(AiCsProperties properties) {
        this.cfg = properties.getGuard();
        List<CompiledRule> blocks = new ArrayList<>();
        List<CompiledRule> suspicious = new ArrayList<>();
        if (cfg.getRules() != null) {
            for (AiCsProperties.Guard.RuleDef def : cfg.getRules()) {
                // 逐条校验 action：拼错（如 block/suspicious 小写）直接启动失败，不静默忽略
                RuleAction action;
                try {
                    action = RuleAction.valueOf(def.getAction());
                } catch (Exception e) {
                    throw new IllegalArgumentException("守卫规则 action 非法：id=" + def.getId()
                            + " action=" + def.getAction());
                }
                try {
                    // 预编译：运行期零编译成本；CASE_INSENSITIVE|UNICODE_CASE 服务于净化阶段对原文的重匹配
                    Pattern pattern = Pattern.compile(def.getPattern(),
                            Pattern.CASE_INSENSITIVE | Pattern.UNICODE_CASE);
                    CompiledRule rule = new CompiledRule(def.getId(), pattern);
                    if (action == RuleAction.BLOCK) {
                        blocks.add(rule);
                    } else {
                        suspicious.add(rule);
                    }
                } catch (Exception e) {
                    throw new IllegalArgumentException("守卫规则正则编译失败：id=" + def.getId()
                            + " pattern=" + def.getPattern(), e);
                }
            }
        }
        this.blockRules = List.copyOf(blocks);
        this.suspiciousRules = List.copyOf(suspicious);
        log.info("守卫规则编译完成：BLOCK={} 条，SUSPICIOUS={} 条", blockRules.size(), suspiciousRules.size());
    }

    /**
     * 三级判定：BLOCK 优先于 SUSPICIOUS，全无命中为 PASS。
     *
     * <p>输入先做长度截断（防 ReDoS / 失控正则成本）与归一化（全角/零宽/大小写变体），
     * 再逐条匹配。<b>截断只影响判定</b>——放行时模型收到的仍是原文，见方案 §5.1。
     *
     * @param rawUserText 用户原文（未归一化）
     * @return 快筛结论（SANITIZE 仅表示"待复核"，不是最终处置）
     */
    public GuardVerdict evaluate(String rawUserText) {
        // 长度截断：只对参与匹配的部分负责；maxInputChars 配置由 StartupConfigValidator 保证为正
        int limit = cfg.getMaxInputChars() == null ? 4000 : cfg.getMaxInputChars();
        String text = InputNormalizer.normalize(rawUserText);
        if (text.length() > limit) {
            text = text.substring(0, limit);
        }

        List<GuardHit> hits = new ArrayList<>();
        // 1) BLOCK 优先：任一命中即拦截，不再看 SUSPICIOUS（复核无权推翻 BLOCK）
        for (CompiledRule rule : blockRules) {
            if (rule.pattern().matcher(text).find()) {
                hits.add(new GuardHit(rule.id(), RuleAction.BLOCK));
                return GuardVerdict.block(hits);
            }
        }
        // 2) SUSPICIOUS：可多条命中（剥离时要全部移除）
        for (CompiledRule rule : suspiciousRules) {
            if (rule.pattern().matcher(text).find()) {
                hits.add(new GuardHit(rule.id(), RuleAction.SUSPICIOUS));
            }
        }
        if (!hits.isEmpty()) {
            return GuardVerdict.sanitize(hits);
        }
        return GuardVerdict.pass();
    }

    /**
     * 暴露 SUSPICIOUS 编译模式，供剥离阶段对净化文本执行确定性替换。
     *
     * <p>返回不可变视图；调用方（InputGuardService）用它们对<b>原文清洗后的文本</b>
     * 做 replaceAll——引擎判定用的是归一化文本，坐标不可复用，故剥离必须重匹配。
     *
     * @return SUSPICIOUS 级预编译模式列表（不可变）
     */
    public List<Pattern> suspiciousPatterns() {
        List<Pattern> patterns = new ArrayList<>();
        for (CompiledRule rule : suspiciousRules) {
            patterns.add(rule.pattern());
        }
        return Collections.unmodifiableList(patterns);
    }
}
