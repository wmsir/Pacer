-- =========================================================================
-- V7: 桌面端连接配置与凭据云端加密备份表（支持登录官方账号跨电脑同步直连）
-- =========================================================================

CREATE TABLE IF NOT EXISTS client_connection_backup (
    id BIGINT NOT NULL AUTO_INCREMENT PRIMARY KEY,
    tenant_id VARCHAR(50) NOT NULL DEFAULT '1',
    user_identifier VARCHAR(128) NOT NULL,
    format_version INT NOT NULL DEFAULT 1,
    encrypted_payload LONGTEXT NOT NULL,
    payload_sha256 VARCHAR(64) NOT NULL,
    device_name VARCHAR(128) DEFAULT NULL,
    app_version VARCHAR(32) DEFAULT NULL,
    project_count INT NOT NULL DEFAULT 0,
    connection_count INT NOT NULL DEFAULT 0,
    credential_count INT NOT NULL DEFAULT 0,
    has_sync_passphrase TINYINT(1) NOT NULL DEFAULT 0,
    revision BIGINT NOT NULL DEFAULT 1,
    updated_at DATETIME NOT NULL,
    created_at DATETIME NOT NULL,
    UNIQUE KEY uk_client_backup_tenant_user (tenant_id, user_identifier)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;
