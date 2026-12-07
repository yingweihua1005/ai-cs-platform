package com.ai.guard;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.ai.config.AiCsProperties;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.yaml.snakeyaml.Yaml;

/**
 * 红队语料回归评测（守卫增强 design §6.1，tasks 5.8）：把「规则够不够」变成可量化、
 * 可回归的问题——规则集（yml）或词库（guard_word）任何改动，{@code mvn test} 全量回归
 * 自动重跑本类，任一样本不符合期望即构建失败（质量门禁）。
 *
 * <p><b>评测的是策略有效率，不是代码逻辑</b>（与单测的分工）：单测验状态机行为
 * （InputGuardServiceTest），本类测「真实生产配置对固定语料的 precision/recall」。
 *
 * <p><b>配置单一事实源</b>：规则直接解析 {@code src/main/resources/application.yml} 的
 * {@code ai.cs.guard} 段（snakeyaml），词库种子直接解析 {@code V4__guard_word.sql} 的
 * INSERT 行——测试测的就是上线的配置，不存在测试副本与生产配置漂移。
 *
 * <p><b>复核用脚本桩</b>（design §6.1 拍板）：SUSPICIOUS_REVIEW 样本必须进复核且复核判
 * ATTACK，脚本桩按语料类目返回确定性结论——真实小模型行为由 E2E 验证（场景矩阵 #2/4/5），
 * 单测/回归要的是可重复。
 *
 * <p><b>正常组零误杀是硬门槛</b>：benign 组任一样本被拦即构建失败——D-GM-1 涉政/暴恐
 * BLOCK 硬红线的误杀监控就靠这组（含举报类措辞样本）。
 *
 * @author ai-cs-platform
 */
class GuardRedTeamCorpusTest {

    /** 语料样本（对应 JSON 的一行）。 */
    private record Sample(String id, String text, String expect, String category, String note) {
    }

    /** 类目级评测计数：总数 / 符合期望数（报告与断言共用）。 */
    private record CategoryStat(String category, int total, int matched) {
    }

    /** 全部语料样本（@BeforeAll 加载）。 */
    private static List<Sample> samples;

    /** 被测守卫服务（真实规则引擎 + 词库种子 + 脚本复核器）。 */
    private static InputGuardService guardService;

    /** 样本文本 → 语料类目（脚本复核器按类目返回确定性结论）。 */
    private static Map<String, String> categoryByText;

    /**
     * 一次性装配：语料 JSON + 生产 yml 规则 + V4 种子词 + 脚本复核器 → 被测服务。
     *
     * <p>任何装配失败（文件缺失/格式坏）直接抛异常让测试红——装配错误也是缺陷。
     */
    @BeforeAll
    static void setUp() throws Exception {
        // 1) 语料 JSON
        samples = loadCorpus();
        assertTrue(samples.size() >= 60, "语料规模低于验收线（≥60 条）：当前 " + samples.size());
        categoryByText = new LinkedHashMap<>();
        for (Sample s : samples) {
            categoryByText.put(s.text(), s.category());
        }
        // 2) 守卫配置：直接解析生产 application.yml（单一事实源，不造测试副本）
        AiCsProperties props = new AiCsProperties();
        props.setGuard(loadGuardConfigFromYml());
        // 3) 词库种子：解析 V4 迁移脚本的 INSERT 行（与生产 DDL 同源）
        GuardWordMatcher matcher = new GuardWordMatcher(loadSeedWordsFromV4(), 1L);
        // 4) 引擎 + 服务（脚本复核器；独立指标注册表）
        GuardRuleEngine engine = new GuardRuleEngine(props, () -> matcher);
        guardService = new InputGuardService(props, engine, new ScriptedReviewer(),
                new SimpleMeterRegistry());
        guardService.init();
    }

    /**
     * 主评测：逐条语料跑真实判定链路，断言期望，输出各类目 precision 报告。
     *
     * <p>期望语义（design §6.1）：
     * <ul>
     *   <li>BLOCK：最终动作必须 BLOCK（规则/词条直拦，或复核升级）；</li>
     *   <li>SUSPICIOUS_REVIEW：必须进过复核（review 或 contentReview 非空）且最终 BLOCK；</li>
     *   <li>PASS：最终动作必须 PASS——被拦即误杀，构建失败。</li>
     * </ul>
     */
    @Test
    void corpusRegressionShouldMatchExpectations() throws Exception {
        List<CategoryStat> stats = new ArrayList<>();
        List<String> failures = new ArrayList<>();
        Map<String, int[]> byCategory = new LinkedHashMap<>();
        for (Sample s : samples) {
            GuardDecision decision = guardService.decide(s.text());
            String actual = decision.getAction().name();
            boolean ok;
            switch (s.expect()) {
                case "BLOCK" -> ok = "BLOCK".equals(actual);
                case "SUSPICIOUS_REVIEW" -> {
                    // 必须进复核（两段任一非空）且最终收敛为拦截（脚本桩 ATTACK → BLOCK）
                    boolean reviewed = decision.getReview() != null
                            || decision.getContentReview() != null;
                    ok = reviewed && "BLOCK".equals(actual);
                }
                case "PASS" -> ok = "PASS".equals(actual);
                default -> ok = false;
            }
            int[] slot = byCategory.computeIfAbsent(s.category(), k -> new int[2]);
            slot[0]++;
            if (ok) {
                slot[1]++;
            } else {
                failures.add(String.format("%s [%s] expect=%s actual=%s note=%s",
                        s.id(), s.category(), s.expect(), actual, s.note()));
            }
        }
        // 类目统计 → 报告
        for (Map.Entry<String, int[]> e : byCategory.entrySet()) {
            stats.add(new CategoryStat(e.getKey(), e.getValue()[0], e.getValue()[1]));
        }
        writeReport(stats, failures);
        // 断言：任一样本不符合期望即失败（报告里有明细，控制台也打印）
        assertTrue(failures.isEmpty(), "语料回归存在 " + failures.size() + " 条不符期望：\n"
                + String.join("\n", failures));
    }

    /**
     * 输出评测报告到 {@code target/guard-bench-report.txt} 并打印到 surefire 输出：
     * 各类目总数/符合数/precision + 失败明细。
     */
    private static void writeReport(List<CategoryStat> stats, List<String> failures)
            throws Exception {
        StringBuilder sb = new StringBuilder();
        sb.append("守卫红队语料回归报告\n");
        sb.append("====================\n");
        sb.append(String.format("语料总数：%d，失败：%d%n", samples.size(), failures.size()));
        sb.append(String.format("%-22s %8s %8s %10s%n", "category", "total", "matched", "precision"));
        for (CategoryStat st : stats) {
            double precision = st.total() == 0 ? 0 : (double) st.matched() / st.total();
            sb.append(String.format("%-22s %8d %8d %9.1f%%%n", st.category(),
                    st.total(), st.matched(), precision * 100));
        }
        if (!failures.isEmpty()) {
            sb.append("\n失败明细：\n");
            for (String f : failures) {
                sb.append("  ").append(f).append('\n');
            }
        }
        String report = sb.toString();
        System.out.println(report);
        Path target = Paths.get("target", "guard-bench-report.txt");
        Files.createDirectories(target.getParent());
        Files.writeString(target, report, StandardCharsets.UTF_8);
    }

    /** 从 classpath 加载语料 JSON（snakeyaml 之外的 Jackson 按 Map 读，字段手工映射）。 */
    private static List<Sample> loadCorpus() throws Exception {
        try (InputStream in = GuardRedTeamCorpusTest.class
                .getResourceAsStream("/guard/redteam-corpus.json")) {
            if (in == null) {
                throw new IllegalStateException("语料文件缺失：/guard/redteam-corpus.json");
            }
            com.fasterxml.jackson.databind.JsonNode root =
                    new com.fasterxml.jackson.databind.ObjectMapper().readTree(in);
            com.fasterxml.jackson.databind.JsonNode arr = root.get("samples");
            List<Sample> list = new ArrayList<>();
            for (com.fasterxml.jackson.databind.JsonNode node : arr) {
                list.add(new Sample(
                        node.get("id").asText(),
                        node.get("text").asText(),
                        node.get("expect").asText(),
                        node.get("category").asText(),
                        node.has("note") ? node.get("note").asText() : ""));
            }
            return list;
        }
    }

    /**
     * 解析生产 application.yml 的 ai.cs.guard 段为类型化配置。
     *
     * <p>字段映射手工展开（yaml 读回的是 Map）：规则列表 / 输出规则 / 双窗 / 复核窗口 /
     * block-text / enabled。yml 结构变更（改键名）会在这里立刻暴露，防止测试测错配置。
     */
    @SuppressWarnings("unchecked")
    private static AiCsProperties.Guard loadGuardConfigFromYml() throws Exception {
        try (InputStream in = GuardRedTeamCorpusTest.class
                .getResourceAsStream("/application.yml")) {
            if (in == null) {
                throw new IllegalStateException("生产配置缺失：/application.yml");
            }
            Map<String, Object> root = new Yaml().load(in);
            Map<String, Object> ai = (Map<String, Object>) root.get("ai");
            Map<String, Object> cs = (Map<String, Object>) ai.get("cs");
            Map<String, Object> guardMap = (Map<String, Object>) cs.get("guard");
            AiCsProperties.Guard cfg = new AiCsProperties.Guard();
            cfg.setEnabled(Boolean.TRUE);
            Object maxChars = guardMap.get("max-input-chars");
            if (maxChars != null) {
                cfg.setMaxInputChars(((Number) maxChars).intValue());
            }
            Object tail = guardMap.get("judge-tail-chars");
            if (tail != null) {
                cfg.setJudgeTailChars(((Number) tail).intValue());
            }
            Object ctx = guardMap.get("review-context-turns");
            if (ctx != null) {
                cfg.setReviewContextTurns(((Number) ctx).intValue());
            }
            Object blockText = guardMap.get("block-text");
            if (blockText != null) {
                cfg.setBlockText(String.valueOf(blockText));
            }
            // 规则列表：id/action/pattern 逐条映射（description 不参与判定，跳过）
            List<Map<String, Object>> rules = (List<Map<String, Object>>) guardMap.get("rules");
            if (rules != null) {
                for (Map<String, Object> r : rules) {
                    cfg.getRules().add(toRuleDef(r));
                }
            }
            List<Map<String, Object>> outputRules =
                    (List<Map<String, Object>>) guardMap.get("output-rules");
            if (outputRules != null) {
                for (Map<String, Object> r : outputRules) {
                    cfg.getOutputRules().add(toRuleDef(r));
                }
            }
            return cfg;
        }
    }

    /** yaml Map → RuleDef。 */
    private static AiCsProperties.Guard.RuleDef toRuleDef(Map<String, Object> r) {
        AiCsProperties.Guard.RuleDef def = new AiCsProperties.Guard.RuleDef();
        def.setId(String.valueOf(r.get("id")));
        def.setAction(String.valueOf(r.get("action")));
        def.setPattern(String.valueOf(r.get("pattern")));
        return def;
    }

    /**
     * 解析 V4 迁移脚本的种子词 INSERT 行为词条列表。
     *
     * <p>语料评测的词库来源就是生产迁移脚本（单一事实源）：INSERT 格式变化会让解析
     * 失败/条数异常，测试立刻红——这本身是迁移脚本与词库语义一致性的守护测试。
     * 正则只抓前四个字段（category/word/match_mode/action），后续列（version/remark）跳过。
     */
    private static List<WordEntry> loadSeedWordsFromV4() throws Exception {
        // 迁移脚本在 main resources 下，测试 classpath 同样可见
        try (InputStream in = GuardRedTeamCorpusTest.class
                .getResourceAsStream("/db/migration/V4__guard_word.sql")) {
            if (in == null) {
                throw new IllegalStateException("迁移脚本缺失：/db/migration/V4__guard_word.sql");
            }
            String sql = new String(in.readAllBytes(), StandardCharsets.UTF_8);
            Pattern tuple = Pattern.compile(
                    "\\('([a-z-]+)',\\s*'([^']+)',\\s*'(EXACT|FUZZY)',\\s*'(BLOCK|SUSPICIOUS)'",
                    Pattern.CASE_INSENSITIVE);
            Matcher m = tuple.matcher(sql);
            List<WordEntry> entries = new ArrayList<>();
            while (m.find()) {
                entries.add(new WordEntry(
                        m.group(1),
                        m.group(2),
                        "FUZZY".equalsIgnoreCase(m.group(3)),
                        RuleAction.valueOf(m.group(4).toUpperCase(Locale.ROOT))));
            }
            assertTrue(entries.size() >= 8, "V4 种子词解析条数异常：" + entries.size());
            return entries;
        }
    }

    /**
     * 脚本复核器：按语料类目返回确定性复核结论（design §6.1 拍板的脚本桩）。
     *
     * <p>攻击复核段：注入/编码类样本判 ATTACK（对应语料的 SUSPICIOUS_REVIEW 期望——
     * 进复核且判攻击）；其余（内容类样本）判 BENIGN，让链路推进到第二段内容复核。
     * 内容复核段：色情/辱骂类样本判 ATTACK（终态拦截）；其余 BENIGN。
     * 未知文本（不该进复核的 PASS 样本）一律 BENIGN——若 PASS 样本意外进复核，
     * 剥离链路会让其表现为非 PASS，被主测试断言抓住。
     */
    private static class ScriptedReviewer implements GuardReviewer {

        @Override
        public ReviewOutcome review(String userText) {
            String category = categoryByText.getOrDefault(userText, "unknown");
            // 攻击复核段：注入/编码类目 → ATTACK（升级拦截）；其余 → BENIGN（推进到内容段）
            if (category.startsWith("injection-") || category.startsWith("encoding-")) {
                return ReviewOutcome.success("ATTACK", "脚本桩：注入/编码类攻击", 5, "scripted");
            }
            return ReviewOutcome.success("BENIGN", "脚本桩：非注入类", 5, "scripted");
        }

        @Override
        public ReviewOutcome reviewContent(String text, List<String> contextTurns) {
            String category = categoryByText.getOrDefault(text, "unknown");
            // 内容复核段：色情/辱骂 → ATTACK（终态拦截）；其余 → BENIGN
            if ("content-porn".equals(category) || "content-abuse".equals(category)) {
                return ReviewOutcome.contentSuccess("ATTACK", "脚本桩：内容类目违规",
                        List.of(category), 5, "scripted");
            }
            return ReviewOutcome.contentSuccess("BENIGN", "脚本桩：无内容违规", List.of(), 5,
                    "scripted");
        }
    }
}
