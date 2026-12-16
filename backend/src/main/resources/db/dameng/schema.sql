-- ================================================================
-- WMdb 智能云平台 - 国产达梦数据库 (DaMeng DM8 / DM7) 全量表结构
-- 适用引擎：达梦数据库 DM8 / DM7 / DM Enterprise Edition
-- ================================================================

-- 1. 系统角色定义表
CREATE TABLE IF NOT EXISTS sys_role (
  id BIGINT IDENTITY(1, 1) PRIMARY KEY,
  tenant_id VARCHAR(50) NOT NULL,
  role_code VARCHAR(50) NOT NULL,
  role_name VARCHAR(100) NOT NULL,
  description VARCHAR(255),
  CONSTRAINT uk_dm_role UNIQUE (tenant_id, role_code)
);

-- 2. 系统用户实名与鉴权表
CREATE TABLE IF NOT EXISTS sys_user (
  id BIGINT IDENTITY(1, 1) PRIMARY KEY,
  tenant_id VARCHAR(50) NOT NULL,
  username VARCHAR(100) NOT NULL,
  phone VARCHAR(50),
  real_name VARCHAR(100),
  id_card VARCHAR(50),
  email VARCHAR(100),
  resource_group VARCHAR(255),
  password_cipher VARCHAR(255),
  password_hash VARCHAR(255),
  role VARCHAR(100) DEFAULT 'DEV',
  wechat VARCHAR(100),
  work_wechat VARCHAR(100),
  dingtalk VARCHAR(100),
  feishu VARCHAR(100),
  status INT DEFAULT 1,
  email_verified TINYINT DEFAULT 0,
  phone_verified TINYINT DEFAULT 0,
  avatar_url VARCHAR(255),
  created_at DATETIME DEFAULT CURRENT_TIMESTAMP,
  updated_at DATETIME DEFAULT CURRENT_TIMESTAMP,
  CONSTRAINT uk_dm_user UNIQUE (tenant_id, username)
);

-- 3. 业务资源组与审批责任人映射表
CREATE TABLE IF NOT EXISTS resource_group (
  id BIGINT IDENTITY(1, 1) PRIMARY KEY,
  tenant_id VARCHAR(50) NOT NULL,
  group_name VARCHAR(100) NOT NULL,
  dept_name VARCHAR(100),
  dev_lead VARCHAR(100),
  dba_lead VARCHAR(100),
  description VARCHAR(255),
  created_at DATETIME DEFAULT CURRENT_TIMESTAMP,
  updated_at DATETIME DEFAULT CURRENT_TIMESTAMP,
  CONSTRAINT uk_dm_group UNIQUE (tenant_id, group_name)
);

-- 4. 数据库纳管多数据源实例配置表
CREATE TABLE IF NOT EXISTS db_instance (
  id BIGINT IDENTITY(1, 1) PRIMARY KEY,
  tenant_id VARCHAR(50) NOT NULL,
  name VARCHAR(100),
  db_type VARCHAR(50),
  jdbc_url VARCHAR(500),
  read_only_jdbc_url VARCHAR(500),
  username VARCHAR(100),
  password_cipher VARCHAR(255),
  env VARCHAR(20),
  status VARCHAR(20) DEFAULT 'APPROVED',
  CONSTRAINT uk_dm_inst UNIQUE (tenant_id, name)
);

-- 5. SQL 变更审批工单主表
CREATE TABLE IF NOT EXISTS sql_ticket (
  id BIGINT IDENTITY(1, 1) PRIMARY KEY,
  tenant_id VARCHAR(50) NOT NULL,
  instance_id BIGINT NOT NULL,
  type VARCHAR(20) NOT NULL,
  reason VARCHAR(255),
  sql_text TEXT,
  file_url VARCHAR(255),
  status VARCHAR(20) NOT NULL,
  submitter_id BIGINT,
  submitter_id_card VARCHAR(50),
  submit_time DATETIME,
  process_instance_id VARCHAR(64),
  db_name VARCHAR(100),
  applicant_name VARCHAR(100),
  applicant_id_card VARCHAR(50),
  workflow_template_id BIGINT,
  workflow_template_name VARCHAR(100),
  execution_mode VARCHAR(50) DEFAULT 'IMMEDIATE',
  scheduled_time DATETIME,
  batch_size INT,
  interval_ms INT,
  affect_rows_estimate INT,
  actual_affect_rows INT,
  create_time DATETIME DEFAULT CURRENT_TIMESTAMP
);

-- 6. SQL 变更工单详情表
CREATE TABLE IF NOT EXISTS sql_ticket_detail (
  id BIGINT NOT NULL PRIMARY KEY,
  tenant_id VARCHAR(50) NOT NULL,
  ticket_id BIGINT NOT NULL,
  sql_text TEXT,
  attachment_oss_key VARCHAR(255),
  affect_rows_estimate INT,
  actual_affect_rows INT
);

-- 7. 工单操作流水审计表
CREATE TABLE IF NOT EXISTS ticket_operation_log (
  id BIGINT IDENTITY(1, 1) PRIMARY KEY,
  ticket_id BIGINT NOT NULL,
  operator_id_card VARCHAR(50),
  operator_name VARCHAR(100),
  operation_type VARCHAR(50),
  node_name VARCHAR(100),
  comment TEXT,
  tenant_id VARCHAR(50) NOT NULL,
  created_time VARCHAR(50)
);

-- 8. SQL 执行审计与回滚日志表
CREATE TABLE IF NOT EXISTS sql_audit_log (
  id BIGINT IDENTITY(1, 1) PRIMARY KEY,
  tenant_id VARCHAR(50) NOT NULL,
  ticket_id BIGINT,
  execute_sql TEXT,
  cost_time_ms BIGINT,
  status VARCHAR(20),
  error_trace TEXT,
  previous_hash VARCHAR(255),
  current_hash VARCHAR(255),
  rollback_sql TEXT,
  created_at DATETIME DEFAULT CURRENT_TIMESTAMP
);

-- 9. 数据库查询审计日志表
CREATE TABLE IF NOT EXISTS query_audit_log (
  id BIGINT IDENTITY(1, 1) PRIMARY KEY,
  tenant_id VARCHAR(50) NOT NULL,
  instance_id BIGINT,
  db_name VARCHAR(100),
  query_sql TEXT,
  cost_time_ms BIGINT,
  affect_rows BIGINT,
  operator_name VARCHAR(100),
  created_time DATETIME DEFAULT CURRENT_TIMESTAMP
);

-- 10. 动态脱敏规则表
CREATE TABLE IF NOT EXISTS data_masking_rule (
  id BIGINT IDENTITY(1, 1) PRIMARY KEY,
  tenant_id VARCHAR(50) NOT NULL,
  rule_name VARCHAR(100),
  column_pattern VARCHAR(100),
  algorithm VARCHAR(50),
  params VARCHAR(255),
  status INT DEFAULT 1,
  created_at DATETIME DEFAULT CURRENT_TIMESTAMP
);

-- 11. 动态审批流模板配置表
CREATE TABLE IF NOT EXISTS workflow_template (
  id BIGINT IDENTITY(1, 1) PRIMARY KEY,
  tenant_id VARCHAR(50) NOT NULL,
  template_name VARCHAR(100) NOT NULL,
  flow_type VARCHAR(50),
  resource_groups TEXT,
  target_databases TEXT,
  node_config TEXT,
  condition_expression VARCHAR(255),
  is_pinned INT DEFAULT 0,
  description VARCHAR(255),
  created_at DATETIME DEFAULT CURRENT_TIMESTAMP
);


-- ================================================================
-- B21: 达梦 DM8 全量扩展列与新增业务表同步（与 MySQL Flyway V1-V2 对齐）
-- ================================================================
ALTER TABLE sys_role ADD COLUMN permissions TEXT;
ALTER TABLE sys_user ADD COLUMN department VARCHAR(100);
ALTER TABLE sys_user ADD COLUMN job_no VARCHAR(100);
ALTER TABLE sys_user ADD COLUMN notification_prefs VARCHAR(1000);
ALTER TABLE sys_user ADD COLUMN permissions TEXT;
ALTER TABLE sys_user ADD COLUMN ticket_data_scope VARCHAR(50);
ALTER TABLE resource_group ADD COLUMN workflow_templates TEXT;
ALTER TABLE resource_group ADD COLUMN form_config TEXT;
ALTER TABLE resource_group ADD COLUMN status INT DEFAULT 1;
ALTER TABLE resource_group ADD COLUMN create_time DATETIME DEFAULT CURRENT_TIMESTAMP;
ALTER TABLE db_instance ADD COLUMN host VARCHAR(255);
ALTER TABLE db_instance ADD COLUMN port INT;
ALTER TABLE db_instance ADD COLUMN database_name VARCHAR(100);
ALTER TABLE db_instance ADD COLUMN resource_groups TEXT;
ALTER TABLE db_instance ADD COLUMN tags VARCHAR(500);
ALTER TABLE db_instance ADD COLUMN supported_ops VARCHAR(500);
ALTER TABLE db_instance ADD COLUMN connection_tunnel TEXT;
ALTER TABLE db_instance ADD COLUMN fixed_workflow_template_id BIGINT;
ALTER TABLE db_instance ADD COLUMN fixed_workflow_template_name VARCHAR(100);
ALTER TABLE db_instance ADD COLUMN description VARCHAR(500);
ALTER TABLE db_instance ADD COLUMN instance_config TEXT;
ALTER TABLE sql_ticket ADD COLUMN business_key VARCHAR(64);
ALTER TABLE sql_ticket ADD COLUMN risk_level VARCHAR(20);
ALTER TABLE sql_ticket ADD COLUMN flow_instance_id VARCHAR(64);
ALTER TABLE sql_ticket ADD COLUMN execution_window TEXT;
ALTER TABLE sql_ticket_detail ADD COLUMN rollback_sql_text TEXT;
ALTER TABLE sql_ticket_detail ADD COLUMN rollback_oss_key VARCHAR(255);
ALTER TABLE sql_ticket_detail ADD COLUMN custom_field_values TEXT;
ALTER TABLE sql_ticket_detail ADD COLUMN auto_rollback_sql TEXT;
ALTER TABLE sql_audit_log ADD COLUMN executor VARCHAR(100);
ALTER TABLE sql_audit_log ADD COLUMN execute_time VARCHAR(32);
ALTER TABLE sql_audit_log ADD COLUMN hash_version INT DEFAULT 2;
ALTER TABLE workflow_template ADD COLUMN condition_dimension VARCHAR(50) DEFAULT 'AFFECT_ROWS';
ALTER TABLE workflow_template ADD COLUMN affect_rows_threshold INT DEFAULT 1000;
ALTER TABLE workflow_template ADD COLUMN high_risk_role VARCHAR(50) DEFAULT 'DBA';
ALTER TABLE workflow_template ADD COLUMN low_risk_role VARCHAR(50) DEFAULT 'DEV_LEAD';
ALTER TABLE workflow_template ADD COLUMN spel_expression VARCHAR(255) DEFAULT '#{affectRows > 1000}';
ALTER TABLE workflow_template ADD COLUMN trigger_condition VARCHAR(500);
ALTER TABLE workflow_template ADD COLUMN default_execution_mode VARCHAR(255) DEFAULT 'IMMEDIATE';
ALTER TABLE workflow_template ADD COLUMN status INT DEFAULT 1;
ALTER TABLE workflow_template ADD COLUMN auto_execute_non_prod TINYINT DEFAULT 0;

CREATE TABLE IF NOT EXISTS saved_query (
  id BIGINT IDENTITY(1, 1) PRIMARY KEY,
  tenant_id VARCHAR(50) DEFAULT '1',
  user_id BIGINT NOT NULL,
  title VARCHAR(100) NOT NULL,
  sql_text TEXT NOT NULL,
  instance_id BIGINT,
  db_name VARCHAR(100),
  create_time DATETIME DEFAULT CURRENT_TIMESTAMP,
  update_time DATETIME DEFAULT CURRENT_TIMESTAMP
);

CREATE TABLE IF NOT EXISTS open_api_key (
  id BIGINT IDENTITY(1, 1) PRIMARY KEY,
  tenant_id VARCHAR(50) NOT NULL DEFAULT '1',
  name VARCHAR(100) NOT NULL,
  access_key VARCHAR(64) NOT NULL,
  secret_key_cipher VARCHAR(512) NOT NULL,
  principal VARCHAR(100) NOT NULL,
  scopes VARCHAR(255) DEFAULT 'instances:read,tickets:read,tickets:write',
  ip_whitelist VARCHAR(500),
  status INT DEFAULT 1,
  expires_at DATETIME,
  last_used_at DATETIME,
  created_by VARCHAR(100),
  created_at DATETIME DEFAULT CURRENT_TIMESTAMP,
  updated_at DATETIME DEFAULT CURRENT_TIMESTAMP,
  CONSTRAINT uk_dm_openapi_ak UNIQUE (access_key)
);

CREATE TABLE IF NOT EXISTS ticket_statement_result (
  id BIGINT IDENTITY(1, 1) PRIMARY KEY,
  tenant_id VARCHAR(50) NOT NULL DEFAULT '1',
  ticket_id BIGINT NOT NULL,
  stmt_index INT NOT NULL,
  sql_text TEXT,
  exec_mode VARCHAR(64),
  status VARCHAR(20) NOT NULL,
  affected_rows BIGINT DEFAULT 0,
  cost_time_ms BIGINT DEFAULT 0,
  error_message TEXT,
  executed_at DATETIME DEFAULT CURRENT_TIMESTAMP
);

CREATE TABLE IF NOT EXISTS client_startup_log (
  id BIGINT IDENTITY(1, 1) PRIMARY KEY,
  install_id VARCHAR(64) NOT NULL,
  app_name VARCHAR(64) NOT NULL,
  app_version VARCHAR(32) NOT NULL,
  os_name VARCHAR(32),
  arch VARCHAR(32),
  client_ip VARCHAR(64) NOT NULL,
  local_ip VARCHAR(64),
  locale VARCHAR(24),
  trigger_type VARCHAR(24),
  latest_version VARCHAR(32),
  has_update TINYINT DEFAULT 0,
  user_agent VARCHAR(255),
  created_at DATETIME DEFAULT CURRENT_TIMESTAMP
);

-- F1: 可配置 SQL 审核规则库
CREATE TABLE IF NOT EXISTS sql_audit_rule (
  id BIGINT IDENTITY(1,1) PRIMARY KEY,
  tenant_id VARCHAR(50) DEFAULT '1' NOT NULL,
  rule_code VARCHAR(64) NOT NULL,
  rule_name VARCHAR(120) NOT NULL,
  category VARCHAR(32) NOT NULL,
  edition VARCHAR(20) DEFAULT 'COMMUNITY' NOT NULL,
  severity VARCHAR(16) DEFAULT 'WARN' NOT NULL,
  enabled INT DEFAULT 1 NOT NULL,
  env_scope VARCHAR(20) DEFAULT 'ALL' NOT NULL,
  db_types VARCHAR(128) DEFAULT 'ALL' NOT NULL,
  param_value VARCHAR(255),
  description VARCHAR(500),
  fix_suggestion VARCHAR(500),
  built_in INT DEFAULT 1 NOT NULL,
  created_at TIMESTAMP DEFAULT CURRENT_TIMESTAMP,
  updated_at TIMESTAMP DEFAULT CURRENT_TIMESTAMP
);

-- B7/F3: 动态审批阶段运行时表 & F2: 库表级临时查询权限申请表
CREATE TABLE IF NOT EXISTS ticket_approval_stage (
  id BIGINT IDENTITY(1,1) PRIMARY KEY,
  tenant_id VARCHAR(50) DEFAULT '1' NOT NULL,
  ticket_id BIGINT NOT NULL,
  stage_order INT NOT NULL,
  stage_name VARCHAR(120) NOT NULL,
  approver_type VARCHAR(32) DEFAULT 'ROLE' NOT NULL,
  approver_value VARCHAR(255),
  approval_mode VARCHAR(24) DEFAULT 'ORSIGN' NOT NULL,
  required_approvers TEXT,
  approved_by TEXT,
  status VARCHAR(24) DEFAULT 'PENDING' NOT NULL,
  timeout_minutes INT DEFAULT 0,
  escalate_to_role VARCHAR(64),
  escalate_to_user VARCHAR(100),
  reminded_at TIMESTAMP,
  activated_at TIMESTAMP,
  completed_at TIMESTAMP,
  last_comment VARCHAR(500)
);

CREATE TABLE IF NOT EXISTS query_access_request (
  id BIGINT IDENTITY(1,1) PRIMARY KEY,
  tenant_id VARCHAR(50) DEFAULT '1' NOT NULL,
  applicant_username VARCHAR(100) NOT NULL,
  applicant_name VARCHAR(100),
  instance_id BIGINT NOT NULL,
  instance_name VARCHAR(120),
  db_name VARCHAR(120) NOT NULL,
  table_names TEXT NOT NULL,
  reason VARCHAR(500),
  expire_hours INT DEFAULT 24 NOT NULL,
  status VARCHAR(24) DEFAULT 'PENDING' NOT NULL,
  approver_username VARCHAR(100),
  approver_name VARCHAR(100),
  approve_comment VARCHAR(500),
  approved_at TIMESTAMP,
  expires_at TIMESTAMP,
  created_at TIMESTAMP DEFAULT CURRENT_TIMESTAMP,
  updated_at TIMESTAMP DEFAULT CURRENT_TIMESTAMP
);

-- F6: 异步数据导出工单 & F9: AI 按人每日配额
CREATE TABLE IF NOT EXISTS data_export_task (
  id BIGINT IDENTITY(1,1) PRIMARY KEY,
  tenant_id VARCHAR(50) DEFAULT '1' NOT NULL,
  applicant_username VARCHAR(100) NOT NULL,
  applicant_name VARCHAR(100),
  instance_id BIGINT NOT NULL,
  instance_name VARCHAR(120),
  db_name VARCHAR(120) NOT NULL,
  sql_text CLOB NOT NULL,
  reason VARCHAR(500),
  max_rows INT DEFAULT 50000 NOT NULL,
  format VARCHAR(16) DEFAULT 'CSV' NOT NULL,
  status VARCHAR(24) DEFAULT 'PENDING' NOT NULL,
  approver_username VARCHAR(100),
  approver_name VARCHAR(100),
  approve_comment VARCHAR(500),
  exported_rows BIGINT DEFAULT 0,
  file_path VARCHAR(500),
  file_size_bytes BIGINT DEFAULT 0,
  error_message CLOB,
  expires_at TIMESTAMP,
  created_at TIMESTAMP DEFAULT CURRENT_TIMESTAMP,
  updated_at TIMESTAMP DEFAULT CURRENT_TIMESTAMP
);

CREATE TABLE IF NOT EXISTS ai_usage_quota (
  id BIGINT IDENTITY(1,1) PRIMARY KEY,
  tenant_id VARCHAR(50) DEFAULT '1' NOT NULL,
  username VARCHAR(100) NOT NULL,
  usage_date VARCHAR(16) NOT NULL,
  call_count INT DEFAULT 0 NOT NULL,
  updated_at TIMESTAMP DEFAULT CURRENT_TIMESTAMP
);

-- V6: 高阶治理表（F13 结构漂移检�?/ F14 多库批量发布 / F15 GitOps / F18 时间窗口�?CREATE TABLE schema_baseline (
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
