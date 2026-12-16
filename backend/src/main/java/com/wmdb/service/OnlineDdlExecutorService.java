package com.wmdb.service;

import com.wmdb.model.DbInstance;
import com.wmdb.utils.InstanceExecConfig;
import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 大表无锁在线变更执行器（F5：集成 gh-ost 与 pt-online-schema-change）
 * <p>
 * 当 MySQL 实例开启 {@code execParams.onlineDdlTool = GH_OST | PT_OSC} 且语句为 {@code ALTER TABLE} 时，
 * 自动通过零 Shell 注入的 {@link ProcessBuilder} 调用对应在线 DDL 工具完成无锁影子表切换。
 * </p>
 */
@Slf4j
@Service
public class OnlineDdlExecutorService {

    private static final Pattern ALTER_TABLE_PATTERN = Pattern.compile(
            "(?is)^\\s*ALTER\\s+TABLE\\s+(?:[`\"]?([a-zA-Z0-9_]+)[`\"]?\\.)?[`\"]?([a-zA-Z0-9_]+)[`\"]?\\s+(.+?)\\s*;?\\s*$");

    @Value("${wmdb.online-ddl.ghost-bin:gh-ost}")
    private String ghostBin = "gh-ost";

    @Value("${wmdb.online-ddl.pt-osc-bin:pt-online-schema-change}")
    private String ptOscBin = "pt-online-schema-change";

    @Value("${wmdb.online-ddl.max-lag-millis:1500}")
    private int maxLagMillis = 1500;

    @Value("${wmdb.online-ddl.chunk-size:1000}")
    private int chunkSize = 1000;

    public String resolveToolForInstance(DbInstance instance) {
        if (instance == null) return "NONE";
        String dbType = instance.getDbType() != null ? instance.getDbType().trim().toLowerCase(Locale.ROOT) : "";
        if (!"mysql".equals(dbType)) return "NONE";
        InstanceExecConfig cfg = InstanceExecConfig.parse(instance);
        String tool = cfg.getOnlineDdlTool() != null ? cfg.getOnlineDdlTool().trim().toUpperCase(Locale.ROOT) : "NONE";
        if ("GH_OST".equals(tool) || "PT_OSC".equals(tool)) {
            return tool;
        }
        return "NONE";
    }

    public static ParsedAlter parseAlterTable(String sql, String fallbackDb) {
        if (sql == null || sql.isBlank()) return null;
        String clean = SqlQueryService.stripLeadingComments(sql).trim();
        Matcher m = ALTER_TABLE_PATTERN.matcher(clean);
        if (!m.matches()) return null;
        String schema = m.group(1) != null && !m.group(1).isBlank() ? m.group(1).trim() : (fallbackDb != null ? fallbackDb.trim() : "");
        String table = m.group(2).trim();
        String alterSpec = m.group(3).trim();
        if (schema.isEmpty() || table.isEmpty() || alterSpec.isEmpty()) return null;
        return new ParsedAlter(schema, table, alterSpec);
    }

    public List<String> buildCommand(String tool, DbInstance instance, String password,
                                     ParsedAlter parsed, Path defaultsFile) {
        String host = instance.getHost() != null && !instance.getHost().isBlank() ? instance.getHost().trim() : "127.0.0.1";
        int port = instance.getPort() != null && instance.getPort() > 0 ? instance.getPort() : 3306;
        String user = instance.getUsername() != null ? instance.getUsername().trim() : "root";

        if ("GH_OST".equalsIgnoreCase(tool)) {
            List<String> cmd = new ArrayList<>();
            cmd.add(ghostBin);
            cmd.add("--host=" + host);
            cmd.add("--port=" + port);
            cmd.add("--user=" + user);
            if (defaultsFile != null) {
                cmd.add("--conf=" + defaultsFile.toAbsolutePath());
            } else {
                cmd.add("--password=" + (password != null ? password : ""));
            }
            cmd.add("--database=" + parsed.database());
            cmd.add("--table=" + parsed.table());
            cmd.add("--alter=" + parsed.alterSpec());
            cmd.add("--chunk-size=" + chunkSize);
            cmd.add("--max-lag-millis=" + maxLagMillis);
            cmd.add("--allow-on-master");
            cmd.add("--initially-drop-old-table");
            cmd.add("--initially-drop-ghost-table");
            cmd.add("--execute");
            return cmd;
        }

        // pt-online-schema-change
        List<String> cmd = new ArrayList<>();
        cmd.add(ptOscBin);
        if (defaultsFile != null) {
            cmd.add("--defaults-file=" + defaultsFile.toAbsolutePath());
        }
        cmd.add("--alter=" + parsed.alterSpec());
        cmd.add("--chunk-size=" + chunkSize);
        cmd.add("--max-lag=" + Math.max(1, maxLagMillis / 1000));
        cmd.add("--execute");
        cmd.add("h=" + host + ",P=" + port + ",u=" + user + ",D=" + parsed.database() + ",t=" + parsed.table());
        return cmd;
    }

    public OnlineDdlResult executeOnlineAlter(String tool, DbInstance instance, String password,
                                              String dbName, String sql, int timeoutSec,
                                              BooleanSupplier isCancelled) {
        ParsedAlter parsed = parseAlterTable(sql, dbName);
        if (parsed == null) {
            return OnlineDdlResult.builder().applicable(false).build();
        }
        Path credFile = null;
        try {
            // 将密码写入权限受限的临时凭据文件，避免通过命令行参数暴露给 ps aux
            credFile = Files.createTempFile("pacer-ddl-", ".cnf");
            String cnf = "[client]\nuser=" + (instance.getUsername() != null ? instance.getUsername().trim() : "root")
                    + "\npassword=" + (password != null ? password : "") + "\n";
            Files.writeString(credFile, cnf, StandardCharsets.UTF_8);

            List<String> cmd = buildCommand(tool, instance, password, parsed, credFile);
            ProcessBuilder pb = new ProcessBuilder(cmd);
            pb.redirectErrorStream(true);
            Process proc = pb.start();

            StringBuilder output = new StringBuilder();
            Thread reader = new Thread(() -> {
                try (BufferedReader br = new BufferedReader(new InputStreamReader(proc.getInputStream(), StandardCharsets.UTF_8))) {
                    String line;
                    while ((line = br.readLine()) != null) {
                        if (output.length() < 8192) {
                            output.append(line).append('\n');
                        }
                    }
                } catch (Exception ignored) {
                }
            }, "pacer-online-ddl-reader");
            reader.setDaemon(true);
            reader.start();

            long deadline = timeoutSec > 0 ? System.currentTimeMillis() + timeoutSec * 1000L : Long.MAX_VALUE;
            while (proc.isAlive()) {
                if (isCancelled != null && isCancelled.getAsBoolean()) {
                    proc.destroyForcibly();
                    return OnlineDdlResult.builder()
                            .applicable(true).success(false).cancelled(true)
                            .toolUsed(tool)
                            .message("在线无锁 DDL 工具 (" + tool + ") 执行已被实时取消")
                            .outputTail(output.toString())
                            .build();
                }
                if (System.currentTimeMillis() > deadline) {
                    proc.destroyForcibly();
                    return OnlineDdlResult.builder()
                            .applicable(true).success(false)
                            .toolUsed(tool)
                            .message("在线无锁 DDL 工具 (" + tool + ") 执行超过 " + timeoutSec + " 秒超时中断")
                            .outputTail(output.toString())
                            .build();
                }
                proc.waitFor(250, TimeUnit.MILLISECONDS);
            }
            reader.join(2000);
            int exit = proc.exitValue();
            return OnlineDdlResult.builder()
                    .applicable(true)
                    .success(exit == 0)
                    .toolUsed(tool)
                    .message(exit == 0 ? (tool + " 无锁变更完成") : (tool + " 执行失败 (exit=" + exit + "): " + tail(output.toString(), 400)))
                    .outputTail(output.toString())
                    .build();
        } catch (Exception e) {
            return OnlineDdlResult.builder()
                    .applicable(true)
                    .success(false)
                    .toolUsed(tool)
                    .message("无法启动在线无锁变更工具 " + tool + "（请确认运行环境已安装 " + ("GH_OST".equalsIgnoreCase(tool) ? ghostBin : ptOscBin) + "）：" + e.getMessage())
                    .build();
        } finally {
            if (credFile != null) {
                try {
                    Files.deleteIfExists(credFile);
                } catch (Exception ignored) {
                }
            }
        }
    }

    private static String tail(String s, int max) {
        if (s == null) return "";
        String t = s.trim();
        return t.length() <= max ? t : t.substring(t.length() - max);
    }

    public record ParsedAlter(String database, String table, String alterSpec) {
    }

    @Data
    @Builder
    @NoArgsConstructor
    @AllArgsConstructor
    public static class OnlineDdlResult {
        private boolean applicable;
        private boolean success;
        private boolean cancelled;
        private String toolUsed;
        private String message;
        private String outputTail;
    }
}
