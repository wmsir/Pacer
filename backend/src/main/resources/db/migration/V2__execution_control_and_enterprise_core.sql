-- ============================================================================
-- Pacer Flyway Migration V2: Execution Control, Statement Progress & OpenAPI Keys
-- ============================================================================

-- 1. OpenAPI Key Management Table (B17)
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

-- 2. Per-statement execution progress & resume/skip tracking (S2 / F8 / B19)
CREATE TABLE IF NOT EXISTS ticket_statement_result (
  id bigint NOT NULL AUTO_INCREMENT PRIMARY KEY,
  tenant_id varchar(50) NOT NULL DEFAULT '1',
  ticket_id bigint NOT NULL,
  stmt_index int NOT NULL,
  sql_text mediumtext,
  exec_mode varchar(128),
  status varchar(20) NOT NULL,
  affected_rows bigint DEFAULT 0,
  cost_time_ms bigint DEFAULT 0,
  error_message text,
  executed_at datetime DEFAULT CURRENT_TIMESTAMP,
  KEY idx_stmt_res_ticket (ticket_id, stmt_index),
  KEY idx_stmt_res_tenant (tenant_id, ticket_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

-- 3. Safe idempotent column additions for existing databases upgrading from pre-Flyway schemas
SET @s = IF((SELECT COUNT(*) FROM information_schema.COLUMNS WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'sql_audit_log' AND COLUMN_NAME = 'executor') = 0, 'ALTER TABLE sql_audit_log ADD COLUMN executor VARCHAR(100)', 'SELECT 1');
PREPARE stmt FROM @s; EXECUTE stmt; DEALLOCATE PREPARE stmt;

SET @s = IF((SELECT COUNT(*) FROM information_schema.COLUMNS WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'sql_audit_log' AND COLUMN_NAME = 'execute_time') = 0, 'ALTER TABLE sql_audit_log ADD COLUMN execute_time VARCHAR(32)', 'SELECT 1');
PREPARE stmt FROM @s; EXECUTE stmt; DEALLOCATE PREPARE stmt;

SET @s = IF((SELECT COUNT(*) FROM information_schema.COLUMNS WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'sql_audit_log' AND COLUMN_NAME = 'hash_version') = 0, 'ALTER TABLE sql_audit_log ADD COLUMN hash_version INT DEFAULT 1', 'SELECT 1');
PREPARE stmt FROM @s; EXECUTE stmt; DEALLOCATE PREPARE stmt;
