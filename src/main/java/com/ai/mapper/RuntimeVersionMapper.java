package com.ai.mapper;

import com.ai.agent.RuntimeManifest;
import com.ai.agent.VersionRecorder;
import com.ai.entity.VersionBinding;
import com.ai.dto.VersionCatalog;
import com.ai.dto.VersionEvaluation;
import com.ai.config.AiCsProperties.Evaluation;
import com.ai.entity.EvalTrial;
import com.baomidou.mybatisplus.annotation.InterceptorIgnore;
import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import java.util.List;
import org.apache.ibatis.annotations.Insert;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Options;
import org.apache.ibatis.annotations.Select;
import org.apache.ibatis.annotations.Update;

/**
 * 版本查询使用显式认证租户和执行代次，所有关联同时校验租户，避免跨租户摘要复用。
 * @author ai-cs-platform
 */
@Mapper
@InterceptorIgnore(tenantLine = "true")
public interface RuntimeVersionMapper extends BaseMapper<VersionBinding> {
    /**
     * 按自然键去重，重复插入不修改历史内容。
     * @param tenant 认证租户号
     * @param items 本批待登记记录
     */
    @Insert("""
            <script>
            INSERT INTO agent_component_version(tenant_id,component_key,digest,source_kind,source_revision,
                                            component_type,content_format,content)
            VALUES <foreach collection="items" item="c" separator=",">
            (#{tenant},#{c.key},#{c.digest},#{c.source},#{c.revision},#{c.type},#{c.format},#{c.content})
            </foreach> ON DUPLICATE KEY UPDATE id=id
            </script>
            """)
    @Options(timeout = 2)
    void register(long tenant, List<RuntimeManifest.Component> items);

    /**
     * 先查唯一索引，避免每次封存都向 MySQL 传输相同词库。
     * @param tenant 认证租户
     * @param key 组件键
     * @param digest 来自实际 matcher 的内容指纹
     * @return 已登记的行数
     */
    @Select("""
            SELECT COUNT(*) FROM agent_component_version
            WHERE tenant_id=#{tenant} AND component_key=#{key} AND digest=#{digest}
            """)
    @Options(timeout = 1)
    int registeredContent(long tenant, String key, String digest);

    /**
     * 按已授权轮次中的确切引用读取，旧行不含正文。
     * @param tenant 认证租户
     * @param key 已校验的组件键
     * @param digest 历史轮次绑定的指纹
     * @return 仅供服务层验签和比较的原始记录
     */
    @Select("""
            SELECT component_key AS `key`,digest,source_kind AS source,source_revision AS revision,
                   component_type AS type,content_format AS format,content
            FROM agent_component_version
            WHERE tenant_id=#{tenant} AND component_key=#{key} AND digest=#{digest}
            """)
    @Options(timeout = 2)
    RuntimeManifest.Component content(long tenant, String key, String digest);

    /**
     * 同时部署多实例时由唯一键解决首次登记竞争。
     * @param tenant 认证租户号
     * @param manifest 当前通道不可变装配
     * @param format 编码版本
     */
    @Insert("""
            INSERT INTO agent_version_snapshot(tenant_id,manifest_id,channel,format_version,components)
            VALUES (#{tenant},#{manifest.id},#{manifest.channel},#{format},#{manifest.json})
            ON DUPLICATE KEY UPDATE id=id
            """)
    @Options(timeout = 2)
    void snapshot(long tenant, RuntimeManifest manifest, String format);

    /**
     * 从当前租户匹配已登记的清单。
     * @param tenant 认证租户号
     * @param manifest 当前通道不可变装配
     * @return 快照主键，未登记为空
     */
    @Select("""
            SELECT id FROM agent_version_snapshot
            WHERE tenant_id=#{tenant} AND manifest_id=#{manifest.id} AND channel=#{manifest.channel}
            """)
    @Options(timeout = 2)
    Long registered(long tenant, RuntimeManifest manifest);

    /**
     * 每轮仅首次执行可登记，已有绑定不会被重试改写。
     * @param binding 本轮执行绑定
     * @return 成功插入的行数
     */
    @Insert("""
            INSERT INTO turn_version_binding(tenant_id,turn_id,execution_id,snapshot_id,coverage,paired_manifest_id)
            VALUES (#{tenantId},#{turnId},#{executionId},#{snapshotId},'PARTIAL',#{pairedManifestId})
            """)
    @Options(useGeneratedKeys = true, keyProperty = "id", timeout = 2)
    int bind(VersionBinding binding);

    /**
     * 写入轮次内的实际调用，不保留用户参数。
     * @param tenant 认证租户号
     * @param binding 本轮执行绑定
     * @param items 本批待登记记录
     */
    @Insert("""
            <script>
            INSERT INTO turn_version_observation
            (tenant_id,binding_id,call_seq,attempt,stage,branch_id,trace_seq,outcome,evidence)
            VALUES <foreach collection="items" item="r" separator=",">
            (#{tenant},#{binding},#{r.callSeq},#{r.attempt},#{r.stage},#{r.branch},
             #{r.traceSeq},#{r.outcome},#{r.evidence})
            </foreach>
            </script>
            """)
    @Options(timeout = 2)
    void append(long tenant, long binding, List<VersionRecorder.Observation> items);

    /**
     * 只有本代次首次提交获准，写明细和封存同事务。
     * @param tenant 认证租户号
     * @param binding 本轮执行绑定
     * @param execution 实际执行代次
     * @param state 证据完整度
     * @param usage 组件调用汇总
     * @return 更新行数，零表示本次未获准
     */
    @Update("""
            UPDATE turn_version_binding SET coverage=#{state},usage_json=#{usage}
            WHERE tenant_id=#{tenant} AND id=#{binding} AND execution_id=#{execution} AND usage_json IS NULL
            """)
    @Options(timeout = 2)
    int finish(long tenant, long binding, String execution, String state, String usage);



    /**
     * 只允许同租户普通轮次，评测租户与评测执行双重排除。
     * @param tenant 认证租户号
     * @param turn 排查轮次号
     * @return 已授权的版本记录或空值
     */
    @Select("""
            SELECT t.id AS turnId,b.id AS bindingId,b.execution_id AS execution,b.coverage,
                   s.manifest_id AS manifest,s.format_version AS format,s.components,b.usage_json AS `usage`
            FROM turn t
            LEFT JOIN turn_version_binding b ON b.tenant_id=t.tenant_id AND b.turn_id=t.id
            LEFT JOIN agent_version_snapshot s ON s.tenant_id=b.tenant_id AND s.id=b.snapshot_id
            WHERE t.tenant_id=#{tenant} AND t.id=#{turn}
            AND (b.id IS NULL OR s.channel='ORDINARY')
            AND NOT EXISTS (SELECT 1 FROM eval_grant g WHERE g.tenant_id=t.tenant_id)
            """)
    @Options(timeout = 1)
    com.ai.dto.StoredVersion read(long tenant, long turn);

    /**
     * 稳定按调用、重试顺序分页，绑定只能来自已授权查询。
     * @param tenant 认证租户号
     * @param binding 本轮执行绑定
     * @return 真实尝试记录
     */
    @Select("""
            SELECT call_seq AS callSeq,attempt,stage,branch_id AS branch,trace_seq AS traceSeq,outcome,evidence
            FROM turn_version_observation WHERE tenant_id=#{tenant} AND binding_id=#{binding}
            ORDER BY call_seq,attempt
            """)
    @Options(timeout = 1)
    List<VersionRecorder.Observation> calls(long tenant, long binding);

    /**
     * 对已鉴权的装配和使用键集合统一分页，大小写敏感。
     * @param keys 对照双方组件并集
     * @return 本页组件键
     */
    @Select("""
            SELECT x.component_name FROM JSON_TABLE(#{keys}, '$[*]'
            COLUMNS(component_name VARCHAR(255) PATH '$')) AS x ORDER BY BINARY x.component_name
            """)
    @Options(timeout = 1)
    List<String> keys(String keys);

    /** 版本中心只读普通通道，重复使用同一显式租户边界。 */
    String ORDINARY = """
             s.tenant_id=#{tenant} AND s.channel='ORDINARY'
             AND NOT EXISTS (SELECT 1 FROM eval_grant g WHERE g.tenant_id=s.tenant_id)
            """;

    /**
     * 按快照聚合唯一绑定，引用过滤同时匹配键与指纹，禁止跨组件拼接。
     * @param tenant 可信租户
     * @param key 可选组件键
     * @param digest 与键成对提交的摘要
     * @return 最近运行优先的快照
     */
    @Select("""
            <script>
            SELECT CAST(s.id AS CHAR) AS id, s.manifest_id AS manifest, s.format_version AS format,
                   COUNT(*) AS runs, SUM(b.coverage='COMPLETE' AND b.usage_json IS NOT NULL) AS complete,
                   CAST(MIN(b.created_at) AS CHAR) AS firstRun, CAST(MAX(b.created_at) AS CHAR) AS lastRun,
                   JSON_LENGTH(s.components) AS componentCount
            FROM agent_version_snapshot s JOIN turn_version_binding b
              ON b.tenant_id=s.tenant_id AND b.snapshot_id=s.id
            WHERE
            """ + ORDINARY + """
            <if test="key != null">
            AND JSON_CONTAINS(s.components, JSON_OBJECT('key',#{key},'digest',#{digest}))
            </if>
            GROUP BY s.id ORDER BY MAX(b.created_at) DESC,s.id DESC
            </script>
            """)
    @Options(timeout = 3)
    List<VersionCatalog.Snapshot> snapshots(long tenant, String key, String digest);

    /**
     * 从可见清单反查登记的组件，排除无本租户引用的修订。
     * @param tenant 可信租户
     * @param key 可选精确键
     * @return 可追溯的静态组件历史，示例快照仅用于定位修订
     */
    @Select("""
            <script>
            SELECT c.component_key AS `key`,c.digest,CAST(MAX(s.id) AS CHAR) AS sampleId,
                   COUNT(DISTINCT s.id) AS snapshots, CAST(c.created_at AS CHAR) AS registered
            FROM agent_version_snapshot s
            JOIN JSON_TABLE(s.components,'$[*]' COLUMNS (
                 name VARCHAR(255) CHARACTER SET utf8mb4 COLLATE utf8mb4_bin PATH '$.key',
                 fingerprint CHAR(64) CHARACTER SET ascii COLLATE ascii_bin PATH '$.digest')) j ON TRUE
            JOIN agent_component_version c ON c.tenant_id=s.tenant_id
                 AND c.component_key=j.name AND c.digest=j.fingerprint
            WHERE
            """ + ORDINARY + """
            AND s.format_version IN ('runtime-v1','runtime-v2')
            <if test="key != null">AND c.component_key=#{key}</if>
            GROUP BY c.id ORDER BY c.component_key,c.created_at DESC,c.id DESC
            </script>
            """)
    @Options(timeout = 3)
    List<VersionCatalog.Revision> revisions(long tenant, String key);

    /**
     * 无需选择代表轮次，从实际装配加载原始元数据。
     * @param tenant 可信租户
     * @param id 快照主键
     * @return 历史清单或空
     */
    @Select("""
            SELECT s.manifest_id AS manifest,s.format_version AS format,s.components
            FROM agent_version_snapshot s WHERE s.id=#{id} AND
            """ + ORDINARY)
    @Options(timeout = 2)
    VersionCatalog.Definition definition(long tenant, long id);

    /** JSON 路径参数由验证后的组件键生成，带点的键作为一个属性读取。 */
    String USE_COUNT = "CAST(JSON_UNQUOTE(JSON_EXTRACT(b.usage_json,#{path})) AS UNSIGNED)";

    /**
     * 根据该次执行真实记录下钻，只有明确存在的调用才能命中仅使用筛选。
     * @param tenant 可信租户
     * @param id 快照编号
     * @param path 组件次数的 JSON 路径
     * @param used 是否只看有调用的轮次
     * @return 绑定时间倒序的运行记录
     */
    @Select("""
            <script>
            SELECT CAST(b.turn_id AS CHAR) AS turnId, CAST(b.created_at AS CHAR) AS started,
                   t.status,b.coverage,
                   <choose><when test="path != null">
            """ + USE_COUNT + """
                   </when><otherwise>NULL</otherwise></choose> AS uses
            FROM agent_version_snapshot s JOIN turn_version_binding b
              ON b.tenant_id=s.tenant_id AND b.snapshot_id=s.id
            LEFT JOIN turn t ON t.tenant_id=b.tenant_id AND t.id=b.turn_id
            WHERE s.id=#{id} AND
            """ + ORDINARY + """
            <if test="used"> AND
            """ + USE_COUNT + """
            &gt; 0 </if>
            ORDER BY b.created_at DESC,b.id DESC
            </script>
            """)
    @Options(timeout = 3)
    List<VersionCatalog.Run> runs(long tenant, long id, String path, boolean used);

    /** 专用授权来自服务端配置，禁止把普通账号的租户上下文切换成评测身份。 */
    String GRANT = """
            FROM eval_grant g JOIN account a ON a.tenant_id=g.tenant_id AND CAST(a.id AS CHAR)=g.user_id
            WHERE g.tenant_id=#{scope.tenantId} AND a.id=#{scope.accountId} AND a.status='EVAL_ONLY'
              AND g.project_key=#{scope.projectKey} AND g.target_key=#{scope.targetKey}
              AND g.principal_ref=#{scope.principalRef} AND g.grant_version=#{scope.grantVersion}
              AND g.enabled=1 AND g.expires_at>UTC_TIMESTAMP(3)
            """;

    /**
     * 复核工作台对应的专用账号当前是否仍被授权。
     * @param scope 服务端配置的专用授权
     * @return 有效授权数
     */
    @Select("SELECT COUNT(*) " + GRANT)
    @Options(timeout = 2)
    int evaluationGrant(@org.apache.ibatis.annotations.Param("scope") Evaluation scope);

    /** 轮次与执行代次同时命中，同清单的不同通道仍不可互换。 */
    String PAIRED = """
            FROM turn_version_binding b
            JOIN agent_version_snapshot e ON e.tenant_id=b.tenant_id AND e.id=b.snapshot_id
            JOIN eval_trial t ON t.tenant_id=b.tenant_id AND t.turn_id=b.turn_id AND t.execution_id=b.execution_id
            WHERE b.tenant_id=#{scope.tenantId} AND b.paired_manifest_id=#{manifest} AND e.channel='EVALUATION'
              AND t.user_id=CAST(#{scope.accountId} AS CHAR) AND t.project_key=#{scope.projectKey}
              AND t.target_key=#{scope.targetKey} AND t.principal_ref=#{scope.principalRef}
              AND t.grant_version=#{scope.grantVersion} AND t.admitted_environment=#{scope.environment}
              AND EXISTS (SELECT 1
            """ + GRANT + ") ";

    /** 签名材料到期后保留原绑定，但不能作为核验成绩的依据。 */
    String SIGNED = """
            t.receipt_raw IS NOT NULL AND t.proof IS NOT NULL AND t.key_id=#{scope.keyId}
            AND t.expires_at>UTC_TIMESTAMP(3)
            """;
    String SEALED = "b.coverage='COMPLETE' AND b.usage_json IS NOT NULL";

    /**
     * 聚合配套执行记录，不读取试次正文。
     * @param scope 可信专用授权
     * @param manifest 已校验的普通装配
     * @param run 可选精确批次号
     * @return 按最近执行时间稳定排序的一页批次
     */
    @Select("""
            SELECT t.run_id AS runId, CAST(MIN(b.created_at) AS CHAR) AS started, COUNT(*) AS bound, COUNT(DISTINCT b.snapshot_id) AS assemblies,
            """ + "SUM(" + SEALED + ") AS complete, SUM(" + SIGNED + ") AS signed " + PAIRED + """
              AND (#{run} IS NULL OR t.run_id=#{run})
            GROUP BY t.run_id ORDER BY MAX(b.created_at) DESC,t.run_id DESC
            """)
    @Options(timeout = 3)
    List<VersionEvaluation.Batch> evaluations(Evaluation scope, String manifest, String run);

    /**
     * 只在核验报告时分批读取未过期的原件。校验评测装配的真实制品并且不允许混用快照。
     * @param scope 专用授权
     * @param manifest 普通装配
     * @param run 已授权的批次
     * @return 当前批次内可核验的原始执行记录
     */
    @Select("""
            SELECT t.id,t.run_id,t.trial_id,t.turn_id,t.session_id,t.execution_id,t.question_digest,
                   t.manifest_digest,t.admitted_build,t.terminal_status,t.receipt_raw,t.proof,t.key_id
            """ + PAIRED + " AND " + SEALED + " AND " + SIGNED + """
              AND t.run_id=#{run} AND e.format_version='runtime-v2'
              AND JSON_CONTAINS(e.components, JSON_OBJECT('key','build.jar','revision',t.admitted_build))
            ORDER BY t.id
            """)
    @Options(timeout = 3)
    List<EvalTrial> originals(Evaluation scope, String manifest, String run);
}
