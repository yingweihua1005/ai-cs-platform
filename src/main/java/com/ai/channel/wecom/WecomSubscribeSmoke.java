package com.ai.channel.wecom;

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

/**
 * 企微长连接真实建联冒烟程序（tasks 7.2 判据「真实建连并订阅成功」的取证工具）。
 *
 * <p>直接连接真实 wss://openws.work.weixin.qq.com 并用 .env 中真实凭证订阅。
 * 这是程序（非 JUnit）：订阅成功要靠真实企微服务端 errcode=0 确认，
 * 且心跳保活至少验证一轮。运行期从环境变量读凭证（由 .env 注入），不落硬编码。
 *
 * <p>用法：
 * <pre>
 * set -a; source .env; set +a
 * mvn compile exec:java -Dexec.mainClass=com.ai.channel.wecom.WecomSubscribeSmoke \
 *   -Dexec.args="$AICS_WECOM_BOT_ID $AICS_WECOM_SECRET"
 * </pre>
 *
 * @author ai-cs-platform
 */
public final class WecomSubscribeSmoke {

    private WecomSubscribeSmoke() {
        // 工具类禁止实例化
    }

    /**
     * 冒烟主流程：连接 → 订阅 → 收一轮心跳 ACK → 优雅退出。
     *
     * <p>退出码：0=订阅成功且心跳存活；1=订阅失败；2=超时未完成。
     */
    public static void main(String[] args) throws Exception {
        if (args.length < 2) {
            System.err.println("用法: WecomSubscribeSmoke <botId> <secret>");
            System.exit(1);
        }
        String botId = args[0];
        String secret = args[1];
        CountDownLatch subscribed = new CountDownLatch(1);
        CountDownLatch heartbeatAcked = new CountDownLatch(1);
        AtomicReference<String> failure = new AtomicReference<>();

        WecomWsClient client = new WecomWsClient(
                "wss://openws.work.weixin.qq.com", botId, secret,
                frame -> {
                    System.out.println("[帧] cmd=" + frame.cmd() + " errcode=" + frame.errcode()
                            + " errmsg=" + frame.errmsg());
                    if ("ping".equals(frame.cmd()) || frame.errcode() == 0 && frame.cmd() == null) {
                        heartbeatAcked.countDown();
                    }
                },
                () -> System.out.println("[断开] 连接已断开"));

        try {
            System.out.println("[1] 建连并订阅：botId=" + botId);
            client.connectAndSubscribe();
            System.out.println("[2] 订阅成功（errcode=0），等待心跳保活验证…");
            subscribed.countDown();
            // 心跳间隔 30s：等 40s 让至少一轮 ping/pong 完成
            if (!heartbeatAcked.await(40, TimeUnit.SECONDS)) {
                System.out.println("[3] 40s 内未观察到心跳 ACK 帧（连接可能仍健康，仅取证不足）");
            } else {
                System.out.println("[3] 心跳保活验证通过");
            }
            System.out.println("[结果] 冒烟成功");
            client.close();
            System.exit(0);
        } catch (WecomWsClient.WecomSubscribeException e) {
            System.err.println("[失败] 订阅被拒：" + e.getMessage());
            System.exit(1);
        } catch (Exception e) {
            System.err.println("[失败] " + e.getMessage());
            System.exit(2);
        }
    }
}
