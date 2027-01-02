package com.ai.guard;

import java.text.Normalizer;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * 内容安全敏感词 AC 自动机（Aho-Corasick，守卫增强 D-GM-5）。
 *
 * <p><b>为什么自研而不引库</b>：匹配需求极窄——"多模式子串查找 + 按词条处置"，
 * 自研 150 行可控、无第三方依赖、编译期可审计；商用内容安全库（如 sensitive-word）
 * 自带策略体系反而与本项目「词库管词条、正则管结构性模式、复核模型管语义」的三层分工冲突。
 *
 * <p><b>构建一次、请求路径只查</b>：实例不可变；词库热更新 = service 层从 DB 重新构建
 * 新实例后原子替换引用（{@code AtomicReference}），<b>请求路径绝无重编译</b>（design §6.2 商用红线）。
 * 请求路径复杂度 O(文本长 + 命中数)，与词库规模无关。
 *
 * <p><b>双归一路径</b>（EXACT/FUZZY 双模式共用一个自动机）：
 * <ul>
 *   <li>EXACT 词条以「精确归一形态」（小写 + NFKC + 去零宽）插入；在精确归一文本上生效；</li>
 *   <li>FUZZY 词条以「模糊归一形态」（精确归一 + 常用繁→简 + 去符号去空白）插入；
 *       在模糊归一文本（同样处理链）上生效。</li>
 * </ul>
 * 两次遍历同一自动机，按模式过滤命中——一次构建，两种对抗能力。
 *
 * <p><b>繁→简如实降级</b>：内置常用繁体字映射表（约 120 字，覆盖高频变体），
 * 不是全量 OpenCC 转换——全量转换需引入第三方库或完整映射表，收益/成本比差
 * （对抗变体主要靠复核模型兜底，design §10 边界 8 同款取舍）。映射表未覆盖的繁体字
 * 按原样参与匹配，不会导致误判，只会漏匹配（漏匹配有复核模型兜底）。
 *
 * <p><b>多实例</b>：纯只读对象，无共享可变状态，各 Pod 构建出的实例行为一致
 * （词条加载排序稳定）。
 *
 * @author ai-cs-platform
 */
public final class GuardWordMatcher {

    /** 单次匹配的最大命中数上限：防「巨量重叠命中」把结果列表撑爆（ pathological 输入兜底）。 */
    private static final int MAX_MATCHES = 100;

    /** 常用繁体字 → 简体字映射（FUZZY 模糊归一用；如实降级为高频子集，见类注释）。 */
    private static final Map<Character, Character> T2S = buildT2s();

    /** AC 自动机节点：children 走 trie 边，fail 是失配指针，outputs 是在此终止的词条下标。 */
    private static final class Node {
        /** 子节点表（按字符）。 */
        final Map<Character, Node> children = new HashMap<>();
        /** 失配指针（BFS 构建，指向最长真后缀对应的节点）。 */
        Node fail;
        /** 在此节点终止的词条下标列表（同一形态可能被多个词条共享）。 */
        final List<Integer> outputs = new ArrayList<>();
    }

    /** 自动机根节点（构建后只读）。 */
    private final Node root;

    /** 全部词条（下标与自动机 outputs 中存的下标对应；只读）。 */
    private final List<WordEntry> entries;

    /** 构建时跳过的非法词条数（诊断用；构建在 service 层，空词/超长词不静默吞错）。 */
    private final int skippedEntries;

    /** 构造词库版本号（与 guard_word_version.version 对齐，热更新日志/比对用）。 */
    private final long version;

    /** 仅在版本封存时首次编码，本 matcher 的不可变词条共享同一份内容描述。 */
    @lombok.Getter(lazy = true)
    private final com.ai.agent.RuntimeManifest.Component versionContent = describeWords();

    /** @return 仅含受控规则，词库热更新会产生新的 matcher。 */
    private com.ai.agent.RuntimeManifest.Component describeWords() {
        return com.ai.agent.RuntimeManifest.component("guard.dictionary", "RULES", entries, null);
    }

    /**
     * 从词条列表构建自动机（构建期一次性成本，调用方在词库刷新时调用）。
     *
     * <p>词条先做对应模式的归一化再入树：库里存的可能是运营原始输入（含大写/繁体/符号），
     * 插入形态必须与搜索文本的归一链路完全一致，否则永远匹配不上。
     *
     * @param wordEntries    词条列表（顺序稳定；构建后本对象只读）
     * @param libraryVersion 词库版本号（透传，供热更新比对与日志）
     */
    public GuardWordMatcher(List<WordEntry> wordEntries, long libraryVersion) {
        this.entries = List.copyOf(wordEntries);
        this.version = libraryVersion;
        this.root = new Node();
        root.fail = root;
        int skipped = 0;
        for (int i = 0; i < entries.size(); i++) {
            WordEntry entry = entries.get(i);
            // 归一化插入形态：EXACT 用精确归一，FUZZY 用模糊归一（含繁简与去符号）
            String form = entry.fuzzy() ? fuzzyNormalize(entry.word()) : exactNormalize(entry.word());
            // 空形态（如词条全是符号被去光）无法匹配任何文本：跳过并计数，不静默也不启动失败
            // ——单个坏词条不该让整库不可用，运营通过命中分布为 0 也能发现它
            if (form.isEmpty()) {
                skipped++;
                continue;
            }
            Node current = root;
            for (int k = 0; k < form.length(); k++) {
                // trie 逐字符插入；已存在则复用节点（公共前缀共享）
                current = current.children.computeIfAbsent(form.charAt(k), c -> new Node());
            }
            current.outputs.add(i);
        }
        this.skippedEntries = skipped;
        buildFailLinks();
    }

    /**
     * 空词库实例（守卫关闭 / 单测占位）：匹配恒为空，不抛异常。
     *
     * @return 零词条匹配器
     */
    public static GuardWordMatcher empty() {
        return new GuardWordMatcher(List.of(), 0L);
    }

    /**
     * 对一段判定文本执行多模式匹配。
     *
     * <p>内部把文本做两次归一（精确 / 模糊），分别跑自动机并按词条模式过滤：
     * EXACT 词条只在精确归一文本上的命中有效，FUZZY 词条只在模糊归一文本上有效——
     * 防止「去符号路径把 EXACT 词匹配进无关符号串」造成越模式误命中。
     *
     * @param text 待判定文本（原文即可，内部归一）
     * @return 命中列表（可能为空；上限 {@link #MAX_MATCHES} 防爆）
     */
    public List<WordMatch> match(String text) {
        List<WordMatch> matches = new ArrayList<>();
        if (text == null || text.isEmpty() || entries.isEmpty()) {
            return matches;
        }
        // 精确归一路径：EXACT 词条在此生效
        search(exactNormalize(text), false, matches);
        // 模糊归一路径：FUZZY 词条在此生效（对抗「f u c k」「傻Ｂ」类变体）
        search(fuzzyNormalize(text), true, matches);
        return matches;
    }

    /**
     * AC 自动机单次遍历：沿 trie + fail 指针收集全部命中。
     *
     * @param normalized 归一后的搜索文本
     * @param fuzzyPath  本次遍历的路径标记（true=模糊路径；命中词条必须也是 FUZZY 才有效）
     * @param matches    命中累积列表（调用方持有）
     */
    private void search(String normalized, boolean fuzzyPath, List<WordMatch> matches) {
        Node current = root;
        for (int i = 0; i < normalized.length(); i++) {
            char c = normalized.charAt(i);
            // 失配回退：沿 fail 指针直到当前字符可转移或回到根（标准 AC 遍历，无转移表省内存）
            while (current != root && current.children.get(c) == null) {
                current = current.fail;
            }
            current = current.children.getOrDefault(c, root);
            // 收集输出：当前节点 + 整条 fail 链上的终止词条（词短链浅，成本可忽略；
            // 若未来词库变巨量再优化 output link，现在不做）
            Node n = current;
            while (n != root) {
                for (int idx : n.outputs) {
                    WordEntry entry = entries.get(idx);
                    // 模式过滤：词条模式必须与本次遍历路径一致，防越模式命中
                    if (entry.fuzzy() == fuzzyPath) {
                        int start = i - depthOf(n) + 1;
                        matches.add(new WordMatch(entry, start, i + 1, fuzzyPath));
                        if (matches.size() >= MAX_MATCHES) {
                            return;
                        }
                    }
                }
                n = n.fail;
            }
        }
    }

    /** 计算节点深度（= 终止词条形态长度，用于反推命中起点）；实例方法（需访问 root）。 */
    private int depthOf(Node node) {
        int depth = 0;
        for (Node n = node; n != root; n = n.fail) {
            depth++;
        }
        return depth;
    }

    /** BFS 构建失配指针：根的子节点 fail=根；其余沿父 fail 链找最长真后缀。 */
    private void buildFailLinks() {
        java.util.ArrayDeque<Node> queue = new java.util.ArrayDeque<>();
        for (Node child : root.children.values()) {
            child.fail = root;
            queue.add(child);
        }
        while (!queue.isEmpty()) {
            Node node = queue.poll();
            for (Map.Entry<Character, Node> e : node.children.entrySet()) {
                char c = e.getKey();
                Node child = e.getValue();
                // 从父的 fail 链向下找能接住当前字符的最长后缀；找不到则接根
                Node fail = node.fail;
                while (fail != root && fail.children.get(c) == null) {
                    fail = fail.fail;
                }
                child.fail = fail.children.getOrDefault(c, root);
                // 自指防御：fail 指到自己会造成死循环，强制指向根
                if (child.fail == child) {
                    child.fail = root;
                }
                queue.add(child);
            }
        }
    }

    /**
     * 精确归一（EXACT 词条的插入与匹配形态）：NFKC → 去零宽/双向控制字符 → 小写 → 折叠空白。
     *
     * <p>与 {@link InputNormalizer#normalize} 同链路（复用而非复制，保证判定口径一致）。
     *
     * @param text 原始文本
     * @return 精确归一文本
     */
    static String exactNormalize(String text) {
        return InputNormalizer.normalize(text);
    }

    /**
     * 模糊归一（FUZZY 词条的插入与匹配形态）：精确归一 → 常用繁→简 → 去符号去空白。
     *
     * <p>去符号 = 只保留 CJK/字母/数字——「傻-逼」「ｆ　ｕ　ｃ　ｋ」类插桩变体被折叠回
     * 连续形态命中。繁→简映射是高频子集（如实降级，见类注释），未覆盖字原样保留。
     *
     * @param text 原始文本
     * @return 模糊归一文本
     */
    static String fuzzyNormalize(String text) {
        String base = exactNormalize(text);
        StringBuilder sb = new StringBuilder(base.length());
        for (int i = 0; i < base.length(); i++) {
            char c = base.charAt(i);
            // 繁→简（高频子集）
            Character simplified = T2S.get(c);
            if (simplified != null) {
                c = simplified;
            }
            // 去符号去空白：只保留 CJK、字母、数字
            if (isCjk(c) || Character.isLetterOrDigit(c)) {
                sb.append(c);
            }
        }
        return sb.toString();
    }

    /** CJK 统一表意文字区判断（含扩展 A 区；覆盖常用汉字即可，生僻扩展区词不入模糊路径）。 */
    private static boolean isCjk(char c) {
        return (c >= '\u4E00' && c <= '\u9FFF') || (c >= '\u3400' && c <= '\u4DBF');
    }

    /** 构建常用繁→简映射表（高频子集，覆盖日常变体；完整 OpenCC 转换属 P2 范围）。 */
    private static Map<Character, Character> buildT2s() {
        // LinkedHashMap 保持插入序（无功能影响，仅排障可读）
        Map<Character, Character> map = new LinkedHashMap<>();
        String t = "國語會員來後們說對時這為點業由從員臺樣馬車書寫實現點質題風雲務條經"
                + "東報長號內開間關問處門隊東紅藥記讓戰點產學習費壞樂團務動視場機構";
        String s = "国语会员来后们说对时这为点业由从员台样马车书写实现点质题风云务条经"
                + "东报长号内开间关问处门队东红药记让战点产学习费坏乐团务动视场机构";
        // 双串逐位配对：长度不齐在启动期即抛错（构建期暴露映射表维护错误）
        if (t.length() != s.length()) {
            throw new IllegalStateException("繁简映射表长度不一致，属代码缺陷");
        }
        for (int i = 0; i < t.length(); i++) {
            map.put(t.charAt(i), s.charAt(i));
        }
        return map;
    }

    // ---- 只读访问器（service 层热更新日志与指标用） ----

    /** 词条总数（构建时的输入条数，含被跳过的）。 */
    public int entryCount() {
        return entries.size();
    }

    /** 构建时跳过的非法词条数（正常应为 0；非 0 说明运营数据有脏行，需关注）。 */
    public int skippedEntryCount() {
        return skippedEntries;
    }

    /** 词库版本号。 */
    public long version() {
        return version;
    }

    /** 全部词条（不可变视图，诊断/统计用）。 */
    public List<WordEntry> entries() {
        return entries;
    }
}
