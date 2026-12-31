// 值班应急运维台数据模型：活跃会话、慢查询指纹、智能索引建议与冗余前缀检测

class DbSessionItem {
  final int id;
  final String user;
  final String host;
  final String db;
  final String command;
  final int timeSeconds;
  final String state;
  final String info;

  const DbSessionItem({
    required this.id,
    required this.user,
    required this.host,
    required this.db,
    required this.command,
    required this.timeSeconds,
    required this.state,
    required this.info,
  });

  bool get isActive => command.trim().toLowerCase() != 'sleep';

  bool get isBlocking {
    final s = state.trim().toLowerCase();
    return s.contains('lock') ||
        s.contains('waiting') ||
        s.contains('blocked') ||
        s.contains('mdl') ||
        s.contains('metadata');
  }

  bool get isLongRunning => isActive && timeSeconds >= 10;

  String get sqlPreview {
    final trimmed = info.trim();
    return trimmed.isEmpty ? '(当前无正在执行的 SQL)' : trimmed;
  }

  factory DbSessionItem.fromJson(Map<String, dynamic> json) {
    return DbSessionItem(
      id: _parseInt(json['id']),
      user: (json['user'] ?? '').toString(),
      host: (json['host'] ?? '').toString(),
      db: (json['db'] ?? '').toString(),
      command: (json['command'] ?? 'Query').toString(),
      timeSeconds: _parseInt(json['time'] ?? json['timeSeconds']),
      state: (json['state'] ?? '').toString(),
      info: (json['info'] ?? '').toString(),
    );
  }
}

class SlowQueryItem {
  final String schemaName;
  final String digestText;
  final String sampleSql;
  final int execCount;
  final double totalMs;
  final double avgMs;
  final double maxMs;
  final int rowsExamined;
  final int rowsSent;
  final bool fullScan;

  const SlowQueryItem({
    required this.schemaName,
    required this.digestText,
    this.sampleSql = '',
    required this.execCount,
    required this.totalMs,
    required this.avgMs,
    required this.maxMs,
    required this.rowsExamined,
    required this.rowsSent,
    required this.fullScan,
  });

  String get effectiveSql {
    final sample = sampleSql.trim();
    if (sample.isNotEmpty) return sample;
    return digestText.trim();
  }

  factory SlowQueryItem.fromJson(Map<String, dynamic> json) {
    return SlowQueryItem(
      schemaName: (json['schemaName'] ?? json['dbName'] ?? '').toString(),
      digestText: (json['digestText'] ?? json['sqlText'] ?? '').toString(),
      sampleSql: (json['sampleSql'] ?? '').toString(),
      execCount: _parseInt(json['execCount']),
      totalMs: _parseDouble(json['totalMs']),
      avgMs: _parseDouble(json['avgMs']),
      maxMs: _parseDouble(json['maxMs']),
      rowsExamined: _parseInt(json['rowsExamined']),
      rowsSent: _parseInt(json['rowsSent']),
      fullScan: json['fullScan'] == true,
    );
  }
}

class IndexRecommendationItem {
  final String tableName;
  final String indexName;
  final List<String> columns;
  final int stars;
  final int estimatedReductionPct;
  final String ddl;
  final String reason;

  const IndexRecommendationItem({
    required this.tableName,
    required this.indexName,
    required this.columns,
    required this.stars,
    required this.estimatedReductionPct,
    required this.ddl,
    required this.reason,
  });

  factory IndexRecommendationItem.fromJson(Map<String, dynamic> json) {
    final rawCols = json['columns'];
    final cols = rawCols is List
        ? rawCols.map((e) => e.toString()).where((s) => s.isNotEmpty).toList()
        : <String>[];
    final rawStars = _parseInt(json['stars'], fallback: 2);
    return IndexRecommendationItem(
      tableName: (json['tableName'] ?? '').toString(),
      indexName: (json['indexName'] ?? '').toString(),
      columns: cols,
      stars: rawStars.clamp(1, 3),
      estimatedReductionPct:
          _parseInt(json['estimatedReductionPct']).clamp(0, 100),
      ddl: (json['ddl'] ?? '').toString(),
      reason: (json['reason'] ?? '').toString(),
    );
  }
}

class RedundantIndexItem {
  final String tableName;
  final String redundantIndex;
  final List<String> redundantColumns;
  final String coveredByIndex;
  final List<String> coveredByColumns;
  final String type;
  final String dropDdl;
  final String reason;

  const RedundantIndexItem({
    required this.tableName,
    required this.redundantIndex,
    required this.redundantColumns,
    required this.coveredByIndex,
    required this.coveredByColumns,
    required this.type,
    required this.dropDdl,
    required this.reason,
  });

  factory RedundantIndexItem.fromJson(Map<String, dynamic> json) {
    return RedundantIndexItem(
      tableName: (json['tableName'] ?? '').toString(),
      redundantIndex: (json['redundantIndex'] ?? '').toString(),
      redundantColumns: _parseStringList(json['redundantColumns']),
      coveredByIndex: (json['coveredByIndex'] ?? '').toString(),
      coveredByColumns: _parseStringList(json['coveredByColumns']),
      type: (json['type'] ?? 'EXISTING_REDUNDANT').toString(),
      dropDdl: (json['dropDdl'] ?? '').toString(),
      reason: (json['reason'] ?? '').toString(),
    );
  }
}

class IndexAdvisorResult {
  final String metadataSource;
  final List<IndexRecommendationItem> recommendations;
  final List<RedundantIndexItem> redundantIndexes;
  final List<String> warnings;

  const IndexAdvisorResult({
    this.metadataSource = 'STATIC_AST',
    this.recommendations = const [],
    this.redundantIndexes = const [],
    this.warnings = const [],
  });

  bool get isLiveSchema => metadataSource.toUpperCase() == 'LIVE_SCHEMA';

  factory IndexAdvisorResult.fromJson(Map<String, dynamic> json) {
    final recs = <IndexRecommendationItem>[];
    if (json['recommendations'] is List) {
      for (final item in json['recommendations'] as List) {
        if (item is Map) {
          recs.add(
            IndexRecommendationItem.fromJson(Map<String, dynamic>.from(item)),
          );
        }
      }
    }
    final redundants = <RedundantIndexItem>[];
    if (json['redundantIndexes'] is List) {
      for (final item in json['redundantIndexes'] as List) {
        if (item is Map) {
          redundants.add(
            RedundantIndexItem.fromJson(Map<String, dynamic>.from(item)),
          );
        }
      }
    }
    return IndexAdvisorResult(
      metadataSource: (json['metadataSource'] ?? 'STATIC_AST').toString(),
      recommendations: recs,
      redundantIndexes: redundants,
      warnings: _parseStringList(json['warnings']),
    );
  }
}

int _parseInt(dynamic raw, {int fallback = 0}) {
  if (raw is int) return raw;
  if (raw is num) return raw.toInt();
  return int.tryParse(raw?.toString() ?? '') ?? fallback;
}

double _parseDouble(dynamic raw, {double fallback = 0.0}) {
  if (raw is double) return raw;
  if (raw is num) return raw.toDouble();
  return double.tryParse(raw?.toString() ?? '') ?? fallback;
}

List<String> _parseStringList(dynamic raw) {
  if (raw is List) {
    return raw.map((e) => e.toString()).where((s) => s.isNotEmpty).toList();
  }
  return const [];
}
