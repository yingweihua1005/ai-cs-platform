package com.ai.agent.intent;

import com.ai.config.AiCsProperties;
import com.ai.entity.Turn;
import com.ai.repository.TurnRepository;
import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

/**
 * 会话上下文订单号兜底解析器（R3 intent-routing 2.3，design §4.3）。
 *
 * <p>解决的问题（旧平台 {@code OrderNoResolver} 同源）：用户第 1 轮给出订单号查过订单，
 * 第 2 轮问「物流到哪了」时当前句无号——若不兜底，Agent 会拿空号去调 get_order，
 * 产生一次必然失败的出向调用和一个假故障节点。
 *
 * <p>边界（「不得自行假定」红线）：只沿用<b>用户在本会话里真实说过</b>的订单号，
 * 不猜测、不枚举、不查「最近一笔订单」。查询失败一律降级为「无上下文号」，不阻断主链路。
 *
 * <p>多实例：每轮现场查 turn 表（存储在 DB），无 JVM 缓存——实例 A 给号、
 * 实例 B 短句兜底天然可见（design §9 双实例 E2E 判据的载体）。
 *
 * <p>分层归属：intent 包纯逻辑类不得依赖 repository（ArchUnit 门禁同 guard 包口径），
 * 上下文读取放 service 层——本类在 service 层组装事实，意图包只消费结果。
 * @author ai-cs-platform
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class SlotResolver {

    /** 轮次 repository（现场查询，无缓存）。 */
    private final TurnRepository turnRepository;

    /** 平台配置（回看窗口与订单号正则）。 */
    private final AiCsProperties properties;

    /**
     * 会话上文订单号兜底：从 turn 表读最近 N 轮用户消息，正则提取第一个订单号。
     *
     * <p>只看用户消息（{@code user_message} 列），不看 assistant 答复——答复里的
     * 订单号是系统查出来的事实，用户未确认过；只有用户亲口说的号才可作槽位。
     *
     * <p>查询排除当前轮自身：当前轮已在调用方先做过当前句正则提取（IntentRouter.classify），
     * 此处只为「当前句无号」的轮次兜底。
     *
     * @param sessionId     会话 ID
     * @param currentTurnId 当前轮次 ID（排除自身，防重复读到本轮消息）
     * @return 上文最近一次用户给出的订单号；无则 null
     */
    public String resolveContextOrderNo(long sessionId, long currentTurnId) {
        int window = properties.getAgent().getIntent().getContextOrderWindow() == null
                ? 5 : properties.getAgent().getIntent().getContextOrderWindow();
        if (window <= 0) {
            // 窗口 0 = 显式关闭上下文兜底（可配关闭口）
            return null;
        }
        try {
            Pattern pattern = Pattern.compile(
                    properties.getAgent().getIntent().getOrderNoPattern());
            // 倒序取 window + 1 条（多取一条用于剔除当前轮），命中的第一个号即最近一次
            List<Turn> recent = turnRepository.list(new LambdaQueryWrapper<Turn>()
                    .eq(Turn::getSessionId, sessionId)
                    .orderByDesc(Turn::getId)
                    .last("LIMIT " + (window + 1)));
            for (Turn turn : recent) {
                // 排除当前轮自身（其消息已走当前句提取路径，重复出现无意义）
                if (turn.getId() != null && turn.getId() == currentTurnId) {
                    continue;
                }
                String message = turn.getUserMessage();
                if (message == null || message.isBlank()) {
                    continue;
                }
                Matcher matcher = pattern.matcher(message);
                if (matcher.find()) {
                    return matcher.group();
                }
            }
            return null;
        } catch (Exception e) {
            // 降级（design §8）：读取失败视为无上下文号，走澄清链路，绝不阻断主链路
            log.warn("上下文订单号回查失败，视为无上下文号：sessionId={} err={}",
                    sessionId, e.getClass().getSimpleName());
            return null;
        }
    }

    /**
     * 组装会话近况摘要（小模型上下文补判的提示词素材）。
     *
     * <p>取最近 N 轮用户消息（与上下文订单号同窗口口径），时间正序、每轮截断 200 字、
     * 行首加序号——补判模型读「近况 + 当前句」判定当前句在问哪类业务。
     * 查询失败返回空串（补判侧降级为无近况判定，不阻断）。
     *
     * @param sessionId     当前会话 ID
     * @param currentTurnId 当前轮次 ID（排除自身）
     * @return 近况摘要（多行文本）；无历史或失败返回空串
     */
    public String recentUserMessagesSummary(long sessionId, long currentTurnId) {
        int window = properties.getAgent().getIntent().getContextOrderWindow() == null
                ? 5 : properties.getAgent().getIntent().getContextOrderWindow();
        if (window <= 0) {
            return "";
        }
        try {
            // 倒序取 window + 1 条（多取一条用于剔除当前轮），再反转为时间正序
            List<Turn> recent = turnRepository.list(new LambdaQueryWrapper<Turn>()
                    .eq(Turn::getSessionId, sessionId)
                    .orderByDesc(Turn::getId)
                    .last("LIMIT " + (window + 1)));
            List<String> lines = new java.util.ArrayList<>();
            for (Turn turn : recent) {
                // 排除当前轮自身（其消息是判定对象，不是证据）
                if (turn.getId() != null && turn.getId() == currentTurnId) {
                    continue;
                }
                String message = turn.getUserMessage();
                if (message == null || message.isBlank()) {
                    continue;
                }
                String trimmed = message.strip();
                if (trimmed.length() > 200) {
                    trimmed = trimmed.substring(0, 200) + "…";
                }
                lines.add(trimmed);
                if (lines.size() >= window) {
                    break;
                }
            }
            java.util.Collections.reverse(lines);
            return String.join("\n", lines);
        } catch (Exception e) {
            // 降级：近况查询失败不阻断补判（退化为无近况模式，模型仅凭当前句判定）
            log.warn("补判近况摘要查询失败，退化为无近况：sessionId={} err={}",
                    sessionId, e.getClass().getSimpleName());
            return "";
        }
    }
}
