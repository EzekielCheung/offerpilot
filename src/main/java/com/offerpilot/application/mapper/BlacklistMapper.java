package com.offerpilot.application.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.offerpilot.application.entity.BlacklistEntity;
import org.apache.ibatis.annotations.Mapper;

/**
 * Boss黑名单Mapper
 */
@Mapper
public interface BlacklistMapper extends BaseMapper<BlacklistEntity> {
}
