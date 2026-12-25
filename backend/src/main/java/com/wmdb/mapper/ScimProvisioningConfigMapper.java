package com.wmdb.mapper;

import com.baomidou.mybatisplus.annotation.InterceptorIgnore;
import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.wmdb.model.ScimProvisioningConfig;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Select;

import java.util.List;

@Mapper
public interface ScimProvisioningConfigMapper extends BaseMapper<ScimProvisioningConfig> {

    @InterceptorIgnore(tenantLine = "true")
    @Select("SELECT * FROM scim_provisioning_config WHERE enabled = 1")
    List<ScimProvisioningConfig> selectAllEnabledIgnoreTenant();
}
