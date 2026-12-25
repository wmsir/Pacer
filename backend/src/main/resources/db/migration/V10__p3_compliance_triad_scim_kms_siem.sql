-- ============================================================================
-- Pacer Flyway Migration V10: P3 Enterprise Compliance & Security Infrastructure
--   1. Triad Separation (三员分立) & Step-Up MFA
--   2. SCIM 2.0 Provisioning & Mover/Leaver Lifecycle Automation
--   3. KMS Versioned Key Ring & Online Re-Encryption Jobs
--   4. SIEM Real-Time Audit Exporter & WORM Archive Delivery Logs
-- Compatible with MySQL 8.0+ and H2 (MODE=MySQL).
-- ============================================================================

CREATE TABLE IF NOT EXISTS compliance_triad_config (
    id BIGINT NOT NULL AUTO_INCREMENT PRIMARY KEY,
    tenant_id VARCHAR(50) NOT NULL DEFAULT '1',
    triad_enabled TINYINT(1) NOT NULL DEFAULT 0,
    strict_mutual_exclusion TINYINT(1) NOT NULL DEFAULT 1,
    step_up_mfa_enabled TINYINT(1) NOT NULL DEFAULT 0,
    step_up_ttl_seconds INT NOT NULL DEFAULT 300,
    require_step_up_prod_instance TINYINT(1) NOT NULL DEFAULT 1,
    require_step_up_session_kill TINYINT(1) NOT NULL DEFAULT 1,
    require_step_up_dangerous_ddl TINYINT(1) NOT NULL DEFAULT 1,
    require_step_up_masking_rule TINYINT(1) NOT NULL DEFAULT 1,
    require_step_up_export_download TINYINT(1) NOT NULL DEFAULT 1,
    require_step_up_openapi_key TINYINT(1) NOT NULL DEFAULT 1,
    allow_password_fallback TINYINT(1) NOT NULL DEFAULT 1,
    updated_by VARCHAR(100),
    updated_at DATETIME,
    UNIQUE KEY uk_triad_cfg_tenant (tenant_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

CREATE TABLE IF NOT EXISTS step_up_verification_log (
    id BIGINT NOT NULL AUTO_INCREMENT PRIMARY KEY,
    tenant_id VARCHAR(50) NOT NULL DEFAULT '1',
    token_hash VARCHAR(64) NOT NULL,
    username VARCHAR(128) NOT NULL,
    action_code VARCHAR(64) NOT NULL,
    target_ref VARCHAR(255),
    verify_method VARCHAR(32) NOT NULL,
    verified_at DATETIME NOT NULL,
    expires_at DATETIME NOT NULL,
    used_count INT NOT NULL DEFAULT 0,
    client_ip VARCHAR(64),
    UNIQUE KEY uk_step_up_token_hash (token_hash),
    KEY idx_step_up_user_action (tenant_id, username, action_code, expires_at)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

CREATE TABLE IF NOT EXISTS scim_provisioning_config (
    id BIGINT NOT NULL AUTO_INCREMENT PRIMARY KEY,
    tenant_id VARCHAR(50) NOT NULL DEFAULT '1',
    enabled TINYINT(1) NOT NULL DEFAULT 0,
    bearer_token_hash VARCHAR(128),
    bearer_token_hint VARCHAR(32),
    auto_freeze_mover_grants TINYINT(1) NOT NULL DEFAULT 1,
    auto_revoke_leaver_sessions TINYINT(1) NOT NULL DEFAULT 1,
    auto_cancel_leaver_scheduled TINYINT(1) NOT NULL DEFAULT 1,
    fallback_handoff_manager VARCHAR(128),
    updated_by VARCHAR(100),
    updated_at DATETIME,
    UNIQUE KEY uk_scim_cfg_tenant (tenant_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

CREATE TABLE IF NOT EXISTS scim_lifecycle_event (
    id BIGINT NOT NULL AUTO_INCREMENT PRIMARY KEY,
    tenant_id VARCHAR(50) NOT NULL DEFAULT '1',
    event_type VARCHAR(32) NOT NULL,
    external_id VARCHAR(128),
    username VARCHAR(128) NOT NULL,
    previous_department VARCHAR(255),
    new_department VARCHAR(255),
    previous_resource_group VARCHAR(255),
    new_resource_group VARCHAR(255),
    actions_taken TEXT,
    actor VARCHAR(128),
    status VARCHAR(32) NOT NULL DEFAULT 'SUCCESS',
    created_at DATETIME NOT NULL,
    KEY idx_scim_evt_tenant_time (tenant_id, created_at),
    KEY idx_scim_evt_user (username, created_at)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

CREATE TABLE IF NOT EXISTS kms_key_version (
    id BIGINT NOT NULL AUTO_INCREMENT PRIMARY KEY,
    key_version INT NOT NULL,
    key_alias VARCHAR(128) NOT NULL,
    provider_type VARCHAR(32) NOT NULL DEFAULT 'LOCAL_ENVELOPE',
    external_key_ref VARCHAR(255),
    wrapped_dek TEXT,
    key_fingerprint VARCHAR(64) NOT NULL,
    status VARCHAR(32) NOT NULL DEFAULT 'ACTIVE',
    created_by VARCHAR(100),
    created_at DATETIME NOT NULL,
    rotated_at DATETIME,
    UNIQUE KEY uk_kms_key_ver (key_version)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

CREATE TABLE IF NOT EXISTS kms_key_rotation_job (
    id BIGINT NOT NULL AUTO_INCREMENT PRIMARY KEY,
    from_version INT NOT NULL,
    to_version INT NOT NULL,
    operator_username VARCHAR(128) NOT NULL,
    instances_reencrypted INT NOT NULL DEFAULT 0,
    backups_reencrypted INT NOT NULL DEFAULT 0,
    failed_count INT NOT NULL DEFAULT 0,
    status VARCHAR(32) NOT NULL,
    remark VARCHAR(500),
    started_at DATETIME NOT NULL,
    finished_at DATETIME,
    KEY idx_kms_rot_started (started_at)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

CREATE TABLE IF NOT EXISTS siem_export_config (
    id BIGINT NOT NULL AUTO_INCREMENT PRIMARY KEY,
    tenant_id VARCHAR(50) NOT NULL DEFAULT '1',
    enabled TINYINT(1) NOT NULL DEFAULT 0,
    syslog_enabled TINYINT(1) NOT NULL DEFAULT 0,
    syslog_host VARCHAR(255),
    syslog_port INT DEFAULT 514,
    syslog_protocol VARCHAR(16) DEFAULT 'UDP',
    syslog_facility INT DEFAULT 16,
    webhook_enabled TINYINT(1) NOT NULL DEFAULT 0,
    webhook_url VARCHAR(512),
    webhook_secret_cipher TEXT,
    worm_enabled TINYINT(1) NOT NULL DEFAULT 0,
    worm_bucket VARCHAR(128),
    worm_prefix VARCHAR(128) DEFAULT 'audit-worm/',
    retention_days INT DEFAULT 180,
    updated_by VARCHAR(100),
    updated_at DATETIME,
    UNIQUE KEY uk_siem_cfg_tenant (tenant_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

CREATE TABLE IF NOT EXISTS siem_delivery_log (
    id BIGINT NOT NULL AUTO_INCREMENT PRIMARY KEY,
    tenant_id VARCHAR(50) NOT NULL DEFAULT '1',
    audit_log_id BIGINT,
    target_type VARCHAR(32) NOT NULL,
    status VARCHAR(32) NOT NULL,
    latency_ms BIGINT DEFAULT 0,
    error_message VARCHAR(500),
    payload_preview VARCHAR(500),
    created_at DATETIME NOT NULL,
    KEY idx_siem_dlv_tenant_time (tenant_id, created_at)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;
