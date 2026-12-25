package com.wmdb.mapper;

import com.baomidou.mybatisplus.annotation.InterceptorIgnore;
import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.wmdb.model.DbAccountRotationPolicy;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;

import java.util.Date;
import java.util.List;

@Mapper
public interface DbAccountRotationPolicyMapper extends BaseMapper<DbAccountRotationPolicy> {

    @InterceptorIgnore(tenantLine = "true")
    @Select("SELECT * FROM db_account_rotation_policy WHERE enabled = 1 AND next_rotation_at IS NOT NULL AND next_rotation_at <= #{now}")
    List<DbAccountRotationPolicy> selectDuePoliciesIgnoreTenant(@Param("now") Date now);
}
