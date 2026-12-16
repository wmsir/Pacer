
-- V6: 高阶治理表（F13 结构漂移检测 / F14 多库批量发布 / F15 GitOps / F18 时间窗口）
CREATE TABLE IF NOT EXISTS schema_baseline (
    id BIGSERIAL PRIMARY KEY,
    tenant_id VARCHAR(50) NOT NULL DEFAULT '1',
    instance_id BIGINT NOT NULL,
    instance_name VARCHAR(128),
    db_name VARCHAR(128) NOT NULL,
    snapshot_json TEXT NOT NULL,
    table_count INT NOT NULL DEFAULT 0,
    captured_by VARCHAR(64),
    captured_at TIMESTAMP NOT NULL
);
CREATE TABLE IF NOT EXISTS schema_drift_record (
    id BIGSERIAL PRIMARY KEY,
    tenant_id VARCHAR(50) NOT NULL DEFAULT '1',
    baseline_id BIGINT NOT NULL,
    instance_id BIGINT NOT NULL,
    instance_name VARCHAR(128),
    db_name VARCHAR(128) NOT NULL,
    has_drift SMALLINT NOT NULL DEFAULT 0,
    added_tables INT NOT NULL DEFAULT 0,
    removed_tables INT NOT NULL DEFAULT 0,
    modified_tables INT NOT NULL DEFAULT 0,
    diff_summary TEXT,
    diff_ddl TEXT,
    checked_by VARCHAR(64),
    checked_at TIMESTAMP NOT NULL
);
CREATE TABLE IF NOT EXISTS batch_release_job (
    id BIGSERIAL PRIMARY KEY,
    tenant_id VARCHAR(50) NOT NULL DEFAULT '1',
    job_name VARCHAR(160) NOT NULL,
    release_mode VARCHAR(32) NOT NULL DEFAULT 'MULTI_SHARD',
    sql_text TEXT NOT NULL,
    reason VARCHAR(500),
    status VARCHAR(32) NOT NULL DEFAULT 'RUNNING',
    created_by VARCHAR(64) NOT NULL,
    created_at TIMESTAMP NOT NULL,
    updated_at TIMESTAMP NOT NULL
);
CREATE TABLE IF NOT EXISTS batch_release_item (
    id BIGSERIAL PRIMARY KEY,
    tenant_id VARCHAR(50) NOT NULL DEFAULT '1',
    job_id BIGINT NOT NULL,
    stage_order INT NOT NULL DEFAULT 1,
    env VARCHAR(32),
    instance_id BIGINT NOT NULL,
    instance_name VARCHAR(128),
    db_name VARCHAR(128) NOT NULL,
    ticket_id BIGINT,
    status VARCHAR(32) NOT NULL DEFAULT 'PENDING',
    message VARCHAR(500),
    updated_at TIMESTAMP NOT NULL
);
CREATE TABLE IF NOT EXISTS time_window_policy (
    id BIGSERIAL PRIMARY KEY,
    tenant_id VARCHAR(50) NOT NULL DEFAULT '1',
    policy_name VARCHAR(128) NOT NULL,
    scope_type VARCHAR(32) NOT NULL DEFAULT 'ENV',
    scope_value VARCHAR(128) NOT NULL,
    action_scope VARCHAR(32) NOT NULL DEFAULT 'CHANGE',
    allowed_days VARCHAR(32) DEFAULT '1,2,3,4,5',
    allowed_start_time VARCHAR(16) DEFAULT '09:00',
    allowed_end_time VARCHAR(16) DEFAULT '18:00',
    blackout_dates TEXT,
    enabled SMALLINT NOT NULL DEFAULT 1,
    description VARCHAR(500),
    created_at TIMESTAMP NOT NULL,
    updated_at TIMESTAMP NOT NULL
);
CREATE TABLE IF NOT EXISTS gitops_webhook_config (
    id BIGSERIAL PRIMARY KEY,
    tenant_id VARCHAR(50) NOT NULL DEFAULT '1',
    name VARCHAR(128) NOT NULL,
    provider VARCHAR(32) NOT NULL DEFAULT 'GITHUB',
    repo_full_name VARCHAR(255) NOT NULL,
    target_branch VARCHAR(128) DEFAULT 'main',
    secret_cipher VARCHAR(512),
    api_token_cipher VARCHAR(512),
    api_base_url VARCHAR(255),
    instance_id BIGINT NOT NULL,
    db_name VARCHAR(128) NOT NULL,
    sql_path_pattern VARCHAR(255) DEFAULT '.*\.sql$',
    submitter_username VARCHAR(64) NOT NULL DEFAULT 'admin',
    enabled SMALLINT NOT NULL DEFAULT 1,
    last_event_at TIMESTAMP,
    last_ticket_id BIGINT,
    created_at TIMESTAMP NOT NULL
);
