-- ============================================================================
-- Pacer Flyway Migration V5: Enterprise Auth (2FA/LDAP/OIDC - F4),
--                            Async Data Export Tickets (F6),
--                            AI Daily Usage Quota (F9)
-- ============================================================================

-- 1. Async Data Export Tickets (F6)
CREATE TABLE IF NOT EXISTS data_export_task (
  id bigint NOT NULL AUTO_INCREMENT PRIMARY KEY,
  tenant_id varchar(50) NOT NULL DEFAULT '1',
  applicant_username varchar(100) NOT NULL,
  applicant_name varchar(100),
  instance_id bigint NOT NULL,
  instance_name varchar(120),
  db_name varchar(120) NOT NULL,
  sql_text mediumtext NOT NULL,
  reason varchar(500),
  max_rows int NOT NULL DEFAULT 50000,
  format varchar(16) NOT NULL DEFAULT 'CSV',
  status varchar(24) NOT NULL DEFAULT 'PENDING',
  approver_username varchar(100),
  approver_name varchar(100),
  approve_comment varchar(500),
  exported_rows bigint DEFAULT 0,
  file_path varchar(500),
  file_size_bytes bigint DEFAULT 0,
  error_message text,
  expires_at datetime,
  created_at datetime DEFAULT CURRENT_TIMESTAMP,
  updated_at datetime DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP,
  KEY idx_export_user_status (tenant_id, applicant_username, status),
  KEY idx_export_exp (status, expires_at)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

-- 2. Per-User Daily AI Usage Quota (F9)
CREATE TABLE IF NOT EXISTS ai_usage_quota (
  id bigint NOT NULL AUTO_INCREMENT PRIMARY KEY,
  tenant_id varchar(50) NOT NULL DEFAULT '1',
  username varchar(100) NOT NULL,
  usage_date varchar(16) NOT NULL,
  call_count int NOT NULL DEFAULT 0,
  updated_at datetime DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP,
  UNIQUE KEY uk_ai_quota_user_day (tenant_id, username, usage_date)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

-- 3. Idempotent sys_user extensions for 2FA TOTP & LDAP/OIDC Auth Source (F4)
SET @s = IF((SELECT COUNT(*) FROM information_schema.COLUMNS WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'sys_user' AND COLUMN_NAME = 'totp_secret_cipher') = 0, 'ALTER TABLE sys_user ADD COLUMN totp_secret_cipher VARCHAR(255)', 'SELECT 1');
PREPARE stmt FROM @s; EXECUTE stmt; DEALLOCATE PREPARE stmt;

SET @s = IF((SELECT COUNT(*) FROM information_schema.COLUMNS WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'sys_user' AND COLUMN_NAME = 'totp_enabled') = 0, 'ALTER TABLE sys_user ADD COLUMN totp_enabled TINYINT(1) DEFAULT 0', 'SELECT 1');
PREPARE stmt FROM @s; EXECUTE stmt; DEALLOCATE PREPARE stmt;

SET @s = IF((SELECT COUNT(*) FROM information_schema.COLUMNS WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'sys_user' AND COLUMN_NAME = 'totp_recovery_codes') = 0, 'ALTER TABLE sys_user ADD COLUMN totp_recovery_codes TEXT', 'SELECT 1');
PREPARE stmt FROM @s; EXECUTE stmt; DEALLOCATE PREPARE stmt;

SET @s = IF((SELECT COUNT(*) FROM information_schema.COLUMNS WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'sys_user' AND COLUMN_NAME = 'auth_source') = 0, 'ALTER TABLE sys_user ADD COLUMN auth_source VARCHAR(32) DEFAULT ''LOCAL''', 'SELECT 1');
PREPARE stmt FROM @s; EXECUTE stmt; DEALLOCATE PREPARE stmt;

SET @s = IF((SELECT COUNT(*) FROM information_schema.COLUMNS WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'sys_user' AND COLUMN_NAME = 'external_id') = 0, 'ALTER TABLE sys_user ADD COLUMN external_id VARCHAR(128)', 'SELECT 1');
PREPARE stmt FROM @s; EXECUTE stmt; DEALLOCATE PREPARE stmt;
