package com.wmdb.mapper;

import com.baomidou.mybatisplus.annotation.InterceptorIgnore;
import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.wmdb.model.HrDirectorySyncConfig;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Select;

import java.util.List;

@Mapper
public interface HrDirectorySyncConfigMapper extends BaseMapper<HrDirectorySyncConfig> {

    @InterceptorIgnore(tenantLine = "true")
    @Select("SELECT * FROM hr_directory_sync_config WHERE enabled = 1")
    List<HrDirectorySyncConfig> selectAllEnabledIgnoreTenant();
}
