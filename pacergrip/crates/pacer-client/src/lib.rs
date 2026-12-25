pub mod client;
pub mod proxy_backend;
pub mod types;

pub use client::{validate_base_url, validate_driver_jar_filename, PacerClient};
pub type PacerApiClient = PacerClient;
pub use proxy_backend::PacerProxyBackend;
pub use types::*;

#[cfg(test)]
mod tests {
    use tokio::io::{AsyncReadExt, AsyncWriteExt};
    use tokio::net::TcpListener;
    use tokio::sync::mpsc;

    use pacer_core::{ConnectionMode, DbBackend, DbEngineType, EnvLevel, QueryReq};

    use super::*;

    #[test]
    fn test_deserialize_ticket_18_digit_id_and_pending_numeric_id() {
        let ticket_json = r#"{
            "code": "00000",
            "message": "操作成功",
            "data": {
                "id": "184930284756192041",
                "businessKey": "TICKET-2026-001",
                "instanceId": 12,
                "status": "AUDITING",
                "type": "SQL_AUDIT",
                "dbName": "orders"
            }
        }"#;
        let parsed: ApiResult<SqlTicketDto> = serde_json::from_str(ticket_json).unwrap();
        let ticket = parsed.into_result().unwrap();
        assert_eq!(ticket.id, "184930284756192041");
        assert_eq!(ticket.ticket_type.as_deref(), Some("SQL_AUDIT"));

        let pending_json = r#"{
            "code": "00000",
            "data": [{
                "id": 9007199254740999,
                "businessKey": "BK-99",
                "type": "DDL_CHANGE",
                "instanceName": "Prod MySQL",
                "currentNodeName": "DBA复核"
            }]
        }"#;
        let pending: ApiResult<Vec<PendingApprovalDto>> =
            serde_json::from_str(pending_json).unwrap();
        let list = pending.into_result().unwrap();
        assert_eq!(list[0].id, "9007199254740999");
        assert_eq!(list[0].current_node_name.as_deref(), Some("DBA复核"));
    }

    #[test]
    fn test_pacer_instance_conversion_and_tolerant_lists() {
        let inst: PacerInstance = serde_json::from_str(
            r#"{
                "id": 42,
                "name": "核心承保生产库",
                "dbType": "mysql",
                "host": "10.20.30.40",
                "port": 3306,
                "databaseName": "policy_core",
                "env": "PROD",
                "resourceGroups": "[\"车险承保资源组\", \"核心账务资源组\"]",
                "tags": "核心生产库,高可用集群",
                "supportedOps": "[\"支持查询\", \"支持数据脱敏\", \"支持事务预执行\"]"
            }"#,
        )
        .unwrap();

        let profile = inst.to_connection_profile("http://localhost:8088/");
        assert_eq!(profile.id, "pacer:42");
        assert_eq!(profile.db_type, DbEngineType::MySql);
        assert_eq!(profile.env, EnvLevel::Prod);
        assert_eq!(profile.tags, vec!["核心生产库", "高可用集群"]);
        assert_eq!(
            profile.resource_groups,
            vec!["车险承保资源组", "核心账务资源组"]
        );
        assert!(profile.capabilities.can_query);
        assert!(profile.capabilities.has_masking);
        assert!(profile.capabilities.can_dry_run);
        assert!(!profile.capabilities.can_dml);
        assert!(matches!(
            profile.mode,
            ConnectionMode::PacerManaged {
                instance_id: 42,
                ..
            }
        ));
    }

    #[test]
    fn test_dry_run_item_accepts_jackson_dml_field() {
        let raw = r#"{
            "code": "00000",
            "data": {
                "passed": true,
                "totalStatements": 1,
                "dmlCount": 1,
                "totalExpectedRows": 2,
                "totalActualRows": 2,
                "items": [{
                    "index": 1,
                    "statementType": "UPDATE",
                    "dml": true,
                    "sqlSnippet": "UPDATE t SET a = 1 WHERE id IN (1,2)",
                    "expectedRows": 2,
                    "actualRows": 2,
                    "status": "MATCHED",
                    "durationMs": 5
                }]
            }
        }"#;
        let parsed: ApiResult<DryRunResultDto> = serde_json::from_str(raw).unwrap();
        let res = parsed.into_result().unwrap();
        assert!(res.passed);
        assert!(res.items[0].is_dml);
    }

    async fn spawn_mock_pacer() -> String {
        let listener = TcpListener::bind("127.0.0.1:0").await.unwrap();
        let addr = listener.local_addr().unwrap();

        tokio::spawn(async move {
            loop {
                let Ok((mut stream, _)) = listener.accept().await else {
                    break;
                };
                tokio::spawn(async move {
                    let mut buf = vec![0u8; 32768];
                    let mut total = 0;
                    // Read until headers end + body if Content-Length present.
                    let mut expected_total = None;
                    loop {
                        let n = stream.read(&mut buf[total..]).await.unwrap_or(0);
                        if n == 0 {
                            break;
                        }
                        total += n;
                        let s = String::from_utf8_lossy(&buf[..total]);
                        if expected_total.is_none() {
                            if let Some(hdr_end) = s.find("\r\n\r\n") {
                                let headers = &s[..hdr_end];
                                let content_len = headers
                                    .lines()
                                    .find_map(|l| {
                                        let (k, v) = l.split_once(':')?;
                                        if k.eq_ignore_ascii_case("content-length") {
                                            v.trim().parse::<usize>().ok()
                                        } else {
                                            None
                                        }
                                    })
                                    .unwrap_or(0);
                                expected_total = Some(hdr_end + 4 + content_len);
                            }
                        }
                        if let Some(exp) = expected_total {
                            if total >= exp {
                                break;
                            }
                        }
                    }

                    let req_text = String::from_utf8_lossy(&buf[..total]).to_string();
                    let first_line = req_text.lines().next().unwrap_or("");
                    let lower_headers = req_text.to_ascii_lowercase();

                    let body = if first_line.starts_with("POST /api/v1/auth/login") {
                        r#"{"code":"00000","message":"ok","data":{"token":"jwt-test-token","username":"testadmin1","realName":"系统管理员","role":"ADMIN"}}"#.to_string()
                    } else if first_line.starts_with("POST /api/v1/ticket/query") {
                        assert!(lower_headers.contains("authorization: bearer jwt-test-token"));
                        assert!(lower_headers.contains("x-tenant-id: 1"));
                        r#"{"code":"00000","data":{"success":true,"databaseName":"orders","columns":["id","phone"],"rows":[{"id":1,"phone":"138****0001"}],"maskedColumns":{"phone":"手机号掩码"},"totalRows":1,"durationMs":11,"routeNode":"SLAVE","routeDescription":"已智能路由至只读从库"}}"#.to_string()
                    } else if first_line.starts_with("POST /api/v1/ticket/dry-run") {
                        assert!(lower_headers.contains("multipart/form-data"));
                        assert!(req_text.contains("name=\"instanceId\""));
                        assert!(req_text.contains("name=\"sqlText\""));
                        r#"{"code":"00000","data":{"passed":true,"totalStatements":1,"dmlCount":1,"totalExpectedRows":1,"totalActualRows":1,"summaryMessage":"校验通过","items":[{"index":1,"statementType":"UPDATE","dml":true,"expectedRows":1,"actualRows":1,"status":"MATCHED","durationMs":3}]}}"#.to_string()
                    } else {
                        r#"{"code":"A0404","message":"not found"}"#.to_string()
                    };

                    let resp = format!(
                        "HTTP/1.1 200 OK\r\nContent-Type: application/json\r\nContent-Length: {}\r\nConnection: close\r\n\r\n{}",
                        body.len(),
                        body
                    );
                    let _ = stream.write_all(resp.as_bytes()).await;
                    let _ = stream.shutdown().await;
                });
            }
        });

        format!("http://{addr}")
    }

    #[tokio::test]
    async fn test_mock_pacer_login_query_streaming_and_multipart_dry_run() {
        let base_url = spawn_mock_pacer().await;
        let client = PacerClient::new(&base_url).unwrap();

        let login = client
            .login(&LoginRequest::with_password("testadmin1", "123456"))
            .await
            .unwrap();
        assert_eq!(login.token, "jwt-test-token");
        assert_eq!(client.token().as_deref(), Some("jwt-test-token"));

        let instance = PacerInstance {
            tenant_id: Some("1".to_string()),
            id: 7,
            name: "Orders Slave".to_string(),
            db_type: Some("mysql".to_string()),
            host: Some("10.0.0.5".to_string()),
            port: Some(3306),
            database_name: Some("orders".to_string()),
            jdbc_url: None,
            read_only_jdbc_url: None,
            username: None,
            env: Some("PROD".to_string()),
            status: Some("APPROVED".to_string()),
            resource_groups: None,
            tags: None,
            supported_ops: Some("[\"支持查询\", \"支持数据脱敏\"]".to_string()),
            connection_tunnel: None,
            fixed_workflow_template_id: None,
            fixed_workflow_template_name: None,
            description: None,
            instance_config: None,
        };

        let backend = PacerProxyBackend::new(client.clone(), instance);
        let (tx, mut rx) = mpsc::channel(8);
        let summary = backend
            .execute_query(
                QueryReq {
                    database: Some("orders".to_string()),
                    sql: "SELECT id, phone FROM t_customer LIMIT 10".to_string(),
                    limit: Some(10),
                    query_id: None,
                    timeout_sec: None,
                },
                tx,
            )
            .await
            .unwrap();

        assert!(summary.success);
        assert_eq!(summary.route_node.as_deref(), Some("SLAVE"));
        assert_eq!(
            summary.masked_columns.get("phone").map(String::as_str),
            Some("手机号掩码")
        );

        let chunk = rx.recv().await.unwrap();
        assert!(chunk.is_last);
        assert_eq!(chunk.rows.len(), 1);
        assert_eq!(chunk.rows[0]["phone"], "138****0001");

        let dry = client
            .dry_run(7, Some("orders"), "-- 1\nUPDATE orders SET status='OK' WHERE id=1")
            .await
            .unwrap();
        assert!(dry.passed);
        assert_eq!(dry.total_actual_rows, 1);
    }

    #[test]
    fn test_api_error_maps_auth_and_permission_codes() {
        let err401 = ApiResult::<serde_json::Value> {
            code: "A0220".to_string(),
            message: Some("token expired".to_string()),
            data: None,
        }
        .into_result()
        .unwrap_err();
        assert!(matches!(err401, pacer_core::CoreError::AuthRequired(_)));

        let err403 = ApiResult::<serde_json::Value> {
            code: "A0403".to_string(),
            message: Some("read only denied".to_string()),
            data: None,
        }
        .into_result()
        .unwrap_err();
        assert!(matches!(err403, pacer_core::CoreError::PermissionDenied(_)));
    }

    #[test]
    fn test_driver_jar_filename_validation() {
        assert_eq!(
            validate_driver_jar_filename("ojdbc11-23.4.0.jar").unwrap(),
            "ojdbc11-23.4.0.jar"
        );
        assert_eq!(
            validate_driver_jar_filename("DmJdbcDriver18.JAR").unwrap(),
            "DmJdbcDriver18.JAR"
        );
        assert!(validate_driver_jar_filename("../evil.jar").is_err());
        assert!(validate_driver_jar_filename("a/b.jar").is_err());
        assert!(validate_driver_jar_filename("driver.zip").is_err());
        assert!(validate_driver_jar_filename("bad name.jar").is_err());
        assert!(validate_driver_jar_filename("").is_err());
    }

    #[test]
    fn test_driver_reload_and_upload_dto_tolerant_deserialization() {
        let reload_with_count = r#"{
            "code": "00000",
            "data": {
                "overview": {
                    "driversDir": "/app/drivers",
                    "hotSwapSupported": true,
                    "canManage": true,
                    "engines": [{"dbType":"oracle","displayName":"Oracle","status":"ACTIVE","source":"EXTERNAL_HOT","driverVersion":"23.4","jarFileName":"ojdbc11.jar","hotSwappable":true}],
                    "externalJars": [{"fileName":"ojdbc11.jar","sizeBytes":6500000,"sha256":"abc123","boundDbTypes":["oracle"],"detectedDrivers":[{"className":"oracle.jdbc.OracleDriver","version":"23.4"}]}]
                },
                "evictedPools": 3,
                "reloadedJars": 1
            }
        }"#;
        let r1: ServerDriverReloadResultDto = serde_json::from_str::<ApiResult<_>>(reload_with_count)
            .unwrap()
            .into_result()
            .unwrap();
        assert_eq!(r1.evicted_pools, 3);
        assert_eq!(r1.reloaded_count, 1);
        assert_eq!(r1.overview.engines[0].source, "EXTERNAL_HOT");

        let reload_with_names = r#"{
            "code": "00000",
            "data": {
                "overview": {"driversDir": "/app/drivers", "hotSwapSupported": true, "canManage": true},
                "evictedPools": 2,
                "reloadedJars": ["DmJdbcDriver18.jar", "ojdbc11.jar"]
            }
        }"#;
        let r2: ServerDriverReloadResultDto = serde_json::from_str::<ApiResult<_>>(reload_with_names)
            .unwrap()
            .into_result()
            .unwrap();
        assert_eq!(r2.reloaded_count, 2);
        assert_eq!(r2.reloaded_jars, vec!["DmJdbcDriver18.jar", "ojdbc11.jar"]);

        let upload_with_string = r#"{
            "code": "00000",
            "data": {
                "overview": {
                    "driversDir": "/app/drivers",
                    "hotSwapSupported": true,
                    "canManage": true,
                    "externalJars": [{"fileName":"DmJdbcDriver18.jar","sizeBytes":2048,"sha256":"deadbeef","boundDbTypes":["dameng"]}]
                },
                "uploadedJar": "DmJdbcDriver18.jar",
                "evictedPools": 1
            }
        }"#;
        let u1: ServerDriverUploadResultDto = serde_json::from_str::<ApiResult<_>>(upload_with_string)
            .unwrap()
            .into_result()
            .unwrap();
        assert_eq!(u1.evicted_pools, 1);
        assert_eq!(
            u1.uploaded_jar.as_ref().map(|j| j.file_name.as_str()),
            Some("DmJdbcDriver18.jar")
        );
        assert_eq!(
            u1.uploaded_jar.as_ref().map(|j| j.size_bytes),
            Some(2048)
        );
    }

    #[tokio::test]
    async fn test_mock_driver_endpoints_and_oracle_dameng_proxy_metadata() {
        let listener = TcpListener::bind("127.0.0.1:0").await.unwrap();
        let addr = listener.local_addr().unwrap();

        let server = tokio::spawn(async move {
            loop {
                let Ok((mut stream, _)) = listener.accept().await else {
                    break;
                };
                tokio::spawn(async move {
                    let mut buf = vec![0u8; 65536];
                    let mut total = 0;
                    let mut expected_total = None;
                    loop {
                        let n = stream.read(&mut buf[total..]).await.unwrap_or(0);
                        if n == 0 {
                            break;
                        }
                        total += n;
                        let s = String::from_utf8_lossy(&buf[..total]);
                        if expected_total.is_none() {
                            if let Some(hdr_end) = s.find("\r\n\r\n") {
                                let headers = &s[..hdr_end];
                                let content_len = headers
                                    .lines()
                                    .find_map(|l| {
                                        let (k, v) = l.split_once(':')?;
                                        if k.eq_ignore_ascii_case("content-length") {
                                            v.trim().parse::<usize>().ok()
                                        } else {
                                            None
                                        }
                                    })
                                    .unwrap_or(0);
                                expected_total = Some(hdr_end + 4 + content_len);
                            }
                        }
                        if let Some(exp) = expected_total {
                            if total >= exp {
                                break;
                            }
                        }
                    }

                    let req_text = String::from_utf8_lossy(&buf[..total]).to_string();
                    let first_line = req_text.lines().next().unwrap_or("");

                    let body = if first_line.starts_with("GET /api/v1/drivers ") {
                        r#"{"code":"00000","data":{"driversDir":"/app/drivers","hotSwapSupported":true,"canManage":true,"engines":[{"dbType":"dameng","displayName":"达梦 DM8","category":"国产信创","status":"ACTIVE","source":"EXTERNAL_HOT","driverClassName":"dm.jdbc.driver.DmDriver","driverVersion":"8.1","jarFileName":"DmJdbcDriver18.jar","hotSwappable":true}],"externalJars":[{"fileName":"DmJdbcDriver18.jar","sizeBytes":1024,"sha256":"abc","boundDbTypes":["dameng"],"detectedDrivers":[{"className":"dm.jdbc.driver.DmDriver","version":"8.1"}]}]}}"#.to_string()
                    } else if first_line.starts_with("POST /api/v1/drivers/reload ") {
                        r#"{"code":"00000","data":{"overview":{"driversDir":"/app/drivers","hotSwapSupported":true,"canManage":true,"engines":[],"externalJars":[]},"evictedPools":2,"reloadedJars":["DmJdbcDriver18.jar"]}}"#.to_string()
                    } else if first_line.starts_with("POST /api/v1/drivers/upload ") {
                        assert!(req_text.to_ascii_lowercase().contains("multipart/form-data"));
                        assert!(req_text.contains("name=\"file\""));
                        assert!(req_text.contains("name=\"dbType\""));
                        r#"{"code":"00000","data":{"overview":{"driversDir":"/app/drivers","hotSwapSupported":true,"canManage":true,"engines":[],"externalJars":[{"fileName":"fake_dm.jar","sizeBytes":12,"sha256":"123","boundDbTypes":["dameng"]}]},"uploadedJar":{"fileName":"fake_dm.jar","sizeBytes":12,"sha256":"123","boundDbTypes":["dameng"]},"evictedPools":1}}"#.to_string()
                    } else if first_line.starts_with("POST /api/v1/drivers/bind ")
                        || first_line.starts_with("DELETE /api/v1/drivers/fake_dm.jar ")
                    {
                        r#"{"code":"00000","data":{"driversDir":"/app/drivers","hotSwapSupported":true,"canManage":true,"engines":[],"externalJars":[]}}"#.to_string()
                    } else if first_line.starts_with("POST /api/v1/drivers/test ") {
                        r#"{"code":"00000","data":{"success":true,"dbType":"dameng","driverClassName":"dm.jdbc.driver.DmDriver","driverVersion":"8.1","source":"EXTERNAL_HOT","latencyMs":9,"message":"驱动热加载正常"}}"#.to_string()
                    } else if first_line.starts_with("POST /api/v1/instance/88/test-connection ") {
                        r#"{"code":"00000","data":{"success":true,"latencyMs":14,"databaseProductName":"DM DBMS","databaseProductVersion":"8.1.3","driverName":"DM JDBC Driver","driverVersion":"8.1","driverSource":"EXTERNAL_HOT","jarFileName":"DmJdbcDriver18.jar","message":"连接正常"}}"#.to_string()
                    } else if first_line.starts_with("GET /api/v1/instance/88/databases/SYSDBA/tables ") {
                        r#"{"code":"00000","data":[{"TABLE_NAME":"T_POLICY","TABLE_TYPE":"BASE TABLE","NUM_ROWS":"120","COMMENTS":"保单主表"}]}"#.to_string()
                    } else if first_line.starts_with("GET /api/v1/instance/88/databases/SYSDBA/tables/T_POLICY/columns ") {
                        r#"{"code":"00000","data":[{"COLUMN_NAME":"POLICY_ID","DATA_TYPE":"NUMBER(18)","NULLABLE":"N","CONSTRAINT_TYPE":"P","COMMENTS":"主键"},{"COLUMN_NAME":"HOLDER_NAME","DATA_TYPE":"VARCHAR2(64)","NULLABLE":"Y"}]}"#.to_string()
                    } else if first_line.starts_with("GET /api/v1/masking-rule/list") {
                        r#"{"code":"00000","data":[]}"#.to_string()
                    } else {
                        r#"{"code":"A0404","message":"not found"}"#.to_string()
                    };

                    let resp = format!(
                        "HTTP/1.1 200 OK\r\nContent-Type: application/json\r\nContent-Length: {}\r\nConnection: close\r\n\r\n{}",
                        body.len(),
                        body
                    );
                    let _ = stream.write_all(resp.as_bytes()).await;
                    let _ = stream.shutdown().await;
                });
            }
        });

        let client = PacerClient::new(format!("http://{addr}")).unwrap();
        client.set_token(Some("tok".to_string()));

        let overview = client.list_server_drivers().await.unwrap();
        assert!(overview.hot_swap_supported);
        assert_eq!(overview.engines[0].db_type, "dameng");

        let reload = client.reload_server_drivers().await.unwrap();
        assert_eq!(reload.evicted_pools, 2);
        assert_eq!(reload.reloaded_count, 1);

        // Upload valid fake .jar with ZIP header PK\x03\x04
        let tmp_jar = std::env::temp_dir().join("fake_dm.jar");
        std::fs::write(&tmp_jar, b"PK\x03\x04dummyjar!").unwrap();
        let up = client
            .upload_server_driver(&tmp_jar, Some("dameng"), None)
            .await
            .unwrap();
        assert_eq!(up.evicted_pools, 1);
        assert_eq!(
            up.uploaded_jar.as_ref().map(|j| j.file_name.as_str()),
            Some("fake_dm.jar")
        );
        let _ = std::fs::remove_file(&tmp_jar);

        // Reject invalid non-ZIP .jar locally before network send
        let bad_jar = std::env::temp_dir().join("bad_dm.jar");
        std::fs::write(&bad_jar, b"not-a-zip-file").unwrap();
        assert!(client.upload_server_driver(&bad_jar, None, None).await.is_err());
        let _ = std::fs::remove_file(&bad_jar);

        let _ = client
            .bind_server_driver("dameng", Some("DmJdbcDriver18.jar"), None)
            .await
            .unwrap();
        let _ = client.delete_server_driver("fake_dm.jar").await.unwrap();
        let test_res = client
            .test_server_driver("dameng", None, None, None)
            .await
            .unwrap();
        assert!(test_res.success);
        assert_eq!(test_res.driver_version.as_deref(), Some("8.1"));

        // Verify PacerProxyBackend handles Oracle/Dameng uppercase metadata and reports proxy banner
        let inst = PacerInstance {
            tenant_id: Some("1".to_string()),
            id: 88,
            name: "Dameng Core".to_string(),
            db_type: Some("dameng".to_string()),
            host: Some("10.0.0.88".to_string()),
            port: Some(5236),
            database_name: Some("SYSDBA".to_string()),
            jdbc_url: None,
            read_only_jdbc_url: None,
            username: None,
            env: Some("PROD".to_string()),
            status: Some("APPROVED".to_string()),
            resource_groups: None,
            tags: None,
            supported_ops: None,
            connection_tunnel: None,
            fixed_workflow_template_id: None,
            fixed_workflow_template_name: None,
            description: None,
            instance_config: None,
        };
        let backend = PacerProxyBackend::new(client, inst);
        let ping = backend.test_connection().await.unwrap();
        assert!(ping.success);
        assert!(ping.message.contains("Pacer 服务端纳管代理（支持服务端热换驱动）"));
        assert!(ping.server_version.as_deref().unwrap().contains("DM DBMS 8.1.3"));
        assert!(ping.server_version.as_deref().unwrap().contains("热加载外置驱动"));

        let tables = backend.list_tables("SYSDBA").await.unwrap();
        assert_eq!(tables.len(), 1);
        assert_eq!(tables[0].name, "T_POLICY");
        assert_eq!(tables[0].estimated_rows, Some(120));
        assert_eq!(tables[0].comment.as_deref(), Some("保单主表"));

        let cols = backend.list_columns("SYSDBA", "T_POLICY").await.unwrap();
        assert_eq!(cols.len(), 2);
        assert_eq!(cols[0].name, "POLICY_ID");
        assert_eq!(cols[0].data_type, "NUMBER(18)");
        assert!(!cols[0].nullable);
        assert!(cols[0].is_primary_key);
        assert_eq!(cols[0].comment.as_deref(), Some("主键"));
        assert!(cols[1].nullable);
        assert!(!cols[1].is_primary_key);

        server.abort();
    }

    #[tokio::test]
    async fn test_mock_desktop_mdm_managed_gateway_audit_sync_and_prod_forward() {
        let listener = TcpListener::bind("127.0.0.1:0").await.unwrap();
        let addr = listener.local_addr().unwrap();

        let server = tokio::spawn(async move {
            loop {
                let Ok((mut stream, _)) = listener.accept().await else {
                    break;
                };
                tokio::spawn(async move {
                    let mut buf = vec![0u8; 65536];
                    let mut total = 0;
                    let mut expected_total = None;
                    loop {
                        let n = stream.read(&mut buf[total..]).await.unwrap_or(0);
                        if n == 0 {
                            break;
                        }
                        total += n;
                        let s = String::from_utf8_lossy(&buf[..total]);
                        if expected_total.is_none() {
                            if let Some(hdr_end) = s.find("\r\n\r\n") {
                                let headers = &s[..hdr_end];
                                let content_len = headers
                                    .lines()
                                    .find_map(|l| {
                                        let (k, v) = l.split_once(':')?;
                                        if k.eq_ignore_ascii_case("content-length") {
                                            v.trim().parse::<usize>().ok()
                                        } else {
                                            None
                                        }
                                    })
                                    .unwrap_or(0);
                                expected_total = Some(hdr_end + 4 + content_len);
                            }
                        }
                        if let Some(exp) = expected_total {
                            if total >= exp {
                                break;
                            }
                        }
                    }

                    let req_text = String::from_utf8_lossy(&buf[..total]).to_string();
                    let first_line = req_text.lines().next().unwrap_or("");

                    let body = if first_line.starts_with("GET /api/v1/desktop/mdm-policy ") {
                        r#"{"code":"00000","data":{"allowDirectConnections":false,"allowLocalUnwatermarkedExport":false,"allowDbeaverImport":false,"allowConnectionExport":false,"allowLocalMcpManaged":false,"enforceManagedGateway":true,"vaultLockTimeoutSec":600,"syncDesktopAuditToServer":true,"tenantId":"1"}}"#.to_string()
                    } else if first_line.starts_with("GET /api/v1/desktop/managed/instances ") {
                        r#"{"code":"00000","data":[{"id":55,"name":"Prod Core","dbType":"mysql","host":"10.8.0.1","port":3306,"databaseName":"core_db","env":"PROD"}]}"#.to_string()
                    } else if first_line.starts_with("GET /api/v1/desktop/managed/instances/55/databases ") {
                        r#"{"code":"00000","data":["core_db","audit_db"]}"#.to_string()
                    } else if first_line.starts_with("GET /api/v1/desktop/managed/instances/55/databases/core_db/tables ") {
                        r#"{"code":"00000","data":[{"tableName":"t_orders","tableRows":1200}]}"#.to_string()
                    } else if first_line.starts_with("GET /api/v1/desktop/managed/instances/55/databases/core_db/tables/t_orders/columns ") {
                        r#"{"code":"00000","data":[{"columnName":"order_id","dataType":"bigint","isNullable":"NO","columnKey":"PRI"}]}"#.to_string()
                    } else if first_line.starts_with("POST /api/v1/desktop/managed/query ") {
                        r#"{"code":"00000","data":{"success":true,"databaseName":"core_db","columns":["order_id","mobile"],"rows":[{"order_id":1001,"mobile":"139****1234"}],"maskedColumns":{"mobile":"PHONE"},"totalRows":1,"durationMs":8,"routeNode":"MANAGED_GATEWAY"}}"#.to_string()
                    } else if first_line.starts_with("POST /api/v1/desktop/audit/sync ") {
                        assert!(req_text.contains("localId"));
                        r#"{"code":"00000","data":{"syncedCount":1,"skippedCount":0,"message":"已追加至服务端防篡改审计链"}}"#.to_string()
                    } else if first_line.starts_with("POST /api/v1/desktop/managed/forward-ticket ") {
                        assert!(req_text.contains("ALTER TABLE"));
                        r#"{"code":"00000","data":{"ticketId":"901234","businessKey":"CHG-2026-0099","status":"AUDITING","ticketUrl":"/tickets/901234"}}"#.to_string()
                    } else {
                        r#"{"code":"A0404","message":"not found"}"#.to_string()
                    };

                    let resp = format!(
                        "HTTP/1.1 200 OK\r\nContent-Type: application/json\r\nContent-Length: {}\r\nConnection: close\r\n\r\n{}",
                        body.len(),
                        body
                    );
                    let _ = stream.write_all(resp.as_bytes()).await;
                    let _ = stream.shutdown().await;
                });
            }
        });

        let client = PacerApiClient::new(format!("http://{addr}")).unwrap();
        client.set_token(Some("ent-tok".to_string()));

        let policy = client.fetch_desktop_mdm_policy().await.unwrap();
        assert!(!policy.allow_direct_connections);
        assert!(!policy.allow_local_unwatermarked_export);
        assert!(!policy.allow_dbeaver_import);
        assert!(!policy.allow_connection_export);
        assert!(policy.enforce_managed_gateway);
        assert_eq!(policy.vault_lock_timeout_sec, 600);
        assert!(policy.sync_desktop_audit_to_server);
        assert!(policy.enterprise_managed_active);

        let instances = client.managed_list_instances().await.unwrap();
        assert_eq!(instances.len(), 1);
        assert_eq!(instances[0].id, 55);

        let dbs = client.managed_list_databases(55).await.unwrap();
        assert_eq!(dbs, vec!["core_db", "audit_db"]);

        let tables = client.managed_list_tables(55, "core_db").await.unwrap();
        assert_eq!(tables.len(), 1);
        assert_eq!(tables[0]["tableName"], "t_orders");

        let cols = client
            .managed_get_columns(55, "core_db", "t_orders")
            .await
            .unwrap();
        assert_eq!(cols.len(), 1);
        assert_eq!(cols[0]["columnName"], "order_id");

        let qres = client
            .managed_execute_query(&ManagedQueryRequest {
                instance_id: 55,
                db_name: Some("core_db".to_string()),
                sql: "SELECT order_id, mobile FROM t_orders LIMIT 5".to_string(),
                limit: Some(5),
                page: Some(1),
                page_size: Some(5),
            })
            .await
            .unwrap();
        assert!(qres.success);
        assert_eq!(qres.masked_columns.get("mobile").map(String::as_str), Some("PHONE"));

        let sync_res = client
            .sync_audit_entries(&[DesktopAuditSyncEntry {
                local_id: "aud-1".to_string(),
                connection_name: "Prod Core".to_string(),
                env: "PROD".to_string(),
                dialect: "mysql".to_string(),
                sql_redacted: "SELECT order_id FROM t_orders LIMIT 5".to_string(),
                action_category: "ReadSchema".to_string(),
                policy_decision: "Allow".to_string(),
                duration_ms: 8,
                row_count: Some(1),
                status: "ok".to_string(),
                error_redacted: None,
                ts_ms: Some(1_700_000_000_000),
            }])
            .await
            .unwrap();
        assert_eq!(sync_res.synced_count, 1);

        let fwd = client
            .forward_prod_ticket(&ForwardProdTicketRequest {
                instance_id: 55,
                db_name: Some("core_db".to_string()),
                sql_text: "ALTER TABLE t_orders ADD COLUMN tag VARCHAR(32)".to_string(),
                rollback_sql_text: None,
                action_category: Some("DdlAlter".to_string()),
                reason: Some("新增标签字段".to_string()),
            })
            .await
            .unwrap();
        assert_eq!(fwd.ticket_id, "901234");
        assert_eq!(fwd.business_key.as_deref(), Some("CHG-2026-0099"));
        assert_eq!(fwd.status.as_deref(), Some("AUDITING"));
        assert_eq!(fwd.ticket_url.as_deref(), Some("/tickets/901234"));

        server.abort();
    }
}
