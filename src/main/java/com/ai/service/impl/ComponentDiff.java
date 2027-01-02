package com.ai.service.impl;

import com.ai.agent.RuntimeManifest;
import com.ai.dto.ComponentView;
import com.ai.dto.ComponentView.Delta;
import com.ai.dto.ComponentView.Part;
import com.ai.dto.VersionView.Side;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.IOException;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeSet;
import java.util.function.Function;

/**
 * 单组件历史内容投影。只解析两侧已授权引用，不按当前配置补缺失内容。
 * 每次比较独立分配临时索引，既不缓存正文也不构造行数平方的矩阵。
 * @author ai-cs-platform
 */
final class ComponentDiff {
    private static final String TEXT = "TEXT";
    private static final String JSON = "JSON";
    private static final String WORDS = "guard.dictionary";
    private static final String UNKNOWN = "UNKNOWN";
    private static final ObjectMapper MAPPER = new ObjectMapper();
    private final String key;
    private final Function<String, RuntimeManifest.Component> load;

    /** @param load 仅能访问已验证租户及当前组件的加载器 */
    ComponentDiff(String key, Function<String, RuntimeManifest.Component> load) {
        this.key = key;
        this.load = load;
    }

    /** @return 版本指纹核验失败时拒绝返回任何损坏内容。 */
    private List<Part> parts(VersionProjection view, Side side) {
        if (view == null || side == null || !RuntimeManifest.FORMAT.equals(view.header().format())) {
            return List.of();
        }
        List<String> refs = side.digest() != null ? List.of(side.digest())
                : WORDS.equals(key) ? side.observed() : List.of();
        List<Part> result = new ArrayList<>();
        for (String digest : refs) {
            if (!digest.matches("[a-f0-9]{64}")) {
                return List.of();
            }
            var component = load.apply(digest);
            if (component == null || component.content() == null) {
                return List.of();
            }
            String format = component.format();
            boolean validFormat = TEXT.equals(format) || JSON.equals(format);
            boolean validDigest = validFormat && digest.equals(
                    RuntimeManifest.fingerprint(key, component.source(), format, component.content()));
            if (!key.equals(component.key()) || !validDigest) {
                throw new IllegalStateException("组件正文与快照指纹不一致");
            }
            result.add(new Part(digest, format, component.content()));
        }
        return List.copyOf(result);
    }

    /** @return 未采集、旧格式或仅动态观察时，禁止把单边缺失解释为配置增删。 */
    ComponentView compare(VersionProjection baseline, VersionProjection current) {
        var row = current.diff(key, baseline);
        var left = parts(baseline, row.left());
        var right = parts(current, row.right());
        var changes = new ArrayList<Delta>();
        String status;
        if (baseline == null) {
            status = right.isEmpty() ? UNKNOWN : "AVAILABLE";
        } else if (left.size() > 1 || right.size() > 1) {
            status = "DRIFT";
        } else if (left.isEmpty() || right.isEmpty()) {
            status = missing(row, left, right);
        } else {
            status = compareParts(left.getFirst(), right.getFirst(), changes);
        }
        return new ComponentView(key, status, left, right, changes);
    }

    /** @return 仅确认清单增删时才展示整个组件新增或移除。 */
    private static String missing(com.ai.dto.VersionView.Difference row, List<Part> left, List<Part> right) {
        boolean added = row.left() == null && !right.isEmpty();
        boolean removed = row.right() == null && !left.isEmpty();
        if (added || removed) {
            return row.configuration();
        }
        return UNKNOWN;
    }

    /** @return 内容与来源分别判断，两侧的完整正文也可独立查看。 */
    static String compareParts(Part left, Part right, List<Delta> changes) {
        if (!left.format().equals(right.format())) {
            return UNKNOWN;
        }
        if (left.content().equals(right.content())) {
            return "SAME";
        }
        if (TEXT.equals(left.format())) {
            // 固定对齐方向，交换两轮时重复行也选中同一组锚点。
            if (left.content().compareTo(right.content()) < 0) {
                lines(left.content(), right.content(), changes);
            } else {
                var reversed = new ArrayList<Delta>();
                lines(right.content(), left.content(), reversed);
                for (var d : reversed) {
                    changes.add(new Delta(null, d.newLine(), d.oldLine(), d.after(), d.before()));
                }
            }
        } else {
            try {
                fields("", MAPPER.readTree(left.content()), MAPPER.readTree(right.content()), changes);
            } catch (IOException invalid) {
                throw new IllegalStateException("组件结构不合法");
            }
        }
        return "CHANGED";
    }

    /** 按 JSON Pointer 递归定位。缺项使用 Java null，显式空值保留字符串 null。 */
    private static void fields(String path, JsonNode a, JsonNode b, List<Delta> changes) {
        if (java.util.Objects.equals(a, b)) {
            return;
        }
        if (a != null && b != null && a.isObject() && b.isObject()) {
            var names = new TreeSet<String>();
            a.fieldNames().forEachRemaining(names::add);
            b.fieldNames().forEachRemaining(names::add);
            for (String name : names) {
                String token = name.replace("~", "~0").replace("/", "~1");
                fields(path + "/" + token, a.get(name), b.get(name), changes);
            }
        } else if (a != null && b != null && a.isArray() && b.isArray()) {
            int count = Math.max(a.size(), b.size());
            for (int i = 0; i < count; i++) {
                fields(path + "/" + i, a.get(i), b.get(i), changes);
            }
        } else {
            changes.add(new Delta(path, null, null, a == null ? null : a.toString(), b == null ? null : b.toString()));
        }
    }

    /** 以未消费的相同行为锚，输出保留换行符的删除和新增。重复行取最早可用位置。 */
    private static void lines(String before, String after, List<Delta> changes) {
        List<String> a = split(before);
        List<String> b = split(after);
        Map<String, ArrayDeque<Integer>> positions = new HashMap<>(b.size());
        for (int j = 0; j < b.size(); j++) {
            positions.computeIfAbsent(b.get(j), ignored -> new ArrayDeque<>()).add(j);
        }
        int next = 0;
        for (int i = 0; i < a.size(); i++) {
            var matches = positions.get(a.get(i));
            while (matches != null && !matches.isEmpty() && matches.peek() < next) {
                matches.remove();
            }
            if (matches == null || matches.isEmpty()) {
                changes.add(new Delta(null, i + 1, null, a.get(i), null));
            } else {
                int anchor = matches.remove();
                append(b, next, anchor, changes);
                next = anchor + 1;
            }
        }
        append(b, next, b.size(), changes);
    }

    /** @return 保留末尾换行和空行的行序列。 */
    private static List<String> split(String text) {
        return text.isEmpty() ? List.of() : List.of(text.split("(?<=\\n)|(?<=\\r)(?!\\n)"));
    }

    /** 记录排查侧新出现的连续行。 */
    private static void append(List<String> lines, int start, int end, List<Delta> changes) {
        for (int i = start; i < end; i++) {
            changes.add(new Delta(null, null, i + 1, null, lines.get(i)));
        }
    }
}
