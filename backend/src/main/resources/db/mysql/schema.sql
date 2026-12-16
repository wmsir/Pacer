-- ================================================================
-- WMdb 智能云平台 - 数据库全量基础表结构定义 (MySQL / TiDB / OceanBase-MySQL)
-- 适用引擎：MySQL 5.7+ / MySQL 8.0+ / PingCAP TiDB / OceanBase MySQL Mode
-- ================================================================

-- 1. 系统角色定义表
CREATE TABLE IF NOT EXISTS sys_role (
  id bigint NOT NULL AUTO_INCREMENT PRIMARY KEY,
  tenant_id varchar(50) NOT NULL,
  role_code varchar(50) NOT NULL,
  role_name varchar(100) NOT NULL,
  description varchar(255),
  UNIQUE KEY uk_tenant_role (tenant_id, role_code)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

-- 2. 系统用户实名与鉴权表
CREATE TABLE IF NOT EXISTS sys_user (
  id bigint NOT NULL AUTO_INCREMENT PRIMARY KEY,
  tenant_id varchar(50) NOT NULL,
  username varchar(100) NOT NULL,
  phone varchar(50),
  real_name varchar(100),
  id_card varchar(50),
  email varchar(100),
  resource_group varchar(255),
  password_cipher varchar(255),
  password_hash varchar(255),
  role varchar(100) DEFAULT 'DEV',
  wechat varchar(100),
  work_wechat varchar(100),
  dingtalk varchar(100),
  feishu varchar(100),
  status int DEFAULT 1,
  email_verified TINYINT DEFAULT 0,
  phone_verified TINYINT DEFAULT 0,
  avatar_url varchar(255),
  created_at datetime DEFAULT CURRENT_TIMESTAMP,
  updated_at datetime DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP,
  UNIQUE KEY uk_tenant_username (tenant_id, username),
  KEY idx_sys_user_tenant_idcard (tenant_id, id_card),
  KEY idx_sys_user_tenant_phone (tenant_id, phone)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

-- 3. 业务资源组与审批责任人映射表
CREATE TABLE IF NOT EXISTS resource_group (
  id bigint NOT NULL AUTO_INCREMENT PRIMARY KEY,
  tenant_id varchar(50) NOT NULL,
  group_name varchar(100) NOT NULL,
  dept_name varchar(100),
  dev_lead varchar(100),
  dba_lead varchar(100),
  description varchar(255),
  created_at datetime DEFAULT CURRENT_TIMESTAMP,
  updated_at datetime DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP,
  UNIQUE KEY uk_tenant_group_name (tenant_id, group_name)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

-- 4. 数据库纳管多数据源实例配置表
CREATE TABLE IF NOT EXISTS db_instance (
  id bigint NOT NULL AUTO_INCREMENT PRIMARY KEY,
  tenant_id varchar(50) NOT NULL,
  name varchar(100),
  db_type varchar(50),
  jdbc_url varchar(500),
  read_only_jdbc_url varchar(500),
  username varchar(100),
  password_cipher varchar(255),
  env varchar(20),
  status varchar(20) DEFAULT 'APPROVED',
  UNIQUE KEY uk_tenant_name (tenant_id, name),
  KEY idx_db_inst_tenant_env (tenant_id, env, status)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

-- 5. SQL 变更审批工单主表
CREATE TABLE IF NOT EXISTS sql_ticket (
  id bigint NOT NULL AUTO_INCREMENT PRIMARY KEY,
  tenant_id varchar(50) NOT NULL,
  instance_id bigint NOT NULL,
  type varchar(20) NOT NULL,
  reason varchar(255),
  sql_text text,
  file_url varchar(255),
  status varchar(20) NOT NULL,
  submitter_id bigint,
  submitter_id_card varchar(50),
  submit_time datetime,
  process_instance_id varchar(64),
  db_name varchar(100),
  applicant_name varchar(100),
  applicant_id_card varchar(50),
  workflow_template_id bigint,
  workflow_template_name varchar(100),
  execution_mode varchar(50) DEFAULT 'IMMEDIATE',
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

-- 6. SQL 变更工单大文本与附件详情表
CREATE TABLE IF NOT EXISTS sql_ticket_detail (
  id bigint NOT NULL PRIMARY KEY,
  tenant_id varchar(50) NOT NULL,
  ticket_id bigint NOT NULL,
  sql_text text,
  attachment_oss_key varchar(255),
  affect_rows_estimate int,
  actual_affect_rows int,
  KEY idx_ticket_detail_ticket (ticket_id),
  KEY idx_ticket_detail_tenant (tenant_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

-- 7. 工单操作流水与审批催办审计表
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

-- 8. SQL 执行审计与回滚日志表
CREATE TABLE IF NOT EXISTS sql_audit_log (
  id bigint NOT NULL AUTO_INCREMENT PRIMARY KEY,
  tenant_id varchar(50) NOT NULL,
  ticket_id bigint,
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

-- 9. 数据库查询审计日志表
CREATE TABLE IF NOT EXISTS query_audit_log (
  id bigint NOT NULL AUTO_INCREMENT PRIMARY KEY,
  tenant_id varchar(50) NOT NULL,
  instance_id bigint,
  db_name varchar(100),
  query_sql text,
  cost_time_ms bigint,
  affect_rows bigint,
  operator_name varchar(100),
  created_time datetime DEFAULT CURRENT_TIMESTAMP,
  KEY idx_query_audit_tenant_inst (tenant_id, instance_id),
  KEY idx_query_audit_tenant_cost (tenant_id, cost_time_ms),
  KEY idx_query_audit_created (created_time)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

-- 10. 动态脱敏规则表
CREATE TABLE IF NOT EXISTS data_masking_rule (
  id bigint NOT NULL AUTO_INCREMENT PRIMARY KEY,
  tenant_id varchar(50) NOT NULL,
  rule_name varchar(100),
  column_pattern varchar(100),
  algorithm varchar(50),
  params varchar(255),
  status int DEFAULT 1,
  created_at datetime DEFAULT CURRENT_TIMESTAMP,
  KEY idx_mask_rule_tenant_status (tenant_id, status)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

-- 11. 动态审批流模板配置表
CREATE TABLE IF NOT EXISTS workflow_template (
  id bigint NOT NULL AUTO_INCREMENT PRIMARY KEY,
  tenant_id varchar(50) NOT NULL,
  template_name varchar(100) NOT NULL,
  flow_type varchar(50),
  resource_groups text,
  target_databases text,
  node_config text,
  condition_expression varchar(255),
  is_pinned int DEFAULT 0,
  description varchar(255),
  created_at datetime DEFAULT CURRENT_TIMESTAMP,
  KEY idx_wf_tpl_tenant_type (tenant_id, flow_type)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

-- 12. 桌面端启动版本检测与使用者 IP 记录表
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

-- 基础初始化种子数据 (MySQL)
INSERT IGNORE INTO sys_role (id, tenant_id, role_code, role_name, description) VALUES (1, '1', 'ADMIN', '系统管理员', '拥有系统最高权限');
INSERT IGNORE INTO sys_role (id, tenant_id, role_code, role_name, description) VALUES (2, '1', 'DBA', '数据库管理员', '负责数据库运维及审批');
INSERT IGNORE INTO sys_role (id, tenant_id, role_code, role_name, description) VALUES (3, '1', 'DEV', '开发工程师', '负责提交SQL工单');
INSERT IGNORE INTO sys_role (id, tenant_id, role_code, role_name, description) VALUES (4, '1', 'DEV_LEAD', '业务开发组长', '负责业务工单初审');
INSERT IGNORE INTO sys_role (id, tenant_id, role_code, role_name, description) VALUES (5, '1', 'AUDITOR', '安全审计员', '负责全平台合规审计');

-- ================================================================
-- 补齐列：让全新安装的表结构与后端实体一致。
-- 已有库中这些列通常已存在，执行时会报 "Duplicate column" 并被自动跳过
-- （wmdb.database.continue-on-error 默认开启）。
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
ALTER TABLE sql_ticket_detail ADD COLUMN rollback_sql_text LONGTEXT;
ALTER TABLE sql_ticket_detail ADD COLUMN rollback_oss_key VARCHAR(255);
ALTER TABLE sql_ticket_detail ADD COLUMN custom_field_values TEXT;
ALTER TABLE sql_ticket_detail ADD COLUMN auto_rollback_sql LONGTEXT;
ALTER TABLE workflow_template ADD COLUMN condition_dimension VARCHAR(50) DEFAULT 'AFFECT_ROWS';
ALTER TABLE workflow_template ADD COLUMN affect_rows_threshold INT DEFAULT 1000;
ALTER TABLE workflow_template ADD COLUMN high_risk_role VARCHAR(50) DEFAULT 'DBA';
ALTER TABLE workflow_template ADD COLUMN low_risk_role VARCHAR(50) DEFAULT 'DEV_LEAD';
ALTER TABLE workflow_template ADD COLUMN spel_expression VARCHAR(255) DEFAULT '#{affectRows > 1000}';
ALTER TABLE workflow_template ADD COLUMN trigger_condition VARCHAR(500);
ALTER TABLE workflow_template ADD COLUMN target_databases TEXT;
ALTER TABLE workflow_template ADD COLUMN default_execution_mode VARCHAR(50) DEFAULT 'IMMEDIATE';
ALTER TABLE workflow_template ADD COLUMN status INT DEFAULT 1;
ALTER TABLE workflow_template ADD COLUMN create_time DATETIME DEFAULT CURRENT_TIMESTAMP;
ALTER TABLE workflow_template ADD COLUMN update_time DATETIME DEFAULT CURRENT_TIMESTAMP;
ALTER TABLE workflow_template ADD COLUMN auto_execute_non_prod TINYINT(1) NOT NULL DEFAULT 0;

-- 开放接口密钥托管表（B17）
CREATE TABLE IF NOT EXISTS open_api_key (
  id bigint NOT NULL AUTO_INCREMENT PRIMARY KEY,
  tenant_id varchar(50) NOT NULL DEFAULT '1',
  name varchar(100) NOT NULL,
  access_key varchar(64) NOT NULL,
  secret_key_cipher varchar(512) NOT NULL,
  principal varchar(100) NOT NULL,
  scopes varchar(255) DEFAULT 'instances:read,tickets:read,tickets:write',
  ip_whitelist varchar(500),
  status int DEFAULT 1,
  expires_at datetime,
  last_used_at datetime,
  created_by varchar(100),
  created_at datetime DEFAULT CURRENT_TIMESTAMP,
  updated_at datetime DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP,
  UNIQUE KEY uk_openapi_ak (access_key),
  KEY idx_openapi_tenant_status (tenant_id, status)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

ALTER TABLE sql_audit_log ADD COLUMN executor VARCHAR(100);
ALTER TABLE sql_audit_log ADD COLUMN execute_time VARCHAR(32);
ALTER TABLE sql_audit_log ADD COLUMN hash_version INT DEFAULT 1;

-- 查询台收藏 SQL（个人可见，所有版本）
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
