import java.io.BufferedReader;
import java.io.File;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.PrintStream;
import java.io.Reader;
import java.math.BigDecimal;
import java.math.BigInteger;
import java.net.URL;
import java.net.URLClassLoader;
import java.nio.charset.StandardCharsets;
import java.sql.Blob;
import java.sql.Clob;
import java.sql.Connection;
import java.sql.DatabaseMetaData;
import java.sql.Driver;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.ResultSetMetaData;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Properties;
import java.util.ServiceLoader;
import java.util.Set;
import java.util.TreeMap;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.jar.JarEntry;
import java.util.jar.JarFile;

/**
 * Local JDBC bridge worker speaking newline-delimited JSON (NDJSON) over stdin/stdout.
 * Zero external dependencies, zero listening sockets, exits cleanly on stdin EOF.
 */
public final class PacerJdbcBridge {

    private static final long JS_MAX_SAFE_INT = 9007199254740991L;
    private static final int CHUNK_SIZE = 500;
    private static final int MAX_CLOB_CHARS = 4096;
    private static final int MAX_BLOB_PREVIEW_BYTES = 64;

    private final PrintStream out;
    private final Object outLock = new Object();
    private final ExecutorService worker = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "pacer-jdbc-worker");
        t.setDaemon(true);
        return t;
    });
    private final ConcurrentHashMap<String, Statement> activeStatements = new ConcurrentHashMap<>();

    private URLClassLoader driverClassLoader;
    private Connection connection;
    private String dbType = "";
    private String productName = "";
    private String productVersion = "";
    private String driverName = "";
    private String driverVersion = "";
    private int driverMajorVersion = 0;
    private int driverMinorVersion = 0;

    private PacerJdbcBridge(PrintStream out) {
        this.out = out;
    }

    public static void main(String[] args) throws Exception {
        PrintStream utf8Out = new PrintStream(System.out, true, "UTF-8");
        PacerJdbcBridge bridge = new PacerJdbcBridge(utf8Out);
        bridge.runLoop();
    }

    private void runLoop() throws Exception {
        BufferedReader reader = new BufferedReader(new InputStreamReader(System.in, StandardCharsets.UTF_8));
        String line;
        while ((line = reader.readLine()) != null) {
            String trimmed = line.trim();
            if (trimmed.isEmpty()) {
                continue;
            }
            Map<String, Object> req;
            try {
                Object parsed = Json.parse(trimmed);
                if (!(parsed instanceof Map)) {
                    sendError("", "invalid request payload: expected JSON object");
                    continue;
                }
                req = castMap(parsed);
            } catch (Exception e) {
                sendError("", "JSON parse error: " + e.getMessage());
                continue;
            }

            String reqId = str(req.get("id"), "");
            String op = str(req.get("op"), "");

            if ("cancel".equals(op)) {
                handleCancelImmediate(reqId, req);
                continue;
            }
            if ("close".equals(op)) {
                handleCloseImmediate(reqId);
                return;
            }

            final Map<String, Object> taskReq = req;
            worker.submit(() -> dispatchWorkerOp(reqId, op, taskReq));
        }
        cleanupResources();
        worker.shutdownNow();
    }

    private void handleCancelImmediate(String reqId, Map<String, Object> req) {
        String targetQueryId = str(req.get("queryId"), "");
        Statement stmt = targetQueryId.isEmpty() ? null : activeStatements.get(targetQueryId);
        boolean cancelled = false;
        if (stmt != null) {
            cancelled = true;
            Thread cancelThread = new Thread(() -> {
                try {
                    stmt.cancel();
                } catch (Throwable ignored) {
                }
            }, "pacer-jdbc-cancel");
            cancelThread.setDaemon(true);
            cancelThread.start();
        }
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("cancelled", cancelled);
        sendResult(reqId, data);
    }

    private void handleCloseImmediate(String reqId) {
        for (Statement stmt : activeStatements.values()) {
            try {
                stmt.cancel();
            } catch (Throwable ignored) {
            }
        }
        activeStatements.clear();
        cleanupResources();
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("closed", true);
        sendResult(reqId, data);
        worker.shutdownNow();
    }

    private void cleanupResources() {
        if (connection != null) {
            try {
                connection.close();
            } catch (Throwable ignored) {
            }
            connection = null;
        }
        if (driverClassLoader != null) {
            try {
                driverClassLoader.close();
            } catch (Throwable ignored) {
            }
            driverClassLoader = null;
        }
    }

    private void dispatchWorkerOp(String reqId, String op, Map<String, Object> req) {
        try {
            switch (op) {
                case "probe_driver":
                    sendResult(reqId, handleProbeDriver(req));
                    break;
                case "connect":
                    sendResult(reqId, handleConnect(req));
                    break;
                case "ping":
                    sendResult(reqId, handlePing());
                    break;
                case "list_databases":
                    sendResult(reqId, handleListDatabases());
                    break;
                case "list_tables":
                    sendResult(reqId, handleListTables(str(req.get("db"), "")));
                    break;
                case "list_columns":
                    sendResult(reqId, handleListColumns(str(req.get("db"), ""), str(req.get("table"), "")));
                    break;
                case "list_indexes":
                    sendResult(reqId, handleListIndexes(str(req.get("db"), ""), str(req.get("table"), "")));
                    break;
                case "get_table_ddl":
                    sendResult(reqId, handleGetTableDdl(str(req.get("db"), ""), str(req.get("table"), "")));
                    break;
                case "query":
                    handleQuery(reqId, req);
                    break;
                case "explain":
                    sendResult(reqId, handleExplain(req));
                    break;
                default:
                    sendError(reqId, "unknown bridge operation: " + op);
                    break;
            }
        } catch (Throwable t) {
            sendError(reqId, formatThrowable(t));
        }
    }

    private LoadedDriver loadDriverFromRequest(Map<String, Object> req, String jdbcUrl) throws Exception {
        String primaryJarPath = str(req.get("primaryJar"), "");
        if (primaryJarPath.isEmpty()) {
            throw new IllegalArgumentException("missing primaryJar path");
        }
        File primaryFile = new File(primaryJarPath);
        if (!primaryFile.isFile()) {
            throw new IllegalArgumentException("driver jar not found: " + primaryJarPath);
        }

        List<URL> urls = new ArrayList<>();
        urls.add(primaryFile.toURI().toURL());
        Object auxObj = req.get("auxiliaryJars");
        if (auxObj instanceof List) {
            for (Object item : (List<?>) auxObj) {
                if (item instanceof String) {
                    File f = new File((String) item);
                    if (f.isFile() && !f.getCanonicalPath().equals(primaryFile.getCanonicalPath())) {
                        urls.add(f.toURI().toURL());
                    }
                }
            }
        }

        URLClassLoader loader = new URLClassLoader(urls.toArray(new URL[0]), ClassLoader.getSystemClassLoader());
        String explicitClass = str(req.get("driverClass"), "").trim();
        try {
            Driver driver = instantiateDriver(loader, primaryFile, explicitClass, jdbcUrl);
            return new LoadedDriver(loader, driver);
        } catch (Throwable t) {
            try {
                loader.close();
            } catch (Throwable ignored) {
            }
            throw t;
        }
    }

    private Driver instantiateDriver(
            URLClassLoader loader,
            File primaryJar,
            String explicitClass,
            String jdbcUrl
    ) throws Exception {
        if (!explicitClass.isEmpty()) {
            Class<?> cls = Class.forName(explicitClass, true, loader);
            Object inst = cls.getDeclaredConstructor().newInstance();
            if (!(inst instanceof Driver)) {
                throw new IllegalArgumentException("class " + explicitClass + " does not implement java.sql.Driver");
            }
            return (Driver) inst;
        }

        // 1. Prefer META-INF/services/java.sql.Driver declared inside the primary target JAR.
        List<String> primaryClasses = readSpiDriverClassesFromJar(primaryJar);
        Driver fallback = null;
        for (String clsName : primaryClasses) {
            try {
                Class<?> cls = Class.forName(clsName, true, loader);
                Object inst = cls.getDeclaredConstructor().newInstance();
                if (inst instanceof Driver) {
                    Driver d = (Driver) inst;
                    if (fallback == null) {
                        fallback = d;
                    }
                    if (jdbcUrl == null || jdbcUrl.isEmpty() || safeAcceptsUrl(d, jdbcUrl)) {
                        return d;
                    }
                }
            } catch (Throwable ignored) {
            }
        }
        if (fallback != null) {
            return fallback;
        }

        // 2. Fallback to ServiceLoader across the full URLClassLoader.
        ServiceLoader<Driver> sl = ServiceLoader.load(Driver.class, loader);
        for (Driver d : sl) {
            if (fallback == null) {
                fallback = d;
            }
            if (jdbcUrl == null || jdbcUrl.isEmpty() || safeAcceptsUrl(d, jdbcUrl)) {
                return d;
            }
        }
        if (fallback != null) {
            return fallback;
        }

        throw new IllegalStateException("未在驱动包 " + primaryJar.getName() + " 中找到有效的 java.sql.Driver 实现类，请手动指定驱动类名");
    }

    private static boolean safeAcceptsUrl(Driver driver, String jdbcUrl) {
        try {
            return driver.acceptsURL(jdbcUrl);
        } catch (Throwable ignored) {
            return false;
        }
    }

    private static List<String> readSpiDriverClassesFromJar(File jarFile) {
        List<String> classes = new ArrayList<>();
        try (JarFile jf = new JarFile(jarFile)) {
            JarEntry entry = jf.getJarEntry("META-INF/services/java.sql.Driver");
            if (entry == null) {
                return classes;
            }
            try (InputStream is = jf.getInputStream(entry);
                 BufferedReader br = new BufferedReader(new InputStreamReader(is, StandardCharsets.UTF_8))) {
                String line;
                while ((line = br.readLine()) != null) {
                    int hash = line.indexOf('#');
                    if (hash >= 0) {
                        line = line.substring(0, hash);
                    }
                    String trimmed = line.trim();
                    if (!trimmed.isEmpty() && !classes.contains(trimmed)) {
                        classes.add(trimmed);
                    }
                }
            }
        } catch (Throwable ignored) {
        }
        return classes;
    }

    private Map<String, Object> handleProbeDriver(Map<String, Object> req) throws Exception {
        String jdbcUrl = str(req.get("jdbcUrl"), "");
        LoadedDriver loaded = loadDriverFromRequest(req, jdbcUrl);
        try {
            Driver d = loaded.driver;
            Map<String, Object> res = new LinkedHashMap<>();
            res.put("driverClass", d.getClass().getName());
            res.put("majorVersion", d.getMajorVersion());
            res.put("minorVersion", d.getMinorVersion());
            res.put("jdbcCompliant", d.jdbcCompliant());
            res.put("acceptsUrl", !jdbcUrl.isEmpty() && safeAcceptsUrl(d, jdbcUrl));
            return res;
        } finally {
            try {
                loaded.loader.close();
            } catch (Throwable ignored) {
            }
        }
    }

    private Map<String, Object> handleConnect(Map<String, Object> req) throws Exception {
        cleanupResources();
        this.dbType = str(req.get("dbType"), "").toLowerCase(Locale.ROOT);
        String jdbcUrl = str(req.get("jdbcUrl"), "");
        if (jdbcUrl.isEmpty()) {
            throw new IllegalArgumentException("JDBC URL 不能为空");
        }

        LoadedDriver loaded = loadDriverFromRequest(req, jdbcUrl);
        this.driverClassLoader = loaded.loader;
        Driver driver = loaded.driver;

        Properties props = new Properties();
        String username = str(req.get("username"), "");
        String password = str(req.get("password"), "");
        if (!username.isEmpty()) {
            props.setProperty("user", username);
        }
        if (req.get("password") != null) {
            props.setProperty("password", password);
        }
        Object extraProps = req.get("properties");
        if (extraProps instanceof Map) {
            for (Map.Entry<String, Object> entry : castMap(extraProps).entrySet()) {
                if (entry.getKey() != null && entry.getValue() != null) {
                    props.setProperty(entry.getKey(), String.valueOf(entry.getValue()));
                }
            }
        }

        ClassLoader prevCtx = Thread.currentThread().getContextClassLoader();
        Connection conn;
        try {
            Thread.currentThread().setContextClassLoader(this.driverClassLoader);
            conn = driver.connect(jdbcUrl, props);
        } finally {
            Thread.currentThread().setContextClassLoader(prevCtx);
        }

        if (conn == null) {
            throw new SQLException("驱动 " + driver.getClass().getName() + " 不接受当前 JDBC URL，请检查 URL 格式与驱动类型是否匹配");
        }
        this.connection = conn;

        this.driverMajorVersion = driver.getMajorVersion();
        this.driverMinorVersion = driver.getMinorVersion();
        this.driverName = driver.getClass().getName();
        this.driverVersion = this.driverMajorVersion + "." + this.driverMinorVersion;

        try {
            DatabaseMetaData meta = conn.getMetaData();
            if (meta != null) {
                this.productName = safeMeta(() -> meta.getDatabaseProductName(), "");
                this.productVersion = safeMeta(() -> meta.getDatabaseProductVersion(), "");
                String dn = safeMeta(() -> meta.getDriverName(), "");
                if (!dn.isEmpty()) {
                    this.driverName = dn;
                }
                String dv = safeMeta(() -> meta.getDriverVersion(), "");
                if (!dv.isEmpty()) {
                    this.driverVersion = dv;
                }
                try {
                    this.driverMajorVersion = meta.getDriverMajorVersion();
                    this.driverMinorVersion = meta.getDriverMinorVersion();
                } catch (Throwable ignored) {
                }
            }
        } catch (Throwable ignored) {
        }

        Object initObj = req.get("initStatements");
        if (initObj instanceof List) {
            for (Object item : (List<?>) initObj) {
                String sql = item == null ? "" : String.valueOf(item).trim();
                if (!sql.isEmpty()) {
                    try (Statement st = conn.createStatement()) {
                        st.execute(sql);
                    }
                }
            }
        }

        Map<String, Object> res = new LinkedHashMap<>();
        res.put("productName", this.productName);
        res.put("productVersion", this.productVersion);
        res.put("driverName", this.driverName);
        res.put("driverVersion", this.driverVersion);
        res.put("driverMajorVersion", this.driverMajorVersion);
        res.put("driverMinorVersion", this.driverMinorVersion);
        res.put("driverClass", driver.getClass().getName());
        return res;
    }

    private Connection requireConnection() throws SQLException {
        if (this.connection == null || this.connection.isClosed()) {
            throw new SQLException("JDBC connection is not open");
        }
        return this.connection;
    }

    private Map<String, Object> handlePing() throws Exception {
        Connection conn = requireConnection();
        boolean valid = false;
        try {
            valid = conn.isValid(5);
        } catch (Throwable ignored) {
            valid = false;
        }
        if (!valid) {
            String probeSql = ("oracle".equals(dbType) || "dameng".equals(dbType))
                    ? "SELECT 1 FROM DUAL"
                    : "SELECT 1";
            try (Statement st = conn.createStatement(); ResultSet rs = st.executeQuery(probeSql)) {
                valid = rs != null;
            }
        }
        if (!valid) {
            throw new SQLException("连接探活失败：数据库连接不可用");
        }
        String sv = this.productName.isEmpty()
                ? this.productVersion
                : (this.productVersion.isEmpty() ? this.productName : (this.productName + " " + this.productVersion));
        Map<String, Object> res = new LinkedHashMap<>();
        res.put("ok", true);
        res.put("serverVersion", sv);
        res.put("driverName", this.driverName);
        res.put("driverVersion", this.driverVersion);
        res.put("driverMajorVersion", this.driverMajorVersion);
        res.put("driverMinorVersion", this.driverMinorVersion);
        return res;
    }

    private boolean isSchemaBasedEngine() {
        return "oracle".equals(dbType)
                || "dameng".equals(dbType)
                || "postgresql".equals(dbType)
                || "opengauss".equals(dbType)
                || "kingbase".equals(dbType);
    }

    private boolean isSystemDatabase(String name) {
        String low = name.toLowerCase(Locale.ROOT);
        if ("oracle".equals(dbType) || "dameng".equals(dbType)) {
            return Arrays.asList(
                    "sys", "system", "sysaux", "ctxsys", "mdsys", "xdb", "wmsys",
                    "outln", "dbsnmp", "ordsys", "orddata", "olapsys", "anonymous",
                    "appqossys", "augsys", "gsmadmin_internal", "oJVMSYS".toLowerCase(Locale.ROOT),
                    "syssso", "sysauditor", "ctisys", "sysdba_internal"
            ).contains(low);
        }
        if ("postgresql".equals(dbType) || "opengauss".equals(dbType) || "kingbase".equals(dbType)) {
            return "pg_catalog".equals(low) || "information_schema".equals(low)
                    || "pg_toast".equals(low) || low.startsWith("pg_temp")
                    || "template0".equals(low) || "template1".equals(low);
        }
        if ("sqlserver".equals(dbType)) {
            return Arrays.asList("master", "tempdb", "model", "msdb").contains(low);
        }
        return Arrays.asList("information_schema", "performance_schema", "mysql", "sys", "system")
                .contains(low);
    }

    private List<Map<String, Object>> handleListDatabases() throws Exception {
        Connection conn = requireConnection();
        DatabaseMetaData meta = conn.getMetaData();
        List<String> names = new ArrayList<>();
        Set<String> seen = new HashSet<>();

        if ("oracle".equals(dbType) || "dameng".equals(dbType)) {
            try (ResultSet rs = meta.getSchemas()) {
                while (rs.next()) {
                    String n = rs.getString(1);
                    if (n != null && !n.trim().isEmpty() && seen.add(n.trim())) {
                        names.add(n.trim());
                    }
                }
            } catch (Throwable ignored) {
            }
            if (names.isEmpty()) {
                try (Statement st = conn.createStatement();
                     ResultSet rs = st.executeQuery("SELECT USERNAME FROM ALL_USERS ORDER BY USERNAME")) {
                    while (rs.next()) {
                        String n = rs.getString(1);
                        if (n != null && !n.trim().isEmpty() && seen.add(n.trim())) {
                            names.add(n.trim());
                        }
                    }
                } catch (Throwable ignored) {
                }
            }
        } else if ("postgresql".equals(dbType) || "opengauss".equals(dbType) || "kingbase".equals(dbType)) {
            try (ResultSet rs = meta.getSchemas()) {
                while (rs.next()) {
                    String n = rs.getString(1);
                    if (n != null && !n.trim().isEmpty() && seen.add(n.trim())) {
                        names.add(n.trim());
                    }
                }
            } catch (Throwable ignored) {
            }
        } else {
            try (ResultSet rs = meta.getCatalogs()) {
                while (rs.next()) {
                    String n = rs.getString(1);
                    if (n != null && !n.trim().isEmpty() && seen.add(n.trim())) {
                        names.add(n.trim());
                    }
                }
            } catch (Throwable ignored) {
            }
            if (names.isEmpty()) {
                try (ResultSet rs = meta.getSchemas()) {
                    while (rs.next()) {
                        String n = rs.getString(1);
                        if (n != null && !n.trim().isEmpty() && seen.add(n.trim())) {
                            names.add(n.trim());
                        }
                    }
                } catch (Throwable ignored) {
                }
            }
        }

        if (names.isEmpty()) {
            String fallback = safeMeta(conn::getCatalog, "");
            if (fallback.isEmpty()) {
                fallback = safeMeta(conn::getSchema, "");
            }
            if (fallback.isEmpty()) {
                fallback = "default";
            }
            names.add(fallback);
        }

        List<Map<String, Object>> out = new ArrayList<>();
        for (String name : names) {
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("name", name);
            item.put("isSystem", isSystemDatabase(name));
            out.add(item);
        }
        return out;
    }

    private List<Map<String, Object>> handleListTables(String db) throws Exception {
        Connection conn = requireConnection();
        DatabaseMetaData meta = conn.getMetaData();
        String[] types = new String[]{"TABLE", "VIEW", "MATERIALIZED VIEW"};
        List<Map<String, Object>> out = new ArrayList<>();

        if (isSchemaBasedEngine()) {
            collectTables(meta, null, db.isEmpty() ? null : db, types, out);
            if (out.isEmpty() && !db.isEmpty()) {
                collectTables(meta, null, db.toUpperCase(Locale.ROOT), types, out);
            }
            if (out.isEmpty() && !db.isEmpty()) {
                collectTables(meta, db, null, types, out);
            }
        } else {
            collectTables(meta, db.isEmpty() ? null : db, null, types, out);
            if (out.isEmpty() && !db.isEmpty()) {
                collectTables(meta, null, db, types, out);
            }
        }
        return out;
    }

    private static void collectTables(
            DatabaseMetaData meta,
            String catalog,
            String schemaPattern,
            String[] types,
            List<Map<String, Object>> out
    ) {
        Set<String> seen = new HashSet<>();
        try (ResultSet rs = meta.getTables(catalog, schemaPattern, "%", types)) {
            while (rs.next()) {
                String name = safeGetString(rs, "TABLE_NAME");
                if (name == null || name.isEmpty() || !seen.add(name)) {
                    continue;
                }
                Map<String, Object> row = new LinkedHashMap<>();
                row.put("name", name);
                row.put("tableType", safeGetString(rs, "TABLE_TYPE"));
                row.put("comment", safeGetString(rs, "REMARKS"));
                out.add(row);
            }
        } catch (Throwable ignored) {
        }
    }

    private List<Map<String, Object>> handleListColumns(String db, String table) throws Exception {
        Connection conn = requireConnection();
        DatabaseMetaData meta = conn.getMetaData();
        String catalog = isSchemaBasedEngine() ? null : (db.isEmpty() ? null : db);
        String schema = isSchemaBasedEngine() ? (db.isEmpty() ? null : db) : null;

        Set<String> pks = collectPrimaryKeys(meta, catalog, schema, table);
        List<Map<String, Object>> cols = collectColumns(meta, catalog, schema, table, pks);
        if (cols.isEmpty() && !db.isEmpty()) {
            // Fallback swap catalog/schema
            Set<String> pks2 = collectPrimaryKeys(meta, schema, catalog, table);
            cols = collectColumns(meta, schema, catalog, table, pks2);
        }
        return cols;
    }

    private static Set<String> collectPrimaryKeys(
            DatabaseMetaData meta,
            String catalog,
            String schema,
            String table
    ) {
        Set<String> pks = new HashSet<>();
        try (ResultSet rs = meta.getPrimaryKeys(catalog, schema, table)) {
            while (rs.next()) {
                String col = safeGetString(rs, "COLUMN_NAME");
                if (col != null && !col.isEmpty()) {
                    pks.add(col);
                }
            }
        } catch (Throwable ignored) {
        }
        return pks;
    }

    private static List<Map<String, Object>> collectColumns(
            DatabaseMetaData meta,
            String catalog,
            String schema,
            String table,
            Set<String> pks
    ) {
        List<Map<String, Object>> out = new ArrayList<>();
        try (ResultSet rs = meta.getColumns(catalog, schema, table, "%")) {
            while (rs.next()) {
                String name = safeGetString(rs, "COLUMN_NAME");
                if (name == null || name.isEmpty()) {
                    continue;
                }
                String typeName = safeGetString(rs, "TYPE_NAME");
                if (typeName == null || typeName.isEmpty()) {
                    typeName = "UNKNOWN";
                }
                int colSize = safeGetInt(rs, "COLUMN_SIZE", 0);
                int decDigits = safeGetInt(rs, "DECIMAL_DIGITS", 0);
                String formattedType = formatColumnType(typeName, colSize, decDigits);

                int nullableInt = safeGetInt(rs, "NULLABLE", DatabaseMetaData.columnNullable);
                String isNullableStr = safeGetString(rs, "IS_NULLABLE");
                boolean nullable = isNullableStr != null
                        ? !"NO".equalsIgnoreCase(isNullableStr.trim())
                        : nullableInt != DatabaseMetaData.columnNoNulls;

                Map<String, Object> item = new LinkedHashMap<>();
                item.put("name", name);
                item.put("dataType", formattedType);
                item.put("nullable", nullable);
                item.put("isPrimaryKey", pks.contains(name));
                item.put("defaultValue", safeGetString(rs, "COLUMN_DEF"));
                item.put("comment", safeGetString(rs, "REMARKS"));
                out.add(item);
            }
        } catch (Throwable ignored) {
        }
        return out;
    }

    private static String formatColumnType(String typeName, int size, int digits) {
        if (typeName.contains("(") || size <= 0) {
            return typeName;
        }
        String up = typeName.toUpperCase(Locale.ROOT);
        if (up.contains("CHAR") || up.contains("BINARY") || up.contains("VAR")) {
            return typeName + "(" + size + ")";
        }
        if (up.contains("DECIMAL") || up.contains("NUMERIC") || up.contains("NUMBER")) {
            if (digits > 0) {
                return typeName + "(" + size + "," + digits + ")";
            }
            return typeName + "(" + size + ")";
        }
        return typeName;
    }

    private List<Map<String, Object>> handleListIndexes(String db, String table) throws Exception {
        Connection conn = requireConnection();
        DatabaseMetaData meta = conn.getMetaData();
        String catalog = isSchemaBasedEngine() ? null : (db.isEmpty() ? null : db);
        String schema = isSchemaBasedEngine() ? (db.isEmpty() ? null : db) : null;

        Map<String, IndexAcc> acc = new LinkedHashMap<>();
        try (ResultSet rs = meta.getIndexInfo(catalog, schema, table, false, true)) {
            while (rs.next()) {
                short type = (short) safeGetInt(rs, "TYPE", 0);
                if (type == DatabaseMetaData.tableIndexStatistic) {
                    continue;
                }
                String idxName = safeGetString(rs, "INDEX_NAME");
                String colName = safeGetString(rs, "COLUMN_NAME");
                if (idxName == null || idxName.isEmpty() || colName == null || colName.isEmpty()) {
                    continue;
                }
                boolean nonUnique = true;
                try {
                    nonUnique = rs.getBoolean("NON_UNIQUE");
                } catch (Throwable ignored) {
                }
                int pos = safeGetInt(rs, "ORDINAL_POSITION", 0);
                final boolean isUnique = !nonUnique;
                IndexAcc item = acc.computeIfAbsent(idxName, k -> new IndexAcc(k, isUnique, indexTypeLabel(type)));
                item.columns.put(pos, colName);
            }
        } catch (Throwable ignored) {
        }

        List<Map<String, Object>> out = new ArrayList<>();
        for (IndexAcc item : acc.values()) {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("name", item.name);
            m.put("unique", item.unique);
            m.put("columns", new ArrayList<>(item.columns.values()));
            m.put("indexType", item.indexType);
            out.add(m);
        }
        return out;
    }

    private static String indexTypeLabel(short type) {
        if (type == DatabaseMetaData.tableIndexClustered) {
            return "CLUSTERED";
        }
        if (type == DatabaseMetaData.tableIndexHashed) {
            return "HASH";
        }
        return "BTREE";
    }

    private Map<String, Object> handleGetTableDdl(String db, String table) throws Exception {
        Connection conn = requireConnection();
        String ddl = tryNativeDdl(conn, db, table);
        if (ddl == null || ddl.trim().isEmpty()) {
            ddl = synthesizeTableDdl(db, table);
        }
        Map<String, Object> res = new LinkedHashMap<>();
        res.put("ddl", ddl);
        return res;
    }

    private String tryNativeDdl(Connection conn, String db, String table) {
        try {
            if ("mysql".equals(dbType) || "mariadb".equals(dbType) || "tidb".equals(dbType)
                    || "oceanbase".equals(dbType) || "clickhouse".equals(dbType)) {
                String qTable = quoteBacktick(table);
                String target = db.isEmpty() ? qTable : (quoteBacktick(db) + "." + qTable);
                try (Statement st = conn.createStatement();
                     ResultSet rs = st.executeQuery("SHOW CREATE TABLE " + target)) {
                    if (rs.next()) {
                        int cols = rs.getMetaData().getColumnCount();
                        return cols >= 2 ? rs.getString(2) : rs.getString(1);
                    }
                }
            } else if ("oracle".equals(dbType) || "dameng".equals(dbType)) {
                String sql = "SELECT DBMS_METADATA.GET_DDL('TABLE', ?, ?) FROM DUAL";
                try (PreparedStatement ps = conn.prepareStatement(sql)) {
                    ps.setString(1, table);
                    ps.setString(2, db);
                    try (ResultSet rs = ps.executeQuery()) {
                        if (rs.next()) {
                            Object val = rs.getObject(1);
                            if (val instanceof Clob) {
                                return readClob((Clob) val, 262144);
                            }
                            return val == null ? null : String.valueOf(val);
                        }
                    }
                }
            }
        } catch (Throwable ignored) {
        }
        return null;
    }

    private String synthesizeTableDdl(String db, String table) throws Exception {
        List<Map<String, Object>> cols = handleListColumns(db, table);
        StringBuilder sb = new StringBuilder();
        sb.append("-- Synthesized DDL via JDBC metadata\n");
        sb.append("CREATE TABLE ");
        if (!db.isEmpty()) {
            sb.append(db).append('.');
        }
        sb.append(table).append(" (\n");
        List<String> pkCols = new ArrayList<>();
        for (int i = 0; i < cols.size(); i++) {
            Map<String, Object> c = cols.get(i);
            String name = str(c.get("name"), "");
            String dtype = str(c.get("dataType"), "VARCHAR");
            boolean nullable = Boolean.TRUE.equals(c.get("nullable"));
            boolean isPk = Boolean.TRUE.equals(c.get("isPrimaryKey"));
            String defVal = c.get("defaultValue") == null ? null : String.valueOf(c.get("defaultValue"));
            if (isPk) {
                pkCols.add(name);
            }
            sb.append("  ").append(name).append(' ').append(dtype);
            if (!nullable) {
                sb.append(" NOT NULL");
            }
            if (defVal != null && !defVal.isEmpty()) {
                sb.append(" DEFAULT ").append(defVal);
            }
            if (i < cols.size() - 1 || !pkCols.isEmpty()) {
                sb.append(',');
            }
            sb.append('\n');
        }
        if (!pkCols.isEmpty()) {
            sb.append("  PRIMARY KEY (").append(String.join(", ", pkCols)).append(")\n");
        }
        sb.append(");");
        return sb.toString();
    }

    private static String quoteBacktick(String ident) {
        return "`" + ident.replace("`", "``") + "`";
    }

    private void switchDatabaseIfRequested(Connection conn, String database) {
        if (database == null || database.trim().isEmpty()) {
            return;
        }
        String target = database.trim();
        try {
            if (isSchemaBasedEngine()) {
                conn.setSchema(target);
            } else {
                conn.setCatalog(target);
            }
        } catch (Throwable ignored) {
        }
    }

    private void handleQuery(String reqId, Map<String, Object> req) throws Exception {
        Connection conn = requireConnection();
        String database = str(req.get("database"), "");
        String sql = str(req.get("sql"), "");
        int limit = intVal(req.get("limit"), 0);
        int timeoutSec = intVal(req.get("timeoutSec"), 0);
        String queryId = str(req.get("queryId"), reqId);

        switchDatabaseIfRequested(conn, database);
        long startNs = System.nanoTime();

        Statement stmt = conn.createStatement();
        if (!queryId.isEmpty()) {
            activeStatements.put(queryId, stmt);
        }
        try {
            if (limit > 0) {
                try {
                    stmt.setMaxRows(limit);
                } catch (Throwable ignored) {
                }
            }
            if (timeoutSec > 0) {
                try {
                    stmt.setQueryTimeout(timeoutSec);
                } catch (Throwable ignored) {
                }
            }

            boolean hasResultSet = stmt.execute(sql);
            if (hasResultSet) {
                int totalRows = 0;
                int batchIndex = 0;
                try (ResultSet rs = stmt.getResultSet()) {
                    ResultSetMetaData rsmd = rs.getMetaData();
                    List<String> columns = extractUniqueColumnNames(rsmd);
                    List<Map<String, Object>> batch = new ArrayList<>(CHUNK_SIZE);

                    while (rs.next()) {
                        if (limit > 0 && totalRows >= limit) {
                            break;
                        }
                        Map<String, Object> row = new LinkedHashMap<>();
                        for (int i = 0; i < columns.size(); i++) {
                            Object val = convertCellValue(rs, i + 1);
                            row.put(columns.get(i), val);
                        }
                        batch.add(row);
                        totalRows++;

                        if (batch.size() >= CHUNK_SIZE) {
                            sendChunk(reqId, columns, batch, batchIndex, false);
                            batch = new ArrayList<>(CHUNK_SIZE);
                            batchIndex++;
                        }
                    }

                    // Always emit a final chunk (including empty metadata chunk for 0-row queries).
                    sendChunk(reqId, columns, batch, batchIndex, true);
                }

                long durationMs = (System.nanoTime() - startNs) / 1_000_000L;
                Map<String, Object> summary = new LinkedHashMap<>();
                summary.put("isDmlOrDdl", false);
                summary.put("totalRows", totalRows);
                summary.put("affectedRows", null);
                summary.put("durationMs", durationMs);
                sendResult(reqId, summary);
            } else {
                long affected;
                try {
                    affected = stmt.getLargeUpdateCount();
                } catch (Throwable ignored) {
                    affected = stmt.getUpdateCount();
                }
                long durationMs = (System.nanoTime() - startNs) / 1_000_000L;
                Map<String, Object> summary = new LinkedHashMap<>();
                summary.put("isDmlOrDdl", true);
                summary.put("totalRows", 0);
                summary.put("affectedRows", affected < 0 ? 0L : affected);
                summary.put("durationMs", durationMs);
                sendResult(reqId, summary);
            }
        } finally {
            if (!queryId.isEmpty()) {
                activeStatements.remove(queryId);
            }
            try {
                stmt.close();
            } catch (Throwable ignored) {
            }
        }
    }

    private Map<String, Object> handleExplain(Map<String, Object> req) throws Exception {
        Connection conn = requireConnection();
        String database = str(req.get("database"), "");
        String sql = str(req.get("sql"), "").trim();
        switchDatabaseIfRequested(conn, database);

        long startNs = System.nanoTime();
        List<String> columns = new ArrayList<>();
        List<Map<String, Object>> rows = new ArrayList<>();

        String upper = sql.toUpperCase(Locale.ROOT);
        boolean alreadyExplain = upper.startsWith("EXPLAIN");

        if ("oracle".equals(dbType)) {
            try (Statement st = conn.createStatement()) {
                if (!alreadyExplain) {
                    st.execute("EXPLAIN PLAN FOR " + sql);
                } else {
                    st.execute(sql);
                }
                try (ResultSet rs = st.executeQuery("SELECT PLAN_TABLE_OUTPUT FROM TABLE(DBMS_XPLAN.DISPLAY())")) {
                    readAllResultSet(rs, columns, rows, 500);
                }
            }
        } else if ("sqlserver".equals(dbType)) {
            try (Statement st = conn.createStatement()) {
                st.execute("SET SHOWPLAN_TEXT ON");
                try (ResultSet rs = st.executeQuery(sql)) {
                    readAllResultSet(rs, columns, rows, 500);
                } finally {
                    try {
                        st.execute("SET SHOWPLAN_TEXT OFF");
                    } catch (Throwable ignored) {
                    }
                }
            }
        } else {
            String explainSql = alreadyExplain ? sql : ("EXPLAIN " + sql);
            try (Statement st = conn.createStatement(); ResultSet rs = st.executeQuery(explainSql)) {
                readAllResultSet(rs, columns, rows, 500);
            }
        }

        long durationMs = (System.nanoTime() - startNs) / 1_000_000L;
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("columns", columns);
        out.put("rows", rows);
        out.put("durationMs", durationMs);
        return out;
    }

    private static void readAllResultSet(
            ResultSet rs,
            List<String> columns,
            List<Map<String, Object>> rows,
            int maxRows
    ) throws Exception {
        ResultSetMetaData rsmd = rs.getMetaData();
        columns.addAll(extractUniqueColumnNames(rsmd));
        int count = 0;
        while (rs.next() && count < maxRows) {
            Map<String, Object> row = new LinkedHashMap<>();
            for (int i = 0; i < columns.size(); i++) {
                row.put(columns.get(i), convertCellValue(rs, i + 1));
            }
            rows.add(row);
            count++;
        }
    }

    private static List<String> extractUniqueColumnNames(ResultSetMetaData rsmd) throws SQLException {
        int colCount = rsmd.getColumnCount();
        List<String> columns = new ArrayList<>(colCount);
        Map<String, Integer> seen = new HashMap<>();
        for (int i = 1; i <= colCount; i++) {
            String label = null;
            try {
                label = rsmd.getColumnLabel(i);
            } catch (Throwable ignored) {
            }
            if (label == null || label.trim().isEmpty()) {
                try {
                    label = rsmd.getColumnName(i);
                } catch (Throwable ignored) {
                }
            }
            if (label == null || label.trim().isEmpty()) {
                label = "col_" + i;
            }
            int occ = seen.getOrDefault(label, 0) + 1;
            seen.put(label, occ);
            columns.add(occ == 1 ? label : (label + "_" + occ));
        }
        return columns;
    }

    private static Object convertCellValue(ResultSet rs, int colIndex) throws SQLException {
        Object val;
        try {
            val = rs.getObject(colIndex);
        } catch (Throwable t) {
            try {
                return rs.getString(colIndex);
            } catch (Throwable ignored) {
                return null;
            }
        }
        if (val == null) {
            return null;
        }
        if (val instanceof Boolean) {
            return val;
        }
        if (val instanceof Byte || val instanceof Short || val instanceof Integer) {
            return ((Number) val).longValue();
        }
        if (val instanceof Long) {
            long l = (Long) val;
            if (Math.abs(l) > JS_MAX_SAFE_INT) {
                return Long.toString(l);
            }
            return l;
        }
        if (val instanceof BigInteger) {
            BigInteger bi = (BigInteger) val;
            if (bi.abs().compareTo(BigInteger.valueOf(JS_MAX_SAFE_INT)) > 0) {
                return bi.toString();
            }
            return bi.longValue();
        }
        if (val instanceof BigDecimal) {
            BigDecimal bd = (BigDecimal) val;
            if (bd.scale() <= 0 && bd.precision() <= 15) {
                try {
                    long l = bd.longValueExact();
                    if (Math.abs(l) <= JS_MAX_SAFE_INT) {
                        return l;
                    }
                } catch (ArithmeticException ignored) {
                }
            }
            return bd.toPlainString();
        }
        if (val instanceof Float || val instanceof Double) {
            double d = ((Number) val).doubleValue();
            if (Double.isNaN(d) || Double.isInfinite(d)) {
                return String.valueOf(d);
            }
            return d;
        }
        if (val instanceof byte[]) {
            return formatBlobPreview((byte[]) val, ((byte[]) val).length);
        }
        if (val instanceof Blob) {
            Blob blob = (Blob) val;
            try {
                long len = blob.length();
                int take = (int) Math.min(len, MAX_BLOB_PREVIEW_BYTES);
                byte[] preview = take > 0 ? blob.getBytes(1, take) : new byte[0];
                return formatBlobPreview(preview, len);
            } catch (Throwable ignored) {
                return "<BLOB>";
            }
        }
        if (val instanceof Clob) {
            return readClob((Clob) val, MAX_CLOB_CHARS);
        }
        return String.valueOf(val);
    }

    private static String formatBlobPreview(byte[] bytes, long totalLength) {
        StringBuilder sb = new StringBuilder();
        sb.append("<BLOB ").append(totalLength).append("B");
        int take = Math.min(bytes.length, MAX_BLOB_PREVIEW_BYTES);
        if (take > 0) {
            sb.append(": 0x");
            for (int i = 0; i < take; i++) {
                int v = bytes[i] & 0xFF;
                if (v < 16) {
                    sb.append('0');
                }
                sb.append(Integer.toHexString(v).toUpperCase(Locale.ROOT));
            }
            if (totalLength > take) {
                sb.append("...");
            }
        }
        sb.append('>');
        return sb.toString();
    }

    private static String readClob(Clob clob, int maxChars) {
        try {
            long totalLen = -1;
            try {
                totalLen = clob.length();
            } catch (Throwable ignored) {
            }
            StringBuilder sb = new StringBuilder();
            try (Reader reader = clob.getCharacterStream()) {
                char[] buf = new char[1024];
                int remaining = maxChars;
                while (remaining > 0) {
                    int n = reader.read(buf, 0, Math.min(buf.length, remaining));
                    if (n < 0) {
                        break;
                    }
                    sb.append(buf, 0, n);
                    remaining -= n;
                }
                if (reader.read() >= 0) {
                    sb.append(" ... [truncated");
                    if (totalLen > 0) {
                        sb.append(", total ").append(totalLen).append(" chars");
                    }
                    sb.append(']');
                }
            }
            return sb.toString();
        } catch (Throwable ignored) {
            return "<CLOB>";
        }
    }

    private void sendChunk(
            String reqId,
            List<String> columns,
            List<Map<String, Object>> rows,
            int batchIndex,
            boolean isLast
    ) {
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("columns", columns);
        data.put("rows", rows);
        data.put("batchIndex", batchIndex);
        data.put("isLast", isLast);

        Map<String, Object> msg = new LinkedHashMap<>();
        msg.put("id", reqId);
        msg.put("type", "chunk");
        msg.put("data", data);
        emitLine(msg);
    }

    private void sendResult(String reqId, Object data) {
        Map<String, Object> msg = new LinkedHashMap<>();
        msg.put("id", reqId);
        msg.put("type", "result");
        msg.put("data", data);
        emitLine(msg);
    }

    private void sendError(String reqId, String errorMessage) {
        Map<String, Object> msg = new LinkedHashMap<>();
        msg.put("id", reqId);
        msg.put("type", "error");
        msg.put("error", errorMessage == null ? "unknown JDBC error" : errorMessage);
        emitLine(msg);
    }

    private void emitLine(Object payload) {
        String encoded = Json.stringify(payload);
        synchronized (outLock) {
            out.println(encoded);
            out.flush();
        }
    }

    private static String formatThrowable(Throwable t) {
        Throwable root = t;
        while (root.getCause() != null && root.getCause() != root) {
            if (root instanceof SQLException) {
                break;
            }
            root = root.getCause();
        }
        String msg = root.getMessage();
        if (msg == null || msg.trim().isEmpty()) {
            return root.getClass().getSimpleName();
        }
        return msg.trim();
    }

    private interface MetaSupplier {
        String get() throws SQLException;
    }

    private static String safeMeta(MetaSupplier supplier, String fallback) {
        try {
            String val = supplier.get();
            return val == null ? fallback : val;
        } catch (Throwable ignored) {
            return fallback;
        }
    }

    private static String safeGetString(ResultSet rs, String col) {
        try {
            return rs.getString(col);
        } catch (Throwable ignored) {
            return null;
        }
    }

    private static int safeGetInt(ResultSet rs, String col, int fallback) {
        try {
            return rs.getInt(col);
        } catch (Throwable ignored) {
            return fallback;
        }
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> castMap(Object obj) {
        return (Map<String, Object>) obj;
    }

    private static String str(Object obj, String fallback) {
        return obj == null ? fallback : String.valueOf(obj);
    }

    private static int intVal(Object obj, int fallback) {
        if (obj instanceof Number) {
            return ((Number) obj).intValue();
        }
        if (obj instanceof String) {
            try {
                return Integer.parseInt(((String) obj).trim());
            } catch (NumberFormatException ignored) {
            }
        }
        return fallback;
    }

    private static final class LoadedDriver {
        final URLClassLoader loader;
        final Driver driver;

        LoadedDriver(URLClassLoader loader, Driver driver) {
            this.loader = loader;
            this.driver = driver;
        }
    }

    private static final class IndexAcc {
        final String name;
        final boolean unique;
        final String indexType;
        final TreeMap<Integer, String> columns = new TreeMap<>();

        IndexAcc(String name, boolean unique, String indexType) {
            this.name = name;
            this.unique = unique;
            this.indexType = indexType;
        }
    }

    /**
     * Minimal zero-dependency RFC 8259 JSON parser and single-line serializer.
     */
    private static final class Json {
        private final String src;
        private int pos;

        private Json(String src) {
            this.src = src;
        }

        static Object parse(String text) {
            Json parser = new Json(text);
            Object val = parser.parseValue();
            parser.skipWs();
            if (parser.pos != parser.src.length()) {
                throw new IllegalArgumentException("unexpected trailing content at pos " + parser.pos);
            }
            return val;
        }

        private void skipWs() {
            while (pos < src.length()) {
                char c = src.charAt(pos);
                if (c == ' ' || c == '\t' || c == '\r' || c == '\n') {
                    pos++;
                } else {
                    break;
                }
            }
        }

        private Object parseValue() {
            skipWs();
            if (pos >= src.length()) {
                throw new IllegalArgumentException("unexpected end of JSON");
            }
            char c = src.charAt(pos);
            if (c == '{') {
                return parseObject();
            }
            if (c == '[') {
                return parseArray();
            }
            if (c == '"') {
                return parseString();
            }
            if (c == 't') {
                expectLiteral("true");
                return Boolean.TRUE;
            }
            if (c == 'f') {
                expectLiteral("false");
                return Boolean.FALSE;
            }
            if (c == 'n') {
                expectLiteral("null");
                return null;
            }
            if (c == '-' || (c >= '0' && c <= '9')) {
                return parseNumber();
            }
            throw new IllegalArgumentException("unexpected char '" + c + "' at pos " + pos);
        }

        private Map<String, Object> parseObject() {
            pos++; // '{'
            Map<String, Object> map = new LinkedHashMap<>();
            skipWs();
            if (pos < src.length() && src.charAt(pos) == '}') {
                pos++;
                return map;
            }
            while (true) {
                skipWs();
                if (pos >= src.length() || src.charAt(pos) != '"') {
                    throw new IllegalArgumentException("expected string key at pos " + pos);
                }
                String key = parseString();
                skipWs();
                if (pos >= src.length() || src.charAt(pos) != ':') {
                    throw new IllegalArgumentException("expected ':' at pos " + pos);
                }
                pos++;
                Object val = parseValue();
                map.put(key, val);
                skipWs();
                if (pos >= src.length()) {
                    throw new IllegalArgumentException("unterminated JSON object");
                }
                char next = src.charAt(pos++);
                if (next == '}') {
                    return map;
                }
                if (next != ',') {
                    throw new IllegalArgumentException("expected ',' or '}' at pos " + (pos - 1));
                }
            }
        }

        private List<Object> parseArray() {
            pos++; // '['
            List<Object> list = new ArrayList<>();
            skipWs();
            if (pos < src.length() && src.charAt(pos) == ']') {
                pos++;
                return list;
            }
            while (true) {
                list.add(parseValue());
                skipWs();
                if (pos >= src.length()) {
                    throw new IllegalArgumentException("unterminated JSON array");
                }
                char next = src.charAt(pos++);
                if (next == ']') {
                    return list;
                }
                if (next != ',') {
                    throw new IllegalArgumentException("expected ',' or ']' at pos " + (pos - 1));
                }
            }
        }

        private String parseString() {
            pos++; // '"'
            StringBuilder sb = new StringBuilder();
            while (pos < src.length()) {
                char c = src.charAt(pos++);
                if (c == '"') {
                    return sb.toString();
                }
                if (c == '\\') {
                    if (pos >= src.length()) {
                        throw new IllegalArgumentException("unterminated escape sequence");
                    }
                    char esc = src.charAt(pos++);
                    switch (esc) {
                        case '"': sb.append('"'); break;
                        case '\\': sb.append('\\'); break;
                        case '/': sb.append('/'); break;
                        case 'b': sb.append('\b'); break;
                        case 'f': sb.append('\f'); break;
                        case 'n': sb.append('\n'); break;
                        case 'r': sb.append('\r'); break;
                        case 't': sb.append('\t'); break;
                        case 'u':
                            if (pos + 4 > src.length()) {
                                throw new IllegalArgumentException("incomplete unicode escape");
                            }
                            String hex = src.substring(pos, pos + 4);
                            sb.append((char) Integer.parseInt(hex, 16));
                            pos += 4;
                            break;
                        default:
                            throw new IllegalArgumentException("invalid escape \\" + esc);
                    }
                } else {
                    sb.append(c);
                }
            }
            throw new IllegalArgumentException("unterminated JSON string");
        }

        private Number parseNumber() {
            int start = pos;
            if (src.charAt(pos) == '-') {
                pos++;
            }
            while (pos < src.length() && Character.isDigit(src.charAt(pos))) {
                pos++;
            }
            boolean isFloat = false;
            if (pos < src.length() && src.charAt(pos) == '.') {
                isFloat = true;
                pos++;
                while (pos < src.length() && Character.isDigit(src.charAt(pos))) {
                    pos++;
                }
            }
            if (pos < src.length() && (src.charAt(pos) == 'e' || src.charAt(pos) == 'E')) {
                isFloat = true;
                pos++;
                if (pos < src.length() && (src.charAt(pos) == '+' || src.charAt(pos) == '-')) {
                    pos++;
                }
                while (pos < src.length() && Character.isDigit(src.charAt(pos))) {
                    pos++;
                }
            }
            String token = src.substring(start, pos);
            if (isFloat) {
                return Double.parseDouble(token);
            }
            try {
                return Long.parseLong(token);
            } catch (NumberFormatException e) {
                return new BigDecimal(token);
            }
        }

        private void expectLiteral(String lit) {
            if (!src.startsWith(lit, pos)) {
                throw new IllegalArgumentException("expected " + lit + " at pos " + pos);
            }
            pos += lit.length();
        }

        static String stringify(Object obj) {
            StringBuilder sb = new StringBuilder();
            writeJson(sb, obj);
            return sb.toString();
        }

        private static void writeJson(StringBuilder sb, Object obj) {
            if (obj == null) {
                sb.append("null");
            } else if (obj instanceof Boolean) {
                sb.append(((Boolean) obj) ? "true" : "false");
            } else if (obj instanceof Number) {
                if (obj instanceof Double) {
                    double d = (Double) obj;
                    if (Double.isNaN(d) || Double.isInfinite(d)) {
                        writeString(sb, String.valueOf(d));
                        return;
                    }
                }
                sb.append(obj);
            } else if (obj instanceof String) {
                writeString(sb, (String) obj);
            } else if (obj instanceof Map) {
                sb.append('{');
                boolean first = true;
                for (Map.Entry<?, ?> entry : ((Map<?, ?>) obj).entrySet()) {
                    if (!first) {
                        sb.append(',');
                    }
                    first = false;
                    writeString(sb, String.valueOf(entry.getKey()));
                    sb.append(':');
                    writeJson(sb, entry.getValue());
                }
                sb.append('}');
            } else if (obj instanceof Iterable) {
                sb.append('[');
                boolean first = true;
                for (Object item : (Iterable<?>) obj) {
                    if (!first) {
                        sb.append(',');
                    }
                    first = false;
                    writeJson(sb, item);
                }
                sb.append(']');
            } else {
                writeString(sb, String.valueOf(obj));
            }
        }

        private static void writeString(StringBuilder sb, String s) {
            sb.append('"');
            for (int i = 0; i < s.length(); i++) {
                char c = s.charAt(i);
                switch (c) {
                    case '"': sb.append("\\\""); break;
                    case '\\': sb.append("\\\\"); break;
                    case '\b': sb.append("\\b"); break;
                    case '\f': sb.append("\\f"); break;
                    case '\n': sb.append("\\n"); break;
                    case '\r': sb.append("\\r"); break;
                    case '\t': sb.append("\\t"); break;
                    default:
                        if (c < 0x20) {
                            sb.append(String.format("\\u%04x", (int) c));
                        } else {
                            sb.append(c);
                        }
                        break;
                }
            }
            sb.append('"');
        }
    }
}
