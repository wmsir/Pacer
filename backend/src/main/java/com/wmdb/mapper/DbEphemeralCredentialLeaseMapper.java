package com.wmdb.mapper;

import com.baomidou.mybatisplus.annotation.InterceptorIgnore;
import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.wmdb.model.DbEphemeralCredentialLease;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;

import java.util.Date;
import java.util.List;

@Mapper
public interface DbEphemeralCredentialLeaseMapper extends BaseMapper<DbEphemeralCredentialLease> {

    @InterceptorIgnore(tenantLine = "true")
    @Select("SELECT * FROM db_ephemeral_credential_lease WHERE status = 'ACTIVE' AND expires_at <= #{now}")
    List<DbEphemeralCredentialLease> selectExpiredActiveLeasesIgnoreTenant(@Param("now") Date now);
}
