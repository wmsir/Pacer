-- ================================================================
-- WMdb 智能云平台 - 华为 openGauss / 高斯数据库 (openGauss / PostgreSQL) 全量表结构
-- 适用引擎：openGauss 2.0+ / 3.0+ / 5.0+ / 统信 UOS / PostgreSQL 12+
-- ================================================================

-- 1. 系统角色定义表
CREATE TABLE IF NOT EXISTS sys_role (
  id BIGSERIAL PRIMARY KEY,
  tenant_id VARCHAR(50) NOT NULL,
  role_code VARCHAR(50) NOT NULL,
  role_name VARCHAR(100) NOT NULL,
  description VARCHAR(255),
  CONSTRAINT uk_og_role UNIQUE (tenant_id, role_code)
);

-- 2. 系统用户实名与鉴权表
CREATE TABLE IF NOT EXISTS sys_user (
  id BIGSERIAL PRIMARY KEY,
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
  email_verified SMALLINT DEFAULT 0,
  phone_verified SMALLINT DEFAULT 0,
  avatar_url VARCHAR(255),
  created_at TIMESTAMP DEFAULT CURRENT_TIMESTAMP,
  updated_at TIMESTAMP DEFAULT CURRENT_TIMESTAMP,
  CONSTRAINT uk_og_user UNIQUE (tenant_id, username)
);

-- 3. 业务资源组与审批责任人映射表
CREATE TABLE IF NOT EXISTS resource_group (
  id BIGSERIAL PRIMARY KEY,
  tenant_id VARCHAR(50) NOT NULL,
  group_name VARCHAR(100) NOT NULL,
  dept_name VARCHAR(100),
  dev_lead VARCHAR(100),
  dba_lead VARCHAR(100),
  description VARCHAR(255),
  created_at TIMESTAMP DEFAULT CURRENT_TIMESTAMP,
  updated_at TIMESTAMP DEFAULT CURRENT_TIMESTAMP,
  CONSTRAINT uk_og_group UNIQUE (tenant_id, group_name)
);

-- 4. 数据库纳管多数据源实例配置表
CREATE TABLE IF NOT EXISTS db_instance (
  id BIGSERIAL PRIMARY KEY,
  tenant_id VARCHAR(50) NOT NULL,
  name VARCHAR(100),
  db_type VARCHAR(50),
  jdbc_url VARCHAR(500),
  read_only_jdbc_url VARCHAR(500),
  username VARCHAR(100),
  password_cipher VARCHAR(255),
  env VARCHAR(20),
  status VARCHAR(20) DEFAULT 'APPROVED',
  CONSTRAINT uk_og_inst UNIQUE (tenant_id, name)
);

-- 5. SQL 变更审批工单主表
CREATE TABLE IF NOT EXISTS sql_ticket (
  id BIGSERIAL PRIMARY KEY,
  tenant_id VARCHAR(50) NOT NULL,
  instance_id BIGINT NOT NULL,
  type VARCHAR(20) NOT NULL,
  reason VARCHAR(255),
  sql_text TEXT,
  file_url VARCHAR(255),
  status VARCHAR(20) NOT NULL,
  submitter_id BIGINT,
  submitter_id_card VARCHAR(50),
  submit_time TIMESTAMP,
  process_instance_id VARCHAR(64),
  db_name VARCHAR(100),
  applicant_name VARCHAR(100),
  applicant_id_card VARCHAR(50),
  workflow_template_id BIGINT,
  workflow_template_name VARCHAR(100),
  execution_mode VARCHAR(50) DEFAULT 'IMMEDIATE',
  scheduled_time TIMESTAMP,
  batch_size INT,
  interval_ms INT,
  affect_rows_estimate INT,
  actual_affect_rows INT,
  create_time TIMESTAMP DEFAULT CURRENT_TIMESTAMP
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
  id BIGSERIAL PRIMARY KEY,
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
  id BIGSERIAL PRIMARY KEY,
  tenant_id VARCHAR(50) NOT NULL,
  ticket_id BIGINT,
  execute_sql TEXT,
  cost_time_ms BIGINT,
  status VARCHAR(20),
  error_trace TEXT,
  previous_hash VARCHAR(255),
  current_hash VARCHAR(255),
  rollback_sql TEXT,
  created_at TIMESTAMP DEFAULT CURRENT_TIMESTAMP
);

-- 9. 数据库查询审计日志表
CREATE TABLE IF NOT EXISTS query_audit_log (
  id BIGSERIAL PRIMARY KEY,
  tenant_id VARCHAR(50) NOT NULL,
  instance_id BIGINT,
  db_name VARCHAR(100),
  query_sql TEXT,
  cost_time_ms BIGINT,
  affect_rows BIGINT,
  operator_name VARCHAR(100),
  created_time TIMESTAMP DEFAULT CURRENT_TIMESTAMP
);

-- 10. 动态脱敏规则表
CREATE TABLE IF NOT EXISTS data_masking_rule (
  id BIGSERIAL PRIMARY KEY,
  tenant_id VARCHAR(50) NOT NULL,
  rule_name VARCHAR(100),
  column_pattern VARCHAR(100),
  algorithm VARCHAR(50),
  params VARCHAR(255),
  status INT DEFAULT 1,
  created_at TIMESTAMP DEFAULT CURRENT_TIMESTAMP
);

-- 11. 动态审批流模板配置表
CREATE TABLE IF NOT EXISTS workflow_template (
  id BIGSERIAL PRIMARY KEY,
  tenant_id VARCHAR(50) NOT NULL,
  template_name VARCHAR(100) NOT NULL,
  flow_type VARCHAR(50),
  resource_groups TEXT,
  target_databases TEXT,
  node_config TEXT,
  condition_expression VARCHAR(255),
  is_pinned INT DEFAULT 0,
  description VARCHAR(255),
  created_at TIMESTAMP DEFAULT CURRENT_TIMESTAMP
);


-- ================================================================
-- B21: openGauss / PostgreSQL 全量扩展列与新增业务表同步（与 MySQL Flyway V1-V2 对齐）
-- ================================================================
ALTER TABLE sys_role ADD COLUMN IF NOT EXISTS permissions TEXT;
ALTER TABLE sys_user ADD COLUMN IF NOT EXISTS department VARCHAR(100);
ALTER TABLE sys_user ADD COLUMN IF NOT EXISTS job_no VARCHAR(100);
ALTER TABLE sys_user ADD COLUMN IF NOT EXISTS notification_prefs VARCHAR(1000);
ALTER TABLE sys_user ADD COLUMN IF NOT EXISTS permissions TEXT;
ALTER TABLE sys_user ADD COLUMN IF NOT EXISTS ticket_data_scope VARCHAR(50);
ALTER TABLE resource_group ADD COLUMN IF NOT EXISTS workflow_templates TEXT;
ALTER TABLE resource_group ADD COLUMN IF NOT EXISTS form_config TEXT;
ALTER TABLE resource_group ADD COLUMN IF NOT EXISTS status INT DEFAULT 1;
ALTER TABLE resource_group ADD COLUMN IF NOT EXISTS create_time TIMESTAMP DEFAULT CURRENT_TIMESTAMP;
ALTER TABLE db_instance ADD COLUMN IF NOT EXISTS host VARCHAR(255);
ALTER TABLE db_instance ADD COLUMN IF NOT EXISTS port INT;
ALTER TABLE db_instance ADD COLUMN IF NOT EXISTS database_name VARCHAR(100);
ALTER TABLE db_instance ADD COLUMN IF NOT EXISTS resource_groups TEXT;
ALTER TABLE db_instance ADD COLUMN IF NOT EXISTS tags VARCHAR(500);
ALTER TABLE db_instance ADD COLUMN IF NOT EXISTS supported_ops VARCHAR(500);
ALTER TABLE db_instance ADD COLUMN IF NOT EXISTS connection_tunnel TEXT;
ALTER TABLE db_instance ADD COLUMN IF NOT EXISTS fixed_workflow_template_id BIGINT;
ALTER TABLE db_instance ADD COLUMN IF NOT EXISTS fixed_workflow_template_name VARCHAR(100);
ALTER TABLE db_instance ADD COLUMN IF NOT EXISTS description VARCHAR(500);
ALTER TABLE db_instance ADD COLUMN IF NOT EXISTS instance_config TEXT;
ALTER TABLE sql_ticket ADD COLUMN IF NOT EXISTS business_key VARCHAR(64);
ALTER TABLE sql_ticket ADD COLUMN IF NOT EXISTS risk_level VARCHAR(20);
ALTER TABLE sql_ticket ADD COLUMN IF NOT EXISTS flow_instance_id VARCHAR(64);
ALTER TABLE sql_ticket ADD COLUMN IF NOT EXISTS execution_window TEXT;
ALTER TABLE sql_ticket_detail ADD COLUMN IF NOT EXISTS rollback_sql_text TEXT;
ALTER TABLE sql_ticket_detail ADD COLUMN IF NOT EXISTS rollback_oss_key VARCHAR(255);
ALTER TABLE sql_ticket_detail ADD COLUMN IF NOT EXISTS custom_field_values TEXT;
ALTER TABLE sql_ticket_detail ADD COLUMN IF NOT EXISTS auto_rollback_sql TEXT;
ALTER TABLE sql_audit_log ADD COLUMN IF NOT EXISTS executor VARCHAR(100);
ALTER TABLE sql_audit_log ADD COLUMN IF NOT EXISTS execute_time VARCHAR(32);
ALTER TABLE sql_audit_log ADD COLUMN IF NOT EXISTS hash_version INT DEFAULT 2;
ALTER TABLE workflow_template ADD COLUMN IF NOT EXISTS condition_dimension VARCHAR(50) DEFAULT 'AFFECT_ROWS';
ALTER TABLE workflow_template ADD COLUMN IF NOT EXISTS affect_rows_threshold INT DEFAULT 1000;
ALTER TABLE workflow_template ADD COLUMN IF NOT EXISTS high_risk_role VARCHAR(50) DEFAULT 'DBA';
ALTER TABLE workflow_template ADD COLUMN IF NOT EXISTS low_risk_role VARCHAR(50) DEFAULT 'DEV_LEAD';
ALTER TABLE workflow_template ADD COLUMN IF NOT EXISTS spel_expression VARCHAR(255) DEFAULT '#{affectRows > 1000}';
ALTER TABLE workflow_template ADD COLUMN IF NOT EXISTS trigger_condition VARCHAR(500);
ALTER TABLE workflow_template ADD COLUMN IF NOT EXISTS default_execution_mode VARCHAR(255) DEFAULT 'IMMEDIATE';
ALTER TABLE workflow_template ADD COLUMN IF NOT EXISTS status INT DEFAULT 1;
ALTER TABLE workflow_template ADD COLUMN IF NOT EXISTS auto_execute_non_prod SMALLINT DEFAULT 0;

CREATE TABLE IF NOT EXISTS saved_query (
  id BIGSERIAL PRIMARY KEY,
  tenant_id VARCHAR(50) DEFAULT '1',
  user_id BIGINT NOT NULL,
  title VARCHAR(100) NOT NULL,
  sql_text TEXT NOT NULL,
  instance_id BIGINT,
  db_name VARCHAR(100),
  create_time TIMESTAMP DEFAULT CURRENT_TIMESTAMP,
  update_time TIMESTAMP DEFAULT CURRENT_TIMESTAMP
);

CREATE TABLE IF NOT EXISTS open_api_key (
  id BIGSERIAL PRIMARY KEY,
  tenant_id VARCHAR(50) NOT NULL DEFAULT '1',
  name VARCHAR(100) NOT NULL,
  access_key VARCHAR(64) NOT NULL,
  secret_key_cipher VARCHAR(512) NOT NULL,
  principal VARCHAR(100) NOT NULL,
  scopes VARCHAR(255) DEFAULT 'instances:read,tickets:read,tickets:write',
  ip_whitelist VARCHAR(500),
  status INT DEFAULT 1,
  expires_at TIMESTAMP,
  last_used_at TIMESTAMP,
  created_by VARCHAR(100),
  created_at TIMESTAMP DEFAULT CURRENT_TIMESTAMP,
  updated_at TIMESTAMP DEFAULT CURRENT_TIMESTAMP,
  CONSTRAINT uk_og_openapi_ak UNIQUE (access_key)
);

CREATE TABLE IF NOT EXISTS ticket_statement_result (
  id BIGSERIAL PRIMARY KEY,
  tenant_id VARCHAR(50) NOT NULL DEFAULT '1',
  ticket_id BIGINT NOT NULL,
  stmt_index INT NOT NULL,
  sql_text TEXT,
  exec_mode VARCHAR(64),
  status VARCHAR(20) NOT NULL,
  affected_rows BIGINT DEFAULT 0,
  cost_time_ms BIGINT DEFAULT 0,
  error_message TEXT,
  executed_at TIMESTAMP DEFAULT CURRENT_TIMESTAMP
);

CREATE TABLE IF NOT EXISTS client_startup_log (
  id BIGSERIAL PRIMARY KEY,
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
  has_update SMALLINT DEFAULT 0,
  user_agent VARCHAR(255),
  created_at TIMESTAMP DEFAULT CURRENT_TIMESTAMP
);

-- F1: 可配置 SQL 审核规则库
CREATE TABLE IF NOT EXISTS sql_audit_rule (
  id BIGSERIAL PRIMARY KEY,
  tenant_id VARCHAR(50) NOT NULL DEFAULT '1',
  rule_code VARCHAR(64) NOT NULL,
  rule_name VARCHAR(120) NOT NULL,
  category VARCHAR(32) NOT NULL,
  edition VARCHAR(20) NOT NULL DEFAULT 'COMMUNITY',
  severity VARCHAR(16) NOT NULL DEFAULT 'WARN',
  enabled SMALLINT NOT NULL DEFAULT 1,
  env_scope VARCHAR(20) NOT NULL DEFAULT 'ALL',
  db_types VARCHAR(128) NOT NULL DEFAULT 'ALL',
  param_value VARCHAR(255),
  description VARCHAR(500),
  fix_suggestion VARCHAR(500),
  built_in SMALLINT NOT NULL DEFAULT 1,
  created_at TIMESTAMP DEFAULT CURRENT_TIMESTAMP,
  updated_at TIMESTAMP DEFAULT CURRENT_TIMESTAMP,
  UNIQUE (tenant_id, rule_code)
);

-- B7/F3: 动态审批阶段运行时表 & F2: 库表级临时查询权限申请表
CREATE TABLE IF NOT EXISTS ticket_approval_stage (
  id BIGSERIAL PRIMARY KEY,
  tenant_id VARCHAR(50) NOT NULL DEFAULT '1',
  ticket_id BIGINT NOT NULL,
  stage_order INT NOT NULL,
  stage_name VARCHAR(120) NOT NULL,
  approver_type VARCHAR(32) NOT NULL DEFAULT 'ROLE',
  approver_value VARCHAR(255),
  approval_mode VARCHAR(24) NOT NULL DEFAULT 'ORSIGN',
  required_approvers TEXT,
  approved_by TEXT,
  status VARCHAR(24) NOT NULL DEFAULT 'PENDING',
  timeout_minutes INT DEFAULT 0,
  escalate_to_role VARCHAR(64),
  escalate_to_user VARCHAR(100),
  reminded_at TIMESTAMP,
  activated_at TIMESTAMP,
  completed_at TIMESTAMP,
  last_comment VARCHAR(500)
);

CREATE TABLE IF NOT EXISTS query_access_request (
  id BIGSERIAL PRIMARY KEY,
  tenant_id VARCHAR(50) NOT NULL DEFAULT '1',
  applicant_username VARCHAR(100) NOT NULL,
  applicant_name VARCHAR(100),
  instance_id BIGINT NOT NULL,
  instance_name VARCHAR(120),
  db_name VARCHAR(120) NOT NULL,
  table_names TEXT NOT NULL,
  reason VARCHAR(500),
  expire_hours INT NOT NULL DEFAULT 24,
  status VARCHAR(24) NOT NULL DEFAULT 'PENDING',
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
  id BIGSERIAL PRIMARY KEY,
  tenant_id VARCHAR(50) NOT NULL DEFAULT '1',
  applicant_username VARCHAR(100) NOT NULL,
  applicant_name VARCHAR(100),
  instance_id BIGINT NOT NULL,
  instance_name VARCHAR(120),
  db_name VARCHAR(120) NOT NULL,
  sql_text TEXT NOT NULL,
  reason VARCHAR(500),
  max_rows INT NOT NULL DEFAULT 50000,
  format VARCHAR(16) NOT NULL DEFAULT 'CSV',
  status VARCHAR(24) NOT NULL DEFAULT 'PENDING',
  approver_username VARCHAR(100),
  approver_name VARCHAR(100),
  approve_comment VARCHAR(500),
  exported_rows BIGINT DEFAULT 0,
  file_path VARCHAR(500),
  file_size_bytes BIGINT DEFAULT 0,
  error_message TEXT,
  expires_at TIMESTAMP,
  created_at TIMESTAMP DEFAULT CURRENT_TIMESTAMP,
  updated_at TIMESTAMP DEFAULT CURRENT_TIMESTAMP
);

CREATE TABLE IF NOT EXISTS ai_usage_quota (
  id BIGSERIAL PRIMARY KEY,
  tenant_id VARCHAR(50) NOT NULL DEFAULT '1',
  username VARCHAR(100) NOT NULL,
  usage_date VARCHAR(16) NOT NULL,
  call_count INT NOT NULL DEFAULT 0,
  updated_at TIMESTAMP DEFAULT CURRENT_TIMESTAMP,
  UNIQUE (tenant_id, username, usage_date)
);

-- V6: 高阶治理表（F13 结构漂移检�?/ F14 多库批量发布 / F15 GitOps / F18 时间窗口�?CREATE TABLE IF NOT EXISTS schema_baseline (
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
