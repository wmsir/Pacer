package com.wmdb.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.wmdb.model.SensitiveScanFinding;
import org.apache.ibatis.annotations.Mapper;

/**
 * 敏感字段扫描发现记录 Mapper
 */
@Mapper
public interface SensitiveScanFindingMapper extends BaseMapper<SensitiveScanFinding> {
}
