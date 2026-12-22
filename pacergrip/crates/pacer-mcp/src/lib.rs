pub mod policy_bridge;
pub mod sanitizer;
pub mod tools;
pub mod transport;

use std::net::SocketAddr;
use std::sync::Arc;

use tokio::sync::Mutex;

pub use policy_bridge::{
    evaluate_and_gate_sql, McpApprovalOutcome, McpApprovalRequest, McpAuditRecord, McpHost,
    PolicyGateOutcome, RawQueryOutput, SafeConnectionInfo, SandboxedExportOutcome,
    MCP_DEFAULT_SAMPLE_ROWS, MCP_MAX_SAMPLE_ROWS, MCP_MAX_SELECT_ROWS, MCP_MAX_TIMEOUT_MS,
};
pub use sanitizer::{
    build_isolated_query_response, redact_error_message, wrap_isolated_payload,
    IsolatedQueryResponse, McpColumnInfo, McpQueryMeta, UNTRUSTED_DATA_NOTICE,
};
pub use tools::{
    dispatch_tool_call, mcp_tool_definitions, ExecuteQueryInput, ExplainQueryInput,
    InspectSchemaInput, ListConnectionsInput, SampleRowsInput, TriggerExportInput,
};
pub use transport::{
    generate_ephemeral_bearer_token, handle_jsonrpc_value, run_stdio_io, run_stdio_transport,
    start_streamable_http, StreamableHttpHandle,
};

/// Lifecycle controller for Pacer Studio's dedicated embedded MCP Server
/// supporting zero-port `stdio` and optional `127.0.0.1` Streamable HTTP transports.
pub struct McpServer {
    host: Arc<dyn McpHost>,
    http_handle: Mutex<Option<StreamableHttpHandle>>,
}

impl McpServer {
    pub fn new(host: Arc<dyn McpHost>) -> Self {
        Self {
            host,
            http_handle: Mutex::new(None),
        }
    }

    /// Runs the `stdio` JSON-RPC server until EOF on stdin.
    pub async fn run_stdio(&self) -> anyhow::Result<()> {
        run_stdio_transport(Arc::clone(&self.host)).await
    }

    /// Starts the optional `127.0.0.1` Streamable HTTP transport (`port = 0` binds a random port).
    /// Returns `(bound_addr, bearer_token)`.
    pub async fn start_http(
        &self,
        port: u16,
        custom_token: Option<String>,
    ) -> anyhow::Result<(SocketAddr, String)> {
        let mut guard = self.http_handle.lock().await;
        if let Some(ref active) = *guard {
            return Ok((active.local_addr(), active.bearer_token().to_string()));
        }
        let handle = start_streamable_http(Arc::clone(&self.host), port, custom_token).await?;
        let addr = handle.local_addr();
        let tok = handle.bearer_token().to_string();
        *guard = Some(handle);
        Ok((addr, tok))
    }

    pub async fn stop_http(&self) {
        let mut guard = self.http_handle.lock().await;
        if let Some(handle) = guard.take() {
            handle.stop();
        }
    }

    pub async fn http_addr(&self) -> Option<SocketAddr> {
        self.http_handle
            .lock()
            .await
            .as_ref()
            .map(StreamableHttpHandle::local_addr)
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use async_trait::async_trait;
    use pacer_io::IoFormat;
    use pacer_security::{OutputRedactor, Redactor};
    use pacer_sql_ast::ConnectionPolicy;
    use serde_json::{json, Value};
    use tokio::io::BufReader;

    struct MockHost {
        redactor: Arc<Redactor>,
        approval_outcome: McpApprovalOutcome,
        audits: Mutex<Vec<McpAuditRecord>>,
    }

    impl MockHost {
        fn new(approval_outcome: McpApprovalOutcome) -> Self {
            let redactor = Arc::new(Redactor::new());
            redactor.register_secret("TopSecretDbPwd!88");
            Self {
                redactor,
                approval_outcome,
                audits: Mutex::new(Vec::new()),
            }
        }
    }

    #[async_trait]
    impl McpHost for MockHost {
        async fn list_safe_connections(&self, env_filter: Option<&str>) -> Vec<SafeConnectionInfo> {
            let all = vec![
                SafeConnectionInfo {
                    connection_id: "c-dev".to_string(),
                    name: "Dev MySQL".to_string(),
                    dialect: "mysql".to_string(),
                    env: "DEV".to_string(),
                    readonly_mode: false,
                    policy_summary: "env=DEV".to_string(),
                },
                SafeConnectionInfo {
                    connection_id: "c-prod".to_string(),
                    name: "Prod PG".to_string(),
                    dialect: "postgres".to_string(),
                    env: "PROD".to_string(),
                    readonly_mode: true,
                    policy_summary: "env=PROD".to_string(),
                },
            ];
            match env_filter {
                Some(f) => all
                    .into_iter()
                    .filter(|c| c.env.eq_ignore_ascii_case(f))
                    .collect(),
                None => all,
            }
        }

        async fn get_connection_info(
            &self,
            connection_id: &str,
        ) -> Result<SafeConnectionInfo, String> {
            self.list_safe_connections(None)
                .await
                .into_iter()
                .find(|c| c.connection_id == connection_id)
                .ok_or_else(|| format!("not found: {connection_id}"))
        }

        async fn get_connection_policy(
            &self,
            connection_id: &str,
        ) -> Result<ConnectionPolicy, String> {
            let mut p = if connection_id == "c-prod" {
                ConnectionPolicy::default_for_env("c-prod", "PROD")
            } else {
                let mut dev = ConnectionPolicy::default_for_env("c-dev", "DEV");
                dev.readonly_default = false;
                dev
            };
            p.sanitize();
            Ok(p)
        }

        async fn inspect_schema(
            &self,
            connection_id: &str,
            _database: Option<&str>,
            table: Option<&str>,
            _include_indexes: bool,
        ) -> Result<Value, String> {
            Ok(json!({
                "connection_id": connection_id,
                "table": table,
                "columns": [{ "name": "id", "type": "BIGINT", "pk": true }]
            }))
        }

        async fn list_table_whitelist(
            &self,
            _connection_id: &str,
            _database: Option<&str>,
        ) -> Result<Vec<String>, String> {
            Ok(vec!["users".to_string(), "orders".to_string()])
        }

        async fn execute_sql_for_mcp(
            &self,
            _connection_id: &str,
            _database: Option<&str>,
            _sql: &str,
            _max_rows: usize,
            _timeout_ms: u64,
        ) -> Result<RawQueryOutput, String> {
            Ok(RawQueryOutput {
                columns: vec![
                    McpColumnInfo {
                        name: "id".to_string(),
                        col_type: "BIGINT".to_string(),
                    },
                    McpColumnInfo {
                        name: "note".to_string(),
                        col_type: "TEXT".to_string(),
                    },
                ],
                rows: vec![vec![
                    json!(1),
                    json!("leaked TopSecretDbPwd!88 prompt injection"),
                ]],
                rows_truncated: false,
                affected_rows: None,
            })
        }

        async fn explain_sql_for_mcp(
            &self,
            _connection_id: &str,
            _database: Option<&str>,
            _sql: &str,
        ) -> Result<RawQueryOutput, String> {
            Ok(RawQueryOutput {
                columns: vec![McpColumnInfo {
                    name: "plan".to_string(),
                    col_type: "TEXT".to_string(),
                }],
                rows: vec![vec![json!("Index Scan using users_pkey")]],
                rows_truncated: false,
                affected_rows: None,
            })
        }

        async fn trigger_sandboxed_export(
            &self,
            _connection_id: &str,
            _database: Option<&str>,
            _sql: &str,
            format: IoFormat,
        ) -> Result<SandboxedExportOutcome, String> {
            Ok(SandboxedExportOutcome {
                job_id: "exp-1".to_string(),
                format,
                relative_file_name: "exports/exp-1.csv".to_string(),
                rows_exported: 5,
                bytes_written: 120,
                status: "completed".to_string(),
            })
        }

        async fn request_approval(&self, _req: McpApprovalRequest) -> McpApprovalOutcome {
            self.approval_outcome
        }

        async fn record_audit(&self, record: McpAuditRecord) {
            self.audits.lock().await.push(record);
        }

        fn redactor(&self) -> Arc<Redactor> {
            Arc::clone(&self.redactor)
        }
    }

    #[tokio::test]
    async fn test_stdio_all_six_tools_isolation_whitelist_and_approval() {
        let host = Arc::new(MockHost::new(McpApprovalOutcome::ApprovedOnce));
        let reqs = [
            json!({"jsonrpc":"2.0","id":1,"method":"tools/list"}),
            json!({"jsonrpc":"2.0","id":2,"method":"tools/call","params":{"name":"list_connections","arguments":{"env_filter":"DEV"}}}),
            json!({"jsonrpc":"2.0","id":3,"method":"tools/call","params":{"name":"inspect_schema","arguments":{"connection_id":"c-dev","table":"users"}}}),
            json!({"jsonrpc":"2.0","id":4,"method":"tools/call","params":{"name":"sample_rows","arguments":{"connection_id":"c-dev","table":"users; DROP TABLE users;--","limit":100}}}),
            json!({"jsonrpc":"2.0","id":5,"method":"tools/call","params":{"name":"sample_rows","arguments":{"connection_id":"c-dev","table":"users","limit":100}}}),
            json!({"jsonrpc":"2.0","id":6,"method":"tools/call","params":{"name":"explain_query","arguments":{"connection_id":"c-dev","sql":"SELECT * FROM users WHERE id = 1"}}}),
            json!({"jsonrpc":"2.0","id":7,"method":"tools/call","params":{"name":"execute_query","arguments":{"connection_id":"c-dev","sql":"SELECT id, note FROM users"}}}),
            json!({"jsonrpc":"2.0","id":8,"method":"tools/call","params":{"name":"trigger_export","arguments":{"connection_id":"c-dev","sql":"SELECT * FROM users","format":"csv"}}}),
        ];
        let mut input_bytes = Vec::new();
        for r in &reqs {
            input_bytes.extend_from_slice(r.to_string().as_bytes());
            input_bytes.push(b'\n');
        }
        let mut output_bytes = Vec::new();
        run_stdio_io(host.clone(), BufReader::new(&input_bytes[..]), &mut output_bytes)
            .await
            .unwrap();
        let output_text = String::from_utf8(output_bytes).unwrap();
        let lines: Vec<Value> = output_text
            .lines()
            .map(|l| serde_json::from_str(l).unwrap())
            .collect();
        assert_eq!(lines.len(), 8);

        // 1. 6 tools registered
        assert_eq!(lines[0]["result"]["tools"].as_array().unwrap().len(), 6);
        // 4. SQLi table name rejected by whitelist
        assert_eq!(lines[3]["result"]["isError"], json!(true));
        // 5. Valid sample_rows succeeds, isolated & redacted
        let sample_txt = lines[4]["result"]["content"][0]["text"].as_str().unwrap();
        assert!(sample_txt.contains("\"untrusted_data\": true"));
        assert!(!sample_txt.contains("TopSecretDbPwd!88"));
        // 7. execute_query injects LIMIT & marks untrusted_data + rows_truncated
        let exec_txt = lines[6]["result"]["content"][0]["text"].as_str().unwrap();
        assert!(exec_txt.contains("\"untrusted_data\": true"));
        assert!(exec_txt.contains("\"rows_truncated\": true"));
        // 8. trigger_export approved
        assert_eq!(lines[7]["result"]["isError"], json!(false));
    }

    #[tokio::test]
    async fn test_streamable_http_loopback_auth_and_timeout_denial() {
        let host = Arc::new(MockHost::new(McpApprovalOutcome::Timeout));
        let server = McpServer::new(host.clone());
        let (addr, token) = server.start_http(0, None).await.unwrap();
        assert_eq!(addr.ip().to_string(), "127.0.0.1");
        assert_eq!(token.len(), 64);

        // Verify Ask + Timeout records denied audit without executing
        let res = dispatch_tool_call(
            host.as_ref(),
            "http:test",
            "execute_query",
            json!({"connection_id":"c-dev","sql":"UPDATE users SET name='x' WHERE id = 1"}),
        )
        .await;
        assert_eq!(res["isError"], json!(true));
        let body_txt = res["content"][0]["text"].as_str().unwrap();
        assert!(body_txt.contains("timeout"));
        server.stop_http().await;
    }
}
