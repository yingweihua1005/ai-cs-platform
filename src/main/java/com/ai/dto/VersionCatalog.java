package com.ai.dto;

import java.util.List;

/**
 * 版本中心不可变投影。编号按字符串传输，静态比较与运行证据分开，列表绝不加载组件正文。
 * @author ai-cs-platform
 */
public final class VersionCatalog {
    private VersionCatalog() { }

    /** 已授权的查询结果。PageHelper 的内部状态不传给接口调用方。 */
    public record Page<T>(List<T> items, long total, int page, int size) { }

    /** 一个可见快照的实际执行汇总，时间取自绑定。 */
    public record Snapshot(String id, String manifest, String format, long runs, long complete,
                           String firstRun, String lastRun, int componentCount) { }

    /** 同一逻辑组件的内容修订与引用它的不同装配数。 */
    public record Revision(String key, String digest, String sampleId, long snapshots, String registered) { }

    /** 使用次数只根据轮次观察值统计，缺失时为 null。 */
    public record Run(String turnId, String started, String status, String coverage, Integer uses) { }

    /** 持久化内部查询行，组件集合必须通过 VersionProjection 白名单重建。 */
    public record Definition(String manifest, String format, String components) { }

    /** 仅展示静态引用，不能把未查运行数据误解为调用次数为零。 */
    public record Reference(String digest, String source, String revision) {
        /** @return 历史元数据，缺少对应组件的一侧保持为空。 */
        public static Reference from(VersionView.Side side) {
            return side == null ? null : new Reference(side.digest(), side.source(), side.revision());
        }
    }

    /** 静态版本差异不包含任何假想的运行路径。 */
    public record Entry(String key, Reference left, Reference right, String configuration) { }

    /** 单快照或双快照的元数据，正文需单独申请。 */
    public record Detail(String id, String manifest, String format, String against, String baselineManifest,
                         Page<Entry> entries, boolean contentReadable, boolean evaluationReadable) { }
}
