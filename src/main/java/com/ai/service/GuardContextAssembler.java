package com.ai.service;

import com.ai.config.AiCsProperties;
import com.ai.entity.Turn;
import com.ai.repository.TurnRepository;
import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import java.util.ArrayList;
import java.util.List;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

/**
 * 复核多轮上下文组装器（守卫增强 D-GM-4，design-guard-enhancement.md §6.3）。
 *
 * <p><b>为什么在 service 层</b>：组装需要查 turn 表（repository 访问），而 guard 包
 * 不得依赖 repository（ArchUnit 门禁）——guard 包只收组装好的 DTO（字符串列表）。
 *
 * <p><b>语义</b>：仅 SUSPICIOUS 触发复核时，取当前会话最近 N 轮（默认 3，
 * {@code ai.cs.guard.review-context-turns} 可配）的「用户消息摘要（每轮截断 200 字）」
 * 拼进复核上下文。目的：让「第一轮立人设、第二轮兑现」的渐进攻击在第二轮就被判 ATTACK。
 *
 * <p><b>只读、无状态、不落库</b>：每次复核现场查 turn 表，不建进程内缓存——
 * 组装是纯函数，多实例语义不变（design §8）。
 *
 * <p><b>降级</b>（design §9）：查询失败降级为单轮复核（上下文留空）+ 诊断标记——
 * 复核仍在，只是证据变少。
 *
 * @author ai-cs-platform
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class GuardContextAssembler {

    /** 每轮摘要的最大长度（design §6.3 拍板值）：上下文是证据补充，不是全文重放。 */
    private static final int PER_TURN_TRUNCATE = 200;

    /** 轮次 repository（现场查询，无缓存）。 */
    private final TurnRepository turnRepository;

    /** 平台配置（窗口轮数）。 */
    private final AiCsProperties properties;

    /**
     * 组装当前会话最近 N 轮用户消息摘要（供复核模型看前情）。
     *
     * <p>按轮次 id 倒序取 N+1 条（当前轮是最新一条，排除），再正序排列输出——
     * 上下文按对话时间顺序呈现，模型读起来是自然叙事。
     *
     * @param sessionId     当前会话 ID
     * @param currentTurnId 当前轮次 ID（排除自身——判定文本已经在复核请求里，不能重复出现）
     * @return 上下文摘要列表（时间正序，最多 N 条）；查询失败返回空表（降级单轮复核）
     */
    public List<String> assemble(long sessionId, long currentTurnId) {
        int maxTurns = properties.getGuard().getReviewContextTurns() == null
                ? 3 : properties.getGuard().getReviewContextTurns();
        // 窗口为 0 = 显式关闭多轮上下文（D-GM-4 的可配关闭口）
        if (maxTurns <= 0) {
            return List.of();
        }
        try {
            // 倒序取 maxTurns + 1 条：多取一条是为了剔除当前轮（当前轮即最新一条）
            List<Turn> recent = turnRepository.list(new LambdaQueryWrapper<Turn>()
                    .eq(Turn::getSessionId, sessionId)
                    .orderByDesc(Turn::getId)
                    .last("LIMIT " + (maxTurns + 1)));
            List<String> context = new ArrayList<>();
            for (Turn turn : recent) {
                // 排除当前轮自身（其文本就是待判定的输入，重复出现只会浪费 token 并误导模型）
                if (turn.getId() != null && turn.getId() == currentTurnId) {
                    continue;
                }
                String message = turn.getUserMessage();
                if (message == null || message.isBlank()) {
                    continue;
                }
                // 每轮截断 200 字：上下文是证据补充，不是全文重放（design §6.3 拍板值）
                String trimmed = message.strip();
                if (trimmed.length() > PER_TURN_TRUNCATE) {
                    trimmed = trimmed.substring(0, PER_TURN_TRUNCATE) + "…";
                }
                context.add(trimmed);
                if (context.size() >= maxTurns) {
                    break;
                }
            }
            // 正序输出（倒序查询 → 反转 = 对话时间顺序）
            java.util.Collections.reverse(context);
            return context;
        } catch (Exception e) {
            // 降级：上下文查询失败不阻断复核，退回单轮判定（复核仍在，只是证据变少）
            log.warn("复核上下文查询失败，降级为单轮复核：sessionId={} err={}",
                    sessionId, e.getClass().getSimpleName());
            return List.of();
        }
    }
}
