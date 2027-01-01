package com.wmdb.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.wmdb.model.DatabaseInspectionReport;
import org.apache.ibatis.annotations.Mapper;

/**
 * 数据库巡检报告 Mapper
 */
@Mapper
public interface DatabaseInspectionReportMapper extends BaseMapper<DatabaseInspectionReport> {
}
