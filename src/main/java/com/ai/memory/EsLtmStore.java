package com.ai.memory;

import co.elastic.clients.elasticsearch.ElasticsearchClient;
import co.elastic.clients.elasticsearch._types.FieldValue;
import co.elastic.clients.elasticsearch._types.KnnQuery;
import co.elastic.clients.elasticsearch._types.mapping.DenseVectorProperty;
import co.elastic.clients.elasticsearch._types.mapping.Property;
import co.elastic.clients.elasticsearch._types.mapping.TypeMapping;
import co.elastic.clients.elasticsearch._types.query_dsl.Query;
import co.elastic.clients.elasticsearch.core.IndexRequest;
import co.elastic.clients.elasticsearch.core.SearchResponse;
import co.elastic.clients.elasticsearch.core.search.Hit;
import co.elastic.clients.elasticsearch.indices.CreateIndexRequest;
import co.elastic.clients.json.jackson.JacksonJsonpMapper;
import co.elastic.clients.transport.ElasticsearchTransport;
import co.elastic.clients.transport.rest_client.RestClientTransport;
import com.ai.config.AiCsProperties;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.annotation.PostConstruct;
import java.io.IOException;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.apache.http.HttpHost;
import org.elasticsearch.client.RestClient;
import org.springframework.stereotype.Component;

/**
 * 长期记忆向量索引（M2）：ES 派生索引的 bootstrap / upsert / kNN 召回。
 *
 * <p><b>职责边界</b>：ES 是 MySQL 事实源的<b>派生索引</b>，随时可按事实源全量重建；
 * 本类绝不作为记忆的权威存储，写路径先落 MySQL 再 upsert ES（失败留 PENDING 由补偿任务重试）。
 *
 * <p><b>过滤语义</b>：租户/用户/状态/过期四类过滤全部下推到 ES kNN 的 filter 内，
 * 不放进应用层后置过滤——后置过滤会让 topK 被无效命中挤占（召回数量不足）。
 * "未过期"= {@code expires_at} 不存在或大于当前时间，二者用 bool should 表达。
 *
 * <p><b>多实例</b>：ES 客户端无状态单例；索引 bootstrap 幂等（exists → create），
 * 多 Pod 同时启动时并发 create 的竞争用「已存在则忽略」处理，不依赖进程内锁。
 *
 * @author ai-cs-platform
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class EsLtmStore {

    /** ES 状态码：bad request（索引已存在时 create 返回 400，多 Pod 并发 bootstrap 视为成功）。 */
    private static final int ES_STATUS_BAD_REQUEST = 400;

    /** ES 状态码：not found（delete 目标不存在视为幂等成功）。 */
    private static final int ES_STATUS_NOT_FOUND = 404;

    /** ES 索引已存在错误消息片段：多 Pod 并发 bootstrap 的幂等判定依据。 */
    private static final String ES_MSG_ALREADY_EXISTS = "already exists";

    private final AiCsProperties properties;
    private final ObjectMapper objectMapper;

    /** ES 官方客户端（8.x 兼容服务端 8.17.4）。 */
    private ElasticsearchClient client;

    /** 当前索引名（配置）。 */
    private String index;

    /** 启动初始化：按配置创建 ES 8.x 客户端与索引名；连通性与索引幂等创建在 probe 阶段 fail-fast。 */
    @PostConstruct
    public void init() {
        AiCsProperties.Memory cfg = properties.getMemory();
        this.index = cfg.getEsIndex();
        RestClient restClient = RestClient.builder(HttpHost.create(cfg.getEsBaseUrl())).build();
        ElasticsearchTransport transport = new RestClientTransport(restClient, new JacksonJsonpMapper(objectMapper));
        this.client = new ElasticsearchClient(transport);
        log.info("EsLtmStore 就绪：index={}（bootstrap 由 probe 阶段执行）", index);
    }

    /**
     * 启动探活：ping ES + 幂等创建索引。ES 不可达或索引创建失败即抛异常 → 启动失败（fail-fast）。
     */
    public void probeAndBootstrap() {
        try {
            boolean ping = client.ping().value();
            if (!ping) {
                throw new IllegalStateException("ES ping 返回 false");
            }
            boolean exists = client.indices().exists(b -> b.index(index)).value();
            if (!exists) {
                DenseVectorProperty vectorProp = DenseVectorProperty.of(d -> d
                        .dims(properties.getMemory().getEmbeddingDims())
                        .index(true)
                        .similarity(co.elastic.clients.elasticsearch._types.mapping
                                .DenseVectorSimilarity.Cosine));
                TypeMapping mapping = TypeMapping.of(m -> m
                        .properties("memory_id", Property.of(p -> p.keyword(k -> k)))
                        .properties("tenant_id", Property.of(p -> p.long_(l -> l)))
                        .properties("user_id", Property.of(p -> p.keyword(k -> k)))
                        .properties("content", Property.of(p -> p.text(t -> t)))
                        .properties("status", Property.of(p -> p.keyword(k -> k)))
                        .properties("expires_at", Property.of(p -> p.date(d -> d)))
                        .properties("embedding_model", Property.of(p -> p.keyword(k -> k)))
                        .properties("embedding", Property.of(p -> p.denseVector(vectorProp))));
                CreateIndexRequest request = CreateIndexRequest.of(b -> b
                        .index(index)
                        .mappings(mapping));
                try {
                    client.indices().create(request);
                    log.info("ES 索引已创建：{}", index);
                } catch (co.elastic.clients.elasticsearch._types.ElasticsearchException e) {
                    // 多 Pod 并发 bootstrap：另一个实例刚创建完毕，视为成功
                    if (e.status() != ES_STATUS_BAD_REQUEST || !String.valueOf(e.getMessage()).contains(ES_MSG_ALREADY_EXISTS)) {
                        throw e;
                    }
                    log.info("ES 索引已由其他实例创建：{}", index);
                }
            }
            client.indices().refresh(b -> b.index(index));
            log.info("ES 探活 + 索引 bootstrap 成功：{}", index);
        } catch (IOException e) {
            throw new IllegalStateException("ES bootstrap 失败：" + e.getMessage(), e);
        }
    }

    /**
     * upsert 一条记忆向量。{@code _id = memory_id} 保证重复写入幂等（补偿任务重推不会产生重复文档）。
     */
    public void upsert(long memoryId, long tenantId, String userId, String content, String status,
                       LocalDateTime expiresAt, String embeddingModel, float[] vector) {
        try {
            Map<String, Object> source = new java.util.HashMap<>();
            source.put("memory_id", memoryId);
            source.put("tenant_id", tenantId);
            source.put("user_id", userId);
            source.put("content", content);
            source.put("status", status);
            if (expiresAt != null) {
                source.put("expires_at", expiresAt.toInstant(ZoneOffset.UTC).toString());
            }
            source.put("embedding_model", embeddingModel);
            List<Float> boxed = new ArrayList<>(vector.length);
            for (float f : vector) {
                boxed.add(f);
            }
            source.put("embedding", boxed);

            client.index(IndexRequest.of(b -> b
                    .index(index)
                    .id(String.valueOf(memoryId))
                    // 蒸馏确认写入后，新会话即可检索该条目。
                    .refresh(co.elastic.clients.elasticsearch._types.Refresh.WaitFor)
                    .document(source)));
        } catch (IOException e) {
            throw new EsLtmException("upsert 失败: " + e.getMessage(), e);
        }
    }

    /** 删除一条记忆向量（合规删除/停用清理时调用）。文档不存在视作已删除，幂等。 */
    public void delete(long memoryId) {
        try {
            client.delete(b -> b.index(index).id(String.valueOf(memoryId)));
        } catch (co.elastic.clients.elasticsearch._types.ElasticsearchException e) {
            if (e.status() != ES_STATUS_NOT_FOUND) {
                throw new EsLtmException("delete 失败: " + e.getMessage(), e);
            }
        } catch (IOException e) {
            throw new EsLtmException("delete 失败: " + e.getMessage(), e);
        }
    }

    /**
     * kNN 语义召回：租户 + 用户 + ACTIVE + 未过期过滤全部下推 ES。
     *
     * @return 命中的 memory_id 列表（按相似度排序，已截取 topK）；分数由 {@link #searchWithScores} 提供
     */
    public List<Long> search(long tenantId, String userId, float[] vector, int topK) {
        return searchWithScores(tenantId, userId, vector, topK).stream()
                .map(ScoredHit::id).toList();
    }

    /**
     * 带分数的 kNN 召回（V12，codex P1-4/5）：保留 ES 原始排名与 score，供相关性门槛过滤与诊断。
     *
     * <p>不在这里做分数过滤——阈值需按真实样本校准，且被过滤的候选要进诊断 trace，
     * 故过滤决策留给调用方（MemoryRecallMiddleware），本类只如实返回。
     *
     * @return 命中列表，顺序即相似度从高到低
     */
    public List<ScoredHit> searchWithScores(long tenantId, String userId, float[] vector, int topK) {
        List<Float> boxed = new ArrayList<>(vector.length);
        for (float f : vector) {
            boxed.add(f);
        }
        Query tenantFilter = Query.of(q -> q.term(t -> t.field("tenant_id").value(FieldValue.of(tenantId))));
        Query userFilter = Query.of(q -> q.term(t -> t.field("user_id").value(FieldValue.of(userId))));
        Query activeFilter = Query.of(q -> q.term(t -> t.field("status").value(FieldValue.of("ACTIVE"))));
        String now = LocalDateTime.now().toInstant(ZoneOffset.UTC).toString();
        Query notExpiredFilter = Query.of(q -> q.bool(b -> b
                .should(s -> s.range(r -> r.date(d -> d.field("expires_at").gt(now))))
                .should(s -> s.bool(nb -> nb.mustNot(mn -> mn.exists(e -> e.field("expires_at")))))
                .minimumShouldMatch("1")));
        Query filter = Query.of(q -> q.bool(b -> b
                .must(tenantFilter)
                .must(userFilter)
                .must(activeFilter)
                .must(notExpiredFilter)));

        co.elastic.clients.elasticsearch._types.KnnSearch knn =
                co.elastic.clients.elasticsearch._types.KnnSearch.of(k -> k
                        .field("embedding")
                        .queryVector(boxed)
                        .k(topK)
                        .numCandidates(Math.max(topK * 10, 50))
                        .filter(List.of(filter)));
        try {
            SearchResponse<Map> response = client.search(
                    s -> s.index(index).knn(knn).size(topK).source(sc -> sc.filter(f -> f.includes("memory_id"))),
                    Map.class);
            List<ScoredHit> hits = new ArrayList<>();
            for (Hit<Map> hit : response.hits().hits()) {
                Object id = hit.source() == null ? null : hit.source().get("memory_id");
                if (id instanceof Number n) {
                    hits.add(new ScoredHit(n.longValue(), hit.score() == null ? 0.0 : hit.score()));
                }
            }
            return hits;
        } catch (IOException e) {
            throw new EsLtmException("kNN 搜索失败: " + e.getMessage(), e);
        }
    }

    /** 一条带分数的召回命中：id 为记忆主键，score 为 ES 相似度（cosine 经 ES 归一）。 */
    public record ScoredHit(long id, double score) {
    }

    /** ES 领域异常：上层据此走降级（本轮不注入）或补偿重试。 */
    public static class EsLtmException extends RuntimeException {
        public EsLtmException(String message) {
            super(message);
        }

        public EsLtmException(String message, Throwable cause) {
            super(message, cause);
        }
    }
}
