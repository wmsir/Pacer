use std::collections::BTreeMap;

use async_trait::async_trait;
use tokio::sync::mpsc;

use pacer_core::{
    CapabilityFlags, ColumnMeta, CoreError, CoreResult, DatabaseMeta, DbBackend, ExplainResult,
    PingMetrics, QueryChunk, QueryReq, QuerySummary, TableMeta,
};

use crate::client::PacerClient;
use crate::types::{parse_pacer_string_list, ManagedQueryRequest, PacerInstance, SqlQueryRequest};

const STREAM_CHUNK_SIZE: usize = 500;

/// `DbBackend` implementation routing all metadata and read-only queries through `wmsir/Pacer`.
/// Keeps production DB credentials completely off the desktop client.
pub struct PacerProxyBackend {
    client: PacerClient,
    instance: PacerInstance,
    capabilities: CapabilityFlags,
}

impl PacerProxyBackend {
    pub fn new(client: PacerClient, instance: PacerInstance) -> Self {
        let ops = parse_pacer_string_list(instance.supported_ops.as_deref());
        let capabilities = CapabilityFlags::from_pacer_ops(&ops);
        Self {
            client,
            instance,
            capabilities,
        }
    }

    pub fn instance(&self) -> &PacerInstance {
        &self.instance
    }
}

#[async_trait]
impl DbBackend for PacerProxyBackend {
    async fn test_connection(&self) -> CoreResult<PingMetrics> {
        let started = std::time::Instant::now();
        match self.client.test_connection(self.instance.id).await {
            Ok(res) => {
                let product_ver = match (&res.database_product_name, &res.database_product_version) {
                    (Some(name), Some(ver)) if !name.trim().is_empty() && !ver.trim().is_empty() => {
                        Some(format!("{} {}", name.trim(), ver.trim()))
                    }
                    (Some(name), _) if !name.trim().is_empty() => Some(name.trim().to_string()),
                    (_, Some(ver)) if !ver.trim().is_empty() => Some(ver.trim().to_string()),
                    _ => self.instance.db_type.clone(),
                };
                let source_label = match res.driver_source.as_deref().map(str::trim) {
                    Some(s) if s.eq_ignore_ascii_case("EXTERNAL_HOT") => Some("热加载外置驱动"),
                    Some(s) if s.eq_ignore_ascii_case("BUILTIN") => Some("服务端内置驱动"),
                    Some(s) if !s.is_empty() => Some(s),
                    _ => None,
                };
                let driver_detail = {
                    let mut parts: Vec<String> = Vec::new();
                    if let Some(src) = source_label {
                        parts.push(src.to_string());
                    }
                    if let Some(dn) = res.driver_name.as_deref().map(str::trim).filter(|s| !s.is_empty()) {
                        parts.push(dn.to_string());
                    }
                    if let Some(dv) = res.driver_version.as_deref().map(str::trim).filter(|s| !s.is_empty()) {
                        if !parts.iter().any(|p| p.contains(dv)) {
                            parts.push(format!("v{dv}"));
                        }
                    }
                    if let Some(jf) = res.jar_file_name.as_deref().map(str::trim).filter(|s| !s.is_empty()) {
                        parts.push(jf.to_string());
                    }
                    if parts.is_empty() {
                        None
                    } else {
                        Some(parts.join(" · "))
                    }
                };
                let server_version = match (product_ver, &driver_detail) {
                    (Some(pv), Some(dd)) => Some(format!("{pv} [{dd}]")),
                    (Some(pv), None) => Some(pv),
                    (None, Some(dd)) => Some(dd.clone()),
                    (None, None) => None,
                };
                let base_msg = res
                    .message
                    .filter(|s| !s.trim().is_empty())
                    .or_else(|| res.error_message.filter(|s| !s.trim().is_empty()))
                    .unwrap_or_else(|| {
                        if res.success {
                            "连接探测成功".to_string()
                        } else {
                            "连接探测失败".to_string()
                        }
                    });
                let message = if res.success {
                    match driver_detail {
                        Some(dd) => format!(
                            "Pacer 服务端纳管代理（支持服务端热换驱动）· {base_msg} · 驱动: {dd}"
                        ),
                        None => format!("Pacer 服务端纳管代理（支持服务端热换驱动）· {base_msg}"),
                    }
                } else {
                    format!("Pacer 服务端纳管代理 · {base_msg}")
                };
                Ok(PingMetrics {
                    success: res.success,
                    latency_ms: res.latency_ms,
                    server_version,
                    message,
                })
            }
            Err(CoreError::PermissionDenied(_)) => {
                // 兼容旧版服务端 test-connection 仅限 DBA：回退为只读 Schema 探测
                let dbs = self.client.list_databases(self.instance.id).await?;
                Ok(PingMetrics {
                    success: true,
                    latency_ms: started.elapsed().as_millis() as u64,
                    server_version: self.instance.db_type.clone(),
                    message: format!(
                        "Pacer 服务端纳管代理（支持服务端热换驱动）· 只读探测成功（可访问 {} 个库）",
                        dbs.len()
                    ),
                })
            }
            Err(err) => Err(err),
        }
    }

    async fn list_databases(&self) -> CoreResult<Vec<DatabaseMeta>> {
        match self.client.list_databases_detail(self.instance.id).await {
            Ok(details) if !details.is_empty() => Ok(details
                .into_iter()
                .filter(|d| !d.db_name.trim().is_empty())
                .map(|d| DatabaseMeta {
                    name: d.db_name.trim().to_string(),
                    charset: d.charset,
                    collation: d.collation,
                    table_count: Some(d.table_count),
                    data_size_mb: Some(d.data_size_mb),
                    is_system: d.is_system,
                    comment: d.comment,
                })
                .collect()),
            _ => {
                let names = self.client.managed_list_databases(self.instance.id).await?;
                Ok(names
                    .into_iter()
                    .filter_map(|name| {
                        let trimmed = name.trim().to_string();
                        if trimmed.is_empty() {
                            None
                        } else {
                            Some(DatabaseMeta {
                                name: trimmed,
                                charset: None,
                                collation: None,
                                table_count: None,
                                data_size_mb: None,
                                is_system: false,
                                comment: None,
                            })
                        }
                    })
                    .collect())
            }
        }
    }

    async fn list_tables(&self, db: &str) -> CoreResult<Vec<TableMeta>> {
        let raw_tables = self
            .client
            .managed_list_tables(self.instance.id, db)
            .await?;
        Ok(raw_tables
            .into_iter()
            .filter_map(|m| {
                let name = json_str_ci(
                    &m,
                    &[
                        "tableName",
                        "TABLE_NAME",
                        "tablename",
                        "table_name",
                        "relname",
                        "collectionName",
                        "COLLECTION_NAME",
                        "name",
                        "NAME",
                    ],
                )?
                .trim()
                .to_string();
                if name.is_empty() {
                    return None;
                }
                Some(TableMeta {
                    name,
                    table_type: json_str_ci(
                        &m,
                        &["tableType", "TABLE_TYPE", "table_type", "kind", "type", "TYPE"],
                    )
                    .filter(|s| !s.trim().is_empty()),
                    engine: json_str_ci(
                        &m,
                        &["engine", "ENGINE", "tableEngine", "TABLE_ENGINE"],
                    )
                    .filter(|s| !s.trim().is_empty()),
                    estimated_rows: json_u64_ci(
                        &m,
                        &[
                            "tableRows",
                            "TABLE_ROWS",
                            "table_rows",
                            "numRows",
                            "NUM_ROWS",
                            "rowCount",
                            "ROW_COUNT",
                            "rows",
                            "ROWS",
                        ],
                    ),
                    data_size_kb: json_u64_ci(
                        &m,
                        &[
                            "dataLength",
                            "DATA_LENGTH",
                            "data_length",
                            "totalBytes",
                            "TOTAL_BYTES",
                            "sizeBytes",
                            "SIZE_BYTES",
                        ],
                    )
                    .map(|bytes| (bytes as f64) / 1024.0),
                    comment: json_str_ci(
                        &m,
                        &[
                            "tableComment",
                            "TABLE_COMMENT",
                            "table_comment",
                            "remarks",
                            "REMARKS",
                            "comments",
                            "COMMENTS",
                            "comment",
                            "COMMENT",
                            "description",
                            "DESCRIPTION",
                        ],
                    )
                    .map(|s| s.trim().to_string())
                    .filter(|s| !s.is_empty()),
                })
            })
            .collect())
    }

    async fn list_columns(&self, db: &str, table: &str) -> CoreResult<Vec<ColumnMeta>> {
        let raw_cols = self
            .client
            .managed_get_columns(self.instance.id, db, table)
            .await?;
        let masking_rules = self
            .client
            .masking_rules(Some(self.instance.id), Some(db), Some(table))
            .await
            .unwrap_or_default();

        let mut rule_by_col = BTreeMap::new();
        for rule in masking_rules {
            if rule.status.unwrap_or(1) == 1 {
                if let (Some(col), Some(rtype)) = (rule.column_name, rule.rule_type) {
                    rule_by_col.insert(col.to_ascii_lowercase(), rtype);
                }
            }
        }

        Ok(raw_cols
            .into_iter()
            .filter_map(|m| {
                let name = json_str_ci(
                    &m,
                    &[
                        "columnName",
                        "COLUMN_NAME",
                        "column_name",
                        "attname",
                        "field",
                        "FIELD",
                        "name",
                        "NAME",
                    ],
                )?
                .trim()
                .to_string();
                if name.is_empty() {
                    return None;
                }
                let data_type = json_str_ci(
                    &m,
                    &[
                        "columnType",
                        "COLUMN_TYPE",
                        "column_type",
                        "typeName",
                        "TYPE_NAME",
                        "type_name",
                        "dataType",
                        "DATA_TYPE",
                        "data_type",
                        "type",
                        "TYPE",
                    ],
                )
                .map(|s| s.trim().to_string())
                .filter(|s| !s.is_empty())
                .unwrap_or_else(|| "unknown".to_string());
                let nullable = json_str_ci(
                    &m,
                    &[
                        "isNullable",
                        "IS_NULLABLE",
                        "is_nullable",
                        "nullable",
                        "NULLABLE",
                    ],
                )
                .map(|v| {
                    let norm = v.trim().to_ascii_uppercase();
                    !matches!(norm.as_str(), "NO" | "N" | "FALSE" | "0" | "NOT NULL")
                })
                .unwrap_or(true);
                let is_primary_key = json_str_ci(
                    &m,
                    &[
                        "columnKey",
                        "COLUMN_KEY",
                        "column_key",
                        "isPrimaryKey",
                        "IS_PRIMARY_KEY",
                        "is_primary_key",
                        "primaryKey",
                        "PRIMARY_KEY",
                        "pk",
                        "PK",
                        "constraintType",
                        "CONSTRAINT_TYPE",
                    ],
                )
                .is_some_and(|k| {
                    let norm = k.trim().to_ascii_uppercase();
                    matches!(
                        norm.as_str(),
                        "PRI" | "PK" | "P" | "PRIMARY" | "PRIMARY KEY" | "TRUE" | "YES" | "Y" | "1"
                    )
                });
                let default_value = json_str_ci(
                    &m,
                    &[
                        "columnDefault",
                        "COLUMN_DEFAULT",
                        "column_default",
                        "columnDef",
                        "COLUMN_DEF",
                        "dataDefault",
                        "DATA_DEFAULT",
                        "defaultValue",
                        "DEFAULT_VALUE",
                        "default",
                        "DEFAULT",
                    ],
                );
                let comment = json_str_ci(
                    &m,
                    &[
                        "columnComment",
                        "COLUMN_COMMENT",
                        "column_comment",
                        "remarks",
                        "REMARKS",
                        "comments",
                        "COMMENTS",
                        "comment",
                        "COMMENT",
                    ],
                )
                .map(|s| s.trim().to_string())
                .filter(|s| !s.is_empty());
                let masking_rule = rule_by_col.get(&name.to_ascii_lowercase()).cloned();

                Some(ColumnMeta {
                    name,
                    data_type,
                    nullable,
                    is_primary_key,
                    default_value,
                    comment,
                    masking_rule,
                })
            })
            .collect())
    }

    async fn get_table_ddl(&self, db: &str, table: &str) -> CoreResult<String> {
        self.client.get_table_ddl(self.instance.id, db, table).await
    }

    async fn execute_query(
        &self,
        req: QueryReq,
        tx: mpsc::Sender<QueryChunk>,
    ) -> CoreResult<QuerySummary> {
        let payload = ManagedQueryRequest {
            instance_id: self.instance.id,
            db_name: req.database.clone(),
            sql: req.sql,
            limit: req.limit,
            page: None,
            page_size: None,
        };
        let res = self
            .client
            .managed_execute_query_with_timeout(&payload, req.timeout_sec.map(u64::from))
            .await?;

        let columns = if !res.columns.is_empty() {
            res.columns
        } else if let Some(first_row) = res.rows.first() {
            first_row.keys().cloned().collect()
        } else {
            Vec::new()
        };
        let masked_columns = res.masked_columns;
        let total_rows = res.rows.len();

        if res.rows.is_empty() {
            let _ = tx
                .send(QueryChunk {
                    columns: columns.clone(),
                    rows: Vec::new(),
                    batch_index: 0,
                    is_last: true,
                    masked_columns: masked_columns.clone(),
                })
                .await;
        } else {
            let total_batches = total_rows.div_ceil(STREAM_CHUNK_SIZE);
            for (batch_index, slice) in res.rows.chunks(STREAM_CHUNK_SIZE).enumerate() {
                let is_last = batch_index + 1 == total_batches;
                let chunk = QueryChunk {
                    columns: columns.clone(),
                    rows: slice.to_vec(),
                    batch_index,
                    is_last,
                    masked_columns: masked_columns.clone(),
                };
                if tx.send(chunk).await.is_err() {
                    break;
                }
            }
        }

        let route_description = res
            .route_description
            .filter(|s| !s.trim().is_empty())
            .or_else(|| Some("Pacer 服务端纳管代理（支持服务端热换驱动）".to_string()));

        Ok(QuerySummary {
            success: res.success,
            database: res
                .database_name
                .or(req.database)
                .unwrap_or_else(|| "default".to_string()),
            total_rows: res.total_rows.max(total_rows),
            affected_rows: None,
            is_dml_or_ddl: false,
            duration_ms: res.duration_ms,
            route_node: res.route_node,
            route_description,
            masked_columns,
            error_message: res.error_message,
        })
    }

    async fn explain(&self, db: &str, sql: &str) -> CoreResult<ExplainResult> {
        let payload = SqlQueryRequest {
            instance_id: self.instance.id,
            db_name: Some(db.to_string()),
            sql: sql.to_string(),
            limit: Some(100),
        };
        let res = self.client.execute_explain(&payload).await?;
        let columns = if !res.columns.is_empty() {
            res.columns
        } else if let Some(first_row) = res.rows.first() {
            first_row.keys().cloned().collect()
        } else {
            Vec::new()
        };
        Ok(ExplainResult {
            success: res.success,
            columns,
            rows: res.rows,
            duration_ms: res.duration_ms,
            error_message: res.error_message,
        })
    }

    fn capabilities(&self) -> CapabilityFlags {
        self.capabilities.clone()
    }
}

fn find_json_val_ci<'a>(
    map: &'a BTreeMap<String, serde_json::Value>,
    keys: &[&str],
) -> Option<&'a serde_json::Value> {
    for key in keys {
        if let Some(val) = map.get(*key) {
            if !val.is_null() {
                return Some(val);
            }
        }
    }
    for key in keys {
        let target = key.to_ascii_lowercase();
        if let Some((_, val)) = map
            .iter()
            .find(|(k, v)| !v.is_null() && k.to_ascii_lowercase() == target)
        {
            return Some(val);
        }
    }
    None
}

fn json_str_ci(map: &BTreeMap<String, serde_json::Value>, keys: &[&str]) -> Option<String> {
    let val = find_json_val_ci(map, keys)?;
    if let Some(s) = val.as_str() {
        Some(s.to_string())
    } else if !val.is_null() {
        Some(val.to_string())
    } else {
        None
    }
}

fn json_u64_ci(map: &BTreeMap<String, serde_json::Value>, keys: &[&str]) -> Option<u64> {
    let val = find_json_val_ci(map, keys)?;
    if let Some(n) = val.as_u64() {
        return Some(n);
    }
    if let Some(n) = val.as_i64().filter(|&x| x >= 0) {
        return Some(n as u64);
    }
    if let Some(f) = val.as_f64().filter(|&x| x.is_finite() && x >= 0.0) {
        return Some(f as u64);
    }
    if let Some(s) = val.as_str() {
        if let Ok(n) = s.trim().parse::<u64>() {
            return Some(n);
        }
    }
    None
}
