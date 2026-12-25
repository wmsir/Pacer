package com.wmdb.model;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableField;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import com.fasterxml.jackson.annotation.JsonProperty;
import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.util.Date;

/**
 * SIEM 实时审计流 Kafka 通道配置实体（P4）
 */
@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
@TableName("siem_kafka_config")
public class SiemKafkaConfig {

    @TableId(type = IdType.AUTO)
    private Long id;

    private String tenantId;

    private Boolean enabled;

    private String bootstrapServers;

    private String topic;

    /** PLAINTEXT | SSL | SASL_PLAINTEXT | SASL_SSL */
    private String securityProtocol;

    /** PLAIN | SCRAM-SHA-256 | SCRAM-SHA-512 */
    private String saslMechanism;

    private String saslUsername;

    /** SASL 认证密码密文，禁止对外序列化 */
    @JsonProperty(access = JsonProperty.Access.WRITE_ONLY)
    private String saslPasswordCipher;

    /** all | 1 | 0 */
    private String acks;

    private String updatedBy;

    private Date updatedAt;

    @TableField(exist = false)
    private Boolean hasSaslPassword;

    @TableField(exist = false)
    private Long sentCount;

    @TableField(exist = false)
    private Long failedCount;

    @TableField(exist = false)
    private Date lastSuccessAt;

    @TableField(exist = false)
    private String lastError;
}
