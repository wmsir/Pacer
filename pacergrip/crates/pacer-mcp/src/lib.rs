pub mod policy_bridge;
pub mod sanitizer;
pub mod tools;
pub mod transport;

use std::net::SocketAddr;
use std::sync::Arc;

use tokio::sync::Mutex;

pub use policy_bridge::{
    diff_table_schema_values, evaluate_and_gate_sql, McpApprovalOutcome, McpApprovalRequest,
    McpAuditRecord, McpHost, PolicyGateOutcome, RawQueryOutput, SafeConnectionInfo,
    SandboxedExportOutcome, MCP_DEFAULT_SAMPLE_ROWS, MCP_MAX_SAMPLE_ROWS, MCP_MAX_SELECT_ROWS,
    MCP_MAX_TIMEOUT_MS,
};
pub use sanitizer::{
    build_isolated_query_response, redact_error_message, wrap_isolated_payload,
    IsolatedQueryResponse, McpColumnInfo, McpQueryMeta, UNTRUSTED_DATA_NOTICE,
};
pub use tools::{
    build_sample_rows_sql, dispatch_tool_call, mcp_tool_definitions, AdviseSqlIndexesInput,
    CompareTableSchemasInput, ExecuteQueryInput, ExplainQueryInput, ExplainVisualPlanInput,
    FindObjectUsagesInput, InspectSchemaInput, ListConnectionsInput, SampleRowsInput,
    TriggerExportInput,
};
pub use transport::{
    generate_ephemeral_bearer_token, handle_jsonrpc_value, mcp_prompt_definitions,
    mcp_resource_definitions, mcp_resource_template_definitions, parse_table_ddl_resource_uri,
    render_mcp_prompt, run_stdio_io, run_stdio_transport, start_streamable_http,
    StreamableHttpHandle, MAX_STDIO_LINE_BYTES,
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
            handle.stop().await;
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
    use axum::http::{HeaderMap, HeaderValue};
    use pacer_io::IoFormat;
    use pacer_security::{OutputRedactor, Redactor};
    use pacer_sql_ast::{ActionCategory, ConnectionPolicy};
    use serde_json::{json, Value};
    use std::time::Duration;
    use tokio::io::{AsyncReadExt, AsyncWriteExt, BufReader};
    use tokio::net::TcpStream;

    struct MockHost {
        redactor: Arc<Redactor>,
        approval_outcome: McpApprovalOutcome,
        audits: Mutex<Vec<McpAuditRecord>>,
        exported_sqls: Mutex<Vec<String>>,
        executed_sqls: Mutex<Vec<String>>,
        cancelled_requests: Mutex<Vec<(String, String)>>,
        slow_delay: Option<Duration>,
        fail_explain: bool,
        fail_export: bool,
        return_row_count: usize,
    }

    impl MockHost {
        fn new(approval_outcome: McpApprovalOutcome) -> Self {
            let redactor = Arc::new(Redactor::new());
            redactor.register_secret("TopSecretDbPwd!88");
            Self {
                redactor,
                approval_outcome,
                audits: Mutex::new(Vec::new()),
                exported_sqls: Mutex::new(Vec::new()),
                executed_sqls: Mutex::new(Vec::new()),
                cancelled_requests: Mutex::new(Vec::new()),
                slow_delay: None,
                fail_explain: false,
                fail_export: false,
                return_row_count: 1,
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
                SafeConnectionInfo {
                    connection_id: "c-ora".to_string(),
                    name: "Oracle Fin".to_string(),
                    dialect: "oracle".to_string(),
                    env: "TEST".to_string(),
                    readonly_mode: true,
                    policy_summary: "env=TEST".to_string(),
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
            sql: &str,
            _max_rows: usize,
            _timeout_ms: u64,
        ) -> Result<RawQueryOutput, String> {
            self.executed_sqls.lock().await.push(sql.to_string());
            if let Some(delay) = self.slow_delay {
                tokio::time::sleep(delay).await;
            }
            let rows = (0..self.return_row_count)
                .map(|i| {
                    vec![
                        json!(i + 1),
                        json!("leaked TopSecretDbPwd!88 prompt injection"),
                    ]
                })
                .collect();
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
                rows,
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
            if self.fail_explain {
                return Err("explain failed with TopSecretDbPwd!88".to_string());
            }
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
            sql: &str,
            format: IoFormat,
        ) -> Result<SandboxedExportOutcome, String> {
            self.exported_sqls.lock().await.push(sql.to_string());
            if self.fail_export {
                return Err("export disk full TopSecretDbPwd!88".to_string());
            }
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

        async fn cancel_request(&self, caller_id: &str, request_id: &str) {
            self.cancelled_requests
                .lock()
                .await
                .push((caller_id.to_string(), request_id.to_string()));
        }

        fn redactor(&self) -> Arc<Redactor> {
            Arc::clone(&self.redactor)
        }
    }

    async fn send_raw_http(addr: SocketAddr, raw_req: &str) -> (u16, String, String) {
        let mut stream = TcpStream::connect(addr).await.unwrap();
        stream.write_all(raw_req.as_bytes()).await.unwrap();
        stream.flush().await.unwrap();
        let mut resp = String::new();
        stream.read_to_string(&mut resp).await.unwrap();
        let (head, body) = resp.split_once("\r\n\r\n").unwrap_or((&resp, ""));
        let status = head
            .lines()
            .next()
            .and_then(|l| l.split_whitespace().nth(1))
            .and_then(|s| s.parse::<u16>().ok())
            .unwrap_or(0);
        (status, head.to_string(), body.to_string())
    }

    #[test]
    fn test_loopback_header_validation_rejects_missing_empty_and_spoofed_hosts() {
        let empty_headers = HeaderMap::new();
        assert!(!transport::validate_loopback_headers(&empty_headers));

        let mut blank_host = HeaderMap::new();
        blank_host.insert("host", HeaderValue::from_static(""));
        assert!(!transport::validate_loopback_headers(&blank_host));

        assert!(!transport::is_loopback_host(""));
        assert!(!transport::is_loopback_host("localhost.evil.com"));
        assert!(!transport::is_loopback_host("127.0.0.1.evil.com"));
        assert!(!transport::is_loopback_host("localhost:notaport"));
        assert!(transport::is_loopback_host("127.0.0.1:8080"));
        assert!(transport::is_loopback_host("localhost"));
        assert!(transport::is_loopback_host("[::1]:9000"));

        assert!(!transport::is_loopback_origin(""));
        assert!(!transport::is_loopback_origin("http://localhost.evil.com"));
        assert!(!transport::is_loopback_origin("http://127.0.0.1.attacker.io"));
        assert!(!transport::is_loopback_origin("null"));
        assert!(transport::is_loopback_origin("http://127.0.0.1:5173"));
        assert!(transport::is_loopback_origin("https://localhost:3000/"));
        assert!(transport::is_loopback_origin("http://[::1]:8080"));

        // OS CSPRNG bearer tokens are 64-char unique hex
        let t1 = generate_ephemeral_bearer_token();
        let t2 = generate_ephemeral_bearer_token();
        assert_eq!(t1.len(), 64);
        assert_ne!(t1, t2);
        assert!(t1.bytes().all(|b| b.is_ascii_hexdigit()));
    }

    #[test]
    fn test_sample_rows_dialect_sql_generation() {
        assert_eq!(
            build_sample_rows_sql("sqlserver", "[users]", 10),
            "SELECT TOP (10) * FROM [users]"
        );
        assert_eq!(
            build_sample_rows_sql("oracle", "\"users\"", 10),
            "SELECT * FROM \"users\" WHERE ROWNUM <= 10"
        );
        assert_eq!(
            build_sample_rows_sql("db2", "\"users\"", 10),
            "SELECT * FROM \"users\" FETCH FIRST 10 ROWS ONLY"
        );
        assert_eq!(
            build_sample_rows_sql("mysql", "`users`", 10),
            "SELECT * FROM `users` LIMIT 10"
        );
    }

    #[tokio::test]
    async fn test_stdio_all_six_tools_effective_sql_audit_truncation_and_oversized_line() {
        let host = Arc::new(MockHost::new(McpApprovalOutcome::ApprovedOnce));
        let reqs = [
            json!({"jsonrpc":"2.0","id":1,"method":"tools/list"}),
            json!({"jsonrpc":"2.0","id":2,"method":"tools/call","params":{"name":"list_connections","arguments":{"env_filter":"DEV"}}}),
            json!({"jsonrpc":"2.0","id":3,"method":"tools/call","params":{"name":"inspect_schema","arguments":{"connection_id":"c-dev","table":"users"}}}),
            json!({"jsonrpc":"2.0","id":4,"method":"tools/call","params":{"name":"sample_rows","arguments":{"connection_id":"c-dev","table":"users; DROP TABLE users;--","limit":100}}}),
            json!({"jsonrpc":"2.0","id":5,"method":"tools/call","params":{"name":"sample_rows","arguments":{"connection_id":"c-ora","table":"users","limit":100}}}),
            json!({"jsonrpc":"2.0","id":6,"method":"tools/call","params":{"name":"explain_query","arguments":{"connection_id":"c-dev","sql":"SELECT * FROM users WHERE id = 1"}}}),
            json!({"jsonrpc":"2.0","id":7,"method":"tools/call","params":{"name":"execute_query","arguments":{"connection_id":"c-dev","sql":"SELECT id, note FROM users"}}}),
            json!({"jsonrpc":"2.0","id":8,"method":"tools/call","params":{"name":"trigger_export","arguments":{"connection_id":"c-dev","sql":"SELECT * FROM users /* comment */","format":"csv"}}}),
        ];
        let mut input_bytes = Vec::new();
        for r in &reqs {
            input_bytes.extend_from_slice(r.to_string().as_bytes());
            input_bytes.push(b'\n');
        }
        // Append an oversized (>2MB) line followed by a valid ping to verify bounded reader & stream recovery
        input_bytes.extend(std::iter::repeat_n(b'A', MAX_STDIO_LINE_BYTES + 1024));
        input_bytes.push(b'\n');
        input_bytes.extend_from_slice(
            json!({"jsonrpc":"2.0","id":99,"method":"ping"})
                .to_string()
                .as_bytes(),
        );
        input_bytes.push(b'\n');

        let (writer, mut reader_out) = tokio::io::duplex(256 * 1024);
        let run_handle = tokio::spawn({
            let h = Arc::clone(&host);
            async move { run_stdio_io(h, BufReader::new(&input_bytes[..]), writer).await }
        });
        let mut output_bytes = Vec::new();
        reader_out.read_to_end(&mut output_bytes).await.unwrap();
        run_handle.await.unwrap().unwrap();

        let output_text = String::from_utf8(output_bytes).unwrap();
        let lines: Vec<Value> = output_text
            .lines()
            .map(|l| serde_json::from_str(l).unwrap())
            .collect();
        assert_eq!(lines.len(), 10);

        let by_id = |id: i64| -> &Value {
            lines
                .iter()
                .find(|v| v.get("id") == Some(&json!(id)))
                .expect("expected response id")
        };

        // 1. 10 tools registered (6 core + 4 read-only intelligence tools)
        assert_eq!(by_id(1)["result"]["tools"].as_array().unwrap().len(), 10);
        // 4. SQLi table name rejected by whitelist and audited as ReadSchema (not DangerousAdminBulk)
        assert_eq!(by_id(4)["result"]["isError"], json!(true));
        // 5. Oracle sample_rows succeeds using ROWNUM, isolated & redacted
        let sample_txt = by_id(5)["result"]["content"][0]["text"].as_str().unwrap();
        assert!(sample_txt.contains("\"untrusted_data\": true"));
        assert!(!sample_txt.contains("TopSecretDbPwd!88"));
        assert!(host
            .executed_sqls
            .lock()
            .await
            .iter()
            .any(|s| s.contains("ROWNUM <= 50")));

        // 7. execute_query returned 1 row (< limit 500) -> rows_truncated MUST be false (no false positive!)
        let exec_txt = by_id(7)["result"]["content"][0]["text"].as_str().unwrap();
        assert!(exec_txt.contains("\"untrusted_data\": true"));
        assert!(exec_txt.contains("\"rows_truncated\": false"));

        // 8. trigger_export MUST pass rewritten/normalized effective_sql (with LIMIT & comment stripped!)
        assert_eq!(by_id(8)["result"]["isError"], json!(false));
        let exported = host.exported_sqls.lock().await;
        assert_eq!(exported.len(), 1);
        assert!(
            exported[0].to_ascii_uppercase().contains("LIMIT 500"),
            "trigger_export must receive gate.effective_sql, got: {}",
            exported[0]
        );
        assert!(!exported[0].contains("/* comment */"));

        // Oversized line returned -32600 and subsequent ping id=99 recovered cleanly
        assert!(lines
            .iter()
            .any(|v| v.get("error").and_then(|e| e.get("code")) == Some(&json!(-32600))));
        assert_eq!(by_id(99)["result"], json!({}));

        // All 6 tools including list_connections, inspect_schema, and sample_rows denial were audited
        let audits = host.audits.lock().await;
        assert!(audits
            .iter()
            .any(|a| a.sql_redacted.starts_with("list_connections(")));
        assert!(audits
            .iter()
            .any(|a| a.sql_redacted.starts_with("inspect_schema(")));
        let sample_deny = audits
            .iter()
            .find(|a| a.status == "denied" && a.sql_redacted.starts_with("sample_rows("))
            .expect("sample_rows denial audit");
        assert_eq!(sample_deny.action_category, ActionCategory::ReadSchema);
    }

    #[tokio::test]
    async fn test_explain_and_export_errors_and_rejections_are_audited() {
        let mut h = MockHost::new(McpApprovalOutcome::ApprovedOnce);
        h.fail_explain = true;
        h.fail_export = true;
        let host = Arc::new(h);

        // explain_query runtime error audited
        let res1 = dispatch_tool_call(
            host.as_ref(),
            "stdio:err",
            "explain_query",
            json!({"connection_id":"c-dev","sql":"SELECT * FROM users"}),
        )
        .await;
        assert_eq!(res1["isError"], json!(true));

        // trigger_export non-read SQL classification denial audited
        let res2 = dispatch_tool_call(
            host.as_ref(),
            "stdio:err",
            "trigger_export",
            json!({"connection_id":"c-dev","sql":"DELETE FROM users WHERE id = 1","format":"csv"}),
        )
        .await;
        assert_eq!(res2["isError"], json!(true));

        // trigger_export runtime error audited
        let res3 = dispatch_tool_call(
            host.as_ref(),
            "stdio:err",
            "trigger_export",
            json!({"connection_id":"c-dev","sql":"SELECT * FROM users","format":"csv"}),
        )
        .await;
        assert_eq!(res3["isError"], json!(true));

        let audits = host.audits.lock().await;
        assert_eq!(audits.len(), 3);
        assert_eq!(audits[0].status, "error");
        assert!(!audits[0]
            .error_redacted
            .as_deref()
            .unwrap()
            .contains("TopSecretDbPwd!88"));
        assert_eq!(audits[1].status, "denied");
        assert_eq!(audits[2].status, "error");
    }

    #[tokio::test]
    async fn test_streamable_http_sessions_loopback_delete_and_cancellation() {
        let mut h = MockHost::new(McpApprovalOutcome::Timeout);
        h.slow_delay = Some(Duration::from_secs(5));
        let host = Arc::new(h);
        let server = McpServer::new(host.clone());
        let (addr, token) = server.start_http(0, None).await.unwrap();
        assert_eq!(addr.ip().to_string(), "127.0.0.1");
        assert_eq!(token.len(), 64);

        // 1. Spoofed Host header rejected with 403
        let (st_evil, _, _) = send_raw_http(
            addr,
            "GET /health HTTP/1.1\r\nHost: localhost.evil.com\r\nConnection: close\r\n\r\n",
        )
        .await;
        assert_eq!(st_evil, 403);

        // 2. Spoofed Origin header rejected with 403
        let (st_origin, _, _) = send_raw_http(
            addr,
            &format!(
                "GET /health HTTP/1.1\r\nHost: 127.0.0.1:{}\r\nOrigin: http://localhost.evil.com\r\nConnection: close\r\n\r\n",
                addr.port()
            ),
        )
        .await;
        assert_eq!(st_origin, 403);

        // 3. Forged client-supplied Mcp-Session-Id rejected with 404
        let ping_body = json!({"jsonrpc":"2.0","id":1,"method":"ping"}).to_string();
        let (st_forged, _, _) = send_raw_http(
            addr,
            &format!(
                "POST /mcp HTTP/1.1\r\nHost: 127.0.0.1:{}\r\nAuthorization: Bearer {token}\r\nMcp-Session-Id: forged-id\r\nContent-Type: application/json\r\nContent-Length: {}\r\nConnection: close\r\n\r\n{ping_body}",
                addr.port(),
                ping_body.len()
            ),
        )
        .await;
        assert_eq!(st_forged, 404);

        // 4. Valid initialize mints server-issued Mcp-Session-Id
        let init_body = json!({"jsonrpc":"2.0","id":1,"method":"initialize","params":{}}).to_string();
        let (st_init, init_head, _) = send_raw_http(
            addr,
            &format!(
                "POST /mcp HTTP/1.1\r\nHost: 127.0.0.1:{}\r\nAuthorization: Bearer {token}\r\nContent-Type: application/json\r\nContent-Length: {}\r\nConnection: close\r\n\r\n{init_body}",
                addr.port(),
                init_body.len()
            ),
        )
        .await;
        assert_eq!(st_init, 200);
        let session_id = init_head
            .lines()
            .find_map(|l| {
                let (k, v) = l.split_once(':')?;
                if k.eq_ignore_ascii_case("mcp-session-id") {
                    Some(v.trim().to_string())
                } else {
                    None
                }
            })
            .expect("server must issue Mcp-Session-Id header");

        // 5. Launch a slow execute_query in this session and cancel it via notifications/cancelled!
        let slow_body = json!({
            "jsonrpc":"2.0",
            "id":"req-slow-1",
            "method":"tools/call",
            "params":{"name":"execute_query","arguments":{"connection_id":"c-dev","sql":"SELECT * FROM users"}}
        })
        .to_string();
        let sid_clone = session_id.clone();
        let tok_clone = token.clone();
        let slow_task = tokio::spawn(async move {
            send_raw_http(
                addr,
                &format!(
                    "POST /mcp HTTP/1.1\r\nHost: 127.0.0.1:{}\r\nAuthorization: Bearer {tok_clone}\r\nMcp-Session-Id: {sid_clone}\r\nContent-Type: application/json\r\nContent-Length: {}\r\nConnection: close\r\n\r\n{slow_body}",
                    addr.port(),
                    slow_body.len()
                ),
            )
            .await
        });
        tokio::time::sleep(Duration::from_millis(80)).await;

        let cancel_body = json!({
            "jsonrpc":"2.0",
            "id":2,
            "method":"notifications/cancelled",
            "params":{"requestId":"req-slow-1"}
        })
        .to_string();
        let (st_cancel, _, cancel_resp) = send_raw_http(
            addr,
            &format!(
                "POST /mcp HTTP/1.1\r\nHost: 127.0.0.1:{}\r\nAuthorization: Bearer {token}\r\nMcp-Session-Id: {session_id}\r\nContent-Type: application/json\r\nContent-Length: {}\r\nConnection: close\r\n\r\n{cancel_body}",
                addr.port(),
                cancel_body.len()
            ),
        )
        .await;
        assert_eq!(st_cancel, 200);
        assert!(cancel_resp.contains("\"cancelled\":true"));

        let (st_slow, _, slow_resp) = slow_task.await.unwrap();
        assert_eq!(st_slow, 200);
        assert!(slow_resp.contains("-32800"));
        assert!(!host.cancelled_requests.lock().await.is_empty());

        // 6. DELETE /mcp terminates session; subsequent requests with old session ID fail with 404
        let (st_del, _, _) = send_raw_http(
            addr,
            &format!(
                "DELETE /mcp HTTP/1.1\r\nHost: 127.0.0.1:{}\r\nAuthorization: Bearer {token}\r\nMcp-Session-Id: {session_id}\r\nConnection: close\r\n\r\n",
                addr.port()
            ),
        )
        .await;
        assert_eq!(st_del, 200);

        let (st_after_del, _, _) = send_raw_http(
            addr,
            &format!(
                "POST /mcp HTTP/1.1\r\nHost: 127.0.0.1:{}\r\nAuthorization: Bearer {token}\r\nMcp-Session-Id: {session_id}\r\nContent-Type: application/json\r\nContent-Length: {}\r\nConnection: close\r\n\r\n{ping_body}",
                addr.port(),
                ping_body.len()
            ),
        )
        .await;
        assert_eq!(st_after_del, 404);

        // 7. Verify Ask + Timeout records denied audit without executing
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

    #[tokio::test]
    async fn test_four_new_readonly_tools_resources_and_prompts() {
        let host = Arc::new(MockHost::new(McpApprovalOutcome::ApprovedOnce));

        // 1. explain_visual_plan works on DEV and blocks analyze=true on PROD
        let vp_dev = dispatch_tool_call(
            host.as_ref(),
            "stdio:v2",
            "explain_visual_plan",
            json!({
                "connection_id": "c-dev",
                "database": "app",
                "sql": "SELECT * FROM users WHERE id = 1",
                "analyze": true
            }),
        )
        .await;
        assert_eq!(vp_dev["isError"], json!(false));
        let vp_txt = vp_dev["content"][0]["text"].as_str().unwrap();
        assert!(vp_txt.contains("\"untrusted_data\": true"));
        assert!(vp_txt.contains("Index Scan using users_pkey"));

        let vp_prod_blocked = dispatch_tool_call(
            host.as_ref(),
            "stdio:v2",
            "explain_visual_plan",
            json!({
                "connection_id": "c-prod",
                "sql": "SELECT * FROM users",
                "analyze": true
            }),
        )
        .await;
        assert_eq!(vp_prod_blocked["isError"], json!(true));
        assert!(vp_prod_blocked["content"][0]["text"]
            .as_str()
            .unwrap()
            .contains("PROD"));

        // Non-read-only SQL blocked in explain_visual_plan & advise_sql_indexes
        let write_blocked = dispatch_tool_call(
            host.as_ref(),
            "stdio:v2",
            "advise_sql_indexes",
            json!({
                "connection_id": "c-dev",
                "sql": "DELETE FROM users WHERE id = 1"
            }),
        )
        .await;
        assert_eq!(write_blocked["isError"], json!(true));

        // 2. advise_sql_indexes & find_object_usages & compare_table_schemas
        let advise = dispatch_tool_call(
            host.as_ref(),
            "stdio:v2",
            "advise_sql_indexes",
            json!({
                "connection_id": "c-dev",
                "database": "app",
                "sql": "SELECT id FROM users WHERE id = 42"
            }),
        )
        .await;
        assert_eq!(advise["isError"], json!(false));
        assert!(advise["content"][0]["text"]
            .as_str()
            .unwrap()
            .contains("\"analyzedTables\""));

        let usages = dispatch_tool_call(
            host.as_ref(),
            "stdio:v2",
            "find_object_usages",
            json!({
                "connection_id": "c-dev",
                "database": "app",
                "target_name": "users"
            }),
        )
        .await;
        assert_eq!(usages["isError"], json!(false));
        assert!(usages["content"][0]["text"]
            .as_str()
            .unwrap()
            .contains("\"untrusted_data\": true"));

        let cmp = dispatch_tool_call(
            host.as_ref(),
            "stdio:v2",
            "compare_table_schemas",
            json!({
                "source_connection_id": "c-dev",
                "source_database": "app",
                "source_table": "users",
                "target_connection_id": "c-prod",
                "target_database": "app",
                "target_table": "users"
            }),
        )
        .await;
        assert_eq!(cmp["isError"], json!(false));
        assert!(cmp["content"][0]["text"]
            .as_str()
            .unwrap()
            .contains("\"isIdentical\": true"));

        // 3. resources/list, resources/read (`pacer://connection/{id}/table/{db}/{table}/ddl`), prompts/list, prompts/get
        let init_res = handle_jsonrpc_value(
            host.as_ref(),
            "stdio:v2",
            json!({"jsonrpc":"2.0","id":10,"method":"initialize","params":{}}),
        )
        .await
        .unwrap();
        assert!(init_res["result"]["capabilities"]["resources"].is_object());
        assert!(init_res["result"]["capabilities"]["prompts"].is_object());

        let res_list = handle_jsonrpc_value(
            host.as_ref(),
            "stdio:v2",
            json!({"jsonrpc":"2.0","id":11,"method":"resources/list"}),
        )
        .await
        .unwrap();
        assert!(res_list["result"]["resourceTemplates"]
            .to_string()
            .contains("pacer://connection/{id}/table/{db}/{table}/ddl"));

        let ddl_res = handle_jsonrpc_value(
            host.as_ref(),
            "stdio:v2",
            json!({
                "jsonrpc":"2.0",
                "id":12,
                "method":"resources/read",
                "params":{"uri":"pacer://connection/c-dev/table/app/users/ddl"}
            }),
        )
        .await
        .unwrap();
        let ddl_text = ddl_res["result"]["contents"][0]["text"].as_str().unwrap();
        assert!(ddl_text.contains("CREATE TABLE app.users"));
        assert_eq!(
            ddl_res["result"]["contents"][0]["_meta"]["untrusted_data"],
            json!(true)
        );

        let prompts_list = handle_jsonrpc_value(
            host.as_ref(),
            "stdio:v2",
            json!({"jsonrpc":"2.0","id":13,"method":"prompts/list"}),
        )
        .await
        .unwrap();
        let prompt_names: Vec<&str> = prompts_list["result"]["prompts"]
            .as_array()
            .unwrap()
            .iter()
            .filter_map(|p| p["name"].as_str())
            .collect();
        assert!(prompt_names.contains(&"slow_sql_tuning"));
        assert!(prompt_names.contains(&"safe_ddl_migration"));
        assert!(prompt_names.contains(&"data_quality_audit"));

        for pname in ["slow_sql_tuning", "safe_ddl_migration", "data_quality_audit"] {
            let pget = handle_jsonrpc_value(
                host.as_ref(),
                "stdio:v2",
                json!({
                    "jsonrpc":"2.0",
                    "id":14,
                    "method":"prompts/get",
                    "params":{
                        "name": pname,
                        "arguments": {
                            "connection_id": "c-dev",
                            "database": "app",
                            "table": "users",
                            "sql": "SELECT * FROM users WHERE note = 'TopSecretDbPwd!88'"
                        }
                    }
                }),
            )
            .await
            .unwrap();
            let msg_text = pget["result"]["messages"][0]["content"]["text"]
                .as_str()
                .unwrap();
            assert!(!msg_text.is_empty());
            assert!(!msg_text.contains("TopSecretDbPwd!88"));
        }

        // URI parser rejects traversal and malformed paths
        assert!(parse_table_ddl_resource_uri("pacer://connection/c-dev/table/app/users/ddl").is_some());
        assert!(parse_table_ddl_resource_uri("pacer://connection/../table/app/users/ddl").is_none());
        assert!(parse_table_ddl_resource_uri("pacer://connection/c-dev/table/app/ddl").is_none());
    }
}
