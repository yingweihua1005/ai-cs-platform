package com.ai.repository;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.baomidou.mybatisplus.extension.repository.AbstractRepository;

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
}
