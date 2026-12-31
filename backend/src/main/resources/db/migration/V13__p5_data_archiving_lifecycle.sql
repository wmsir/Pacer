-- ============================================================================
-- Pacer Migration V13: P5 Data Archiving Lifecycle & Job Execution Logs
--   1. data_archive_policy  (Lifecycle archiving rules & throttling policies)
--   2. data_archive_job_log (Dry-run / execution logs with checksum & pause metrics)
-- Compatible with MySQL 8.0+ and H2 (MODE=MySQL).
-- ============================================================================

CREATE TABLE IF NOT EXISTS data_archive_policy (
    id BIGINT NOT NULL AUTO_INCREMENT PRIMARY KEY,
    tenant_id VARCHAR(50) NOT NULL DEFAULT '1',
    policy_name VARCHAR(128) NOT NULL,
    source_instance_id BIGINT NOT NULL,
    source_db_name VARCHAR(128) NOT NULL,
    source_table_name VARCHAR(128) NOT NULL,
    pk_column VARCHAR(64) NOT NULL DEFAULT 'id',
    filter_condition TEXT NOT NULL,
    retention_days INT NOT NULL DEFAULT 180,
    target_mode VARCHAR(32) NOT NULL DEFAULT 'ARCHIVE_DB',
    target_instance_id BIGINT,
    target_db_name VARCHAR(128),
    target_table_name VARCHAR(128),
    batch_size INT NOT NULL DEFAULT 1000,
    sleep_ms INT NOT NULL DEFAULT 100,
    max_active_locks INT NOT NULL DEFAULT 5,
    purge_source TINYINT(1) NOT NULL DEFAULT 0,
    schedule_cron VARCHAR(64),
    enabled TINYINT(1) NOT NULL DEFAULT 1,
    last_run_at DATETIME,
    last_status VARCHAR(32),
    last_summary VARCHAR(500),
    created_by VARCHAR(100),
    updated_by VARCHAR(100),
    created_at DATETIME,
    updated_at DATETIME,
    UNIQUE KEY uk_data_archive_policy_name (tenant_id, policy_name),
    KEY idx_data_archive_policy_src (tenant_id, source_instance_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

CREATE TABLE IF NOT EXISTS data_archive_job_log (
    id BIGINT NOT NULL AUTO_INCREMENT PRIMARY KEY,
    tenant_id VARCHAR(50) NOT NULL DEFAULT '1',
    policy_id BIGINT NOT NULL,
    policy_name VARCHAR(128),
    dry_run TINYINT(1) NOT NULL DEFAULT 0,
    matched_rows BIGINT NOT NULL DEFAULT 0,
    archived_rows BIGINT NOT NULL DEFAULT 0,
    purged_rows BIGINT NOT NULL DEFAULT 0,
    checksum_verified TINYINT(1) NOT NULL DEFAULT 0,
    throttled_pauses INT NOT NULL DEFAULT 0,
    cold_file_path VARCHAR(512),
    status VARCHAR(32) NOT NULL DEFAULT 'RUNNING',
    summary VARCHAR(500),
    error_message TEXT,
    triggered_by VARCHAR(100),
    started_at DATETIME,
    finished_at DATETIME,
    KEY idx_data_archive_job_policy (tenant_id, policy_id, started_at),
    KEY idx_data_archive_job_status (tenant_id, status)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;
