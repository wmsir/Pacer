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
 * 加密导出压缩包与带外解压密码分发安全元数据实体（仅存密码哈希，绝不落库或回传明文密码）
 */
@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
@TableName("export_archive_security")
public class ExportArchiveSecurity {

    @TableId(type = IdType.AUTO)
    private Long id;

    private String tenantId;

    private Long exportTaskId;

    private String applicantUsername;

    /** ENCRYPTED_ZIP / PLAIN_CSV */
    private String archiveFormat;

    /** 解压密码 SHA-256 十六进制摘要（绝不存储明文） */
    private String passwordSha256;

    /** WECOM / EMAIL / DINGTALK_NOTICE / FEISHU_NOTICE / WEBHOOK_NOTICE / NONE */
    private String deliveryChannel;

    /** 脱敏后的接收目标（如脱敏邮箱或工号） */
    private String deliveryTarget;

    /** DELIVERED / FALLBACK_NOTICE / PENDING_MANUAL */
    private String deliveryStatus;

    /** 导出文件零宽盲水印短指纹 */
    private String watermarkFingerprint;

    private Date createdAt;
}
