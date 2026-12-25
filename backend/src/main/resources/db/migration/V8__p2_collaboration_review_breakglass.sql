-- =========================================================================
-- V8: P2 协作评审、SQL 版本对比、关联工单链与双人应急破窗通道表结构
-- 兼容 MySQL 8.0 与 H2 MySQL 兼容模式（无 AFTER / 方言专有生成列）
-- =========================================================================

CREATE TABLE IF NOT EXISTS ticket_review_comment (
    id BIGINT NOT NULL AUTO_INCREMENT PRIMARY KEY,
    tenant_id VARCHAR(50) NOT NULL DEFAULT '1',
    ticket_id BIGINT NOT NULL,
    revision_no INT NOT NULL DEFAULT 1,
    line_number INT NOT NULL DEFAULT 1,
    end_line_number INT DEFAULT NULL,
    author_username VARCHAR(128) NOT NULL,
    author_name VARCHAR(128) DEFAULT NULL,
    content TEXT NOT NULL,
    status VARCHAR(32) NOT NULL DEFAULT 'OPEN',
    resolved_by VARCHAR(128) DEFAULT NULL,
    resolved_at DATETIME DEFAULT NULL,
    created_at DATETIME NOT NULL,
    updated_at DATETIME NOT NULL,
    KEY idx_trc_ticket_rev (ticket_id, revision_no, line_number),
    KEY idx_trc_tenant_ticket (tenant_id, ticket_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

CREATE TABLE IF NOT EXISTS ticket_sql_revision (
    id BIGINT NOT NULL AUTO_INCREMENT PRIMARY KEY,
    tenant_id VARCHAR(50) NOT NULL DEFAULT '1',
    ticket_id BIGINT NOT NULL,
    revision_no INT NOT NULL DEFAULT 1,
    sql_text LONGTEXT,
    rollback_sql_text LONGTEXT,
    sql_sha256 VARCHAR(64) NOT NULL,
    summary VARCHAR(500) DEFAULT NULL,
    author_username VARCHAR(128) NOT NULL,
    author_name VARCHAR(128) DEFAULT NULL,
    created_at DATETIME NOT NULL,
    UNIQUE KEY uk_tsr_ticket_rev (tenant_id, ticket_id, revision_no),
    KEY idx_tsr_ticket (ticket_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

CREATE TABLE IF NOT EXISTS ticket_chain_link (
    id BIGINT NOT NULL AUTO_INCREMENT PRIMARY KEY,
    tenant_id VARCHAR(50) NOT NULL DEFAULT '1',
    parent_ticket_id BIGINT NOT NULL,
    child_ticket_id BIGINT NOT NULL,
    link_type VARCHAR(32) NOT NULL,
    seq_order INT NOT NULL DEFAULT 1,
    source_env VARCHAR(32) DEFAULT NULL,
    target_env VARCHAR(32) DEFAULT NULL,
    created_by VARCHAR(128) DEFAULT NULL,
    created_at DATETIME NOT NULL,
    KEY idx_tcl_parent (parent_ticket_id, seq_order),
    KEY idx_tcl_child (child_ticket_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

CREATE TABLE IF NOT EXISTS break_glass_record (
    id BIGINT NOT NULL AUTO_INCREMENT PRIMARY KEY,
    tenant_id VARCHAR(50) NOT NULL DEFAULT '1',
    incident_no VARCHAR(128) NOT NULL,
    instance_id BIGINT NOT NULL,
    instance_name VARCHAR(255) DEFAULT NULL,
    db_name VARCHAR(255) DEFAULT NULL,
    reason TEXT NOT NULL,
    applicant_username VARCHAR(128) NOT NULL,
    applicant_name VARCHAR(128) DEFAULT NULL,
    co_approver_username VARCHAR(128) NOT NULL,
    co_approver_name VARCHAR(128) DEFAULT NULL,
    status VARCHAR(32) NOT NULL DEFAULT 'PENDING_CONFIRM',
    confirm_code_hash VARCHAR(128) DEFAULT NULL,
    granted_at DATETIME DEFAULT NULL,
    expires_at DATETIME DEFAULT NULL,
    post_review_due_at DATETIME DEFAULT NULL,
    post_review_status VARCHAR(32) NOT NULL DEFAULT 'PENDING_REVIEW',
    post_review_by VARCHAR(128) DEFAULT NULL,
    post_review_notes TEXT,
    root_cause TEXT,
    post_reviewed_at DATETIME DEFAULT NULL,
    created_at DATETIME NOT NULL,
    updated_at DATETIME NOT NULL,
    KEY idx_bg_tenant_status (tenant_id, status, expires_at),
    KEY idx_bg_applicant_inst (tenant_id, applicant_username, instance_id, status),
    KEY idx_bg_post_review (post_review_status, post_review_due_at)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;
