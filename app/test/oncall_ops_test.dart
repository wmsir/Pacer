import 'package:flutter/material.dart';
import 'package:flutter_test/flutter_test.dart';
import 'package:pacer_app/models/db_instance_model.dart';
import 'package:pacer_app/screens/oncall_ops_screen.dart';
import 'package:pacer_app/theme/pacer_theme.dart';

void main() {
  final sampleInstances = const [
    DbInstance(
      id: 101,
      instanceName: 'prod-orders-master',
      dbType: 'MySQL 8.0',
      env: 'PROD',
      host: '10.0.1.10',
      port: 3306,
      qps: 4200,
      activeConnections: 128,
      maxConnections: 2000,
      replicationLagMs: 1,
      status: DbHealthStatus.healthy,
      clusterRole: '主控写节点',
    ),
    DbInstance(
      id: 102,
      instanceName: 'prod-pay-replica',
      dbType: 'TiDB 7.5',
      env: 'PROD',
      host: '10.0.1.12',
      port: 4000,
      qps: 1900,
      activeConnections: 64,
      maxConnections: 1500,
      replicationLagMs: 3,
      status: DbHealthStatus.warning,
      clusterRole: '只读从节点',
    ),
  ];

  final sampleSessions = const [
    DbSessionItem(
      id: 9088,
      user: 'app_order',
      host: '10.0.8.21:54312',
      db: 'shop_db',
      command: 'Query',
      timeSeconds: 47,
      state: 'Waiting for table metadata lock',
      info: 'UPDATE orders SET status = 2 WHERE user_id = 88421',
    ),
    DbSessionItem(
      id: 9091,
      user: 'report_ro',
      host: '10.0.9.15:42100',
      db: 'shop_db',
      command: 'Sleep',
      timeSeconds: 2,
      state: '',
      info: '',
    ),
  ];

  final sampleSlowQueries = const [
    SlowQueryItem(
      schemaName: 'shop_db',
      digestText:
          'SELECT id, order_no FROM orders WHERE status = ? AND user_id = ? AND created_at >= ?',
      sampleSql:
          "SELECT id, order_no FROM orders WHERE status = 'PAID' AND user_id = 88421 AND created_at >= '2026-01-01'",
      execCount: 342,
      totalMs: 428000.0,
      avgMs: 1251.5,
      maxMs: 4820.0,
      rowsExamined: 1850000,
      rowsSent: 50,
      fullScan: true,
    ),
  ];

  final sampleAdvisorResult = const IndexAdvisorResult(
    metadataSource: 'LIVE_SCHEMA',
    recommendations: [
      IndexRecommendationItem(
        tableName: 'orders',
        indexName: 'idx_orders_user_id_status_created_at',
        columns: ['user_id', 'status', 'created_at'],
        stars: 3,
        estimatedReductionPct: 94,
        ddl:
            'CREATE INDEX `idx_orders_user_id_status_created_at` ON `shop_db`.`orders` (`user_id`, `status`, `created_at`);',
        reason: '遵循最左前缀原则，将高基数等值列 user_id 置前，显著消除全表扫描。',
      ),
    ],
    redundantIndexes: [
      RedundantIndexItem(
        tableName: 'orders',
        redundantIndex: 'idx_user_id',
        redundantColumns: ['user_id'],
        coveredByIndex: 'idx_orders_user_id_status_created_at',
        coveredByColumns: ['user_id', 'status', 'created_at'],
        type: 'SUPERSEDED_BY_RECOMMENDATION',
        dropDdl: 'ALTER TABLE `shop_db`.`orders` DROP INDEX `idx_user_id`;',
        reason: '新建推荐联合索引后，原单列索引成为冗余左前缀。',
      ),
    ],
    warnings: [],
  );

  group('On-Call Ops models safe parsing', () {
    test('parses DbSessionItem safely including blocking state and defaults', () {
      final blocking = DbSessionItem.fromJson({
        'id': '7788',
        'user': 'dba_ops',
        'host': '10.1.2.3:50001',
        'db': 'finance',
        'command': 'Query',
        'time': '35',
        'state': 'Waiting for row lock',
        'info': 'DELETE FROM ledger WHERE id = 99',
      });
      expect(blocking.id, 7788);
      expect(blocking.timeSeconds, 35);
      expect(blocking.isActive, isTrue);
      expect(blocking.isBlocking, isTrue);
      expect(blocking.isLongRunning, isTrue);
      expect(blocking.sqlPreview, 'DELETE FROM ledger WHERE id = 99');

      final empty = DbSessionItem.fromJson({});
      expect(empty.id, 0);
      expect(empty.isBlocking, isFalse);
      expect(empty.sqlPreview, '(当前无正在执行的 SQL)');
    });

    test('parses SlowQueryItem and IndexAdvisorResult safely with star clamping', () {
      final slow = SlowQueryItem.fromJson({
        'schemaName': 'shop_db',
        'digestText': 'SELECT * FROM orders WHERE user_id = ?',
        'execCount': '120',
        'totalMs': 96000,
        'avgMs': '800.5',
        'maxMs': 2400,
        'rowsExamined': 500000,
        'rowsSent': 20,
        'fullScan': true,
      });
      expect(slow.execCount, 120);
      expect(slow.avgMs, 800.5);
      expect(slow.fullScan, isTrue);
      expect(slow.effectiveSql, 'SELECT * FROM orders WHERE user_id = ?');

      final advisor = IndexAdvisorResult.fromJson({
        'metadataSource': 'LIVE_SCHEMA',
        'recommendations': [
          {
            'tableName': 'orders',
            'indexName': 'idx_orders_uid',
            'columns': ['user_id', 'created_at'],
            'stars': 9, // clamped to 3
            'estimatedReductionPct': 91,
            'ddl': 'CREATE INDEX idx_orders_uid ON orders (user_id, created_at);',
            'reason': '高选择性等值列前置',
          },
        ],
        'redundantIndexes': [
          {
            'tableName': 'orders',
            'redundantIndex': 'idx_old',
            'redundantColumns': ['user_id'],
            'coveredByIndex': 'idx_orders_uid',
            'coveredByColumns': ['user_id', 'created_at'],
            'dropDdl': 'ALTER TABLE orders DROP INDEX idx_old;',
            'reason': '左前缀冗余',
          },
        ],
        'warnings': ['存在 SELECT *'],
      });
      expect(advisor.isLiveSchema, isTrue);
      expect(advisor.recommendations.length, 1);
      expect(advisor.recommendations.first.stars, 3);
      expect(advisor.redundantIndexes.length, 1);
      expect(advisor.warnings, ['存在 SELECT *']);
    });
  });

  group('OnCallOpsScreen widget rendering and interactions', () {
    testWidgets('renders cleanly in light theme and kills session with MFA step-up token',
        (WidgetTester tester) async {
      int? killedInstanceId;
      int? killedSessionId;
      String? passedStepUpToken;

      await tester.pumpWidget(
        MaterialApp(
          theme: PacerTheme.lightTheme,
          home: OnCallOpsScreen(
            initialInstanceId: 101,
            instancesLoader: () async => sampleInstances,
            sessionsLoader: (_) async => sampleSessions,
            slowQueriesLoader: (_) async => sampleSlowQueries,
            stepUpTokenRequester: (ctx, instId, sid) async => 'stepup_live_token_999',
            sessionKiller: (instId, sid, {stepUpToken}) async {
              killedInstanceId = instId;
              killedSessionId = sid;
              passedStepUpToken = stepUpToken;
            },
          ),
        ),
      );
      await tester.pumpAndSettle();

      expect(find.text('值班应急运维台'), findsOneWidget);
      expect(find.text('#9088'), findsOneWidget);
      expect(find.text('47s'), findsOneWidget);
      expect(find.text('阻塞 / 锁等待'), findsOneWidget);

      await tester.tap(find.byKey(const Key('oncall_kill_btn_9088')));
      await tester.pumpAndSettle();

      expect(killedInstanceId, 101);
      expect(killedSessionId, 9088);
      expect(passedStepUpToken, 'stepup_live_token_999');
    });

    testWidgets('renders cleanly in dark theme and runs 1-click Smart Index Advisor',
        (WidgetTester tester) async {
      String? diagnosedSql;

      await tester.pumpWidget(
        MaterialApp(
          theme: PacerTheme.darkTheme,
          home: OnCallOpsScreen(
            initialInstanceId: 101,
            instancesLoader: () async => sampleInstances,
            sessionsLoader: (_) async => sampleSessions,
            slowQueriesLoader: (_) async => sampleSlowQueries,
            indexAdvisorLoader: (instId, sqlText, {dbName}) async {
              diagnosedSql = sqlText;
              return sampleAdvisorResult;
            },
          ),
        ),
      );
      await tester.pumpAndSettle();

      // 切换至 Tab 2: Top 慢 SQL 与索引建议
      await tester.tap(find.text('Top 慢 SQL 与索引建议'));
      await tester.pumpAndSettle();

      expect(find.text('全表扫描'), findsOneWidget);
      expect(find.text('shop_db'), findsOneWidget);

      // 触发一键智能索引诊断
      await tester.tap(find.byKey(const Key('oncall_diagnose_btn_0')));
      await tester.pumpAndSettle();

      expect(diagnosedSql, contains('WHERE status = \'PAID\''));
      expect(find.text('实时库基数分析'), findsOneWidget);
      expect(find.text('预计降耗 94%'), findsOneWidget);
      expect(find.byIcon(Icons.star), findsNWidgets(3));
      expect(
        find.textContaining('CREATE INDEX `idx_orders_user_id_status_created_at`'),
        findsOneWidget,
      );
      expect(
        find.byKey(const Key('oncall_copy_ddl_idx_orders_user_id_status_created_at')),
        findsOneWidget,
      );
      expect(find.textContaining('检测到冗余前缀索引：idx_user_id'), findsOneWidget);
    });
  });
}
