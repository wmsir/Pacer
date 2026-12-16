
-- V6: 高阶治理表（F13 结构漂移检测 / F14 多库批量发布 / F15 GitOps / F18 时间窗口）
CREATE TABLE schema_baseline (
    id BIGINT IDENTITY(1,1) PRIMARY KEY,
    tenant_id VARCHAR(50) DEFAULT '1' NOT NULL,
    instance_id BIGINT NOT NULL,
    instance_name VARCHAR(128),
    db_name VARCHAR(128) NOT NULL,
    snapshot_json CLOB NOT NULL,
    table_count INT DEFAULT 0 NOT NULL,
    captured_by VARCHAR(64),
    captured_at TIMESTAMP NOT NULL
);
CREATE TABLE schema_drift_record (
    id BIGINT IDENTITY(1,1) PRIMARY KEY,
    tenant_id VARCHAR(50) DEFAULT '1' NOT NULL,
    baseline_id BIGINT NOT NULL,
    instance_id BIGINT NOT NULL,
    instance_name VARCHAR(128),
    db_name VARCHAR(128) NOT NULL,
    has_drift SMALLINT DEFAULT 0 NOT NULL,
    added_tables INT DEFAULT 0 NOT NULL,
    removed_tables INT DEFAULT 0 NOT NULL,
    modified_tables INT DEFAULT 0 NOT NULL,
    diff_summary CLOB,
    diff_ddl CLOB,
    checked_by VARCHAR(64),
    checked_at TIMESTAMP NOT NULL
);
CREATE TABLE batch_release_job (
    id BIGINT IDENTITY(1,1) PRIMARY KEY,
    tenant_id VARCHAR(50) DEFAULT '1' NOT NULL,
    job_name VARCHAR(160) NOT NULL,
    release_mode VARCHAR(32) DEFAULT 'MULTI_SHARD' NOT NULL,
    sql_text CLOB NOT NULL,
    reason VARCHAR(500),
    status VARCHAR(32) DEFAULT 'RUNNING' NOT NULL,
    created_by VARCHAR(64) NOT NULL,
    created_at TIMESTAMP NOT NULL,
    updated_at TIMESTAMP NOT NULL
);
CREATE TABLE batch_release_item (
    id BIGINT IDENTITY(1,1) PRIMARY KEY,
    tenant_id VARCHAR(50) DEFAULT '1' NOT NULL,
    job_id BIGINT NOT NULL,
    stage_order INT DEFAULT 1 NOT NULL,
    env VARCHAR(32),
    instance_id BIGINT NOT NULL,
    instance_name VARCHAR(128),
    db_name VARCHAR(128) NOT NULL,
    ticket_id BIGINT,
    status VARCHAR(32) DEFAULT 'PENDING' NOT NULL,
    message VARCHAR(500),
    updated_at TIMESTAMP NOT NULL
);
CREATE TABLE time_window_policy (
    id BIGINT IDENTITY(1,1) PRIMARY KEY,
    tenant_id VARCHAR(50) DEFAULT '1' NOT NULL,
    policy_name VARCHAR(128) NOT NULL,
    scope_type VARCHAR(32) DEFAULT 'ENV' NOT NULL,
    scope_value VARCHAR(128) NOT NULL,
    action_scope VARCHAR(32) DEFAULT 'CHANGE' NOT NULL,
    allowed_days VARCHAR(32) DEFAULT '1,2,3,4,5',
    allowed_start_time VARCHAR(16) DEFAULT '09:00',
    allowed_end_time VARCHAR(16) DEFAULT '18:00',
    blackout_dates CLOB,
    enabled SMALLINT DEFAULT 1 NOT NULL,
    description VARCHAR(500),
    created_at TIMESTAMP NOT NULL,
    updated_at TIMESTAMP NOT NULL
);
CREATE TABLE gitops_webhook_config (
    id BIGINT IDENTITY(1,1) PRIMARY KEY,
    tenant_id VARCHAR(50) DEFAULT '1' NOT NULL,
    name VARCHAR(128) NOT NULL,
    provider VARCHAR(32) DEFAULT 'GITHUB' NOT NULL,
    repo_full_name VARCHAR(255) NOT NULL,
    target_branch VARCHAR(128) DEFAULT 'main',
    secret_cipher VARCHAR(512),
    api_token_cipher VARCHAR(512),
    api_base_url VARCHAR(255),
    instance_id BIGINT NOT NULL,
    db_name VARCHAR(128) NOT NULL,
    sql_path_pattern VARCHAR(255) DEFAULT '.*\.sql$',
    submitter_username VARCHAR(64) DEFAULT 'admin' NOT NULL,
    enabled SMALLINT DEFAULT 1 NOT NULL,
    last_event_at TIMESTAMP,
    last_ticket_id BIGINT,
    created_at TIMESTAMP NOT NULL
);
