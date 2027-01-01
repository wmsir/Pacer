package com.wmdb.model;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableField;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.util.Date;

/**
 * 版本化 Schema 迁移台账实体
 */
@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
@TableName("schema_migration_ledger")
public class SchemaMigrationLedger {

    @TableId(type = IdType.AUTO)
    private Long id;

    private String tenantId;

    private Long instanceId;

    private String dbName;

    private Integer versionRank;

    private String versionTag;

    private String description;

    private String scriptName;

    private String scriptSql;

    @TableField("checksum_crc32")
    private String checksumCrc32;

    private Integer baselineFlag;

    private Long executionMs;

    private Long ticketId;

    private String installedBy;

    private String state;

    private Date installedAt;
}
