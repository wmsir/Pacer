-- ============================================================================
-- Pacer Flyway Migration V4: Real Approval Workflow Stages (B7/F3) &
--                            Table-Level Query Access Requests (F2)
-- ============================================================================

CREATE TABLE IF NOT EXISTS ticket_approval_stage (
  id bigint NOT NULL AUTO_INCREMENT PRIMARY KEY,
  tenant_id varchar(50) NOT NULL DEFAULT '1',
  ticket_id bigint NOT NULL,
  stage_order int NOT NULL,
  stage_name varchar(120) NOT NULL,
  approver_type varchar(32) NOT NULL DEFAULT 'ROLE',
  approver_value varchar(255),
  approval_mode varchar(24) NOT NULL DEFAULT 'ORSIGN',
  required_approvers text,
  approved_by text,
  status varchar(24) NOT NULL DEFAULT 'PENDING',
  timeout_minutes int DEFAULT 0,
  escalate_to_role varchar(64),
  escalate_to_user varchar(100),
  reminded_at datetime,
  activated_at datetime,
  completed_at datetime,
  last_comment varchar(500),
  KEY idx_stage_ticket_order (ticket_id, stage_order),
  KEY idx_stage_status_active (status, activated_at)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

CREATE TABLE IF NOT EXISTS query_access_request (
  id bigint NOT NULL AUTO_INCREMENT PRIMARY KEY,
  tenant_id varchar(50) NOT NULL DEFAULT '1',
  applicant_username varchar(100) NOT NULL,
  applicant_name varchar(100),
  instance_id bigint NOT NULL,
  instance_name varchar(120),
  db_name varchar(120) NOT NULL,
  table_names text NOT NULL,
  reason varchar(500),
  expire_hours int NOT NULL DEFAULT 24,
  status varchar(24) NOT NULL DEFAULT 'PENDING',
  approver_username varchar(100),
  approver_name varchar(100),
  approve_comment varchar(500),
  approved_at datetime,
  expires_at datetime,
  created_at datetime DEFAULT CURRENT_TIMESTAMP,
  updated_at datetime DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP,
  KEY idx_qa_user_inst (tenant_id, applicant_username, instance_id, status),
  KEY idx_qa_status_exp (status, expires_at)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;
