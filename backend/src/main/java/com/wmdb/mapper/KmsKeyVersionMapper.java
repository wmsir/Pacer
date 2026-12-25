package com.wmdb.mapper;

import com.baomidou.mybatisplus.annotation.InterceptorIgnore;
import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.wmdb.model.KmsKeyVersion;
import org.apache.ibatis.annotations.Mapper;

@Mapper
@InterceptorIgnore(tenantLine = "true")
public interface KmsKeyVersionMapper extends BaseMapper<KmsKeyVersion> {
}
