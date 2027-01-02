package com.ai.repository;

import com.ai.agent.RuntimeManifest;
import com.ai.agent.VersionRecorder.Observation;
import com.ai.entity.VersionBinding;
import com.ai.dto.VersionCatalog;
import com.ai.dto.VersionEvaluation;
import com.ai.config.AiCsProperties.Evaluation;
import com.ai.entity.EvalTrial;
import com.ai.mapper.RuntimeVersionMapper;
import com.github.pagehelper.PageHelper;
import java.util.List;
import java.util.function.Supplier;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

/**
 * 合并组件、快照和绑定的登记事务。模型和远端工具均在事务外执行。
 * @author ai-cs-platform
 */
@Repository
public class RuntimeVersionRepository extends BaseRepository<VersionBinding> {
    private static final String EVALUATION = "EVALUATION";
    private static final int CHUNK = 64;
    private final RuntimeVersionMapper mapper;

    /** @param mapper 显式租户查询与单表 CRUD 共用的 mapper */
    public RuntimeVersionRepository(RuntimeVersionMapper mapper) {
        super(mapper);
        this.mapper = mapper;
    }

    /** @return 首次绑定。已存在相同清单时仅查索引，避免热行写锁。 */
    @Transactional(rollbackFor = Exception.class, isolation = Isolation.READ_COMMITTED, timeout = 4)
    public VersionBinding begin(long tenant, long turn, String execution, RuntimeManifest manifest,
                                String pairedManifestId) {
        Long snapshot = mapper.registered(tenant, manifest);
        if (snapshot == null) {
            // 一致排序降低并发注册时交叉持锁概率。未知项只进清单，不伪造内容摘要。
            var components = manifest.components().values().stream().filter(c -> c.digest() != null)
                    .sorted(java.util.Comparator.comparing(RuntimeManifest.Component::key)).toList();
            for (int i = 0; i < components.size(); i += CHUNK) {
                mapper.register(tenant, components.subList(i, Math.min(i + CHUNK, components.size())));
            }
            mapper.snapshot(tenant, manifest, RuntimeManifest.FORMAT);
            snapshot = mapper.registered(tenant, manifest);
        }
        VersionBinding row = new VersionBinding();
        row.setTenantId(tenant);
        row.setTurnId(turn);
        row.setExecutionId(execution);
        row.setSnapshotId(snapshot);
        if (EVALUATION.equals(manifest.channel())) {
            row.setPairedManifestId(pairedManifestId);
        }
        mapper.bind(row);
        return row;
    }

    /** 执行代次和未封存条件同时匹配才可追加，批次之间不提前提交。 */
    @Transactional(rollbackFor = Exception.class, timeout = 4)
    public void seal(VersionBinding binding, String coverage, String usage, List<Observation> rows,
                     List<RuntimeManifest.Component> dictionaries) {
        long tenant = binding.getTenantId();
        long id = binding.getId();
        if (mapper.finish(tenant, id, binding.getExecutionId(), coverage, usage) == 1) {
            for (var dictionary : dictionaries) {
                if (mapper.registeredContent(tenant, dictionary.key(), dictionary.digest()) == 0) {
                    mapper.register(tenant, List.of(dictionary));
                }
            }
            for (int i = 0; i < rows.size(); i += CHUNK) {
                mapper.append(tenant, id, rows.subList(i, Math.min(i + CHUNK, rows.size())));
            }
        }
    }

    /** @return 唯一索引定位的单个组件，不能直接返回给浏览器。 */
    public RuntimeManifest.Component content(long tenant, String key, String digest) {
        return mapper.content(tenant, key, digest);
    }

    /** @return 已验证租户内的普通轮次，旧数据允许没有版本。 */
    public com.ai.dto.StoredVersion find(long tenant, long turn) {
        return mapper.read(tenant, turn);
    }

    /** @return 完整集合的稳定分页，线程池复用时不能遗留 ThreadLocal。 */
    private <T> List<T> page(int page, int size, Supplier<List<T>> query) {
        try {
            PageHelper.startPage(page, size, false);
            return query.get();
        } finally {
            PageHelper.clearPage();
        }
    }

    /** @return 本次比较涉及的全部逻辑键的指定页。 */
    public List<String> keys(String keys, int page, int size) {
        return page(page, size, () -> mapper.keys(keys));
    }

    /** @return 真实调用证据的一页。 */
    public List<Observation> calls(long tenant, long binding, int page, int size) {
        return page(page, size, () -> mapper.calls(tenant, binding));
    }

    /** @return 带总数的有序页，计数异常也清理调用线程。 */
    private <T> VersionCatalog.Page<T> counted(int page, int size, Supplier<List<T>> query) {
        try {
            // 保留原排序让 PageHelper 走子查询计数。避免智能改写 JSON_TABLE 和聚合 SQL，
            // 当前 PageHelper 6.1.0 的智能计数还会调用 JSqlParser 5.4 已移除的方法。
            var pager = PageHelper.startPage(page, size, true).keepOrderBy(true);
            var items = List.copyOf(query.get());
            return new VersionCatalog.Page<>(items, pager.getTotal(), page, size);
        } finally {
            PageHelper.clearPage();
        }
    }

    /** @return 按最近实际运行排序的快照列表，可按组件修订精确筛选。 */
    public VersionCatalog.Page<VersionCatalog.Snapshot> snapshots(long tenant, String key, String digest,
                                                                 int page, int size) {
        return counted(page, size, () -> mapper.snapshots(tenant, key, digest));
    }

    /** @return 普通快照引用的静态组件版本。 */
    public VersionCatalog.Page<VersionCatalog.Revision> revisions(long tenant, String key, int page, int size) {
        return counted(page, size, () -> mapper.revisions(tenant, key));
    }

    /** @return 本租户普通快照，不可见返回空。 */
    public VersionCatalog.Definition definition(long tenant, long id) {
        return mapper.definition(tenant, id);
    }

    /** @return 实际绑定列表。精确匹配整段逻辑键，不把点解析成对象层级。 */
    public VersionCatalog.Page<VersionCatalog.Run> runs(long tenant, long id, String key, boolean used,
                                                       int page, int size) {
        String path = key == null ? null : "$.counts.\"" + key + "\"";
        return counted(page, size, () -> mapper.runs(tenant, id, path, used));
    }

    /** @return 每次查询重新核验，不使用进程内授权缓存。 */
    public boolean evaluationGrant(Evaluation scope) {
        return mapper.evaluationGrant(scope) == 1;
    }

    /** @return 限定授权、配套版本和可选批次后的执行汇总。 */
    public VersionCatalog.Page<VersionEvaluation.Batch> evaluations(Evaluation scope, String manifest, String run,
                                                                   int number, int size) {
        return counted(number, size, () -> mapper.evaluations(scope, manifest, run));
    }

    /** @return 一页有效期内的签名原件，仅供内部核验。 */
    public List<EvalTrial> originals(Evaluation scope, String manifest, String run, int number, int size) {
        return page(number, size, () -> mapper.originals(scope, manifest, run));
    }
}
