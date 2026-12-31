package com.ai.knowledge;

import com.ai.common.PiiPatterns;
import com.ai.service.DiagnosticRecorder;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.ConcurrentSkipListMap;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

/**
 * 知识检索诊断收集器（R2，design D-R2-6）。
 *
 * <p><b>为什么需要这一层（两个事实叠加构成的实现陷阱）</b>：
 * <ol>
 *   <li>AgentScope 的 {@code ToolExecutor} 用 {@code Schedulers.boundedElastic()} 调度工具方法
 *       （反编译核实）——工具方法<b>不在轮次执行线程上</b>运行；</li>
 *   <li>SDK 会<b>复制</b> {@code RuntimeContext}（{@code HarnessAgentRuntime} 既有注释已实证
 *       {@code ctx.put} 无法回传轮次线程）。</li>
 * </ol>
 * 因此工具方法内既不能靠 {@code ctx.put} 把诊断数据传回轮次线程，也不能直接写 DB——
 * 混合轮的并行分支会并发写同一行 {@code detail_json}，而
 * {@code DiagnosticRecorder.putArray} 是<b>替换语义</b>、并发写会互相覆盖
 * （{@code DiagnosticRecorder.recordToolNodes} 的注释已明确该风险）。
 *
 * <p><b>决策：生命周期由链路层独占，分支零触碰</b>
 * <ul>
 *   <li><b>写入侧（工具线程）</b>：{@link #record} 只把记录入队到 per-turn 的
 *       {@link ConcurrentLinkedQueue}，不做任何 IO；</li>
 *   <li><b>收口侧（轮次执行线程）</b>：{@link #flushTurn} 一次性<b>取走并清空</b>该 turn 的全部
 *       记录交给 {@link DiagnosticRecorder} 写入；{@link #unregister} 兜底清理。</li>
 *   <li><b>分支执行体（{@code streamAgent}）既不注册也不注销</b>——它不知道一轮什么时候真正结束
 *       （混合轮并行分支各自结束时 join 还没发生）。</li>
 * </ul>
 *
 * <p><b>为什么收口点统一放在链路层</b>（本类最关键的调用契约）：
 * 单标签轮与混合轮都只在链路层收口一次（分别在 {@code streamPrimary/streamDomain} 返回后、
 * {@code recordSubtasks} 同一位置），<b>分支内禁止调用 flush</b>——混合轮分支跑在编排器线程池上，
 * 分支内 flush 会并发写同一行 {@code detail_json}。{@code turnId} 天然跨分支汇聚，
 * 所以一次 flush 就能收齐全部分支的检索记录，不需要按分支归属
 * （代价是混合轮的检索节点不区分来自哪个分支，与 {@code tools} 节点挂 SUBTASK 下的粒度不同——
 * 检索记录本身带 query 与 docIds，排障定位不依赖分支归属）。
 *
 * <p><b>残留条目的有界自愈</b>：混合轮分支超时被编排器降级后，底层任务可能仍在跑并<b>迟到入队</b>
 * （此时链路层已 flush + unregister）。迟到的记录会重新建出一个没人清理的条目，因此本表用
 * {@link ConcurrentSkipListMap} 按 turnId 有序存放，并在超过 {@link #MAX_TRACKED_TURNS}
 * 时<b>淘汰最小（最老）的 turnId</b>——turnId 自增，最小即最老，淘汰它不会误伤在途轮次。
 * 有了这道上限，最坏情况只是丢诊断（观测降级），不会内存泄漏。
 *
 * <p><b>为什么不违反「无 JVM 内存态」红线</b>（与 {@code RunningTurnRegistry} 同判定）：
 * CONSTITUTION §5 禁止的是「需要全局一致的状态放进程内存」。本表的每个条目生命周期严格等于
 * 一次轮次执行，承载的是<b>单轮观测数据</b>，不是跨请求的计数/窗口/去重/限流。某 Pod 崩了，
 * 它进程内的队列随进程消失，损失只是那一轮的诊断节点，不影响任何业务语义。
 *
 * <p><b>脱敏</b>（spec Req 8）：{@code query} 写入前经 {@link PiiPatterns#mask} 打码
 * （手机号/身份证/银行卡）；<b>不记录引用块正文全文</b>——正文可能含业务敏感内容，且 8083 侧
 * {@code kb_call_log} 与 RAG trace 已有完整审计，平台只留 {@code docIds} +
 * {@code blockCount} + {@code totalChars} 供排障定位。
 *
 * <p><b>观测降级</b>：本类任何环节失败只记日志，不抛异常、不影响轮次终态
 * （与 {@code DiagnosticRecorder} 既有口径一致）。
 *
 * @author ai-cs-platform
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class KnowledgeDiagnostics {

    /** 单 turn 诊断记录上限：与 {@code ToolCallCollector.MAX_NODES} 对齐，防诊断 JSON 无界膨胀。 */
    private static final int MAX_RECORDS_PER_TURN = 50;

    /**
     * 注册表条目数硬上限（自愈安全网）。
     *
     * <p>正常情况下条目数≈并发在途轮次数（几十）；本上限只为兜住「迟到入队 + 漏 unregister」
     * 这类异常路径，触发时淘汰最老 turnId 并 WARN——宁可丢观测数据，不许内存无界增长。
     */
    private static final int MAX_TRACKED_TURNS = 512;

    /** 检索诊断节点在 detail_json 里的数组键名。 */
    private static final String NODE_KEY = "knowledge";

    private final DiagnosticRecorder diagnosticRecorder;

    /**
     * turnId → 该轮的检索记录队列。
     *
     * <p>用 {@link ConcurrentSkipListMap} 而非 {@code ConcurrentHashMap}：淘汰时需要
     * 「最老 turnId」可取（{@code firstKey()}），turnId 自增故最小键即最老。
     */
    private final ConcurrentSkipListMap<Long, ConcurrentLinkedQueue<Record>> registry =
            new ConcurrentSkipListMap<>();

    /**
     * 工具线程入队一条检索记录（不做 IO，失败只记日志）。
     *
     * @param turnId  轮次 ID，从 {@code RuntimeContext} 的 {@code turnId} 属性读；
     *                为 null 时丢弃该条并 WARN（诊断归属不了就宁可不记，不猜轮次）
     * @param record  检索记录
     */
    public void record(Long turnId, Record record) {
        if (turnId == null) {
            log.warn("检索诊断缺少 turnId，丢弃该条记录：outcome={}", record.outcome());
            return;
        }
        try {
            ConcurrentLinkedQueue<Record> queue =
                    registry.computeIfAbsent(turnId, k -> new ConcurrentLinkedQueue<>());
            if (queue.size() >= MAX_RECORDS_PER_TURN) {
                // 防御性上限：不再入队，避免诊断 JSON 无界膨胀（ReAct 循环有 maxIters 兜底，正常远达不到）
                log.warn("turnId={} 检索诊断记录已达上限 {}，丢弃后续记录", turnId, MAX_RECORDS_PER_TURN);
                return;
            }
            queue.offer(record);
            evictIfOverCap();
        } catch (Exception e) {
            // 观测降级：入队失败不影响检索结果与轮次终态
            log.warn("检索诊断入队失败（不影响轮次）：turnId={} err={}",
                    turnId, e.getClass().getSimpleName());
        }
    }

    /**
     * 轮次执行线程收口：把该 turn 的全部检索记录一次性写入诊断节点。
     *
     * <p><b>调用点</b>：只在链路层的轮次收口处（单标签轮在 {@code streamPrimary/streamDomain}
     * 返回后、混合轮在 join 汇合后与 {@code recordSubtasks} 同一位置）。
     * <b>分支执行体内禁止调用</b>——见类注释「为什么收口点统一放在链路层」。
     *
     * <p>取走语义：本方法把队列<b>原子取走</b>（{@code remove} + 遍历副本），重复调用不会把
     * 同一批记录写两遍——{@code recordNode} 的 {@code putArray} 是替换语义，重复写不会产生
     * 重复节点，但会白跑一次 DB 往返。
     *
     * <p>条目不存在或队列为空时直接返回，不产生空的 {@code knowledge} 数组节点。
     *
     * @param turnId    轮次 ID
     * @param tenantId  租户 ID（诊断行新建时需要）
     * @param sessionId 会话 ID（诊断行新建时需要）
     * @param userId    用户 ID（诊断行新建时需要）
     */
    public void flushTurn(long turnId, Long tenantId, Long sessionId, String userId) {
        ConcurrentLinkedQueue<Record> queue = registry.remove(turnId);
        if (queue == null || queue.isEmpty()) {
            return;
        }
        List<Record> records = new ArrayList<>(queue);
        try {
            diagnosticRecorder.recordNode(turnId, tenantId, sessionId, userId, root -> {
                ArrayNode array = root.putArray(NODE_KEY);
                for (Record r : records) {
                    ObjectNode node = array.addObject();
                    node.put("tool", "search_knowledge");
                    node.put("outcome", r.outcome());
                    // reason 为 null 表示成功路径，写 null 而非省略：便于查询侧区分「没这个字段」
                    // 与「成功所以没有失败原因」
                    if (r.reason() == null) {
                        node.putNull("reason");
                    } else {
                        node.put("reason", r.reason());
                    }
                    if (r.decision() == null) {
                        node.putNull("decision");
                        node.putNull("confidence");
                    } else {
                        node.put("decision", r.decision());
                        node.put("confidence", r.confidence());
                    }
                    node.put("blockCount", r.blockCount());
                    node.put("docIds", r.docIds() == null ? "" : String.join(",", r.docIds()));
                    node.put("totalChars", r.totalChars());
                    node.put("truncated", r.truncated());
                    node.put("droppedBlocks", r.droppedBlocks());
                    node.put("elapsedMs", r.elapsedMs());
                    node.put("attempts", r.attempts());
                    // query 写入前打码：诊断落库是持久化行为，不能留未脱敏 PII
                    node.put("query", PiiPatterns.mask(r.query()));
                }
            });
        } catch (Exception e) {
            // 观测降级：落库失败只记日志，不影响轮次终态
            log.warn("检索诊断落库失败（不影响轮次）：turnId={} err={}",
                    turnId, e.getClass().getSimpleName());
        }
    }

    /**
     * 兜底注销该 turn 的收集条目（链路层收口 {@code finally} 中调用）。
     *
     * <p><b>为什么需要它（{@link #flushTurn} 已经 remove 了）</b>：{@code flushTurn} 只在
     * 「收口点执行到了」的路径上取走条目；取消（客户端断开）、CAS 收口失败提前 return、
     * 编排器整体异常等路径可能压根走不到收口点，此时条目只能靠本方法清理。
     *
     * @param turnId 轮次 ID
     */
    public void unregister(long turnId) {
        registry.remove(turnId);
    }

    /**
     * 当前注册表条目数（运维排障用：正常应接近并发在途轮次数，持续增长说明有路径漏了 unregister）。
     *
     * @return 条目数
     */
    public int registrySize() {
        return registry.size();
    }

    /**
     * 条目数超上限时淘汰最老的 turnId（自愈安全网，正常不触发）。
     *
     * <p>只淘汰<b>最小</b>的 turnId：turnId 自增，最小即最老，最老的条目最可能属于已结束的轮次；
     * 误伤在途轮次的后果只是丢该轮诊断节点（观测降级），远轻于内存无界增长。
     */
    private void evictIfOverCap() {
        while (registry.size() > MAX_TRACKED_TURNS) {
            Long oldest = registry.firstKey();
            if (oldest == null) {
                return;
            }
            registry.remove(oldest);
            // WARN 而非 error：这是自愈路径生效，不是故障；但持续刷屏说明真有路径漏 unregister
            log.warn("检索诊断注册表超上限 {}，淘汰最老 turnId={}（有路径漏 unregister，请核查）",
                    MAX_TRACKED_TURNS, oldest);
        }
    }

    /**
     * 单次检索的诊断记录。
     *
     * @param outcome       结果：HIT / EMPTY / UNAVAILABLE
     * @param reason        失败原因；成功路径为 null
     * @param decision      8083 判定；不可用时为 null
     * @param confidence    判定置信度；不可用时为 null
     * @param blockCount    证据块数量
     * @param docIds        命中的文档 id 列表（诊断只留 id，不留正文）
     * @param totalChars    注入字符数
     * @param truncated     是否发生截断
     * @param droppedBlocks 因预算不足被丢弃的块数
     * @param elapsedMs     平台侧端到端耗时（毫秒）
     * @param attempts      实际尝试次数（含首次）
     * @param query         检索词（落库前会经 {@link PiiPatterns#mask} 打码）
     */
    public record Record(
            String outcome,
            String reason,
            String decision,
            String confidence,
            int blockCount,
            List<String> docIds,
            int totalChars,
            boolean truncated,
            int droppedBlocks,
            long elapsedMs,
            int attempts,
            String query) {
    }
}
