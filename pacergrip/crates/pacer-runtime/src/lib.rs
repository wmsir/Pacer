pub mod approval;
pub mod audit_store;
pub mod bridge;
pub mod cloud_backup;
pub mod commands;
pub mod files;
pub mod mcp_policy;
pub mod mcp_server;
#[cfg(feature = "pacer-extension")]
pub mod pacer_server;
pub mod studio_features;
pub mod updater;

pub use approval::{
    ApprovalCoordinator, ApprovalRequestPayload, HostEventEmitter, DEFAULT_APPROVAL_TIMEOUT_SECS,
    PERMISSION_ASK_EVENT,
};
pub use audit_store::{
    generate_least_privilege_sql_templates, AuditFilter, AuditLogEntry, AuditStore,
    LeastPrivilegeTemplate,
};
pub use commands::{AppState, EventSink};
pub use pacer_drivers::ensure_tls_provider;
pub use studio_features::{
    CellEditDelta, CommitConflict, CommitOutcome, ResultBatch, VaultLockResult, IO_PROGRESS_EVENT,
};
