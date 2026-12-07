package com.ai.repository;

import com.ai.entity.GuardWord;
import com.ai.mapper.GuardWordMapper;
import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import java.util.List;
import org.springframework.stereotype.Repository;

/**
 * GuardWord 的 repository：词库表的业务化数据访问。
 *
 * <p>继承 {@link BaseRepository} 复用单泛型 CRUD；构造器注入 mapper（禁止字段注入）。
 * 词库缓存刷新的全量加载（只取 enabled=1 的启用词条）收在本类，service 不拼 Wrapper。
 *
 * @author ai-cs-platform
 */
@Repository
public class GuardWordRepository extends BaseRepository<GuardWord> {

    /**
     * 构造器：注入 GuardWord 对应的 mapper。
     *
     * @param mapper 该实体的 MyBatis-Plus mapper
     */
    public GuardWordRepository(GuardWordMapper mapper) {
        super(mapper);
    }

    /**
     * 全量加载启用词条（词库缓存构建 / 热更新重建的单一数据入口）。
     *
     * <p>只取 enabled=1 的行；停用词条不进自动机（即热更新摘除）。
     * 按 category、word 排序保证多实例构建出的自动机结构一致（可复现，利于排障）。
     *
     * @return 启用词条列表（可能为空表：空词库是合法状态，AC 自动机空跑零命中）
     */
    public List<GuardWord> loadEnabledWords() {
        LambdaQueryWrapper<GuardWord> wrapper = new LambdaQueryWrapper<GuardWord>()
                .eq(GuardWord::getEnabled, 1)
                .orderByAsc(GuardWord::getCategory)
                .orderByAsc(GuardWord::getWord);
        return list(wrapper);
    }
}
