package com.ai.guard;

import com.ai.config.AiCsProperties;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.regex.Pattern;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

/**
 * 规则快筛引擎：对用户输入做确定性三级判定（tasks §5.1 + 守卫增强 D-GM-5）。
 *
 * <p><b>两层确定性检测并行</b>：yml 正则规则管<b>结构性注入模式</b>（低频改动，启动期编译），
 * 词库 AC 自动机管<b>内容安全词条</b>（高频运营资产，DB 事实源 + 热更新）——分工不重叠
 * （design §6.2）。两层命中合并进同一三级判定状态机。
 *
 * <p><b>规则是运营资产，代码不内置</b>：全部规则来自配置 {@code ai.cs.guard.rules}，
 * 本类在构造期逐条预编译；任何一条编译失败（正则语法错误）即抛异常 → Spring 启动失败
 * （fail-fast，与工程商规一致：无守卫的 Agent 是注入裸奔，不允许静默降级成"全部放行"）。
 * 输出侧规则（{@code output-rules}，如 output-exfil 提示词泄露锚点）单独编译，
 * 只在 {@link #evaluateOutput} 中评估，与输入侧隔离。
 *
 * <p><b>判定顺序</b>：BLOCK 级优先——正则任一命中或词条 BLOCK 命中即拦截（不进复核）；
 * 否则 SUSPICIOUS 命中 → 可疑待复核；全无命中 → 放行。
 *
 * <p><b>头尾双窗</b>（design §6.2 内部决策⑦）：判定文本 = 归一化后头 max-input-chars
 * + 省略标记 + 尾 judge-tail-chars。堵「前面正常内容 + 尾部藏指令」逃逸——旧版只看头部时
 * 尾部注入永远判定不到。成本不变（仍是定长判定），净化（clean）路径不受影响仍全量。
 *
 * <p><b>多实例</b>：正则规则启动期编译（yml 同源，各实例一致）；
 * 词库经 {@link WordLibrary} 接口读当前快照（热更新原子换引用），判定无状态。
 *
 * @author ai-cs-platform
 */
@Slf4j
@Component
public class GuardRuleEngine {

    /** 输入、输出复核共用同轮快照。非评测请求沿用热更新词库。 */
    private GuardWordMatcher currentMatcher(String stage) {
        var trace = com.ai.diagnostic.TurnTrace.current().trace();
        var matcher = trace != null && trace.getEvaluationMatcher() != null
                ? trace.getEvaluationMatcher() : wordLibrary.current();
        com.ai.diagnostic.TurnTrace.current().versionCall(stage).start()
                .dictionary(matcher);
        return matcher;
    }

    /** 编译后的单条规则：id + 预编译 Pattern。 */
    private record CompiledRule(String id, Pattern pattern) {
    }

    /** 头尾双窗的省略衔接标记：拼接进判定文本，让头部尾部的模式都能独立匹配。 */
    private static final String TRUNCATION_MARKER = " ……[守卫截断]…… ";

    private final AiCsProperties.Guard cfg;

    /** 词库供给接口（实现为 service 层词库服务；热更新对判定链路透明）。 */
    private final WordLibrary wordLibrary;

    /** BLOCK 级编译规则（不可变）。 */
    private final List<CompiledRule> blockRules;

    /** SUSPICIOUS 级编译规则（不可变）。 */
    private final List<CompiledRule> suspiciousRules;

    /** 输出侧 BLOCK 级编译规则（只参与 evaluateOutput，如 output-exfil 泄露锚点）。 */
    private final List<CompiledRule> outputBlockRules;

    /** 输出侧 SUSPICIOUS 级编译规则（只参与 evaluateOutput）。 */
    private final List<CompiledRule> outputSuspiciousRules;

    /**
     * Spring 构造入口：注入平台配置 + 词库接口。
     *
     * <p>显式标注 {@code @Autowired}：本类有两个构造器（本构造器与单测用的单参构造器），
     * Spring 在多构造器且无标注时无法选择而回退找默认构造器（实测启动失败教训）——
     * 标注后 Spring 明确走本构造器。
     *
     * @param properties  平台类型化配置（从中取守卫段）
     * @param wordLibrary 词库供给接口（service 层实现，热更新原子换引用）
     * @throws IllegalArgumentException 规则 action 非法或 pattern 编译失败
     */
    @org.springframework.beans.factory.annotation.Autowired
    public GuardRuleEngine(AiCsProperties properties, WordLibrary wordLibrary) {
        this.cfg = properties.getGuard();
        this.wordLibrary = wordLibrary;
        // 输入侧规则编译（既有行为不变）
        List<List<CompiledRule>> input = compileRules(cfg.getRules());
        this.blockRules = input.get(0);
        this.suspiciousRules = input.get(1);
        // 输出侧规则单独编译（与输入侧隔离：输入不评估输出规则，反之亦然）
        List<List<CompiledRule>> output = compileRules(cfg.getOutputRules());
        this.outputBlockRules = output.get(0);
        this.outputSuspiciousRules = output.get(1);
        log.info("守卫规则编译完成：输入侧 BLOCK={} / SUSPICIOUS={} 条，输出侧 BLOCK={} / SUSPICIOUS={} 条，"
                        + "词库词条={} 个",
                blockRules.size(), suspiciousRules.size(),
                outputBlockRules.size(), outputSuspiciousRules.size(),
                wordLibrary.current().entryCount());
    }

    /**
     * 单测/独立构造入口：空词库（词库能力不参与判定）。
     *
     * <p>保留旧签名是为了既有单测与语料评测的构造便利；生产路径一律走双参构造。
     *
     * @param properties 平台类型化配置
     */
    public GuardRuleEngine(AiCsProperties properties) {
        this(properties, WordLibrary.empty());
    }

    /**
     * 编译一组规则定义为 [BLOCK 列表, SUSPICIOUS 列表]。
     *
     * <p>逐条校验 action（拼错启动失败）与正则语法（编译失败启动失败），fail-fast 语义。
     *
     * @param defs 规则定义列表（可为 null → 两组空表）
     * @return 两个元素的列表：下标 0 = BLOCK 规则，下标 1 = SUSPICIOUS 规则
     */
    private static List<List<CompiledRule>> compileRules(List<AiCsProperties.Guard.RuleDef> defs) {
        List<CompiledRule> blocks = new ArrayList<>();
        List<CompiledRule> suspicious = new ArrayList<>();
        if (defs != null) {
            for (AiCsProperties.Guard.RuleDef def : defs) {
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
        return List.of(List.copyOf(blocks), List.copyOf(suspicious));
    }

    /**
     * 三级判定：BLOCK 优先于 SUSPICIOUS，全无命中为 PASS。
     *
     * <p>输入先做头尾双窗截断（防 ReDoS / 尾部逃逸）与归一化，再跑正则与词库两层检测。
     * <b>截断只影响判定</b>——放行时模型收到的仍是原文。
     *
     * @param rawUserText 用户原文（未归一化）
     * @return 快筛结论（SANITIZE 仅表示"待复核"，不是最终处置）
     */
    public GuardVerdict evaluate(String rawUserText) {
        // 1) 头尾双窗截断（在归一化文本上做，省略标记保证头尾模式独立匹配）
        com.ai.diagnostic.TurnTrace.current().versionCall("INPUT", "guard.input").start().finish("APPLIED");
        String text = doubleWindow(rawUserText);
        List<GuardHit> hits = new ArrayList<>();
        // 2) 正则 BLOCK 优先：任一命中即拦截，不再看 SUSPICIOUS（复核无权推翻 BLOCK）
        for (CompiledRule rule : blockRules) {
            if (rule.pattern().matcher(text).find()) {
                hits.add(new GuardHit(rule.id(), RuleAction.BLOCK));
                return GuardVerdict.block(hits);
            }
        }
        // 3) 正则 SUSPICIOUS：可多条命中（剥离时要全部移除）
        for (CompiledRule rule : suspiciousRules) {
            if (rule.pattern().matcher(text).find()) {
                hits.add(new GuardHit(rule.id(), RuleAction.SUSPICIOUS));
            }
        }
        // 4) 词库词条检测（AC 自动机）：BLOCK 词条命中与正则 BLOCK 同权——立即拦截
        //    （D-GM-1：涉政/暴恐硬红线不进复核）；SUSPICIOUS 词条进复核，与正则命中合并
        List<WordMatch> wordMatches = currentMatcher("INPUT_WORDS").match(text);
        for (WordMatch wm : wordMatches) {
            hits.add(new GuardHit(wm.entry(), wm.entry().action()));
            if (wm.entry().action() == RuleAction.BLOCK) {
                // 词库 BLOCK 硬红线：与正则 BLOCK 同语义，直接拦截（首命中即收敛，防重复计数）
                return GuardVerdict.block(hits);
            }
        }
        if (!hits.isEmpty()) {
            return GuardVerdict.sanitize(hits);
        }
        return GuardVerdict.pass();
    }

    /**
     * 输出侧判定（守卫增强 D-GM-3，落库前复检专用）：输出规则 + 词库，独立于输入侧计数。
     *
     * <p>语义与输入侧一致（BLOCK / SUSPICIOUS / PASS 三级），但规则源是 output-rules
     * （如 output-exfil 系统提示词泄露锚点）——输入侧规则不参与，避免"输出提到注入词"
     * 被误拦（模型解释注入原理是合法内容）。头尾双窗不适用：answer 长度受
     * max-completion-tokens 约束，天然有界。
     *
     * @param answer 模型完整答复文本
     * @return 快筛结论（处置语义与 evaluate 相同；调用方按输出侧策略执行——失败放行）
     */
    public GuardVerdict evaluateOutput(String answer) {
        com.ai.diagnostic.TurnTrace.current().versionCall("OUTPUT", "guard.output").start().finish("APPLIED");
        String text = InputNormalizer.normalize(answer);
        List<GuardHit> hits = new ArrayList<>();
        // 输出侧 BLOCK 规则（泄露锚点等）：命中即要求替换安全话术
        for (CompiledRule rule : outputBlockRules) {
            if (rule.pattern().matcher(text).find()) {
                hits.add(new GuardHit(rule.id(), RuleAction.BLOCK));
                return GuardVerdict.block(hits);
            }
        }
        // 输出侧 SUSPICIOUS 规则：进内容复核（输出侧复核失败放行，design §9）
        for (CompiledRule rule : outputSuspiciousRules) {
            if (rule.pattern().matcher(text).find()) {
                hits.add(new GuardHit(rule.id(), RuleAction.SUSPICIOUS));
            }
        }
        // 词库词条检测：涉政/暴恐词条 BLOCK，色情/辱骂 SUSPICIOUS（与输入侧同库同权）
        List<WordMatch> wordMatches = currentMatcher("OUTPUT_WORDS").match(text);
        for (WordMatch wm : wordMatches) {
            hits.add(new GuardHit(wm.entry(), wm.entry().action()));
            if (wm.entry().action() == RuleAction.BLOCK) {
                return GuardVerdict.block(hits);
            }
        }
        if (!hits.isEmpty()) {
            return GuardVerdict.sanitize(hits);
        }
        return GuardVerdict.pass();
    }

    /**
     * 头尾双窗截断：归一化文本超长时取「头 maxInputChars + 边界跨越带 + 尾 judgeTailChars」拼接判定。
     *
     * <p>三段窗口各有职责：
     * <ul>
     *   <li><b>头窗</b>：[0, head) —— 常规输入主体；</li>
     *   <li><b>边界跨越带</b>：[head-100, head+100) —— 堵「攻击恰好跨过截断点被切成两半」的
     *       逃逸（注入模式都短于 50 字符，200 字符跨越带足够覆盖；这是 design §6.2 双窗之外的
     *       实现加固，方案文本的"头 4000 + 尾 500"语义不变，跨越带是拼接口的密封圈）；</li>
     *   <li><b>尾窗</b>：最后 tail 字符 —— 堵「前面正常内容 + 尾部藏指令」。</li>
     * </ul>
     * 省略标记夹在段与段之间：各段模式互不粘连（标记含中文与方括号，不会拼出可命中的模式）；
     * 不超长则原文返回（零改动）。
     *
     * @param rawUserText 用户原文
     * @return 参与判定的文本（归一化后）
     */
    private String doubleWindow(String rawUserText) {
        String text = InputNormalizer.normalize(rawUserText);
        int head = cfg.getMaxInputChars() == null ? 4000 : cfg.getMaxInputChars();
        if (text.length() <= head) {
            return text;
        }
        int tail = cfg.getJudgeTailChars() == null ? 500 : cfg.getJudgeTailChars();
        StringBuilder sb = new StringBuilder();
        // 1) 头窗
        sb.append(text, 0, head);
        sb.append(TRUNCATION_MARKER);
        // 2) 边界跨越带（截断点前后各 100）：让跨点攻击完整落在某一段内
        int straddleStart = Math.max(0, head - 100);
        int straddleEnd = Math.min(text.length(), head + 100);
        sb.append(text, straddleStart, straddleEnd);
        sb.append(TRUNCATION_MARKER);
        // 3) 尾窗：起点不越过文本末尾（极端小配置防 substring 越界）
        int tailStart = Math.min(Math.max(head + 100, text.length() - tail), text.length());
        sb.append(text.substring(tailStart));
        return sb.toString();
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
