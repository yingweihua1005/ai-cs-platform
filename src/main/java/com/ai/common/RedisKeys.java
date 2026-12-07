package com.ai.common;

/**
 * Redis 键空间集中定义（CONSTITUTION §5 多实例前提）。
 *
 * <p>所有跨请求/跨节点共享状态（租约、限流计数、事件流、渠道连接持有权）一律放 Redis，
 * 键名在此集中定义，禁止在业务代码里散落字符串拼接——散落会导致前缀不一致、
 * 不同系统互相读到对方的键。键统一以 {@code aics:} 前缀开头，与 8080 平台隔离。
 *
 * <p>TTL 一律显式设置：任何没有 TTL 的键都是内存泄漏隐患（进程崩溃后永久残留）。
 *
 * @author ai-cs-platform
 */
public final class RedisKeys {

    /** 全局键前缀：与同实例其他系统隔离。 */
    public static final String PREFIX = "aics:";

    /** 会话租约前缀，后接 sessionId：SET NX PX 获取，终态释放，TTL 兜底自愈。 */
    public static final String SESSION_LEASE = PREFIX + "lease:session:";

    /** 用户限流计数前缀，后接 tenantId:userId:分钟窗口。 */
    public static final String USER_RATE = PREFIX + "rate:user:";

    /** 租户并发计数前缀，后接 tenantId。 */
    public static final String TENANT_CONCURRENT = PREFIX + "concurrent:tenant:";

    /** 轮次事件 Pub/Sub 频道前缀，后接 turnId：实时推送，执行实例与 SSE 实例可不同。 */
    public static final String TURN_EVENT_CHANNEL = PREFIX + "turn:events:";

    /** 轮次事件序号键，后接 turnId：Redis INCR 生成全局单调递增 seq。 */
    public static final String TURN_EVENT_SEQ = PREFIX + "turn:seq:";

    /** 渠道消息去重键前缀，后接 tenantId:channel:msgId。 */
    public static final String CHANNEL_MSG_DEDUP = PREFIX + "channel:dedup:";

    /** 企微长连接选主租约，后接 botId。 */
    public static final String CHANNEL_CONN_LEASE = PREFIX + "channel:conn:";

    /** turnId → 渠道 req_id/stream.id 映射前缀。 */
    public static final String TURN_CHANNEL_MAP = PREFIX + "turn:channel:";

    /** 长期记忆向量化补偿任务的分布式锁（M2）：多 Pod 单执行。 */
    public static final String MEMORY_COMPENSATION_LOCK = PREFIX + "memory:compensation:lock";

    /** 敏感词库热更新广播频道（守卫增强 D-GM-5）：词库改动后 PUBLISH，各实例重建本地 AC 自动机。 */
    public static final String GUARD_WORD_REFRESH_CHANNEL = PREFIX + "guard:word:refresh";

    /** 会话蒸馏定时扫描的分布式锁（M3）：多 Pod 单执行，TTL 兜底自愈。 */
    public static final String SESSION_DISTILLATION_LOCK = PREFIX + "session:distillation:lock";

    /** 本轮召回命中 id 的跨线程传递（M2）：后接 userKey:sessionId，短 TTL 自动清理。
     *  SDK 内部会复制 RuntimeContext（buildMergedRuntimeContext），ctx.put 无法回传给调用方，
     *  故走 Redis 共享存储——天然跨线程/跨实例，符合多实例铁律。 */
    public static String recalledIds(String userKey, String sessionId) {
        return PREFIX + "memory:recalled:" + userKey + ":" + sessionId;
    }

    /** 企微长连接选主租约键：后接 botId，SET NX PX 获取，看门狗续期，释放/过期自愈。 */
    public static String channelConnLease(String botId) {
        return CHANNEL_CONN_LEASE + botId;
    }

    /**
     * turnId → 渠道上下文映射键：后接 turnId，值为 JSON（reqId/chatId/chatType/
     * userId/sessionId），TTL 24h 覆盖回复窗口。tasks 7.7：映射存 Redis 不存 JVM 内存。
     */
    public static String turnChannelMap(long turnId) {
        return TURN_CHANNEL_MAP + turnId;
    }

    private RedisKeys() {
        // 工具类禁止实例化
    }

    /** 会话租约键。 */
    public static String sessionLease(long sessionId) {
        return SESSION_LEASE + sessionId;
    }

    /** 用户限流键：租户 + 用户 + 分钟窗口，天然按分钟分桶。 */
    public static String userRate(Long tenantId, String userId, long minuteBucket) {
        return USER_RATE + tenantId + ":" + userId + ":" + minuteBucket;
    }

    /** 租户并发计数键。 */
    public static String tenantConcurrent(Long tenantId) {
        return TENANT_CONCURRENT + tenantId;
    }

    /** 轮次事件频道。 */
    public static String turnEventChannel(long turnId) {
        return TURN_EVENT_CHANNEL + turnId;
    }

    /** 轮次事件序号键。 */
    public static String turnEventSeq(long turnId) {
        return TURN_EVENT_SEQ + turnId;
    }
}
