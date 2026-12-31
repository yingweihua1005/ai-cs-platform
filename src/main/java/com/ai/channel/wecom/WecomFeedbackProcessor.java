package com.ai.channel.wecom;

import com.ai.common.TenantContext;
import com.ai.entity.ChannelFeedback;
import com.ai.repository.ChannelFeedbackRepository;
import com.fasterxml.jackson.databind.JsonNode;
import java.time.LocalDateTime;
import java.util.Optional;
import lombok.extern.slf4j.Slf4j;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.stereotype.Component;

/**
 * 企微反馈事件处理器（tasks 7.10）：feedback_event 反查 turn_id 落 channel_feedback。
 *
 * <p><b>数据链路</b>（R5 评测的真实数据入口）：回复帧携带 stream.feedback.id
 * （由 {@link WecomStreamPusher} 按 turnId 确定性生成 {@code fb-{turnId}}）→
 * 用户点赞/点踩 → 企微回推 aibot_event_callback(feedback_event) → 本处理器
 * 从 feedback id 解析出 turnId → 落 channel_feedback(tenant_id, turn_id,
 * feedback_id, rating, comment)。
 *
 * <p><b>为什么 feedback id 直接编码 turnId</b>：协议只回传 feedback id，
 * 不回传轮次上下文——id 里不带 turnId 就得在 Redis 建反向映射（id→turnId），
 * 而 id 生成方（推送器）本来就持有 turnId，确定性编码省一次映射读写。
 * id ≤256 字节约束下 {@code fb-{turnId}} 远小于上限。
 *
 * <p><b>事件按 msgid 排重</b>：协议规定事件也按 body.msgid 排重——复用
 * channel_msg_dedup 表（channel=wecom，msg_id=事件 msgid），重复投递不重复落库。
 *
 * <p><b>评分映射</b>：协议 type 1准确/2不准确/3取消 → rating like/dislike/cancel
 * （channel_feedback.rating 是语义化字符串列，与 R5 评测口径对齐）。
 *
 * <p><b>该事件仅支持回复空包</b>（协议约束）：本处理器不产出回复帧。
 *
 * @author ai-cs-platform
 */
@Slf4j
@Component
public class WecomFeedbackProcessor {

    /** 反馈 id 前缀（与 WecomStreamPusher 的生成规则一致）。 */
    static final String FEEDBACK_ID_PREFIX = "fb-";

    private final ChannelFeedbackRepository feedbackRepository;
    private final ChannelMsgDedupCompensator dedupOps;

    /**
     * 构造器：注入反馈仓库与事件去重操作。
     */
    public WecomFeedbackProcessor(ChannelFeedbackRepository feedbackRepository,
                                  ChannelMsgDedupCompensator dedupOps) {
        this.feedbackRepository = feedbackRepository;
        this.dedupOps = dedupOps;
    }

    /**
     * 处理反馈事件帧。
     *
     * <p>前置条件：调用方（入站编排）已设置渠道租户身份（TenantContext）。
     * 全程不抛异常：反馈是旁路数据，失败只记日志——绝不影响连接与主链路。
     *
     * @param frame aibot_event_callback 帧
     */
    public void handle(JsonNode frame) {
        JsonNode body = frame.get("body");
        JsonNode event = body == null ? null : body.path("event");
        // 协议结构：aibot_event_callback 的 event.eventtype == "feedback_event"，
        // 嵌套的 event.feedback_event 才是反馈载荷（research §5）
        JsonNode feedback = event == null ? null
                : "feedback_event".equals(event.path("eventtype").asText(""))
                        ? event.path("feedback_event") : null;
        if (feedback == null || feedback.isMissingNode() || feedback.isNull()) {
            log.warn("反馈事件缺 feedback_event 载荷或 eventtype 不符，丢弃：{}",
                    frame.path("headers").path("req_id").asText("?"));
            return;
        }
        String feedbackId = feedback.path("id").asText(null);
        String eventMsgId = body.path("msgid").asText(null);
        int type = feedback.path("type").asInt(0);
        if (feedbackId == null || eventMsgId == null) {
            log.warn("反馈事件缺 id/msgid，丢弃");
            return;
        }

        // 事件 msgid 排重：重复投递不重复落库（复用渠道去重表）
        if (!dedupOps.tryRecord(eventMsgId)) {
            log.info("重复反馈事件 msgid，丢弃：msgid={} feedbackId={}", eventMsgId, feedbackId);
            return;
        }

        // 从 feedback id 解析 turnId：fb-{turnId}（推送器确定性编码）
        Long turnId = parseTurnId(feedbackId);
        if (turnId == null) {
            log.warn("feedback id 无法解析 turnId（非本系统生成或格式变更）：feedbackId={}", feedbackId);
            return;
        }

        ChannelFeedback row = new ChannelFeedback();
        row.setTurnId(turnId);
        row.setFeedbackId(feedbackId);
        row.setRating(ratingOf(type));
        row.setComment(feedback.path("content").asText(""));
        row.setCreatedAt(LocalDateTime.now());
        row.setUpdatedAt(LocalDateTime.now());
        try {
            feedbackRepository.save(row);
            log.info("企微反馈已落库：turnId={} feedbackId={} rating={} comment={}",
                    turnId, feedbackId, row.getRating(),
                    row.getComment().isEmpty() ? "-" : row.getComment());
        } catch (DataIntegrityViolationException e) {
            // uk(feedback_id) 冲突：同一反馈重复落库（msgid 排重未覆盖的极端时序）——幂等吞掉
            log.info("反馈重复落库（幂等吞掉）：feedbackId={}", feedbackId);
        } catch (Exception e) {
            // 反馈落库失败是旁路故障：记日志不抛（不影响连接）
            log.error("反馈落库失败：feedbackId={} err={}", feedbackId, e.getClass().getSimpleName());
        }
    }

    /**
     * 从 feedback id 解析 turnId。
     *
     * @param feedbackId fb-{turnId}
     * @return turnId；格式不符返回 null
     */
    static Long parseTurnId(String feedbackId) {
        if (feedbackId == null || !feedbackId.startsWith(FEEDBACK_ID_PREFIX)) {
            return null;
        }
        try {
            return Long.parseLong(feedbackId.substring(FEEDBACK_ID_PREFIX.length()));
        } catch (NumberFormatException e) {
            return null;
        }
    }

    /**
     * 协议 type → 评分语义。
     *
     * @param type 1准确 / 2不准确 / 3取消
     * @return like / dislike / cancel / unknown
     */
    static String ratingOf(int type) {
        switch (type) {
            case 1:
                return "like";
            case 2:
                return "dislike";
            case 3:
                return "cancel";
            default:
                return "unknown";
        }
    }

    /**
     * 反馈事件去重操作（复用渠道去重表）。
     */
    @org.springframework.stereotype.Component
    public static class ChannelMsgDedupCompensator {
        private final com.ai.repository.ChannelMsgDedupRepository dedupRepository;

        ChannelMsgDedupCompensator(com.ai.repository.ChannelMsgDedupRepository dedupRepository) {
            this.dedupRepository = dedupRepository;
        }

        /**
         * 记录事件 msgid：插入成功 = 首见；uk 冲突 = 重复投递。
         *
         * @param eventMsgId 事件消息 ID
         * @return true = 首见
         */
        boolean tryRecord(String eventMsgId) {
            com.ai.entity.ChannelMsgDedup dedup = new com.ai.entity.ChannelMsgDedup();
            dedup.setChannel(WecomIdentityService.CHANNEL_WECOM);
            dedup.setMsgId("event-" + eventMsgId);
            dedup.setTurnId(0L);
            dedup.setCreatedAt(LocalDateTime.now());
            dedup.setUpdatedAt(LocalDateTime.now());
            try {
                dedupRepository.save(dedup);
                return true;
            } catch (DataIntegrityViolationException e) {
                return false;
            }
        }
    }
}
