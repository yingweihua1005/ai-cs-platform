package com.ai.channel.wecom;

import com.ai.dto.TurnEvent;

import com.ai.common.RedisKeys;
import com.ai.service.TurnEventRelay;
import java.time.Duration;
import java.util.Optional;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Component;

/**
 * 企微流式回传桥（tasks 7.6/7.7/7.8 的跨实例中枢）。
 *
 * <p><b>双职责</b>：
 * <ol>
 *   <li><b>映射存储（7.7）</b>：turnId ↔ req_id/会话上下文 存 Redis
 *       （TTL 24h 覆盖回复窗口），任意实例可反查——绝不存 JVM 内存
 *       （spec：映射 MUST NOT 只存 JVM 内存）；</li>
 *   <li><b>流回传（7.6/7.8）</b>：执行实例的轮次事件经 Redis Pub/Sub
 *       {@code aics:channel:stream:{botId}} 回传，持连接实例订阅后按
 *       req_id 推送到企微（spec：流式内容 MUST 能回到持连接的实例）。</li>
 * </ol>
 *
 * <p><b>为什么流回传用 Redis Pub/Sub 而不是 Kafka</b>：流式增量是「实时尽力
 * 送达」语义（丢一帧 delta 用户看到少一段文字，下一帧全量文本自愈——企微
 * stream.content 是全量语义），Pub/Sub 的低延迟与即发即弃正好匹配；且全量
 * 语义天然幂等（后到的全量覆盖先到的），无需 Kafka 的持久化与重放。
 * 轮次「分发」用 Kafka（不丢消息），流式「回传」用 Pub/Sub（低延迟）——
 * 两个方向、两种语义、两种载体。
 *
 * <p><b>映射键设计</b>（7.7 判据「TTL 期内可反查；过期后明确失败而非错推」）：
 * <ul>
 *   <li>{@code aics:turn:channel:{turnId}} → {reqId|chatId|chatType|userId|sessionId}
 *       JSON：执行实例按 turnId 写入，收口/回传按 turnId 读出；</li>
 *   <li>过期后读不到 → 回传侧明确记「映射过期」放弃推送（不错推到旧 req_id）。</li>
 * </ul>
 *
 * @author ai-cs-platform
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class WecomStreamRelay implements TurnEventRelay {

    /** 回复窗口 TTL：官方约束首次推送起 10 分钟必须 finish，24h 覆盖投递+执行+反馈全周期。 */
    static final Duration MAP_TTL = Duration.ofHours(24);

    /** 流回传频道前缀（后接 botId）：持连接实例订阅。 */
    private static final String STREAM_CHANNEL_PREFIX = "aics:channel:stream:";

    private final StringRedisTemplate redisTemplate;
    private final com.fasterxml.jackson.databind.ObjectMapper objectMapper;

    /**
     * 取本应用的 Redis 订阅容器（供 WecomStreamPusher 注册频道监听）。
     *
     * <p>Optional 包装：容器 Bean 由 RedisPubSubConfig 提供，测试环境可能没有
     * Spring 容器（手工装配时为 empty）。
     *
     * @return 订阅容器；无容器返回 empty
     */
    public Optional<org.springframework.data.redis.listener.RedisMessageListenerContainer>
            getMessageListenerContainer() {
        // 容器由 Spring 注入：这里用 ApplicationContext 感知的方式会引入耦合，
        // 简化为「构造时注入容器（可 null）」——见下方 setListenerContainer
        return Optional.ofNullable(listenerContainer);
    }

    /** 订阅容器引用（构造后由 Spring 注入或测试直接 setter）。 */
    private org.springframework.data.redis.listener.RedisMessageListenerContainer listenerContainer;

    /**
     * 渠道配置供给器（可选注入：提供 botId 用于回传频道隔离）。
     *
     * <p>不进构造器是刻意的——本类有两参构造被单测直接使用（无 Spring 容器），
     * 加构造参数会破坏这些测试；Spring 环境下由 setter 自动注入，手工构造时
     * 为 null，此时 relay 明确放弃并记日志，不静默错推。
     */
    private WecomPropertiesSupplier propertiesSupplier;

    /**
     * 注入渠道配置供给器（Spring 环境自动注入；手工构造可留空）。
     *
     * @param supplier 渠道配置供给器
     */
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    public void setPropertiesSupplier(WecomPropertiesSupplier supplier) {
        this.propertiesSupplier = supplier;
    }

    /**
     * 注入订阅容器（pusher 注册频道监听用）。
     *
     * @param container Redis 订阅容器
     */
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    public void setListenerContainer(
            org.springframework.data.redis.listener.RedisMessageListenerContainer container) {
        this.listenerContainer = container;
    }

    /**
     * 渠道上下文（req_id ↔ 会话），映射值对象（JSON 序列化进 Redis）。
     *
     * @param reqId     原始回调 req_id（回复透传）
     * @param chatId    群 chatid（单聊空串）
     * @param chatType  single / group
     * @param userId    内部用户 ID
     * @param sessionId 内部会话 ID
     */
    public record ChannelContext(String reqId, String chatId, String chatType,
                                 String userId, Long sessionId) {
    }

    /**
     * 提交轮次前绑定「渠道上下文」（以 msgId 为键的临时绑定）。
     *
     * <p>为什么提交前绑定：轮次执行是异步的，submit 返回 turnId 之前模型可能
     * 已开始产出（极端时序）——上下文先于轮次存在，turnId 绑定随后补上。
     *
     * @param event 分发事件（含 reqId/chatId/chatType/userId/sessionId）
     */
    public void bindChannelContext(WecomTurnDispatchEvent event) {
        // 占位绑定：以 msgId 为键存上下文，消费实例提交后由 bindTurn 建正式 turnId 映射。
        // TTL 同样 24h：即使 submit 失败重投，占位也会自然过期
        try {
            ChannelContext ctx = new ChannelContext(event.reqId(), event.chatId(),
                    event.chatType(), event.userId(), event.sessionId());
            redisTemplate.opsForValue().set(channelCtxKey(event.msgId()),
                    objectMapper.writeValueAsString(ctx), MAP_TTL);
        } catch (Exception e) {
            // 映射写入失败会让回传失去关联：明确抛出让消费侧按失败重投
            throw new IllegalStateException("渠道上下文绑定失败（Redis）：msgId=" + event.msgId(), e);
        }
    }

    /**
     * 建立正式映射：turnId → 渠道上下文（7.7 核心判据「映射不存 JVM 内存」）。
     *
     * @param turnId 轮次 ID
     * @param event  分发事件
     */
    public void bindTurn(long turnId, WecomTurnDispatchEvent event) {
        try {
            ChannelContext ctx = new ChannelContext(event.reqId(), event.chatId(),
                    event.chatType(), event.userId(), event.sessionId());
            redisTemplate.opsForValue().set(RedisKeys.turnChannelMap(turnId),
                    objectMapper.writeValueAsString(ctx), MAP_TTL);
        } catch (Exception e) {
            // turnId 映射失败 = 流式回传无法关联：明确失败（重投后重新 bind），不错推
            throw new IllegalStateException("turnId 映射写入失败（Redis）：turnId=" + turnId, e);
        }
    }

    /**
     * 按 turnId 反查渠道上下文（回传侧用）。
     *
     * @param turnId 轮次 ID
     * @return 上下文；映射过期或不存在返回 empty（回传侧明确放弃，不错推）
     */
    public Optional<ChannelContext> contextOf(long turnId) {
        String json = redisTemplate.opsForValue().get(RedisKeys.turnChannelMap(turnId));
        if (json == null) {
            return Optional.empty();
        }
        try {
            return Optional.of(objectMapper.readValue(json, ChannelContext.class));
        } catch (Exception e) {
            // 反序列化失败按「映射损坏」处理：明确放弃不错推
            log.warn("渠道上下文反序列化失败（按过期处理）：turnId={} err={}",
                    turnId, e.getClass().getSimpleName());
            return Optional.empty();
        }
    }

    /**
     * 回传一条流式事件到持连接实例（执行实例调用）。
     *
     * <p>载荷是 JSON：{turnId, type(delta/terminal), content, status, finishReason}。
     * 持连接实例订阅频道后按 turnId 反查上下文 → 按 req_id 推企微。
     *
     * @param botId  机器人 ID（频道隔离：不同 Bot 的流互不干扰）
     * @param turnId 轮次 ID
     * @param type   事件类型：delta / terminal
     * @param content 增量内容（delta）或状态 JSON（terminal）
     */
    public void relayStream(String botId, long turnId, String type, String content) {
        try {
            String payload = objectMapper.writeValueAsString(new StreamRelayEvent(turnId, type, content));
            redisTemplate.convertAndSend(STREAM_CHANNEL_PREFIX + botId, payload);
        } catch (Exception e) {
            // 回传失败不阻断轮次执行（SSE 侧已推送，渠道侧尽力送达）；记日志观测
            log.warn("企微流式回传失败（不阻断执行）：turnId={} type={} err={}",
                    turnId, type, e.getClass().getSimpleName());
        }
    }

    /**
     * 实现 core 的渠道回传接口：把轮次事件从执行实例转发到企微 stream 频道。
     *
     * <p>由 {@code TurnEventPublisher.publish} 在事件唯一出口调用（每个 turn 只在一个
     * 执行实例上跑），本方法再把事件投到 {@code aics:channel:stream:{botId}}——持连接
     * 的实例（当前主实例）订阅后完成企微推送。这是断链修复的核心桥接点。
     *
     * <p><b>两层过滤</b>：
     * <ol>
     *   <li>类型过滤：只转 delta / terminal；status 是 SSE 内部状态帧，对企微无意义；</li>
     *   <li>渠道隔离：{@code contextOf(turnId)} 查不到映射 → 非企微 turn（如网页 SSE 请求）
     *       或映射已过期，明确跳过——既避免错推，又保证多渠道共存时各走各的频道。</li>
     * </ol>
     *
     * <p><b>降级</b>：botId 供给器未注入（单测手工构造）或无 botId 时放弃并记日志，不静默
     * 用空 botId 发布到错误频道。转发失败不抛异常（relayStream 内部吞），不阻断轮次。
     *
     * @param turnId  轮次 ID
     * @param type    事件类型：delta / status / terminal
     * @param content 载荷文本（delta 原文片段 / terminal 状态 JSON）
     */
    @Override
    public void relay(long turnId, String type, String content) {
        // 第一层：status 是 SSE 内部状态帧，企微侧 pusher 的 switch 也不认它——源头就不发
        if (!TurnEvent.TYPE_DELTA.equals(type) && !TurnEvent.TYPE_TERMINAL.equals(type)) {
            return;
        }
        // 第二层：turnId 映射只在企微入站消费时写入；查不到 = 非企微 turn 或已过期，跳过
        if (contextOf(turnId).isEmpty()) {
            return;
        }
        // botId 缺失不静默降级成空频道（避免发到 aics:channel:stream: 这种无人订阅的频道）
        if (propertiesSupplier == null || propertiesSupplier.botId() == null
                || propertiesSupplier.botId().isEmpty()) {
            log.warn("企微回传跳过：botId 供给器缺失：turnId={} type={}", turnId, type);
            return;
        }
        relayStream(propertiesSupplier.botId(), turnId, type, content);
    }

    /**
     * 流回传事件载荷。
     */
    record StreamRelayEvent(long turnId, String type, String content) {
    }

    /**
     * msgId 级临时上下文键（提交前占位绑定）。
     */
    private String channelCtxKey(String msgId) {
        return RedisKeys.PREFIX + "channel:msgctx:" + msgId;
    }
}
