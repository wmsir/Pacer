-- ============================================================================
-- Pacer Migration V18: P10 Zenith Competitor Excellence
-- (Query Plan Regression Baselines, JIT Ephemeral DB Access Grants,
--  Policy-as-Code Custom SQL Audit DSL Rules, PG Row-Level Security Sandbox
--  Records, Fail-Closed Pre-Change Ticket Rollback Snapshots)
-- Compatible with MySQL 8.0+ and H2 (MODE=MySQL). Zero JSON column types.
-- ============================================================================

CREATE TABLE IF NOT EXISTS sql_plan_baseline (
    id BIGINT NOT NULL AUTO_INCREMENT PRIMARY KEY,
    tenant_id VARCHAR(50) NOT NULL DEFAULT '1',
    instance_id BIGINT NOT NULL,
    db_name VARCHAR(128) NOT NULL,
    sql_fingerprint VARCHAR(64) NOT NULL,
    sample_sql LONGTEXT NOT NULL,
    baseline_plan_sig VARCHAR(128) NOT NULL,
    baseline_access_type VARCHAR(64),
    baseline_cost DOUBLE,
    latest_plan_sig VARCHAR(128),
    latest_access_type VARCHAR(64),
    latest_cost DOUBLE,
    regression_type VARCHAR(64) NOT NULL DEFAULT 'NONE',
    pinned_hint_sql LONGTEXT,
    status VARCHAR(32) NOT NULL DEFAULT 'HEALTHY',
    checked_at DATETIME DEFAULT CURRENT_TIMESTAMP,
    created_at DATETIME DEFAULT CURRENT_TIMESTAMP
);

CREATE INDEX idx_plan_base_tenant_inst ON sql_plan_baseline (tenant_id, instance_id, status);
CREATE INDEX idx_plan_base_fp ON sql_plan_baseline (tenant_id, instance_id, sql_fingerprint);

CREATE TABLE IF NOT EXISTS jit_ephemeral_grant (
    id BIGINT NOT NULL AUTO_INCREMENT PRIMARY KEY,
    tenant_id VARCHAR(50) NOT NULL DEFAULT '1',
    grant_code VARCHAR(64) NOT NULL,
    username VARCHAR(128) NOT NULL,
    instance_id BIGINT NOT NULL,
    db_name VARCHAR(128) NOT NULL,
    privilege_scope VARCHAR(32) NOT NULL DEFAULT 'READ_ONLY',
    table_scope TEXT,
    duration_minutes INT NOT NULL DEFAULT 30,
    reason VARCHAR(512) NOT NULL,
    status VARCHAR(32) NOT NULL DEFAULT 'PENDING',
    approved_by VARCHAR(128),
    ephemeral_token_hash VARCHAR(128),
    session_transcript_json LONGTEXT,
    activated_at DATETIME,
    expires_at DATETIME,
    revoked_at DATETIME,
    revoke_reason VARCHAR(255),
    created_at DATETIME DEFAULT CURRENT_TIMESTAMP
);

CREATE INDEX idx_jit_grant_tenant_status ON jit_ephemeral_grant (tenant_id, status, expires_at);
CREATE INDEX idx_jit_grant_user ON jit_ephemeral_grant (tenant_id, username, created_at);

CREATE TABLE IF NOT EXISTS custom_policy_dsl_rule (
    id BIGINT NOT NULL AUTO_INCREMENT PRIMARY KEY,
    tenant_id VARCHAR(50) NOT NULL DEFAULT '1',
    rule_code VARCHAR(64) NOT NULL,
    title VARCHAR(160) NOT NULL,
    category VARCHAR(32) NOT NULL DEFAULT 'DDL',
    severity VARCHAR(16) NOT NULL DEFAULT 'WARN',
    env_scope VARCHAR(16) NOT NULL DEFAULT 'ALL',
    dsl_kind VARCHAR(48) NOT NULL,
    dsl_config_json TEXT NOT NULL,
    positive_samples_json LONGTEXT,
    negative_samples_json LONGTEXT,
    enabled INT NOT NULL DEFAULT 1,
    last_test_passed INT,
    created_by VARCHAR(128),
    created_at DATETIME DEFAULT CURRENT_TIMESTAMP,
    updated_at DATETIME DEFAULT CURRENT_TIMESTAMP
);

CREATE INDEX idx_policy_dsl_tenant ON custom_policy_dsl_rule (tenant_id, enabled, dsl_kind);
CREATE INDEX idx_policy_dsl_code ON custom_policy_dsl_rule (tenant_id, rule_code);

CREATE TABLE IF NOT EXISTS rls_policy_sandbox_record (
    id BIGINT NOT NULL AUTO_INCREMENT PRIMARY KEY,
    tenant_id VARCHAR(50) NOT NULL DEFAULT '1',
    instance_id BIGINT NOT NULL,
    db_name VARCHAR(128) NOT NULL,
    schema_name VARCHAR(128) NOT NULL DEFAULT 'public',
    table_name VARCHAR(128) NOT NULL,
    policy_name VARCHAR(128) NOT NULL,
    command_scope VARCHAR(32) NOT NULL DEFAULT 'ALL',
    target_roles VARCHAR(255),
    using_expr TEXT,
    with_check_expr TEXT,
    generated_ddl LONGTEXT NOT NULL,
    last_sim_summary_json LONGTEXT,
    created_by VARCHAR(128),
    created_at DATETIME DEFAULT CURRENT_TIMESTAMP
);

CREATE INDEX idx_rls_sandbox_inst ON rls_policy_sandbox_record (tenant_id, instance_id, table_name);

CREATE TABLE IF NOT EXISTS ticket_rollback_snapshot (
    id BIGINT NOT NULL AUTO_INCREMENT PRIMARY KEY,
    tenant_id VARCHAR(50) NOT NULL DEFAULT '1',
    ticket_id BIGINT NOT NULL,
    instance_id BIGINT NOT NULL,
    db_name VARCHAR(128) NOT NULL,
    statement_count INT NOT NULL DEFAULT 0,
    backed_up_rows INT NOT NULL DEFAULT 0,
    fail_closed_enforced INT NOT NULL DEFAULT 0,
    rollback_sql LONGTEXT NOT NULL,
    snapshot_sha256 VARCHAR(64) NOT NULL,
    restore_ticket_id BIGINT,
    status VARCHAR(32) NOT NULL DEFAULT 'READY',
    created_at DATETIME DEFAULT CURRENT_TIMESTAMP
);

CREATE INDEX idx_rollback_snap_ticket ON ticket_rollback_snapshot (tenant_id, ticket_id, status);
CREATE INDEX idx_rollback_snap_inst ON ticket_rollback_snapshot (tenant_id, instance_id, created_at);
