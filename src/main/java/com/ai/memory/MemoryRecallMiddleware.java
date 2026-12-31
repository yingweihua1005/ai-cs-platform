package com.ai.memory;

import com.ai.common.RedisKeys;
import com.ai.config.AiCsProperties;
import com.ai.entity.LongTermMemory;
import com.ai.service.LongTermMemoryService;
import com.ai.service.MemoryDiagnosticsService;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.agentscope.core.agent.Agent;
import io.agentscope.core.agent.RuntimeContext;
import io.agentscope.core.event.AgentEvent;
import io.agentscope.core.message.Msg;
import io.agentscope.core.message.MsgRole;
import io.agentscope.core.message.TextBlock;
import io.agentscope.core.middleware.MiddlewareBase;
import io.agentscope.core.middleware.ReasoningInput;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Function;
import lombok.extern.slf4j.Slf4j;
import org.springframework.data.redis.core.StringRedisTemplate;
import reactor.core.publisher.Flux;

/**
 * 每轮长期记忆召回注入中间件（M2 + V12 修正，方案 §4 M2-d）。
 *
 * <p><b>接入点</b>：{@code onReasoning} 重建 messages（SDK TaskReminderMiddleware 同范式）。
 * 每轮按当前用户问题做语义召回，命中拼入系统提示词装配区，不进 &lt;user_input&gt;。
 *
 * <p><b>V12 诊断真实化（codex P1-5）</b>：写进 turn.recalledMemoryIds 与 trace.injected_ids 的
 * 是<b>真正拼进模型输入的条目</b>，不再用 ES 原始候选 ID。候选、分数门槛淘汰、回表淘汰
 * （已删/过期/他人）分别记录到 trace，排障时能解释"一次错误回答到底注入了什么"。
 *
 * <p><b>V12 相关性门槛（codex P1-4）</b>：score 低于配置的 minScore 不注入（默认 0 不过滤，
 * 等真实样本校准）；原始排名与分数进 trace，不擅自丢排序。
 *
 * <p><b>V12 故障隔离（codex P1-5 故障分支）</b>：Redis 兜底写失败时嵌套 try/catch 吞掉，
 * 绝不因为诊断写入失败而把异常抛回主对话链。
 *
 * <p><b>降级</b>：embed / ES / DB 任一失败 → 本轮不注入、对话照常，WARN + counter + trace.degrade_reason。
 *
 * <p><b>多实例</b>：无状态；身份从 ctx 解析，命中 id 经 Redis 短 TTL 键传给落库层。
 *
 * @author ai-cs-platform
 */
@Slf4j
public class MemoryRecallMiddleware implements MiddlewareBase {

    /** 注入段起始标记。 */
    private static final String BLOCK_START = "<long_term_memory>\n";

    /** 注入段说明：与系统提示同层，模型可忽略无关项。 */
    private static final String BLOCK_HINT = "以下是关于该用户已记住的长期事实，可用于回答（若与当前问题无关请忽略）：\n";

    /** 注入段结束标记。 */
    private static final String BLOCK_END = "</long_term_memory>";

    private final EmbeddingClient embeddingClient;
    private final EsLtmStore esLtmStore;
    private final LongTermMemoryService memoryService;
    private final MemoryDiagnosticsService diagnosticsService;
    private final AiCsProperties properties;
    private final StringRedisTemplate redisTemplate;
    private final RecalledIdsCodec codec;
    private final ObjectMapper objectMapper;
    private final Counter degradedCounter;

    /**
     * 构造器：注入全部依赖并注册降级计数器。
     */
    public MemoryRecallMiddleware(EmbeddingClient embeddingClient, EsLtmStore esLtmStore,
                                  LongTermMemoryService memoryService,
                                  MemoryDiagnosticsService diagnosticsService,
                                  AiCsProperties properties, StringRedisTemplate redisTemplate,
                                  RecalledIdsCodec codec, MeterRegistry meterRegistry) {
        this.embeddingClient = embeddingClient;
        this.esLtmStore = esLtmStore;
        this.memoryService = memoryService;
        this.diagnosticsService = diagnosticsService;
        this.properties = properties;
        this.redisTemplate = redisTemplate;
        this.codec = codec;
        this.objectMapper = new ObjectMapper();
        this.degradedCounter = meterRegistry.counter("aics.memory.recall.degraded");
    }

    /** order=3：压缩守卫（4）之后、摘要注入（2）之前执行。 */
    @Override
    public int order() {
        return 3;
    }

    /**
     * 每轮推理前的长期记忆召回 + 诊断（order=3）。
     *
     * <p>流程：取最后 USER 文本 → embed → ES kNN（保留分数）→ 分数门槛过滤 → 回表复核 →
     * 真正注入 → 写 trace + Redis 命中 id。任何记忆子系统故障只 WARN + 降级，不阻断对话。
     *
     * @return 事件流；注入成功时返回携带合成消息的新 input
     */
    @Override
    public Flux<AgentEvent> onReasoning(Agent agent, RuntimeContext ctx, ReasoningInput input,
                                        Function<ReasoningInput, Flux<AgentEvent>> next) {
        var memory = com.ai.diagnostic.TurnTrace.from(ctx).child("MEMORY", "长期记忆");
        AiCsProperties.Memory cfg = properties.getMemory();
        if (!Boolean.TRUE.equals(cfg.getEnabled())) {
            memory.finish("OK", "未启用");
            return next.apply(input);
        }
        String userText = lastUserText(input);
        if (userText == null || userText.isBlank()) {
            memory.finish("OK", "无有效输入");
            return next.apply(input);
        }
        userText = com.ai.common.UserInputTag.unwrap(userText);
        if (userText == null || userText.isBlank()) {
            memory.finish("OK", "无有效输入");
            return next.apply(input);
        }
        ToolIdentity identity = null;
        long startNanos = System.nanoTime();
        try {
            identity = ToolIdentity.from(ctx);
            String recallKey = RedisKeys.recalledIds(identity.userId(), identity.sessionId());
            float[] vector = embeddingClient.embed(userText);
            List<EsLtmStore.ScoredHit> hits = esLtmStore.searchWithScores(
                    identity.tenantId(), identity.userId(), vector, cfg.getTopK());

            List<Map<String, Object>> rejected = new ArrayList<>();
            var passed = filterScores(cfg, hits, rejected);
            List<Long> candidates = passed.stream().map(EsLtmStore.ScoredHit::id).toList();
            List<LongTermMemory> memories = memoryService.getByIds(
                    candidates, identity.tenantId(), identity.userId());

            // 2) 回表淘汰：ES 命中但 MySQL 已删/过期/他人 → 记原因，不进注入
            Set<Long> survived = new HashSet<>();
            for (LongTermMemory m : memories) {
                survived.add(m.getId());
            }
            for (EsLtmStore.ScoredHit hit : passed) {
                if (!survived.contains(hit.id())) {
                    rejected.add(reason(hit.id(), "DB_RECHECK", hit.score()));
                }
            }

            // 3) 写 trace：候选/淘汰/真正注入分开记录（诊断写失败不能影响主链）
            List<Long> injectedIds = memories.stream().map(LongTermMemory::getId).toList();
            int latencyMs = (int) ((System.nanoTime() - startNanos) / 1_000_000L);
            writeTrace(identity, candidates, rejected, injectedIds, latencyMs, null);

            // 4) 命中 id 走 Redis 跨线程传递：只写真正注入的 id
            safeSet(recallKey, injectedIds.isEmpty() ? "[]" : codec.encode(injectedIds));
            memory.attr("candidates", hits.size()).attr("memoryCount", memories.size())
                    .finish("OK", memories.isEmpty() ? "未命中" : "已注入");
            if (memories.isEmpty()) {
                return next.apply(input);
            }
            Msg reminder = Msg.builder()
                    .role(MsgRole.USER)
                    .name("system")
                    .content(TextBlock.builder().text(render(memories)).build())
                    .metadata(Map.of(Msg.METADATA_SYNTHETIC, true))
                    .build();
            List<Msg> messages = input.messages() != null
                    ? new ArrayList<>(input.messages()) : new ArrayList<>();
            messages.add(reminder);
            log.info("长期记忆召回注入：tenant={} user={} candidates={} injected={}",
                    identity.tenantId(), identity.userId(), hits.size(), injectedIds.size());
            return next.apply(new ReasoningInput(messages, input.tools(), input.options()));
        } catch (Exception e) {
            // 记忆子系统故障降级：本轮不注入但对话照常
            memory.finish("FAILED", "召回降级");
            degradedCounter.increment();
            log.warn("长期记忆召回降级（本轮不注入）：{}", e.getMessage());
            if (identity != null) {
                // 诊断兜底写也必須被隔离：Redis 持续故障时不得把异常抛回主链
                safeSet(RedisKeys.recalledIds(identity.userId(), identity.sessionId()), "[]");
                writeTrace(identity, List.of(), List.of(), List.of(),
                        (int) ((System.nanoTime() - startNanos) / 1_000_000L),
                        safeDegradeReason(e));
            }
            return next.apply(input);
        }
    }

    /** Redis 命中 id 写入：失败只 WARN，绝不外抛（codex P1-5 故障分支修复）。 */
    private void safeSet(String key, String value) {
        try {
            redisTemplate.opsForValue().set(key, value == null ? "[]" : value, Duration.ofMinutes(5));
        } catch (Exception e) {
            log.warn("召回诊断 Redis 写入失败（不影响对话）：{}", e.getMessage());
        }
    }

    /** 构造一条淘汰原因记录（id + reason + score），避免把正文写进诊断。 */
    private static Map<String, Object> reason(long id, String why, double score) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("id", id);
        m.put("reason", why);
        m.put("score", score);
        return m;
    }

    /** 写诊断 trace：委托 service 层（架构门禁），DB 故障由 service 内部吞掉。 */
    private void writeTrace(ToolIdentity identity, List<Long> candidates,
                            List<Map<String, Object>> rejected, List<Long> injected,
                            int latencyMs, String degradeReason) {
        diagnosticsService.recordRecall(identity.tenantId(), identity.userId(), identity.sessionId(),
                toJson(candidates), toJson(rejected), toJson(injected), "[]", 0,
                latencyMs, degradeReason);
    }

    /** 对象转 JSON 字符串；失败返回 "[]" 保底。 */
    private String toJson(Object value) {
        try {
            return objectMapper.writeValueAsString(value);
        } catch (Exception e) {
            return "[]";
        }
    }

    /** 降级原因脱敏：只取类名与短消息，不含正文。 */
    private static String safeDegradeReason(Exception e) {
        String msg = e.getMessage() == null ? "" : e.getMessage();
        return e.getClass().getSimpleName() + ":" + (msg.length() > 80 ? msg.substring(0, 80) : msg);
    }

    /** 取最后一条 USER 消息文本作为召回 query。 */
    private static String lastUserText(ReasoningInput input) {
        List<Msg> messages = input.messages();
        if (messages == null || messages.isEmpty()) {
            return null;
        }
        for (int i = messages.size() - 1; i >= 0; i--) {
            Msg m = messages.get(i);
            if (m.getRole() == MsgRole.USER) {
                return m.getTextContent();
            }
        }
        return null;
    }

    /** 注入段文本格式：与 sysPrompt 同层，不进 user_input 语义。 */
    private static String render(List<LongTermMemory> memories) {
        StringBuilder sb = new StringBuilder(BLOCK_START).append(BLOCK_HINT);
        for (LongTermMemory m : memories) {
            sb.append("- ").append(m.getContent()).append('\n');
        }
        return sb.append(BLOCK_END).toString();
    }

    /** 低于阈值的候选不注入，仍记入本轮筛选依据。 */
    private List<EsLtmStore.ScoredHit> filterScores(AiCsProperties.Memory cfg, List<EsLtmStore.ScoredHit> hits,
                                                     List<Map<String, Object>> rejected) {
        // 1) 分数门槛：低于阈值不注入，但保留记录供诊断与阈值校准
        float minScore = cfg.getMinScore() == null ? 0.0F : cfg.getMinScore();
        List<EsLtmStore.ScoredHit> passed = new ArrayList<>();
        for (EsLtmStore.ScoredHit hit : hits) {
            if (hit.score() < minScore) {
                rejected.add(reason(hit.id(), "LOW_SCORE", hit.score()));
            } else {
                passed.add(hit);
            }
        }
        return passed;
    }
}
