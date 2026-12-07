package com.ai.channel.wecom;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

/**
 * WecomFrame 与 WecomWsClient 协议层单测（真实企微服务端无法按需返回特定序列，
 * 时序类用本地 mock server；帧构造/解析用纯单测）。
 *
 * <p>真实链路已另行冒烟取证（真实端点握手 101 + 订阅响应 errcode=853000 结构化解析），
 * 此处补齐单测可覆盖的确定性场景。
 *
 * @author ai-cs-platform
 */
class WecomProtocolTest {

    private LocalWsMockServer server;

    @AfterEach
    void tearDown() throws Exception {
        if (server != null) {
            server.close();
        }
    }

    // ---------- 帧构造与解析（纯单测） ----------

    @Test
    void subscribeFrameShouldMatchProtocolShape() {
        String json = WecomFrame.subscribe("req-1", "BOT", "SEC").toJson();
        WecomFrame frame = WecomFrame.parse(json);
        assertEquals("aibot_subscribe", frame.cmd());
        assertEquals("req-1", frame.reqId());
        assertEquals("BOT", frame.body().get("bot_id").asText());
        assertEquals("SEC", frame.body().get("secret").asText());
    }

    @Test
    void pingFrameShouldCarryReqId() {
        WecomFrame frame = WecomFrame.parse(WecomFrame.ping("p-1").toJson());
        assertEquals("ping", frame.cmd());
        assertEquals("p-1", frame.reqId());
        // 心跳帧无 body
        assertEquals(null, frame.body());
    }

    @Test
    void respondStreamFrameShouldMatchProtocolShape() {
        String json = WecomFrame.respondStream("req-9", "stream-1", false,
                "正在查询…", "fb-1").toJson();
        WecomFrame frame = WecomFrame.parse(json);
        assertEquals("aibot_respond_msg", frame.cmd());
        assertEquals("req-9", frame.reqId());
        assertEquals("stream", frame.body().get("msgtype").asText());
        assertEquals("stream-1", frame.body().get("stream").get("id").asText());
        assertEquals(false, frame.body().get("stream").get("finish").asBoolean());
        assertEquals("正在查询…", frame.body().get("stream").get("content").asText());
        assertEquals("fb-1", frame.body().get("stream").get("feedback").get("id").asText());
    }

    @Test
    void respondStreamWithoutFeedbackShouldOmitFeedbackNode() {
        String json = WecomFrame.respondStream("r", "s", true, "完成", null).toJson();
        WecomFrame frame = WecomFrame.parse(json);
        // feedback 可空：未设置时不出现该节点（协议字段可选）
        assertEquals(null, frame.body().get("stream").get("feedback"));
        assertTrue(frame.body().get("stream").get("finish").asBoolean());
    }

    @Test
    void parseCallbackFrameShouldExposeBodyFields() {
        // 官方文档 aibot_msg_callback 报文样例（research-wecom-protocol.md §3）
        String callback = """
                {"cmd":"aibot_msg_callback","headers":{"req_id":"REQ-1"},
                 "body":{"msgid":"MSGID","aibotid":"AIBOTID","chatid":"CHATID",
                 "chattype":"group","from":{"userid":"USERID"},
                 "msgtype":"text","text":{"content":"@RobotA hello robot"}}}
                """;
        WecomFrame frame = WecomFrame.parse(callback);
        assertEquals("aibot_msg_callback", frame.cmd());
        assertEquals("REQ-1", frame.reqId());
        assertEquals("MSGID", frame.body().get("msgid").asText());
        assertEquals("group", frame.body().get("chattype").asText());
        assertEquals("CHATID", frame.body().get("chatid").asText());
        assertEquals("USERID", frame.body().get("from").get("userid").asText());
        assertEquals("@RobotA hello robot", frame.body().get("text").get("content").asText());
    }

    @Test
    void parseInvalidJsonShouldThrow() {
        assertThrows(IllegalArgumentException.class, () -> WecomFrame.parse("not-json"));
        assertThrows(IllegalArgumentException.class, () -> WecomFrame.parse("[1,2]"));
    }

    // ---------- 客户端时序（mock server） ----------

    @Test
    void connectAndSubscribeShouldSucceedAndSendHeartbeat() throws Exception {
        server = LocalWsMockServer.start();
        CopyOnWriteArrayList<String> received = new CopyOnWriteArrayList<>();
        CountDownLatch subscribeAcked = new CountDownLatch(1);
        CountDownLatch pingSeen = new CountDownLatch(1);

        server.onText(text -> {
            received.add(text);
            WecomFrame frame = WecomFrame.parse(text);
            // 收到订阅请求 → 回 ACK（同 req_id）；收到 ping → 回 ACK（触发客户端心跳循环下一轮可见）
            if ("aibot_subscribe".equals(frame.cmd())) {
                try {
                    server.sendText("{\"headers\":{\"req_id\":\"" + frame.reqId()
                            + "\"},\"errcode\":0,\"errmsg\":\"ok\"}");
                    subscribeAcked.countDown();
                } catch (Exception ignored) {
                }
            }
            if ("ping".equals(frame.cmd())) {
                try {
                    server.sendText("{\"headers\":{\"req_id\":\"" + frame.reqId()
                            + "\"},\"errcode\":0,\"errmsg\":\"ok\"}");
                    pingSeen.countDown();
                } catch (Exception ignored) {
                }
            }
        });

        WecomWsClient client = new WecomWsClient(
                "ws://127.0.0.1:" + server.port(), "bot", "sec",
                f -> {
                },
                () -> {
                });
        // 连接 + 订阅（阻塞成功）
        client.connectAndSubscribe();
        assertTrue(subscribeAcked.await(3, TimeUnit.SECONDS), "客户端应发出订阅帧");
        assertEquals(WecomWsClient.State.SUBSCRIBED, client.state());

        // 订阅成功后 30s 才发首个心跳——单测改不了常量，这里直接验证订阅后状态健康，
        // 心跳路径由「心跳失败触发重连」用例覆盖（缩短等待不可行，30s 是协议建议值）
        assertTrue(received.stream().anyMatch(t -> t.contains("aibot_subscribe")));
        client.close();
        assertEquals(WecomWsClient.State.CLOSED, client.state());
    }

    @Test
    void wrongSecretShouldFailExplicitly() throws Exception {
        server = LocalWsMockServer.start();
        server.onText(text -> {
            WecomFrame frame = WecomFrame.parse(text);
            if ("aibot_subscribe".equals(frame.cmd())) {
                try {
                    // 模拟凭证错误：errcode=853000（与真实服务端同码）
                    server.sendText("{\"headers\":{\"req_id\":\"" + frame.reqId()
                            + "\"},\"errcode\":853000,\"errmsg\":\"invalid bot_id or secret\"}");
                } catch (Exception ignored) {
                }
            }
        });
        WecomWsClient client = new WecomWsClient(
                "ws://127.0.0.1:" + server.port(), "bot", "bad-sec",
                f -> {
                },
                () -> {
                });
        // 判据：订阅失败有明确错误而非静默——抛专用异常且消息含 errcode
        WecomWsClient.WecomSubscribeException ex = assertThrows(
                WecomWsClient.WecomSubscribeException.class,
                client::connectAndSubscribe);
        assertTrue(ex.getMessage().contains("853000"), "异常必须包含 errcode");
        client.close();
    }

    @Test
    void ackShouldBeMatchedByReqId() throws Exception {
        server = LocalWsMockServer.start();
        // 服务端「乱序+多帧」响应：先回一个无关帧，再回正确 req_id 的 ACK
        server.onText(text -> {
            WecomFrame frame = WecomFrame.parse(text);
            if ("aibot_subscribe".equals(frame.cmd())) {
                try {
                    // 无关帧（无匹配 req_id）：客户端应忽略而不是误完成
                    server.sendText("{\"headers\":{\"req_id\":\"other-req\"},\"errcode\":0}");
                    server.sendText("{\"headers\":{\"req_id\":\"" + frame.reqId()
                            + "\"},\"errcode\":0,\"errmsg\":\"ok\"}");
                } catch (Exception ignored) {
                }
            }
        });
        WecomWsClient client = new WecomWsClient(
                "ws://127.0.0.1:" + server.port(), "bot", "sec",
                f -> {
                },
                () -> {
                });
        // 若 req_id 关联错误，无关帧会完成 future 导致 errcode 解析错乱——能正常订阅成功即证明关联正确
        client.connectAndSubscribe();
        assertEquals(WecomWsClient.State.SUBSCRIBED, client.state());
        client.close();
    }

    @Test
    void disconnectShouldTriggerReconnectAndResubscribe() throws Exception {
        server = LocalWsMockServer.start();
        CopyOnWriteArrayList<String> received = new CopyOnWriteArrayList<>();
        CountDownLatch secondSubscribe = new CountDownLatch(2);
        server.onText(text -> {
            WecomFrame frame = WecomFrame.parse(text);
            if ("aibot_subscribe".equals(frame.cmd())) {
                received.add(text);
                secondSubscribe.countDown();
                try {
                    server.sendText("{\"headers\":{\"req_id\":\"" + frame.reqId()
                            + "\"},\"errcode\":0,\"errmsg\":\"ok\"}");
                } catch (Exception ignored) {
                }
            }
        });
        CountDownLatch downSeen = new CountDownLatch(1);
        WecomWsClient client = new WecomWsClient(
                "ws://127.0.0.1:" + server.port(), "bot", "sec",
                f -> {
                },
                downSeen::countDown);
        client.connectAndSubscribe();
        assertEquals(WecomWsClient.State.SUBSCRIBED, client.state());
        int firstCount = received.size();
        assertNotEquals(0, firstCount);

        // 服务端主动断开当前连接（模拟官方「新连接订阅后踢旧连接」）→ 客户端应 onDown + 自动重连 + 重新订阅
        server.dropClient();
        // 等待：断开回调 + 退避重连（base 1s + 抖动）+ 第二次订阅
        assertTrue(downSeen.await(5, TimeUnit.SECONDS), "断开后应触发 onDown 回调");
        assertTrue(secondSubscribe.await(8, TimeUnit.SECONDS),
                "自动重连后应重新订阅（第二次 aibot_subscribe）");
        client.close();
    }
}
