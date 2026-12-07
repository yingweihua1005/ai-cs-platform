package com.ai.channel.wecom;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.ai.entity.ChannelFeedback;
import com.ai.repository.ChannelFeedbackRepository;
import com.ai.repository.ChannelMsgDedupRepository;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;

/**
 * 企微反馈事件处理器单元测试（tasks 7.10，mock 数据访问层）。
 *
 * <p><b>覆盖范围</b>：帧解析（协议结构/缺字段容错）、feedback id 反查 turnId、
 * 评分映射（协议 type → 语义 rating）、msgid 去重分支、uk 冲突幂等吞掉。
 * 这些判据都是「处理器自身的逻辑分支」，与数据库真实行为无关——mock 足够。
 * <b>落库链路的真实行为</b>（租户拦截器注入 tenant_id、uk(feedback_id) 冲突）
 * 由 {@link WecomFeedbackProcessorDbTest} 用真实 MySQL 验证。
 *
 * <p>帧结构依据 research-wecom-protocol.md §5：cmd=aibot_event_callback，
 * body.event.eventtype="feedback_event"，载荷在 body.event.feedback_event。
 *
 * @author ai-cs-platform
 */
class WecomFeedbackProcessorTest {

    private static final ObjectMapper M = new ObjectMapper();

    private ChannelFeedbackRepository feedbackRepository;
    private WecomFeedbackProcessor.ChannelMsgDedupCompensator dedupCompensator;
    private WecomFeedbackProcessor processor;

    @BeforeEach
    void setUp() {
        feedbackRepository = Mockito.mock(ChannelFeedbackRepository.class);
        // 去重补偿器也是内嵌 @Component：单元测试直接 mock（其 tryRecord 的真实
        // uk 语义在 DbTest 里经真实去重表验证）
        dedupCompensator = Mockito.mock(WecomFeedbackProcessor.ChannelMsgDedupCompensator.class);
        processor = new WecomFeedbackProcessor(feedbackRepository, dedupCompensator);
    }

    /** 构造协议标准帧：cmd=aibot_event_callback + feedback_event 载荷。 */
    private static String feedbackFrame(String msgid, String feedbackId, int type, String content) {
        return """
                {"cmd":"aibot_event_callback","headers":{"req_id":"REQ-1"},
                 "body":{"msgid":"%s","msgtype":"event",
                         "event":{"eventtype":"feedback_event",
                                  "feedback_event":{"id":"%s","type":%d,"content":"%s"}}}}
                """.formatted(msgid, feedbackId, type, content == null ? "" : content);
    }

    @Test
    @DisplayName("标准帧解析落库：type 2 → dislike，comment 随事件透传")
    void parsesAndSavesDislike() throws Exception {
        when(dedupCompensator.tryRecord(any())).thenReturn(true);
        // turnId 解析成功但不校验轮次存在（反馈 id 由我方生成，外来的 id 拒收）——
        // 这里用合法格式 fb-123
        processor.handle(M.readTree(feedbackFrame("MSG-1", "fb-123", 2, "能再详细一些么")));

        // 去重 + 落库各一次，实体字段按协议映射
        verify(dedupCompensator, times(1)).tryRecord("MSG-1");
        var saved = ArgumentCaptor.saved(feedbackRepository);
        assertEquals(123L, saved.getTurnId());
        assertEquals("fb-123", saved.getFeedbackId());
        assertEquals("dislike", saved.getRating());
        assertEquals("能再详细一些么", saved.getComment());
    }

    @Test
    @DisplayName("type 1/3 映射：准确→like、取消→cancel")
    void ratingMapping() throws Exception {
        when(dedupCompensator.tryRecord(any())).thenReturn(true);
        processor.handle(M.readTree(feedbackFrame("MSG-2", "fb-456", 1, "")));
        processor.handle(M.readTree(feedbackFrame("MSG-3", "fb-457", 3, "")));
        // 两次 handle → 两次 save：按序捕获断言各自 rating
        var captor = org.mockito.ArgumentCaptor.forClass(ChannelFeedback.class);
        Mockito.verify(feedbackRepository, times(2)).save(captor.capture());
        assertEquals("like", captor.getAllValues().get(0).getRating());
        assertEquals("cancel", captor.getAllValues().get(1).getRating());
    }

    @Test
    @DisplayName("未知 type 落 unknown rating，不丢事件")
    void unknownTypeMapsToUnknown() throws Exception {
        when(dedupCompensator.tryRecord(any())).thenReturn(true);
        processor.handle(M.readTree(feedbackFrame("MSG-4", "fb-789", 99, "")));
        var saved = ArgumentCaptor.saved(feedbackRepository);
        assertEquals("unknown", saved.getRating());
    }

    @Test
    @DisplayName("重复 msgid：去重命中直接丢弃，不落库")
    void duplicateMsgidDropped() throws Exception {
        when(dedupCompensator.tryRecord(any())).thenReturn(false);
        processor.handle(M.readTree(feedbackFrame("MSG-DUP", "fb-123", 1, "")));
        verify(feedbackRepository, times(0)).save(any());
    }

    @Test
    @DisplayName("缺 feedback_event 载荷 / eventtype 不符 / 缺 id：安全丢弃不抛异常")
    void malformedFramesDropped() throws Exception {
        // ① 缺 event 节点
        processor.handle(M.readTree(
                "{\"cmd\":\"aibot_event_callback\",\"body\":{\"msgid\":\"M1\"}}"));
        // ② eventtype 是别的事件（如未来的转接人工），无 feedback_event 载荷
        processor.handle(M.readTree(
                "{\"cmd\":\"aibot_event_callback\",\"body\":{\"msgid\":\"M2\","
                        + "\"event\":{\"eventtype\":\"transfer_event\"}}}"));
        // ③ 有载荷但缺 id（反查不了轮次）
        processor.handle(M.readTree(
                "{\"cmd\":\"aibot_event_callback\",\"body\":{\"msgid\":\"M3\","
                        + "\"event\":{\"eventtype\":\"feedback_event\","
                        + "\"feedback_event\":{\"type\":1}}}}"));
        // 全部丢弃：不触达去重与落库
        verify(dedupCompensator, times(0)).tryRecord(any());
        verify(feedbackRepository, times(0)).save(any());
    }

    @Test
    @DisplayName("feedback id 非本系统格式（缺 fb- 前缀/非数字）：拒收不落库")
    void foreignFeedbackIdRejected() throws Exception {
        when(dedupCompensator.tryRecord(any())).thenReturn(true);
        // 外来 id：不是 fb-{turnId} 格式——解析失败拒收（防止外部伪造 id 落库）
        processor.handle(M.readTree(feedbackFrame("MSG-F1", "some-other-system-id", 1, "")));
        processor.handle(M.readTree(feedbackFrame("MSG-F2", "fb-not-a-number", 1, "")));
        verify(feedbackRepository, times(0)).save(any());
    }

    @Test
    @DisplayName("uk 冲突幂等：save 抛 DataIntegrityViolationException 不向上抛")
    void duplicateSaveSwallowed() throws Exception {
        when(dedupCompensator.tryRecord(any())).thenReturn(true);
        Mockito.doThrow(new org.springframework.dao.DataIntegrityViolationException("uk dup"))
                .when(feedbackRepository).save(any());
        // 不抛异常 = 幂等吞掉（反馈是旁路数据，绝不影响连接）
        processor.handle(M.readTree(feedbackFrame("MSG-UK", "fb-123", 1, "")));
    }

    @Test
    @DisplayName("parseTurnId：合法 fb-{数字} 解析成功，其余返回 null")
    void parseTurnIdFormats() {
        assertEquals(42L, WecomFeedbackProcessor.parseTurnId("fb-42"));
        assertNull(WecomFeedbackProcessor.parseTurnId("fb-"));
        assertNull(WecomFeedbackProcessor.parseTurnId("fb-abc"));
        assertNull(WecomFeedbackProcessor.parseTurnId("other-42"));
        assertNull(WecomFeedbackProcessor.parseTurnId(null));
        assertNull(WecomFeedbackProcessor.parseTurnId("fb 42"));
    }

    @Test
    @DisplayName("ratingOf：1/2/3 → like/dislike/cancel，其余 unknown")
    void ratingOfValues() {
        assertEquals("like", WecomFeedbackProcessor.ratingOf(1));
        assertEquals("dislike", WecomFeedbackProcessor.ratingOf(2));
        assertEquals("cancel", WecomFeedbackProcessor.ratingOf(3));
        assertEquals("unknown", WecomFeedbackProcessor.ratingOf(0));
        assertEquals("unknown", WecomFeedbackProcessor.ratingOf(-1));
    }

    @Test
    @DisplayName("Pusher 收口帧反馈 id：finish=true 带 fb-{turnId}，中间帧不带")
    void pusherFeedbackIdWiring() throws Exception {
        // 验证 sendStream 的反馈 id 接线规则（7.10 设计：收口帧携带，中间帧 null）
        var frame = WecomFrame.respondStream("REQ", "stream-1", true, "最终内容", "fb-99");
        var json = M.readTree(frame.toJson());
        assertEquals("fb-99", json.path("body").path("stream").path("feedback").path("id").asText());

        var mid = WecomFrame.respondStream("REQ", "stream-1", false, "中间内容", null);
        var midJson = M.readTree(mid.toJson());
        assertTrue(midJson.path("body").path("stream").path("feedback").isMissingNode(),
                "中间帧不应携带 feedback 节点");
        assertFalse(midJson.path("body").path("stream").path("finish").asBoolean());
    }

    /** save 参数捕获的小封装（内部用 ArgumentCaptor）。 */
    private static final class ArgumentCaptor {
        private static ChannelFeedback saved(ChannelFeedbackRepository repo) {
            var captor = org.mockito.ArgumentCaptor.forClass(ChannelFeedback.class);
            Mockito.verify(repo).save(captor.capture());
            return captor.getValue();
        }
    }
}
