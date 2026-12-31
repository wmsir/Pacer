use std::collections::BTreeMap;
#[cfg(target_os = "windows")]
use std::path::PathBuf;
use std::process::Command;
use std::time::{Duration, Instant};

use async_trait::async_trait;
use serde_json::{Map, Value};
#[cfg(target_os = "windows")]
use sha2::{Digest, Sha256};
use tokio::sync::mpsc;

#[cfg(target_os = "windows")]
use pacer_core::write_atomic_restricted_file;
use pacer_core::{
    CapabilityFlags, ColumnMeta, CoreError, CoreResult, DatabaseMeta, DbBackend, DbEngineType,
    DirectConfig, ExplainResult, PingMetrics, QueryChunk, QueryReq, QuerySummary, TableMeta,
};
use pacer_sql_ast::{analyze_sql, SqlAccessKind};

use crate::jdbc_bridge::{extract_jdbc_target_host_port, NdjsonBridgeProcess};
use crate::local_driver_registry::{LocalDriverRegistry, LocalDriverTestResultDto};
use crate::ssh_tunnel::{open_ssh_tunnel, SshTunnelHandle};
use crate::{build_connection_init_stmts, validate_explain_sql};

#[cfg(target_os = "windows")]
const WINDOWS_ODBC_PS_SCRIPT: &str = r#"
$ErrorActionPreference = 'Stop'
[Console]::InputEncoding = [System.Text.Encoding]::UTF8
[Console]::OutputEncoding = [System.Text.Encoding]::UTF8
$OutputEncoding = [System.Text.Encoding]::UTF8
Add-Type -AssemblyName System.Data

$script:conn = $null
$script:dbType = ''
$script:jsMaxSafe = [int64]9007199254740991

function Emit-Msg($obj) {
    $json = $obj | ConvertTo-Json -Depth 12 -Compress
    [Console]::Out.WriteLine($json)
    [Console]::Out.Flush()
}

function Convert-Cell($val) {
    if ($null -eq $val -or $val -is [System.DBNull]) { return $null }
    if ($val -is [bool]) { return $val }
    if ($val -is [int64]) {
        if ([Math]::Abs($val) -gt $script:jsMaxSafe) { return $val.ToString() }
        return $val
    }
    if ($val -is [uint64]) {
        if ($val -gt [uint64]$script:jsMaxSafe) { return $val.ToString() }
        return [int64]$val
    }
    if ($val -is [int16] -or $val -is [int32] -or $val -is [byte] -or $val -is [sbyte] -or $val -is [uint16] -or $val -is [uint32]) {
        return [int64]$val
    }
    if ($val -is [decimal]) { return $val.ToString([System.Globalization.CultureInfo]::InvariantCulture) }
    if ($val -is [double] -or $val -is [single]) {
        $d = [double]$val
        if ([double]::IsNaN($d) -or [double]::IsInfinity($d)) { return $d.ToString() }
        return $d
    }
    if ($val -is [byte[]]) {
        $take = [Math]::Min($val.Length, 64)
        $hex = ''
        for ($k = 0; $k -lt $take; $k++) { $hex += $val[$k].ToString('X2') }
        $ellipsis = if ($val.Length -gt $take) { '...' } else { '' }
        return "<BLOB $($val.Length)B: 0x$hex$ellipsis>"
    }
    if ($val -is [DateTime]) { return $val.ToString('yyyy-MM-dd HH:mm:ss.fff') }
    return $val.ToString()
}

function Cleanup-Conn {
    if ($null -ne $script:conn) {
        try { $script:conn.Close() } catch {}
        try { $script:conn.Dispose() } catch {}
        $script:conn = $null
    }
}

while ($true) {
    $line = [Console]::In.ReadLine()
    if ($null -eq $line) { break }
    $trimmed = $line.Trim()
    if ($trimmed.Length -eq 0) { continue }
    $reqId = ''
    try {
        $req = $trimmed | ConvertFrom-Json
        $reqId = if ($null -ne $req.id) { [string]$req.id } else { '' }
        $op = if ($null -ne $req.op) { [string]$req.op } else { '' }

        if ($op -eq 'close') {
            Cleanup-Conn
            Emit-Msg @{ id = $reqId; type = 'result'; data = @{ closed = $true } }
            break
        }
        elseif ($op -eq 'probe') {
            $cs = if ($null -ne $req.connectionString) { [string]$req.connectionString } else { '' }
            if ($cs.Trim().Length -gt 0) {
                $tmp = New-Object System.Data.Odbc.OdbcConnection($cs)
                try {
                    $tmp.ConnectionTimeout = 12
                    $tmp.Open()
                    $sv = [string]$tmp.ServerVersion
                    $drv = [string]$tmp.Driver
                    Emit-Msg @{ id = $reqId; type = 'result'; data = @{ ok = $true; serverVersion = $sv; driver = $drv } }
                } finally {
                    try { $tmp.Close() } catch {}
                    try { $tmp.Dispose() } catch {}
                }
            } else {
                Emit-Msg @{ id = $reqId; type = 'result'; data = @{ ok = $true; runtime = 'windows-dotnet-odbc' } }
            }
        }
        elseif ($op -eq 'connect') {
            Cleanup-Conn
            $script:dbType = if ($null -ne $req.dbType) { ([string]$req.dbType).ToLowerInvariant() } else { '' }
            $cs = [string]$req.connectionString
            $c = New-Object System.Data.Odbc.OdbcConnection($cs)
            $c.ConnectionTimeout = 15
            $c.Open()
            $script:conn = $c
            if ($null -ne $req.initStatements) {
                foreach ($stmtSql in $req.initStatements) {
                    $s = ([string]$stmtSql).Trim()
                    if ($s.Length -gt 0) {
                        $icmd = $c.CreateCommand()
                        $icmd.CommandText = $s
                        [void]$icmd.ExecuteNonQuery()
                        $icmd.Dispose()
                    }
                }
            }
            Emit-Msg @{
                id = $reqId; type = 'result';
                data = @{
                    serverVersion = [string]$c.ServerVersion;
                    driver = [string]$c.Driver;
                    database = [string]$c.Database;
                    dataSource = [string]$c.DataSource;
                }
            }
        }
        elseif ($op -eq 'ping') {
            if ($null -eq $script:conn -or $script:conn.State -ne [System.Data.ConnectionState]::Open) {
                throw 'ODBC connection is not open'
            }
            $probeSql = if ($script:dbType -eq 'oracle' -or $script:dbType -eq 'dameng') { 'SELECT 1 FROM DUAL' } else { 'SELECT 1' }
            $cmd = $script:conn.CreateCommand()
            try {
                $cmd.CommandTimeout = 10
                $cmd.CommandText = $probeSql
                [void]$cmd.ExecuteScalar()
            } finally { $cmd.Dispose() }
            Emit-Msg @{
                id = $reqId; type = 'result';
                data = @{ ok = $true; serverVersion = [string]$script:conn.ServerVersion; driver = [string]$script:conn.Driver }
            }
        }
        elseif ($op -eq 'list_databases') {
            if ($null -eq $script:conn) { throw 'ODBC connection is not open' }
            $names = New-Object System.Collections.Generic.List[string]
            $seen = New-Object System.Collections.Generic.HashSet[string]
            try {
                $tbl = $script:conn.GetSchema('Tables')
                $useSchema = ($script:dbType -eq 'oracle' -or $script:dbType -eq 'dameng' -or $script:dbType -eq 'postgresql' -or $script:dbType -eq 'opengauss' -or $script:dbType -eq 'kingbase')
                foreach ($r in $tbl.Rows) {
                    $cand = if ($useSchema -and $tbl.Columns.Contains('TABLE_SCHEM')) { [string]$r['TABLE_SCHEM'] }
                            elseif ($tbl.Columns.Contains('TABLE_CAT')) { [string]$r['TABLE_CAT'] }
                            elseif ($tbl.Columns.Contains('TABLE_SCHEM')) { [string]$r['TABLE_SCHEM'] }
                            else { '' }
                    $cand = $cand.Trim()
                    if ($cand.Length -gt 0 -and $seen.Add($cand)) { $names.Add($cand) }
                }
            } catch {}
            if ($names.Count -eq 0 -and $script:conn.Database) {
                [void]$names.Add([string]$script:conn.Database)
            }
            if ($names.Count -eq 0) { [void]$names.Add('default') }
            $items = @()
            foreach ($n in $names) {
                $items += @{ name = $n; isSystem = $false }
            }
            Emit-Msg @{ id = $reqId; type = 'result'; data = $items }
        }
        elseif ($op -eq 'list_tables') {
            if ($null -eq $script:conn) { throw 'ODBC connection is not open' }
            $db = if ($null -ne $req.db) { ([string]$req.db).Trim() } else { '' }
            $tbl = $script:conn.GetSchema('Tables')
            $items = @()
            $seen = New-Object System.Collections.Generic.HashSet[string]
            foreach ($r in $tbl.Rows) {
                $tname = if ($tbl.Columns.Contains('TABLE_NAME')) { ([string]$r['TABLE_NAME']).Trim() } else { '' }
                if ($tname.Length -eq 0) { continue }
                $ttype = if ($tbl.Columns.Contains('TABLE_TYPE')) { ([string]$r['TABLE_TYPE']).Trim() } else { 'TABLE' }
                if ($ttype -eq 'SYSTEM TABLE') { continue }
                $cat = if ($tbl.Columns.Contains('TABLE_CAT')) { ([string]$r['TABLE_CAT']).Trim() } else { '' }
                $sch = if ($tbl.Columns.Contains('TABLE_SCHEM')) { ([string]$r['TABLE_SCHEM']).Trim() } else { '' }
                if ($db.Length -gt 0 -and $db -ne 'default') {
                    if ($cat -ne $db -and $sch -ne $db -and $cat.ToUpperInvariant() -ne $db.ToUpperInvariant() -and $sch.ToUpperInvariant() -ne $db.ToUpperInvariant()) {
                        continue
                    }
                }
                if ($seen.Add($tname)) {
                    $rem = if ($tbl.Columns.Contains('REMARKS')) { [string]$r['REMARKS'] } else { '' }
                    $items += @{ name = $tname; tableType = $ttype; comment = $rem }
                }
            }
            Emit-Msg @{ id = $reqId; type = 'result'; data = $items }
        }
        elseif ($op -eq 'list_columns') {
            if ($null -eq $script:conn) { throw 'ODBC connection is not open' }
            $db = if ($null -ne $req.db) { ([string]$req.db).Trim() } else { '' }
            $tname = if ($null -ne $req.table) { ([string]$req.table).Trim() } else { '' }
            $cols = $script:conn.GetSchema('Columns', @($null, $null, $tname, $null))
            $items = @()
            foreach ($r in $cols.Rows) {
                $cat = if ($cols.Columns.Contains('TABLE_CAT')) { ([string]$r['TABLE_CAT']).Trim() } else { '' }
                $sch = if ($cols.Columns.Contains('TABLE_SCHEM')) { ([string]$r['TABLE_SCHEM']).Trim() } else { '' }
                if ($db.Length -gt 0 -and $db -ne 'default' -and ($cat.Length -gt 0 -or $sch.Length -gt 0)) {
                    if ($cat -ne $db -and $sch -ne $db -and $cat.ToUpperInvariant() -ne $db.ToUpperInvariant() -and $sch.ToUpperInvariant() -ne $db.ToUpperInvariant()) {
                        continue
                    }
                }
                $cname = if ($cols.Columns.Contains('COLUMN_NAME')) { [string]$r['COLUMN_NAME'] } else { '' }
                if ($cname.Length -eq 0) { continue }
                $dtype = if ($cols.Columns.Contains('TYPE_NAME')) { [string]$r['TYPE_NAME'] } else { 'VARCHAR' }
                $nullableStr = if ($cols.Columns.Contains('IS_NULLABLE')) { ([string]$r['IS_NULLABLE']).Trim() } else { 'YES' }
                $defVal = if ($cols.Columns.Contains('COLUMN_DEF') -and $r['COLUMN_DEF'] -isnot [System.DBNull]) { [string]$r['COLUMN_DEF'] } else { $null }
                $rem = if ($cols.Columns.Contains('REMARKS') -and $r['REMARKS'] -isnot [System.DBNull]) { [string]$r['REMARKS'] } else { $null }
                $items += @{
                    name = $cname;
                    dataType = $dtype;
                    nullable = ($nullableStr -ne 'NO');
                    isPrimaryKey = $false;
                    defaultValue = $defVal;
                    comment = $rem;
                }
            }
            Emit-Msg @{ id = $reqId; type = 'result'; data = $items }
        }
        elseif ($op -eq 'query') {
            if ($null -eq $script:conn) { throw 'ODBC connection is not open' }
            $sql = [string]$req.sql
            $limit = if ($null -ne $req.limit) { [int]$req.limit } else { 0 }
            $timeoutSec = if ($null -ne $req.timeoutSec) { [int]$req.timeoutSec } else { 60 }
            $sw = [System.Diagnostics.Stopwatch]::StartNew()
            $cmd = $script:conn.CreateCommand()
            try {
                $cmd.CommandTimeout = [Math]::Max(5, $timeoutSec)
                $cmd.CommandText = $sql
                $reader = $cmd.ExecuteReader()
                try {
                    if ($reader.FieldCount -gt 0) {
                        $cols = New-Object System.Collections.Generic.List[string]
                        $seenCols = @{}
                        for ($i = 0; $i -lt $reader.FieldCount; $i++) {
                            $cn = $reader.GetName($i)
                            if ([string]::IsNullOrWhiteSpace($cn)) { $cn = "col_$($i + 1)" }
                            $cnt = if ($seenCols.ContainsKey($cn)) { $seenCols[$cn] + 1 } else { 1 }
                            $seenCols[$cn] = $cnt
                            $cols.Add($(if ($cnt -eq 1) { $cn } else { "${cn}_${cnt}" }))
                        }
                        $batch = New-Object System.Collections.Generic.List[object]
                        $totalRows = 0
                        $batchIdx = 0
                        while ($reader.Read()) {
                            if ($limit -gt 0 -and $totalRows -ge $limit) { break }
                            $row = [ordered]@{}
                            for ($i = 0; $i -lt $cols.Count; $i++) {
                                $row[$cols[$i]] = Convert-Cell ($reader.GetValue($i))
                            }
                            $batch.Add($row)
                            $totalRows++
                            if ($batch.Count -ge 500) {
                                Emit-Msg @{ id = $reqId; type = 'chunk'; data = @{ columns = @($cols); rows = @($batch); batchIndex = $batchIdx; isLast = $false } }
                                $batch.Clear()
                                $batchIdx++
                            }
                        }
                        Emit-Msg @{ id = $reqId; type = 'chunk'; data = @{ columns = @($cols); rows = @($batch); batchIndex = $batchIdx; isLast = $true } }
                        $sw.Stop()
                        Emit-Msg @{ id = $reqId; type = 'result'; data = @{ isDmlOrDdl = $false; totalRows = $totalRows; affectedRows = $null; durationMs = [int64]$sw.ElapsedMilliseconds } }
                    } else {
                        $aff = $reader.RecordsAffected
                        $sw.Stop()
                        Emit-Msg @{ id = $reqId; type = 'result'; data = @{ isDmlOrDdl = $true; totalRows = 0; affectedRows = $(if ($aff -lt 0) { 0 } else { $aff }); durationMs = [int64]$sw.ElapsedMilliseconds } }
                    }
                } finally { $reader.Close() }
            } finally { $cmd.Dispose() }
        }
        else {
            Emit-Msg @{ id = $reqId; type = 'error'; error = "unknown ODBC bridge op: $op" }
        }
    } catch {
        Emit-Msg @{ id = $reqId; type = 'error'; error = $_.Exception.Message }
    }
}
Cleanup-Conn
"#;

#[cfg(all(not(target_os = "windows"), not(target_env = "ohos")))]
const UNIX_ODBC_PY_SCRIPT: &str = r#"
import decimal, json, math, sys, time
import pyodbc

JS_MAX_SAFE = 9007199254740991
conn = None
db_type = ""

def emit(obj):
    sys.stdout.write(json.dumps(obj, ensure_ascii=False) + "\n")
    sys.stdout.flush()

def convert_cell(v):
    if v is None:
        return None
    if isinstance(v, bool):
        return v
    if isinstance(v, int):
        return str(v) if abs(v) > JS_MAX_SAFE else v
    if isinstance(v, float):
        return str(v) if (math.isnan(v) or math.isinf(v)) else v
    if isinstance(v, decimal.Decimal):
        return format(v, "f")
    if isinstance(v, (bytes, bytearray, memoryview)):
        raw = bytes(v)
        take = min(len(raw), 64)
        hx = raw[:take].hex().upper()
        ell = "..." if len(raw) > take else ""
        return f"<BLOB {len(raw)}B: 0x{hx}{ell}>"
    return str(v)

def close_conn():
    global conn
    if conn is not None:
        try:
            conn.close()
        except Exception:
            pass
        conn = None

for line in sys.stdin:
    trimmed = line.strip()
    if not trimmed:
        continue
    req_id = ""
    try:
        req = json.loads(trimmed)
        req_id = str(req.get("id") or "")
        op = str(req.get("op") or "")
        if op == "close":
            close_conn()
            emit({"id": req_id, "type": "result", "data": {"closed": True}})
            break
        elif op == "probe":
            cs = str(req.get("connectionString") or "").strip()
            if cs:
                c = pyodbc.connect(cs, timeout=12)
                try:
                    sv = c.getinfo(pyodbc.SQL_DBMS_VER) or ""
                    dn = c.getinfo(pyodbc.SQL_DBMS_NAME) or ""
                    drv = c.getinfo(pyodbc.SQL_DRIVER_NAME) or ""
                    emit({"id": req_id, "type": "result", "data": {"ok": True, "serverVersion": f"{dn} {sv}".strip(), "driver": drv}})
                finally:
                    c.close()
            else:
                emit({"id": req_id, "type": "result", "data": {"ok": True, "runtime": "python-pyodbc"}})
        elif op == "connect":
            close_conn()
            db_type = str(req.get("dbType") or "").lower()
            cs = str(req.get("connectionString") or "")
            conn = pyodbc.connect(cs, timeout=15, autocommit=True)
            for s in (req.get("initStatements") or []):
                st = str(s).strip()
                if st:
                    cur = conn.cursor()
                    cur.execute(st)
                    cur.close()
            sv = conn.getinfo(pyodbc.SQL_DBMS_VER) or ""
            dn = conn.getinfo(pyodbc.SQL_DBMS_NAME) or ""
            drv = conn.getinfo(pyodbc.SQL_DRIVER_NAME) or ""
            dbn = conn.getinfo(pyodbc.SQL_DATABASE_NAME) or ""
            emit({"id": req_id, "type": "result", "data": {"serverVersion": f"{dn} {sv}".strip(), "driver": drv, "database": dbn}})
        elif op == "ping":
            if conn is None:
                raise RuntimeError("ODBC connection is not open")
            probe_sql = "SELECT 1 FROM DUAL" if db_type in ("oracle", "dameng") else "SELECT 1"
            cur = conn.cursor()
            cur.execute(probe_sql)
            cur.fetchone()
            cur.close()
            sv = conn.getinfo(pyodbc.SQL_DBMS_VER) or ""
            dn = conn.getinfo(pyodbc.SQL_DBMS_NAME) or ""
            drv = conn.getinfo(pyodbc.SQL_DRIVER_NAME) or ""
            emit({"id": req_id, "type": "result", "data": {"ok": True, "serverVersion": f"{dn} {sv}".strip(), "driver": drv}})
        elif op == "list_databases":
            if conn is None:
                raise RuntimeError("ODBC connection is not open")
            seen = []
            cur = conn.cursor()
            use_schema = db_type in ("oracle", "dameng", "postgresql", "opengauss", "kingbase")
            try:
                for row in cur.tables():
                    val = (row.table_schem if use_schema else (row.table_cat or row.table_schem)) or ""
                    val = str(val).strip()
                    if val and val not in seen:
                        seen.append(val)
            except Exception:
                pass
            finally:
                cur.close()
            if not seen:
                dbn = (conn.getinfo(pyodbc.SQL_DATABASE_NAME) or "").strip() or "default"
                seen.append(dbn)
            emit({"id": req_id, "type": "result", "data": [{"name": n, "isSystem": False} for n in seen]})
        elif op == "list_tables":
            if conn is None:
                raise RuntimeError("ODBC connection is not open")
            db = str(req.get("db") or "").strip()
            cur = conn.cursor()
            items = []
            seen = set()
            try:
                for row in cur.tables():
                    tname = str(row.table_name or "").strip()
                    if not tname or tname in seen:
                        continue
                    ttype = str(row.table_type or "TABLE").strip()
                    if ttype == "SYSTEM TABLE":
                        continue
                    cat = str(row.table_cat or "").strip()
                    sch = str(row.table_schem or "").strip()
                    if db and db != "default":
                        if cat.lower() != db.lower() and sch.lower() != db.lower():
                            continue
                    seen.add(tname)
                    items.append({"name": tname, "tableType": ttype, "comment": str(row.remarks or "")})
            finally:
                cur.close()
            emit({"id": req_id, "type": "result", "data": items})
        elif op == "list_columns":
            if conn is None:
                raise RuntimeError("ODBC connection is not open")
            db = str(req.get("db") or "").strip()
            tname = str(req.get("table") or "").strip()
            cur = conn.cursor()
            items = []
            try:
                for row in cur.columns(table=tname):
                    cat = str(row.table_cat or "").strip()
                    sch = str(row.table_schem or "").strip()
                    if db and db != "default" and (cat or sch):
                        if cat.lower() != db.lower() and sch.lower() != db.lower():
                            continue
                    items.append({
                        "name": str(row.column_name or ""),
                        "dataType": str(row.type_name or "VARCHAR"),
                        "nullable": str(row.is_nullable or "YES").upper() != "NO",
                        "isPrimaryKey": False,
                        "defaultValue": None if row.column_def is None else str(row.column_def),
                        "comment": None if row.remarks is None else str(row.remarks),
                    })
            finally:
                cur.close()
            emit({"id": req_id, "type": "result", "data": items})
        elif op == "query":
            if conn is None:
                raise RuntimeError("ODBC connection is not open")
            sql = str(req.get("sql") or "")
            limit = int(req.get("limit") or 0)
            t0 = time.monotonic()
            cur = conn.cursor()
            try:
                cur.execute(sql)
                if cur.description:
                    cols = []
                    seen_c = {}
                    for idx, desc in enumerate(cur.description):
                        cn = (desc[0] or f"col_{idx+1}").strip()
                        cnt = seen_c.get(cn, 0) + 1
                        seen_c[cn] = cnt
                        cols.append(cn if cnt == 1 else f"{cn}_{cnt}")
                    batch = []
                    total = 0
                    bidx = 0
                    while True:
                        row = cur.fetchone()
                        if row is None:
                            break
                        if limit > 0 and total >= limit:
                            break
                        obj = {cols[i]: convert_cell(row[i]) for i in range(len(cols))}
                        batch.append(obj)
                        total += 1
                        if len(batch) >= 500:
                            emit({"id": req_id, "type": "chunk", "data": {"columns": cols, "rows": batch, "batchIndex": bidx, "isLast": False}})
                            batch = []
                            bidx += 1
                    emit({"id": req_id, "type": "chunk", "data": {"columns": cols, "rows": batch, "batchIndex": bidx, "isLast": True}})
                    ms = int((time.monotonic() - t0) * 1000)
                    emit({"id": req_id, "type": "result", "data": {"isDmlOrDdl": False, "totalRows": total, "affectedRows": None, "durationMs": ms}})
                else:
                    aff = cur.rowcount if cur.rowcount and cur.rowcount >= 0 else 0
                    ms = int((time.monotonic() - t0) * 1000)
                    emit({"id": req_id, "type": "result", "data": {"isDmlOrDdl": True, "totalRows": 0, "affectedRows": aff, "durationMs": ms}})
            finally:
                cur.close()
        else:
            emit({"id": req_id, "type": "error", "error": f"unknown ODBC bridge op: {op}"})
    except Exception as e:
        emit({"id": req_id, "type": "error", "error": str(e)})
close_conn()
"#;

#[cfg(target_os = "windows")]
fn ensure_windows_odbc_ps_script_file() -> CoreResult<PathBuf> {
    use std::fmt::Write as _;
    let digest = Sha256::digest(WINDOWS_ODBC_PS_SCRIPT.as_bytes());
    let mut hex = String::with_capacity(16);
    for b in &digest[..8] {
        let _ = write!(hex, "{b:02x}");
    }
    let dir = std::env::temp_dir().join("pacer-odbc-bridge");
    std::fs::create_dir_all(&dir).map_err(|e| {
        CoreError::Transport(format!("创建本地 ODBC 桥接缓存目录失败: {e}"))
    })?;
    let path = dir.join(format!("pacer_odbc_bridge_{hex}.ps1"));
    let mut expected_bytes = Vec::with_capacity(WINDOWS_ODBC_PS_SCRIPT.len() + 3);
    // Prefix UTF-8 BOM so Windows PowerShell 5.1 always parses the script as UTF-8.
    expected_bytes.extend_from_slice(&[0xEF, 0xBB, 0xBF]);
    expected_bytes.extend_from_slice(WINDOWS_ODBC_PS_SCRIPT.as_bytes());

    let needs_write = match std::fs::read(&path) {
        Ok(existing) => existing != expected_bytes,
        Err(_) => true,
    };
    if needs_write {
        write_atomic_restricted_file(&path, &expected_bytes).map_err(|e| {
            CoreError::Transport(format!("写入本地 ODBC 桥接脚本失败: {e}"))
        })?;
    }
    Ok(path)
}

fn spawn_odbc_bridge_process() -> CoreResult<NdjsonBridgeProcess> {
    #[cfg(target_os = "windows")]
    {
        let ps_exe = r"C:\Windows\System32\WindowsPowerShell\v1.0\powershell.exe";
        let script_path = ensure_windows_odbc_ps_script_file()?;
        let mut cmd = Command::new(ps_exe);
        cmd.args([
            "-NoProfile",
            "-NonInteractive",
            "-ExecutionPolicy",
            "Bypass",
            "-File",
        ])
        .arg(&script_path);
        NdjsonBridgeProcess::spawn(cmd, "local-odbc")
    }

    #[cfg(all(not(target_os = "windows"), not(target_env = "ohos")))]
    {
        let mut cmd = Command::new("python3");
        cmd.args(["-u", "-c", UNIX_ODBC_PY_SCRIPT]);
        NdjsonBridgeProcess::spawn(cmd, "local-odbc").map_err(|e| {
            CoreError::Unsupported(format!(
                "启动本地 ODBC 桥接失败（当前系统需要 python3 与 pyodbc，请执行 `pip3 install pyodbc` 并安装 unixODBC）: {e}"
            ))
        })
    }

    #[cfg(target_env = "ohos")]
    {
        Err(CoreError::Unsupported(
            "当前沙箱平台暂不支持本地 ODBC 桥接，请使用客户端内置直连驱动或切换为「Pacer 服务端纳管代理」"
                .to_string(),
        ))
    }
}

/// Escapes an ODBC connection string attribute value per ODBC specification:
/// rejects control chars and wraps values containing `;`, `{`, `}`, `=`, or outer spaces in `{...}`
/// with closing braces doubled (`}}`).
pub fn escape_odbc_value(val: &str) -> CoreResult<String> {
    if val.contains(['\0', '\r', '\n']) {
        return Err(CoreError::InvalidConfig(
            "ODBC 连接参数包含非法的控制或换行字符".to_string(),
        ));
    }
    let needs_braces = val.contains([';', '{', '}', '='])
        || val.starts_with(char::is_whitespace)
        || val.ends_with(char::is_whitespace);
    if needs_braces {
        let escaped = val.replace('}', "}}");
        Ok(format!("{{{escaped}}}"))
    } else {
        Ok(val.to_string())
    }
}

/// Splits an ODBC connection string into `(key, raw_value)` pairs while respecting `{...}` brace-escaped values.
fn split_odbc_pairs(raw: &str) -> Vec<(String, String)> {
    let mut pairs = Vec::new();
    let chars: Vec<char> = raw.chars().collect();
    let mut i = 0usize;
    while i < chars.len() {
        while i < chars.len() && (chars[i].is_whitespace() || chars[i] == ';') {
            i += 1;
        }
        if i >= chars.len() {
            break;
        }
        let key_start = i;
        while i < chars.len() && chars[i] != '=' && chars[i] != ';' {
            i += 1;
        }
        let key: String = chars[key_start..i].iter().collect();
        let key = key.trim().to_string();
        if i >= chars.len() || chars[i] == ';' {
            i += 1;
            continue;
        }
        i += 1; // skip '='
        while i < chars.len() && chars[i].is_whitespace() {
            i += 1;
        }
        let val = if i < chars.len() && chars[i] == '{' {
            let start = i;
            i += 1;
            while i < chars.len() {
                if chars[i] == '}' {
                    if i + 1 < chars.len() && chars[i + 1] == '}' {
                        i += 2;
                        continue;
                    }
                    i += 1;
                    break;
                }
                i += 1;
            }
            let s: String = chars[start..i].iter().collect();
            while i < chars.len() && chars[i] != ';' {
                i += 1;
            }
            s
        } else {
            let start = i;
            while i < chars.len() && chars[i] != ';' {
                i += 1;
            }
            chars[start..i].iter().collect::<String>().trim().to_string()
        };
        if !key.is_empty() {
            pairs.push((key, val));
        }
        if i < chars.len() && chars[i] == ';' {
            i += 1;
        }
    }
    pairs
}

fn unbrace_odbc_value(raw: &str) -> String {
    let trimmed = raw.trim();
    if trimmed.starts_with('{') && trimmed.ends_with('}') && trimmed.len() >= 2 {
        trimmed[1..trimmed.len() - 1].replace("}}", "}")
    } else {
        trimmed.to_string()
    }
}

/// Strips literal embedded passwords (`Pwd=...` / `Password=...`) from an ODBC connection string
/// template so plaintext secrets are never persisted in `connections.json`.
/// Preserves `{password}` / `${password}` placeholders intact and returns any extracted literal secret.
pub fn sanitize_odbc_connection_string(raw: &str) -> (String, Option<String>) {
    let trimmed = raw.trim();
    if trimmed.is_empty() {
        return (String::new(), None);
    }
    let pairs = split_odbc_pairs(trimmed);
    if pairs.is_empty() {
        return (trimmed.to_string(), None);
    }
    let mut extracted: Option<String> = None;
    let mut rebuilt = Vec::with_capacity(pairs.len());
    for (k, v) in pairs {
        if k.eq_ignore_ascii_case("pwd") || k.eq_ignore_ascii_case("password") {
            let norm_v = v.trim();
            if norm_v.eq_ignore_ascii_case("{password}")
                || norm_v.eq_ignore_ascii_case("${password}")
                || norm_v == "***"
                || norm_v.is_empty()
            {
                rebuilt.push(format!("{k}={{password}}"));
            } else {
                if extracted.is_none() {
                    extracted = Some(unbrace_odbc_value(norm_v));
                }
                rebuilt.push(format!("{k}={{password}}"));
            }
        } else {
            rebuilt.push(format!("{k}={v}"));
        }
    }
    (rebuilt.join(";"), extracted)
}

/// Builds a safe ODBC connection string from either a custom template or an installed driver name + `DirectConfig`.
pub fn build_odbc_connection_string(
    config: &DirectConfig,
    password: Option<&str>,
    driver_name: Option<&str>,
    custom_template: Option<&str>,
    host_port_override: Option<(&str, u16)>,
) -> CoreResult<String> {
    let (eff_host, eff_port) = match host_port_override {
        Some((h, p)) => (h.to_string(), p),
        None => {
            let h = config
                .host
                .as_deref()
                .map(str::trim)
                .filter(|s| !s.is_empty())
                .unwrap_or("127.0.0.1")
                .to_string();
            let p = config
                .port
                .or_else(|| config.db_type.default_port())
                .unwrap_or(3306);
            (h, p)
        }
    };
    let eff_db = config
        .database
        .as_deref()
        .map(str::trim)
        .filter(|s| !s.is_empty())
        .unwrap_or("");
    let eff_user = config
        .username
        .as_deref()
        .map(str::trim)
        .filter(|s| !s.is_empty());

    if let Some(tpl) = custom_template.map(str::trim).filter(|s| !s.is_empty()) {
        let escaped_host = escape_odbc_value(&eff_host)?;
        let escaped_db = escape_odbc_value(eff_db)?;
        let escaped_user = match eff_user {
            Some(u) => escape_odbc_value(u)?,
            None => String::new(),
        };
        let escaped_pwd = match password {
            Some(p) => escape_odbc_value(p)?,
            None => String::new(),
        };

        let mut expanded = tpl
            .replace("{host}", &escaped_host)
            .replace("${host}", &escaped_host)
            .replace("{port}", &eff_port.to_string())
            .replace("${port}", &eff_port.to_string())
            .replace("{database}", &escaped_db)
            .replace("${database}", &escaped_db)
            .replace("{username}", &escaped_user)
            .replace("${username}", &escaped_user)
            .replace("{password}", &escaped_pwd)
            .replace("${password}", &escaped_pwd);

        let pairs = split_odbc_pairs(&expanded);
        if host_port_override.is_some() && !pairs.is_empty() {
            let mut rewritten = Vec::with_capacity(pairs.len());
            let mut saw_port = false;
            for (k, v) in &pairs {
                if k.eq_ignore_ascii_case("server") || k.eq_ignore_ascii_case("host") {
                    if v.contains(',') || matches!(config.db_type, DbEngineType::SqlServer) {
                        rewritten.push(format!("{k}={eff_host},{eff_port}"));
                        saw_port = true;
                    } else {
                        rewritten.push(format!("{k}={eff_host}"));
                    }
                } else if k.eq_ignore_ascii_case("port") {
                    rewritten.push(format!("{k}={eff_port}"));
                    saw_port = true;
                } else {
                    rewritten.push(format!("{k}={v}"));
                }
            }
            if !saw_port {
                rewritten.push(format!("Port={eff_port}"));
            }
            expanded = rewritten.join(";");
        }

        let has_uid = pairs.iter().any(|(k, _)| {
            k.eq_ignore_ascii_case("uid")
                || k.eq_ignore_ascii_case("user")
                || k.eq_ignore_ascii_case("username")
        });
        let has_pwd = pairs
            .iter()
            .any(|(k, _)| k.eq_ignore_ascii_case("pwd") || k.eq_ignore_ascii_case("password"));

        if !expanded.ends_with(';') {
            expanded.push(';');
        }
        if !has_uid {
            if let Some(u) = eff_user {
                expanded.push_str(&format!("Uid={};", escape_odbc_value(u)?));
            }
        }
        if !has_pwd {
            if let Some(p) = password.filter(|s| !s.is_empty()) {
                expanded.push_str(&format!("Pwd={};", escape_odbc_value(p)?));
            }
        }
        return Ok(expanded);
    }

    let drv = driver_name
        .map(str::trim)
        .filter(|s| !s.is_empty())
        .ok_or_else(|| {
            CoreError::InvalidConfig(
                "本地 ODBC 直连需要指定已安装的 ODBC 驱动名称或自定义 ODBC 连接串".to_string(),
            )
        })?;
    if drv.contains(['\0', '\r', '\n', '{', '}', ';']) {
        return Err(CoreError::InvalidConfig(format!(
            "非法的 ODBC 驱动名称: {drv}"
        )));
    }

    let mut parts = vec![format!("Driver={{{drv}}}")];
    match &config.db_type {
        DbEngineType::SqlServer => {
            parts.push(format!("Server={eff_host},{eff_port}"));
            if !eff_db.is_empty() {
                parts.push(format!("Database={}", escape_odbc_value(eff_db)?));
            }
        }
        DbEngineType::Oracle => {
            let dbq = if eff_db.is_empty() {
                format!("{eff_host}:{eff_port}/ORCL")
            } else {
                format!("{eff_host}:{eff_port}/{eff_db}")
            };
            parts.push(format!("DBQ={}", escape_odbc_value(&dbq)?));
        }
        DbEngineType::Sqlite => {
            if !eff_db.is_empty() {
                parts.push(format!("Database={}", escape_odbc_value(eff_db)?));
            }
        }
        _ => {
            parts.push(format!("Server={}", escape_odbc_value(&eff_host)?));
            parts.push(format!("Port={eff_port}"));
            if !eff_db.is_empty() {
                parts.push(format!("Database={}", escape_odbc_value(eff_db)?));
            }
        }
    }

    if let Some(u) = eff_user {
        parts.push(format!("Uid={}", escape_odbc_value(u)?));
    }
    if let Some(p) = password.filter(|s| !s.is_empty()) {
        parts.push(format!("Pwd={}", escape_odbc_value(p)?));
    }
    Ok(format!("{};", parts.join(";")))
}

pub struct OdbcBridgeBackend {
    proc: NdjsonBridgeProcess,
    _ssh_tunnel: Option<SshTunnelHandle>,
    engine: DbEngineType,
    read_only: bool,
    driver_label: String,
    default_database: Option<String>,
    server_version: String,
}

impl OdbcBridgeBackend {
    pub async fn connect(
        config: &DirectConfig,
        password: Option<&str>,
        odbc_driver_name: Option<&str>,
        odbc_connection_string: Option<&str>,
    ) -> CoreResult<Self> {
        let mut ssh_tunnel: Option<SshTunnelHandle> = None;
        let mut host_port_override: Option<(&str, u16)> = None;
        if let Some(ref ssh) = config.ssh {
            if ssh.enabled {
                let (remote_host, remote_port) =
                    extract_jdbc_target_host_port(config, &config.jdbc_url).ok_or_else(|| {
                        CoreError::InvalidConfig(
                            "启用 SSH 隧道时无法解析目标数据库主机与端口".to_string(),
                        )
                    })?;
                let tunnel = open_ssh_tunnel(ssh, &remote_host, remote_port).await?;
                host_port_override = Some(("127.0.0.1", tunnel.local_port()));
                ssh_tunnel = Some(tunnel);
            }
        }

        let conn_str = build_odbc_connection_string(
            config,
            password,
            odbc_driver_name,
            odbc_connection_string,
            host_port_override,
        )?;
        let init_stmts = build_connection_init_stmts(
            config.options.as_ref(),
            None,
            &config.db_type,
            config.read_only,
        )?;

        let proc = spawn_odbc_bridge_process()?;
        let mut req = Map::new();
        req.insert("connectionString".to_string(), Value::String(conn_str));
        req.insert(
            "dbType".to_string(),
            Value::String(config.db_type.as_pacer_db_type().to_string()),
        );
        if !init_stmts.is_empty() {
            req.insert(
                "initStatements".to_string(),
                Value::Array(init_stmts.into_iter().map(Value::String).collect()),
            );
        }

        let connect_data = proc.call("connect", req, Duration::from_secs(30)).await?;
        let server_version = connect_data
            .get("serverVersion")
            .and_then(Value::as_str)
            .unwrap_or("")
            .trim()
            .to_string();
        let reported_driver = connect_data
            .get("driver")
            .and_then(Value::as_str)
            .map(str::trim)
            .filter(|s| !s.is_empty())
            .map(ToString::to_string);
        let driver_label = odbc_driver_name
            .map(str::trim)
            .filter(|s| !s.is_empty())
            .map(ToString::to_string)
            .or(reported_driver)
            .unwrap_or_else(|| "ODBC".to_string());

        Ok(Self {
            proc,
            _ssh_tunnel: ssh_tunnel,
            engine: config.db_type.clone(),
            read_only: config.read_only,
            driver_label,
            default_database: config.database.clone(),
            server_version,
        })
    }
}

#[async_trait]
impl DbBackend for OdbcBridgeBackend {
    async fn test_connection(&self) -> CoreResult<PingMetrics> {
        let start = Instant::now();
        let res = self
            .proc
            .call("ping", Map::new(), Duration::from_secs(15))
            .await?;
        let latency_ms = start.elapsed().as_millis() as u64;
        let sv = res
            .get("serverVersion")
            .and_then(Value::as_str)
            .map(str::trim)
            .filter(|s| !s.is_empty())
            .map(ToString::to_string)
            .or_else(|| {
                if self.server_version.is_empty() {
                    None
                } else {
                    Some(self.server_version.clone())
                }
            });
        Ok(PingMetrics {
            success: true,
            latency_ms,
            server_version: sv,
            message: format!("本地 ODBC 驱动连接成功 ({})", self.driver_label),
        })
    }

    async fn list_databases(&self) -> CoreResult<Vec<DatabaseMeta>> {
        let res = self
            .proc
            .call("list_databases", Map::new(), Duration::from_secs(20))
            .await?;
        let arr = res.as_array().cloned().unwrap_or_default();
        Ok(arr
            .into_iter()
            .filter_map(|v| {
                let name = v.get("name")?.as_str()?.to_string();
                let is_system = v
                    .get("isSystem")
                    .and_then(Value::as_bool)
                    .unwrap_or(false);
                Some(DatabaseMeta {
                    name,
                    charset: None,
                    collation: None,
                    table_count: None,
                    data_size_mb: None,
                    is_system,
                    comment: None,
                })
            })
            .collect())
    }

    async fn list_tables(&self, db: &str) -> CoreResult<Vec<TableMeta>> {
        let mut req = Map::new();
        req.insert("db".to_string(), Value::String(db.to_string()));
        let res = self
            .proc
            .call("list_tables", req, Duration::from_secs(25))
            .await?;
        let arr = res.as_array().cloned().unwrap_or_default();
        Ok(arr
            .into_iter()
            .filter_map(|v| {
                let name = v.get("name")?.as_str()?.to_string();
                let table_type = v
                    .get("tableType")
                    .and_then(Value::as_str)
                    .map(ToString::to_string);
                let comment = v
                    .get("comment")
                    .and_then(Value::as_str)
                    .filter(|s| !s.is_empty())
                    .map(ToString::to_string);
                Some(TableMeta {
                    name,
                    table_type,
                    engine: None,
                    estimated_rows: None,
                    data_size_kb: None,
                    comment,
                })
            })
            .collect())
    }

    async fn list_columns(&self, db: &str, table: &str) -> CoreResult<Vec<ColumnMeta>> {
        let mut req = Map::new();
        req.insert("db".to_string(), Value::String(db.to_string()));
        req.insert("table".to_string(), Value::String(table.to_string()));
        let res = self
            .proc
            .call("list_columns", req, Duration::from_secs(25))
            .await?;
        let arr = res.as_array().cloned().unwrap_or_default();
        Ok(arr
            .into_iter()
            .filter_map(|v| {
                let name = v.get("name")?.as_str()?.to_string();
                let data_type = v
                    .get("dataType")
                    .and_then(Value::as_str)
                    .unwrap_or("VARCHAR")
                    .to_string();
                let nullable = v.get("nullable").and_then(Value::as_bool).unwrap_or(true);
                let is_primary_key = v
                    .get("isPrimaryKey")
                    .and_then(Value::as_bool)
                    .unwrap_or(false);
                let default_value = v
                    .get("defaultValue")
                    .and_then(Value::as_str)
                    .map(ToString::to_string);
                let comment = v
                    .get("comment")
                    .and_then(Value::as_str)
                    .filter(|s| !s.is_empty())
                    .map(ToString::to_string);
                Some(ColumnMeta {
                    name,
                    data_type,
                    nullable,
                    is_primary_key,
                    default_value,
                    comment,
                    masking_rule: None,
                })
            })
            .collect())
    }

    async fn get_table_ddl(&self, db: &str, table: &str) -> CoreResult<String> {
        let cols = self.list_columns(db, table).await?;
        let mut ddl = String::from("-- Synthesized DDL via local ODBC metadata\nCREATE TABLE ");
        if !db.trim().is_empty() && db != "default" {
            ddl.push_str(db);
            ddl.push('.');
        }
        ddl.push_str(table);
        ddl.push_str(" (\n");
        for (idx, col) in cols.iter().enumerate() {
            ddl.push_str("  ");
            ddl.push_str(&col.name);
            ddl.push(' ');
            ddl.push_str(&col.data_type);
            if !col.nullable {
                ddl.push_str(" NOT NULL");
            }
            if let Some(ref dv) = col.default_value {
                if !dv.is_empty() {
                    ddl.push_str(" DEFAULT ");
                    ddl.push_str(dv);
                }
            }
            if idx + 1 < cols.len() {
                ddl.push(',');
            }
            ddl.push('\n');
        }
        ddl.push_str(");");
        Ok(ddl)
    }

    async fn execute_query(
        &self,
        req: QueryReq,
        tx: mpsc::Sender<QueryChunk>,
    ) -> CoreResult<QuerySummary> {
        let analysis = analyze_sql(&req.sql, &self.engine);
        if self.read_only && !matches!(analysis.overall_kind, SqlAccessKind::ReadOnly) {
            return Err(CoreError::PermissionDenied(
                "Connection is marked read-only; write/DDL/admin SQL blocked".to_string(),
            ));
        }

        let target_db = req
            .database
            .clone()
            .or_else(|| self.default_database.clone())
            .unwrap_or_default();
        let timeout_sec = req.timeout_sec.unwrap_or(120).max(5);

        let mut body = Map::new();
        body.insert("database".to_string(), Value::String(target_db.clone()));
        body.insert("sql".to_string(), Value::String(req.sql));
        if let Some(lim) = req.limit {
            body.insert("limit".to_string(), Value::from(lim));
        }
        body.insert("timeoutSec".to_string(), Value::from(timeout_sec));

        let mut pending_chunks: Vec<QueryChunk> = Vec::new();
        let start = Instant::now();
        let summary_val = self
            .proc
            .call_streaming(
                "query",
                body,
                Duration::from_secs(u64::from(timeout_sec) + 15),
                |chunk_val| {
                    let columns: Vec<String> = chunk_val
                        .get("columns")
                        .and_then(Value::as_array)
                        .map(|a| {
                            a.iter()
                                .filter_map(Value::as_str)
                                .map(ToString::to_string)
                                .collect()
                        })
                        .unwrap_or_default();
                    let rows: Vec<BTreeMap<String, Value>> = chunk_val
                        .get("rows")
                        .and_then(Value::as_array)
                        .map(|a| {
                            a.iter()
                                .filter_map(|r| {
                                    let obj = r.as_object()?;
                                    Some(
                                        obj.iter()
                                            .map(|(k, v)| (k.clone(), v.clone()))
                                            .collect::<BTreeMap<String, Value>>(),
                                    )
                                })
                                .collect()
                        })
                        .unwrap_or_default();
                    let batch_index = chunk_val
                        .get("batchIndex")
                        .and_then(Value::as_u64)
                        .unwrap_or(0) as usize;
                    let is_last = chunk_val
                        .get("isLast")
                        .and_then(Value::as_bool)
                        .unwrap_or(false);
                    let chunk = QueryChunk {
                        columns,
                        rows,
                        batch_index,
                        is_last,
                        masked_columns: BTreeMap::new(),
                    };
                    if let Err(tokio::sync::mpsc::error::TrySendError::Full(c)) = tx.try_send(chunk) {
                        pending_chunks.push(c);
                    }
                    Ok(())
                },
            )
            .await?;

        for c in pending_chunks {
            let _ = tx.send(c).await;
        }

        let is_dml_or_ddl = summary_val
            .get("isDmlOrDdl")
            .and_then(Value::as_bool)
            .unwrap_or(false);
        let total_rows = summary_val
            .get("totalRows")
            .and_then(Value::as_u64)
            .unwrap_or(0) as usize;
        let affected_rows = summary_val.get("affectedRows").and_then(Value::as_u64);
        let duration_ms = summary_val
            .get("durationMs")
            .and_then(Value::as_u64)
            .unwrap_or_else(|| start.elapsed().as_millis() as u64);

        Ok(QuerySummary {
            success: true,
            database: target_db,
            total_rows,
            affected_rows,
            is_dml_or_ddl,
            duration_ms,
            route_node: Some("local-odbc".to_string()),
            route_description: Some(format!("本地 ODBC 驱动 ({})", self.driver_label)),
            masked_columns: BTreeMap::new(),
            error_message: None,
        })
    }

    async fn explain(&self, db: &str, sql: &str) -> CoreResult<ExplainResult> {
        validate_explain_sql(sql, &self.engine, self.read_only)?;
        let trimmed = sql.trim();
        let explain_sql = if trimmed
            .to_ascii_uppercase()
            .starts_with("EXPLAIN")
        {
            trimmed.to_string()
        } else {
            format!("EXPLAIN {trimmed}")
        };
        let (tx, mut rx) = mpsc::channel(8);
        let start = Instant::now();
        let _ = self
            .execute_query(
                QueryReq {
                    database: Some(db.to_string()),
                    sql: explain_sql,
                    limit: Some(500),
                    query_id: None,
                    timeout_sec: Some(30),
                },
                tx,
            )
            .await?;
        let mut columns = Vec::new();
        let mut rows = Vec::new();
        while let Some(c) = rx.recv().await {
            if columns.is_empty() {
                columns = c.columns;
            }
            rows.extend(c.rows);
        }
        Ok(ExplainResult {
            success: true,
            columns,
            rows,
            duration_ms: start.elapsed().as_millis() as u64,
            error_message: None,
        })
    }

    fn capabilities(&self) -> CapabilityFlags {
        CapabilityFlags::direct_full(self.read_only)
    }
}

/// Probes a local ODBC configuration (environment + driver presence, or live connection test
/// if a full ODBC connection string / live target is provided).
#[allow(clippy::too_many_arguments)]
pub async fn test_local_odbc_driver(
    registry: &LocalDriverRegistry,
    db_type: &str,
    odbc_driver_name: Option<&str>,
    odbc_connection_string: Option<&str>,
    live_conn_str_override: Option<&str>,
    username: Option<&str>,
    password: Option<&str>,
) -> LocalDriverTestResultDto {
    let start = Instant::now();
    let engine = DbEngineType::from_str_loose(db_type);
    let binding = registry.binding_for(&engine);

    let eff_driver = odbc_driver_name
        .map(str::trim)
        .filter(|s| !s.is_empty())
        .map(ToString::to_string)
        .or_else(|| binding.as_ref().and_then(|b| b.odbc_driver_name.clone()));
    let eff_cs = live_conn_str_override
        .map(str::trim)
        .filter(|s| !s.is_empty())
        .map(ToString::to_string)
        .or_else(|| {
            odbc_connection_string
                .map(str::trim)
                .filter(|s| !s.is_empty())
                .map(ToString::to_string)
        })
        .or_else(|| {
            binding
                .as_ref()
                .and_then(|b| b.odbc_connection_string.clone())
        });

    let env = registry.cached_env();
    if !env.odbc_bridge_available {
        return LocalDriverTestResultDto {
            success: false,
            mode: "odbc".to_string(),
            db_type: engine.as_pacer_db_type().to_string(),
            driver_info: eff_driver,
            server_version: None,
            latency_ms: start.elapsed().as_millis() as u64,
            message: "当前系统缺少可用的本地 ODBC 桥接运行环境（macOS/Linux 请安装 unixODBC 并执行 pip3 install pyodbc）".to_string(),
        };
    }

    // If user entered a concrete connection string (e.g. `Driver=...;Server=...` or `DSN=...`)
    // without unresolved `{host}` placeholders, perform a real live handshake!
    let has_live_cs = eff_cs.as_deref().is_some_and(|cs| {
        let low = cs.to_ascii_lowercase();
        (low.contains("server=")
            || low.contains("host=")
            || low.contains("dsn=")
            || low.contains("dbq=")
            || low.contains("database="))
            && !cs.contains("{host}")
            && !cs.contains("${host}")
    });

    if has_live_cs {
        let cfg = DirectConfig {
            db_type: engine.clone(),
            host: None,
            port: None,
            database: None,
            jdbc_url: String::new(),
            driver_ref: None,
            driver_class: None,
            username: username
                .map(str::trim)
                .filter(|s| !s.is_empty())
                .map(ToString::to_string),
            driver_properties: BTreeMap::new(),
            ssh: None,
            ssl: None,
            read_only: true,
            schema_pattern: None,
            object_filter: None,
            options: None,
            connection_type: Some("default".to_string()),
            auth_type: Some("userPassword".to_string()),
            password_save_mode: Some("never".to_string()),
            socket_path: None,
            has_saved_password: false,
            driver_override_mode: Some("odbc".to_string()),
            external_driver_jar: None,
            external_driver_class: None,
            odbc_driver_name: eff_driver.clone(),
            odbc_connection_string: eff_cs.clone(),
            ssh_jump_hosts: Vec::new(),
            use_ssh_agent: false,
            proxy_url: None,
            cloud_auth_type: None,
            keepalive_secs: None,
            color_tag: None,
        };

        let conn_str = match build_odbc_connection_string(
            &cfg,
            password,
            eff_driver.as_deref(),
            eff_cs.as_deref(),
            None,
        ) {
            Ok(s) => s,
            Err(err) => {
                return LocalDriverTestResultDto {
                    success: false,
                    mode: "odbc".to_string(),
                    db_type: engine.as_pacer_db_type().to_string(),
                    driver_info: eff_driver,
                    server_version: None,
                    latency_ms: start.elapsed().as_millis() as u64,
                    message: err.to_string(),
                };
            }
        };

        let proc = match spawn_odbc_bridge_process() {
            Ok(p) => p,
            Err(err) => {
                return LocalDriverTestResultDto {
                    success: false,
                    mode: "odbc".to_string(),
                    db_type: engine.as_pacer_db_type().to_string(),
                    driver_info: eff_driver,
                    server_version: None,
                    latency_ms: start.elapsed().as_millis() as u64,
                    message: err.to_string(),
                };
            }
        };

        let mut req = Map::new();
        req.insert("connectionString".to_string(), Value::String(conn_str));
        return match proc.call("probe", req, Duration::from_secs(20)).await {
            Ok(data) => {
                let sv = data
                    .get("serverVersion")
                    .and_then(Value::as_str)
                    .filter(|s| !s.trim().is_empty())
                    .map(ToString::to_string);
                let drv = data
                    .get("driver")
                    .and_then(Value::as_str)
                    .filter(|s| !s.trim().is_empty())
                    .map(ToString::to_string)
                    .or(eff_driver);
                LocalDriverTestResultDto {
                    success: true,
                    mode: "odbc".to_string(),
                    db_type: engine.as_pacer_db_type().to_string(),
                    driver_info: drv.clone(),
                    server_version: sv,
                    latency_ms: start.elapsed().as_millis() as u64,
                    message: format!(
                        "本地 ODBC 实库连接测试通过 ({})",
                        drv.as_deref().unwrap_or("ODBC")
                    ),
                }
            }
            Err(err) => LocalDriverTestResultDto {
                success: false,
                mode: "odbc".to_string(),
                db_type: engine.as_pacer_db_type().to_string(),
                driver_info: eff_driver,
                server_version: None,
                latency_ms: start.elapsed().as_millis() as u64,
                message: err.to_string(),
            },
        };
    }

    // Driver & runtime probe (without live database endpoint)
    if let Some(ref drv_name) = eff_driver {
        let installed = env
            .odbc_drivers
            .iter()
            .any(|d| d.name.eq_ignore_ascii_case(drv_name));
        if !installed {
            return LocalDriverTestResultDto {
                success: false,
                mode: "odbc".to_string(),
                db_type: engine.as_pacer_db_type().to_string(),
                driver_info: Some(drv_name.clone()),
                server_version: None,
                latency_ms: start.elapsed().as_millis() as u64,
                message: format!(
                    "系统已安装 ODBC 驱动列表中未找到「{drv_name}」，请确认已安装对应官方 ODBC 驱动"
                ),
            };
        }
    }

    let proc = match spawn_odbc_bridge_process() {
        Ok(p) => p,
        Err(err) => {
            return LocalDriverTestResultDto {
                success: false,
                mode: "odbc".to_string(),
                db_type: engine.as_pacer_db_type().to_string(),
                driver_info: eff_driver,
                server_version: None,
                latency_ms: start.elapsed().as_millis() as u64,
                message: err.to_string(),
            };
        }
    };

    match proc.call("probe", Map::new(), Duration::from_secs(15)).await {
        Ok(_) => {
            let label = eff_driver
                .clone()
                .unwrap_or_else(|| env.odbc_bridge_kind.clone());
            LocalDriverTestResultDto {
                success: true,
                mode: "odbc".to_string(),
                db_type: engine.as_pacer_db_type().to_string(),
                driver_info: Some(format!("{label} ({})", env.odbc_bridge_kind)),
                server_version: None,
                latency_ms: start.elapsed().as_millis() as u64,
                message: format!(
                    "本地 ODBC 桥接引擎探测通过 ({label}，运行通道 {})；如需测试实库连通性请展开填写完整连接串或 DSN",
                    env.odbc_bridge_kind
                ),
            }
        }
        Err(err) => LocalDriverTestResultDto {
            success: false,
            mode: "odbc".to_string(),
            db_type: engine.as_pacer_db_type().to_string(),
            driver_info: eff_driver,
            server_version: None,
            latency_ms: start.elapsed().as_millis() as u64,
            message: err.to_string(),
        },
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    fn sample_cfg(engine: DbEngineType, host: &str, port: u16, db: &str) -> DirectConfig {
        DirectConfig {
            db_type: engine,
            host: Some(host.to_string()),
            port: Some(port),
            database: Some(db.to_string()),
            jdbc_url: String::new(),
            driver_ref: None,
            driver_class: None,
            username: Some("app_user".to_string()),
            driver_properties: BTreeMap::new(),
            ssh: None,
            ssl: None,
            read_only: false,
            schema_pattern: None,
            object_filter: None,
            options: None,
            connection_type: Some("default".to_string()),
            auth_type: Some("userPassword".to_string()),
            password_save_mode: Some("session".to_string()),
            socket_path: None,
            has_saved_password: false,
            driver_override_mode: Some("odbc".to_string()),
            external_driver_jar: None,
            external_driver_class: None,
            odbc_driver_name: None,
            odbc_connection_string: None,
            ssh_jump_hosts: Vec::new(),
            use_ssh_agent: false,
            proxy_url: None,
            cloud_auth_type: None,
            keepalive_secs: None,
            color_tag: None,
        }
    }

    #[test]
    fn test_escape_odbc_value_and_sanitize_connection_string() {
        assert_eq!(escape_odbc_value("simple123").unwrap(), "simple123");
        assert_eq!(
            escape_odbc_value("p;a}s=s").unwrap(),
            "{p;a}}s=s}"
        );
        assert!(escape_odbc_value("bad\nval").is_err());

        let (san, secret) = sanitize_odbc_connection_string(
            "Driver={ODBC Driver 18 for SQL Server};Server=10.0.0.5,1433;Uid=sa;Pwd={P@;ss}}123};Encrypt=yes",
        );
        assert_eq!(secret.as_deref(), Some("P@;ss}123"));
        assert!(!san.contains("P@;ss"));
        assert!(san.contains("Pwd={password}"));

        let (san2, secret2) = sanitize_odbc_connection_string(
            "Driver={PostgreSQL Unicode};Server={host};Uid={username};Pwd={password}",
        );
        assert!(secret2.is_none());
        assert!(san2.contains("Pwd={password}"));
    }

    #[test]
    fn test_build_odbc_connection_string_for_engines_templates_and_ssh() {
        let ss = sample_cfg(DbEngineType::SqlServer, "mssql.internal", 1433, "erp");
        let cs_ss = build_odbc_connection_string(
            &ss,
            Some("P@ss;1}2"),
            Some("ODBC Driver 18 for SQL Server"),
            None,
            None,
        )
        .unwrap();
        assert_eq!(
            cs_ss,
            "Driver={ODBC Driver 18 for SQL Server};Server=mssql.internal,1433;Database=erp;Uid=app_user;Pwd={P@ss;1}}2};"
        );

        let ora = sample_cfg(DbEngineType::Oracle, "ora.internal", 1521, "ORCLPDB1");
        let cs_ora = build_odbc_connection_string(
            &ora,
            Some("tiger"),
            Some("Oracle in instantclient_21_12"),
            None,
            Some(("127.0.0.1", 49123)),
        )
        .unwrap();
        assert!(cs_ora.contains("DBQ=127.0.0.1:49123/ORCLPDB1"));
        assert!(cs_ora.contains("Uid=app_user;Pwd=tiger;"));

        let pg = sample_cfg(DbEngineType::PostgreSql, "pg.internal", 5432, "orders");
        let cs_tpl = build_odbc_connection_string(
            &pg,
            Some("s;ecret"),
            None,
            Some("Driver={PostgreSQL Unicode};Server={host};Port={port};Database={database};Uid={username};Pwd={password};SSLmode=require"),
            Some(("127.0.0.1", 55432)),
        )
        .unwrap();
        assert!(cs_tpl.contains("Server=127.0.0.1;Port=55432"));
        assert!(cs_tpl.contains("Database=orders"));
        assert!(cs_tpl.contains("Pwd={s;ecret}"));
    }

    #[cfg(target_os = "windows")]
    #[tokio::test]
    async fn test_windows_dotnet_odbc_bridge_ndjson_probe_roundtrip() {
        let proc = spawn_odbc_bridge_process().expect("spawn powershell odbc bridge");
        let res = proc
            .call("probe", Map::new(), Duration::from_secs(45))
            .await
            .expect("odbc bridge probe");
        assert_eq!(res.get("ok").and_then(Value::as_bool), Some(true));
        assert_eq!(
            res.get("runtime").and_then(Value::as_str),
            Some("windows-dotnet-odbc")
        );
        drop(proc);
    }
}
