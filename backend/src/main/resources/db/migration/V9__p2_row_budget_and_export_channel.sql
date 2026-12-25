-- =========================================================================
-- V9: P2 防拖库日累计敏感行配额管控与加密导出安全分发通道表
-- 兼容 MySQL 8.0 与 H2 MySQL 模式
-- =========================================================================

CREATE TABLE IF NOT EXISTS sensitive_row_budget_config (
    id BIGINT NOT NULL AUTO_INCREMENT PRIMARY KEY,
    tenant_id VARCHAR(50) NOT NULL DEFAULT '1',
    enabled TINYINT(1) NOT NULL DEFAULT 1,
    l4_daily_limit BIGINT NOT NULL DEFAULT 5000,
    l3_daily_limit BIGINT NOT NULL DEFAULT 10000,
    l2_daily_limit BIGINT NOT NULL DEFAULT 50000,
    l1_daily_limit BIGINT NOT NULL DEFAULT 200000,
    alert_threshold_pct INT NOT NULL DEFAULT 80,
    circuit_break_enabled TINYINT(1) NOT NULL DEFAULT 1,
    updated_by VARCHAR(100) DEFAULT NULL,
    updated_at DATETIME DEFAULT NULL,
    UNIQUE KEY uk_row_budget_cfg_tenant (tenant_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

CREATE TABLE IF NOT EXISTS sensitive_row_budget_usage (
    id BIGINT NOT NULL AUTO_INCREMENT PRIMARY KEY,
    tenant_id VARCHAR(50) NOT NULL DEFAULT '1',
    username VARCHAR(128) NOT NULL,
    usage_date VARCHAR(16) NOT NULL,
    sensitivity_level VARCHAR(16) NOT NULL,
    rows_consumed BIGINT NOT NULL DEFAULT 0,
    query_count INT NOT NULL DEFAULT 0,
    last_instance_id BIGINT DEFAULT NULL,
    last_db_name VARCHAR(255) DEFAULT NULL,
    circuit_broken TINYINT(1) NOT NULL DEFAULT 0,
    alert_sent TINYINT(1) NOT NULL DEFAULT 0,
    updated_at DATETIME DEFAULT NULL,
    UNIQUE KEY uk_row_budget_usage (tenant_id, username, usage_date, sensitivity_level),
    KEY idx_row_budget_usage_date (tenant_id, usage_date, circuit_broken)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

CREATE TABLE IF NOT EXISTS export_archive_security (
    id BIGINT NOT NULL AUTO_INCREMENT PRIMARY KEY,
    tenant_id VARCHAR(50) NOT NULL DEFAULT '1',
    export_task_id BIGINT NOT NULL,
    applicant_username VARCHAR(128) NOT NULL,
    archive_format VARCHAR(32) NOT NULL DEFAULT 'ENCRYPTED_ZIP',
    password_sha256 VARCHAR(64) NOT NULL,
    delivery_channel VARCHAR(64) NOT NULL,
    delivery_target VARCHAR(255) DEFAULT NULL,
    delivery_status VARCHAR(32) NOT NULL,
    watermark_fingerprint VARCHAR(128) DEFAULT NULL,
    created_at DATETIME DEFAULT NULL,
    UNIQUE KEY uk_export_archive_sec_task (export_task_id),
    KEY idx_export_archive_sec_tenant (tenant_id, applicant_username, created_at)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;
