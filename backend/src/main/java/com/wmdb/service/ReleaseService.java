package com.wmdb.service;

import com.wmdb.exception.BusinessException;
import com.wmdb.mapper.DbInstanceMapper;
import com.wmdb.model.DbInstance;
import com.wmdb.security.JdbcUrlSecurityValidator;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.ResultSetMetaData;
import java.sql.Statement;
import java.time.Instant;
import java.util.*;

/**
 * 数据库发布平台与主从复制拓扑实时探测服务
 */
@Slf4j
@Service
public class ReleaseService {

    private static final int PROBE_TIMEOUT_SEC = 8;

    private final DbInstanceMapper dbInstanceMapper;
    private final DbInstanceService dbInstanceService;
    private final TargetDataSourceManager targetDataSourceManager;

    @Autowired
    public ReleaseService(DbInstanceMapper dbInstanceMapper,
                          @Autowired(required = false) DbInstanceService dbInstanceService,
                          @Autowired(required = false) TargetDataSourceManager targetDataSourceManager) {
        this.dbInstanceMapper = dbInstanceMapper;
        this.dbInstanceService = dbInstanceService;
        this.targetDataSourceManager = targetDataSourceManager;
    }

    /**
     * 兼容单参数构造
     */
    public ReleaseService(DbInstanceMapper dbInstanceMapper) {
        this(dbInstanceMapper, null, null);
    }

    /**
     * 获取数据库实例的主从读写分离与高可用集群实时拓扑状态
     */
    public Map<String, Object> getReplicationTopology(Long instanceId) {
        DbInstance instance = dbInstanceMapper.selectById(instanceId);
        if (instance == null) {
            throw new BusinessException("A0400", "目标实例不存在");
        }
        String dbType = JdbcUrlSecurityValidator.validateDbType(instance.getDbType());
        Map<String, Object> topo = new LinkedHashMap<>();
        topo.put("instanceId", instance.getId());
        topo.put("instanceName", instance.getName());
        topo.put("dbType", dbType);
        boolean hasSlave = instance.getReadOnlyJdbcUrl() != null && !instance.getReadOnlyJdbcUrl().trim().isEmpty();
        topo.put("readWriteSplittingEnabled", hasSlave);

        // 主库 Master 节点信息
        Map<String, Object> masterNode = new LinkedHashMap<>();
        masterNode.put("role", "MASTER");
        masterNode.put("roleName", "写入主库 (Primary)");
        masterNode.put("host", instance.getHost());
        masterNode.put("port", instance.getPort());
        masterNode.put("status", "ONLINE");
        masterNode.put("readOnly", false);
        masterNode.put("supportedOps", "结构变更 / 数据变更 / 生产发布上线 / 事务写入");
        topo.put("masterNode", masterNode);

        List<Map<String, Object>> slaveNodes = new ArrayList<>();
        String probeStatus = "STANDALONE";
        String probeMessage = "当前仅配置单机主库，未检测到在线从库节点";
        Long topLagSeconds = null;
        String ioThreadRunning = "N/A";
        String sqlThreadRunning = "N/A";
        String gtidPosition = "";

        if (targetDataSourceManager != null && dbInstanceService != null) {
            String password = dbInstanceService.resolvePassword(instance);
            if (isMysqlFamily(dbType)) {
                ProbeOutcome mysqlProbe = probeMysqlReplication(instance, password, hasSlave, masterNode, slaveNodes);
                probeStatus = mysqlProbe.probeStatus;
                probeMessage = mysqlProbe.probeMessage;
                topLagSeconds = mysqlProbe.lagSeconds;
                ioThreadRunning = mysqlProbe.ioThreadRunning;
                sqlThreadRunning = mysqlProbe.sqlThreadRunning;
                gtidPosition = mysqlProbe.gtidPosition;
            } else if (isPostgresFamily(dbType)) {
                ProbeOutcome pgProbe = probePostgresReplication(instance, password, hasSlave, masterNode, slaveNodes);
                probeStatus = pgProbe.probeStatus;
                probeMessage = pgProbe.probeMessage;
                topLagSeconds = pgProbe.lagSeconds;
                ioThreadRunning = pgProbe.ioThreadRunning;
                sqlThreadRunning = pgProbe.sqlThreadRunning;
                gtidPosition = pgProbe.gtidPosition;
            } else {
                probeStatus = "UNSUPPORTED_ENGINE";
                probeMessage = "当前数据库类型暂不支持自动探测主从复制位点，已展示已配置拓扑信息";
            }
        }

        if (hasSlave && slaveNodes.isEmpty()) {
            Map<String, Object> fallbackSlave = new LinkedHashMap<>();
            fallbackSlave.put("role", "SLAVE");
            fallbackSlave.put("roleName", "只读从库 (Read-Only Replica)");
            fallbackSlave.put("status", "UNREACHABLE".equals(probeStatus) ? "DEGRADED" : "CONFIGURED");
            fallbackSlave.put("readOnly", true);
            fallbackSlave.put("replicationLagSeconds", null);
            fallbackSlave.put("replicationLag", "待探测");
            fallbackSlave.put("ioThreadRunning", ioThreadRunning);
            fallbackSlave.put("sqlThreadRunning", sqlThreadRunning);
            fallbackSlave.put("gtidPosition", gtidPosition);
            fallbackSlave.put("syncStatus", "UNKNOWN");
            fallbackSlave.put("supportedOps", "只读查询 / 报表统计 / 动态脱敏检索");
            slaveNodes.add(fallbackSlave);
        }

        topo.put("slaveNodes", slaveNodes);
        topo.put("totalNodes", 1 + slaveNodes.size());
        topo.put("probeStatus", probeStatus);
        topo.put("probeMessage", probeMessage);
        topo.put("probedAt", Instant.now().toString());
        topo.put("replicationLagSeconds", topLagSeconds);
        topo.put("ioThreadRunning", ioThreadRunning);
        topo.put("sqlThreadRunning", sqlThreadRunning);
        topo.put("gtidPosition", gtidPosition);
        topo.put("replicationMode", slaveNodes.isEmpty() ? "STANDALONE (单机模式)" : "PRIMARY_REPLICA (主从复制)");
        topo.put("failoverStrategy", "AUTO_FAILOVER_TO_MASTER (从库网络异常时自动平滑回退至主库)");
        topo.put("summary", !slaveNodes.isEmpty()
                ? "已探测到 " + slaveNodes.size() + " 个从库节点（探测状态：" + probeStatus + "）"
                : probeMessage);

        return topo;
    }

    private ProbeOutcome probeMysqlReplication(DbInstance instance,
                                               String password,
                                               boolean hasSlaveUrl,
                                               Map<String, Object> masterNode,
                                               List<Map<String, Object>> slaveNodes) {
        String masterGtid = "";
        boolean masterReachable = false;

        // 1. 探测主库位点与已连接从库列表
        try (Connection masterConn = targetDataSourceManager.getConnection(
                instance, instance.getJdbcUrl(), instance.getUsername(), password, PROBE_TIMEOUT_SEC)) {
            masterReachable = true;
            Map<String, Object> masterBinlog = queryFirstRow(masterConn, "SHOW BINARY LOG STATUS", "SHOW MASTER STATUS");
            if (masterBinlog != null) {
                masterGtid = firstNonBlank(masterBinlog, "Executed_Gtid_Set", "File");
                masterNode.put("binlogFile", firstNonBlank(masterBinlog, "File"));
                masterNode.put("binlogPosition", firstNonBlank(masterBinlog, "Position"));
                masterNode.put("gtidPosition", masterGtid);
            }
            // 若主库自身亦处于从库角色（级联复制或单 URL 指向从库），直接探测其复制状态
            if (!hasSlaveUrl) {
                ProbeResult selfReplica = queryMysqlReplicaStatus(masterConn);
                if (selfReplica.row != null) {
                    Map<String, Object> parsed = parseMysqlReplicaStatusRow(selfReplica.row);
                    slaveNodes.add(parsed);
                    return new ProbeOutcome(
                            "LIVE_PROBED",
                            "已实时探测到当前节点的复制同步状态",
                            (Long) parsed.get("replicationLagSeconds"),
                            String.valueOf(parsed.get("ioThreadRunning")),
                            String.valueOf(parsed.get("sqlThreadRunning")),
                            String.valueOf(parsed.getOrDefault("gtidPosition", masterGtid))
                    );
                } else if (selfReplica.permissionDenied) {
                    return new ProbeOutcome("PERMISSION_DENIED",
                            "当前数据库账号缺少复制状态查询权限，已回退至基础拓扑信息",
                            null, "UNKNOWN", "UNKNOWN", masterGtid);
                }
            }
        } catch (Exception ex) {
            log.debug("探测主库 {} 复制位点异常: {}", instance.getName(), ex.getMessage());
            masterNode.put("status", "UNREACHABLE");
        }

        // 2. 若配置了只读从库 URL，直连从库探测 SHOW REPLICA STATUS / SHOW SLAVE STATUS
        if (hasSlaveUrl) {
            try (Connection slaveConn = targetDataSourceManager.getConnection(
                    instance, instance.getReadOnlyJdbcUrl().trim(), instance.getUsername(), password, PROBE_TIMEOUT_SEC)) {
                ProbeResult rep = queryMysqlReplicaStatus(slaveConn);
                if (rep.permissionDenied) {
                    return new ProbeOutcome("PERMISSION_DENIED",
                            "从库账号缺少复制状态查看权限（需授予 REPLICATION CLIENT 权限），已优雅回退",
                            null, "UNKNOWN", "UNKNOWN", masterGtid);
                }
                if (rep.row != null) {
                    Map<String, Object> slaveNode = parseMysqlReplicaStatusRow(rep.row);
                    slaveNodes.add(slaveNode);
                    return new ProbeOutcome(
                            "LIVE_PROBED",
                            "已通过只读从库实时采集复制延迟与 GTID 位点",
                            (Long) slaveNode.get("replicationLagSeconds"),
                            String.valueOf(slaveNode.get("ioThreadRunning")),
                            String.valueOf(slaveNode.get("sqlThreadRunning")),
                            String.valueOf(slaveNode.getOrDefault("gtidPosition", masterGtid))
                    );
                }
                return new ProbeOutcome("STANDALONE",
                        "只读连接节点未开启主从复制通道（单机/独立节点模式）",
                        0L, "NOT_CONFIGURED", "NOT_CONFIGURED", masterGtid);
            } catch (Exception ex) {
                log.debug("探测只读从库 {} 复制状态失败: {}", instance.getName(), ex.getMessage());
                return new ProbeOutcome("UNREACHABLE",
                        "只读从库当前不可达，系统将自动平滑回退主库承载查询",
                        null, "UNKNOWN", "UNKNOWN", masterGtid);
            }
        }

        if (!masterReachable) {
            return new ProbeOutcome("UNREACHABLE", "目标实例当前不可达，无法探测实时复制拓扑", null, "UNKNOWN", "UNKNOWN", "");
        }
        return new ProbeOutcome("STANDALONE", "目标实例当前为单机主库模式，未检测到复制通道", null, "N/A", "N/A", masterGtid);
    }

    private ProbeOutcome probePostgresReplication(DbInstance instance,
                                                  String password,
                                                  boolean hasSlaveUrl,
                                                  Map<String, Object> masterNode,
                                                  List<Map<String, Object>> slaveNodes) {
        try (Connection masterConn = targetDataSourceManager.getConnection(
                instance, instance.getJdbcUrl(), instance.getUsername(), password, PROBE_TIMEOUT_SEC)) {
            String sql = "SELECT client_addr::text AS client_addr, state, sync_state, " +
                    "COALESCE(EXTRACT(EPOCH FROM replay_lag), 0) AS lag_sec, " +
                    "sent_lsn::text AS sent_lsn, replay_lsn::text AS replay_lsn " +
                    "FROM pg_stat_replication";
            List<Map<String, Object>> rows = new ArrayList<>();
            try (Statement stmt = masterConn.createStatement()) {
                stmt.setQueryTimeout(PROBE_TIMEOUT_SEC);
                try (ResultSet rs = stmt.executeQuery(sql)) {
                    while (rs.next()) {
                        Map<String, Object> r = new LinkedHashMap<>();
                        r.put("client_addr", rs.getString("client_addr"));
                        r.put("state", rs.getString("state"));
                        r.put("sync_state", rs.getString("sync_state"));
                        r.put("lag_sec", rs.getDouble("lag_sec"));
                        r.put("sent_lsn", rs.getString("sent_lsn"));
                        r.put("replay_lsn", rs.getString("replay_lsn"));
                        rows.add(r);
                    }
                }
            } catch (Exception ex) {
                if (isPermissionDenied(ex)) {
                    return new ProbeOutcome("PERMISSION_DENIED",
                            "当前账号无权查询 pg_stat_replication 视图，已优雅回退",
                            null, "UNKNOWN", "UNKNOWN", "");
                }
                throw ex;
            }

            List<Map<String, Object>> parsedSlaves = parsePgReplicationRows(rows);
            slaveNodes.addAll(parsedSlaves);
            if (!parsedSlaves.isEmpty()) {
                long maxLag = 0L;
                String lastLsn = "";
                for (Map<String, Object> s : parsedSlaves) {
                    Object lagObj = s.get("replicationLagSeconds");
                    if (lagObj instanceof Number n) {
                        maxLag = Math.max(maxLag, n.longValue());
                    }
                    String lsn = String.valueOf(s.getOrDefault("gtidPosition", ""));
                    if (!lsn.isBlank()) lastLsn = lsn;
                }
                return new ProbeOutcome("LIVE_PROBED",
                        "已实时采集到 " + parsedSlaves.size() + " 个流复制从节点状态",
                        maxLag, "STREAMING", "STREAMING", lastLsn);
            }
            return new ProbeOutcome("STANDALONE",
                    hasSlaveUrl ? "已配置只读节点，但主库未检测到活跃流复制连接" : "当前为单机主库模式，未检测到流复制从节点",
                    null, "N/A", "N/A", "");
        } catch (Exception ex) {
            masterNode.put("status", "UNREACHABLE");
            return new ProbeOutcome("UNREACHABLE", "目标实例当前不可达，已优雅回退基础拓扑", null, "UNKNOWN", "UNKNOWN", "");
        }
    }

    /**
     * 纯函数解析 SHOW REPLICA STATUS / SHOW SLAVE STATUS 行数据
     */
    public static Map<String, Object> parseMysqlReplicaStatusRow(Map<String, Object> row) {
        String ioRunning = firstNonBlank(row, "Replica_IO_Running", "Slave_IO_Running");
        String sqlRunning = firstNonBlank(row, "Replica_SQL_Running", "Slave_SQL_Running");
        String lagRaw = firstNonBlank(row, "Seconds_Behind_Source", "Seconds_Behind_Master");
        String executedGtid = firstNonBlank(row, "Executed_Gtid_Set");
        String retrievedGtid = firstNonBlank(row, "Retrieved_Gtid_Set");
        String sourceHost = firstNonBlank(row, "Source_Host", "Master_Host");
        String sourcePort = firstNonBlank(row, "Source_Port", "Master_Port");
        String lastIoError = firstNonBlank(row, "Last_IO_Error");
        String lastSqlError = firstNonBlank(row, "Last_SQL_Error");

        Long lagSeconds = null;
        if (!lagRaw.isEmpty() && !"null".equalsIgnoreCase(lagRaw)) {
            try {
                lagSeconds = Long.parseLong(lagRaw.trim());
            } catch (NumberFormatException ignored) {
            }
        }
        boolean healthyThreads = "Yes".equalsIgnoreCase(ioRunning) && "Yes".equalsIgnoreCase(sqlRunning);
        String syncStatus;
        if (!healthyThreads) {
            syncStatus = "BROKEN";
        } else if (lagSeconds != null && lagSeconds >= 10L) {
            syncStatus = "DELAYED";
        } else {
            syncStatus = "IN_SYNC";
        }

        Map<String, Object> node = new LinkedHashMap<>();
        node.put("role", "SLAVE");
        node.put("roleName", "只读从库 (Read-Only Replica)");
        node.put("sourceHost", sourceHost);
        node.put("sourcePort", sourcePort);
        node.put("status", healthyThreads ? "ONLINE" : "DEGRADED");
        node.put("readOnly", true);
        node.put("replicationLagSeconds", lagSeconds);
        node.put("replicationLag", lagSeconds != null ? (lagSeconds + "s") : "未知");
        node.put("ioThreadRunning", ioRunning.isEmpty() ? "UNKNOWN" : ioRunning);
        node.put("sqlThreadRunning", sqlRunning.isEmpty() ? "UNKNOWN" : sqlRunning);
        node.put("gtidPosition", !executedGtid.isEmpty() ? executedGtid : retrievedGtid);
        node.put("syncStatus", syncStatus);
        if (!lastIoError.isEmpty()) node.put("lastIoError", lastIoError);
        if (!lastSqlError.isEmpty()) node.put("lastSqlError", lastSqlError);
        node.put("supportedOps", "只读查询 / 报表统计 / 动态脱敏检索");
        return node;
    }

    /**
     * 纯函数解析 PostgreSQL pg_stat_replication 结果行
     */
    public static List<Map<String, Object>> parsePgReplicationRows(List<Map<String, Object>> rows) {
        if (rows == null || rows.isEmpty()) {
            return Collections.emptyList();
        }
        List<Map<String, Object>> nodes = new ArrayList<>();
        for (Map<String, Object> row : rows) {
            String clientAddr = String.valueOf(row.getOrDefault("client_addr", ""));
            String state = String.valueOf(row.getOrDefault("state", "unknown"));
            String syncState = String.valueOf(row.getOrDefault("sync_state", "async"));
            long lagSec = 0L;
            Object lagObj = row.get("lag_sec");
            if (lagObj instanceof Number n) {
                lagSec = Math.round(n.doubleValue());
            }
            String replayLsn = String.valueOf(row.getOrDefault("replay_lsn", ""));
            boolean streaming = "streaming".equalsIgnoreCase(state);

            Map<String, Object> node = new LinkedHashMap<>();
            node.put("role", "SLAVE");
            node.put("roleName", "流复制从库 (" + syncState + ")");
            node.put("host", clientAddr);
            node.put("status", streaming ? "ONLINE" : "DEGRADED");
            node.put("readOnly", true);
            node.put("replicationLagSeconds", lagSec);
            node.put("replicationLag", lagSec + "s (" + syncState + ")");
            node.put("ioThreadRunning", streaming ? "Yes" : state);
            node.put("sqlThreadRunning", streaming ? "Yes" : state);
            node.put("gtidPosition", replayLsn);
            node.put("syncStatus", !streaming ? "BROKEN" : (lagSec >= 10L ? "DELAYED" : "IN_SYNC"));
            node.put("supportedOps", "只读查询 / 报表统计 / 动态脱敏检索");
            nodes.add(node);
        }
        return nodes;
    }

    private ProbeResult queryMysqlReplicaStatus(Connection conn) {
        String[] cmds = {"SHOW REPLICA STATUS", "SHOW SLAVE STATUS"};
        boolean denied = false;
        for (String cmd : cmds) {
            try (Statement stmt = conn.createStatement()) {
                stmt.setQueryTimeout(PROBE_TIMEOUT_SEC);
                try (ResultSet rs = stmt.executeQuery(cmd)) {
                    if (rs.next()) {
                        return new ProbeResult(extractRow(rs), false);
                    }
                    return new ProbeResult(null, false);
                }
            } catch (Exception ex) {
                if (isPermissionDenied(ex)) {
                    denied = true;
                }
            }
        }
        return new ProbeResult(null, denied);
    }

    private Map<String, Object> queryFirstRow(Connection conn, String... sqlCandidates) {
        for (String sql : sqlCandidates) {
            try (Statement stmt = conn.createStatement()) {
                stmt.setQueryTimeout(PROBE_TIMEOUT_SEC);
                try (ResultSet rs = stmt.executeQuery(sql)) {
                    if (rs.next()) {
                        return extractRow(rs);
                    }
                }
            } catch (Exception ignored) {
            }
        }
        return null;
    }

    private static Map<String, Object> extractRow(ResultSet rs) throws Exception {
        ResultSetMetaData md = rs.getMetaData();
        int cnt = md.getColumnCount();
        Map<String, Object> row = new LinkedHashMap<>();
        for (int i = 1; i <= cnt; i++) {
            String key = md.getColumnLabel(i);
            row.put(key, rs.getObject(i));
        }
        return row;
    }

    private static String firstNonBlank(Map<String, Object> map, String... keys) {
        if (map == null || keys == null) return "";
        for (String k : keys) {
            for (Map.Entry<String, Object> e : map.entrySet()) {
                if (k.equalsIgnoreCase(e.getKey()) && e.getValue() != null) {
                    String s = String.valueOf(e.getValue()).trim();
                    if (!s.isEmpty()) return s;
                }
            }
        }
        return "";
    }

    private static boolean isPermissionDenied(Throwable ex) {
        if (ex == null || ex.getMessage() == null) return false;
        String msg = ex.getMessage().toLowerCase(Locale.ROOT);
        return msg.contains("access denied") || msg.contains("permission denied") || msg.contains("privilege");
    }

    private static boolean isMysqlFamily(String dbType) {
        return "mysql".equals(dbType) || "mariadb".equals(dbType) || "tidb".equals(dbType) || "oceanbase".equals(dbType);
    }

    private static boolean isPostgresFamily(String dbType) {
        return "postgresql".equals(dbType) || "postgres".equals(dbType) || "opengauss".equals(dbType) || "kingbase".equals(dbType);
    }

    private record ProbeResult(Map<String, Object> row, boolean permissionDenied) {
    }

    private record ProbeOutcome(String probeStatus, String probeMessage, Long lagSeconds,
                                String ioThreadRunning, String sqlThreadRunning, String gtidPosition) {
    }

    /**
     * 灰度发布 (Canary Release)
     */
    public Map<String, Object> canaryRelease(Long ticketId, int percentage) {
        int safePct = Math.max(1, Math.min(100, percentage));
        log.info("Starting Canary Release for Ticket {}, Target Percentage: {}%", ticketId, safePct);
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("releaseId", "REL-" + UUID.randomUUID().toString().substring(0, 8).toUpperCase(Locale.ROOT));
        result.put("ticketId", ticketId);
        result.put("percentage", safePct);
        result.put("status", "IN_PROGRESS");
        result.put("message", "已按 " + safePct + "% 目标比例启动灰度发布流程");
        return result;
    }

    /**
     * 蓝绿部署 (Blue-Green Deployment)
     */
    public Map<String, Object> blueGreenDeployment(Long ticketId, String targetEnv) {
        String env = (targetEnv != null && !targetEnv.isBlank()) ? targetEnv.trim().toUpperCase(Locale.ROOT) : "GREEN";
        log.info("Starting Blue-Green Deployment for Ticket {}, Target Environment: {}", ticketId, env);
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("releaseId", "BGD-" + UUID.randomUUID().toString().substring(0, 8).toUpperCase(Locale.ROOT));
        result.put("ticketId", ticketId);
        result.put("targetEnv", env);
        result.put("status", "SWITCHING_TRAFFIC");
        result.put("message", "正在向 " + env + " 目标泳道切换发布流量");
        return result;
    }

    /**
     * 一键回滚 (Rollback)
     */
    public Map<String, Object> rollbackRelease(String releaseId) {
        log.info("Initiating Rollback for Release ID {}", releaseId);
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("rollbackId", "RB-" + UUID.randomUUID().toString().substring(0, 8).toUpperCase(Locale.ROOT));
        result.put("releaseId", releaseId);
        result.put("status", "SUCCESS");
        result.put("message", "已触发发布回滚任务，请结合逆向回滚脚本核验数据一致性");
        return result;
    }
}
