package com.wmdb.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.wmdb.model.PartitionLifecyclePolicy;
import org.apache.ibatis.annotations.Mapper;

/**
 * 分区生命周期策略 Mapper
 */
@Mapper
public interface PartitionLifecyclePolicyMapper extends BaseMapper<PartitionLifecyclePolicy> {
}
