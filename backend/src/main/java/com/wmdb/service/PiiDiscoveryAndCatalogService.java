package com.wmdb.service;

import com.baomidou.mybatisplus.core.conditions.query.QueryWrapper;
import com.wmdb.config.TenantContextHolder;
import com.wmdb.exception.BusinessException;
import com.wmdb.mapper.ColumnLineageEdgeMapper;
import com.wmdb.mapper.DataMaskingRuleMapper;
import com.wmdb.mapper.PiiDiscoveryFindingMapper;
import com.wmdb.model.ColumnLineageEdge;
import com.wmdb.model.DataMaskingRule;
import com.wmdb.model.DbInstance;
import com.wmdb.model.PiiDiscoveryFinding;
import com.wmdb.model.SysUser;
import com.wmdb.rollback.SqlDialect;
import com.wmdb.security.JdbcUrlSecurityValidator;
import com.wmdb.security.PrivilegeGuard;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

import java.sql.Connection;
import java.sql.DatabaseMetaData;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.ResultSetMetaData;
import java.sql.Statement;
import java.time.Instant;
import java.time.LocalDate;
import java.util.*;
import java.util.regex.Pattern;

/**
 * V17 全库敏感隐私数据（PII）自动探查、多角色脱敏沙盒同屏预演与离线交互式数据字典服务
 * <p>
 * 核心安全准则：
 * 1. 自动探查采样严格限制单表 {@code <= 50} 行，且仅在内存中计算校验和命中率，<b>绝不落盘存储任何原始 PII 样本值</b>；
 * 2. 多角色脱敏预演强制要求安全管理员 / DBA 权限，结合 {@link SqlMaskingResolver} 与字段级血缘继承脱敏级别输出同屏对比与规则追踪链；
 * 3. 数据字典导出生成零外部依赖的单文件离线可检索 HTML（内嵌 SVG 实体关系图与 PII 徽标）或标准 Markdown 文档。
 * </p>
 */
@Slf4j
@Service
public class PiiDiscoveryAndCatalogService {

    public static final int MAX_SAMPLE_ROWS = 50;
    public static final int DEFAULT_SAMPLE_ROWS = 30;
    private static final int MAX_SCAN_TABLES = 200;
    private static final int MAX_DRY_RUN_ROWS = 20;
    private static final int QUERY_TIMEOUT_SEC = 12;

    private static final Pattern SAFE_IDENTIFIER = Pattern.compile("^[A-Za-z0-9_$]{1,64}$");
    private static final Pattern CN_MOBILE_PATTERN = Pattern.compile("^(?:\\+?86[-\\s]?)?1[3-9]\\d{9}$");
    private static final Pattern INTL_E164_PHONE_PATTERN = Pattern.compile("^\\+[1-9]\\d{7,14}$");
    private static final Pattern EMAIL_PATTERN = Pattern.compile("^[A-Za-z0-9._%+\\-]{1,64}@[A-Za-z0-9.\\-]{1,190}\\.[A-Za-z]{2,16}$");
    private static final Pattern JWT_PATTERN = Pattern.compile("^eyJ[A-Za-z0-9_-]{8,}\\.eyJ[A-Za-z0-9_-]{8,}\\.[A-Za-z0-9_-]{6,}$");
    private static final Pattern SECRET_PREFIX_PATTERN = Pattern.compile(
            "^(?:AKIA[0-9A-Z]{16}|ASIA[0-9A-Z]{16}|LTAI[A-Za-z0-9]{12,32}|AKID[A-Za-z0-9]{16,40}|sk-[A-Za-z0-9_-]{20,}|xox[baprs]-[A-Za-z0-9-]{16,})$");
    private static final Pattern CN_ID18_FORMAT = Pattern.compile("^[1-8]\\d{5}(?:19|20)\\d{2}(?:0[1-9]|1[0-2])(?:0[1-9]|[12]\\d|3[01])\\d{3}[0-9Xx]$");
    private static final int[] ID18_WEIGHTS = {7, 9, 10, 5, 8, 4, 2, 1, 6, 3, 7, 9, 10, 5, 8, 4, 2};
    private static final char[] ID18_CHECK_CHARS = {'1', '0', 'X', '9', '8', '7', '6', '5', '4', '3', '2'};

    private final PiiDiscoveryFindingMapper piiFindingMapper;
    private final DataMaskingRuleMapper dataMaskingRuleMapper;
    private final DataMaskingRuleService dataMaskingRuleService;
    private final ColumnLineageEdgeMapper lineageEdgeMapper;
    private final DbInstanceService dbInstanceService;
    private final TargetDataSourceManager targetDataSourceManager;
    private final MaskingEngine maskingEngine;
    private final PrivilegeGuard privilegeGuard;

    @Autowired
    public PiiDiscoveryAndCatalogService(
            PiiDiscoveryFindingMapper piiFindingMapper,
            DataMaskingRuleMapper dataMaskingRuleMapper,
            @Autowired(required = false) DataMaskingRuleService dataMaskingRuleService,
            @Autowired(required = false) ColumnLineageEdgeMapper lineageEdgeMapper,
            DbInstanceService dbInstanceService,
            TargetDataSourceManager targetDataSourceManager,
            @Autowired(required = false) MaskingEngine maskingEngine,
            @Autowired(required = false) PrivilegeGuard privilegeGuard) {
        this.piiFindingMapper = piiFindingMapper;
        this.dataMaskingRuleMapper = dataMaskingRuleMapper;
        this.dataMaskingRuleService = dataMaskingRuleService;
        this.lineageEdgeMapper = lineageEdgeMapper;
        this.dbInstanceService = dbInstanceService;
        this.targetDataSourceManager = targetDataSourceManager;
        this.maskingEngine = maskingEngine != null ? maskingEngine : new MaskingEngine();
        this.privilegeGuard = privilegeGuard;
    }

    // =========================================================================
    // 数据结构定义（便于在线探查与纯函数单元测试复用）
    // =========================================================================

    public record PiiClassificationResult(
            String detectedPiiType,
            int confidenceScore,
            String recommendedMaskType,
            String evidenceSummary) {
    }

    public record DictionaryColumnMeta(
            String columnName,
            String dataType,
            boolean nullable,
            String defaultValue,
            boolean primaryKey,
            String comment,
            String piiType,
            String maskType) {
    }

    public record DictionaryForeignKeyMeta(
            String fkName,
            String fkColumn,
            String pkTable,
            String pkColumn) {
    }

    public record DictionaryIndexMeta(
            String indexName,
            boolean unique,
            List<String> columns) {
    }

    public record DictionaryTableMeta(
            String tableName,
            String tableType,
            String comment,
            List<DictionaryColumnMeta> columns,
            List<DictionaryForeignKeyMeta> foreignKeys,
            List<DictionaryIndexMeta> indexes) {
    }

    // =========================================================================
    // 1. 全库 PII 敏感列自动探查、发现列表与一键批量绑定脱敏规则
    // =========================================================================

    public Map<String, Object> scanInstancePiiColumns(SysUser user,
                                                      Long instanceId,
                                                      String dbName,
                                                      Integer sampleLimit) {
        requireUser(user);
        if (instanceId == null) {
            throw new BusinessException("A0400", "必须指定待扫描的数据库实例 ID");
        }
        DbInstance instance = dbInstanceService.requireInstanceAccess(instanceId, user);
        String dbType = JdbcUrlSecurityValidator.validateDbType(instance.getDbType());
        String effectiveDb = (dbName != null && !dbName.isBlank())
                ? dbName.trim()
                : (instance.getDatabaseName() != null ? instance.getDatabaseName().trim() : "");
        String safeDb = JdbcUrlSecurityValidator.validateDbName(effectiveDb);
        if (safeDb.isEmpty()) {
            throw new BusinessException("A0400", "必须指定待扫描的目标数据库名称");
        }

        int boundedSampleLimit = sampleLimit == null
                ? DEFAULT_SAMPLE_ROWS
                : Math.max(1, Math.min(sampleLimit, MAX_SAMPLE_ROWS));
        String tenantId = currentTenant(user);

        Map<String, DataMaskingRule> existingRuleMap = loadExistingRulesByTableCol(instanceId, safeDb);
        String jdbcUrl = resolveReadPreferredJdbcUrl(instance, dbType, safeDb);
        String password = dbInstanceService.resolvePassword(instance);
        SqlDialect dialect = SqlDialect.of(dbType);

        int scannedTables = 0;
        int scannedColumns = 0;
        List<PiiDiscoveryFinding> persistedFindings = new ArrayList<>();
        Date now = new Date();

        try (Connection conn = targetDataSourceManager.getConnection(instance, jdbcUrl, instance.getUsername(), password, QUERY_TIMEOUT_SEC)) {
            boolean ro = false;
            try {
                conn.setReadOnly(true);
                ro = true;
            } catch (Exception ignored) {
            }
            try {
                DatabaseMetaData md = conn.getMetaData();
                String catalog = isMysqlFamily(dbType) ? safeDb : conn.getCatalog();
                String schemaPattern = isMysqlFamily(dbType) ? null : safeDb;

                List<String> tables = new ArrayList<>();
                try (ResultSet trs = md.getTables(catalog, schemaPattern, "%", new String[]{"TABLE"})) {
                    while (trs.next()) {
                        String tbl = trs.getString("TABLE_NAME");
                        if (tbl != null && SAFE_IDENTIFIER.matcher(tbl.trim()).matches()) {
                            tables.add(tbl.trim());
                            if (tables.size() >= MAX_SCAN_TABLES) break;
                        }
                    }
                }

                for (String tbl : tables) {
                    scannedTables++;
                    record ColMeta(String name, String dataType, String comment) {}
                    List<ColMeta> cols = new ArrayList<>();
                    try (ResultSet crs = md.getColumns(catalog, schemaPattern, tbl, "%")) {
                        while (crs.next()) {
                            String colName = crs.getString("COLUMN_NAME");
                            if (colName == null || !SAFE_IDENTIFIER.matcher(colName.trim()).matches()) continue;
                            String typeName = safeStr(crs.getString("TYPE_NAME"));
                            String remarks = safeStr(crs.getString("REMARKS"));
                            cols.add(new ColMeta(colName.trim(), typeName, remarks));
                        }
                    }
                    if (cols.isEmpty()) continue;
                    scannedColumns += cols.size();

                    Map<String, List<String>> colSamples = sampleTableRowsBounded(
                            conn, dialect, dbType, tbl, cols.stream().map(ColMeta::name).toList(), boundedSampleLimit);

                    for (ColMeta cm : cols) {
                        List<String> samples = colSamples.getOrDefault(cm.name(), Collections.emptyList());
                        PiiClassificationResult det = detectColumnPii(cm.name(), cm.comment(), cm.dataType(), samples);
                        if (det == null || det.confidenceScore() < 55) {
                            continue;
                        }

                        String ruleKey = (tbl + "." + cm.name()).toLowerCase(Locale.ROOT);
                        DataMaskingRule existingRule = existingRuleMap.get(ruleKey);

                        PiiDiscoveryFinding existingFinding = piiFindingMapper != null
                                ? piiFindingMapper.selectOne(new QueryWrapper<PiiDiscoveryFinding>()
                                        .eq("tenant_id", tenantId)
                                        .eq("instance_id", instanceId)
                                        .eq("db_name", safeDb)
                                        .eq("table_name", tbl)
                                        .eq("column_name", cm.name())
                                        .last("LIMIT 1"))
                                : null;

                        PiiDiscoveryFinding entity = existingFinding != null ? existingFinding : new PiiDiscoveryFinding();
                        entity.setTenantId(tenantId);
                        entity.setInstanceId(instanceId);
                        entity.setDbName(truncate(safeDb, 128));
                        entity.setTableName(truncate(tbl, 128));
                        entity.setColumnName(truncate(cm.name(), 128));
                        entity.setDataType(truncate(cm.dataType(), 64));
                        entity.setDetectedPiiType(truncate(det.detectedPiiType(), 32));
                        entity.setConfidenceScore(det.confidenceScore());
                        entity.setEvidenceSummary(truncate(det.evidenceSummary(), 512));
                        entity.setRecommendedMaskType(truncate(det.recommendedMaskType(), 32));
                        if (existingRule != null && existingRule.getId() != null) {
                            entity.setBoundRuleId(existingRule.getId());
                            entity.setStatus("BOUND");
                        } else if (entity.getBoundRuleId() != null && "BOUND".equalsIgnoreCase(entity.getStatus())) {
                            // keep BOUND status
                        } else {
                            entity.setStatus("PENDING");
                        }
                        entity.setScannedAt(now);

                        if (piiFindingMapper != null) {
                            if (existingFinding != null && existingFinding.getId() != null) {
                                piiFindingMapper.updateById(entity);
                            } else {
                                piiFindingMapper.insert(entity);
                            }
                        }
                        persistedFindings.add(entity);
                    }
                }
            } finally {
                if (ro) {
                    try {
                        conn.setReadOnly(false);
                    } catch (Exception ignored) {
                    }
                }
            }
        } catch (BusinessException be) {
            throw be;
        } catch (Exception ex) {
            throw new BusinessException("B0500", "PII 敏感列自动探查失败：" + SqlQueryService.sanitizeDbError(ex));
        }

        Map<String, Integer> byPiiType = new LinkedHashMap<>();
        int pendingCount = 0;
        int boundCount = 0;
        for (PiiDiscoveryFinding f : persistedFindings) {
            byPiiType.merge(f.getDetectedPiiType(), 1, Integer::sum);
            if ("BOUND".equalsIgnoreCase(f.getStatus())) boundCount++;
            else pendingCount++;
        }

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("instanceId", instanceId);
        out.put("dbName", safeDb);
        out.put("sampleLimitApplied", boundedSampleLimit);
        out.put("scannedTables", scannedTables);
        out.put("scannedColumns", scannedColumns);
        out.put("findingsCount", persistedFindings.size());
        out.put("pendingCount", pendingCount);
        out.put("boundCount", boundCount);
        out.put("byPiiType", byPiiType);
        out.put("findings", persistedFindings);
        out.put("rawPiiStored", false);
        return out;
    }

    public List<PiiDiscoveryFinding> listPiiFindings(SysUser user,
                                                     Long instanceId,
                                                     String dbName,
                                                     String status) {
        requireUser(user);
        if (instanceId != null) {
            dbInstanceService.requireInstanceAccess(instanceId, user);
        }
        if (piiFindingMapper == null) {
            return Collections.emptyList();
        }
        QueryWrapper<PiiDiscoveryFinding> qw = new QueryWrapper<PiiDiscoveryFinding>()
                .eq("tenant_id", currentTenant(user))
                .orderByDesc("confidence_score")
                .orderByDesc("id")
                .last("LIMIT 500");
        if (instanceId != null) {
            qw.eq("instance_id", instanceId);
        }
        if (dbName != null && !dbName.isBlank()) {
            qw.eq("db_name", JdbcUrlSecurityValidator.validateDbName(dbName.trim()));
        }
        if (status != null && !status.isBlank()) {
            qw.eq("status", status.trim().toUpperCase(Locale.ROOT));
        }
        List<PiiDiscoveryFinding> rows = piiFindingMapper.selectList(qw);
        return rows != null ? rows : Collections.emptyList();
    }

    public Map<String, Object> batchBindPiiRules(SysUser user, List<Long> findingIds) {
        requireSecurityOrAdminRole(user);
        if (findingIds == null || findingIds.isEmpty()) {
            throw new BusinessException("A0400", "请至少选择 1 条待绑定脱敏规则的 PII 探查记录");
        }
        String tenantId = currentTenant(user);
        List<PiiDiscoveryFinding> updatedFindings = new ArrayList<>();
        List<Long> boundRuleIds = new ArrayList<>();
        Date now = new Date();

        for (Long fid : findingIds) {
            if (fid == null) continue;
            PiiDiscoveryFinding finding = piiFindingMapper.selectOne(new QueryWrapper<PiiDiscoveryFinding>()
                    .eq("id", fid)
                    .eq("tenant_id", tenantId)
                    .last("LIMIT 1"));
            if (finding == null) {
                continue;
            }
            dbInstanceService.requireInstanceAccess(finding.getInstanceId(), user);

            String ruleType = mapRecommendedMaskToRuleType(finding.getRecommendedMaskType(), finding.getDetectedPiiType());
            DataMaskingRule existingRule = dataMaskingRuleMapper.selectOne(new QueryWrapper<DataMaskingRule>()
                    .eq("instance_id", finding.getInstanceId())
                    .eq("db_name", finding.getDbName())
                    .eq("table_name", finding.getTableName())
                    .eq("column_name", finding.getColumnName())
                    .last("LIMIT 1"));

            DataMaskingRule savedRule;
            if (existingRule != null) {
                existingRule.setRuleType(ruleType);
                existingRule.setColumnType(finding.getDataType());
                existingRule.setStatus(1);
                existingRule.setDescription("PII 自动探查一键绑定 [" + finding.getDetectedPiiType()
                        + "] 置信度 " + finding.getConfidenceScore() + "%");
                existingRule.setUpdateTime(now);
                dataMaskingRuleMapper.updateById(existingRule);
                savedRule = existingRule;
            } else {
                savedRule = DataMaskingRule.builder()
                        .tenantId(tenantId)
                        .instanceId(finding.getInstanceId())
                        .dbName(finding.getDbName())
                        .tableName(finding.getTableName())
                        .columnName(finding.getColumnName())
                        .columnType(finding.getDataType())
                        .ruleType(ruleType)
                        .status(1)
                        .description("PII 自动探查一键绑定 [" + finding.getDetectedPiiType()
                                + "] 置信度 " + finding.getConfidenceScore() + "%")
                        .createTime(now)
                        .updateTime(now)
                        .build();
                dataMaskingRuleMapper.insert(savedRule);
            }

            finding.setBoundRuleId(savedRule.getId());
            finding.setStatus("BOUND");
            piiFindingMapper.updateById(finding);
            updatedFindings.add(finding);
            if (savedRule.getId() != null) {
                boundRuleIds.add(savedRule.getId());
            }
        }

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("requestedCount", findingIds.size());
        out.put("boundCount", updatedFindings.size());
        out.put("boundRuleIds", boundRuleIds);
        out.put("findings", updatedFindings);
        return out;
    }

    // =========================================================================
    // 确定性 PII 校验算法（ISO 7064 Mod 11-2 / Luhn / 手机 / 邮箱 / 高熵凭证）
    // =========================================================================

    /**
     * 校验 18 位中华人民共和国居民身份证号码（严格校验出生日期日历合法性与 ISO 7064:1983.MOD 11-2 校验位）
     */
    public static boolean isValidCnIdCard18(String raw) {
        if (raw == null) return false;
        String s = raw.trim();
        if (s.length() != 18 || !CN_ID18_FORMAT.matcher(s).matches()) {
            return false;
        }
        try {
            int year = Integer.parseInt(s.substring(6, 10));
            int month = Integer.parseInt(s.substring(10, 12));
            int day = Integer.parseInt(s.substring(12, 14));
            LocalDate dob = LocalDate.of(year, month, day);
            if (dob.isBefore(LocalDate.of(1900, 1, 1)) || dob.isAfter(LocalDate.now().plusYears(1))) {
                return false;
            }
        } catch (Exception e) {
            return false;
        }
        int sum = 0;
        for (int i = 0; i < 17; i++) {
            int digit = s.charAt(i) - '0';
            sum += digit * ID18_WEIGHTS[i];
        }
        char expectedCheck = ID18_CHECK_CHARS[sum % 11];
        return Character.toUpperCase(s.charAt(17)) == expectedCheck;
    }

    /**
     * 校验 13~19 位银行卡号（标准 Luhn 模 10 校验，排除 18 位有效身份证号与纯重复数字误报）
     */
    public static boolean isValidBankCardLuhn(String raw) {
        if (raw == null) return false;
        String trimmed = raw.trim();
        if (trimmed.length() < 13 || trimmed.length() > 25) return false;
        if (isValidCnIdCard18(trimmed)) return false;

        StringBuilder digits = new StringBuilder(20);
        for (int i = 0; i < trimmed.length(); i++) {
            char c = trimmed.charAt(i);
            if (c >= '0' && c <= '9') {
                digits.append(c);
            } else if (c != ' ' && c != '-') {
                return false;
            }
        }
        int len = digits.length();
        if (len < 13 || len > 19) return false;

        // 常见银行卡号首位为 3(Amex/JCB)、4(Visa)、5(Mastercard)、6(银联/Discover)
        char first = digits.charAt(0);
        if (first < '3' || first > '6') {
            return false;
        }

        boolean allSame = true;
        for (int i = 1; i < len; i++) {
            if (digits.charAt(i) != first) {
                allSame = false;
                break;
            }
        }
        if (allSame) return false;

        int sum = 0;
        boolean alternate = false;
        for (int i = len - 1; i >= 0; i--) {
            int n = digits.charAt(i) - '0';
            if (alternate) {
                n *= 2;
                if (n > 9) n -= 9;
            }
            sum += n;
            alternate = !alternate;
        }
        return (sum % 10) == 0;
    }

    public static boolean isValidMobilePhone(String raw) {
        if (raw == null) return false;
        String s = raw.trim();
        return CN_MOBILE_PATTERN.matcher(s).matches() || INTL_E164_PHONE_PATTERN.matcher(s).matches();
    }

    public static boolean isValidEmail(String raw) {
        if (raw == null) return false;
        String s = raw.trim();
        return s.length() <= 254 && EMAIL_PATTERN.matcher(s).matches();
    }

    public static boolean isHighEntropySecretOrJwt(String raw) {
        if (raw == null) return false;
        String s = raw.trim();
        if (s.length() < 16 || s.length() > 2048 || s.indexOf(' ') >= 0 || s.indexOf('\n') >= 0) {
            return false;
        }
        if (JWT_PATTERN.matcher(s).matches() || SECRET_PREFIX_PATTERN.matcher(s).matches()) {
            return true;
        }
        if (s.length() >= 28 && s.length() <= 256) {
            boolean hasUpper = false;
            boolean hasLower = false;
            boolean hasDigit = false;
            for (int i = 0; i < s.length(); i++) {
                char c = s.charAt(i);
                if (c >= 'A' && c <= 'Z') hasUpper = true;
                else if (c >= 'a' && c <= 'z') hasLower = true;
                else if (c >= '0' && c <= '9') hasDigit = true;
            }
            if (hasUpper && hasLower && hasDigit) {
                return computeShannonEntropy(s) >= 4.25d;
            }
        }
        return false;
    }

    public static double computeShannonEntropy(String s) {
        if (s == null || s.isEmpty()) return 0.0d;
        int[] freq = new int[128];
        int extra = 0;
        Map<Character, Integer> nonAscii = null;
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c < 128) {
                freq[c]++;
            } else {
                extra++;
                if (nonAscii == null) nonAscii = new HashMap<>();
                nonAscii.merge(c, 1, Integer::sum);
            }
        }
        double len = s.length();
        double entropy = 0.0d;
        for (int count : freq) {
            if (count > 0) {
                double p = count / len;
                entropy -= p * (Math.log(p) / Math.log(2.0d));
            }
        }
        if (extra > 0 && nonAscii != null) {
            for (int count : nonAscii.values()) {
                double p = count / len;
                entropy -= p * (Math.log(p) / Math.log(2.0d));
            }
        }
        return entropy;
    }

    /**
     * 结合列名/字段注释语义与有界样本统计特征判定敏感类型（绝不在返回证据中拼入任何原始样本字符！）
     */
    public static PiiClassificationResult detectColumnPii(String columnName,
                                                          String columnComment,
                                                          String dataType,
                                                          List<String> nonSensitiveOrRawSamples) {
        String semanticType = classifySemanticType(columnName, columnComment);

        int nonNullCount = 0;
        int idCardHits = 0;
        int bankCardHits = 0;
        int phoneHits = 0;
        int emailHits = 0;
        int secretHits = 0;

        if (nonSensitiveOrRawSamples != null) {
            int cap = Math.min(nonSensitiveOrRawSamples.size(), MAX_SAMPLE_ROWS);
            for (int i = 0; i < cap; i++) {
                String val = nonSensitiveOrRawSamples.get(i);
                if (val == null) continue;
                String trimmed = val.trim();
                if (trimmed.isEmpty()) continue;
                nonNullCount++;

                if (isValidCnIdCard18(trimmed)) idCardHits++;
                else if (isValidBankCardLuhn(trimmed)) bankCardHits++;
                if (isValidMobilePhone(trimmed)) phoneHits++;
                if (isValidEmail(trimmed)) emailHits++;
                if (isHighEntropySecretOrJwt(trimmed)) secretHits++;
            }
        }

        // 找出样本命中率最高的确定性检测器
        String bestSampleType = null;
        int bestHits = 0;
        String detectorLabel = "";

        if (idCardHits > bestHits) {
            bestHits = idCardHits;
            bestSampleType = "ID_CARD";
            detectorLabel = "18位身份证 ISO 7064 Mod 11-2 校验";
        }
        if (bankCardHits > bestHits) {
            bestHits = bankCardHits;
            bestSampleType = "BANK_CARD";
            detectorLabel = "银行卡 Luhn 模10校验";
        }
        if (phoneHits > bestHits) {
            bestHits = phoneHits;
            bestSampleType = "PHONE";
            detectorLabel = "手机号段特征校验";
        }
        if (emailHits > bestHits) {
            bestHits = emailHits;
            bestSampleType = "EMAIL";
            detectorLabel = "电子邮箱格式校验";
        }
        if (secretHits > bestHits) {
            bestHits = secretHits;
            bestSampleType = "SECRET_TOKEN";
            detectorLabel = "JWT/AKSK 高熵凭证特征校验";
        }

        double hitRatio = nonNullCount > 0 ? ((double) bestHits / nonNullCount) : 0.0d;

        if (bestSampleType != null && hitRatio >= 0.40d) {
            boolean semanticAligned = bestSampleType.equals(semanticType)
                    || ("SECRET_TOKEN".equals(bestSampleType) && "PASSWORD".equals(semanticType));
            int baseScore = (int) Math.round(68 + hitRatio * 22);
            int score = Math.min(99, semanticAligned ? (baseScore + 9) : baseScore);
            String maskType = defaultMaskTypeForPii(bestSampleType);
            String evidence = String.format(Locale.ROOT,
                    "有界抽样 %d 行非空记录命中 %d 行（%.0f%%）通过%s%s（零明文落库）",
                    nonNullCount, bestHits, hitRatio * 100.0d, detectorLabel,
                    semanticAligned ? "，且字段元数据语义双重吻合" : "");
            return new PiiClassificationResult(bestSampleType, score, maskType, evidence);
        }

        if (semanticType != null) {
            // 若存在充足非空样本但与数值/布尔完全无关，且是需要确定性格式的 PHONE/EMAIL/ID_CARD/BANK_CARD 但 0 命中，则降低置信度
            boolean requiresPattern = "ID_CARD".equals(semanticType) || "BANK_CARD".equals(semanticType)
                    || "PHONE".equals(semanticType) || "EMAIL".equals(semanticType);
            int score;
            String evidence;
            if (nonNullCount == 0) {
                score = ("PASSWORD".equals(semanticType) || "SECRET_TOKEN".equals(semanticType)) ? 86 : 78;
                evidence = "字段名/注释元数据匹配敏感语义 [" + semanticType + "]（当前表无非空样本行，零明文落库）";
            } else if (!requiresPattern) {
                // PASSWORD / SECRET_TOKEN / NAME / ADDRESS
                score = ("PASSWORD".equals(semanticType) || "SECRET_TOKEN".equals(semanticType)) ? 90 : 80;
                evidence = "字段名/注释元数据匹配敏感语义 [" + semanticType + "]，有界核验 " + nonNullCount + " 行非空结构（零明文落库）";
            } else {
                score = 62;
                evidence = "字段名/注释元数据疑似 [" + semanticType + "]，抽样 " + nonNullCount + " 行未检出标准校验码，建议人工复核";
            }
            return new PiiClassificationResult(semanticType, score, defaultMaskTypeForPii(semanticType), evidence);
        }

        return null;
    }

    public static String classifySemanticType(String columnName, String columnComment) {
        String c = (columnName == null ? "" : columnName.trim().toLowerCase(Locale.ROOT));
        String rem = (columnComment == null ? "" : columnComment.trim().toLowerCase(Locale.ROOT));
        String combined = c + " " + rem;

        // 排除布尔标志或外键计数误报
        if (c.endsWith("_count") || c.endsWith("_cnt") || c.startsWith("is_") || c.startsWith("has_")
                || c.endsWith("_status") || c.endsWith("_time") || c.endsWith("_at")) {
            return null;
        }
        if (c.contains("password") || c.contains("passwd") || c.contains("pwd")
                || c.contains("secret") || c.contains("ak_sk") || c.contains("api_key")
                || c.contains("access_token") || c.contains("private_key")
                || rem.contains("密码") || rem.contains("密钥") || rem.contains("私钥") || rem.contains("口令")) {
            return c.contains("token") || c.contains("api_key") || c.contains("secret") || c.contains("ak_sk")
                    ? "SECRET_TOKEN" : "PASSWORD";
        }
        if (c.contains("id_card") || c.contains("idcard") || c.contains("identity_no")
                || c.contains("cert_no") || c.equals("sfz") || c.contains("citizen_id")
                || rem.contains("身份证") || rem.contains("证件号")) {
            return "ID_CARD";
        }
        if (c.contains("bank_card") || c.contains("bank_account") || c.contains("card_no")
                || c.contains("credit_card") || c.contains("iban")
                || rem.contains("银行卡") || rem.contains("信用卡") || rem.contains("卡号")) {
            return "BANK_CARD";
        }
        if (c.contains("phone") || c.contains("mobile") || c.equals("tel") || c.endsWith("_tel")
                || c.contains("cellphone") || c.contains("msisdn")
                || rem.contains("手机") || rem.contains("联系电话") || rem.contains("电话号码")) {
            return "PHONE";
        }
        if (c.contains("email") || c.equals("mail") || c.endsWith("_mail")
                || rem.contains("邮箱") || rem.contains("电子邮件")) {
            return "EMAIL";
        }
        if (c.equals("real_name") || c.equals("full_name") || c.equals("customer_name")
                || c.equals("buyer_name") || c.equals("contact_name") || c.equals("user_real_name")
                || rem.contains("真实姓名") || rem.contains("客户姓名") || rem.equals("姓名")) {
            return "NAME";
        }
        if (c.contains("home_address") || c.contains("shipping_address") || c.contains("detail_address")
                || c.equals("address") || c.endsWith("_addr")
                || rem.contains("详细地址") || rem.contains("家庭住址") || rem.contains("收货地址")) {
            return "ADDRESS";
        }
        return null;
    }

    public static String defaultMaskTypeForPii(String piiType) {
        if (piiType == null) return "PARTIAL_MASK";
        return switch (piiType.toUpperCase(Locale.ROOT)) {
            case "ID_CARD" -> "ID_CARD";
            case "BANK_CARD" -> "BANK_CARD";
            case "PHONE" -> "PHONE";
            case "EMAIL" -> "EMAIL";
            case "NAME" -> "NAME";
            case "ADDRESS" -> "ADDRESS";
            case "PASSWORD", "SECRET_TOKEN" -> "PASSWORD";
            default -> "PARTIAL_MASK";
        };
    }

    private static String mapRecommendedMaskToRuleType(String recommendedMaskType, String detectedPiiType) {
        String cand = (recommendedMaskType != null && !recommendedMaskType.isBlank())
                ? recommendedMaskType.trim().toUpperCase(Locale.ROOT)
                : defaultMaskTypeForPii(detectedPiiType);
        return switch (cand) {
            case "PHONE", "ID_CARD", "BANK_CARD", "EMAIL", "NAME", "ADDRESS", "PASSWORD", "CUSTOM_REGEX" -> cand;
            case "FULL_MASK", "FULL", "SECRET_TOKEN" -> "PASSWORD";
            case "PARTIAL_MASK" -> {
                String fromPii = defaultMaskTypeForPii(detectedPiiType);
                yield "PARTIAL_MASK".equals(fromPii) ? "PASSWORD" : fromPii;
            }
            default -> "PASSWORD";
        };
    }

    // =========================================================================
    // 2. 多角色脱敏沙盒同屏预演（SqlMaskingResolver + 字段级血缘继承级别）
    // =========================================================================

    public Map<String, Object> previewRoleMaskingDryRun(SysUser user,
                                                        Long instanceId,
                                                        String dbName,
                                                        String sql,
                                                        String simulateRoleCode) {
        requireSecurityOrAdminRole(user);
        if (instanceId == null) {
            throw new BusinessException("A0400", "必须指定目标数据库实例 ID");
        }
        if (sql == null || sql.isBlank()) {
            throw new BusinessException("A0400", "预演 SQL 语句不能为空");
        }
        String normRole = (simulateRoleCode == null || simulateRoleCode.isBlank())
                ? "DEV"
                : simulateRoleCode.trim().toUpperCase(Locale.ROOT);

        DbInstance instance = dbInstanceService.requireInstanceAccess(instanceId, user);
        String dbType = JdbcUrlSecurityValidator.validateDbType(instance.getDbType());
        String effectiveDb = (dbName != null && !dbName.isBlank())
                ? dbName.trim()
                : (instance.getDatabaseName() != null ? instance.getDatabaseName().trim() : "");
        String safeDb = JdbcUrlSecurityValidator.validateDbName(effectiveDb);

        SqlQueryService.validateReadOnlySql(sql, false, dbType);

        // 1. 加载直接脱敏规则 + 字段级血缘继承的派生视图/表脱敏规则
        List<DataMaskingRule> directRules = loadInstanceActiveRules(instanceId);
        List<ColumnLineageEdge> lineageEdges = loadInstanceLineageEdges(currentTenant(user), instanceId);
        Map<String, ColumnLineageEdge> lineageByTargetKey = new LinkedHashMap<>();
        List<DataMaskingRule> combinedRules = new ArrayList<>(directRules);

        for (ColumnLineageEdge edge : lineageEdges) {
            if (edge == null || edge.getTargetName() == null || edge.getTargetColumn() == null) continue;
            if (edge.getInheritedMaskLevel() == null || edge.getInheritedMaskLevel().isBlank()) continue;
            String tKey = (edge.getTargetName().trim() + "." + edge.getTargetColumn().trim()).toLowerCase(Locale.ROOT);
            lineageByTargetKey.putIfAbsent(tKey, edge);

            boolean hasDirect = directRules.stream().anyMatch(r ->
                    r.getTableName() != null && r.getColumnName() != null
                            && r.getTableName().equalsIgnoreCase(edge.getTargetName())
                            && r.getColumnName().equalsIgnoreCase(edge.getTargetColumn()));
            if (!hasDirect) {
                combinedRules.add(DataMaskingRule.builder()
                        .id(-Math.abs((long) tKey.hashCode()))
                        .tenantId(currentTenant(user))
                        .instanceId(instanceId)
                        .dbName(safeDb)
                        .tableName(edge.getTargetName().trim())
                        .columnName(edge.getTargetColumn().trim())
                        .ruleType(inheritedLevelToRuleType(edge.getInheritedMaskLevel(), edge.getSourceColumn(), directRules))
                        .status(1)
                        .description("字段血缘继承自 " + edge.getSourceTable() + "." + edge.getSourceColumn()
                                + " (" + edge.getInheritedMaskLevel() + ")")
                        .build());
            }
        }

        // 2. 提取本次 SQL 的投影字段血缘以识别衍生字段来源
        List<NextGenGovernanceService.ExtractedColumnEdge> queryEdges = Collections.emptyList();
        try {
            queryEdges = NextGenGovernanceService.extractColumnLineageFromSql(
                    sql, dbType, safeDb, "DRY_RUN_QUERY", "role_preview");
        } catch (Exception ignored) {
        }

        // 3. 检查模拟非特权角色下的敏感列侧信道违规（LIKE / ORDER BY / 区间比较）
        boolean simulatedIsPrivilegedBypass = "SUPER_ADMIN_RAW".equals(normRole);
        List<SqlMaskingResolver.SideChannelViolation> sideChannels = simulatedIsPrivilegedBypass
                ? Collections.emptyList()
                : SqlMaskingResolver.detectSensitiveSideChannelViolations(sql, dbType, safeDb, combinedRules);

        List<Map<String, Object>> sideChannelViews = new ArrayList<>();
        for (SqlMaskingResolver.SideChannelViolation v : sideChannels) {
            Map<String, Object> vm = new LinkedHashMap<>();
            vm.put("clause", v.clause());
            vm.put("column", v.column());
            vm.put("reason", v.reason());
            sideChannelViews.add(vm);
        }

        // 4. 在只读连接上采样 <= 20 行真实结果集（若无结果行则根据投影构造合成沙盒样本行）
        List<SqlMaskingResolver.ResultColumnMeta> colMetas = new ArrayList<>();
        List<Map<String, Object>> rawSampleRows = new ArrayList<>();
        boolean syntheticSample = false;

        String jdbcUrl = resolveReadPreferredJdbcUrl(instance, dbType, safeDb);
        String password = dbInstanceService.resolvePassword(instance);
        try (Connection conn = targetDataSourceManager.getConnection(instance, jdbcUrl, instance.getUsername(), password, QUERY_TIMEOUT_SEC)) {
            boolean ro = false;
            try {
                conn.setReadOnly(true);
                ro = true;
            } catch (Exception ignored) {
            }
            try (PreparedStatement ps = conn.prepareStatement(sql)) {
                ps.setQueryTimeout(QUERY_TIMEOUT_SEC);
                ps.setMaxRows(MAX_DRY_RUN_ROWS);
                try (ResultSet rs = ps.executeQuery()) {
                    ResultSetMetaData rsmd = rs.getMetaData();
                    int colCount = rsmd != null ? rsmd.getColumnCount() : 0;
                    for (int i = 1; i <= colCount; i++) {
                        String label = safeMeta(rsmd.getColumnLabel(i), "col_" + i);
                        String colName = safeMeta(rsmd.getColumnName(i), label);
                        String tblName = safeMeta(rsmd.getTableName(i), "");
                        String schemaName = safeMeta(rsmd.getCatalogName(i), safeDb);
                        colMetas.add(new SqlMaskingResolver.ResultColumnMeta(label, colName, tblName, schemaName));
                    }
                    while (rs.next() && rawSampleRows.size() < MAX_DRY_RUN_ROWS) {
                        Map<String, Object> row = new LinkedHashMap<>();
                        for (int i = 1; i <= colCount; i++) {
                            row.put(colMetas.get(i - 1).label(), rs.getObject(i));
                        }
                        rawSampleRows.add(row);
                    }
                }
            } finally {
                if (ro) {
                    try {
                        conn.setReadOnly(false);
                    } catch (Exception ignored) {
                    }
                }
            }
        } catch (Exception ex) {
            log.debug("角色脱敏预演使用离线 AST 元数据合成沙盒样本: {}", ex.getMessage());
        }

        if (colMetas.isEmpty()) {
            colMetas = buildSyntheticColMetasFromEdges(queryEdges, safeDb);
        }
        if (rawSampleRows.isEmpty() && !colMetas.isEmpty()) {
            syntheticSample = true;
            rawSampleRows.add(buildSyntheticPreviewRow(colMetas, combinedRules));
        }

        // 5. 计算模拟角色下的脱敏解析器决策 + 角色强化策略（如 OUTSOURCE/GUEST 升级 L3/L4 为全掩码）
        Map<Integer, SqlMaskingResolver.ResolvedMask> resolvedMasks = simulatedIsPrivilegedBypass
                ? Collections.emptyMap()
                : SqlMaskingResolver.resolveColumnMasks(sql, dbType, safeDb, combinedRules, colMetas);

        boolean strictExternalRole = normRole.contains("OUTSOURCE") || normRole.contains("EXTERNAL")
                || normRole.contains("GUEST") || normRole.contains("VENDOR");

        List<Map<String, Object>> ruleTrace = new ArrayList<>();
        Map<String, EffectiveColumnMask> effectiveByLabel = new LinkedHashMap<>();

        for (int i = 0; i < colMetas.size(); i++) {
            SqlMaskingResolver.ResultColumnMeta cm = colMetas.get(i);
            SqlMaskingResolver.ResolvedMask rm = resolvedMasks.get(i);

            // 检查血缘继承追踪信息
            String lineageOrigin = null;
            String inheritedLevel = null;
            for (NextGenGovernanceService.ExtractedColumnEdge qe : queryEdges) {
                if (qe.targetColumn().equalsIgnoreCase(cm.label()) || qe.targetColumn().equalsIgnoreCase(cm.columnName())) {
                    lineageOrigin = qe.sourceTable() + "." + qe.sourceColumn();
                    String lKey = lineageOrigin.toLowerCase(Locale.ROOT);
                    ColumnLineageEdge persistedEdge = lineageByTargetKey.get(lKey);
                    if (persistedEdge != null) {
                        inheritedLevel = persistedEdge.getInheritedMaskLevel();
                        lineageOrigin = persistedEdge.getSourceTable() + "." + persistedEdge.getSourceColumn()
                                + " -> " + lineageOrigin;
                    } else {
                        inheritedLevel = NextGenGovernanceService.resolveInheritedMaskLevel(
                                safeDb, qe.sourceTable(), qe.sourceColumn(), combinedRules);
                    }
                    break;
                }
            }

            boolean forceFull = rm != null && rm.forceFullMask();
            String ruleType = (rm != null && rm.rule() != null) ? rm.rule().getRuleType() : null;
            if (rm != null && strictExternalRole && ("L4".equals(inheritedLevel) || "ID_CARD".equalsIgnoreCase(ruleType)
                    || "BANK_CARD".equalsIgnoreCase(ruleType) || "PASSWORD".equalsIgnoreCase(ruleType))) {
                forceFull = true;
            }

            String strategy;
            if (rm == null) {
                strategy = "UNMASKED";
            } else if (forceFull) {
                strategy = "FULL_MASK";
            } else {
                strategy = ruleType != null ? ruleType : "FULL_MASK";
            }

            effectiveByLabel.put(cm.label(), new EffectiveColumnMask(
                    rm != null,
                    forceFull,
                    ruleType,
                    rm != null && rm.rule() != null ? rm.rule().getCustomRegex() : null,
                    rm != null && rm.rule() != null ? rm.rule().getCustomReplacement() : null,
                    strategy,
                    inheritedLevel));

            Map<String, Object> traceItem = new LinkedHashMap<>();
            traceItem.put("columnIndex", i);
            traceItem.put("columnLabel", cm.label());
            traceItem.put("column", cm.label());
            traceItem.put("columnName", cm.label());
            traceItem.put("physicalTable", cm.tableName());
            traceItem.put("physicalColumn", cm.columnName());
            traceItem.put("masked", rm != null);
            traceItem.put("effectiveStrategy", strategy);
            traceItem.put("maskType", strategy);
            traceItem.put("forceFullMask", forceFull);
            traceItem.put("matchedRuleType", ruleType);
            traceItem.put("displayRuleName", rm != null ? rm.displayRuleName() : "明文放行");
            traceItem.put("ruleName", rm != null ? rm.displayRuleName() : "明文放行");
            traceItem.put("lineageOrigin", lineageOrigin);
            traceItem.put("inheritedMaskLevel", inheritedLevel);
            ruleTrace.add(traceItem);
        }

        // 6. 构建同屏对比（管理员基准视图 vs 模拟角色脱敏视图）
        List<Map<String, Object>> baselineRows = new ArrayList<>();
        List<Map<String, Object>> simulatedRows = new ArrayList<>();
        List<List<Map<String, Object>>> sideBySideCells = new ArrayList<>();

        for (Map<String, Object> rawRow : rawSampleRows) {
            Map<String, Object> baseRow = new LinkedHashMap<>();
            Map<String, Object> simRow = new LinkedHashMap<>();
            List<Map<String, Object>> cellDiffs = new ArrayList<>();

            for (SqlMaskingResolver.ResultColumnMeta cm : colMetas) {
                String lbl = cm.label();
                Object rawVal = rawRow.get(lbl);
                EffectiveColumnMask eff = effectiveByLabel.get(lbl);

                // 基准列：对于 PASSWORD/SECRET_TOKEN 即使在沙盒基准列也仅显示部分脱敏摘要，严防凭证泄漏
                String baseStr = rawVal == null ? null : String.valueOf(rawVal);
                if (baseStr != null && "PASSWORD".equalsIgnoreCase(eff != null ? eff.ruleType() : null)) {
                    baseStr = maskPreviewBaselineSecret(baseStr);
                }
                baseRow.put(lbl, baseStr != null ? baseStr : rawVal);

                Object simVal = rawVal;
                if (rawVal != null && eff != null && eff.masked()) {
                    String s = String.valueOf(rawVal);
                    if (eff.forceFullMask()) {
                        simVal = maskingEngine.maskFull(s);
                    } else {
                        simVal = maskingEngine.mask(s, eff.ruleType(), eff.customRegex(), eff.customReplacement());
                    }
                }
                simRow.put(lbl, simVal);

                Map<String, Object> cell = new LinkedHashMap<>();
                cell.put("column", lbl);
                cell.put("baselineValue", baseRow.get(lbl));
                cell.put("simulatedValue", simVal);
                cell.put("masked", eff != null && eff.masked());
                cell.put("strategy", eff != null ? eff.strategy() : "UNMASKED");
                cell.put("inheritedMaskLevel", eff != null ? eff.inheritedLevel() : null);
                cellDiffs.add(cell);
            }
            baselineRows.add(baseRow);
            simulatedRows.add(simRow);
            sideBySideCells.add(cellDiffs);
        }

        long maskedColCount = ruleTrace.stream().filter(t -> Boolean.TRUE.equals(t.get("masked"))).count();
        Map<String, String> maskedColumnsMap = new LinkedHashMap<>();
        for (Map<String, Object> t : ruleTrace) {
            if (Boolean.TRUE.equals(t.get("masked"))) {
                maskedColumnsMap.put(String.valueOf(t.get("columnLabel")), String.valueOf(t.get("effectiveStrategy")));
            }
        }

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("instanceId", instanceId);
        out.put("dbName", safeDb);
        out.put("simulateRoleCode", normRole);
        out.put("strictExternalRolePolicy", strictExternalRole);
        out.put("syntheticSample", syntheticSample);
        out.put("columns", colMetas.stream().map(SqlMaskingResolver.ResultColumnMeta::label).toList());
        out.put("maskedColumnCount", maskedColCount);
        out.put("hitRuleCount", maskedColCount);
        out.put("maskedColumns", maskedColumnsMap);
        out.put("simulatedRoleBlockedBySideChannel", !sideChannelViews.isEmpty());
        out.put("sideChannelViolations", sideChannelViews);
        out.put("ruleTrace", ruleTrace);
        out.put("ruleTraces", ruleTrace);
        out.put("baselineRows", baselineRows);
        out.put("simulatedRows", simulatedRows);
        out.put("maskedRows", simulatedRows);
        out.put("rows", simulatedRows);
        out.put("sideBySideDiff", sideBySideCells);
        return out;
    }

    private record EffectiveColumnMask(
            boolean masked,
            boolean forceFullMask,
            String ruleType,
            String customRegex,
            String customReplacement,
            String strategy,
            String inheritedLevel) {
    }

    // =========================================================================
    // 3. 单文件离线可搜索 HTML（内嵌 SVG ER 关系图）与 Markdown 数据字典导出
    // =========================================================================

    public Map<String, Object> exportDatabaseDictionary(SysUser user,
                                                        Long instanceId,
                                                        String dbName,
                                                        String format) {
        requireUser(user);
        if (instanceId == null) {
            throw new BusinessException("A0400", "必须指定目标数据库实例 ID");
        }
        DbInstance instance = dbInstanceService.requireInstanceAccess(instanceId, user);
        String dbType = JdbcUrlSecurityValidator.validateDbType(instance.getDbType());
        String effectiveDb = (dbName != null && !dbName.isBlank())
                ? dbName.trim()
                : (instance.getDatabaseName() != null ? instance.getDatabaseName().trim() : "");
        String safeDb = JdbcUrlSecurityValidator.validateDbName(effectiveDb);
        if (safeDb.isEmpty()) {
            throw new BusinessException("A0400", "必须指定待导出数据字典的数据库名称");
        }

        String normFormat = normalizeDictionaryFormat(format);
        Map<String, String> piiTypeByTableCol = loadKnownPiiBadges(currentTenant(user), instanceId, safeDb);
        Map<String, String> maskRuleByTableCol = new LinkedHashMap<>();
        for (Map.Entry<String, DataMaskingRule> e : loadExistingRulesByTableCol(instanceId, safeDb).entrySet()) {
            maskRuleByTableCol.put(e.getKey(), e.getValue().getRuleType());
        }

        List<DictionaryTableMeta> tables = introspectDatabaseDictionaryMeta(
                instance, dbType, safeDb, piiTypeByTableCol, maskRuleByTableCol);
        String content = renderDatabaseDictionary(safeDb, dbType, tables, normFormat);

        int totalColumns = 0;
        int totalFks = 0;
        int totalPiiCols = 0;
        for (DictionaryTableMeta tm : tables) {
            totalColumns += tm.columns().size();
            totalFks += tm.foreignKeys().size();
            for (DictionaryColumnMeta cm : tm.columns()) {
                if (cm.piiType() != null && !cm.piiType().isBlank()) {
                    totalPiiCols++;
                }
            }
        }

        boolean isHtml = "HTML".equals(normFormat);
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("instanceId", instanceId);
        out.put("dbName", safeDb);
        out.put("dbType", dbType);
        out.put("format", normFormat);
        out.put("fileName", safeDb + "-data-dictionary." + (isHtml ? "html" : "md"));
        out.put("mimeType", isHtml ? "text/html;charset=UTF-8" : "text/markdown;charset=UTF-8");
        out.put("tableCount", tables.size());
        out.put("columnCount", totalColumns);
        out.put("foreignKeyCount", totalFks);
        out.put("piiColumnCount", totalPiiCols);
        out.put("generatedAt", Instant.now().toString());
        out.put("content", content);
        return out;
    }

    /**
     * 纯函数渲染离线单文件可检索 HTML（含内联 SVG 实体关系图）或 Markdown 数据字典。
     */
    public static String renderDatabaseDictionary(String dbName,
                                                  String dbType,
                                                  List<DictionaryTableMeta> tables,
                                                  String format) {
        List<DictionaryTableMeta> safeTables = tables != null ? tables : Collections.emptyList();
        String normFormat = normalizeDictionaryFormat(format);
        if ("MARKDOWN".equals(normFormat)) {
            return renderMarkdownDictionary(dbName, dbType, safeTables);
        }
        return renderHtmlDictionary(dbName, dbType, safeTables);
    }

    private static String renderHtmlDictionary(String dbName,
                                               String dbType,
                                               List<DictionaryTableMeta> tables) {
        int colTotal = 0;
        int fkTotal = 0;
        int piiTotal = 0;
        for (DictionaryTableMeta t : tables) {
            colTotal += t.columns().size();
            fkTotal += t.foreignKeys().size();
            for (DictionaryColumnMeta c : t.columns()) {
                if (c.piiType() != null && !c.piiType().isBlank()) piiTotal++;
            }
        }

        String svgEr = buildInlineErSvg(tables);
        StringBuilder sb = new StringBuilder(16384);
        sb.append("<!DOCTYPE html>\n<html lang=\"zh-CN\">\n<head>\n<meta charset=\"UTF-8\">\n");
        sb.append("<meta name=\"viewport\" content=\"width=device-width,initial-scale=1\">\n");
        sb.append("<title>数据字典 - ").append(escapeHtml(dbName)).append("</title>\n");
        sb.append("<style>\n");
        sb.append(":root{--bg:#f8fafc;--card:#ffffff;--ink:#0f172a;--muted:#475569;--line:#e2e8f0;--brand:#2563eb;--pii:#dc2626;--pk:#d97706;}\n");
        sb.append("*{box-sizing:border-box}body{margin:0;font-family:-apple-system,BlinkMacSystemFont,'Segoe UI','PingFang SC',sans-serif;background:var(--bg);color:var(--ink);line-height:1.5}\n");
        sb.append(".wrap{max-width:1240px;margin:0 auto;padding:28px 20px}\n");
        sb.append(".hdr{background:var(--card);border:1px solid var(--line);border-radius:12px;padding:22px 24px;margin-bottom:20px}\n");
        sb.append(".hdr h1{margin:0 0 8px;font-size:22px}.stats{display:flex;flex-wrap:wrap;gap:14px;color:var(--muted);font-size:13px}\n");
        sb.append(".stat-pill{background:#eff6ff;color:#1d4ed8;padding:4px 10px;border-radius:999px;font-weight:600}\n");
        sb.append(".search-bar{margin:16px 0 0}.search-bar input{width:100%;padding:10px 14px;border:1px solid #cbd5e1;border-radius:8px;font-size:14px}\n");
        sb.append(".er-box{background:var(--card);border:1px solid var(--line);border-radius:12px;padding:18px;margin-bottom:20px;overflow-x:auto}\n");
        sb.append(".tbl-card{background:var(--card);border:1px solid var(--line);border-radius:12px;padding:18px 20px;margin-bottom:16px}\n");
        sb.append(".tbl-title{display:flex;align-items:baseline;justify-content:space-between;gap:12px;margin-bottom:10px}\n");
        sb.append(".tbl-title h2{margin:0;font-size:17px;color:#1e293b}.tbl-comment{color:var(--muted);font-size:13px}\n");
        sb.append("table{width:100%;border-collapse:collapse;font-size:13px;margin-top:8px}th,td{border-bottom:1px solid var(--line);padding:8px 10px;text-align:left}\n");
        sb.append("th{background:#f1f5f9;color:#334155;font-weight:600}\n");
        sb.append(".badge{display:inline-block;padding:1px 7px;border-radius:4px;font-size:11px;font-weight:600;margin-right:4px}\n");
        sb.append(".b-pk{background:#fef3c7;color:#b45309}.b-fk{background:#e0e7ff;color:#3730a3}.b-pii{background:#fee2e2;color:#b91c1c}\n");
        sb.append("</style>\n</head>\n<body>\n<div class=\"wrap\">\n");
        sb.append("<header class=\"hdr\">\n");
        sb.append("<h1>数据库数据字典：").append(escapeHtml(dbName)).append("</h1>\n");
        sb.append("<div class=\"stats\">");
        sb.append("<span class=\"stat-pill\">引擎类型: ").append(escapeHtml(dbType)).append("</span>");
        sb.append("<span class=\"stat-pill\">数据表/视图: ").append(tables.size()).append("</span>");
        sb.append("<span class=\"stat-pill\">总字段数: ").append(colTotal).append("</span>");
        sb.append("<span class=\"stat-pill\">外键关系: ").append(fkTotal).append("</span>");
        sb.append("<span class=\"stat-pill\">PII 敏感字段: ").append(piiTotal).append("</span>");
        sb.append("</div>\n");
        sb.append("<div class=\"search-bar\"><input id=\"dict-search\" type=\"search\" placeholder=\"离线即时检索表名、字段名、中文注释或 PII 标签...\" oninput=\"filterDict(this.value)\"></div>\n");
        sb.append("</header>\n");

        sb.append("<section class=\"er-box\"><h3>实体关系拓扑图 (ER Diagram)</h3>\n").append(svgEr).append("\n</section>\n");

        for (DictionaryTableMeta tbl : tables) {
            Set<String> fkCols = new HashSet<>();
            Map<String, String> fkTargetByCol = new HashMap<>();
            for (DictionaryForeignKeyMeta fk : tbl.foreignKeys()) {
                fkCols.add(fk.fkColumn().toLowerCase(Locale.ROOT));
                fkTargetByCol.put(fk.fkColumn().toLowerCase(Locale.ROOT), fk.pkTable() + "." + fk.pkColumn());
            }

            StringBuilder searchTokens = new StringBuilder();
            searchTokens.append(tbl.tableName()).append(' ').append(safeStr(tbl.comment()));
            for (DictionaryColumnMeta cm : tbl.columns()) {
                searchTokens.append(' ').append(cm.columnName()).append(' ').append(safeStr(cm.comment()))
                        .append(' ').append(safeStr(cm.piiType()));
            }

            sb.append("<section class=\"tbl-card\" data-search=\"").append(escapeHtml(searchTokens.toString().toLowerCase(Locale.ROOT))).append("\">\n");
            sb.append("<div class=\"tbl-title\"><h2>").append(escapeHtml(tbl.tableName()))
                    .append(" <small style=\"font-weight:400;color:#64748b\">(").append(escapeHtml(safeStr(tbl.tableType()).isEmpty() ? "TABLE" : tbl.tableType())).append(")</small></h2>");
            sb.append("<span class=\"tbl-comment\">").append(escapeHtml(safeStr(tbl.comment()))).append("</span></div>\n");

            sb.append("<table><thead><tr><th>字段名</th><th>数据类型</th><th>允许空</th><th>默认值</th><th>键与敏感徽标</th><th>字段注释</th></tr></thead><tbody>\n");
            for (DictionaryColumnMeta col : tbl.columns()) {
                String lowerCol = col.columnName().toLowerCase(Locale.ROOT);
                sb.append("<tr><td><code>").append(escapeHtml(col.columnName())).append("</code></td>");
                sb.append("<td>").append(escapeHtml(safeStr(col.dataType()))).append("</td>");
                sb.append("<td>").append(col.nullable() ? "YES" : "NO").append("</td>");
                sb.append("<td>").append(escapeHtml(safeStr(col.defaultValue()))).append("</td><td>");
                if (col.primaryKey()) {
                    sb.append("<span class=\"badge b-pk\">PK</span>");
                }
                if (fkCols.contains(lowerCol)) {
                    sb.append("<span class=\"badge b-fk\" title=\"FK -> ").append(escapeHtml(fkTargetByCol.get(lowerCol))).append("\">FK -> ")
                            .append(escapeHtml(fkTargetByCol.get(lowerCol))).append("</span>");
                }
                if (col.piiType() != null && !col.piiType().isBlank()) {
                    sb.append("<span class=\"badge b-pii\">PII:").append(escapeHtml(col.piiType())).append("</span>");
                }
                sb.append("</td><td>").append(escapeHtml(safeStr(col.comment()))).append("</td></tr>\n");
            }
            sb.append("</tbody></table>\n");

            if (!tbl.indexes().isEmpty()) {
                sb.append("<div style=\"margin-top:10px;font-size:12px;color:#475569\"><strong>索引清单：</strong> ");
                for (int i = 0; i < tbl.indexes().size(); i++) {
                    DictionaryIndexMeta idx = tbl.indexes().get(i);
                    if (i > 0) sb.append(" | ");
                    sb.append(escapeHtml(idx.indexName())).append(idx.unique() ? " [UNIQUE](" : " (")
                            .append(escapeHtml(String.join(", ", idx.columns()))).append(")");
                }
                sb.append("</div>\n");
            }
            sb.append("</section>\n");
        }

        sb.append("<script>\nfunction filterDict(q){var kw=(q||'').trim().toLowerCase();var cards=document.querySelectorAll('.tbl-card');");
        sb.append("for(var i=0;i<cards.length;i++){var hay=cards[i].getAttribute('data-search')||'';cards[i].style.display=(!kw||hay.indexOf(kw)>=0)?'':'none';}}\n");
        sb.append("</script>\n</div>\n</body>\n</html>");
        return sb.toString();
    }

    private static String buildInlineErSvg(List<DictionaryTableMeta> tables) {
        if (tables.isEmpty()) {
            return "<svg viewBox=\"0 0 480 80\" width=\"480\" height=\"80\" xmlns=\"http://www.w3.org/2000/svg\">"
                    + "<rect x=\"4\" y=\"4\" width=\"472\" height=\"72\" rx=\"8\" fill=\"#f8fafc\" stroke=\"#cbd5e1\"/>"
                    + "<text x=\"240\" y=\"45\" text-anchor=\"middle\" fill=\"#64748b\" font-size=\"13\">当前数据库暂无数据表结构</text></svg>";
        }
        int shown = Math.min(tables.size(), 24);
        int colsPerRow = Math.min(3, Math.max(1, shown));
        int cardW = 240;
        int gapX = 56;
        int gapY = 36;
        int pad = 20;

        Map<String, int[]> boxCoords = new LinkedHashMap<>();
        int maxRowY = pad;
        int rowStart = 0;
        while (rowStart < shown) {
            int rowEnd = Math.min(shown, rowStart + colsPerRow);
            int rowMaxH = 80;
            for (int i = rowStart; i < rowEnd; i++) {
                int colLines = Math.min(6, tables.get(i).columns().size());
                int boxH = 38 + colLines * 18;
                rowMaxH = Math.max(rowMaxH, boxH);
            }
            for (int i = rowStart; i < rowEnd; i++) {
                int colIdx = i - rowStart;
                int x = pad + colIdx * (cardW + gapX);
                int colLines = Math.min(6, tables.get(i).columns().size());
                int boxH = 38 + colLines * 18;
                boxCoords.put(tables.get(i).tableName().toLowerCase(Locale.ROOT), new int[]{x, maxRowY, cardW, boxH});
            }
            maxRowY += rowMaxH + gapY;
            rowStart = rowEnd;
        }

        int svgW = pad * 2 + colsPerRow * cardW + Math.max(0, colsPerRow - 1) * gapX;
        int svgH = Math.max(120, maxRowY);

        StringBuilder svg = new StringBuilder(4096);
        svg.append("<svg viewBox=\"0 0 ").append(svgW).append(' ').append(svgH)
                .append("\" width=\"").append(svgW).append("\" height=\"").append(svgH)
                .append("\" xmlns=\"http://www.w3.org/2000/svg\" role=\"img\" aria-label=\"数据库实体关系图\">\n");
        svg.append("<defs><marker id=\"er-arrow\" markerWidth=\"8\" markerHeight=\"8\" refX=\"7\" refY=\"4\" orient=\"auto\">"
                + "<path d=\"M0,1 L7,4 L0,7 Z\" fill=\"#3b82f6\"/></marker></defs>\n");

        // 绘制外键连线
        for (int i = 0; i < shown; i++) {
            DictionaryTableMeta child = tables.get(i);
            int[] fromBox = boxCoords.get(child.tableName().toLowerCase(Locale.ROOT));
            if (fromBox == null) continue;
            for (DictionaryForeignKeyMeta fk : child.foreignKeys()) {
                int[] toBox = boxCoords.get(fk.pkTable().toLowerCase(Locale.ROOT));
                if (toBox == null || Arrays.equals(fromBox, toBox)) continue;
                int x1 = fromBox[0] + fromBox[2];
                int y1 = fromBox[1] + fromBox[3] / 2;
                int x2 = toBox[0];
                int y2 = toBox[1] + toBox[3] / 2;
                if (fromBox[0] > toBox[0]) {
                    x1 = fromBox[0];
                    x2 = toBox[0] + toBox[2];
                }
                int cx = (x1 + x2) / 2;
                svg.append("<path class=\"er-fk-edge\" d=\"M").append(x1).append(',').append(y1)
                        .append(" C").append(cx).append(',').append(y1)
                        .append(' ').append(cx).append(',').append(y2)
                        .append(' ').append(x2).append(',').append(y2)
                        .append("\" fill=\"none\" stroke=\"#3b82f6\" stroke-width=\"1.6\" marker-end=\"url(#er-arrow)\"/>\n");
            }
        }

        // 绘制实体框
        for (int i = 0; i < shown; i++) {
            DictionaryTableMeta tbl = tables.get(i);
            int[] box = boxCoords.get(tbl.tableName().toLowerCase(Locale.ROOT));
            int x = box[0];
            int y = box[1];
            int w = box[2];
            int h = box[3];
            svg.append("<g class=\"er-table-node\" transform=\"translate(").append(x).append(',').append(y).append(")\">");
            svg.append("<rect width=\"").append(w).append("\" height=\"").append(h)
                    .append("\" rx=\"8\" fill=\"#ffffff\" stroke=\"#94a3b8\" stroke-width=\"1.2\"/>");
            svg.append("<rect width=\"").append(w).append("\" height=\"28\" rx=\"8\" fill=\"#eff6ff\"/>");
            svg.append("<text x=\"10\" y=\"19\" font-size=\"12.5\" font-weight=\"700\" fill=\"#1e3a8a\">")
                    .append(escapeHtml(truncate(tbl.tableName(), 26))).append("</text>");

            int maxCols = Math.min(6, tbl.columns().size());
            for (int cIdx = 0; cIdx < maxCols; cIdx++) {
                DictionaryColumnMeta col = tbl.columns().get(cIdx);
                int cy = 44 + cIdx * 18;
                String prefix = col.primaryKey() ? "[PK] " : ((col.piiType() != null && !col.piiType().isBlank()) ? "[PII] " : "• ");
                String fill = (col.piiType() != null && !col.piiType().isBlank()) ? "#b91c1c" : (col.primaryKey() ? "#b45309" : "#334155");
                svg.append("<text x=\"10\" y=\"").append(cy).append("\" font-size=\"11.5\" fill=\"").append(fill).append("\">")
                        .append(escapeHtml(truncate(prefix + col.columnName() + " : " + safeStr(col.dataType()), 32)))
                        .append("</text>");
            }
            svg.append("</g>\n");
        }
        svg.append("</svg>");
        return svg.toString();
    }

    private static String renderMarkdownDictionary(String dbName,
                                                   String dbType,
                                                   List<DictionaryTableMeta> tables) {
        int colTotal = 0;
        int fkTotal = 0;
        int piiTotal = 0;
        for (DictionaryTableMeta t : tables) {
            colTotal += t.columns().size();
            fkTotal += t.foreignKeys().size();
            for (DictionaryColumnMeta c : t.columns()) {
                if (c.piiType() != null && !c.piiType().isBlank()) piiTotal++;
            }
        }

        StringBuilder md = new StringBuilder(8192);
        md.append("# 数据库数据字典：`").append(dbName).append("`\n\n");
        md.append("- **数据库引擎**：`").append(dbType).append("`\n");
        md.append("- **数据表/视图总数**：").append(tables.size()).append("\n");
        md.append("- **字段总数**：").append(colTotal).append("\n");
        md.append("- **外键引用关系数**：").append(fkTotal).append("\n");
        md.append("- **PII 敏感隐私字段数**：").append(piiTotal).append("\n\n");

        if (fkTotal > 0) {
            md.append("## 实体外键关系总览\n\n");
            md.append("| 子表 | 外键字段 | 参照父表 | 父表主键字段 | 约束名 |\n");
            md.append("| --- | --- | --- | --- | --- |\n");
            for (DictionaryTableMeta t : tables) {
                for (DictionaryForeignKeyMeta fk : t.foreignKeys()) {
                    md.append("| `").append(escapeMd(t.tableName())).append("` | `").append(escapeMd(fk.fkColumn()))
                            .append("` | `").append(escapeMd(fk.pkTable())).append("` | `").append(escapeMd(fk.pkColumn()))
                            .append("` | ").append(escapeMd(safeStr(fk.fkName()))).append(" |\n");
                }
            }
            md.append("\n");
        }

        for (DictionaryTableMeta tbl : tables) {
            Set<String> fkCols = new HashSet<>();
            for (DictionaryForeignKeyMeta fk : tbl.foreignKeys()) {
                fkCols.add(fk.fkColumn().toLowerCase(Locale.ROOT));
            }
            md.append("## 表：`").append(escapeMd(tbl.tableName())).append("`");
            if (tbl.comment() != null && !tbl.comment().isBlank()) {
                md.append(" — ").append(escapeMd(tbl.comment()));
            }
            md.append("\n\n");
            md.append("| 字段名 | 数据类型 | 允许空 | 默认值 | 键约束 | 敏感标识 | 注释 |\n");
            md.append("| --- | --- | --- | --- | --- | --- | --- |\n");
            for (DictionaryColumnMeta col : tbl.columns()) {
                List<String> keys = new ArrayList<>();
                if (col.primaryKey()) keys.add("PK");
                if (fkCols.contains(col.columnName().toLowerCase(Locale.ROOT))) keys.add("FK");
                String piiBadge = (col.piiType() != null && !col.piiType().isBlank())
                        ? ("`PII:" + col.piiType() + "`")
                        : "-";
                md.append("| `").append(escapeMd(col.columnName())).append("` | ")
                        .append(escapeMd(safeStr(col.dataType()))).append(" | ")
                        .append(col.nullable() ? "YES" : "NO").append(" | ")
                        .append(escapeMd(safeStr(col.defaultValue()))).append(" | ")
                        .append(keys.isEmpty() ? "-" : String.join(",", keys)).append(" | ")
                        .append(piiBadge).append(" | ")
                        .append(escapeMd(safeStr(col.comment()))).append(" |\n");
            }
            if (!tbl.indexes().isEmpty()) {
                md.append("\n**索引定义**：\n");
                for (DictionaryIndexMeta idx : tbl.indexes()) {
                    md.append("- `").append(escapeMd(idx.indexName())).append("`")
                            .append(idx.unique() ? " (UNIQUE): " : ": ")
                            .append("`(").append(escapeMd(String.join(", ", idx.columns()))).append(")`\n");
                }
            }
            md.append("\n");
        }
        return md.toString();
    }

    // =========================================================================
    // 内部元数据采集与连接辅助
    // =========================================================================

    private List<DictionaryTableMeta> introspectDatabaseDictionaryMeta(
            DbInstance instance,
            String dbType,
            String safeDb,
            Map<String, String> piiByTableCol,
            Map<String, String> maskByTableCol) {
        String jdbcUrl = resolveReadPreferredJdbcUrl(instance, dbType, safeDb);
        String password = dbInstanceService.resolvePassword(instance);
        List<DictionaryTableMeta> tables = new ArrayList<>();

        try (Connection conn = targetDataSourceManager.getConnection(instance, jdbcUrl, instance.getUsername(), password, QUERY_TIMEOUT_SEC)) {
            boolean ro = false;
            try {
                conn.setReadOnly(true);
                ro = true;
            } catch (Exception ignored) {
            }
            try {
                DatabaseMetaData md = conn.getMetaData();
                String catalog = isMysqlFamily(dbType) ? safeDb : conn.getCatalog();
                String schemaPattern = isMysqlFamily(dbType) ? null : safeDb;

                record RawTbl(String name, String type, String remarks) {}
                List<RawTbl> rawTables = new ArrayList<>();
                try (ResultSet trs = md.getTables(catalog, schemaPattern, "%", new String[]{"TABLE", "VIEW"})) {
                    while (trs.next()) {
                        String tbl = trs.getString("TABLE_NAME");
                        if (tbl == null || tbl.isBlank()) continue;
                        rawTables.add(new RawTbl(
                                tbl.trim(),
                                safeStr(trs.getString("TABLE_TYPE")),
                                safeStr(trs.getString("REMARKS"))));
                        if (rawTables.size() >= MAX_SCAN_TABLES) break;
                    }
                }

                for (RawTbl rt : rawTables) {
                    Set<String> pkCols = new HashSet<>();
                    try (ResultSet pkRs = md.getPrimaryKeys(catalog, schemaPattern, rt.name())) {
                        while (pkRs.next()) {
                            String c = pkRs.getString("COLUMN_NAME");
                            if (c != null) pkCols.add(c.trim().toLowerCase(Locale.ROOT));
                        }
                    } catch (Exception ignored) {
                    }

                    List<DictionaryForeignKeyMeta> fks = new ArrayList<>();
                    try (ResultSet fkRs = md.getImportedKeys(catalog, schemaPattern, rt.name())) {
                        while (fkRs.next()) {
                            String fkCol = safeStr(fkRs.getString("FKCOLUMN_NAME"));
                            String pkTbl = safeStr(fkRs.getString("PKTABLE_NAME"));
                            String pkCol = safeStr(fkRs.getString("PKCOLUMN_NAME"));
                            String fkName = safeStr(fkRs.getString("FK_NAME"));
                            if (!fkCol.isEmpty() && !pkTbl.isEmpty()) {
                                fks.add(new DictionaryForeignKeyMeta(fkName, fkCol, pkTbl, pkCol));
                            }
                        }
                    } catch (Exception ignored) {
                    }

                    Map<String, List<String>> idxCols = new LinkedHashMap<>();
                    Map<String, Boolean> idxUnique = new LinkedHashMap<>();
                    try (ResultSet idxRs = md.getIndexInfo(catalog, schemaPattern, rt.name(), false, true)) {
                        while (idxRs.next()) {
                            String idxName = safeStr(idxRs.getString("INDEX_NAME"));
                            String colName = safeStr(idxRs.getString("COLUMN_NAME"));
                            if (idxName.isEmpty() || colName.isEmpty()) continue;
                            boolean nonUnique = idxRs.getBoolean("NON_UNIQUE");
                            idxUnique.putIfAbsent(idxName, !nonUnique);
                            idxCols.computeIfAbsent(idxName, k -> new ArrayList<>()).add(colName);
                        }
                    } catch (Exception ignored) {
                    }
                    List<DictionaryIndexMeta> indexes = new ArrayList<>();
                    for (Map.Entry<String, List<String>> e : idxCols.entrySet()) {
                        indexes.add(new DictionaryIndexMeta(
                                e.getKey(),
                                Boolean.TRUE.equals(idxUnique.get(e.getKey())),
                                e.getValue()));
                    }

                    List<DictionaryColumnMeta> cols = new ArrayList<>();
                    try (ResultSet crs = md.getColumns(catalog, schemaPattern, rt.name(), "%")) {
                        while (crs.next()) {
                            String colName = safeStr(crs.getString("COLUMN_NAME"));
                            if (colName.isEmpty()) continue;
                            String typeName = safeStr(crs.getString("TYPE_NAME"));
                            int colSize = 0;
                            try { colSize = crs.getInt("COLUMN_SIZE"); } catch (Exception ignored) {}
                            String fullType = (colSize > 0 && colSize <= 65535 && typeName.toUpperCase(Locale.ROOT).contains("CHAR"))
                                    ? (typeName + "(" + colSize + ")")
                                    : typeName;
                            boolean nullable = !"NO".equalsIgnoreCase(safeStr(crs.getString("IS_NULLABLE")));
                            String defVal = safeStr(crs.getString("COLUMN_DEF"));
                            String remarks = safeStr(crs.getString("REMARKS"));
                            boolean isPk = pkCols.contains(colName.toLowerCase(Locale.ROOT));

                            String tcKey = (rt.name() + "." + colName).toLowerCase(Locale.ROOT);
                            String piiType = piiByTableCol.get(tcKey);
                            String maskType = maskByTableCol.get(tcKey);
                            if (piiType == null && maskType != null) {
                                piiType = maskType;
                            }
                            if (piiType == null) {
                                piiType = classifySemanticType(colName, remarks);
                            }
                            if (maskType == null && piiType != null) {
                                maskType = defaultMaskTypeForPii(piiType);
                            }

                            cols.add(new DictionaryColumnMeta(
                                    colName, fullType, nullable, defVal, isPk, remarks, piiType, maskType));
                        }
                    }

                    tables.add(new DictionaryTableMeta(rt.name(), rt.type(), rt.remarks(), cols, fks, indexes));
                }
            } finally {
                if (ro) {
                    try {
                        conn.setReadOnly(false);
                    } catch (Exception ignored) {
                    }
                }
            }
        } catch (BusinessException be) {
            throw be;
        } catch (Exception ex) {
            throw new BusinessException("B0500", "数据库数据字典元数据读取失败：" + SqlQueryService.sanitizeDbError(ex));
        }
        return tables;
    }

    private Map<String, List<String>> sampleTableRowsBounded(Connection conn,
                                                             SqlDialect dialect,
                                                             String dbType,
                                                             String tableName,
                                                             List<String> columnNames,
                                                             int boundedLimit) {
        Map<String, List<String>> samples = new LinkedHashMap<>();
        if (columnNames.isEmpty() || !SAFE_IDENTIFIER.matcher(tableName).matches()) {
            return samples;
        }
        List<String> safeCols = new ArrayList<>();
        for (String col : columnNames) {
            if (SAFE_IDENTIFIER.matcher(col).matches()) {
                safeCols.add(col);
                samples.put(col, new ArrayList<>());
            }
        }
        if (safeCols.isEmpty()) return samples;

        int cap = Math.max(1, Math.min(boundedLimit, MAX_SAMPLE_ROWS));
        StringBuilder colClause = new StringBuilder();
        for (int i = 0; i < safeCols.size(); i++) {
            if (i > 0) colClause.append(", ");
            colClause.append(dialect.quoteIdentifier(safeCols.get(i)));
        }
        String quotedTbl = dialect.quoteIdentifier(tableName);
        String sampleSql;
        if ("sqlserver".equals(dbType) || "mssql".equals(dbType)) {
            sampleSql = "SELECT TOP " + cap + " " + colClause + " FROM " + quotedTbl;
        } else if ("oracle".equals(dbType)) {
            sampleSql = "SELECT " + colClause + " FROM " + quotedTbl + " FETCH FIRST " + cap + " ROWS ONLY";
        } else {
            sampleSql = "SELECT " + colClause + " FROM " + quotedTbl + " LIMIT " + cap;
        }

        try (Statement st = conn.createStatement()) {
            st.setQueryTimeout(QUERY_TIMEOUT_SEC);
            st.setMaxRows(cap);
            try (ResultSet rs = st.executeQuery(sampleSql)) {
                int rowsRead = 0;
                while (rs.next() && rowsRead < cap) {
                    rowsRead++;
                    for (int i = 0; i < safeCols.size(); i++) {
                        Object obj = rs.getObject(i + 1);
                        if (obj != null && !(obj instanceof byte[])) {
                            String val = String.valueOf(obj);
                            if (val.length() <= 512) {
                                samples.get(safeCols.get(i)).add(val);
                            }
                        }
                    }
                }
            }
        } catch (Exception ex) {
            log.debug("表 {} 有界抽样跳过（仅使用元数据语义识别）: {}", tableName, ex.getMessage());
        }
        return samples;
    }

    private Map<String, DataMaskingRule> loadExistingRulesByTableCol(Long instanceId, String dbName) {
        Map<String, DataMaskingRule> map = new LinkedHashMap<>();
        for (DataMaskingRule r : loadInstanceActiveRules(instanceId)) {
            if (r == null || r.getTableName() == null || r.getColumnName() == null) continue;
            if (r.getDbName() != null && !r.getDbName().isBlank() && !r.getDbName().equalsIgnoreCase(dbName)) {
                continue;
            }
            map.put((r.getTableName().trim() + "." + r.getColumnName().trim()).toLowerCase(Locale.ROOT), r);
        }
        return map;
    }

    private List<DataMaskingRule> loadInstanceActiveRules(Long instanceId) {
        if (dataMaskingRuleService != null) {
            List<DataMaskingRule> list = dataMaskingRuleService.listActiveRulesForInstance(instanceId);
            return list != null ? list : Collections.emptyList();
        }
        if (dataMaskingRuleMapper != null) {
            List<DataMaskingRule> list = dataMaskingRuleMapper.selectList(new QueryWrapper<DataMaskingRule>()
                    .eq("instance_id", instanceId)
                    .eq("status", 1));
            return list != null ? list : Collections.emptyList();
        }
        return Collections.emptyList();
    }

    private List<ColumnLineageEdge> loadInstanceLineageEdges(String tenantId, Long instanceId) {
        if (lineageEdgeMapper == null) return Collections.emptyList();
        try {
            List<ColumnLineageEdge> list = lineageEdgeMapper.selectList(new QueryWrapper<ColumnLineageEdge>()
                    .eq("tenant_id", tenantId)
                    .eq("source_instance_id", instanceId)
                    .last("LIMIT 1000"));
            return list != null ? list : Collections.emptyList();
        } catch (Exception e) {
            return Collections.emptyList();
        }
    }

    private Map<String, String> loadKnownPiiBadges(String tenantId, Long instanceId, String safeDb) {
        Map<String, String> out = new LinkedHashMap<>();
        if (piiFindingMapper == null) return out;
        try {
            List<PiiDiscoveryFinding> findings = piiFindingMapper.selectList(new QueryWrapper<PiiDiscoveryFinding>()
                    .eq("tenant_id", tenantId)
                    .eq("instance_id", instanceId)
                    .eq("db_name", safeDb)
                    .last("LIMIT 1000"));
            if (findings != null) {
                for (PiiDiscoveryFinding f : findings) {
                    if (f != null && f.getTableName() != null && f.getColumnName() != null) {
                        out.put((f.getTableName().trim() + "." + f.getColumnName().trim()).toLowerCase(Locale.ROOT),
                                f.getDetectedPiiType());
                    }
                }
            }
        } catch (Exception ignored) {
        }
        return out;
    }

    private static String inheritedLevelToRuleType(String level, String sourceColumn, List<DataMaskingRule> directRules) {
        if (sourceColumn != null && directRules != null) {
            for (DataMaskingRule r : directRules) {
                if (r != null && sourceColumn.equalsIgnoreCase(r.getColumnName()) && r.getRuleType() != null) {
                    return r.getRuleType();
                }
            }
        }
        if ("L4".equalsIgnoreCase(level)) return "PASSWORD";
        if ("L3".equalsIgnoreCase(level)) return "PHONE";
        if ("L2".equalsIgnoreCase(level)) return "EMAIL";
        return "PASSWORD";
    }

    private static List<SqlMaskingResolver.ResultColumnMeta> buildSyntheticColMetasFromEdges(
            List<NextGenGovernanceService.ExtractedColumnEdge> edges, String safeDb) {
        List<SqlMaskingResolver.ResultColumnMeta> metas = new ArrayList<>();
        Set<String> seen = new HashSet<>();
        for (NextGenGovernanceService.ExtractedColumnEdge e : edges) {
            if (seen.add(e.targetColumn().toLowerCase(Locale.ROOT))) {
                metas.add(new SqlMaskingResolver.ResultColumnMeta(
                        e.targetColumn(), e.sourceColumn(), e.sourceTable(), safeDb));
            }
        }
        return metas;
    }

    private static Map<String, Object> buildSyntheticPreviewRow(
            List<SqlMaskingResolver.ResultColumnMeta> colMetas,
            List<DataMaskingRule> rules) {
        Map<String, Object> row = new LinkedHashMap<>();
        for (SqlMaskingResolver.ResultColumnMeta cm : colMetas) {
            String rt = null;
            for (DataMaskingRule r : rules) {
                if (r != null && r.getColumnName() != null
                        && (r.getColumnName().equalsIgnoreCase(cm.columnName())
                        || r.getColumnName().equalsIgnoreCase(cm.label()))) {
                    rt = r.getRuleType();
                    break;
                }
            }
            String sampleVal = switch (rt != null ? rt.toUpperCase(Locale.ROOT) : "") {
                case "PHONE" -> "13800138000";
                case "ID_CARD" -> "110101199003077758";
                case "BANK_CARD" -> "6222021234567890123";
                case "EMAIL" -> "demo.user@example.com";
                case "NAME" -> "张测试";
                case "ADDRESS" -> "北京市海淀区示例路100号";
                case "PASSWORD" -> "SyntheticSecretTokenValue";
                default -> "sample_value_01";
            };
            row.put(cm.label(), sampleVal);
        }
        return row;
    }

    private static String maskPreviewBaselineSecret(String val) {
        if (val == null || val.length() <= 4) return "****";
        return val.substring(0, 2) + "****(基准已保护)";
    }

    private void requireSecurityOrAdminRole(SysUser user) {
        requireUser(user);
        String[] allowed = {"ADMIN", "SUPER_ADMIN", "DBA", "SECURITY_ADMIN", "SEC_ADMIN"};
        if (privilegeGuard != null) {
            if (!privilegeGuard.hasAnyRole(user, allowed)) {
                throw new BusinessException("A0301", "权限不足：仅安全管理员或 DBA 可执行此敏感治理操作");
            }
            return;
        }
        String rawRole = user.getRole() != null ? user.getRole() : "";
        for (String tok : rawRole.split("[,\\[\\]\\s\"']+")) {
            String norm = tok.trim().toUpperCase(Locale.ROOT);
            for (String a : allowed) {
                if (a.equals(norm)) return;
            }
        }
        throw new BusinessException("A0301", "权限不足：仅安全管理员或 DBA 可执行此敏感治理操作");
    }

    private static String resolveReadPreferredJdbcUrl(DbInstance instance, String dbType, String safeDb) {
        String base = (instance.getReadOnlyJdbcUrl() != null && !instance.getReadOnlyJdbcUrl().isBlank())
                ? instance.getReadOnlyJdbcUrl().trim()
                : instance.getJdbcUrl();
        return safeDb.isEmpty() ? base : JdbcUrlSecurityValidator.withDatabase(dbType, base, safeDb);
    }

    private static String normalizeDictionaryFormat(String format) {
        if (format == null || format.isBlank()) return "HTML";
        String up = format.trim().toUpperCase(Locale.ROOT);
        if ("MD".equals(up) || "MARKDOWN".equals(up)) return "MARKDOWN";
        return "HTML";
    }

    private static boolean isMysqlFamily(String dbType) {
        return "mysql".equals(dbType) || "mariadb".equals(dbType) || "tidb".equals(dbType) || "oceanbase".equals(dbType);
    }

    private static void requireUser(SysUser user) {
        if (user == null || user.getUsername() == null || user.getUsername().isBlank()) {
            throw new BusinessException("A0220", "未登录或登录凭据已过期");
        }
    }

    private static String currentTenant(SysUser user) {
        if (user != null && user.getTenantId() != null && !user.getTenantId().isBlank()) {
            return user.getTenantId().trim();
        }
        String t = TenantContextHolder.getTenantId();
        return (t == null || t.isBlank() || "public".equalsIgnoreCase(t)) ? "1" : t.trim();
    }

    private static String safeMeta(String val, String fallback) {
        return (val != null && !val.isBlank()) ? val.trim() : fallback;
    }

    private static String safeStr(String s) {
        return s == null ? "" : s.trim();
    }

    private static String truncate(String s, int maxLen) {
        if (s == null) return "";
        return s.length() <= maxLen ? s : s.substring(0, maxLen);
    }

    private static String escapeHtml(String s) {
        if (s == null || s.isEmpty()) return "";
        StringBuilder out = new StringBuilder(s.length() + 16);
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            switch (c) {
                case '&' -> out.append("&amp;");
                case '<' -> out.append("&lt;");
                case '>' -> out.append("&gt;");
                case '"' -> out.append("&quot;");
                case '\'' -> out.append("&#39;");
                default -> out.append(c);
            }
        }
        return out.toString();
    }

    private static String escapeMd(String s) {
        if (s == null || s.isEmpty()) return "";
        return s.replace("|", "\\|").replace("\r", " ").replace("\n", " ").trim();
    }
}
