package com.wmdb.service;

import com.baomidou.mybatisplus.core.conditions.query.QueryWrapper;
import com.wmdb.mapper.DataMaskingRuleMapper;
import com.wmdb.mapper.DbInstanceMapper;
import com.wmdb.model.DataMaskingRule;
import com.wmdb.model.DbInstance;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

import java.util.Collections;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * 数据资产服务
 * <p>
 * 基于当前真实纳管的数据库实例与脱敏规则表汇总资产概况，不返回任何固定演示假数据。
 * </p>
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class DataAssetService {

    private final DbInstanceMapper dbInstanceMapper;
    private final DataMaskingRuleMapper dataMaskingRuleMapper;

    /**
     * 获取数据库资产真实总览（按已纳管实例与脱敏规则实时统计）
     */
    public Map<String, Object> getAssetOverview() {
        List<DbInstance> instances = dbInstanceMapper.selectList(
                new QueryWrapper<DbInstance>().select("id", "db_type", "env", "status", "database_name"));
        if (instances == null) {
            instances = Collections.emptyList();
        }

        long activeInstances = 0L;
        Set<String> configuredDatabases = new HashSet<>();
        Map<String, Long> dbTypeDistribution = new LinkedHashMap<>();
        Map<String, Long> envDistribution = new LinkedHashMap<>();

        for (DbInstance inst : instances) {
            if (!"DISABLED".equalsIgnoreCase(inst.getStatus())) {
                activeInstances++;
            }
            if (inst.getDatabaseName() != null && !inst.getDatabaseName().isBlank()) {
                configuredDatabases.add(inst.getId() + ":" + inst.getDatabaseName().trim().toLowerCase(Locale.ROOT));
            }
            String dbType = (inst.getDbType() != null && !inst.getDbType().isBlank())
                    ? inst.getDbType().trim().toLowerCase(Locale.ROOT)
                    : "mysql";
            dbTypeDistribution.merge(dbType, 1L, Long::sum);
            String env = (inst.getEnv() != null && !inst.getEnv().isBlank())
                    ? inst.getEnv().trim().toUpperCase(Locale.ROOT)
                    : "UNKNOWN";
            envDistribution.merge(env, 1L, Long::sum);
        }

        long maskingRuleCount = 0L;
        try {
            Long cnt = dataMaskingRuleMapper.selectCount(new QueryWrapper<DataMaskingRule>().eq("status", 1));
            maskingRuleCount = cnt != null ? cnt : 0L;
        } catch (Exception e) {
            log.debug("统计生效脱敏规则失败: {}", e.getMessage());
        }

        Map<String, Object> overview = new LinkedHashMap<>();
        overview.put("instanceCount", instances.size());
        overview.put("activeInstanceCount", activeInstances);
        overview.put("databaseCount", configuredDatabases.size());
        overview.put("maskingRuleCount", maskingRuleCount);
        overview.put("dbTypeDistribution", dbTypeDistribution);
        overview.put("envDistribution", envDistribution);
        overview.put("metadataHarvested", false);
        return overview;
    }

    /**
     * 数据血缘分析（当前未接入真实血缘采集引擎，如实返回空列表而非固定示例关系）
     */
    public List<Map<String, String>> analyzeDataLineage(String tableName) {
        log.debug("Data lineage requested for table [{}], no lineage catalog configured yet", tableName);
        return Collections.emptyList();
    }
}
