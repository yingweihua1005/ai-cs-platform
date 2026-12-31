package com.ai.repository;

import com.ai.config.AiCsProperties.Evaluation;
import com.ai.entity.EvalTrial;
import com.ai.mapper.EvalTrialMapper;
import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import org.springframework.stereotype.Repository;

/**
 * 按租户、授权主体与目标限制评测读取。
 * @author ai-cs-platform
 */
@Repository
public class EvalTrialRepository extends BaseRepository<EvalTrial> {
    private static final int MAX_FAILURES = 3;

    /** 绑定试次数据映射器。 */
    public EvalTrialRepository(EvalTrialMapper mapper) {
        super(mapper);
    }

    /** 当前身份是否具备有效评测权限。 */
    public boolean active(Evaluation config) {
        return ((EvalTrialMapper) getBaseMapper()).active(config) == 1;
    }

    /** 业务终态登记与轮次写入在同一事务内。 */
    public void terminal(long tenant, long turn, String status) {
        if (((EvalTrialMapper) getBaseMapper()).terminal(tenant, turn, status) != 1) {
            throw new IllegalStateException("评测终态登记失败");
        }
    }

    /** 到期后重复清理不产生新副作用。 */
    public void purge(long tenant) {
        ((EvalTrialMapper) getBaseMapper()).purge(tenant);
    }

    /** 仅在短事务中扫描本授权下的原始事实，持锁期间不调用任何外部服务。 */
    public java.util.List<EvalTrial> pending(Evaluation config) {
        return list(Wrappers.<EvalTrial>lambdaQuery()
                .eq(EvalTrial::getTenantId, config.getTenantId())
                .eq(EvalTrial::getUserId, Long.toString(config.getAccountId()))
                .eq(EvalTrial::getProjectKey, config.getProjectKey())
                .eq(EvalTrial::getTargetKey, config.getTargetKey())
                .eq(EvalTrial::getPrincipalRef, config.getPrincipalRef())
                .eq(EvalTrial::getGrantVersion, config.getGrantVersion())
                .eq(EvalTrial::getKeyId, config.getKeyId())
                .isNull(EvalTrial::getProof)
                .apply("next_seal_at <= UTC_TIMESTAMP(3) AND expires_at > UTC_TIMESTAMP(3)")
                .orderByAsc(EvalTrial::getNextSealAt, EvalTrial::getId)
                .last("LIMIT 50 FOR UPDATE SKIP LOCKED"));
    }

    /** 领取和写回共用行锁，失败次数随提交持久化，过期数据不重新签发。 */
    public void seal(EvalTrial trial, String proof) {
        int failures = trial.getSealAttempts() + (proof == null ? 1 : 0);
        var update = Wrappers.<EvalTrial>lambdaUpdate()
                .eq(EvalTrial::getId, trial.getId()).isNull(EvalTrial::getProof)
                .apply("expires_at > UTC_TIMESTAMP(3)")
                .set(EvalTrial::getProof, proof).set(EvalTrial::getSealAttempts, failures);
        if (proof != null) {
            update.set(EvalTrial::getReceiptRaw, trial.getReceiptRaw()).set(EvalTrial::getTerminalFacts, null);
        }
        if (proof == null && failures < MAX_FAILURES) {
            update.setSql("next_seal_at=TIMESTAMPADD(SECOND,2,UTC_TIMESTAMP(3))");
        } else {
            update.set(EvalTrial::getNextSealAt, null);
        }
        update(update);
    }

    /** 两个编号均存在时必须命中同一条绑定。 */
    public EvalTrial find(Evaluation config, String trial, Long turn) {
        if (trial == null && turn == null) {
            throw new IllegalArgumentException("缺少试次标识");
        }
        return getOne(Wrappers.<EvalTrial>lambdaQuery()
                .eq(EvalTrial::getTenantId, config.getTenantId())
                .eq(EvalTrial::getUserId, Long.toString(config.getAccountId()))
                .eq(EvalTrial::getProjectKey, config.getProjectKey())
                .eq(EvalTrial::getTargetKey, config.getTargetKey())
                .eq(EvalTrial::getPrincipalRef, config.getPrincipalRef())
                .eq(EvalTrial::getGrantVersion, config.getGrantVersion())
                .eq(trial != null, EvalTrial::getTrialId, trial)
                .eq(turn != null, EvalTrial::getTurnId, turn));
    }
}
