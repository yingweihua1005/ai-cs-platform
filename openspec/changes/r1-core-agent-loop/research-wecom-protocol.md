# 企微智能机器人长连接协议研究（tasks §7 事实依据）

> 来源：企微开发者中心官方文档（2026-12-07 核对）：
> - 概述/连接建立/心跳：path/101833、62989、60904
> - 接收消息：path/101834
> - 回复消息（流式）：path/101836
> - 接收事件（反馈）：path/62156
> - 第三方实现对照：wecom-aibot-go（GitHub）、DAMO 开发者矩阵文章（2026-11-05 核对）

## 1. 连接与订阅

- 地址：`wss://openws.work.weixin.qq.com`，主动出站建连，无需公网 IP / 加解密 / access_token。
- 凭证：`bot_id` + `secret`（长连接专用，与 URL 回调的 Token/EncodingAESKey 是两套）。
- 订阅帧（握手后必须先订阅，订阅成功后避免反复请求，有频率保护）：

```json
{ "cmd": "aibot_subscribe", "headers": { "req_id": "由开发者生成" },
  "body": { "bot_id": "BOTID", "secret": "SECRET" } }
```

响应：`{ "headers": {"req_id": "..."}, "errcode": 0, "errmsg": "ok" }`；errcode!=0 即凭证错误。

- **连接单例**：同一 BotID 同一时间只能保持一条有效长连接；新连接订阅完成后踢掉旧连接
  （旧连接会收到「连接断开事件」并被服务端主动断开）→ 多实例必须分布式选主（tasks 7.1）。
- 高可用官方建议：主备切换，不是多连接。

## 2. 心跳

- 帧：`{ "cmd": "ping", "headers": { "req_id": "..." } }`
- 响应：`{ "headers": {...}, "errcode": 0, "errmsg": "ok" }`
- 间隔：官方建议 **30 秒**；超时未发，服务端主动断开；断线由开发者自动重连。

## 3. 消息回调 aibot_msg_callback（明文，无解密）

```json
{ "cmd": "aibot_msg_callback", "headers": { "req_id": "REQUEST_ID" },
  "body": {
    "msgid": "MSGID",            // 排重键（可能重复投递）
    "aibotid": "AIBOTID",
    "chatid": "CHATID",          // 仅群聊返回
    "chattype": "group",         // single 单聊 / group 群聊
    "from": { "userid": "USERID" },  // 创建者是超管时为明文，否则加密 userid
    "msgtype": "text",
    "text": { "content": "@RobotA hello robot" }  // 群聊需去 @机器人 前缀
  } }
```

- msgtype：text / image / mixed / voice / file / video。
- **voice 特例**：`voice.content` 是语音转写文本（可直接当文本处理）。
- image/file/video：`url` 5 分钟有效 + aeskey 加密；R1 不处理，按 req_id 回「暂不支持」。
- mixed：`mixed.msg_item[]`（text/image 项）；R1 不处理。

## 4. 回复消息 aibot_respond_msg（流式）

```json
{ "cmd": "aibot_respond_msg", "headers": { "req_id": "透传回调的 req_id" },
  "body": { "msgtype": "stream",
            "stream": { "id": "STREAMID",       // 首次回复必填，此后复用
                        "finish": false,        // true 后不可再更新
                        "content": "全量文本（非增量）",  // ≤20480 字节 UTF-8，Markdown
                        "feedback": { "id": "FEEDBACKID" }  // ≤256 字节，触发反馈事件
                      } } }
```

- **同一次回调的所有流式刷新都用同一个 req_id**（不是每次新生成）；stream.id 同轮固定。
- content 语义是**全量**：直接转发增量会导致客户端显示错乱（tasks 7.8 反向验证项）。
- 限流：单会话 30 条/分钟、1000 条/小时；首次推送起 **10 分钟内必须 finish=true**。
- 长连接回复普通文本也用 msgtype=stream（Node SDK 对齐，非 msgtype=text）。
- 「一次性回复」= 单条 stream 帧 finish=true。

## 5. 事件回调 aibot_event_callback（含反馈）

```json
{ "cmd": "aibot_event_callback", "headers": { "req_id": "REQUEST_ID" },
  "body": { "msgid": "MSGID", "aibotid": "...", "chatid": "...", "chattype": "group",
            "from": { "userid": "USERID" },
            "msgtype": "event",
            "event": { "eventtype": "feedback_event",
                       "feedback_event": {
                         "id": "FEEDBACKID",      // 对应 stream.feedback.id
                         "type": 2,               // 1准确 2不准确 3取消
                         "content": "能再详细一些么",   // 仅不准确时
                         "inaccurate_reason_list": [2, 4]  // 1无关 2不完整 3有错 4数据分析错
                       } } } }
```

- **该事件仅支持回复空包**（ack 空 body 即可，不支持回复新消息）。
- 事件也按 body.msgid 排重。

## 6. 与 tasks §7 各项的对应

| tasks 项 | 协议依据 |
|---|---|
| 7.2 | §1 订阅帧 + §2 ping 30s + 断线退避重连；订阅失败 errcode!=0 明确告警 |
| 7.3 | §3 body.msgid 排重、群聊去 @ 前缀、单聊 chatid 缺省 |
| 7.5 | §3 非 text（含 mixed）按 req_id 回一条「暂不支持」 |
| 7.7 | §4 req_id 透传 + stream.id 首次生成复用；映射存 Redis 24h（回复窗口） |
| 7.8 | §4 content 全量 + 30 条/分钟 + 20480 字节截断 |
| 7.9 | §4 10 分钟硬时限 → 看门狗安全阈值收口 |
| 7.10 | §5 feedback_event.id 反查 turn_id |

## 7. 依赖与实现选择

- WebSocket 客户端：Java-WebSocket（org.java-websocket:Java-WebSocket 1.5.x）——无官方 Java SDK，
  tasks 7.2 明确要求按协议自行实现；Java-WebSocket 是最简依赖（无 Netty 重依赖）。
- ACK 等待：订阅/心跳响应按 headers.req_id 关联（CompletableFuture 等待）；
  回调类帧无 ACK 要求（回复空包即可）。
