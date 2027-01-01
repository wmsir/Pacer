-- ============================================================================
-- Pacer Migration V14: P6 Full Competitor Parity (Flashback, Discovery,
-- Partition Lifecycle, Real DB Inspection, Team Shared Queries, Online DDL)
-- Compatible with MySQL 8.0+ and H2 (MODE=MySQL). Zero JSON column types.
-- ============================================================================

CREATE TABLE IF NOT EXISTS partition_lifecycle_policy (
    id BIGINT NOT NULL AUTO_INCREMENT PRIMARY KEY,
    tenant_id VARCHAR(50) NOT NULL DEFAULT '1',
    policy_name VARCHAR(128) NOT NULL,
    instance_id BIGINT NOT NULL,
    db_name VARCHAR(128) NOT NULL,
    table_name VARCHAR(128) NOT NULL,
    partition_column VARCHAR(64) NOT NULL DEFAULT 'created_at',
    granularity VARCHAR(32) NOT NULL DEFAULT 'MONTHLY',
    advance_count INT NOT NULL DEFAULT 3,
    retention_count INT NOT NULL DEFAULT 12,
    drop_expired INT NOT NULL DEFAULT 0,
    cron_expr VARCHAR(64) NOT NULL DEFAULT '0 15 2 * * ?',
    enabled INT NOT NULL DEFAULT 1,
    last_run_status VARCHAR(32),
    last_run_summary TEXT,
    last_run_at DATETIME,
    created_by BIGINT,
    created_at DATETIME DEFAULT CURRENT_TIMESTAMP,
    updated_at DATETIME DEFAULT CURRENT_TIMESTAMP
);

CREATE INDEX idx_part_policy_tenant ON partition_lifecycle_policy (tenant_id, instance_id, enabled);

CREATE TABLE IF NOT EXISTS sensitive_scan_finding (
    id BIGINT NOT NULL AUTO_INCREMENT PRIMARY KEY,
    tenant_id VARCHAR(50) NOT NULL DEFAULT '1',
    scan_batch_id VARCHAR(64) NOT NULL,
    instance_id BIGINT NOT NULL,
    db_name VARCHAR(128) NOT NULL,
    table_name VARCHAR(128) NOT NULL,
    column_name VARCHAR(128) NOT NULL,
    data_type VARCHAR(64),
    column_comment VARCHAR(255),
    sensitive_category VARCHAR(64) NOT NULL,
    sensitivity_level VARCHAR(16) NOT NULL DEFAULT 'L3',
    confidence_score INT NOT NULL DEFAULT 80,
    recommended_algorithm VARCHAR(64) NOT NULL DEFAULT 'PARTIAL_MASK',
    rule_applied INT NOT NULL DEFAULT 0,
    created_at DATETIME DEFAULT CURRENT_TIMESTAMP
);

CREATE INDEX idx_sens_finding_tenant ON sensitive_scan_finding (tenant_id, instance_id, scan_batch_id);

CREATE TABLE IF NOT EXISTS database_inspection_report (
    id BIGINT NOT NULL AUTO_INCREMENT PRIMARY KEY,
    tenant_id VARCHAR(50) NOT NULL DEFAULT '1',
    report_code VARCHAR(64) NOT NULL,
    instance_id BIGINT NOT NULL,
    instance_name VARCHAR(128) NOT NULL,
    health_score INT NOT NULL DEFAULT 100,
    summary_text TEXT,
    findings_json LONGTEXT,
    metrics_json LONGTEXT,
    created_by BIGINT,
    created_at DATETIME DEFAULT CURRENT_TIMESTAMP
);

CREATE INDEX idx_db_insp_tenant ON database_inspection_report (tenant_id, instance_id, created_at);

CREATE TABLE IF NOT EXISTS team_shared_query (
    id BIGINT NOT NULL AUTO_INCREMENT PRIMARY KEY,
    tenant_id VARCHAR(50) NOT NULL DEFAULT '1',
    title VARCHAR(160) NOT NULL,
    description TEXT,
    resource_group_id BIGINT,
    instance_id BIGINT NOT NULL,
    db_name VARCHAR(128) NOT NULL,
    sql_template TEXT NOT NULL,
    params_schema_json TEXT,
    tags VARCHAR(255),
    permalink_code VARCHAR(64),
    permalink_expires_at DATETIME,
    run_count INT NOT NULL DEFAULT 0,
    created_by BIGINT,
    created_by_name VARCHAR(128),
    created_at DATETIME DEFAULT CURRENT_TIMESTAMP,
    updated_at DATETIME DEFAULT CURRENT_TIMESTAMP
);

CREATE INDEX idx_team_query_tenant ON team_shared_query (tenant_id, resource_group_id);
CREATE INDEX idx_team_query_permalink ON team_shared_query (permalink_code);

CREATE TABLE IF NOT EXISTS online_ddl_control_state (
    id BIGINT NOT NULL AUTO_INCREMENT PRIMARY KEY,
    tenant_id VARCHAR(50) NOT NULL DEFAULT '1',
    ticket_id BIGINT NOT NULL,
    instance_id BIGINT NOT NULL,
    db_name VARCHAR(128),
    table_name VARCHAR(128),
    phase VARCHAR(32) NOT NULL DEFAULT 'PREPARING',
    chunk_size INT NOT NULL DEFAULT 1000,
    max_lag_sec INT NOT NULL DEFAULT 5,
    require_manual_cutover INT NOT NULL DEFAULT 1,
    cutover_approved_by VARCHAR(128),
    disk_check_passed INT NOT NULL DEFAULT 1,
    progress_pct INT NOT NULL DEFAULT 0,
    detail_json TEXT,
    updated_at DATETIME DEFAULT CURRENT_TIMESTAMP,
    UNIQUE (ticket_id)
);
