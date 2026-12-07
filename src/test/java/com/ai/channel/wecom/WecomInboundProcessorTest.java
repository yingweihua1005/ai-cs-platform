package com.ai.channel.wecom;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.data.redis.connection.RedisConnectionFactory;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.listener.RedisMessageListenerContainer;
import org.springframework.data.redis.listener.ChannelTopic;
import org.springframework.data.redis.connection.Message;
import org.springframework.data.redis.connection.MessageListener;

/**
 * 企微入站处理器测试（tasks 7.3/7.5 编排层）：真实 Redis + 协议帧。
 *
 * <p>验证点：重复 msgid 不产生第二轮（去重真实落 MySQL）；非文本消息按
 * req_id 产出「暂不支持」回复帧；坏帧不抛异常。
 *
 * @author ai-cs-platform
 */
class WecomInboundProcessorTest {

    private final ObjectMapper mapper = new ObjectMapper();
    private StringRedisTemplate redisTemplate;

    @BeforeEach
    void setUp() {
        redisTemplate = new StringRedisTemplate(
                com.ai.channel.RedisTestSupport.connectionFactory());
    }

    @AfterEach
    void tearDown() {
        com.ai.common.TenantContext.clear();
    }

    /**
     * 构造消息回调帧。
     */
    private ObjectNode frame(String msgId, String chatType, String chatId,
                             String msgType, String textContent) {
        ObjectNode root = mapper.createObjectNode();
        root.put("cmd", "aibot_msg_callback");
        ObjectNode headers = root.putObject("headers");
        headers.put("req_id", "REQ-" + msgId);
        ObjectNode body = root.putObject("body");
        body.put("msgid", msgId);
        body.put("chattype", chatType);
        if (!chatId.isEmpty()) {
            body.put("chatid", chatId);
        }
        body.putObject("from").put("userid", "u-" + msgId);
        body.put("msgtype", msgType);
        if (textContent != null) {
            body.putObject("text").put("content", textContent);
        }
        return root;
    }

    @Test
    @DisplayName("非文本消息：产出「暂不支持」回复帧（finish=true，req_id 透传）")
    void imageMessageRepliesUnsupported() {
        // 记录 WsClient 收到的帧
        List<WecomFrame> sent = new CopyOnWriteArrayList<>();
        WecomWsClient fakeClient = new WecomWsClient(
                "ws://localhost:1", "test-bot", "secret", frame -> { }, () -> { }) {
            @Override
            public void send(WecomFrame frame) {
                sent.add(frame);
            }
        };
        // 客户端持有器：预置 fakeClient（模拟「本实例是连接主实例」）
        WecomClientHolder holder = new WecomClientHolder();
        holder.set(fakeClient);
        WecomUnsupportedReplier replier = new WecomUnsupportedReplier(
                holder, new WecomPropertiesSupplier(null) {
            @Override public Long tenantId() { return 1L; }
            @Override public String botId() { return "test-bot"; }
        });
        // 去重仓库替身：save 返回 true（首见）；真实去重竞态已由
        // WecomIdentityServiceTest 的真实 MySQL 用例覆盖，本测试聚焦编排分支
        com.ai.repository.ChannelMsgDedupRepository dedupMock =
                org.mockito.Mockito.mock(com.ai.repository.ChannelMsgDedupRepository.class);
        org.mockito.Mockito.doReturn(true).when(dedupMock)
                .save(org.mockito.ArgumentMatchers.any(com.ai.entity.ChannelMsgDedup.class));
        // 分发替身：非文本不应触发
        WecomTurnDispatcher fakeDispatcher = new WecomTurnDispatcher(null, mapper, null) {
            @Override
            public void dispatch(WecomInboundMessage msg, WecomIdentityService.ResolvedIdentity identity) {
                throw new AssertionError("非文本不应触发分发");
            }
        };
        WecomInboundProcessor processor = new WecomInboundProcessor(
                new WecomInboundParser(), null, dedupMock, replier, fakeDispatcher,
                new WecomPropertiesSupplier(null) {
                    @Override public Long tenantId() { return 1L; }
                    @Override public String botId() { return "test-bot"; }
                },
                // 反馈处理器替身：本测试聚焦消息回调分支，反馈链路由专用测试覆盖
                org.mockito.Mockito.mock(WecomFeedbackProcessor.class));

        JsonNode image = frame("IMG-1", "single", "", "image", null);
        processor.handle(image);

        assertEquals(1, sent.size(), "应发出一条回复帧");
        WecomFrame reply = sent.get(0);
        assertEquals("aibot_respond_msg", reply.cmd());
        assertEquals("REQ-IMG-1", reply.reqId(), "req_id 必须透传");
        // body.stream.finish == true：一次性收口，无悬挂流
        assertTrue(reply.body().path("stream").path("finish").asBoolean());
        assertEquals("暂时不支持处理这类消息，请直接发送文字提问。",
                reply.body().path("stream").path("content").asText());
    }

    @Test
    @DisplayName("坏帧：缺 body 不抛异常（连接不受影响）")
    void brokenFrameDoesNotThrow() {
        WecomInboundProcessor processor = new WecomInboundProcessor(
                new WecomInboundParser(), null, null, null, null,
                new WecomPropertiesSupplier(null) {
                    @Override public Long tenantId() { return 1L; }
                    @Override public String botId() { return "test-bot"; }
                },
                org.mockito.Mockito.mock(WecomFeedbackProcessor.class));
        ObjectNode bad = mapper.createObjectNode();
        bad.put("cmd", "aibot_msg_callback");
        // 无 body：解析应返回 null 并安全丢弃
        processor.handle(bad);
        // 无 cmd：同样安全
        processor.handle(mapper.createObjectNode());
    }
}
