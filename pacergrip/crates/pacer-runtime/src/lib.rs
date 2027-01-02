pub mod approval;
pub mod audit_store;
pub mod bridge;
pub mod cloud_backup;
pub mod commands;
pub mod competitor_power;
pub mod datagrip_power;
pub mod files;
pub mod mcp_policy;
pub mod mcp_server;
pub mod nextgen_parity;
pub mod omni_flagship;
#[cfg(feature = "pacer-extension")]
pub mod pacer_server;
pub mod studio_features;
pub mod studio_power;
pub mod studio_power_helpers;
pub mod ultimate_parity;
pub mod updater;
pub mod zenith_excellence;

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
pub use studio_power::{
    ai_sql_assist, automation_delete_task, automation_list_tasks, automation_run_task,
    automation_save_task, duckdb_query_local_file, enhanced_sql_dump, enhanced_sql_restore,
    es_query_endpoint, execute_db_privilege_sql, find_in_database, git_workspace_commit,
    git_workspace_diff, git_workspace_status, list_db_objects_extra, list_db_users,
    mock_data_insert, mongo_aggregate, mongo_find_documents, mongo_list_collections,
    mongo_list_indexes, mongo_mutate_document, parse_local_ssh_config, read_large_file_slice,
    server_monitor_snapshot, streaming_data_diff, whole_db_schema_diff,
};
