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

    /** 仅保留本人会话最近一次蒸馏的受控节点，按配置到期。 */
    public static final String DISTILL_TRACE = PREFIX + "diagnostic:distill:";

    /** 本机授权调试的临时报文，使用独立密钥加密。 */
    public static final String MODEL_MESSAGES = PREFIX + "diagnostic:model:";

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

    /** 跨会话摘要注入去重键前缀（2026-12-12）：tenant:userId:sessionId，SET NX + 短 TTL，每会话仅注入一次。 */
    public static final String SUMMARY_INJECTED = PREFIX + "memory:summary:injected:";

    /** 敏感词库热更新广播频道（守卫增强 D-GM-5）：词库改动后 PUBLISH，各实例重建本地 AC 自动机。 */
    public static final String GUARD_WORD_REFRESH_CHANNEL = PREFIX + "guard:word:refresh";

    /** 会话蒸馏定时扫描的分布式锁（M3）：多 Pod 单执行，TTL 兜底自愈。 */
    public static final String SESSION_DISTILLATION_LOCK = PREFIX + "session:distillation:lock";

    /** 轮级 token 账本前缀，后接 turnId：Redis HASH，INCRBY 原子累加，TTL 2h（tasks 3.4）。 */
    public static final String TURN_TOKEN = PREFIX + "token:turn:";

    /** 用户日 token 账本前缀，后接 tenantId:userId:yyyyMMdd：Redis STRING，TTL 次日+2h（tasks 3.4）。 */
    public static final String USER_TOKEN_DAY = PREFIX + "token:user:";

    /** replyId 幂等键前缀，后接 replyId：SET NX EX，防 SDK 重放重复计数（tasks 3.4）。 */
    public static final String TOKEN_REPLY_SEEN = PREFIX + "token:reply:seen:";

    /** 轮级 token 调用明细 LIST 前缀，后接 turnId：每次模型调用一条 JSON，供诊断 usage.calls[]。 */
    public static final String TURN_TOKEN_CALLS = PREFIX + "token:turn:calls:";

    /** 轮次取消标志前缀，后接 turnId：SET NX EX 标记"本轮要取消"（tasks 2.10），跨实例共享、轮询兜底读。 */
    public static final String TURN_CANCEL = PREFIX + "turn:cancel:";

    /** 轮次取消广播频道（固定频道，非按 turnId 分片）：消息体带 turnId，所有执行 Pod 订阅（tasks 2.10）。 */
    public static final String TURN_CANCEL_CHANNEL = PREFIX + "turn:cancel:channel";

    /** 知识检索频率计数前缀（R2），后接 tenantId:分钟窗口：INCR + 首次 PEXPIRE，多实例合并生效。 */
    public static final String KNOWLEDGE_RATE = PREFIX + "rate:knowledge:";

    /** 知识检索并发计数前缀（R2），后接 tenantId：acquire 时 INCR、release 时 DECR，25h TTL 兜底自愈。 */
    public static final String KNOWLEDGE_CONCURRENT = PREFIX + "concurrent:knowledge:";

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
     * 跨会话摘要注入去重键（2026-12-12）：后接 tenantId:userId:sessionId。
     * 首轮 SET NX 成功即注入一次，后续轮次键存在则跳过；短 TTL 到期自动清理。
     */
    public static String summaryInjected(long tenantId, String userId, String sessionId) {
        return SUMMARY_INJECTED + tenantId + ":" + userId + ":" + sessionId;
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

    /** 轮级 token 账本键：按 turnId 分片，跨线程/跨 Pod 汇总同一次对话的用量。 */
    public static String turnToken(long turnId) {
        return TURN_TOKEN + turnId;
    }

    /**
     * 用户日 token 账本键：租户 + 用户 + 日期分桶，天然按天隔离、跨天额度重置。
     *
     * @param tenantId 租户 ID
     * @param userId   用户 ID（租户内唯一）
     * @param dayBucket 日期桶，yyyyMMdd 格式（Asia/Shanghai），如 20261209
     */
    public static String userTokenDay(Long tenantId, String userId, String dayBucket) {
        return USER_TOKEN_DAY + tenantId + ":" + userId + ":" + dayBucket;
    }

    /** replyId 幂等键：一次模型调用的唯一 id，SET NX EX 防重复计数。 */
    public static String tokenReplySeen(String replyId) {
        return TOKEN_REPLY_SEEN + replyId;
    }

    /** 轮级 token 调用明细 LIST 键：按 turnId 分片，收口时读入诊断 usage.calls[]。 */
    public static String turnTokenCalls(long turnId) {
        return TURN_TOKEN_CALLS + turnId;
    }

    /** 轮次取消标志键：按 turnId 分片，SET NX EX 写入、执行方轮询读取（tasks 2.10）。 */
    public static String turnCancel(long turnId) {
        return TURN_CANCEL + turnId;
    }

    /**
     * 知识检索频率计数键（R2）：租户 + 分钟窗口分桶，天然滚动、跨实例合并。
     *
     * @param tenantId    租户 ID（按租户隔离，单租户打满不影响其他租户）
     * @param minuteBucket 分钟桶，{@code System.currentTimeMillis() / 60000}
     * @return Redis 键
     */
    public static String knowledgeRate(long tenantId, long minuteBucket) {
        return KNOWLEDGE_RATE + tenantId + ":" + minuteBucket;
    }

    /**
     * 知识检索并发计数键（R2）：租户维度在途检索数。
     *
     * @param tenantId 租户 ID
     * @return Redis 键
     */
    public static String knowledgeConcurrent(long tenantId) {
        return KNOWLEDGE_CONCURRENT + tenantId;
    }
}
