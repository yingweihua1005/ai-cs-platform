package com.ai.memory;

import com.ai.common.RedisKeys;
import com.ai.config.AiCsProperties;
import com.ai.entity.LongTermMemory;
import com.ai.service.LongTermMemoryService;
import io.agentscope.core.agent.Agent;
import io.agentscope.core.agent.RuntimeContext;
import io.agentscope.core.event.AgentEvent;
import io.agentscope.core.message.Msg;
import io.agentscope.core.message.MsgRole;
import io.agentscope.core.message.TextBlock;
import io.agentscope.core.middleware.MiddlewareBase;
import io.agentscope.core.middleware.ReasoningInput;
import io.agentscope.harness.agent.middleware.HarnessRuntimeMiddleware;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.function.Function;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.data.redis.core.StringRedisTemplate;
import reactor.core.publisher.Flux;

/**
 * 每轮长期记忆召回注入中间件（M2 核心，方案 §4 M2-d）。
 *
 * <p><b>接入点</b>：{@code onReasoning} 重建 messages——SDK 自带 {@code TaskReminderMiddleware}
 * 用同一范式注入 synthetic 消息。注入走每轮动态的 middleware，而非构造期固定的 sysPrompt，
 * 才能按"当前用户问题"做语义召回。
 *
 * <p><b>降级</b>：embed / ES / DB 任一失败 → 本轮不注入、对话照常（记忆是增强不是阻断），
 * WARN + Micrometer 指标，绝不把记忆子系统故障传染到主对话。
 *
 * <p><b>多实例</b>：无状态；身份从 ctx 解析（tenantId:userId）；命中 id 通过
 * {@code ctx.put("aics.recalledMemoryIds", ids)} 带出，由 streamPrimary 落 turn 表。
 *
 * @author ai-cs-platform
 */
@Slf4j
@RequiredArgsConstructor
public class MemoryRecallMiddleware implements HarnessRuntimeMiddleware {

    private final EmbeddingClient embeddingClient;
    private final EsLtmStore esLtmStore;
    private final LongTermMemoryService memoryService;
    private final AiCsProperties properties;
    private final StringRedisTemplate redisTemplate;
    private final RecalledIdsCodec codec;

    /**
     * order=3：压缩守卫（4）之后、摘要注入（2）之前执行。
     *
     * <p>SDK 语义是 order 越大越先执行，故 3 < 4 意味着本中间件确实在压缩之后注入——
     * 召回的记忆原文不会被本轮摘要改写，也不会被 keep-tokens 保留带挤出去。
     */
    @Override
    public int order() {
        return 3;
    }

    /**
     * 每轮推理前的长期记忆召回注入（order=3，在压缩守卫之后执行）。
     *
     * <p>取最后一条用户消息 → embed → ES kNN 召回 → 命中拼入系统提示词装配区
     * （不进 &lt;user_input&gt;）；命中 id 经 Redis 短 TTL 键跨线程/跨实例传给落库与面板。
     * 记忆子系统任何故障（ES 不可达、embed 失败）只记 WARN 并原样放行，主链照常回答。
     */
    @Override
    public Flux<AgentEvent> onReasoning(Agent agent, RuntimeContext ctx, ReasoningInput input,
                                        Function<ReasoningInput, Flux<AgentEvent>> next) {
        AiCsProperties.Memory cfg = properties.getMemory();
        if (!Boolean.TRUE.equals(cfg.getEnabled())) {
            return next.apply(input);
        }
        String userText = lastUserText(input);
        if (userText == null || userText.isBlank()) {
            return next.apply(input);
        }
        // 结构隔离适配（tasks §5.3）：streamPrimary 现在把用户原文包进 <user_input> 标签，
        // 召回 query 必须取标签内原文，否则标签符号会污染 embedding 向量
        userText = com.ai.common.UserInputTag.unwrap(userText);
        if (userText == null || userText.isBlank()) {
            return next.apply(input);
        }
        ToolIdentity identity = null;
        try {
            identity = ToolIdentity.from(ctx);
            // 命中 id 走 Redis 跨线程传递：SDK 会复制 RuntimeContext，ctx.put 读不回来；
            // 用 sessionId 维度的短 TTL 键，streamPrimary 收敛后读取并删除。
            String recallKey = RedisKeys.recalledIds(identity.userId(), identity.sessionId());
            float[] vector = embeddingClient.embed(userText);
            List<Long> ids = esLtmStore.search(identity.tenantId(), identity.userId(), vector, cfg.getTopK());
            if (ids.isEmpty()) {
                redisTemplate.opsForValue().set(recallKey, "[]", Duration.ofMinutes(5));
                return next.apply(input);
            }

            List<LongTermMemory> memories = memoryService.getByIds(
                    ids, identity.tenantId(), identity.userId());
            String encoded = codec.encode(ids);
            redisTemplate.opsForValue().set(recallKey, encoded == null ? "[]" : encoded,
                    Duration.ofMinutes(5));
            if (memories.isEmpty()) {
                return next.apply(input);
            }
            String block = render(memories);

            Msg reminder = Msg.builder()
                    .role(MsgRole.USER)
                    .name("system")
                    .content(TextBlock.builder().text(block).build())
                    .metadata(Map.of(Msg.METADATA_SYNTHETIC, true))
                    .build();
            List<Msg> messages = input.messages() != null
                    ? new ArrayList<>(input.messages()) : new ArrayList<>();
            messages.add(reminder);
            log.info("长期记忆召回注入：tenant={} user={} hits={}",
                    identity.tenantId(), identity.userId(), ids.size());
            return next.apply(new ReasoningInput(messages, input.tools(), input.options()));
        } catch (Exception e) {
            // 记忆子系统故障降级：本轮不注入但对话照常
            log.warn("长期记忆召回降级（本轮不注入）：{}", e.getMessage());
            if (identity != null) {
                redisTemplate.opsForValue().set(
                        RedisKeys.recalledIds(identity.userId(), identity.sessionId()),
                        "[]", Duration.ofMinutes(5));
            }
            return next.apply(input);
        }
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

    /** 注入段的文本格式：与 sysPrompt 同层，不进 user_input 语义。 */
    private static String render(List<LongTermMemory> memories) {
        StringBuilder sb = new StringBuilder("<long_term_memory>\n")
                .append("以下是关于该用户已记住的长期事实，可用于回答（若与当前问题无关请忽略）：\n");
        for (LongTermMemory m : memories) {
            sb.append("- ").append(m.getContent()).append('\n');
        }
        return sb.append("</long_term_memory>").toString();
    }
}
