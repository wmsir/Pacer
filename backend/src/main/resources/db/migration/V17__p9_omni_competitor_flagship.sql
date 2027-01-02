-- ============================================================================
-- Pacer Migration V17: P9 Omni Competitor Flagship Parity
-- (Logical Sharded DB Groups & Canary Wave Rollouts, ASH Active Session
--  History Wait Samples, Hypothetical/Invisible Index What-If Experiments,
--  Automated PII Discovery Findings, Outbound Event Webhooks,
--  Transactional SQL Unit Test Cases)
-- Compatible with MySQL 8.0+ and H2 (MODE=MySQL). Zero JSON column types.
-- ============================================================================

CREATE TABLE IF NOT EXISTS logical_shard_group (
    id BIGINT NOT NULL AUTO_INCREMENT PRIMARY KEY,
    tenant_id VARCHAR(50) NOT NULL DEFAULT '1',
    group_code VARCHAR(64) NOT NULL,
    title VARCHAR(160) NOT NULL,
    logical_table_pattern VARCHAR(160) NOT NULL,
    shard_key_column VARCHAR(128),
    routing_strategy VARCHAR(32) NOT NULL DEFAULT 'HASH_MOD',
    shard_topology_json LONGTEXT NOT NULL,
    canary_policy_json TEXT,
    enabled INT NOT NULL DEFAULT 1,
    last_rollout_status VARCHAR(32),
    last_rollout_json LONGTEXT,
    created_by BIGINT,
    created_at DATETIME DEFAULT CURRENT_TIMESTAMP,
    updated_at DATETIME DEFAULT CURRENT_TIMESTAMP
);

CREATE INDEX idx_shard_group_tenant ON logical_shard_group (tenant_id, enabled);
CREATE INDEX idx_shard_group_code ON logical_shard_group (tenant_id, group_code);

CREATE TABLE IF NOT EXISTS ash_wait_sample (
    id BIGINT NOT NULL AUTO_INCREMENT PRIMARY KEY,
    tenant_id VARCHAR(50) NOT NULL DEFAULT '1',
    instance_id BIGINT NOT NULL,
    db_name VARCHAR(128),
    sampled_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP,
    wait_category VARCHAR(32) NOT NULL DEFAULT 'CPU',
    wait_event VARCHAR(128) NOT NULL,
    active_sessions INT NOT NULL DEFAULT 1,
    blocking_session_id VARCHAR(64),
    sql_fingerprint VARCHAR(64),
    sample_sql TEXT
);

CREATE INDEX idx_ash_sample_inst_time ON ash_wait_sample (tenant_id, instance_id, sampled_at);
CREATE INDEX idx_ash_sample_cat ON ash_wait_sample (tenant_id, instance_id, wait_category);

CREATE TABLE IF NOT EXISTS index_whatif_experiment (
    id BIGINT NOT NULL AUTO_INCREMENT PRIMARY KEY,
    tenant_id VARCHAR(50) NOT NULL DEFAULT '1',
    instance_id BIGINT NOT NULL,
    db_name VARCHAR(128) NOT NULL,
    table_name VARCHAR(128) NOT NULL,
    experiment_mode VARCHAR(32) NOT NULL DEFAULT 'HYPOTHETICAL_CREATE',
    index_name VARCHAR(128) NOT NULL,
    index_ddl TEXT NOT NULL,
    target_sql TEXT,
    cost_before DOUBLE,
    cost_after DOUBLE,
    improvement_pct DOUBLE,
    status VARCHAR(32) NOT NULL DEFAULT 'SIMULATED',
    detail_json LONGTEXT,
    created_by VARCHAR(128),
    created_at DATETIME DEFAULT CURRENT_TIMESTAMP
);

CREATE INDEX idx_whatif_exp_inst ON index_whatif_experiment (tenant_id, instance_id, created_at);
CREATE INDEX idx_whatif_exp_mode ON index_whatif_experiment (tenant_id, experiment_mode, status);

CREATE TABLE IF NOT EXISTS pii_discovery_finding (
    id BIGINT NOT NULL AUTO_INCREMENT PRIMARY KEY,
    tenant_id VARCHAR(50) NOT NULL DEFAULT '1',
    instance_id BIGINT NOT NULL,
    db_name VARCHAR(128) NOT NULL,
    table_name VARCHAR(128) NOT NULL,
    column_name VARCHAR(128) NOT NULL,
    data_type VARCHAR(64),
    detected_pii_type VARCHAR(32) NOT NULL,
    confidence_score INT NOT NULL DEFAULT 80,
    evidence_summary VARCHAR(512),
    recommended_mask_type VARCHAR(32) NOT NULL DEFAULT 'PARTIAL_MASK',
    bound_rule_id BIGINT,
    status VARCHAR(32) NOT NULL DEFAULT 'PENDING',
    scanned_at DATETIME DEFAULT CURRENT_TIMESTAMP
);

CREATE INDEX idx_pii_finding_inst ON pii_discovery_finding (tenant_id, instance_id, status);
CREATE INDEX idx_pii_finding_col ON pii_discovery_finding (tenant_id, instance_id, db_name, table_name, column_name);

CREATE TABLE IF NOT EXISTS data_change_webhook (
    id BIGINT NOT NULL AUTO_INCREMENT PRIMARY KEY,
    tenant_id VARCHAR(50) NOT NULL DEFAULT '1',
    webhook_code VARCHAR(64) NOT NULL,
    title VARCHAR(160) NOT NULL,
    event_topics VARCHAR(255) NOT NULL DEFAULT 'ticket.executed,data_api.invoked,quality.failed,pii.found,shard.rollout,cdc.lag',
    target_url VARCHAR(512) NOT NULL,
    hmac_secret_enc TEXT,
    custom_headers_json TEXT,
    retry_max INT NOT NULL DEFAULT 3,
    enabled INT NOT NULL DEFAULT 1,
    success_count BIGINT NOT NULL DEFAULT 0,
    failure_count BIGINT NOT NULL DEFAULT 0,
    last_status_code INT,
    last_dead_letter_json LONGTEXT,
    last_triggered_at DATETIME,
    created_at DATETIME DEFAULT CURRENT_TIMESTAMP,
    updated_at DATETIME DEFAULT CURRENT_TIMESTAMP
);

CREATE INDEX idx_webhook_tenant ON data_change_webhook (tenant_id, enabled);
CREATE INDEX idx_webhook_code ON data_change_webhook (tenant_id, webhook_code);

CREATE TABLE IF NOT EXISTS sql_unit_test_case (
    id BIGINT NOT NULL AUTO_INCREMENT PRIMARY KEY,
    tenant_id VARCHAR(50) NOT NULL DEFAULT '1',
    suite_name VARCHAR(128) NOT NULL,
    case_name VARCHAR(160) NOT NULL,
    instance_id BIGINT NOT NULL,
    db_name VARCHAR(128) NOT NULL,
    setup_sql LONGTEXT,
    act_sql LONGTEXT NOT NULL,
    assertion_mode VARCHAR(32) NOT NULL DEFAULT 'EXPECTED_SCALAR',
    expected_json TEXT,
    last_status VARCHAR(32),
    last_duration_ms BIGINT,
    last_message TEXT,
    last_run_at DATETIME,
    created_at DATETIME DEFAULT CURRENT_TIMESTAMP
);

CREATE INDEX idx_sql_unit_test_suite ON sql_unit_test_case (tenant_id, suite_name, instance_id);
CREATE INDEX idx_sql_unit_test_status ON sql_unit_test_case (tenant_id, last_status);
