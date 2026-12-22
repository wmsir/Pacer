use std::collections::hash_map::Entry;
use std::collections::HashMap;
use std::sync::{Arc, Mutex as StdMutex, RwLock};
use std::time::Duration;

use serde::{Deserialize, Serialize};
use serde_json::Value;
use tokio::sync::oneshot;

use pacer_mcp::{McpApprovalOutcome, McpApprovalRequest};
use pacer_sql_ast::{ActionCategory, CallerType};

pub const DEFAULT_APPROVAL_TIMEOUT_SECS: u64 = 120;
pub const PERMISSION_ASK_EVENT: &str = "permission:ask";

/// Event payload emitted to the UI modal (`PermissionApprovalModal.vue`) when a policy evaluates to `Ask`.
#[derive(Debug, Clone, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct ApprovalRequestPayload {
    pub approval_id: String,
    pub caller_type: CallerType,
    pub caller_id: String,
    pub connection_id: String,
    pub connection_name: String,
    pub env: String,
    pub dialect: String,
    pub action_category: ActionCategory,
    pub reason: String,
    pub sql_redacted: String,
    pub estimated_rows: Option<u64>,
    pub timeout_sec: u64,
}

impl From<McpApprovalRequest> for ApprovalRequestPayload {
    fn from(r: McpApprovalRequest) -> Self {
        Self {
            approval_id: r.approval_id,
            caller_type: r.caller_type,
            caller_id: r.caller_id,
            connection_id: r.connection_id,
            connection_name: r.connection_name,
            env: r.env,
            dialect: r.dialect,
            action_category: r.action_category,
            reason: r.reason,
            sql_redacted: r.sql_redacted,
            estimated_rows: r.estimated_rows,
            timeout_sec: r.timeout_sec,
        }
    }
}

pub type HostEventEmitter = Arc<dyn Fn(&str, Value) + Send + Sync>;

/// RAII guard guaranteeing `approval_id` is removed from `pending` even if the awaiting future
/// is cancelled or dropped externally (e.g., HTTP disconnect or `notifications/cancelled`).
struct PendingApprovalGuard<'a> {
    pending: &'a StdMutex<HashMap<String, oneshot::Sender<bool>>>,
    approval_id: String,
}

impl Drop for PendingApprovalGuard<'_> {
    fn drop(&mut self) {
        if let Ok(mut guard) = self.pending.lock() {
            guard.remove(&self.approval_id);
        }
    }
}

/// Suspends `Decision::Ask` requests on a `tokio::sync::oneshot` channel until the user responds
/// in the UI modal or the 120-second timeout expires (auto-denying safely on timeout or headless mode).
#[derive(Default)]
pub struct ApprovalCoordinator {
    pending: StdMutex<HashMap<String, oneshot::Sender<bool>>>,
    emitter: RwLock<Option<HostEventEmitter>>,
}

impl ApprovalCoordinator {
    pub fn new() -> Self {
        Self::default()
    }

    /// Registers the host event emitter (e.g., Tauri `app.emit` or HarmonyOS bridge event queue).
    pub fn set_emitter(&self, emitter: HostEventEmitter) {
        if let Ok(mut guard) = self.emitter.write() {
            *guard = Some(emitter);
        }
    }

    /// Returns whether an interactive UI event emitter is connected.
    pub fn has_emitter(&self) -> bool {
        self.emitter
            .read()
            .map(|g| g.is_some())
            .unwrap_or(false)
    }

    /// Emits a named event through the registered host emitter, if connected.
    pub fn emit_host_event(&self, event: &str, payload: Value) {
        if let Ok(guard) = self.emitter.read() {
            if let Some(ref emit_fn) = *guard {
                emit_fn(event, payload);
            }
        }
    }

    /// Suspends the caller until `respond(approval_id, approved)` is called or `timeout` elapses.
    /// - Fast-fails immediately with `Rejected` when no interactive UI emitter is attached (e.g., headless `--mcp-stdio`).
    /// - Rejects duplicate `approval_id` collisions instead of overwriting an existing pending request.
    /// - Cleans up `pending` via an RAII Drop guard if the future is externally cancelled.
    pub async fn request_approval(
        &self,
        payload: ApprovalRequestPayload,
        timeout: Option<Duration>,
    ) -> McpApprovalOutcome {
        let approval_id = payload.approval_id.trim().to_string();
        if approval_id.is_empty() {
            return McpApprovalOutcome::Rejected;
        }

        // In headless mode (no registered UI emitter), never hang 120s waiting for a nonexistent modal.
        let emitter_fn = match self.emitter.read() {
            Ok(guard) => match *guard {
                Some(ref f) => Arc::clone(f),
                None => {
                    log::warn!(
                        "Approval request {approval_id} rejected immediately: headless mode has no interactive UI emitter"
                    );
                    return McpApprovalOutcome::Rejected;
                }
            },
            Err(_) => return McpApprovalOutcome::Rejected,
        };

        let wait_duration = timeout.unwrap_or_else(|| {
            Duration::from_secs(if payload.timeout_sec > 0 {
                payload.timeout_sec
            } else {
                DEFAULT_APPROVAL_TIMEOUT_SECS
            })
        });

        let (tx, rx) = oneshot::channel::<bool>();
        {
            let Ok(mut guard) = self.pending.lock() else {
                return McpApprovalOutcome::Rejected;
            };
            match guard.entry(approval_id.clone()) {
                Entry::Occupied(_) => {
                    log::warn!("Rejected duplicate approval_id collision: {approval_id}");
                    return McpApprovalOutcome::Rejected;
                }
                Entry::Vacant(vacant) => {
                    vacant.insert(tx);
                }
            }
        }

        let _cleanup_guard = PendingApprovalGuard {
            pending: &self.pending,
            approval_id: approval_id.clone(),
        };

        if let Ok(val) = serde_json::to_value(&payload) {
            emitter_fn(PERMISSION_ASK_EVENT, val);
        } else {
            return McpApprovalOutcome::Rejected;
        }

        match tokio::time::timeout(wait_duration, rx).await {
            Ok(Ok(true)) => McpApprovalOutcome::ApprovedOnce,
            Ok(Ok(false)) | Ok(Err(_)) => McpApprovalOutcome::Rejected,
            Err(_) => McpApprovalOutcome::Timeout,
        }
    }

    /// Resolves a suspended approval request from `permission_respond_approval`.
    pub fn respond(&self, approval_id: &str, approved: bool) -> Result<(), String> {
        let sender = self
            .pending
            .lock()
            .map_err(|_| "审批状态锁异常".to_string())?
            .remove(approval_id.trim());
        match sender {
            Some(tx) => tx
                .send(approved)
                .map_err(|_| "审批请求已过期或已取消".to_string()),
            None => Err(format!("未找到待处理的审批请求: {approval_id}（可能已超时）")),
        }
    }

    pub fn pending_count(&self) -> usize {
        self.pending.lock().map(|g| g.len()).unwrap_or(0)
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use std::time::Instant;

    fn sample_req(id: &str) -> ApprovalRequestPayload {
        ApprovalRequestPayload {
            approval_id: id.to_string(),
            caller_type: CallerType::McpAgent,
            caller_id: "stdio:1".to_string(),
            connection_id: "c1".to_string(),
            connection_name: "Test DB".to_string(),
            env: "TEST".to_string(),
            dialect: "mysql".to_string(),
            action_category: ActionCategory::WriteDml,
            reason: "UPDATE requires approval".to_string(),
            sql_redacted: "UPDATE users SET name = 'a' WHERE id = 1".to_string(),
            estimated_rows: Some(1),
            timeout_sec: 120,
        }
    }

    #[tokio::test]
    async fn test_headless_approval_fails_fast_without_waiting() {
        let coord = ApprovalCoordinator::new();
        let started = Instant::now();
        let outcome = coord
            .request_approval(sample_req("headless-1"), Some(Duration::from_secs(30)))
            .await;
        assert_eq!(outcome, McpApprovalOutcome::Rejected);
        assert!(
            started.elapsed() < Duration::from_millis(200),
            "headless approval should fail fast, took {:?}",
            started.elapsed()
        );
        assert_eq!(coord.pending_count(), 0);
    }

    #[tokio::test]
    async fn test_approval_coordinator_approve_reject_timeout_cancel_and_collision() {
        let coord = Arc::new(ApprovalCoordinator::new());
        coord.set_emitter(Arc::new(|_ev, _payload| {}));

        // 1. Approve flow
        let c1 = Arc::clone(&coord);
        let waiter = tokio::spawn(async move {
            c1.request_approval(sample_req("appr-1"), Some(Duration::from_secs(5)))
                .await
        });
        tokio::time::sleep(Duration::from_millis(30)).await;

        // 1b. Duplicate approval_id collision must fail fast without overwriting pending entry
        let dup_outcome = coord
            .request_approval(sample_req("appr-1"), Some(Duration::from_secs(5)))
            .await;
        assert_eq!(dup_outcome, McpApprovalOutcome::Rejected);
        assert_eq!(coord.pending_count(), 1);

        coord.respond("appr-1", true).unwrap();
        assert_eq!(waiter.await.unwrap(), McpApprovalOutcome::ApprovedOnce);
        assert_eq!(coord.pending_count(), 0);

        // 2. Reject flow
        let c2 = Arc::clone(&coord);
        let waiter2 = tokio::spawn(async move {
            c2.request_approval(sample_req("appr-2"), Some(Duration::from_secs(5)))
                .await
        });
        tokio::time::sleep(Duration::from_millis(30)).await;
        coord.respond("appr-2", false).unwrap();
        assert_eq!(waiter2.await.unwrap(), McpApprovalOutcome::Rejected);

        // 3. Timeout flow cleans up pending entry and auto-denies
        let timed_out = coord
            .request_approval(sample_req("appr-3"), Some(Duration::from_millis(60)))
            .await;
        assert_eq!(timed_out, McpApprovalOutcome::Timeout);
        assert_eq!(coord.pending_count(), 0);
        assert!(coord.respond("appr-3", true).is_err());

        // 4. External cancellation / future drop MUST clean up pending map via Drop guard
        let c4 = Arc::clone(&coord);
        let cancelled = tokio::spawn(async move {
            c4.request_approval(sample_req("appr-cancel"), Some(Duration::from_secs(30)))
                .await
        });
        tokio::time::sleep(Duration::from_millis(30)).await;
        assert_eq!(coord.pending_count(), 1);
        cancelled.abort();
        let _ = cancelled.await;
        assert_eq!(coord.pending_count(), 0);
    }
}
