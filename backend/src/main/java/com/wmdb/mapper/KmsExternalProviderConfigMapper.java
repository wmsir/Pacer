package com.wmdb.mapper;

import com.baomidou.mybatisplus.annotation.InterceptorIgnore;
import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.wmdb.model.KmsExternalProviderConfig;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;

@Mapper
public interface KmsExternalProviderConfigMapper extends BaseMapper<KmsExternalProviderConfig> {

    @InterceptorIgnore(tenantLine = "true")
    @Select("SELECT * FROM kms_external_provider_config WHERE tenant_id = #{tenantId} LIMIT 1")
    KmsExternalProviderConfig selectByTenantIgnoreInterceptor(@Param("tenantId") String tenantId);
}
