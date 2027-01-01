-- ============================================================================
-- Pacer Migration V15: P7 Ultimate Competitor Parity
-- (CDC Streaming Replication, Versioned Schema Migration Ledger, SQL Workload
--  Replay, Database Branching Sandbox, Zero-SQL Ops Action Cards, Scheduled
--  Masked Report Subscriptions, Collaborative Web SQL Notebooks)
-- Compatible with MySQL 8.0+ and H2 (MODE=MySQL). Zero JSON column types.
-- ============================================================================

CREATE TABLE IF NOT EXISTS cdc_replication_pipeline (
    id BIGINT NOT NULL AUTO_INCREMENT PRIMARY KEY,
    tenant_id VARCHAR(50) NOT NULL DEFAULT '1',
    pipeline_name VARCHAR(160) NOT NULL,
    source_instance_id BIGINT NOT NULL,
    source_db_name VARCHAR(128) NOT NULL,
    target_instance_id BIGINT NOT NULL,
    target_db_name VARCHAR(128) NOT NULL,
    table_filter TEXT,
    sync_mode VARCHAR(32) NOT NULL DEFAULT 'FULL_AND_INCREMENTAL',
    checkpoint_pos VARCHAR(255),
    anti_loop_tag VARCHAR(64) NOT NULL DEFAULT 'pacer_cdc_v1',
    lag_ms BIGINT NOT NULL DEFAULT 0,
    rows_synced BIGINT NOT NULL DEFAULT 0,
    checksum_status VARCHAR(32) NOT NULL DEFAULT 'PENDING',
    status VARCHAR(32) NOT NULL DEFAULT 'IDLE',
    last_error TEXT,
    created_by BIGINT,
    created_at DATETIME DEFAULT CURRENT_TIMESTAMP,
    updated_at DATETIME DEFAULT CURRENT_TIMESTAMP
);

CREATE INDEX idx_cdc_pipeline_tenant ON cdc_replication_pipeline (tenant_id, status);
CREATE INDEX idx_cdc_pipeline_src ON cdc_replication_pipeline (tenant_id, source_instance_id, target_instance_id);

CREATE TABLE IF NOT EXISTS schema_migration_ledger (
    id BIGINT NOT NULL AUTO_INCREMENT PRIMARY KEY,
    tenant_id VARCHAR(50) NOT NULL DEFAULT '1',
    instance_id BIGINT NOT NULL,
    db_name VARCHAR(128) NOT NULL,
    version_rank INT NOT NULL DEFAULT 1,
    version_tag VARCHAR(64) NOT NULL,
    description VARCHAR(255) NOT NULL,
    script_name VARCHAR(255) NOT NULL,
    script_sql LONGTEXT NOT NULL,
    checksum_crc32 VARCHAR(64) NOT NULL,
    baseline_flag INT NOT NULL DEFAULT 0,
    execution_ms BIGINT NOT NULL DEFAULT 0,
    ticket_id BIGINT,
    installed_by VARCHAR(128),
    state VARCHAR(32) NOT NULL DEFAULT 'PENDING',
    installed_at DATETIME DEFAULT CURRENT_TIMESTAMP
);

CREATE INDEX idx_schema_mig_tenant ON schema_migration_ledger (tenant_id, instance_id, db_name, version_rank);
CREATE INDEX idx_schema_mig_state ON schema_migration_ledger (tenant_id, state);

CREATE TABLE IF NOT EXISTS workload_replay_job (
    id BIGINT NOT NULL AUTO_INCREMENT PRIMARY KEY,
    tenant_id VARCHAR(50) NOT NULL DEFAULT '1',
    job_name VARCHAR(160) NOT NULL,
    source_instance_id BIGINT NOT NULL,
    target_instance_id BIGINT NOT NULL,
    db_name VARCHAR(128) NOT NULL,
    speed_multiplier INT NOT NULL DEFAULT 1,
    captured_queries_json LONGTEXT,
    total_queries INT NOT NULL DEFAULT 0,
    error_count INT NOT NULL DEFAULT 0,
    result_diff_count INT NOT NULL DEFAULT 0,
    p95_source_ms BIGINT NOT NULL DEFAULT 0,
    p95_target_ms BIGINT NOT NULL DEFAULT 0,
    report_json LONGTEXT,
    status VARCHAR(32) NOT NULL DEFAULT 'CREATED',
    created_by BIGINT,
    created_at DATETIME DEFAULT CURRENT_TIMESTAMP,
    finished_at DATETIME
);

CREATE INDEX idx_replay_job_tenant ON workload_replay_job (tenant_id, status, created_at);

CREATE TABLE IF NOT EXISTS db_sandbox_branch (
    id BIGINT NOT NULL AUTO_INCREMENT PRIMARY KEY,
    tenant_id VARCHAR(50) NOT NULL DEFAULT '1',
    branch_name VARCHAR(128) NOT NULL,
    parent_instance_id BIGINT NOT NULL,
    parent_db_name VARCHAR(128) NOT NULL,
    branch_schema_name VARCHAR(128) NOT NULL,
    seed_mode VARCHAR(32) NOT NULL DEFAULT 'SCHEMA_ONLY',
    sample_rows_limit INT NOT NULL DEFAULT 100,
    ttl_hours INT NOT NULL DEFAULT 24,
    expires_at DATETIME,
    merged_ticket_id BIGINT,
    status VARCHAR(32) NOT NULL DEFAULT 'ACTIVE',
    created_by BIGINT,
    created_at DATETIME DEFAULT CURRENT_TIMESTAMP
);

CREATE INDEX idx_sandbox_branch_tenant ON db_sandbox_branch (tenant_id, status, expires_at);

CREATE TABLE IF NOT EXISTS ops_action_card (
    id BIGINT NOT NULL AUTO_INCREMENT PRIMARY KEY,
    tenant_id VARCHAR(50) NOT NULL DEFAULT '1',
    card_code VARCHAR(64) NOT NULL,
    title VARCHAR(160) NOT NULL,
    category VARCHAR(64) NOT NULL DEFAULT 'GENERAL',
    description TEXT,
    instance_id BIGINT NOT NULL,
    db_name VARCHAR(128) NOT NULL,
    action_kind VARCHAR(32) NOT NULL DEFAULT 'READ_LOOKUP',
    parameterized_sql TEXT NOT NULL,
    form_fields_json TEXT,
    allowed_roles VARCHAR(255) NOT NULL DEFAULT 'ALL',
    require_approval INT NOT NULL DEFAULT 0,
    run_count INT NOT NULL DEFAULT 0,
    enabled INT NOT NULL DEFAULT 1,
    created_by BIGINT,
    created_at DATETIME DEFAULT CURRENT_TIMESTAMP,
    updated_at DATETIME DEFAULT CURRENT_TIMESTAMP
);

CREATE INDEX idx_ops_card_tenant ON ops_action_card (tenant_id, enabled, category);
CREATE INDEX idx_ops_card_code ON ops_action_card (tenant_id, card_code);

CREATE TABLE IF NOT EXISTS scheduled_report_subscription (
    id BIGINT NOT NULL AUTO_INCREMENT PRIMARY KEY,
    tenant_id VARCHAR(50) NOT NULL DEFAULT '1',
    title VARCHAR(160) NOT NULL,
    instance_id BIGINT NOT NULL,
    db_name VARCHAR(128) NOT NULL,
    sql_query TEXT NOT NULL,
    cron_expr VARCHAR(64) NOT NULL DEFAULT '0 0 9 * * ?',
    chart_type VARCHAR(32) NOT NULL DEFAULT 'TABLE',
    delivery_channel VARCHAR(32) NOT NULL DEFAULT 'FEISHU',
    recipients_config TEXT,
    encrypt_attachment INT NOT NULL DEFAULT 1,
    enabled INT NOT NULL DEFAULT 1,
    last_run_at DATETIME,
    last_run_status VARCHAR(32),
    last_run_summary TEXT,
    created_by BIGINT,
    created_at DATETIME DEFAULT CURRENT_TIMESTAMP,
    updated_at DATETIME DEFAULT CURRENT_TIMESTAMP
);

CREATE INDEX idx_sched_report_tenant ON scheduled_report_subscription (tenant_id, enabled);

CREATE TABLE IF NOT EXISTS sql_notebook_doc (
    id BIGINT NOT NULL AUTO_INCREMENT PRIMARY KEY,
    tenant_id VARCHAR(50) NOT NULL DEFAULT '1',
    title VARCHAR(160) NOT NULL,
    description TEXT,
    cells_json LONGTEXT,
    shared_flag INT NOT NULL DEFAULT 0,
    tags VARCHAR(255),
    created_by BIGINT,
    created_by_name VARCHAR(128),
    created_at DATETIME DEFAULT CURRENT_TIMESTAMP,
    updated_at DATETIME DEFAULT CURRENT_TIMESTAMP
);

CREATE INDEX idx_sql_notebook_tenant ON sql_notebook_doc (tenant_id, shared_flag, updated_at);
