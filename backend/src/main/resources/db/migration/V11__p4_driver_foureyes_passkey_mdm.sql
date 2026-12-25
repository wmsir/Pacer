-- ============================================================================
-- Pacer Flyway Migration V11: P4 Core Security & Enterprise Bridges
--   1. Non-Whitelist JDBC Driver Four-Eyes Approval (driver_approval_request)
--   2. WebAuthn / Passkey Step-Up MFA Credentials (user_passkey_credential)
--   3. Desktop Client MDM Governance Policy (desktop_mdm_policy)
-- Compatible with MySQL 8.0+ and H2 (MODE=MySQL).
-- ============================================================================

CREATE TABLE IF NOT EXISTS driver_approval_request (
    id BIGINT NOT NULL AUTO_INCREMENT PRIMARY KEY,
    tenant_id VARCHAR(50) NOT NULL DEFAULT '1',
    jar_filename VARCHAR(255) NOT NULL,
    sha256_hash VARCHAR(64) NOT NULL,
    file_size_bytes BIGINT NOT NULL DEFAULT 0,
    uploader_username VARCHAR(128) NOT NULL,
    reason VARCHAR(500) DEFAULT NULL,
    status VARCHAR(32) NOT NULL DEFAULT 'PENDING_SEC_APPROVAL',
    approver_username VARCHAR(128) DEFAULT NULL,
    approver_comment VARCHAR(500) DEFAULT NULL,
    approved_at DATETIME DEFAULT NULL,
    created_at DATETIME NOT NULL,
    updated_at DATETIME NOT NULL,
    KEY idx_drv_appr_sha (tenant_id, sha256_hash, status)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

CREATE TABLE IF NOT EXISTS user_passkey_credential (
    id BIGINT NOT NULL AUTO_INCREMENT PRIMARY KEY,
    tenant_id VARCHAR(50) NOT NULL DEFAULT '1',
    username VARCHAR(128) NOT NULL,
    credential_id VARCHAR(255) NOT NULL,
    public_key_spki TEXT NOT NULL,
    algorithm VARCHAR(32) NOT NULL DEFAULT 'ES256',
    sign_count BIGINT NOT NULL DEFAULT 0,
    device_name VARCHAR(128) DEFAULT NULL,
    transports VARCHAR(128) DEFAULT NULL,
    last_used_at DATETIME DEFAULT NULL,
    created_at DATETIME NOT NULL,
    UNIQUE KEY uk_passkey_cred_id (credential_id),
    KEY idx_passkey_user (tenant_id, username)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

CREATE TABLE IF NOT EXISTS desktop_mdm_policy (
    id BIGINT NOT NULL AUTO_INCREMENT PRIMARY KEY,
    tenant_id VARCHAR(50) NOT NULL DEFAULT '1',
    allow_direct_connections TINYINT(1) NOT NULL DEFAULT 1,
    allow_local_unwatermarked_export TINYINT(1) NOT NULL DEFAULT 1,
    allow_dbeaver_import TINYINT(1) NOT NULL DEFAULT 1,
    allow_connection_export TINYINT(1) NOT NULL DEFAULT 1,
    allow_local_mcp_managed TINYINT(1) NOT NULL DEFAULT 0,
    enforce_managed_gateway TINYINT(1) NOT NULL DEFAULT 0,
    vault_lock_timeout_sec INT NOT NULL DEFAULT 900,
    sync_desktop_audit_to_server TINYINT(1) NOT NULL DEFAULT 1,
    updated_by VARCHAR(100) DEFAULT NULL,
    updated_at DATETIME DEFAULT NULL,
    UNIQUE KEY uk_desktop_mdm_tenant (tenant_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;
