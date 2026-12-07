package com.ai.mapper;

import com.ai.entity.ChannelUserBinding;
import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import org.apache.ibatis.annotations.Mapper;

/**
 * ChannelUserBinding 的 MyBatis mapper：只承载单表 CRUD，不含业务语义。
 *
 * <p>业务条件组合（按凭证查绑定、并发冲突回查）收在 repository 层；
 * service 只依赖 repository，保持分层边界（CONSTITUTION §7.1）。
 *
 * @author ai-cs-platform
 */
@Mapper
public interface ChannelUserBindingMapper extends BaseMapper<ChannelUserBinding> {
}
