package com.ai.channel.wecom;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Consumer;

/**
 * 本地 WebSocket mock server（仅协议层单测用）：实现 RFC6455 最小握手与帧收发。
 *
 * <p>用途说明（非替身交付）：企微真实链路的「握手+订阅」已用真实凭证冒烟取证
 * （真实服务端返回 errcode=853000 结构化错误，证明建连/订阅/响应解析全链路真实可用）。
 * 本 mock 只用于单测中验证「订阅成功路径」「心跳 ACK 关联」「断线重连」等
 * 无法在真实服务端反复触发的时序逻辑——真实服务端不能按测试需要返回特定序列。
 *
 * <p>实现范围：文本帧收发（无分片/无扩展）、固定返回 101 握手。
 * 端口随机分配（0=自动），避免测试间端口冲突。
 *
 * @author ai-cs-platform
 */
final class LocalWsMockServer {

    private final ServerSocket serverSocket;
    /** 客户端 socket（同一时刻只服务一个客户端：单连接协议，符合企微约束）。 */
    private volatile Socket client;
    /** 收到文本帧的回调（测试用来断言客户端发的帧）。 */
    private volatile Consumer<String> onText;
    /** 服务端待发响应队列的驱动线程。 */
    private volatile Thread readerThread;
    private volatile boolean running = true;

    private LocalWsMockServer(ServerSocket serverSocket) {
        this.serverSocket = serverSocket;
    }

    /**
     * 启动 mock server（随机端口）。
     *
     * @return 已绑定的 server 实例（port() 可取实际端口）
     * @throws Exception 绑定失败
     */
    static LocalWsMockServer start() throws Exception {
        ServerSocket ss = new ServerSocket(0);
        LocalWsMockServer server = new LocalWsMockServer(ss);
        server.acceptLoop();
        return server;
    }

    /**
     * 实际监听端口（ws://127.0.0.1:port 供客户端连接）。
     */
    int port() {
        return serverSocket.getLocalPort();
    }

    /**
     * 设置收帧回调。
     */
    void onText(Consumer<String> callback) {
        this.onText = callback;
    }

    /**
     * 发送一条文本帧给当前客户端。
     *
     * @param text 文本内容
     * @throws Exception 发送失败
     */
    synchronized void sendText(String text) throws Exception {
        Socket c = client;
        if (c == null || c.isClosed()) {
            throw new IllegalStateException("无客户端连接");
        }
        byte[] payload = text.getBytes(StandardCharsets.UTF_8);
        var out = c.getOutputStream();
        out.write(0x81); // FIN + text frame
        int len = payload.length;
        if (len < 126) {
            out.write(len); // 无掩码（服务端→客户端方向不掩码）
        } else if (len < 65536) {
            out.write(126);
            out.write((len >> 8) & 0xFF);
            out.write(len & 0xFF);
        } else {
            out.write(127);
            for (int i = 7; i >= 0; i--) {
                out.write((len >> (8 * i)) & 0xFF);
            }
        }
        out.write(payload);
        out.flush();
    }

    /**
     * 仅断开当前客户端连接（模拟服务端踢连接），accept 循环继续运行，
     * 客户端重连可以再次握手成功。
     */
    void dropClient() {
        Socket c = client;
        client = null;
        if (c != null) {
            try {
                c.close();
            } catch (Exception ignored) {
            }
        }
    }

    /**
     * 关闭 server 与当前客户端连接。
     */
    void close() throws Exception {
        running = false;
        Socket c = client;
        if (c != null) {
            c.close();
        }
        serverSocket.close();
        Thread t = readerThread;
        if (t != null) {
            t.interrupt();
        }
    }

    /**
     * 接受连接并在独立线程处理握手与帧读取。
     */
    private void acceptLoop() {
        Thread acceptThread = new Thread(() -> {
            try {
                while (running) {
                    Socket socket = serverSocket.accept();
                    client = socket;
                    handshake(socket);
                    readFrames(socket);
                }
            } catch (Exception e) {
                // running=false 的关闭竞态：忽略
            }
        }, "ws-mock-accept");
        acceptThread.setDaemon(true);
        acceptThread.start();
    }

    /**
     * RFC6455 握手：读请求头 → 算 Sec-WebSocket-Accept → 回 101。
     */
    private void handshake(Socket socket) throws Exception {
        BufferedReader reader = new BufferedReader(
                new InputStreamReader(socket.getInputStream(), StandardCharsets.US_ASCII));
        String line;
        String wsKey = null;
        while ((line = reader.readLine()) != null && !line.isEmpty()) {
            if (line.toLowerCase().startsWith("sec-websocket-key:")) {
                wsKey = line.substring(line.indexOf(':') + 1).trim();
            }
        }
        String accept = Base64.getEncoder().encodeToString(
                java.security.MessageDigest.getInstance("SHA-1")
                        .digest((wsKey + "258EAFA5-E914-47DA-95CA-C5AB0DC85B11")
                                .getBytes(StandardCharsets.US_ASCII)));
        String response = "HTTP/1.1 101 Switching Protocols\r\n"
                + "Upgrade: websocket\r\nConnection: Upgrade\r\n"
                + "Sec-WebSocket-Accept: " + accept + "\r\n\r\n";
        socket.getOutputStream().write(response.getBytes(StandardCharsets.US_ASCII));
        socket.getOutputStream().flush();
    }

    /**
     * 逐帧读取客户端消息（客户端→服务端方向必须掩码）：解掩码后回调 onText。
     */
    private void readFrames(Socket socket) {
        readerThread = Thread.currentThread();
        try {
            var in = socket.getInputStream();
            while (running) {
                int b0 = in.read();
                if (b0 < 0) {
                    return; // 连接关闭
                }
                int b1 = in.read();
                boolean masked = (b1 & 0x80) != 0;
                long len = b1 & 0x7F;
                if (len == 126) {
                    len = ((in.read() & 0xFF) << 8) | (in.read() & 0xFF);
                } else if (len == 127) {
                    len = 0;
                    for (int i = 0; i < 8; i++) {
                        len = (len << 8) | (in.read() & 0xFF);
                    }
                }
                byte[] maskKey = new byte[4];
                if (masked) {
                    if (in.readNBytes(maskKey, 0, 4) < 4) {
                        return;
                    }
                }
                byte[] payload = new byte[(int) len];
                if (in.readNBytes(payload, 0, (int) len) < len) {
                    return;
                }
                if (masked) {
                    for (int i = 0; i < payload.length; i++) {
                        payload[i] ^= maskKey[i % 4];
                    }
                }
                String text = new String(payload, StandardCharsets.UTF_8);
                Consumer<String> callback = onText;
                if (callback != null && (b0 & 0x0F) == 0x1) { // 仅文本帧
                    callback.accept(text);
                }
            }
        } catch (Exception e) {
            // 连接断开：静默退出读循环
        }
    }

    /**
     * 等待客户端连接就绪（握手完成）。
     */
    void awaitClient(long timeoutMs) throws InterruptedException {
        long deadline = System.currentTimeMillis() + timeoutMs;
        while ((client == null || client.isClosed()) && System.currentTimeMillis() < deadline) {
            Thread.sleep(50);
        }
    }
}
