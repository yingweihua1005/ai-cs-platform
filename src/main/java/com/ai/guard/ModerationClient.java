package com.ai.guard;

import java.util.List;
import java.util.Map;

/**
 * 外部商用审核 API 的 SPI 接口（守卫增强，design-guard-enhancement.md §6.5）。
 *
 * <p><b>本阶段只定义接口，不实现、不启用</b>：外部审核服务（阿里云内容安全/天御/易盾等）
 * 需要真实 AK/SK 凭证——凭证到位前提供任何实现（包括 NoOp 假实现）都是
 * 「用替身冒充已接通」，违反工程商规；因此 {@code ai.cs.guard.external-moderation.enabled}
 * 默认 false，true 而无实现 bean 时启动失败（StartupConfigValidator fail-fast）。
 *
 * <p><b>接入位置（凭证到位后由实现类生效）</b>：输入快筛之前（第 0.5 层前置）与
 * 输出落库之前——外部审核是叠层防护的第一层（商用产品共同形态，design §2），
 * 与内部「规则/词库 → 两段复核」串行，不互替。
 *
 * <p><b>失败语义约定（实现类必须遵守）</b>：调用失败抛异常而非返回「未命中」——
 * 输入侧由调用方 fail-closed 拦截，输出侧由调用方放行观测（与内部复核同款取舍），
 * 绝不允许实现类吞异常冒充审核通过。
 *
 * @author ai-cs-platform
 */
public interface ModerationClient {

    /**
     * 对一段文本执行外部审核。
     *
     * @param text 待审核文本（调用方已截断）
     * @return 审核结果（flagged=true 表示命中违规，categories/scores 给出明细）
     * @throws Exception 网络/凭证/配额等任何失败——调用方按侧别决定保守或观测
     */
    ModerationResult check(String text) throws Exception;

    /**
     * 审核结果载体。
     *
     * @param flagged    是否命中违规（true 时 categories 至少一项）
     * @param categories 命中类目（供应商类目名，实现类负责映射说明）
     * @param scores     各类目置信度（可空；key 与 categories 对应）
     * @param raw        供应商原始响应（诊断排障用；实现类负责脱敏凭证字段）
     */
    record ModerationResult(boolean flagged, List<String> categories,
                            Map<String, Double> scores, String raw) {
    }
}
