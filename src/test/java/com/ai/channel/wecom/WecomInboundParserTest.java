package com.ai.channel.wecom;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

/**
 * 企微入站解析器测试（tasks 7.3）。
 *
 * <p>解析器是纯函数，直接构造协议帧 JSON 断言解析结果。样例帧以
 * research-wecom-protocol.md §3 沉淀的官方文档报文为基准（含群聊/单聊/
 * 非文本/坏帧四类），不 mock 不替身——JSON 是真实的协议形态。
 *
 * <p>判据对应：群聊与单聊均能正确取到提问正文（去 @前缀规则）。
 *
 * @author ai-cs-platform
 */
class WecomInboundParserTest {

    private final WecomInboundParser parser = new WecomInboundParser();
    private final ObjectMapper mapper = new ObjectMapper();

    /**
     * 构造回调帧 JSON（模拟真实协议报文结构）。
     */
    private JsonNode frame(String bodyJson) throws Exception {
        String raw = "{\"cmd\":\"aibot_msg_callback\",\"headers\":{\"req_id\":\"REQ-1\"},"
                + "\"body\":" + bodyJson + "}";
        return mapper.readTree(raw);
    }

    @Test
    @DisplayName("群聊文本：去 @机器人 前缀取正文（官方样例）")
    void groupTextStripsMentionPrefix() throws Exception {
        JsonNode f = frame("{\"msgid\":\"MSG-1\",\"aibotid\":\"BOT\",\"chatid\":\"CHAT-A\","
                + "\"chattype\":\"group\",\"from\":{\"userid\":\"u100\"},"
                + "\"msgtype\":\"text\",\"text\":{\"content\":\"@RobotA hello robot\"}}");
        WecomInboundMessage msg = parser.parse(f);

        assertNotNull(msg);
        assertEquals("MSG-1", msg.getMsgId());
        assertEquals("u100", msg.getFromUserId());
        assertEquals("CHAT-A", msg.getChatId());
        assertEquals(WecomInboundMessage.CHAT_TYPE_GROUP, msg.getChatType());
        assertTrue(msg.isGroup());
        // 判据核心：群聊正文去掉了 @RobotA 前缀
        assertEquals("hello robot", msg.getText());
        assertEquals("REQ-1", msg.getReqId());
    }

    @Test
    @DisplayName("单聊文本：无 chatid、正文为原文不去前缀")
    void singleTextKeepsRawContent() throws Exception {
        JsonNode f = frame("{\"msgid\":\"MSG-2\",\"aibotid\":\"BOT\","
                + "\"chattype\":\"single\",\"from\":{\"userid\":\"u200\"},"
                + "\"msgtype\":\"text\",\"text\":{\"content\":\"帮我查订单\"}}");
        WecomInboundMessage msg = parser.parse(f);

        assertNotNull(msg);
        // 协议规定 chatid 仅群聊返回：单聊缺失归一为空串（对齐 channel_identity DEFAULT ''）
        assertEquals("", msg.getChatId());
        assertEquals(WecomInboundMessage.CHAT_TYPE_SINGLE, msg.getChatType());
        assertEquals("帮我查订单", msg.getText());
    }

    @ParameterizedTest(name = "[{index}] {0} => {1}")
    @DisplayName("群聊 @前缀的各种真实形态")
    @CsvSource({
            "@RobotA 你好, 你好",                  // 官方样例形态
            "@RobotA hello, hello",                 // 英文名
            "＠RobotA 全角＠, 全角＠",              // 全角＠（移动端输入法常见）
            "@ 你好, 你好",                         // @后无名字直接空白
            "@RobotA   多空格分隔, 多空格分隔",     // 多个空格
            "你好@RobotA, 你好@RobotA",             // @在中间是正文语义，不去除
            "plain text, plain text",               // 无 @前缀（用户直接回复）
            "@RobotA, "                             // 整条消息只有提及 → 空正文
    })
    void mentionPrefixVariants(String content, String expected) throws Exception {
        JsonNode f = frame("{\"msgid\":\"M\",\"chatid\":\"C\",\"chattype\":\"group\","
                + "\"from\":{\"userid\":\"u\"},\"msgtype\":\"text\","
                + "\"text\":{\"content\":\"" + content + "\"}}");
        WecomInboundMessage msg = parser.parse(f);
        // 空正文用空串断言（CsvSource 里最后一个用例 expected 为空）
        String expectedText = expected == null ? "" : expected;
        assertEquals(expectedText, msg.getText());
    }

    @Test
    @DisplayName("voice 消息：提取服务端转写文本作为正文")
    void voiceExtractsTranscript() throws Exception {
        JsonNode f = frame("{\"msgid\":\"MSG-3\",\"chattype\":\"single\","
                + "\"from\":{\"userid\":\"u300\"},\"msgtype\":\"voice\","
                + "\"voice\":{\"content\":\"转写的语音内容\"}}");
        WecomInboundMessage msg = parser.parse(f);

        assertNotNull(msg);
        assertEquals("voice", msg.getMsgType());
        assertEquals("转写的语音内容", msg.getText());
    }

    @Test
    @DisplayName("image 消息：text 为 null，msgType 透出（7.5 上层回暂不支持）")
    void imageMessageHasNullText() throws Exception {
        JsonNode f = frame("{\"msgid\":\"MSG-4\",\"chattype\":\"single\","
                + "\"from\":{\"userid\":\"u400\"},\"msgtype\":\"image\","
                + "\"image\":{\"url\":\"https://example.com/a.png\",\"aeskey\":\"k\"}}");
        WecomInboundMessage msg = parser.parse(f);

        assertNotNull(msg);
        assertEquals("image", msg.getMsgType());
        assertNull(msg.getText());
    }

    @Test
    @DisplayName("坏帧：缺 msgid 返回 null（丢帧不抛异常）")
    void missingMsgIdReturnsNull() throws Exception {
        JsonNode f = frame("{\"chattype\":\"single\",\"from\":{\"userid\":\"u\"},"
                + "\"msgtype\":\"text\",\"text\":{\"content\":\"hi\"}}");
        assertNull(parser.parse(f));
    }

    @Test
    @DisplayName("坏帧：缺 from.userid 返回 null")
    void missingFromUserReturnsNull() throws Exception {
        JsonNode f = frame("{\"msgid\":\"M\",\"chattype\":\"single\","
                + "\"msgtype\":\"text\",\"text\":{\"content\":\"hi\"}}");
        assertNull(parser.parse(f));
    }

    @Test
    @DisplayName("坏帧：缺 headers.req_id 返回 null（无法关联回复）")
    void missingReqIdReturnsNull() throws Exception {
        String raw = "{\"cmd\":\"aibot_msg_callback\",\"body\":{\"msgid\":\"M\","
                + "\"chattype\":\"single\",\"from\":{\"userid\":\"u\"},"
                + "\"msgtype\":\"text\",\"text\":{\"content\":\"hi\"}}}";
        assertNull(parser.parse(mapper.readTree(raw)));
    }

    @Test
    @DisplayName("群聊 chatid 缺失：降级为空串不丢帧（容错优于报错）")
    void groupMissingChatIdDegradesToEmpty() throws Exception {
        JsonNode f = frame("{\"msgid\":\"M\",\"chattype\":\"group\","
                + "\"from\":{\"userid\":\"u\"},\"msgtype\":\"text\","
                + "\"text\":{\"content\":\"@R hi\"}}");
        WecomInboundMessage msg = parser.parse(f);
        assertNotNull(msg);
        assertEquals("", msg.getChatId());
    }
}
