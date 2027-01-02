package com.ai.service.impl;

import com.ai.common.BizException;
import com.ai.common.ErrorCode;
import com.ai.common.TenantContext;
import com.ai.config.AiCsProperties;
import com.ai.config.AiCsProperties.Evaluation;
import com.ai.config.RuntimeVersionSettings;
import com.ai.dto.VersionEvaluation.Batch;
import com.ai.dto.VersionEvaluation.History;
import com.ai.dto.VersionEvaluation.Report;
import com.ai.repository.RuntimeVersionRepository;
import com.ai.service.DiagnosticQueryService;
import com.ai.service.VersionEvaluationService;
import java.util.UUID;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;

/**
 * 普通快照只作为配套装配的入口，跨通道授权独立复核。请求间不共享成绩与授权。
 * 不切换 TenantContext，不将外部请求放进数据库事务。
 * @author ai-cs-platform
 */
@Service
@RequiredArgsConstructor
public class VersionEvaluationServiceImpl implements VersionEvaluationService {
    /** 串行逐页验签，避免大批原件同时驻留。 */
    private static final int PROOF_PAGE = 32;
    private static final int MAX_PAGE_SIZE = 100;
    private final DiagnosticQueryService access;
    private final RuntimeVersionSettings settings;
    private final AiCsProperties properties;
    private final RuntimeVersionRepository repository;
    private final EvaluationReportClient client;

    /** @return 服务端固定目标。普通版本查看权限和正文权限均不能替代本项授权。 */
    private Evaluation authorize(TenantContext.Identity caller) {
        Evaluation scope = properties.getEvaluation();
        if (!scope.isEnabled() || !settings.evaluationsAllowed(caller) || !repository.evaluationGrant(scope)) {
            throw new BizException(ErrorCode.FORBIDDEN);
        }
        return scope;
    }

    /** @return 仅接受本租户可见快照，外部不能按摘要试探是否已有评测。 */
    private String manifest(long tenant, long id) {
        var version = repository.definition(tenant, id);
        if (version == null) {
            throw new BizException(ErrorCode.NOT_FOUND);
        }
        return version.manifest();
    }

    /** 查询时只做本地聚合，工作台下线仍可区分尚未封存与原件已经失效。 */
    @Override
    public History history(long id, int page, int size) {
        return access.evaluationRead(id, null, caller -> {
            var scope = authorize(caller);
            if (page < 1 || size < 1 || size > MAX_PAGE_SIZE || (long) page * size > Integer.MAX_VALUE) {
                throw new BizException(ErrorCode.INVALID_ARGUMENT);
            }
            String paired = manifest(caller.getTenantId(), id);
            return new History(repository.evaluations(scope, paired, null, page, size), settings.getReportPort() != null);
        });
    }

    /** @return 仅按已校验的配套绑定查批次，未绑定与越权同为不存在。 */
    private Batch batch(Evaluation scope, String paired, UUID run) {
        var rows = repository.evaluations(scope, paired, run.toString(), 1, 1).items();
        if (rows.isEmpty()) {
            throw new BizException(ErrorCode.NOT_FOUND);
        }
        return rows.getFirst();
    }

    /** @return 分页核对本地原件。任何一页缺项都不能把已通过的子集当作全批。 */
    private EvaluationReportVerifier verify(Evaluation scope, String paired, Batch batch) {
        if (batch.assemblies() != 1 || batch.complete() != batch.bound() || batch.signed() != batch.bound()) {
            throw new BizException(ErrorCode.EVAL_CONFLICT);
        }
        // 先核对本地原件是否存在，避免无效批次仍然读取外部题答。
        var first = repository.originals(scope, paired, batch.runId(), 1, PROOF_PAGE);
        if (first.size() != Math.min(batch.bound(), PROOF_PAGE)) {
            throw new BizException(ErrorCode.EVAL_CONFLICT);
        }
        var verifier = new EvaluationReportVerifier(scope, batch.runId(),
                client.read(UUID.fromString(batch.runId())), batch.bound());
        first.forEach(verifier::accept);
        for (int page = 2; (long) (page - 1) * PROOF_PAGE < batch.bound(); page++) {
            repository.originals(scope, paired, batch.runId(), page, PROOF_PAGE).forEach(verifier::accept);
        }
        return verifier;
    }

    /** 对照双方先完成范围校验。远端返回后再次复核授权，避免在途撤权仍能读出分数。 */
    @Override
    public Report report(long id, UUID run, Long against, UUID baseline) {
        return access.evaluationRead(id, against, caller -> {
            var scope = authorize(caller);
            if ((against == null) != (baseline == null)) {
                throw new BizException(ErrorCode.INVALID_ARGUMENT);
            }
            long tenant = caller.getTenantId();
            String right = manifest(tenant, id);
            String left = against == null ? null : manifest(tenant, against);
            Batch current = batch(scope, right, run);
            Batch prior = baseline == null ? null : batch(scope, left, baseline);
            var verified = verify(scope, right, current);
            var reference = prior == null ? null : verify(scope, left, prior);
            authorize(caller);
            return verified.report(reference);
        });
    }
}
