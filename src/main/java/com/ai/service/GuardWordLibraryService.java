package com.ai.service;

import com.ai.common.RedisKeys;
import com.ai.config.AiCsProperties;
import com.ai.entity.GuardWordHit;
import com.ai.entity.GuardWordVersion;
import com.ai.guard.GuardHit;
import com.ai.guard.GuardWordMatcher;
import com.ai.guard.RuleAction;
import com.ai.guard.WordEntry;
import com.ai.guard.WordLibrary;
import com.ai.repository.GuardWordHitRepository;
import com.ai.repository.GuardWordRepository;
import com.ai.repository.GuardWordVersionRepository;
import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;
import java.time.LocalDateTime;
import java.util.List;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import lombok.extern.slf4j.Slf4j;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.listener.ChannelTopic;
import org.springframework.data.redis.listener.RedisMessageListenerContainer;
import org.springframework.stereotype.Service;

/**
 * 敏感词库服务：DB 事实源 → 本地 AC 自动机快照 → 双保险热更新（守卫增强 D-GM-5）。
 *
 * <p><b>架构位置</b>：实现 {@link WordLibrary} 接口供 guard 包消费——词库加载需要
 * repository / Redis，按 ArchUnit 门禁只能放 service 层；guard 包只认接口与不可变快照。
 *
 * <p><b>失效机制（双保险，多实例一致）</b>：
 * <ol>
 *   <li><b>Redis PUBLISH {@code aics:guard:word:refresh}</b>：管理 API 改词后广播，
 *       各实例监听后立即重建自动机并原子换引用——秒级生效；</li>
 *   <li><b>60s 版本轮询兜底</b>：广播丢失（网络抖动 / 实例重启窗口）场景下，
 *       轮询比对 DB 最大版本号与本地版本，不一致即重建——最终一致收敛。</li>
 * </ol>
 * 版本号比对幂等：多实例并发重建无竞态（自动机对象整体原子替换，不存在半新半旧状态）；
 * 双实例同时重建最多浪费一次构建，行为结果一致。
 *
 * <p><b>降级行为</b>（design §9）：运行期刷新失败（DB 抖动）保留当前缓存 + 指标告警，
 * 下次轮询重试——旧词库仍是有效防线，不因配置刷新失败而中断拦截；
 * 启动期加载失败则随 Spring 启动失败（fail-fast，配置错误必须上线前暴露）。
 *
 * <p><b>命中共表</b>：Micrometer 指标是实例级的，跨实例聚合必须落共享存储（多实例商规），
 * {@link #recordHits} 把每次词条命中写 {@code guard_word_hit} 并同步计数指标，
 * 运营「每周命中分布」聚合查询以此为数据源。
 *
 * @author ai-cs-platform
 */
@Slf4j
@Service
public class GuardWordLibraryService implements WordLibrary {

    /** 词库事实源 repository（全量加载启用词条）。 */
    private final GuardWordRepository wordRepository;

    /** 版本审计 repository（当前最大版本号查询——轮询兜底的比较基准）。 */
    private final GuardWordVersionRepository versionRepository;

    /** 命中共表 repository（运营聚合查询的数据源）。 */
    private final GuardWordHitRepository hitRepository;

    /** Redis 客户端（热更新广播 PUBLISH）。 */
    private final StringRedisTemplate redisTemplate;

    /** Redis 订阅容器（注册词库刷新频道监听）。 */
    private final RedisMessageListenerContainer listenerContainer;

    /** 平台配置（轮询间隔等）。 */
    private final AiCsProperties properties;

    /** 指标注册表。 */
    private final MeterRegistry meterRegistry;

    /** 当前生效的自动机快照：原子引用整体替换，读路径无锁（WordLibrary 契约）。 */
    private final AtomicReference<GuardWordMatcher> matcherRef =
            new AtomicReference<>(GuardWordMatcher.empty());

    /**
     * 版本轮询调度器（单线程 daemon；@PreDestroy 关闭，不泄漏线程）。
     */
    private ScheduledThreadPoolExecutor pollExecutor;

    /**
     * 构造注入：全部依赖显式声明（禁止字段注入，CONSTITUTION §7.1）。
     */
    public GuardWordLibraryService(GuardWordRepository wordRepository,
                                   GuardWordVersionRepository versionRepository,
                                   GuardWordHitRepository hitRepository,
                                   StringRedisTemplate redisTemplate,
                                   RedisMessageListenerContainer listenerContainer,
                                   AiCsProperties properties,
                                   MeterRegistry meterRegistry) {
        this.wordRepository = wordRepository;
        this.versionRepository = versionRepository;
        this.hitRepository = hitRepository;
        this.redisTemplate = redisTemplate;
        this.listenerContainer = listenerContainer;
        this.properties = properties;
        this.meterRegistry = meterRegistry;
    }

    /**
     * 启动期初始化：全量加载建快照 + 注册广播监听 + 启动版本轮询兜底。
     *
     * <p>加载失败（DB 不可达）抛异常 → Spring 启动失败：词库是内容安全的闸门，
     * 没有它守卫只剩注入正则，属「关键配置缺失静默降级」红线，必须 fail-fast。
     */
    @PostConstruct
    public void init() {
        // 1) 启动全量构建（fail-fast：失败即启动失败）
        long version = refresh("startup");
        // 2) 广播监听：收到 refresh 消息即重建（幂等，本实例发布的消息自己收到也无害）。
        //    注意：这里不再注册无 tag 的总计数器——Prometheus 要求同名 meter 的 tag key
        //    集合一致，先注册无 tag 序列会让后续 {category, action} 带 tag 注册全部被
        //    静默拒绝（E2E 实测 WARN + no-op，DB 照落而指标丢失）。总量在 PromQL 用
        //    sum(aics_guard_word_hit_total) 聚合即可。
        //    MessageListener 用匿名类而非 lambda（接口含默认方法，非函数式接口）
        listenerContainer.addMessageListener(new org.springframework.data.redis.connection.MessageListener() {
            @Override
            public void onMessage(org.springframework.data.redis.connection.Message message,
                                  byte[] pattern) {
                try {
                    refresh("redis-broadcast");
                } catch (Exception e) {
                    // 广播触发的刷新失败不致命：轮询兜底会收敛，这里只留证据
                    // （堆栈全量落日志：TooManyResultsException 这类只在类名里看不出根因）
                    log.warn("词库广播刷新失败（等轮询兜底）：{}", e.getClass().getSimpleName(), e);
                }
            }
        }, new ChannelTopic(RedisKeys.GUARD_WORD_REFRESH_CHANNEL));
        // 3) 版本轮询兜底：60s（可配）比对 DB 版本与本地版本，丢失的广播靠它收敛
        long pollMs = properties.getGuard().getWordRefreshPollMs() == null
                ? 60_000L : properties.getGuard().getWordRefreshPollMs();
        pollExecutor = new ScheduledThreadPoolExecutor(1, namedDaemonFactory());
        pollExecutor.scheduleWithFixedDelay(this::pollAndRefreshIfStale,
                pollMs, pollMs, TimeUnit.MILLISECONDS);
        log.info("词库服务就绪：version={} words={}（广播 + {}ms 轮询双保险）",
                version, matcherRef.get().entryCount(), pollMs);
    }

    /** 停机收口：关轮询线程（daemon 线程本身不阻止 JVM 退出，显式关闭是为了优雅停机语义）。 */
    @PreDestroy
    public void shutdown() {
        if (pollExecutor != null) {
            pollExecutor.shutdown();
        }
    }

    /**
     * 全量重建词库快照并原子替换（幂等：同版本重复构建结果一致）。
     *
     * <p>流程：读版本审计表最大版本 → 读全部启用词条 → 转契约对象 → 构建自动机 →
     * 原子换引用。构建期旧快照继续服务读路径，零停顿。
     *
     * @param reason 触发原因（startup / redis-broadcast / poll），进日志便于排查热更新链路
     * @return 本次加载到的词库版本号
     */
    public long refresh(String reason) {
        // 1) 版本号：取审计表最大版本（没有行则 0 = 空库合法状态）
        long dbVersion = currentDbVersion();
        // 2) 全量启用词条 → 契约对象（排序稳定，多实例构建结果可复现）
        List<WordEntry> entries = wordRepository.loadEnabledWords().stream()
                .map(w -> new WordEntry(w.getCategory(), w.getWord(),
                        "FUZZY".equalsIgnoreCase(w.getMatchMode()),
                        RuleAction.valueOf(w.getAction())))
                .toList();
        // 3) 构建新自动机（构建期异常向上抛：startup 期启动失败；运行期由调用方降级处理）
        GuardWordMatcher next = new GuardWordMatcher(entries, dbVersion);
        // 4) 原子替换：读路径无锁拿到完整旧快照或完整新快照，无中间态
        // 读词条期间若版本变化，不能用旧版本号标记新词库。保留旧快照等待下一次刷新。
        if (currentDbVersion() != dbVersion) {
            throw new IllegalStateException("构建时词库版本变化，拒绝发布不一致快照");
        }
        matcherRef.updateAndGet(current -> current.version() > dbVersion ? current : next);
        log.info("词库快照重建完成：reason={} version={} entries={} skipped={}",
                reason, dbVersion, next.entryCount(), next.skippedEntryCount());
        return dbVersion;
    }

    /**
     * 轮询兜底：DB 版本 ≠ 本地版本才重建（幂等比较，多数轮询周期零成本）。
     *
     * <p>任何异常都吞掉只记 WARN：轮询是兜底路径，绝不能因 DB 抖动把调度线程打死
     * （scheduleWithFixedDelay 的任务抛异常会终止后续调度，必须全量 catch）。
     */
    private void pollAndRefreshIfStale() {
        try {
            long local = matcherRef.get().version();
            long db = currentDbVersion();
            if (db != local) {
                log.info("词库版本落后（本地={} DB={}），轮询兜底触发重建", local, db);
                refresh("poll");
            }
        } catch (Exception e) {
            // 降级：保留当前缓存 + 告警，下个周期重试（design §9：旧词库仍是有效防线）
            log.warn("词库版本轮询失败（保留当前缓存，下轮重试）：{}", e.getClass().getSimpleName());
            meterRegistry.counter("aics.guard.word.refresh.failure").increment();
        }
    }

    /**
     * 查询当前 DB 最大词库版本号；审计表为空（空库）返回 0。
     *
     * <p>返回基本类型 long（非 Long）：调用方 refresh/pollAndRefreshIfStale 均按值比较，
     * 不存在 null 语义；DB 列 NOT NULL，防御性兜底空值为 0。
     */
    private long currentDbVersion() {
        // 不用 selectOne：MP 新版 SELECT_ONE 语句对 last("LIMIT 1") 的处理与 selectList
        // 语义不一致（E2E 实测审计表 2 行时抛 TooManyResultsException），selectList + 取首行
        // 行为确定且与 LIMIT 1 兼容
        List<GuardWordVersion> rows = versionRepository.getBaseMapper().selectList(
                new LambdaQueryWrapper<GuardWordVersion>()
                        .orderByDesc(GuardWordVersion::getVersion)
                        .last("LIMIT 1"));
        if (rows.isEmpty()) {
            return 0L;
        }
        // 实体字段是包装类型 Long；DB 列 NOT NULL 下不会为 null，此处显式拆箱兜底 0
        Long raw = rows.get(0).getVersion();
        return raw == null ? 0L : raw.longValue();
    }

    /**
     * 记录一轮的词条命中（输入侧 / 输出复检侧共用入口）。
     *
     * <p>只处理真正的词条命中（{@code GuardHit#word} 非空；正则规则命中 word 为空直接跳过）。
     * 每条命中：同步递增实例指标 + 异步语义落 {@code guard_word_hit} 共表（跨实例聚合）。
     * <b>观测绝不阻断业务</b>：落库失败只记 WARN，调用方（轮次链路）无感。
     *
     * @param turnId  轮次 ID（0 = 无轮次上下文，如单测）
     * @param hitSide 命中侧：INPUT 输入侧 / OUTPUT 输出复检侧
     * @param hits    守卫决策携带的命中列表（正则命中与词条命中混在一起，这里过滤词条项）
     */
    public void recordHits(long turnId, String hitSide, List<GuardHit> hits) {
        if (hits == null || hits.isEmpty()) {
            return;
        }
        for (GuardHit hit : hits) {
            // 非词条命中（yml 正则规则）没有词库统计语义，跳过
            if (hit.word() == null || hit.word().isBlank()) {
                continue;
            }
            // 实例级指标：Micrometer 双 tag，Prometheus 抓取后可按类目/动作聚合
            Counter.builder("aics.guard.word.hit.total")
                    .tag("category", hit.category() == null ? "unknown" : hit.category())
                    .tag("action", hit.action() == null ? "UNKNOWN" : hit.action().name())
                    .register(meterRegistry)
                    .increment();
            // 跨实例聚合事实源：落共表。观测数据失败不阻断轮次（与诊断节点同降级哲学）
            try {
                GuardWordHit row = new GuardWordHit();
                row.setWord(hit.word());
                row.setCategory(hit.category() == null ? "unknown" : hit.category());
                row.setAction(hit.action() == null ? "UNKNOWN" : hit.action().name());
                row.setMatchMode(Boolean.TRUE.equals(hit.fuzzy()) ? "FUZZY" : "EXACT");
                row.setTurnId(turnId > 0 ? turnId : null);
                row.setHitSide(hitSide);
                row.setCreatedAt(LocalDateTime.now());
                hitRepository.save(row);
            } catch (Exception e) {
                log.warn("词库命中共表落库失败（不影响轮次）：word={} err={}",
                        hit.word(), e.getClass().getSimpleName());
            }
        }
    }

    /**
     * 词库命中分布聚合（运营「哪些词是真闸门 / 误杀率」视图的数据出口）。
     *
     * <p>时间范围 + 侧别过滤后全量拉取内存聚合——命中共表量级（每轮最多几条）
     * 远未到需要 SQL GROUP BY 的规模；量级上来后（每周 >10 万行）再下沉为聚合 SQL。
     *
     * @param sinceStart 起始时间（含）
     * @param sinceEnd   结束时间（含）
     * @param hitSide    命中侧过滤；null = 全部侧别
     * @return 聚合行列表（word/category/action 维度组合，各带命中次数）
     */
    public List<WordHitAgg> aggregateHits(LocalDateTime sinceStart, LocalDateTime sinceEnd,
                                          String hitSide) {
        LambdaQueryWrapper<GuardWordHit> wrapper = new LambdaQueryWrapper<GuardWordHit>()
                .ge(GuardWordHit::getCreatedAt, sinceStart)
                .le(GuardWordHit::getCreatedAt, sinceEnd)
                .eq(hitSide != null && !hitSide.isBlank(), GuardWordHit::getHitSide, hitSide);
        // 内存聚合：以 (word, category, action) 为 key 计数（TreeMap 保证输出稳定可读）
        java.util.Map<String, long[]> agg = new java.util.TreeMap<>();
        for (GuardWordHit h : hitRepository.list(wrapper)) {
            String key = h.getWord() + "|" + h.getCategory() + "|" + h.getAction();
            long[] slot = agg.computeIfAbsent(key, k -> new long[1]);
            slot[0]++;
        }
        return agg.entrySet().stream()
                .map(e -> {
                    String[] parts = e.getKey().split("\\|", 3);
                    return new WordHitAgg(parts[0], parts[1], parts[2], e.getValue()[0]);
                })
                .toList();
    }

    /** 聚合行载体：词条 + 类目 + 动作 + 次数（管理 API 的分布查询响应体）。 */
    public record WordHitAgg(String word, String category, String action, long count) {
    }

    /** daemon 线程工厂：线程名固定便于排障；daemon 不阻止 JVM 退出。 */
    private static ThreadFactory namedDaemonFactory() {
        AtomicLong seq = new AtomicLong();
        return r -> {
            Thread t = new Thread(r, "guard-word-poll-" + seq.incrementAndGet());
            t.setDaemon(true);
            return t;
        };
    }

    // ---- WordLibrary 接口实现（guard 包消费的读路径，无锁） ----

    /**
     * 取当前自动机快照（热更新期间返回完整旧快照或完整新快照，无中间态）。
     *
     * @return 当前自动机（不为 null）
     */
    @Override
    public GuardWordMatcher current() {
        return matcherRef.get();
    }
}
