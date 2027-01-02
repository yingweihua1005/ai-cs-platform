package com.ai.service.impl;

import com.ai.common.TenantContext;
import com.ai.config.RuntimeVersionSettings;
import com.ai.dto.VersionEvaluation.Score;
import java.util.Set;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

/** 只核对权限、计分分母和比较规则，外部工作台、数据库与原件另做真实联调。 */
class VersionEvaluationTest {

    /** AT-RV-22。两个权限不能相互替代，同一账号号换租户后无效。 */
    @Test
    void atRv22SeparatePermission() {
        var config = new RuntimeVersionSettings();
        var principal = new TenantContext.Identity(1L, "12");
        config.setReaders(Set.of("1:12"));
        assertTrue(config.authorized(principal));
        assertFalse(config.evaluationsAllowed(principal));
        config.setReaders(Set.of());
        config.setEvaluationReaders(Set.of("1:12"));
        assertTrue(config.evaluationsAllowed(principal));
        assertFalse(config.authorized(principal));
        assertFalse(config.evaluationsAllowed(new TenantContext.Identity(2L, "12")));
    }

    /** AT-RV-22。未接入时只查本地批次，连接配置不完整不能启用。 */
    @Test
    void atRv22NoPartialConfiguration() {
        var settings = new RuntimeVersionSettings();
        assertTrue(settings.isReportConfigurationValid());
        settings.setReportPort(8091);
        assertFalse(settings.isReportConfigurationValid());
        settings.setReportUser("auditor");
        assertFalse(settings.isReportConfigurationValid());
    }

    /** AT-RV-23。未知和错误不参与首判分母，无可评分样本时禁止给出差值。 */
    @Test
    void atRv23DenominatorAndUnscored() {
        var mixed = new Score(null, 3, 1, 2, 1);
        assertEquals(4, mixed.graded());
        assertFalse(mixed.complete());
        var none = new Score(null, 0, 0, 1, 0);
        assertEquals(0, none.graded());
        assertNull(EvaluationReportVerifier.compare(none, null, false).difference());
        assertNull(EvaluationReportVerifier.compare(mixed, none, true).difference());
    }

    /** AT-RV-24。对照组在左，排查组在右。判分条件不同不得给出变化结论。 */
    @Test
    void atRv24PercentagePointDirection() {
        var old = new Score(null, 3, 1, 0, 0);
        var current = new Score(null, 2, 2, 0, 0);
        var change = EvaluationReportVerifier.compare(current, old, true);
        assertEquals(-25.0, change.difference());
        assertEquals(25.0, EvaluationReportVerifier.compare(old, current, true).difference());
        assertEquals("DIFFERENT_CRITERIA", EvaluationReportVerifier.compare(old, current, false).comparison());
        assertNull(EvaluationReportVerifier.compare(old, current, false).difference());
        assertNull(EvaluationReportVerifier.compare(old, new Score(null, 4, 0, 1, 0), true).difference());
    }
}
