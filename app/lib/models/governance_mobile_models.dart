import 'dart:convert';
import 'compliance_models.dart';

/// 移动端受控脱敏应急点查 SQL 守卫：
/// 1. 仅放行单条只读 SELECT 语句，严禁写操作、DDL、多语句与锁表子句；
/// 2. 强制注入或收敛 LIMIT <= 20，严守最小必要行配额原则。
class EmergencyLookupSqlGuard {
  static const int maxEmergencyRows = 20;

  static final RegExp _identifierPattern = RegExp(r'^[A-Za-z_][A-Za-z0-9_$]{0,63}$');
  static final RegExp _numericLiteralPattern = RegExp(r'^-?\d+(?:\.\d+)?$');
  static final RegExp _selectHeadPattern =
      RegExp(r'^SELECT(?:\s|\(|\*)', caseSensitive: false);
  static final RegExp _forbiddenKeywordsPattern = RegExp(
    r'\b(INSERT|UPDATE|DELETE|DROP|ALTER|TRUNCATE|CREATE|REPLACE|MERGE|'
    r'GRANT|REVOKE|CALL|EXEC|EXECUTE|LOAD|OUTFILE|DUMPFILE|LOCK|UNLOCK|'
    r'KILL|FLUSH|RESET|PURGE|RENAME|HANDLER|PREPARE|DEALLOCATE|SET|'
    r'BEGIN|COMMIT|ROLLBACK|SAVEPOINT|INTO|SLEEP|BENCHMARK)\b',
    caseSensitive: false,
  );
  static final RegExp _forLockPattern = RegExp(
    r'\bFOR\s+(?:UPDATE|SHARE|NO\s+KEY\s+UPDATE|KEY\s+SHARE)\b',
    caseSensitive: false,
  );
  static final RegExp _limitOffsetCommaPattern = RegExp(
    r'\bLIMIT\s+(\d+)\s*,\s*(\d+)\s*$',
    caseSensitive: false,
  );
  static final RegExp _limitWithOffsetKeywordPattern = RegExp(
    r'\bLIMIT\s+(\d+)\s+OFFSET\s+(\d+)\s*$',
    caseSensitive: false,
  );
  static final RegExp _limitSimplePattern = RegExp(
    r'\bLIMIT\s+(\d+)\s*$',
    caseSensitive: false,
  );
  static final RegExp _limitAllPattern = RegExp(
    r'\bLIMIT\s+ALL\s*$',
    caseSensitive: false,
  );

  /// 校验库名 / 表名 / 字段名是否满足安全标识符白名单
  static bool isSafeIdentifier(String input) {
    final trimmed = input.trim();
    return trimmed.isNotEmpty && _identifierPattern.hasMatch(trimmed);
  }

  /// 基于库/表/索引列与等值条件构造安全的单条只读应急点查 SQL（强制 LIMIT <= 20）
  static String buildPointLookupSql({
    required String tableName,
    required String keyColumn,
    required String keyValue,
    int limit = maxEmergencyRows,
    bool forceStringLiteral = false,
  }) {
    final safeTable = tableName.trim();
    final safeColumn = keyColumn.trim();
    final safeValue = keyValue.trim();

    if (!isSafeIdentifier(safeTable)) {
      throw const ApiException(
        code: 'A0400',
        message: '表名包含非法字符，仅允许字母、数字、下划线与 \$',
      );
    }
    if (!isSafeIdentifier(safeColumn)) {
      throw const ApiException(
        code: 'A0400',
        message: '主键或索引列名包含非法字符，仅允许字母、数字、下划线与 \$',
      );
    }
    if (safeValue.isEmpty) {
      throw const ApiException(
        code: 'A0400',
        message: '请输入主键或索引列的等值检索条件',
      );
    }

    final safeLimit = limit.clamp(1, maxEmergencyRows);
    final String valueExpr;
    if (!forceStringLiteral && _numericLiteralPattern.hasMatch(safeValue)) {
      valueExpr = safeValue;
    } else {
      final escaped = safeValue.replaceAll("'", "''");
      valueExpr = "'$escaped'";
    }

    final rawSql = 'SELECT * FROM `$safeTable` WHERE `$safeColumn` = $valueExpr LIMIT $safeLimit';
    return enforceReadOnlySelectLimit(rawSql, maxRows: safeLimit);
  }

  /// 严格校验单条只读 SELECT 并强制注入或限制 LIMIT <= 20
  static String enforceReadOnlySelectLimit(
    String rawSql, {
    int maxRows = maxEmergencyRows,
  }) {
    final effectiveLimit = maxRows.clamp(1, maxEmergencyRows);
    final trimmed = rawSql.trim();
    if (trimmed.isEmpty) {
      throw const ApiException(
        code: 'A0400',
        message: '请输入待执行的只读 SELECT 查询语句',
      );
    }

    // 去除末尾单个分号及空白
    var cleanSql = trimmed;
    if (cleanSql.endsWith(';')) {
      cleanSql = cleanSql.substring(0, cleanSql.length - 1).trimRight();
    }
    if (cleanSql.isEmpty) {
      throw const ApiException(
        code: 'A0400',
        message: '请输入有效的只读 SELECT 查询语句',
      );
    }

    // 构建等长掩码串：屏蔽字面量字符串、反引号标识符与普通注释，并拦截条件注释与未闭合语法
    final masked = _maskLiteralsAndComments(cleanSql);
    final maskedTrimmed = masked.trim();

    if (maskedTrimmed.isEmpty) {
      throw const ApiException(
        code: 'A0400',
        message: 'SQL 内容为空或仅包含注释',
      );
    }

    if (maskedTrimmed.contains(';')) {
      throw const ApiException(
        code: 'A0400',
        message: '应急点查仅允许单条只读 SELECT，严禁拼接多条语句',
      );
    }

    if (!_selectHeadPattern.hasMatch(maskedTrimmed)) {
      throw const ApiException(
        code: 'A0400',
        message: '应急点查仅允许只读 SELECT 语句，已拦截写操作或非查询指令',
      );
    }

    if (_forLockPattern.hasMatch(maskedTrimmed)) {
      throw const ApiException(
        code: 'A0400',
        message: '应急点查严禁携带 FOR UPDATE / FOR SHARE 加锁子句',
      );
    }

    final forbiddenMatch = _forbiddenKeywordsPattern.firstMatch(maskedTrimmed);
    if (forbiddenMatch != null) {
      final kw = forbiddenMatch.group(1)?.toUpperCase() ?? 'WRITE';
      throw ApiException(
        code: 'A0400',
        message: '检测到受限关键字 $kw，应急点查仅允许纯只读 SELECT',
      );
    }

    // 校验并收敛末尾 LIMIT 子句（使用掩码串定位，避免误伤字符串常量或子查询）
    final mComma = _limitOffsetCommaPattern.firstMatch(masked);
    if (mComma != null) {
      final offset = int.tryParse(mComma.group(1) ?? '0') ?? 0;
      final count = int.tryParse(mComma.group(2) ?? '0') ?? 0;
      final safeCount =
          (count <= 0 || count > effectiveLimit) ? effectiveLimit : count;
      return '${cleanSql.substring(0, mComma.start)}LIMIT $offset, $safeCount';
    }

    final mOffset = _limitWithOffsetKeywordPattern.firstMatch(masked);
    if (mOffset != null) {
      final count = int.tryParse(mOffset.group(1) ?? '0') ?? 0;
      final offset = int.tryParse(mOffset.group(2) ?? '0') ?? 0;
      final safeCount =
          (count <= 0 || count > effectiveLimit) ? effectiveLimit : count;
      return '${cleanSql.substring(0, mOffset.start)}LIMIT $safeCount OFFSET $offset';
    }

    final mSimple = _limitSimplePattern.firstMatch(masked);
    if (mSimple != null) {
      final count = int.tryParse(mSimple.group(1) ?? '0') ?? 0;
      final safeCount =
          (count <= 0 || count > effectiveLimit) ? effectiveLimit : count;
      return '${cleanSql.substring(0, mSimple.start)}LIMIT $safeCount';
    }

    final mAll = _limitAllPattern.firstMatch(masked);
    if (mAll != null) {
      return '${cleanSql.substring(0, mAll.start)}LIMIT $effectiveLimit';
    }

    return '$cleanSql LIMIT $effectiveLimit';
  }

  /// 将字符串常量、反引号标识符和注释替换为空格（保持索引长度一致）
  static String _maskLiteralsAndComments(String sql) {
    final buf = StringBuffer();
    final len = sql.length;
    var i = 0;

    while (i < len) {
      final ch = sql[i];

      // 单引号字符串 '...'
      if (ch == "'") {
        buf.write(' ');
        i++;
        var closed = false;
        while (i < len) {
          if (sql[i] == '\\' && i + 1 < len) {
            buf.write('  ');
            i += 2;
            continue;
          }
          if (sql[i] == "'") {
            if (i + 1 < len && sql[i + 1] == "'") {
              buf.write('  ');
              i += 2;
              continue;
            }
            buf.write(' ');
            i++;
            closed = true;
            break;
          }
          buf.write(' ');
          i++;
        }
        if (!closed) {
          throw const ApiException(
            code: 'A0400',
            message: 'SQL 语法不完整，存在未闭合的单引号字符串',
          );
        }
        continue;
      }

      // 双引号字符串 / 标识符 "..."
      if (ch == '"') {
        buf.write(' ');
        i++;
        var closed = false;
        while (i < len) {
          if (sql[i] == '\\' && i + 1 < len) {
            buf.write('  ');
            i += 2;
            continue;
          }
          if (sql[i] == '"') {
            if (i + 1 < len && sql[i + 1] == '"') {
              buf.write('  ');
              i += 2;
              continue;
            }
            buf.write(' ');
            i++;
            closed = true;
            break;
          }
          buf.write(' ');
          i++;
        }
        if (!closed) {
          throw const ApiException(
            code: 'A0400',
            message: 'SQL 语法不完整，存在未闭合的双引号',
          );
        }
        continue;
      }

      // 反引号标识符 `...`
      if (ch == '`') {
        buf.write(' ');
        i++;
        var closed = false;
        while (i < len) {
          if (sql[i] == '`') {
            buf.write(' ');
            i++;
            closed = true;
            break;
          }
          buf.write(' ');
          i++;
        }
        if (!closed) {
          throw const ApiException(
            code: 'A0400',
            message: 'SQL 语法不完整，存在未闭合的反引号标识符',
          );
        }
        continue;
      }

      // 行注释 -- ...
      if (ch == '-' && i + 1 < len && sql[i + 1] == '-') {
        while (i < len && sql[i] != '\n') {
          buf.write(' ');
          i++;
        }
        continue;
      }

      // 行注释 # ...
      if (ch == '#') {
        while (i < len && sql[i] != '\n') {
          buf.write(' ');
          i++;
        }
        continue;
      }

      // 块注释 /* ... */（严格拦截 /*! 条件执行注释）
      if (ch == '/' && i + 1 < len && sql[i + 1] == '*') {
        if (i + 2 < len && sql[i + 2] == '!') {
          throw const ApiException(
            code: 'A0400',
            message: '应急点查禁止使用条件执行注释语法',
          );
        }
        buf.write('  ');
        i += 2;
        var closed = false;
        while (i < len) {
          if (sql[i] == '*' && i + 1 < len && sql[i + 1] == '/') {
            buf.write('  ');
            i += 2;
            closed = true;
            break;
          }
          buf.write(' ');
          i++;
        }
        if (!closed) {
          throw const ApiException(
            code: 'A0400',
            message: 'SQL 语法不完整，存在未闭合的块注释',
          );
        }
        continue;
      }

      buf.write(ch);
      i++;
    }

    return buf.toString();
  }
}

/// 临时库表查询权限申请项（/api/v1/query-access & /api/v1/query-access/list）
class QueryAccessApprovalItem {
  final int id;
  final String applicantUsername;
  final String applicantName;
  final int instanceId;
  final String instanceName;
  final String dbName;
  final List<String> tableNames;
  final String reason;
  final int expireHours;
  final String status; // PENDING | APPROVED | REJECTED | EXPIRED | REVOKED
  final String? approverUsername;
  final String? approverName;
  final String? approveComment;
  final DateTime? approvedAt;
  final DateTime? expiresAt;
  final DateTime? createdAt;

  const QueryAccessApprovalItem({
    required this.id,
    required this.applicantUsername,
    required this.applicantName,
    required this.instanceId,
    required this.instanceName,
    required this.dbName,
    required this.tableNames,
    required this.reason,
    this.expireHours = 24,
    this.status = 'PENDING',
    this.approverUsername,
    this.approverName,
    this.approveComment,
    this.approvedAt,
    this.expiresAt,
    this.createdAt,
  });

  bool get isPending => status.trim().toUpperCase() == 'PENDING';
  bool get isApproved => status.trim().toUpperCase() == 'APPROVED';
  bool get isRejected => status.trim().toUpperCase() == 'REJECTED';
  bool get isWholeDatabase => tableNames.contains('*');

  String get displayApplicant =>
      applicantName.trim().isNotEmpty ? applicantName.trim() : applicantUsername;

  String get displayApprover {
    if (approverName != null && approverName!.trim().isNotEmpty) {
      return approverName!.trim();
    }
    return approverUsername?.trim() ?? '';
  }

  String get tablesDisplay =>
      tableNames.isEmpty ? '*' : tableNames.join(', ');

  String get statusLabel {
    switch (status.trim().toUpperCase()) {
      case 'PENDING':
        return '待审批';
      case 'APPROVED':
        return '已通过';
      case 'REJECTED':
        return '已驳回';
      case 'EXPIRED':
        return '已过期';
      case 'REVOKED':
        return '已回收';
      default:
        return status.isEmpty ? '待审批' : status;
    }
  }

  QueryAccessApprovalItem copyWith({
    String? status,
    String? approverName,
    String? approveComment,
    DateTime? approvedAt,
  }) {
    return QueryAccessApprovalItem(
      id: id,
      applicantUsername: applicantUsername,
      applicantName: applicantName,
      instanceId: instanceId,
      instanceName: instanceName,
      dbName: dbName,
      tableNames: tableNames,
      reason: reason,
      expireHours: expireHours,
      status: status ?? this.status,
      approverUsername: approverUsername,
      approverName: approverName ?? this.approverName,
      approveComment: approveComment ?? this.approveComment,
      approvedAt: approvedAt ?? this.approvedAt,
      expiresAt: expiresAt,
      createdAt: createdAt,
    );
  }

  factory QueryAccessApprovalItem.fromJson(Map<String, dynamic> json) {
    return QueryAccessApprovalItem(
      id: _parseInt(json['id']),
      applicantUsername: (json['applicantUsername'] ?? '').toString(),
      applicantName: (json['applicantName'] ?? '').toString(),
      instanceId: _parseInt(json['instanceId']),
      instanceName: (json['instanceName'] ??
              (json['instanceId'] != null ? '实例 #${json['instanceId']}' : '未知实例'))
          .toString(),
      dbName: (json['dbName'] ?? '').toString(),
      tableNames: _parseTablesList(json['tableNames'] ?? json['tables']),
      reason: (json['reason'] ?? '').toString(),
      expireHours: _parseInt(json['expireHours'], fallback: 24).clamp(1, 720),
      status: (json['status'] ?? 'PENDING').toString().toUpperCase(),
      approverUsername: json['approverUsername']?.toString(),
      approverName: json['approverName']?.toString(),
      approveComment: json['approveComment']?.toString(),
      approvedAt: parseFlexibleDateTime(json['approvedAt']),
      expiresAt: parseFlexibleDateTime(json['expiresAt']),
      createdAt: parseFlexibleDateTime(json['createdAt']),
    );
  }
}

/// 异步数据导出工单审批项（/api/v1/data-export & /api/v1/data-export/list）
class DataExportApprovalItem {
  final int id;
  final String applicantUsername;
  final String applicantName;
  final int instanceId;
  final String instanceName;
  final String dbName;
  final String sqlText;
  final String reason;
  final int maxRows;
  final String format; // CSV | ENCRYPTED_ZIP
  final String status; // PENDING | APPROVED | EXPORTING | COMPLETED | FAILED | REJECTED | EXPIRED
  final String? approverUsername;
  final String? approverName;
  final String? approveComment;
  final int? exportedRows;
  final int? fileSizeBytes;
  final String? errorMessage;
  final DateTime? expiresAt;
  final DateTime? createdAt;

  const DataExportApprovalItem({
    required this.id,
    required this.applicantUsername,
    required this.applicantName,
    required this.instanceId,
    required this.instanceName,
    required this.dbName,
    required this.sqlText,
    required this.reason,
    this.maxRows = 50000,
    this.format = 'CSV',
    this.status = 'PENDING',
    this.approverUsername,
    this.approverName,
    this.approveComment,
    this.exportedRows,
    this.fileSizeBytes,
    this.errorMessage,
    this.expiresAt,
    this.createdAt,
  });

  bool get isPending => status.trim().toUpperCase() == 'PENDING';
  bool get isApproved => status.trim().toUpperCase() == 'APPROVED';
  bool get isRejected => status.trim().toUpperCase() == 'REJECTED';
  bool get isEncryptedArchive {
    final norm = format.trim().toUpperCase();
    return norm.contains('ZIP') || norm.contains('ENCRYPT');
  }

  String get displayApplicant =>
      applicantName.trim().isNotEmpty ? applicantName.trim() : applicantUsername;

  String get displayApprover {
    if (approverName != null && approverName!.trim().isNotEmpty) {
      return approverName!.trim();
    }
    return approverUsername?.trim() ?? '';
  }

  String get statusLabel {
    switch (status.trim().toUpperCase()) {
      case 'PENDING':
        return '待审批';
      case 'APPROVED':
        return '已通过';
      case 'EXPORTING':
        return '脱敏导出中';
      case 'COMPLETED':
        return '已完成';
      case 'FAILED':
        return '导出失败';
      case 'REJECTED':
        return '已驳回';
      case 'EXPIRED':
        return '已过期';
      default:
        return status.isEmpty ? '待审批' : status;
    }
  }

  DataExportApprovalItem copyWith({
    String? status,
    String? approverName,
    String? approveComment,
  }) {
    return DataExportApprovalItem(
      id: id,
      applicantUsername: applicantUsername,
      applicantName: applicantName,
      instanceId: instanceId,
      instanceName: instanceName,
      dbName: dbName,
      sqlText: sqlText,
      reason: reason,
      maxRows: maxRows,
      format: format,
      status: status ?? this.status,
      approverUsername: approverUsername,
      approverName: approverName ?? this.approverName,
      approveComment: approveComment ?? this.approveComment,
      exportedRows: exportedRows,
      fileSizeBytes: fileSizeBytes,
      errorMessage: errorMessage,
      expiresAt: expiresAt,
      createdAt: createdAt,
    );
  }

  factory DataExportApprovalItem.fromJson(Map<String, dynamic> json) {
    return DataExportApprovalItem(
      id: _parseInt(json['id']),
      applicantUsername: (json['applicantUsername'] ?? '').toString(),
      applicantName: (json['applicantName'] ?? '').toString(),
      instanceId: _parseInt(json['instanceId']),
      instanceName: (json['instanceName'] ??
              (json['instanceId'] != null ? '实例 #${json['instanceId']}' : '未知实例'))
          .toString(),
      dbName: (json['dbName'] ?? '').toString(),
      sqlText: (json['sqlText'] ?? '').toString(),
      reason: (json['reason'] ?? '').toString(),
      maxRows: _parseInt(json['maxRows'], fallback: 50000),
      format: (json['format'] ?? 'CSV').toString().toUpperCase(),
      status: (json['status'] ?? 'PENDING').toString().toUpperCase(),
      approverUsername: json['approverUsername']?.toString(),
      approverName: json['approverName']?.toString(),
      approveComment: json['approveComment']?.toString(),
      exportedRows: _parseNullableInt(json['exportedRows']),
      fileSizeBytes: _parseNullableInt(json['fileSizeBytes']),
      errorMessage: json['errorMessage']?.toString(),
      expiresAt: parseFlexibleDateTime(json['expiresAt']),
      createdAt: parseFlexibleDateTime(json['createdAt']),
    );
  }
}

/// 移动端受控只读脱敏应急点查结果（/api/v1/query/execute & /api/v1/ticket/query）
class EmergencyLookupResult {
  final bool success;
  final String databaseName;
  final String executedSql;
  final List<String> columns;
  final List<Map<String, dynamic>> rows;
  final Map<String, String> maskedColumns;
  final int totalRows;
  final int durationMs;
  final String? errorMessage;
  final String routeNode;
  final String routeDescription;
  final int effectiveMaxRows;
  final int truncatedCellsCount;

  const EmergencyLookupResult({
    this.success = true,
    this.databaseName = '',
    this.executedSql = '',
    this.columns = const [],
    this.rows = const [],
    this.maskedColumns = const {},
    this.totalRows = 0,
    this.durationMs = 0,
    this.errorMessage,
    this.routeNode = 'SLAVE',
    this.routeDescription = '',
    this.effectiveMaxRows = EmergencyLookupSqlGuard.maxEmergencyRows,
    this.truncatedCellsCount = 0,
  });

  int get maskedColumnCount => maskedColumns.length;

  List<String> get effectiveColumns {
    if (columns.isNotEmpty) return columns;
    final seen = <String>{};
    final derived = <String>[];
    for (final row in rows) {
      for (final key in row.keys) {
        if (seen.add(key)) derived.add(key);
      }
    }
    return derived;
  }

  bool isColumnMasked(String columnName) {
    final target = columnName.trim().toLowerCase();
    for (final k in maskedColumns.keys) {
      if (k.trim().toLowerCase() == target) return true;
    }
    return false;
  }

  String? maskRuleOf(String columnName) {
    final target = columnName.trim().toLowerCase();
    for (final entry in maskedColumns.entries) {
      if (entry.key.trim().toLowerCase() == target) {
        return entry.value.trim().isNotEmpty ? entry.value.trim() : '动态脱敏';
      }
    }
    return null;
  }

  factory EmergencyLookupResult.fromJson(Map<String, dynamic> json) {
    final cols = _parseStringList(json['columns']);
    final parsedRows = <Map<String, dynamic>>[];
    if (json['rows'] is List) {
      for (final item in json['rows'] as List) {
        if (item is Map) {
          parsedRows.add(Map<String, dynamic>.from(item));
        }
      }
    }

    final masked = <String, String>{};
    final rawMasked = json['maskedColumns'] ?? json['maskedFields'];
    if (rawMasked is Map) {
      rawMasked.forEach((k, v) {
        final key = k.toString().trim();
        if (key.isNotEmpty) {
          masked[key] = (v ?? '动态脱敏').toString().trim();
        }
      });
    } else if (rawMasked is List) {
      for (final item in rawMasked) {
        final key = item.toString().trim();
        if (key.isNotEmpty) {
          masked[key] = '动态脱敏';
        }
      }
    }

    final parsedTotal = _parseInt(json['totalRows'], fallback: parsedRows.length);
    return EmergencyLookupResult(
      success: json['success'] != false,
      databaseName: (json['databaseName'] ?? json['dbName'] ?? '').toString(),
      executedSql: (json['sql'] ?? json['executedSql'] ?? '').toString(),
      columns: cols,
      rows: parsedRows,
      maskedColumns: masked,
      totalRows: parsedTotal,
      durationMs: _parseInt(json['durationMs']),
      errorMessage: json['errorMessage']?.toString(),
      routeNode: (json['routeNode'] ?? 'SLAVE').toString(),
      routeDescription: (json['routeDescription'] ?? '').toString(),
      effectiveMaxRows: _parseInt(
        json['effectiveMaxRows'],
        fallback: EmergencyLookupSqlGuard.maxEmergencyRows,
      ),
      truncatedCellsCount: _parseInt(json['truncatedCellsCount']),
    );
  }
}

/// 巡检单项发现明细
class InspectionFindingItem {
  final String category;
  final String severity; // HIGH | MEDIUM | LOW | INFO
  final String title;
  final String detail;
  final String suggestion;

  const InspectionFindingItem({
    required this.category,
    this.severity = 'MEDIUM',
    required this.title,
    required this.detail,
    this.suggestion = '',
  });

  bool get isHigh => severity.toUpperCase() == 'HIGH' || severity.toUpperCase() == 'CRITICAL';
  bool get isMedium => severity.toUpperCase() == 'MEDIUM' || severity.toUpperCase() == 'WARN' || severity.toUpperCase() == 'WARNING';

  factory InspectionFindingItem.fromJson(Map<String, dynamic> json) {
    final category = (json['category'] ?? json['type'] ?? '巡检项').toString();
    final title = (json['title'] ?? json['name'] ?? category).toString();
    final detail = (json['detail'] ?? json['message'] ?? json['description'] ?? '').toString();
    return InspectionFindingItem(
      category: category,
      severity: (json['severity'] ?? json['level'] ?? 'MEDIUM').toString().toUpperCase(),
      title: title,
      detail: detail,
      suggestion: (json['suggestion'] ?? json['advice'] ?? '').toString(),
    );
  }
}

/// 移动端数据库健康巡检报告项（/api/v1/inspection/reports & /api/v1/inspection/generate）
class MobileInspectionReportItem {
  final int id;
  final String reportCode;
  final int instanceId;
  final String instanceName;
  final int healthScore; // 0..100
  final String status; // HEALTHY | WARNING | CRITICAL | COMPLETED
  final String summaryText;
  final List<InspectionFindingItem> findings;
  final Map<String, dynamic> metrics;
  final String createdBy;
  final DateTime? createdAt;

  const MobileInspectionReportItem({
    required this.id,
    required this.reportCode,
    required this.instanceId,
    required this.instanceName,
    required this.healthScore,
    this.status = 'COMPLETED',
    this.summaryText = '',
    this.findings = const [],
    this.metrics = const {},
    this.createdBy = '',
    this.createdAt,
  });

  bool get isHealthy => healthScore >= 85;
  bool get isWarning => healthScore >= 60 && healthScore < 85;
  bool get isCritical => healthScore < 60;

  String get gradeLabel {
    if (healthScore >= 85) return '健康';
    if (healthScore >= 60) return '需关注';
    return '高危';
  }

  int get highRiskFindingCount => findings.where((f) => f.isHigh).length;

  factory MobileInspectionReportItem.fromJson(Map<String, dynamic> json) {
    final id = _parseInt(json['id']);
    final score = _parseInt(
      json['healthScore'] ?? json['score'],
      fallback: 100,
    ).clamp(0, 100);

    final parsedFindings = _parseFindings(json['findings'] ?? json['findingsJson']);
    final parsedMetrics = _parseJsonMap(json['metrics'] ?? json['metricsJson']);

    final rawSummary = (json['summaryText'] ?? json['summary'] ?? '').toString().trim();
    final effectiveSummary = rawSummary.isNotEmpty
        ? rawSummary
        : (parsedFindings.isEmpty
            ? '各项核心指标运行平稳，未发现高危隐患'
            : '共检出 ${parsedFindings.length} 项待关注指标');

    final defaultStatus =
        score >= 85 ? 'HEALTHY' : (score >= 60 ? 'WARNING' : 'CRITICAL');

    return MobileInspectionReportItem(
      id: id,
      reportCode: (json['reportCode'] ?? json['reportId'] ?? 'INSP-$id').toString(),
      instanceId: _parseInt(json['instanceId']),
      instanceName: (json['instanceName'] ??
              (json['instanceId'] != null ? '实例 #${json['instanceId']}' : '目标实例'))
          .toString(),
      healthScore: score,
      status: (json['status'] ?? defaultStatus).toString().toUpperCase(),
      summaryText: effectiveSummary,
      findings: parsedFindings,
      metrics: parsedMetrics,
      createdBy: (json['createdByName'] ?? json['createdBy'] ?? '').toString(),
      createdAt: parseFlexibleDateTime(json['createdAt']),
    );
  }
}

/// 移动端表结构漂移告警记录（/api/v1/schema-drift/records）
class MobileDriftAlertItem {
  static const String originOutOfBandUnauthorized = 'OUT_OF_BAND_UNAUTHORIZED';
  static const String originAuthorizedTicket = 'AUTHORIZED_TICKET';

  final int id;
  final int baselineId;
  final int instanceId;
  final String instanceName;
  final String dbName;
  final bool hasDrift;
  final String driftOrigin; // OUT_OF_BAND_UNAUTHORIZED | AUTHORIZED_TICKET | NO_DRIFT
  final int addedTables;
  final int removedTables;
  final int modifiedTables;
  final String diffSummary;
  final String diffDdl;
  final String? matchedTicketNo;
  final String checkedBy;
  final DateTime? checkedAt;

  const MobileDriftAlertItem({
    required this.id,
    required this.baselineId,
    required this.instanceId,
    required this.instanceName,
    required this.dbName,
    required this.hasDrift,
    this.driftOrigin = originOutOfBandUnauthorized,
    this.addedTables = 0,
    this.removedTables = 0,
    this.modifiedTables = 0,
    this.diffSummary = '',
    this.diffDdl = '',
    this.matchedTicketNo,
    this.checkedBy = '',
    this.checkedAt,
  });

  bool get isOutOfBandUnauthorized =>
      hasDrift && driftOrigin.trim().toUpperCase() == originOutOfBandUnauthorized;

  bool get isAuthorizedTicket =>
      driftOrigin.trim().toUpperCase() == originAuthorizedTicket;

  int get totalChangedTables => addedTables + removedTables + modifiedTables;

  String get originLabel {
    if (!hasDrift) return '与基线一致';
    if (isOutOfBandUnauthorized) return '计划外未授权漂移';
    if (isAuthorizedTicket) return '已关联工单变更';
    return driftOrigin;
  }

  factory MobileDriftAlertItem.fromJson(Map<String, dynamic> json) {
    final hasDrift = json['hasDrift'] == true;
    final rawOrigin = (json['driftOrigin'] ?? json['driftSource'] ?? json['origin'] ?? '')
        .toString()
        .trim()
        .toUpperCase();
    final effectiveOrigin = rawOrigin.isNotEmpty
        ? rawOrigin
        : (hasDrift ? originOutOfBandUnauthorized : 'NO_DRIFT');

    return MobileDriftAlertItem(
      id: _parseInt(json['id']),
      baselineId: _parseInt(json['baselineId']),
      instanceId: _parseInt(json['instanceId']),
      instanceName: (json['instanceName'] ??
              (json['instanceId'] != null ? '实例 #${json['instanceId']}' : '未知实例'))
          .toString(),
      dbName: (json['dbName'] ?? '').toString(),
      hasDrift: hasDrift,
      driftOrigin: effectiveOrigin,
      addedTables: _parseInt(json['addedTables']),
      removedTables: _parseInt(json['removedTables']),
      modifiedTables: _parseInt(json['modifiedTables']),
      diffSummary: (json['diffSummary'] ?? '').toString(),
      diffDdl: (json['diffDdl'] ?? '').toString(),
      matchedTicketNo:
          (json['matchedTicketNo'] ?? json['authorizedTicketNo'] ?? json['ticketNo'])
              ?.toString(),
      checkedBy: (json['checkedBy'] ?? '').toString(),
      checkedAt: parseFlexibleDateTime(json['checkedAt']),
    );
  }
}

/// 移动端 CDC 同步链路延迟告警项（/api/v1/platform-parity/cdc/pipelines）
class MobileCdcPipelineItem {
  static const int warningLagThresholdMs = 1000;
  static const int alertLagThresholdMs = 5000;

  final int id;
  final String pipelineName;
  final int sourceInstanceId;
  final String sourceInstanceName;
  final String sourceDbName;
  final int targetInstanceId;
  final String targetInstanceName;
  final String targetDbName;
  final String tableFilter;
  final String syncMode;
  final String checkpointPos;
  final int lagMs;
  final int rowsSynced;
  final String checksumStatus; // PENDING | MATCHED | VERIFIED | MISMATCH
  final String status; // IDLE | RUNNING | PAUSED | ERROR | ALERT
  final String? lastError;
  final DateTime? updatedAt;

  const MobileCdcPipelineItem({
    required this.id,
    required this.pipelineName,
    required this.sourceInstanceId,
    required this.sourceInstanceName,
    required this.sourceDbName,
    required this.targetInstanceId,
    required this.targetInstanceName,
    required this.targetDbName,
    this.tableFilter = '*',
    this.syncMode = 'FULL_AND_INCREMENTAL',
    this.checkpointPos = '',
    this.lagMs = 0,
    this.rowsSynced = 0,
    this.checksumStatus = 'PENDING',
    this.status = 'RUNNING',
    this.lastError,
    this.updatedAt,
  });

  bool get isHighLag => lagMs >= alertLagThresholdMs;
  bool get isWarningLag =>
      lagMs >= warningLagThresholdMs && lagMs < alertLagThresholdMs;
  bool get isChecksumMismatch =>
      checksumStatus.trim().toUpperCase() == 'MISMATCH';
  bool get isErrorStatus {
    final norm = status.trim().toUpperCase();
    return norm == 'ERROR' || norm == 'FAILED' || norm == 'ALERT';
  }

  bool get hasAlert =>
      isHighLag ||
      isErrorStatus ||
      isChecksumMismatch ||
      (lastError != null && lastError!.trim().isNotEmpty);

  String get formattedLag {
    if (lagMs <= 0) return '< 1 ms';
    if (lagMs < 1000) return '$lagMs ms';
    final seconds = lagMs / 1000.0;
    if (seconds < 60) {
      return '${seconds.toStringAsFixed(1)} s';
    }
    final mins = seconds / 60.0;
    return '${mins.toStringAsFixed(1)} min';
  }

  String get statusLabel {
    switch (status.trim().toUpperCase()) {
      case 'RUNNING':
        return '同步中';
      case 'PAUSED':
        return '已暂停';
      case 'IDLE':
        return '空闲待机';
      case 'ERROR':
      case 'FAILED':
        return '链路异常';
      case 'ALERT':
        return '延迟告警';
      default:
        return status.isEmpty ? '同步中' : status;
    }
  }

  factory MobileCdcPipelineItem.fromJson(Map<String, dynamic> json) {
    final srcId = _parseInt(json['sourceInstanceId']);
    final tgtId = _parseInt(json['targetInstanceId']);
    int resolvedLag = _parseInt(json['lagMs'], fallback: -1);
    if (resolvedLag < 0) {
      final lagSec = _parseDouble(json['lagSeconds'], fallback: 0);
      resolvedLag = (lagSec * 1000).round();
    }
    return MobileCdcPipelineItem(
      id: _parseInt(json['id']),
      pipelineName: (json['pipelineName'] ?? json['name'] ?? 'CDC 链路 #${json['id'] ?? 0}')
          .toString(),
      sourceInstanceId: srcId,
      sourceInstanceName: (json['sourceInstanceName'] ??
              (srcId > 0 ? '源实例 #$srcId' : '源实例'))
          .toString(),
      sourceDbName: (json['sourceDbName'] ?? '').toString(),
      targetInstanceId: tgtId,
      targetInstanceName: (json['targetInstanceName'] ??
              (tgtId > 0 ? '目标实例 #$tgtId' : '目标实例'))
          .toString(),
      targetDbName: (json['targetDbName'] ?? '').toString(),
      tableFilter: (json['tableFilter'] ?? '*').toString(),
      syncMode: (json['syncMode'] ?? 'FULL_AND_INCREMENTAL').toString().toUpperCase(),
      checkpointPos: (json['checkpointPos'] ?? '').toString(),
      lagMs: resolvedLag < 0 ? 0 : resolvedLag,
      rowsSynced: _parseInt(json['rowsSynced']),
      checksumStatus: (json['checksumStatus'] ?? 'PENDING').toString().toUpperCase(),
      status: (json['status'] ?? 'IDLE').toString().toUpperCase(),
      lastError: json['lastError']?.toString(),
      updatedAt: parseFlexibleDateTime(json['updatedAt'] ?? json['createdAt']),
    );
  }
}

/// 运营零 SQL 快捷卡片字段定义
class OpsActionFieldSpec {
  final String name;
  final String label;
  final String type; // string | number | enum | date
  final bool required;
  final String defaultValue;
  final List<String> options;
  final String placeholder;
  final String? regex;

  const OpsActionFieldSpec({
    required this.name,
    required this.label,
    this.type = 'string',
    this.required = true,
    this.defaultValue = '',
    this.options = const [],
    this.placeholder = '',
    this.regex,
  });

  bool get isEnum => type.toLowerCase() == 'enum' && options.isNotEmpty;
  bool get isNumber => type.toLowerCase() == 'number' || type.toLowerCase() == 'int';

  factory OpsActionFieldSpec.fromJson(Map<String, dynamic> json) {
    final name = (json['name'] ?? json['key'] ?? '').toString().trim();
    final label = (json['label'] ?? json['title'] ?? name).toString().trim();
    return OpsActionFieldSpec(
      name: name,
      label: label.isNotEmpty ? label : name,
      type: (json['type'] ?? 'string').toString().toLowerCase(),
      required: json['required'] != false,
      defaultValue: (json['defaultValue'] ?? json['default'] ?? '').toString(),
      options: _parseStringList(json['options'] ?? json['enumValues']),
      placeholder: (json['placeholder'] ?? json['hint'] ?? '').toString(),
      regex: json['regex']?.toString() ?? json['pattern']?.toString(),
    );
  }
}

/// 移动端运营零 SQL 快捷卡片（/api/v1/platform-parity/action-cards）
class MobileOpsActionCard {
  final int id;
  final String cardCode;
  final String title;
  final String category;
  final String description;
  final int instanceId;
  final String dbName;
  final String actionKind; // READ_LOOKUP | APPROVED_PATCH
  final List<OpsActionFieldSpec> formFields;
  final bool requireApproval;
  final int runCount;
  final bool enabled;

  const MobileOpsActionCard({
    required this.id,
    required this.cardCode,
    required this.title,
    this.category = 'GENERAL',
    this.description = '',
    required this.instanceId,
    required this.dbName,
    this.actionKind = 'READ_LOOKUP',
    this.formFields = const [],
    this.requireApproval = false,
    this.runCount = 0,
    this.enabled = true,
  });

  bool get isApprovedPatch =>
      actionKind.trim().toUpperCase() == 'APPROVED_PATCH' || requireApproval;

  String get actionKindLabel =>
      isApprovedPatch ? '受审单行订正' : '脱敏只读点查';

  factory MobileOpsActionCard.fromJson(Map<String, dynamic> json) {
    return MobileOpsActionCard(
      id: _parseInt(json['id']),
      cardCode: (json['cardCode'] ?? 'CARD-${json['id'] ?? 0}').toString(),
      title: (json['title'] ?? json['name'] ?? '运营快捷操作').toString(),
      category: (json['category'] ?? 'GENERAL').toString().toUpperCase(),
      description: (json['description'] ?? '').toString(),
      instanceId: _parseInt(json['instanceId']),
      dbName: (json['dbName'] ?? '').toString(),
      actionKind: (json['actionKind'] ?? 'READ_LOOKUP').toString().toUpperCase(),
      formFields: _parseOpsFields(json['formFields'] ?? json['formFieldsJson']),
      requireApproval: _parseFlexibleBool(json['requireApproval']),
      runCount: _parseInt(json['runCount']),
      enabled: json['enabled'] == null ? true : _parseFlexibleBool(json['enabled']),
    );
  }
}

/// 运营零 SQL 快捷卡片执行结果
class OpsActionExecutionResult {
  final bool success;
  final String actionKind;
  final String message;
  final String? ticketNo;
  final int? ticketId;
  final List<String> columns;
  final List<Map<String, dynamic>> rows;
  final Map<String, String> maskedColumns;
  final int durationMs;

  const OpsActionExecutionResult({
    this.success = true,
    this.actionKind = 'READ_LOOKUP',
    this.message = '',
    this.ticketNo,
    this.ticketId,
    this.columns = const [],
    this.rows = const [],
    this.maskedColumns = const {},
    this.durationMs = 0,
  });

  bool get createdApprovalTicket =>
      (ticketNo != null && ticketNo!.trim().isNotEmpty) || ticketId != null;

  factory OpsActionExecutionResult.fromJson(Map<String, dynamic> json) {
    final parsedRows = <Map<String, dynamic>>[];
    if (json['rows'] is List) {
      for (final item in json['rows'] as List) {
        if (item is Map) {
          parsedRows.add(Map<String, dynamic>.from(item));
        }
      }
    }
    final masked = <String, String>{};
    final rawMasked = json['maskedColumns'] ?? json['maskedFields'];
    if (rawMasked is Map) {
      rawMasked.forEach((k, v) {
        masked[k.toString()] = (v ?? '已脱敏').toString();
      });
    } else if (rawMasked is List) {
      for (final k in rawMasked) {
        masked[k.toString()] = '已脱敏';
      }
    }
    return OpsActionExecutionResult(
      success: json['success'] != false,
      actionKind: (json['actionKind'] ?? 'READ_LOOKUP').toString().toUpperCase(),
      message: (json['message'] ?? json['summary'] ?? '').toString(),
      ticketNo: json['ticketNo']?.toString(),
      ticketId: _parseNullableInt(json['ticketId']),
      columns: _parseStringList(json['columns']),
      rows: parsedRows,
      maskedColumns: masked,
      durationMs: _parseInt(json['durationMs']),
    );
  }
}

/// AI 排障取证证据项
class AiRcaEvidenceItem {
  final String step;
  final String tool;
  final String title;
  final String detail;
  final String status; // OK | WARN | ALERT

  const AiRcaEvidenceItem({
    this.step = '',
    this.tool = '',
    required this.title,
    required this.detail,
    this.status = 'OK',
  });

  factory AiRcaEvidenceItem.fromJson(Map<String, dynamic> json) {
    return AiRcaEvidenceItem(
      step: (json['step'] ?? json['order'] ?? '').toString(),
      tool: (json['tool'] ?? json['source'] ?? '').toString(),
      title: (json['title'] ?? json['name'] ?? json['tool'] ?? '诊断证据').toString(),
      detail: (json['detail'] ?? json['summary'] ?? json['finding'] ?? json['output'] ?? '')
          .toString(),
      status: (json['status'] ?? json['level'] ?? 'OK').toString().toUpperCase(),
    );
  }
}

/// AI 排障索引建议项
class AiRcaIndexSuggestion {
  final String tableName;
  final String ddl;
  final String reason;
  final String estimatedGain;

  const AiRcaIndexSuggestion({
    this.tableName = '',
    required this.ddl,
    this.reason = '',
    this.estimatedGain = '',
  });

  factory AiRcaIndexSuggestion.fromJson(Map<String, dynamic> json) {
    return AiRcaIndexSuggestion(
      tableName: (json['tableName'] ?? json['table'] ?? '').toString(),
      ddl: (json['ddl'] ?? json['sql'] ?? json['statement'] ?? '').toString(),
      reason: (json['reason'] ?? json['rationale'] ?? '').toString(),
      estimatedGain: (json['estimatedGain'] ?? json['benefit'] ?? '').toString(),
    );
  }
}

/// AI 排障根因摘要（POST /api/v1/ai/agent/diagnose）
class AiRcaSummary {
  final String summary;
  final String severity; // CRITICAL | HIGH | MEDIUM | LOW | INFO
  final int confidence;
  final List<AiRcaEvidenceItem> evidenceChain;
  final List<String> rootCauses;
  final List<AiRcaIndexSuggestion> recommendedIndexes;
  final String? rewrittenSql;
  final List<String> safetyChecks;
  final DateTime? diagnosedAt;

  const AiRcaSummary({
    required this.summary,
    this.severity = 'MEDIUM',
    this.confidence = 85,
    this.evidenceChain = const [],
    this.rootCauses = const [],
    this.recommendedIndexes = const [],
    this.rewrittenSql,
    this.safetyChecks = const [],
    this.diagnosedAt,
  });

  bool get isHighSeverity {
    final norm = severity.trim().toUpperCase();
    return norm == 'CRITICAL' || norm == 'HIGH';
  }

  factory AiRcaSummary.fromJson(Map<String, dynamic> json) {
    final evidence = <AiRcaEvidenceItem>[];
    final rawEvidence = json['evidenceChain'] ?? json['evidence'];
    if (rawEvidence is List) {
      for (final item in rawEvidence) {
        if (item is Map) {
          evidence.add(AiRcaEvidenceItem.fromJson(Map<String, dynamic>.from(item)));
        } else if (item != null && item.toString().trim().isNotEmpty) {
          evidence.add(AiRcaEvidenceItem(
            title: '诊断证据',
            detail: item.toString().trim(),
          ));
        }
      }
    }

    final rootCauses = _parseFlexibleTextList(json['rootCauses'] ?? json['causes']);
    final safetyChecks = _parseFlexibleTextList(json['safetyChecks'] ?? json['guardChecks']);

    final indexes = <AiRcaIndexSuggestion>[];
    final rawIndexes = json['recommendedIndexes'] ?? json['indexRecommendations'];
    if (rawIndexes is List) {
      for (final item in rawIndexes) {
        if (item is Map) {
          indexes.add(AiRcaIndexSuggestion.fromJson(Map<String, dynamic>.from(item)));
        } else if (item != null && item.toString().trim().isNotEmpty) {
          indexes.add(AiRcaIndexSuggestion(ddl: item.toString().trim()));
        }
      }
    }

    final rawSummary = (json['summary'] ?? json['diagnosis'] ?? json['conclusion'] ?? '')
        .toString()
        .trim();
    final effectiveSummary = rawSummary.isNotEmpty
        ? rawSummary
        : (rootCauses.isNotEmpty ? rootCauses.first : '已完成只读链路采集与根因研判');

    final rewritten = (json['rewrittenSql'] ?? json['optimizedSql'])?.toString().trim();

    return AiRcaSummary(
      summary: effectiveSummary,
      severity: (json['severity'] ?? json['riskLevel'] ?? 'MEDIUM')
          .toString()
          .toUpperCase(),
      confidence: _parseInt(json['confidence'], fallback: 85).clamp(0, 100),
      evidenceChain: evidence,
      rootCauses: rootCauses,
      recommendedIndexes: indexes,
      rewrittenSql: (rewritten != null && rewritten.isNotEmpty) ? rewritten : null,
      safetyChecks: safetyChecks,
      diagnosedAt: parseFlexibleDateTime(json['diagnosedAt'] ?? json['timestamp']),
    );
  }
}

double _parseDouble(dynamic raw, {double fallback = 0}) {
  if (raw is double) return raw;
  if (raw is num) return raw.toDouble();
  return double.tryParse(raw?.toString() ?? '') ?? fallback;
}

bool _parseFlexibleBool(dynamic raw) {
  if (raw is bool) return raw;
  if (raw is num) return raw != 0;
  final s = raw?.toString().trim().toLowerCase() ?? '';
  return s == 'true' || s == '1' || s == 'yes';
}

List<OpsActionFieldSpec> _parseOpsFields(dynamic raw) {
  if (raw == null) return const [];
  dynamic resolved = raw;
  if (raw is String) {
    final trimmed = raw.trim();
    if (trimmed.isEmpty) return const [];
    try {
      resolved = jsonDecode(trimmed);
    } catch (_) {
      return const [];
    }
  }
  if (resolved is List) {
    return resolved
        .whereType<Map>()
        .map((m) => OpsActionFieldSpec.fromJson(Map<String, dynamic>.from(m)))
        .where((f) => f.name.isNotEmpty)
        .toList();
  }
  return const [];
}

List<String> _parseFlexibleTextList(dynamic raw) {
  if (raw == null) return const [];
  if (raw is List) {
    final out = <String>[];
    for (final item in raw) {
      if (item is String && item.trim().isNotEmpty) {
        out.add(item.trim());
      } else if (item is Map) {
        final title = (item['title'] ?? item['name'] ?? item['check'] ?? '').toString().trim();
        final desc = (item['detail'] ?? item['description'] ?? item['reason'] ?? item['message'] ?? '')
            .toString()
            .trim();
        if (title.isNotEmpty && desc.isNotEmpty) {
          out.add('$title：$desc');
        } else if (title.isNotEmpty) {
          out.add(title);
        } else if (desc.isNotEmpty) {
          out.add(desc);
        }
      }
    }
    return out;
  }
  return const [];
}

int _parseInt(dynamic raw, {int fallback = 0}) {
  if (raw is int) return raw;
  if (raw is num) return raw.toInt();
  return int.tryParse(raw?.toString() ?? '') ?? fallback;
}

int? _parseNullableInt(dynamic raw) {
  if (raw == null) return null;
  if (raw is int) return raw;
  if (raw is num) return raw.toInt();
  return int.tryParse(raw.toString());
}

List<String> _parseStringList(dynamic raw) {
  if (raw is List) {
    return raw.map((e) => e.toString().trim()).where((s) => s.isNotEmpty).toList();
  }
  return const [];
}

List<String> _parseTablesList(dynamic raw) {
  if (raw == null) return const [];
  if (raw is List) {
    return raw.map((e) => e.toString().trim()).where((s) => s.isNotEmpty).toList();
  }
  final text = raw.toString().trim();
  if (text.isEmpty) return const [];
  if (text.startsWith('[')) {
    try {
      final decoded = jsonDecode(text);
      if (decoded is List) {
        return decoded
            .map((e) => e.toString().trim())
            .where((s) => s.isNotEmpty)
            .toList();
      }
    } catch (_) {
      // 回退至逗号拆分
    }
  }
  return text
      .split(',')
      .map((s) => s.trim())
      .where((s) => s.isNotEmpty)
      .toList();
}

List<InspectionFindingItem> _parseFindings(dynamic raw) {
  if (raw == null) return const [];
  dynamic resolved = raw;
  if (raw is String) {
    final trimmed = raw.trim();
    if (trimmed.isEmpty) return const [];
    try {
      resolved = jsonDecode(trimmed);
    } catch (_) {
      return [
        InspectionFindingItem(
          category: '巡检摘要',
          severity: 'INFO',
          title: '巡检结果',
          detail: trimmed,
        ),
      ];
    }
  }

  if (resolved is List) {
    final items = <InspectionFindingItem>[];
    for (final entry in resolved) {
      if (entry is Map) {
        items.add(InspectionFindingItem.fromJson(Map<String, dynamic>.from(entry)));
      } else if (entry != null && entry.toString().trim().isNotEmpty) {
        items.add(
          InspectionFindingItem(
            category: '巡检项',
            severity: 'MEDIUM',
            title: '风险提示',
            detail: entry.toString().trim(),
          ),
        );
      }
    }
    return items;
  }

  if (resolved is Map) {
    final items = <InspectionFindingItem>[];
    resolved.forEach((k, v) {
      final detail = (v ?? '').toString().trim();
      if (detail.isEmpty) return;
      final isHealthyMsg =
          detail.contains('未检测') || detail.contains('正常') || detail.contains('无异常');
      items.add(
        InspectionFindingItem(
          category: k.toString(),
          severity: isHealthyMsg ? 'INFO' : 'MEDIUM',
          title: k.toString(),
          detail: detail,
        ),
      );
    });
    return items;
  }

  return const [];
}

Map<String, dynamic> _parseJsonMap(dynamic raw) {
  if (raw == null) return const {};
  if (raw is Map) return Map<String, dynamic>.from(raw);
  if (raw is String) {
    final trimmed = raw.trim();
    if (trimmed.startsWith('{')) {
      try {
        final decoded = jsonDecode(trimmed);
        if (decoded is Map) return Map<String, dynamic>.from(decoded);
      } catch (_) {}
    }
  }
  return const {};
}
