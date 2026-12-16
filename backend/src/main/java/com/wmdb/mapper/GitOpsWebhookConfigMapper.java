package com.wmdb.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.wmdb.model.GitOpsWebhookConfig;
import org.apache.ibatis.annotations.Mapper;

@Mapper
public interface GitOpsWebhookConfigMapper extends BaseMapper<GitOpsWebhookConfig> {
}
