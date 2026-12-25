package com.wmdb.model;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.util.Date;

/**
 * KMS 在线无感密钥轮换与全库凭证重加密任务记录实体
 */
@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
@TableName("kms_key_rotation_job")
public class KmsKeyRotationJob {

    @TableId(type = IdType.AUTO)
    private Long id;

    private Integer fromVersion;

    private Integer toVersion;

    private String operatorUsername;

    private Integer instancesReencrypted;

    private Integer backupsReencrypted;

    private Integer failedCount;

    /** RUNNING | COMPLETED | PARTIAL_FAILED | FAILED */
    private String status;

    private String remark;

    private Date startedAt;

    private Date finishedAt;
}
