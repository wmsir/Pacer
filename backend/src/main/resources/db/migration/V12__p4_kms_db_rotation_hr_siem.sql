-- ============================================================================
-- Pacer Flyway Migration V12: P4 Enterprise Infrastructure & Integrations
--   1. External KMS / Vault / Aliyun KMS / AWS KMS / GM HSM Provider Config
--   2. Managed DB Account Auto-Rotation Policies & Dynamic Ephemeral Leases
--   3. SIEM Real-Time Kafka Producer Config
--   4. Native HR Directory Webhooks & Scheduled LDAP/AD Sync Config
-- Compatible with MySQL 8.0+ and H2 (MODE=MySQL).
-- ============================================================================

CREATE TABLE IF NOT EXISTS kms_external_provider_config (
    id BIGINT NOT NULL AUTO_INCREMENT PRIMARY KEY,
    tenant_id VARCHAR(50) NOT NULL DEFAULT '1',
    active_provider VARCHAR(32) NOT NULL DEFAULT 'LOCAL_ENVELOPE',
    endpoint_url VARCHAR(512),
    region VARCHAR(64),
    key_id_or_path VARCHAR(255),
    auth_token_cipher TEXT,
    access_key_id VARCHAR(128),
    access_secret_cipher TEXT,
    tls_verify TINYINT(1) NOT NULL DEFAULT 1,
    updated_by VARCHAR(100),
    updated_at DATETIME,
    UNIQUE KEY uk_kms_ext_tenant (tenant_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

CREATE TABLE IF NOT EXISTS db_account_rotation_policy (
    id BIGINT NOT NULL AUTO_INCREMENT PRIMARY KEY,
    tenant_id VARCHAR(50) NOT NULL DEFAULT '1',
    instance_id BIGINT NOT NULL,
    target_username VARCHAR(128) NOT NULL,
    target_host VARCHAR(128) NOT NULL DEFAULT '%',
    rotation_interval_days INT NOT NULL DEFAULT 30,
    vault_secrets_role VARCHAR(128),
    enabled TINYINT(1) NOT NULL DEFAULT 0,
    last_rotated_at DATETIME,
    next_rotation_at DATETIME,
    last_status VARCHAR(32),
    last_error TEXT,
    updated_by VARCHAR(100),
    updated_at DATETIME,
    UNIQUE KEY uk_db_rot_inst_user (tenant_id, instance_id, target_username, target_host)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

CREATE TABLE IF NOT EXISTS db_ephemeral_credential_lease (
    id BIGINT NOT NULL AUTO_INCREMENT PRIMARY KEY,
    tenant_id VARCHAR(50) NOT NULL DEFAULT '1',
    ticket_id BIGINT,
    instance_id BIGINT NOT NULL,
    db_name VARCHAR(255),
    ephemeral_username VARCHAR(128) NOT NULL,
    lease_source VARCHAR(32) NOT NULL DEFAULT 'DIRECT_DB',
    vault_lease_id VARCHAR(255),
    status VARCHAR(32) NOT NULL DEFAULT 'ACTIVE',
    issued_by VARCHAR(128),
    expires_at DATETIME NOT NULL,
    revoked_at DATETIME,
    created_at DATETIME NOT NULL,
    KEY idx_ephem_lease_exp (status, expires_at)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

CREATE TABLE IF NOT EXISTS siem_kafka_config (
    id BIGINT NOT NULL AUTO_INCREMENT PRIMARY KEY,
    tenant_id VARCHAR(50) NOT NULL DEFAULT '1',
    enabled TINYINT(1) NOT NULL DEFAULT 0,
    bootstrap_servers VARCHAR(512),
    topic VARCHAR(128) NOT NULL DEFAULT 'pacer-audit-events',
    security_protocol VARCHAR(32) NOT NULL DEFAULT 'PLAINTEXT',
    sasl_mechanism VARCHAR(32),
    sasl_username VARCHAR(128),
    sasl_password_cipher TEXT,
    acks VARCHAR(16) NOT NULL DEFAULT 'all',
    updated_by VARCHAR(100),
    updated_at DATETIME,
    UNIQUE KEY uk_siem_kafka_tenant (tenant_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

CREATE TABLE IF NOT EXISTS hr_directory_sync_config (
    id BIGINT NOT NULL AUTO_INCREMENT PRIMARY KEY,
    tenant_id VARCHAR(50) NOT NULL DEFAULT '1',
    enabled TINYINT(1) NOT NULL DEFAULT 0,
    ldap_sync_enabled TINYINT(1) NOT NULL DEFAULT 0,
    ldap_sync_interval_minutes INT NOT NULL DEFAULT 30,
    feishu_webhook_enabled TINYINT(1) NOT NULL DEFAULT 0,
    feishu_encrypt_key_cipher TEXT,
    feishu_verify_token_hash VARCHAR(128),
    dingtalk_webhook_enabled TINYINT(1) NOT NULL DEFAULT 0,
    dingtalk_secret_cipher TEXT,
    wecom_webhook_enabled TINYINT(1) NOT NULL DEFAULT 0,
    wecom_token_hash VARCHAR(128),
    last_sync_at DATETIME,
    last_sync_summary VARCHAR(500),
    updated_by VARCHAR(100),
    updated_at DATETIME,
    UNIQUE KEY uk_hr_sync_tenant (tenant_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;
