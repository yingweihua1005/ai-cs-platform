package com.ai.service.impl;

import com.ai.agent.RuntimeManifest;
import com.ai.agent.VersionRecorder;
import com.ai.common.BizException;
import com.ai.common.ErrorCode;
import com.ai.common.TenantContext;
import com.ai.diagnostic.TurnTrace;
import com.ai.dto.StoredVersion;
import com.ai.dto.VersionView;
import com.ai.entity.VersionBinding;
import com.ai.repository.RuntimeVersionRepository;
import com.ai.service.DiagnosticQueryService;
import com.ai.service.RuntimeVersionService;
import io.micrometer.core.instrument.MeterRegistry;
import java.util.List;
import java.util.TreeSet;
import java.util.UUID;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

/**
 * 绑定与封存各用独立短事务，业务执行线程在 finally 关闭。版本写入失败不改变已受理问答。
 * 读取依赖真实租户与管理配额，任何校验失败均不返回另一侧。
 * @author ai-cs-platform
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class RuntimeVersionServiceImpl implements RuntimeVersionService {
    private static final int PAGE_LIMIT = 100;
    private final RuntimeVersionRepository repository;
    private final DiagnosticQueryService access;
    private final MeterRegistry metrics;
    private final com.ai.config.RuntimeVersionSettings settings;

    /** 只有成功取得执行权的工作线程可以绑定。旧执行模式缺少诊断代次时独立生成。 */
    @Override
    public TurnTrace.Scope begin(long turn, RuntimeManifest manifest, RuntimeManifest ordinary) {
        if (manifest == null) {
            return null;
        }
        try {
            var current = TurnTrace.current();
            String execution = current.trace() == null ? UUID.randomUUID().toString() : current.trace().generation();
            var row = repository.begin(TenantContext.currentTenantId(), turn, execution, manifest,
                    ordinary == null ? null : ordinary.id());
            var recorder = new VersionRecorder(manifest);
            var scope = current.withVersions(recorder);
            return () -> {
                try {
                    seal(row, recorder);
                } finally {
                    scope.close();
                }
            };
        } catch (RuntimeException failure) {
            report(turn, "bind", failure);
            return null;
        }
    }

    /** 失败时保留已提交的 PARTIAL，不将缺报解释为未调用。 */
    private void seal(VersionBinding binding, VersionRecorder recorder) {
        try {
            var rows = recorder.seal();
            boolean partial = rows.isEmpty() || rows.stream().anyMatch(row -> "UNKNOWN".equals(row.outcome()));
            String state = partial ? "PARTIAL" : "COMPLETE";
            repository.seal(binding, state, VersionProjection.summarize(rows), rows, recorder.dictionaries());
            metrics.counter("aics.versions.capture", "state", state).increment();
        } catch (RuntimeException failure) {
            report(binding.getTurnId(), "seal", failure);
        }
    }

    /** 不记录异常报文或 SQL，统计维度为有限阶段。 */
    private void report(long turn, String stage, RuntimeException failure) {
        metrics.counter("aics.versions.failure", "stage", stage).increment();
        log.warn("版本登记未确认 turnId={} stage={} type={}", turn, stage, failure.getClass().getSimpleName());
    }

    /** 先校验页码，再在同一权限域内读取两侧。 */
    @Override
    public VersionView read(long turn, Long against, int page, int size) {
        return access.versionRead(turn, against, false, caller -> {
            if (page < 1 || size < 1 || size > PAGE_LIMIT || (long) page * size > Integer.MAX_VALUE) {
                throw new BizException(ErrorCode.INVALID_ARGUMENT);
            }
            long tenant = caller.getTenantId();
            StoredVersion right = repository.find(tenant, turn);
            StoredVersion left = against == null ? null : repository.find(tenant, against);
            boolean hidden = against != null && left == null;
            if (right == null || hidden) {
                throw new BizException(ErrorCode.NOT_FOUND);
            }
            return compare(tenant, right, left, page, size, settings.authorized(caller));
        });
    }

    /** 两条记录均验证后才访问组件表。正文授权独立于临时模型消息调试。 */
    @Override
    public com.ai.dto.ComponentView content(long turn, Long against, String key) {
        return access.versionRead(turn, against, true, caller -> {
            if (!settings.authorized(caller)) {
                throw new BizException(ErrorCode.FORBIDDEN);
            }
            long tenant = caller.getTenantId();
            var current = visible(tenant, turn);
            var baseline = against == null ? null : visible(tenant, against);
            boolean inBaseline = baseline != null && baseline.keys().contains(key);
            if (!current.keys().contains(key) && !inBaseline) {
                throw new BizException(ErrorCode.NOT_FOUND);
            }
            return new ComponentDiff(key, digest -> repository.content(tenant, key, digest))
                    .compare(baseline, current);
        });
    }

    /** @return 已验证归属的历史清单。 */
    private VersionProjection visible(long tenant, long turn) {
        StoredVersion row = repository.find(tenant, turn);
        if (row == null) {
            throw new BizException(ErrorCode.NOT_FOUND);
        }
        return new VersionProjection(row);
    }

    /** 按两侧逻辑键并集分页。比较组件与单轮执行列表各用独立的总数。 */
    private VersionView compare(long tenant, StoredVersion right, StoredVersion left, int page, int size,
                                boolean readable) {
        var current = new VersionProjection(right);
        var baseline = left == null ? null : new VersionProjection(left);
        var keys = new TreeSet<>(current.keys());
        if (baseline != null) {
            keys.addAll(baseline.keys());
        }
        var differences = repository.keys(RuntimeManifest.encode(keys), page, size).stream()
                .map(key -> current.diff(key, baseline)).toList();
        List<VersionView.Call> calls = right.bindingId() == null || current.callCount() == 0 ? List.of()
                : repository.calls(tenant, right.bindingId(), page, size).stream().map(VersionProjection::call).toList();
        return new VersionView(current.header(), baseline == null ? null : baseline.header(),
                differences, calls, page, size, keys.size(), current.callCount(), readable);
    }
}
