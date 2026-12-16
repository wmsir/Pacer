-- =========================================================================
-- V6: 企业高阶治理与多引擎扩展表（F13 结构漂移检测 / F14 多库批量发布 / F15 GitOps / F18 时间窗口）
-- =========================================================================

CREATE TABLE IF NOT EXISTS schema_baseline (
    id BIGINT NOT NULL AUTO_INCREMENT PRIMARY KEY,
    tenant_id VARCHAR(50) NOT NULL DEFAULT '1',
    instance_id BIGINT NOT NULL,
    instance_name VARCHAR(128) DEFAULT NULL,
    db_name VARCHAR(128) NOT NULL,
    snapshot_json LONGTEXT NOT NULL,
    table_count INT NOT NULL DEFAULT 0,
    captured_by VARCHAR(64) DEFAULT NULL,
    captured_at DATETIME NOT NULL,
    UNIQUE KEY uk_schema_baseline_inst_db (tenant_id, instance_id, db_name),
    KEY idx_schema_baseline_inst (instance_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

CREATE TABLE IF NOT EXISTS schema_drift_record (
    id BIGINT NOT NULL AUTO_INCREMENT PRIMARY KEY,
    tenant_id VARCHAR(50) NOT NULL DEFAULT '1',
    baseline_id BIGINT NOT NULL,
    instance_id BIGINT NOT NULL,
    instance_name VARCHAR(128) DEFAULT NULL,
    db_name VARCHAR(128) NOT NULL,
    has_drift TINYINT(1) NOT NULL DEFAULT 0,
    added_tables INT NOT NULL DEFAULT 0,
    removed_tables INT NOT NULL DEFAULT 0,
    modified_tables INT NOT NULL DEFAULT 0,
    diff_summary TEXT,
    diff_ddl LONGTEXT,
    checked_by VARCHAR(64) DEFAULT NULL,
    checked_at DATETIME NOT NULL,
    KEY idx_drift_baseline (baseline_id, checked_at),
    KEY idx_drift_inst (instance_id, checked_at)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

CREATE TABLE IF NOT EXISTS batch_release_job (
    id BIGINT NOT NULL AUTO_INCREMENT PRIMARY KEY,
    tenant_id VARCHAR(50) NOT NULL DEFAULT '1',
    job_name VARCHAR(160) NOT NULL,
    release_mode VARCHAR(32) NOT NULL DEFAULT 'MULTI_SHARD',
    sql_text LONGTEXT NOT NULL,
    reason VARCHAR(500) DEFAULT NULL,
    status VARCHAR(32) NOT NULL DEFAULT 'RUNNING',
    created_by VARCHAR(64) NOT NULL,
    created_at DATETIME NOT NULL,
    updated_at DATETIME NOT NULL,
    KEY idx_batch_job_tenant (tenant_id, created_at)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

CREATE TABLE IF NOT EXISTS batch_release_item (
    id BIGINT NOT NULL AUTO_INCREMENT PRIMARY KEY,
    tenant_id VARCHAR(50) NOT NULL DEFAULT '1',
    job_id BIGINT NOT NULL,
    stage_order INT NOT NULL DEFAULT 1,
    env VARCHAR(32) DEFAULT NULL,
    instance_id BIGINT NOT NULL,
    instance_name VARCHAR(128) DEFAULT NULL,
    db_name VARCHAR(128) NOT NULL,
    ticket_id BIGINT DEFAULT NULL,
    status VARCHAR(32) NOT NULL DEFAULT 'PENDING',
    message VARCHAR(500) DEFAULT NULL,
    updated_at DATETIME NOT NULL,
    KEY idx_batch_item_job (job_id, stage_order),
    KEY idx_batch_item_ticket (ticket_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

CREATE TABLE IF NOT EXISTS time_window_policy (
    id BIGINT NOT NULL AUTO_INCREMENT PRIMARY KEY,
    tenant_id VARCHAR(50) NOT NULL DEFAULT '1',
    policy_name VARCHAR(128) NOT NULL,
    scope_type VARCHAR(32) NOT NULL DEFAULT 'ENV',
    scope_value VARCHAR(128) NOT NULL,
    action_scope VARCHAR(32) NOT NULL DEFAULT 'CHANGE',
    allowed_days VARCHAR(32) DEFAULT '1,2,3,4,5',
    allowed_start_time VARCHAR(16) DEFAULT '09:00',
    allowed_end_time VARCHAR(16) DEFAULT '18:00',
    blackout_dates TEXT,
    enabled TINYINT(1) NOT NULL DEFAULT 1,
    description VARCHAR(500) DEFAULT NULL,
    created_at DATETIME NOT NULL,
    updated_at DATETIME NOT NULL,
    KEY idx_tw_policy_tenant (tenant_id, enabled)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

CREATE TABLE IF NOT EXISTS gitops_webhook_config (
    id BIGINT NOT NULL AUTO_INCREMENT PRIMARY KEY,
    tenant_id VARCHAR(50) NOT NULL DEFAULT '1',
    name VARCHAR(128) NOT NULL,
    provider VARCHAR(32) NOT NULL DEFAULT 'GITHUB',
    repo_full_name VARCHAR(255) NOT NULL,
    target_branch VARCHAR(128) DEFAULT 'main',
    secret_cipher VARCHAR(512) DEFAULT NULL,
    api_token_cipher VARCHAR(512) DEFAULT NULL,
    api_base_url VARCHAR(255) DEFAULT NULL,
    instance_id BIGINT NOT NULL,
    db_name VARCHAR(128) NOT NULL,
    sql_path_pattern VARCHAR(255) DEFAULT '.*\\.sql$',
    submitter_username VARCHAR(64) NOT NULL DEFAULT 'admin',
    enabled TINYINT(1) NOT NULL DEFAULT 1,
    last_event_at DATETIME DEFAULT NULL,
    last_ticket_id BIGINT DEFAULT NULL,
    created_at DATETIME NOT NULL,
    KEY idx_gitops_repo (provider, repo_full_name, enabled)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;
