package com.wmdb.mapper;

import com.baomidou.mybatisplus.annotation.InterceptorIgnore;
import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.wmdb.model.SiemKafkaConfig;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;

@Mapper
public interface SiemKafkaConfigMapper extends BaseMapper<SiemKafkaConfig> {

    @InterceptorIgnore(tenantLine = "true")
    @Select("SELECT * FROM siem_kafka_config WHERE tenant_id = #{tenantId} LIMIT 1")
    SiemKafkaConfig selectByTenantIgnoreInterceptor(@Param("tenantId") String tenantId);
}
