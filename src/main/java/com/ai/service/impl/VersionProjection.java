package com.ai.service.impl;

import com.ai.agent.RuntimeManifest;
import com.ai.agent.VersionRecorder.Observation;
import com.ai.diagnostic.SafeSummary;
import com.ai.dto.StoredVersion;
import com.ai.dto.VersionView;
import com.ai.dto.VersionView.Side;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.IOException;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;

/**
 * 每次查询从持久化版本构建白名单投影。读取旧轮次时不访问当前运行配置。
 * @author ai-cs-platform
 */
final class VersionProjection {
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final String UNKNOWN = "UNKNOWN";
    private static final String UNPINNED = "UNPINNED";
    private static final String COMPLETE = "COMPLETE";
    private static final String WORDS = "guard.words";
    private static final String WORD_VERSION = "[0-9]{1,19}";
    private static final String HEX = "[a-f0-9]{64}";
    private final Map<String, Side> sides = new TreeMap<>();
    private final VersionView.Header header;
    private final int count;

    /** 封存时一次生成，不依赖查询时的某一页调用。 */
    static String summarize(List<Observation> rows) {
        Map<String, Set<String>> versions = new TreeMap<>();
        Map<String, Integer> counts = new TreeMap<>();
        Map<String, Integer> first = new TreeMap<>();
        for (var row : rows) {
            evidence(row).forEach((key, value) -> {
                counts.merge(key, 1, Integer::sum);
                first.merge(key, row.callSeq(), Math::min);
                versions.computeIfAbsent(key, ignored -> new TreeSet<>()).add(value);
            });
        }
        return RuntimeManifest.encode(Map.of("versions", versions, "counts", counts,
                "first", first, "total", rows.size()));
    }

    /** @param row 已确认归属的单轮事实。来源缺失、未知格式不可推断为相同。 */
    VersionProjection(StoredVersion row) {
        this(Long.toString(row.turnId()), row.manifest(), row.format(), row.components(), row.coverage(), row.usage());
    }

    /** @param snapshot 直接从快照投影，不借用轮次或运行证据。 */
    VersionProjection(com.ai.dto.VersionCatalog.Definition snapshot) {
        this(null, snapshot.manifest(), snapshot.format(), snapshot.components(), null, null);
    }

    /** 两种入口共用格式识别与元数据白名单。 */
    private VersionProjection(String turn, String manifest, String format, String components,
                              String state, String observations) {
        boolean known = RuntimeManifest.FORMAT.equals(format) || RuntimeManifest.LEGACY.equals(format);
        String coverage = known && COMPLETE.equals(state) && observations != null
                ? COMPLETE : known ? "PARTIAL" : UNKNOWN;
        header = new VersionView.Header(turn, hex(manifest), coverage, known ? format : UNKNOWN);
        var usage = parse(known ? observations : null);
        count = usage.path("total").asInt();
        if (!known) {
            return;
        }
        for (var c : parse(components)) {
            String key = c.path("key").asText();
            if (validKey(key)) {
                String source = label(c.path("source").asText());
                String revision = c.path("revision").asText(null);
                if (revision != null && !revision.matches("[a-f0-9]{40}|[a-f0-9]{64}")) {
                    revision = SafeSummary.identifier(revision);
                }
                sides.put(key, side(usage, key, hex(c.path("digest").asText()), source, revision));
            }
        }
        usage.path("versions").fieldNames().forEachRemaining(key -> {
            if (validKey(key)) {
                sides.computeIfAbsent(key, k -> side(usage, k, null, "OBSERVED", null));
            }
        });
    }

    /** 合并静态清单与动态观察值，只有受控数字和摘要可见。 */
    private static Side side(JsonNode usage, String key, String digest, String source, String revision) {
        var values = new TreeSet<String>();
        usage.path("versions").path(key).forEach(item -> values.add(safeValue(key, item.asText())));
        return new Side(digest, source, revision, List.copyOf(values), usage.path("counts").path(key).asInt(),
                usage.path("first").has(key) ? usage.path("first").path(key).asInt() : null);
    }

    /** @return 两侧同类型配置的差异与执行差异，不按节点序号比较。 */
    VersionView.Difference diff(String key, VersionProjection baseline) {
        Side right = sides.get(key);
        Side left = baseline == null ? null : baseline.sides.get(key);
        boolean comparable = baseline != null && !UNKNOWN.equals(header.format())
                && header.format().equals(baseline.header.format());
        String config = comparable ? configuration(left, right) : UNKNOWN;
        boolean complete = comparable && COMPLETE.equals(header.coverage())
                && COMPLETE.equals(baseline.header.coverage());
        String execution = path(left, right, complete, baseline == null);
        return new VersionView.Difference(key, left, right, config, execution);
    }

    /** 静态组件以清单为准。只有观察值的动态来源不判断装配增删。 */
    private static String configuration(Side left, Side right) {
        if (left == null || right == null) {
            Side present = left == null ? right : left;
            if (present.digest() == null) {
                return UNKNOWN;
            }
            return left == null ? "ADDED" : "REMOVED";
        }
        if (left.digest() == null || right.digest() == null) {
            return UNKNOWN;
        }
        return left.digest().equals(right.digest()) ? "SAME" : "CHANGED";
    }

    /** 没有实际调用不能标为已使用，缺失和未知外部版本不参与相等判断。 */
    private String path(Side left, Side right, boolean complete, boolean single) {
        if (drift(left) || drift(right)) {
            return "DRIFT";
        }
        boolean a = left != null && left.count() > 0;
        boolean b = right != null && right.count() > 0;
        if (single) {
            return b ? "USED" : COMPLETE.equals(header.coverage()) ? "NOT_USED" : UNKNOWN;
        }
        if (!complete) {
            return UNKNOWN;
        }
        if (!a || !b) {
            return a == b ? "NOT_USED" : "PATH_CHANGED";
        }
        if (!known(left) || !known(right)) {
            return UNKNOWN;
        }
        return left.observed().equals(right.observed()) ? "SAME" : "CHANGED";
    }

    /** 仅同一组件有多个可证版本时，报告轮内漂移。 */
    private static boolean drift(Side side) {
        return side != null && known(side) && side.observed().size() > 1;
    }

    /** @return 可比较的非空版本集合。 */
    private static boolean known(Side side) {
        return !side.observed().isEmpty() && !side.observed().contains(UNKNOWN) && !side.observed().contains(UNPINNED);
    }

    /** @return 结构化调用投影，避免将存储中的任意 JSON 直接返回。 */
    static VersionView.Call call(Observation row) {
        return new VersionView.Call(row.callSeq(), row.attempt(), label(row.stage()), SafeSummary.branch(row.branch()),
                row.traceSeq(), label(row.outcome()), evidence(row));
    }

    /** 按字段验证历史数据，拒绝自由文本。 */
    private static Map<String, String> evidence(Observation row) {
        Map<String, String> output = new TreeMap<>();
        parse(row.evidence()).fields().forEachRemaining(item -> {
            if (validKey(item.getKey())) {
                output.put(item.getKey(), safeValue(item.getKey(), item.getValue().asText()));
            }
        });
        return output;
    }

    static boolean validKey(String key) {
        return key.matches("(build|prompt|model|memory|routing|tool|guard|rag|knowledge|context)[.][a-zA-Z0-9._:-]+")
                && SafeSummary.identifier(key) != null;
    }

    private static String safeValue(String key, String value) {
        if (WORDS.equals(key) && value.matches(WORD_VERSION)) {
            return value;
        }
        return UNPINNED.equals(value) || hex(value) != null ? value : UNKNOWN;
    }

    private static String label(String value) {
        return value != null && value.matches("[A-Z_]{1,32}") ? value : UNKNOWN;
    }

    private static String hex(String raw) {
        return raw != null && raw.matches(HEX) ? raw : null;
    }

    /** 数据库异常只提供受控错误，不将原始载荷带到异常文本。 */
    private static JsonNode parse(String raw) {
        try {
            return raw == null ? JSON.createObjectNode() : JSON.readTree(raw);
        } catch (IOException invalid) {
            throw new IllegalStateException("版本结构异常");
        }
    }

    VersionView.Header header() {
        return header;
    }

    Set<String> keys() {
        return sides.keySet();
    }

    int callCount() {
        return count;
    }
}
