package com.wmdb.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.wmdb.model.SavedQuery;
import org.apache.ibatis.annotations.Mapper;

@Mapper
public interface SavedQueryMapper extends BaseMapper<SavedQuery> {
}
