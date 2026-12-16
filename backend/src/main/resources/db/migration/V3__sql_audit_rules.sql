-- ============================================================================
-- Pacer Flyway Migration V3: Configurable SQL Audit Rule Library (F1)
-- ============================================================================

CREATE TABLE IF NOT EXISTS sql_audit_rule (
  id bigint NOT NULL AUTO_INCREMENT PRIMARY KEY,
  tenant_id varchar(50) NOT NULL DEFAULT '1',
  rule_code varchar(64) NOT NULL,
  rule_name varchar(120) NOT NULL,
  category varchar(32) NOT NULL,
  edition varchar(20) NOT NULL DEFAULT 'COMMUNITY',
  severity varchar(16) NOT NULL DEFAULT 'WARN',
  enabled tinyint(1) NOT NULL DEFAULT 1,
  env_scope varchar(20) NOT NULL DEFAULT 'ALL',
  db_types varchar(128) NOT NULL DEFAULT 'ALL',
  param_value varchar(255),
  description varchar(500),
  fix_suggestion varchar(500),
  built_in tinyint(1) NOT NULL DEFAULT 1,
  created_at datetime DEFAULT CURRENT_TIMESTAMP,
  updated_at datetime DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP,
  UNIQUE KEY uk_audit_rule_tenant_code (tenant_id, rule_code),
  KEY idx_audit_rule_tenant_cat (tenant_id, category, enabled)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;
