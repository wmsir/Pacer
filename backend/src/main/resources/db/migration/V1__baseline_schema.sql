-- ============================================================================
-- Pacer Flyway Migration V1: Complete Baseline Schema (MySQL 5.7+ / 8.0+ / TiDB)
-- Idempotent CREATE TABLE IF NOT EXISTS for both clean installs and legacy upgrades.
-- ============================================================================

CREATE TABLE IF NOT EXISTS sys_role (
  id bigint NOT NULL AUTO_INCREMENT PRIMARY KEY,
  tenant_id varchar(50) NOT NULL,
  role_code varchar(50) NOT NULL,
  role_name varchar(100) NOT NULL,
  description varchar(255),
  permissions text,
  UNIQUE KEY uk_tenant_role (tenant_id, role_code)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

CREATE TABLE IF NOT EXISTS sys_user (
  id bigint NOT NULL AUTO_INCREMENT PRIMARY KEY,
  tenant_id varchar(50) NOT NULL,
  username varchar(100) NOT NULL,
  phone varchar(50),
  real_name varchar(100),
  id_card varchar(50),
  email varchar(100),
  resource_group varchar(255),
  department varchar(100),
  job_no varchar(100),
  password_cipher varchar(255),
  password_hash varchar(255),
  role varchar(1000) DEFAULT 'DEV',
  permissions text,
  ticket_data_scope varchar(50),
  notification_prefs varchar(1000),
  wechat varchar(100),
  work_wechat varchar(100),
  dingtalk varchar(100),
  feishu varchar(100),
  status int DEFAULT 1,
  email_verified tinyint DEFAULT 0,
  phone_verified tinyint DEFAULT 0,
  avatar_url varchar(255),
  created_at datetime DEFAULT CURRENT_TIMESTAMP,
  updated_at datetime DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP,
  UNIQUE KEY uk_tenant_username (tenant_id, username),
  KEY idx_sys_user_tenant_idcard (tenant_id, id_card),
  KEY idx_sys_user_tenant_phone (tenant_id, phone)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

CREATE TABLE IF NOT EXISTS resource_group (
  id bigint NOT NULL AUTO_INCREMENT PRIMARY KEY,
  tenant_id varchar(50) NOT NULL,
  group_name varchar(100) NOT NULL,
  dept_name varchar(100),
  dev_lead varchar(100),
  dba_lead varchar(100),
  description varchar(255),
  workflow_templates text,
  form_config text,
  status int DEFAULT 1,
  create_time datetime DEFAULT CURRENT_TIMESTAMP,
  created_at datetime DEFAULT CURRENT_TIMESTAMP,
  updated_at datetime DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP,
  UNIQUE KEY uk_tenant_group_name (tenant_id, group_name)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

CREATE TABLE IF NOT EXISTS db_instance (
  id bigint NOT NULL AUTO_INCREMENT PRIMARY KEY,
  tenant_id varchar(50) NOT NULL,
  name varchar(100),
  db_type varchar(50),
  host varchar(255),
  port int,
  database_name varchar(100),
  jdbc_url varchar(500),
  read_only_jdbc_url varchar(500),
  username varchar(100),
  password_cipher varchar(255),
  env varchar(20),
  status varchar(20) DEFAULT 'APPROVED',
  resource_groups text,
  tags varchar(500),
  supported_ops varchar(500),
  connection_tunnel text,
  fixed_workflow_template_id bigint,
  fixed_workflow_template_name varchar(100),
  description varchar(500),
  instance_config text,
  UNIQUE KEY uk_tenant_name (tenant_id, name),
  KEY idx_db_inst_tenant_env (tenant_id, env, status)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

CREATE TABLE IF NOT EXISTS sql_ticket (
  id bigint NOT NULL AUTO_INCREMENT PRIMARY KEY,
  tenant_id varchar(50) NOT NULL,
  business_key varchar(64),
  instance_id bigint NOT NULL,
  type varchar(20) NOT NULL,
  reason varchar(255),
  risk_level varchar(20),
  sql_text text,
  file_url varchar(255),
  status varchar(20) NOT NULL,
  submitter_id bigint,
  submitter_id_card varchar(50),
  submit_time datetime,
  process_instance_id varchar(64),
  flow_instance_id varchar(64),
  db_name varchar(100),
  applicant_name varchar(100),
  applicant_id_card varchar(50),
  workflow_template_id bigint,
  workflow_template_name varchar(100),
  execution_mode varchar(50) DEFAULT 'IMMEDIATE',
  execution_window text,
  scheduled_time datetime,
  batch_size int,
  interval_ms int,
  affect_rows_estimate int,
  actual_affect_rows int,
  create_time datetime DEFAULT CURRENT_TIMESTAMP,
  KEY idx_ticket_tenant_status (tenant_id, status),
  KEY idx_ticket_tenant_status_id (tenant_id, status, id),
  KEY idx_ticket_tenant_applicant_id (tenant_id, applicant_id_card, id),
  KEY idx_ticket_tenant_inst_status (tenant_id, instance_id, status),
  KEY idx_ticket_instance (instance_id),
  KEY idx_ticket_applicant (applicant_id_card),
  KEY idx_ticket_submitter (submitter_id),
  KEY idx_ticket_create_time (create_time),
  KEY idx_ticket_sched (status, execution_mode, scheduled_time)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

CREATE TABLE IF NOT EXISTS sql_ticket_detail (
  id bigint NOT NULL PRIMARY KEY,
  tenant_id varchar(50) NOT NULL,
  ticket_id bigint NOT NULL,
  sql_text longtext,
  attachment_oss_key varchar(255),
  rollback_sql_text longtext,
  rollback_oss_key varchar(255),
  auto_rollback_sql longtext,
  custom_field_values text,
  affect_rows_estimate int,
  actual_affect_rows int,
  KEY idx_ticket_detail_ticket (ticket_id),
  KEY idx_ticket_detail_tenant (tenant_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

CREATE TABLE IF NOT EXISTS ticket_operation_log (
  id bigint NOT NULL AUTO_INCREMENT PRIMARY KEY,
  ticket_id bigint NOT NULL,
  operator_id_card varchar(50),
  operator_name varchar(100),
  operation_type varchar(50),
  node_name varchar(100),
  comment text,
  tenant_id varchar(50) NOT NULL,
  created_time varchar(50),
  KEY idx_ticket_oplog_ticket (ticket_id),
  KEY idx_ticket_oplog_tenant_time (tenant_id, created_time)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

CREATE TABLE IF NOT EXISTS sql_audit_log (
  id bigint NOT NULL AUTO_INCREMENT PRIMARY KEY,
  tenant_id varchar(50) NOT NULL,
  ticket_id bigint,
  executor varchar(100),
  execute_time varchar(32),
  hash_version int DEFAULT 2,
  execute_sql text,
  cost_time_ms bigint,
  status varchar(20),
  error_trace text,
  previous_hash varchar(255),
  current_hash varchar(255),
  rollback_sql text,
  created_at datetime DEFAULT CURRENT_TIMESTAMP,
  KEY idx_sql_audit_ticket (ticket_id),
  KEY idx_sql_audit_ticket_status (ticket_id, status),
  KEY idx_sql_audit_tenant_status (tenant_id, status),
  KEY idx_sql_audit_tenant_cost (tenant_id, cost_time_ms),
  KEY idx_sql_audit_created (created_at)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

CREATE TABLE IF NOT EXISTS query_audit_log (
  id bigint NOT NULL AUTO_INCREMENT PRIMARY KEY,
  tenant_id varchar(50) DEFAULT '1',
  instance_id bigint,
  instance_name varchar(100),
  db_name varchar(100),
  user_id bigint,
  username varchar(100),
  real_name varchar(100),
  op_type varchar(50),
  sql_text text,
  cost_ms bigint,
  result_rows int,
  status varchar(20),
  error_msg text,
  client_ip varchar(50),
  create_time datetime DEFAULT CURRENT_TIMESTAMP,
  KEY idx_query_audit_tenant_inst (tenant_id, instance_id),
  KEY idx_query_audit_create_time (create_time)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

CREATE TABLE IF NOT EXISTS data_masking_rule (
  id bigint NOT NULL AUTO_INCREMENT PRIMARY KEY,
  tenant_id varchar(50) NOT NULL DEFAULT '1',
  instance_id bigint,
  db_name varchar(100),
  table_name varchar(100),
  column_name varchar(100),
  column_type varchar(100),
  column_comment varchar(255),
  rule_type varchar(50),
  custom_regex varchar(255),
  custom_replacement varchar(255),
  rule_name varchar(100),
  column_pattern varchar(100),
  algorithm varchar(50),
  params varchar(255),
  status int DEFAULT 1,
  description varchar(500),
  remark varchar(255),
  create_time datetime DEFAULT CURRENT_TIMESTAMP,
  update_time datetime DEFAULT CURRENT_TIMESTAMP,
  created_at datetime DEFAULT CURRENT_TIMESTAMP,
  KEY idx_mask_rule_tenant_status (tenant_id, status)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

CREATE TABLE IF NOT EXISTS workflow_template (
  id bigint NOT NULL AUTO_INCREMENT PRIMARY KEY,
  tenant_id varchar(50) NOT NULL,
  template_name varchar(100) NOT NULL,
  flow_type varchar(50),
  resource_groups text,
  target_databases text,
  node_config text,
  condition_expression varchar(255),
  condition_dimension varchar(50) DEFAULT 'AFFECT_ROWS',
  affect_rows_threshold int DEFAULT 1000,
  high_risk_role varchar(50) DEFAULT 'DBA',
  low_risk_role varchar(50) DEFAULT 'DEV_LEAD',
  spel_expression varchar(255) DEFAULT '#{affectRows > 1000}',
  trigger_condition varchar(500),
  default_execution_mode varchar(255) DEFAULT 'IMMEDIATE',
  is_pinned int DEFAULT 0,
  auto_execute_non_prod tinyint(1) NOT NULL DEFAULT 0,
  status int DEFAULT 1,
  description varchar(255),
  create_time datetime DEFAULT CURRENT_TIMESTAMP,
  update_time datetime DEFAULT CURRENT_TIMESTAMP,
  created_at datetime DEFAULT CURRENT_TIMESTAMP,
  KEY idx_wf_tpl_tenant_type (tenant_id, flow_type)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

CREATE TABLE IF NOT EXISTS client_startup_log (
  id bigint NOT NULL AUTO_INCREMENT PRIMARY KEY,
  install_id varchar(64) NOT NULL,
  app_name varchar(64) NOT NULL,
  app_version varchar(32) NOT NULL,
  os_name varchar(32),
  arch varchar(32),
  client_ip varchar(64) NOT NULL,
  local_ip varchar(64),
  locale varchar(24),
  trigger_type varchar(24),
  latest_version varchar(32),
  has_update tinyint DEFAULT 0,
  user_agent varchar(255),
  created_at datetime DEFAULT CURRENT_TIMESTAMP,
  KEY idx_client_startup_ip (client_ip),
  KEY idx_client_startup_install (install_id),
  KEY idx_client_startup_created (created_at)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

CREATE TABLE IF NOT EXISTS saved_query (
  id bigint NOT NULL AUTO_INCREMENT PRIMARY KEY,
  tenant_id varchar(50) DEFAULT '1',
  user_id bigint NOT NULL,
  title varchar(100) NOT NULL,
  sql_text mediumtext NOT NULL,
  instance_id bigint,
  db_name varchar(100),
  create_time datetime,
  update_time datetime,
  KEY idx_saved_query_user (tenant_id, user_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

CREATE TABLE IF NOT EXISTS sys_audit_log (
  id bigint NOT NULL AUTO_INCREMENT PRIMARY KEY,
  tenant_id bigint DEFAULT 1,
  username varchar(100),
  resource_type varchar(100),
  operation varchar(100),
  details text,
  ip_address varchar(64),
  result varchar(32),
  created_at datetime DEFAULT CURRENT_TIMESTAMP,
  KEY idx_sys_audit_user (username),
  KEY idx_sys_audit_created (created_at)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

INSERT IGNORE INTO sys_role (id, tenant_id, role_code, role_name, description) VALUES (1, '1', 'ADMIN', '系统管理员', '拥有系统最高权限');
INSERT IGNORE INTO sys_role (id, tenant_id, role_code, role_name, description) VALUES (2, '1', 'DBA', '数据库管理员', '负责数据库运维及审批');
INSERT IGNORE INTO sys_role (id, tenant_id, role_code, role_name, description) VALUES (3, '1', 'DEV', '开发工程师', '负责提交SQL工单');
INSERT IGNORE INTO sys_role (id, tenant_id, role_code, role_name, description) VALUES (4, '1', 'DEV_LEAD', '业务开发组长', '负责业务工单初审');
INSERT IGNORE INTO sys_role (id, tenant_id, role_code, role_name, description) VALUES (5, '1', 'AUDITOR', '安全审计员', '负责全平台合规审计');
