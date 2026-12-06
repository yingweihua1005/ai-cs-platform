package com.ai.repository;

import com.baomidou.mybatisplus.core.enums.SqlMethod;
import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.baomidou.mybatisplus.extension.repository.AbstractRepository;
import com.baomidou.mybatisplus.extension.toolkit.SqlHelper;
import java.util.Collection;
import java.util.function.BiFunction;

/**
 * Repository 层基类：介于 {@code service} 与 {@code mapper} 之间的数据访问层。
 *
 * <p><b>为什么需要这一层</b>（分层职责）：
 * <ul>
 *   <li>{@code mapper} 只承载「单表 CRUD + 单条 SQL 映射」，是 MyBatis 的技术接口，
 *       不应该出现业务语义（比如「查某租户下未过期的记忆」这种条件组合）；</li>
 *   <li>{@code repository} 承载「一组表访问方法的业务化封装」——把 Wrapper 条件构造、
 *       批量操作、查询语义命名都收在这一层，让 {@code service} 只表达编排，不写 SQL 条件；</li>
 *   <li>{@code service} 依赖 {@code repository} 而不直接依赖 {@code mapper}，
 *       这样换 ORM、加读写分离、加缓存都在 repository 层内完成，service 无感。</li>
 * </ul>
 *
 * <p><b>与 MyBatis-Plus 的关系</b>：3.5.18 已把原先的 {@code IService} / {@code ServiceImpl}
 * 更名为 {@code IRepository} / {@code AbstractRepository}（实测 jar 内
 * {@code com.baomidou.mybatisplus.extension.repository} 包下只有这两个类，旧 service 包已不存在）。
 * 本类在其上做一层薄封装，好处是：
 * <ol>
 *   <li>对外只暴露<b>单泛型参数</b> {@code BaseRepository<T>}，业务侧写
 *       {@code XxxRepository extends BaseRepository<Xxx>}，不必每次写两个泛型参数；</li>
 *   <li>所有 Repository 的横切能力（后续的租户条件兜底校验、慢查询埋点、缓存接入）有统一落点，
 *       不必在 11 个 Repository 里各写一遍。</li>
 * </ol>
 *
 * <p><b>依赖注入约定</b>（CONSTITUTION §7.1）：mapper 必须经构造器注入，
 * 因此每个具体 Repository 都要显式声明构造器并调用 {@code super(mapper)}。
 * 不使用字段注入，也不靠反射从容器里捞——显式构造器让「这个 Repository 依赖哪个 mapper」
 * 对读者完全透明。
 *
 * <p><b>租户隔离</b>：本层<b>不</b>手动拼 {@code tenant_id} 条件。
 * 租户条件由 MyBatis-Plus 的 {@code TenantLineInnerInterceptor} 在 SQL 层自动注入
 * （tasks 1.6），手动拼会导致重复条件或漏条件。需要绕过租户过滤的查询必须显式调用
 * 拦截器提供的忽略方法，并在代码注释里写明理由。
 *
 * @param <T> 实体类型，与 {@code mapper} 泛型一致
 * @author ai-cs-platform
 */
public abstract class BaseRepository<T> extends AbstractRepository<BaseMapper<T>, T> {

    /**
     * 该 Repository 依赖的 mapper。
     *
     * <p>{@code final} + 构造器注入：既满足 CONSTITUTION §7.1「禁止字段注入」，
     * 也保证 Repository 一旦创建后 mapper 不可替换（避免运行期被改写导致事务/连接错乱）。
     */
    private final BaseMapper<T> baseMapper;

    /**
     * 构造器：注入该 Repository 对应的 mapper。
     *
     * <p>子类必须显式声明构造器并转发，例如：
     * <pre>{@code
     * @Repository
     * public class TurnRepository extends BaseRepository<Turn> {
     *     public TurnRepository(TurnMapper mapper) {
     *         super(mapper);
     *     }
     * }
     * }</pre>
     *
     * @param baseMapper 该实体对应的 MyBatis-Plus mapper
     */
    protected BaseRepository(BaseMapper<T> baseMapper) {
        this.baseMapper = baseMapper;
    }

    /**
     * 返回底层 mapper，供 {@link AbstractRepository} 的默认方法与链式查询使用。
     *
     * <p>返回类型声明为 {@code BaseMapper<T>} 而非具体 mapper 类型，是为了让
     * {@code BaseRepository} 保持单泛型参数；具体 mapper 的扩展方法由子类自行持有并暴露，
     * 不通过本方法泄漏。
     *
     * @return 底层 mapper
     */
    @Override
    public BaseMapper<T> getBaseMapper() {
        return baseMapper;
    }

    /**
     * 批量插入（带分批大小）。
     *
     * <p><b>为什么基类必须实现这三个批量方法</b>：MyBatis-Plus 3.5.18 的
     * {@link AbstractRepository} 是抽象类，只实现了单条 CRUD 与 {@code executeBatch}，
     * 而 {@code IRepository.saveBatch/saveOrUpdateBatch/updateBatchById(Collection, int)}
     * 三个带 batchSize 的批量方法被刻意留空（与旧版 ServiceImpl 的契约一致）。
     * 若不实现，11 个具体 Repository 都会编译失败。
     *
     * <p>实现走 MyBatis 的批处理 SqlSession（{@code executeBatch}），按 batchSize 分批 flush，
     * 避免一次把全部实体塞进一个 session 导致内存暴涨——这是真实批处理，不是内存 Map 替身。
     *
     * @param entityList 待插入实体集合
     * @param batchSize  每批 flush 的条数，必须为正数（调用方有界配置）
     * @return 全部批次成功返回 true
     */
    @Override
    public boolean saveBatch(Collection<T> entityList, int batchSize) {
        String sqlStatement = SqlHelper.getSqlStatement(getMapperClass(), SqlMethod.INSERT_ONE);
        return executeBatch(entityList, batchSize,
                (sqlSession, entity) -> sqlSession.insert(sqlStatement, entity));
    }

    /**
     * 批量新增或更新（带分批大小）：逐条判断是否存在，存在则更新、不存在则插入。
     *
     * <p>注意这是「逐条 select + insert/update」的语义，不是单条 SQL 的 upsert；
     * 高冲突率场景下成本较高，调用方应控制批量规模。主键为空时按插入处理。
     *
     * @param entityList 待保存实体集合
     * @param batchSize  每批 flush 的条数
     * @return 全部批次成功返回 true
     */
    @Override
    public boolean saveOrUpdateBatch(Collection<T> entityList, int batchSize) {
        String insertSql = SqlHelper.getSqlStatement(getMapperClass(), SqlMethod.INSERT_ONE);
        String updateSql = SqlHelper.getSqlStatement(getMapperClass(), SqlMethod.UPDATE_BY_ID);
        BiFunction<org.apache.ibatis.session.SqlSession, T, Integer> action = (sqlSession, entity) -> {
            Object key = com.baomidou.mybatisplus.core.toolkit.ReflectionKit.getFieldValue(entity, "id");
            // 主键为空或库里查不到 => 插入；否则更新。逐条判断是 IRepository 的既有语义。
            // 本工程 11 张表主键均为 BIGINT（实现 Serializable），故此处强转安全。
            boolean exists = key instanceof java.io.Serializable
                    && getBaseMapper().selectById((java.io.Serializable) key) != null;
            return exists ? sqlSession.update(updateSql, entity) : sqlSession.insert(insertSql, entity);
        };
        return executeBatch(entityList, batchSize, action);
    }

    /**
     * 按主键批量更新（带分批大小）。
     *
     * @param entityList 待更新实体集合（必须带主键）
     * @param batchSize  每批 flush 的条数
     * @return 全部批次成功返回 true
     */
    @Override
    public boolean updateBatchById(Collection<T> entityList, int batchSize) {
        String sqlStatement = SqlHelper.getSqlStatement(getMapperClass(), SqlMethod.UPDATE_BY_ID);
        return executeBatch(entityList, batchSize,
                (sqlSession, entity) -> sqlSession.update(sqlStatement, entity));
    }
}
