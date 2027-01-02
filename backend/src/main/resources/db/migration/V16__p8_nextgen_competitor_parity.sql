-- ============================================================================
-- Pacer Migration V16: P8 Next-Gen Competitor Parity
-- (Column-Level Lineage, Low-Code Published Data APIs, DB Kernel Parameter
--  Baselines, SQL Quality Assertions, Live Collaborative Query Rooms,
--  Mobile Lock-Screen Offline Push Subscriptions)
-- Compatible with MySQL 8.0+ and H2 (MODE=MySQL). Zero JSON column types.
-- ============================================================================

CREATE TABLE IF NOT EXISTS column_lineage_edge (
    id BIGINT NOT NULL AUTO_INCREMENT PRIMARY KEY,
    tenant_id VARCHAR(50) NOT NULL DEFAULT '1',
    source_instance_id BIGINT NOT NULL,
    source_db VARCHAR(128) NOT NULL,
    source_table VARCHAR(128) NOT NULL,
    source_column VARCHAR(128) NOT NULL,
    target_type VARCHAR(32) NOT NULL DEFAULT 'VIEW',
    target_ref_id VARCHAR(128),
    target_name VARCHAR(160) NOT NULL,
    target_column VARCHAR(128) NOT NULL,
    transform_expr TEXT,
    inherited_mask_level VARCHAR(32),
    updated_at DATETIME DEFAULT CURRENT_TIMESTAMP
);

CREATE INDEX idx_col_lineage_src ON column_lineage_edge (tenant_id, source_instance_id, source_db, source_table, source_column);
CREATE INDEX idx_col_lineage_tgt ON column_lineage_edge (tenant_id, target_type, target_name);

CREATE TABLE IF NOT EXISTS published_data_api (
    id BIGINT NOT NULL AUTO_INCREMENT PRIMARY KEY,
    tenant_id VARCHAR(50) NOT NULL DEFAULT '1',
    api_code VARCHAR(64) NOT NULL,
    title VARCHAR(160) NOT NULL,
    description TEXT,
    path_slug VARCHAR(128) NOT NULL,
    instance_id BIGINT NOT NULL,
    db_name VARCHAR(128) NOT NULL,
    parameterized_sql TEXT NOT NULL,
    params_schema_json TEXT,
    scope_token_hash VARCHAR(128) NOT NULL,
    token_prefix VARCHAR(32) NOT NULL,
    qps_limit INT NOT NULL DEFAULT 30,
    cache_ttl_sec INT NOT NULL DEFAULT 30,
    ip_allowlist TEXT,
    enabled INT NOT NULL DEFAULT 1,
    call_count BIGINT NOT NULL DEFAULT 0,
    created_by BIGINT,
    created_at DATETIME DEFAULT CURRENT_TIMESTAMP,
    updated_at DATETIME DEFAULT CURRENT_TIMESTAMP
);

CREATE INDEX idx_pub_api_tenant ON published_data_api (tenant_id, enabled);
CREATE INDEX idx_pub_api_slug ON published_data_api (path_slug);

CREATE TABLE IF NOT EXISTS db_param_baseline_snapshot (
    id BIGINT NOT NULL AUTO_INCREMENT PRIMARY KEY,
    tenant_id VARCHAR(50) NOT NULL DEFAULT '1',
    instance_id BIGINT NOT NULL,
    db_type VARCHAR(32) NOT NULL,
    snapshot_label VARCHAR(160) NOT NULL,
    variables_json LONGTEXT NOT NULL,
    baseline_violations_json TEXT,
    captured_by VARCHAR(128),
    created_at DATETIME DEFAULT CURRENT_TIMESTAMP
);

CREATE INDEX idx_db_param_snap_tenant ON db_param_baseline_snapshot (tenant_id, instance_id, created_at);

CREATE TABLE IF NOT EXISTS sql_quality_assertion (
    id BIGINT NOT NULL AUTO_INCREMENT PRIMARY KEY,
    tenant_id VARCHAR(50) NOT NULL DEFAULT '1',
    suite_name VARCHAR(128) NOT NULL,
    instance_id BIGINT NOT NULL,
    db_name VARCHAR(128) NOT NULL,
    target_table VARCHAR(128),
    assertion_type VARCHAR(32) NOT NULL DEFAULT 'ZERO_ROWS',
    assertion_sql TEXT NOT NULL,
    expected_value VARCHAR(255),
    severity VARCHAR(16) NOT NULL DEFAULT 'BLOCKER',
    bind_to_ticket_execution INT NOT NULL DEFAULT 0,
    enabled INT NOT NULL DEFAULT 1,
    last_status VARCHAR(32),
    last_detail TEXT,
    last_run_at DATETIME,
    created_by BIGINT,
    created_at DATETIME DEFAULT CURRENT_TIMESTAMP
);

CREATE INDEX idx_sql_qa_tenant ON sql_quality_assertion (tenant_id, instance_id, enabled);
CREATE INDEX idx_sql_qa_suite ON sql_quality_assertion (tenant_id, suite_name);

CREATE TABLE IF NOT EXISTS live_collab_query_room (
    id BIGINT NOT NULL AUTO_INCREMENT PRIMARY KEY,
    tenant_id VARCHAR(50) NOT NULL DEFAULT '1',
    room_code VARCHAR(64) NOT NULL,
    title VARCHAR(160) NOT NULL,
    host_username VARCHAR(128) NOT NULL,
    instance_id BIGINT NOT NULL,
    db_name VARCHAR(128) NOT NULL,
    shared_sql LONGTEXT,
    cursor_map_json TEXT,
    last_result_snapshot_json LONGTEXT,
    annotations_json TEXT,
    status VARCHAR(32) NOT NULL DEFAULT 'ACTIVE',
    expires_at DATETIME,
    created_at DATETIME DEFAULT CURRENT_TIMESTAMP,
    updated_at DATETIME DEFAULT CURRENT_TIMESTAMP
);

CREATE INDEX idx_collab_room_code ON live_collab_query_room (tenant_id, room_code);
CREATE INDEX idx_collab_room_status ON live_collab_query_room (tenant_id, status, updated_at);

CREATE TABLE IF NOT EXISTS mobile_push_subscription (
    id BIGINT NOT NULL AUTO_INCREMENT PRIMARY KEY,
    tenant_id VARCHAR(50) NOT NULL DEFAULT '1',
    username VARCHAR(128) NOT NULL,
    device_id VARCHAR(128) NOT NULL,
    platform VARCHAR(32) NOT NULL DEFAULT 'ANDROID',
    push_channel VARCHAR(32) NOT NULL DEFAULT 'WEBHOOK',
    endpoint_url VARCHAR(512) NOT NULL,
    auth_secret_enc TEXT,
    event_types VARCHAR(255) NOT NULL DEFAULT 'ticket.approval,breakglass.activated,cdc.alert,schema.drift',
    enabled INT NOT NULL DEFAULT 1,
    last_pushed_at DATETIME,
    created_at DATETIME DEFAULT CURRENT_TIMESTAMP,
    updated_at DATETIME DEFAULT CURRENT_TIMESTAMP
);

CREATE INDEX idx_mobile_push_user ON mobile_push_subscription (tenant_id, username, enabled);
CREATE INDEX idx_mobile_push_device ON mobile_push_subscription (tenant_id, device_id);
