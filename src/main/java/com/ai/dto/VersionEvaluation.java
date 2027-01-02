package com.ai.dto;

import com.ai.dto.VersionCatalog.Page;

/**
 * 仅向获授权的版本中心提供批次汇总，禁止转发工作台的题答、试次和认证材料。
 * @author ai-cs-platform
 */
public final class VersionEvaluation {
    private VersionEvaluation() { }

    /** 绑定来源是本地执行，signed 只说明有未过期的签名材料，仍须核验。 */
    public record Batch(String runId, String started, long bound, long assemblies, long complete, long signed) { }

    /** 连接未配置时仍展示实际执行批次。 */
    public record History(Page<Batch> batches, boolean connected) { }

    /** 仅保留试次首判汇总，unknown 与 errors 均不进入通过率分母。 */
    public record Score(String runId, int passed, int failed, int unknown, int errors) {
        /** @return 有明确结论的试次数。 */
        public int graded() {
            return passed + failed;
        }

        /** @return 同口径比较还需要每个试次均有判分。 */
        public boolean complete() {
            return graded() > 0 && unknown == 0 && errors == 0;
        }
    }

    /** difference 为排查侧减对照侧的百分点，单侧或不可比时为空。 */
    public record Report(Score current, Score baseline, String comparison, Double difference) { }
}
