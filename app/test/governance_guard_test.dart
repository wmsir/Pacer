import 'package:flutter/material.dart';
import 'package:flutter_test/flutter_test.dart';
import 'package:pacer_app/models/db_instance_model.dart';
import 'package:pacer_app/screens/dashboard_screen.dart';
import 'package:pacer_app/screens/governance_guard_screen.dart';
import 'package:pacer_app/services/api_service.dart';
import 'package:pacer_app/theme/pacer_theme.dart';

void main() {
  final sampleInstances = const [
    DbInstance(
      id: 201,
      instanceName: 'prod-core-orders',
      dbType: 'MySQL 8.0',
      env: 'PROD',
      host: '10.0.2.10',
      port: 3306,
      qps: 5200,
      activeConnections: 160,
      maxConnections: 2000,
      replicationLagMs: 1,
      status: DbHealthStatus.healthy,
      clusterRole: '主控写节点',
    ),
  ];

  final sampleQueryAccessList = [
    QueryAccessApprovalItem(
      id: 301,
      applicantUsername: 'dev_lin',
      applicantName: '林工',
      instanceId: 201,
      instanceName: 'prod-core-orders',
      dbName: 'shop_db',
      tableNames: const ['orders', 'order_items'],
      reason: '核对大促对账异常订单',
      expireHours: 12,
      status: 'PENDING',
      createdAt: DateTime(2026, 12, 26, 10, 15),
    ),
  ];

  final sampleDataExportList = [
    DataExportApprovalItem(
      id: 401,
      applicantUsername: 'bi_chen',
      applicantName: '陈工',
      instanceId: 201,
      instanceName: 'prod-core-orders',
      dbName: 'shop_db',
      sqlText: 'SELECT order_no, amount, mobile FROM orders WHERE status = 2',
      reason: '月度财务结算核对',
      maxRows: 20000,
      format: 'ENCRYPTED_ZIP',
      status: 'PENDING',
      createdAt: DateTime(2026, 12, 26, 10, 30),
    ),
  ];

  final sampleLookupResult = const EmergencyLookupResult(
    success: true,
    databaseName: 'shop_db',
    executedSql: "SELECT * FROM `orders` WHERE `order_no` = 'ORD20260001' LIMIT 20",
    columns: ['id', 'order_no', 'mobile', 'id_card', 'amount'],
    rows: [
      {
        'id': 88001,
        'order_no': 'ORD20260001',
        'mobile': '138****8821',
        'id_card': '3101**********1234',
        'amount': '299.00',
      },
    ],
    maskedColumns: {
      'mobile': '手机号掩码',
      'id_card': '身份证掩码',
    },
    totalRows: 1,
    durationMs: 14,
    routeNode: 'SLAVE',
    effectiveMaxRows: 20,
  );

  final sampleReports = [
    MobileInspectionReportItem(
      id: 501,
      reportCode: 'INSP-20261226-01',
      instanceId: 201,
      instanceName: 'prod-core-orders',
      healthScore: 88,
      status: 'HEALTHY',
      summaryText: '主从延迟稳定，检出 1 项低危索引优化项',
      findings: const [
        InspectionFindingItem(
          category: 'INDEX',
          severity: 'MEDIUM',
          title: '冗余前缀索引',
          detail: '表 orders 存在 1 个可合并单列前缀索引',
        ),
      ],
      createdAt: DateTime(2026, 12, 26, 9, 0),
    ),
  ];

  final sampleDrifts = [
    MobileDriftAlertItem(
      id: 601,
      baselineId: 11,
      instanceId: 201,
      instanceName: 'prod-core-orders',
      dbName: 'shop_db',
      hasDrift: true,
      driftOrigin: MobileDriftAlertItem.originOutOfBandUnauthorized,
      addedTables: 0,
      removedTables: 1,
      modifiedTables: 2,
      diffSummary: '检测到未经过审批工单的线上结构变更：表 orders 新增字段 temp_flag',
      diffDdl: 'ALTER TABLE `shop_db`.`orders` DROP COLUMN `temp_flag`;',
      checkedBy: 'scheduled-scanner',
      checkedAt: DateTime(2026, 12, 26, 11, 0),
    ),
    MobileDriftAlertItem(
      id: 602,
      baselineId: 12,
      instanceId: 201,
      instanceName: 'prod-core-orders',
      dbName: 'pay_db',
      hasDrift: true,
      driftOrigin: MobileDriftAlertItem.originAuthorizedTicket,
      addedTables: 0,
      removedTables: 0,
      modifiedTables: 1,
      diffSummary: '已关联常规变更工单',
      matchedTicketNo: 'TK-20261226-009',
      checkedBy: 'scheduled-scanner',
      checkedAt: DateTime(2026, 12, 26, 8, 30),
    ),
  ];

  group('Governance mobile models safe parsing', () {
    test('parses QueryAccessApprovalItem and DataExportApprovalItem safely', () {
      final qa = QueryAccessApprovalItem.fromJson({
        'id': '18',
        'applicantUsername': 'dev_wu',
        'applicantName': '吴工',
        'instanceId': 7,
        'instanceName': 'prod-crm',
        'dbName': 'crm_db',
        'tableNames': '["customers","contacts"]',
        'reason': '定位客户标签异常',
        'expireHours': '48',
        'status': 'pending',
      });
      expect(qa.id, 18);
      expect(qa.displayApplicant, '吴工');
      expect(qa.tableNames, ['customers', 'contacts']);
      expect(qa.isPending, isTrue);
      expect(qa.expireHours, 48);
      expect(qa.statusLabel, '待审批');

      final qaAll = QueryAccessApprovalItem.fromJson({
        'id': 19,
        'tableNames': '*',
        'status': 'APPROVED',
      });
      expect(qaAll.isWholeDatabase, isTrue);
      expect(qaAll.isApproved, isTrue);

      final de = DataExportApprovalItem.fromJson({
        'id': '25',
        'applicantUsername': 'ops_zhao',
        'applicantName': '',
        'instanceId': 7,
        'instanceName': 'prod-crm',
        'dbName': 'crm_db',
        'sqlText': 'SELECT id, name FROM customers',
        'maxRows': '15000',
        'format': 'ENCRYPTED_ZIP',
        'status': 'PENDING',
      });
      expect(de.id, 25);
      expect(de.displayApplicant, 'ops_zhao');
      expect(de.maxRows, 15000);
      expect(de.isEncryptedArchive, isTrue);
      expect(de.isPending, isTrue);
    });

    test('parses EmergencyLookupResult including masked columns map and list', () {
      final res = EmergencyLookupResult.fromJson({
        'success': true,
        'databaseName': 'shop_db',
        'sql': 'SELECT id, mobile FROM users LIMIT 20',
        'columns': ['id', 'mobile'],
        'rows': [
          {'id': 1, 'mobile': '139****0001'},
        ],
        'maskedColumns': {'mobile': '手机号掩码'},
        'totalRows': 1,
        'durationMs': 19,
        'routeNode': 'SLAVE',
      });
      expect(res.success, isTrue);
      expect(res.maskedColumnCount, 1);
      expect(res.isColumnMasked('MOBILE'), isTrue);
      expect(res.maskRuleOf('mobile'), '手机号掩码');
      expect(res.isColumnMasked('id'), isFalse);

      final listMasked = EmergencyLookupResult.fromJson({
        'rows': [
          {'email': 'a***@example.com'},
        ],
        'maskedFields': ['email'],
      });
      expect(listMasked.effectiveColumns, ['email']);
      expect(listMasked.isColumnMasked('email'), isTrue);
    });

    test('parses MobileInspectionReportItem and MobileDriftAlertItem safely', () {
      final insp = MobileInspectionReportItem.fromJson({
        'id': 9,
        'reportCode': 'INSP-009',
        'instanceId': 201,
        'instanceName': 'prod-core-orders',
        'healthScore': 54,
        'findingsJson':
            '[{"category":"LOCK","severity":"HIGH","title":"长事务告警","detail":"存在 2 个超 60s 未提交事务"}]',
      });
      expect(insp.healthScore, 54);
      expect(insp.isCritical, isTrue);
      expect(insp.gradeLabel, '高危');
      expect(insp.highRiskFindingCount, 1);
      expect(insp.findings.first.title, '长事务告警');

      final legacyInsp = MobileInspectionReportItem.fromJson({
        'reportId': 'INSP-LEGACY',
        'score': 92,
        'findings': {'deadlock': '未检测到死锁', 'index': '发现 2 个冗余索引'},
      });
      expect(legacyInsp.reportCode, 'INSP-LEGACY');
      expect(legacyInsp.isHealthy, isTrue);
      expect(legacyInsp.findings.length, 2);

      final drift = MobileDriftAlertItem.fromJson({
        'id': 71,
        'baselineId': 3,
        'instanceId': 201,
        'instanceName': 'prod-core-orders',
        'dbName': 'shop_db',
        'hasDrift': true,
        'driftOrigin': 'OUT_OF_BAND_UNAUTHORIZED',
        'addedTables': 1,
        'removedTables': 2,
        'modifiedTables': 3,
        'diffSummary': '存在绕过平台手工变更',
      });
      expect(drift.isOutOfBandUnauthorized, isTrue);
      expect(drift.totalChangedTables, 6);
      expect(drift.originLabel, '计划外未授权漂移');
    });
  });

  group('EmergencyLookupSqlGuard read-only and LIMIT <= 20 enforcement', () {
    test('rejects write operations, DDL, locking clauses, and multi-statements', () {
      const blockedCases = [
        '',
        '   ',
        'UPDATE orders SET status = 1 WHERE id = 1',
        'DELETE FROM orders WHERE id = 1',
        'INSERT INTO orders (id) VALUES (1)',
        'DROP TABLE orders',
        'ALTER TABLE orders ADD COLUMN x INT',
        'TRUNCATE TABLE orders',
        'SELECT * FROM orders WHERE id = 1; DROP TABLE orders',
        'SELECT * FROM orders WHERE id = 1 FOR UPDATE',
        'SELECT * FROM orders INTO OUTFILE "/tmp/leak.csv"',
        'SELECT /*!50000 DROP TABLE orders */ 1',
        "SELECT * FROM orders WHERE id = 'unclosed",
      ];

      for (final sql in blockedCases) {
        expect(
          () => EmergencyLookupSqlGuard.enforceReadOnlySelectLimit(sql),
          throwsA(isA<ApiException>()),
          reason: 'Should reject unsafe SQL: $sql',
        );
      }
    });

    test('injects or clamps LIMIT <= 20 while allowing safe read-only SELECT', () {
      expect(
        EmergencyLookupSqlGuard.enforceReadOnlySelectLimit(
          'SELECT id, updated_at, deleted_at FROM orders WHERE status = \'DELETE\';',
        ),
        'SELECT id, updated_at, deleted_at FROM orders WHERE status = \'DELETE\' LIMIT 20',
      );
      expect(
        EmergencyLookupSqlGuard.enforceReadOnlySelectLimit(
          'SELECT id FROM orders LIMIT 500',
        ),
        'SELECT id FROM orders LIMIT 20',
      );
      expect(
        EmergencyLookupSqlGuard.enforceReadOnlySelectLimit(
          'SELECT id FROM orders LIMIT 10',
        ),
        'SELECT id FROM orders LIMIT 10',
      );
      expect(
        EmergencyLookupSqlGuard.enforceReadOnlySelectLimit(
          'SELECT id FROM orders LIMIT 40, 200',
        ),
        'SELECT id FROM orders LIMIT 40, 20',
      );
      expect(
        EmergencyLookupSqlGuard.enforceReadOnlySelectLimit(
          'SELECT id FROM orders LIMIT 99 OFFSET 5',
        ),
        'SELECT id FROM orders LIMIT 20 OFFSET 5',
      );
      expect(
        EmergencyLookupSqlGuard.enforceReadOnlySelectLimit(
          'SELECT id FROM orders LIMIT ALL',
        ),
        'SELECT id FROM orders LIMIT 20',
      );
    });

    test('buildPointLookupSql validates identifiers and enforces LIMIT <= 20', () {
      final builtNumeric = EmergencyLookupSqlGuard.buildPointLookupSql(
        tableName: 'orders',
        keyColumn: 'id',
        keyValue: '10086',
        limit: 50,
      );
      expect(builtNumeric, 'SELECT * FROM `orders` WHERE `id` = 10086 LIMIT 20');

      final builtString = EmergencyLookupSqlGuard.buildPointLookupSql(
        tableName: 'orders',
        keyColumn: 'order_no',
        keyValue: "ORD'001",
        limit: 10,
      );
      expect(
        builtString,
        "SELECT * FROM `orders` WHERE `order_no` = 'ORD''001' LIMIT 10",
      );

      expect(
        () => EmergencyLookupSqlGuard.buildPointLookupSql(
          tableName: 'orders; DROP TABLE users',
          keyColumn: 'id',
          keyValue: '1',
        ),
        throwsA(isA<ApiException>()),
      );
    });
  });

  group('GovernanceGuardScreen widget rendering and 3-tab interactions', () {
    testWidgets('Tab 1 approves query access and rejects data export in light theme',
        (WidgetTester tester) async {
      tester.view.physicalSize = const Size(900, 1400);
      tester.view.devicePixelRatio = 1.0;
      addTearDown(tester.view.resetPhysicalSize);
      addTearDown(tester.view.resetDevicePixelRatio);

      String? approvedComment;
      String? rejectedReason;

      await tester.pumpWidget(
        MaterialApp(
          theme: PacerTheme.lightTheme,
          home: GovernanceGuardScreen(
            initialInstanceId: 201,
            instancesLoader: () async => sampleInstances,
            databasesLoader: (_) async => const ['shop_db'],
            tablesLoader: (_, __) async => const ['orders'],
            queryAccessLoader: () async => sampleQueryAccessList,
            dataExportLoader: () async => sampleDataExportList,
            inspectionReportsLoader: ({instanceId}) async => sampleReports,
            driftRecordsLoader: ({limit = 30}) async => sampleDrifts,
            queryAccessApprover: (id, {comment}) async {
              approvedComment = comment;
              return sampleQueryAccessList.first.copyWith(
                status: 'APPROVED',
                approverName: '值班DBA',
                approveComment: comment,
              );
            },
            dataExportRejector: (id, comment) async {
              rejectedReason = comment;
              return sampleDataExportList.first.copyWith(
                status: 'REJECTED',
                approverName: '值班DBA',
                approveComment: comment,
              );
            },
          ),
        ),
      );
      await tester.pumpAndSettle();

      expect(find.text('移动治理与应急台'), findsOneWidget);
      expect(find.text('#QA-301'), findsOneWidget);
      expect(find.text('#EXP-401'), findsOneWidget);

      // 一键批准临时库表查询权限
      await tester.tap(find.byKey(const Key('gov_qa_approve_301')));
      await tester.pumpAndSettle();
      await tester.enterText(
        find.byKey(const Key('gov_approval_comment_field')),
        '核对通过，限12小时只读',
      );
      await tester.tap(find.byKey(const Key('gov_approval_confirm_btn')));
      await tester.pumpAndSettle();
      expect(approvedComment, '核对通过，限12小时只读');

      // 一键驳回异步导出工单
      await tester.ensureVisible(find.byKey(const Key('gov_de_reject_401')));
      await tester.pumpAndSettle();
      await tester.tap(find.byKey(const Key('gov_de_reject_401')));
      await tester.pumpAndSettle();
      await tester.enterText(
        find.byKey(const Key('gov_approval_comment_field')),
        '请先收窄导出时间范围',
      );
      await tester.tap(find.byKey(const Key('gov_approval_confirm_btn')));
      await tester.pumpAndSettle();
      expect(rejectedReason, '请先收窄导出时间范围');
    });

    testWidgets(
        'Tab 2 runs masked point lookup, shows masked badges, and blocks write SQL',
        (WidgetTester tester) async {
      tester.view.physicalSize = const Size(900, 1400);
      tester.view.devicePixelRatio = 1.0;
      addTearDown(tester.view.resetPhysicalSize);
      addTearDown(tester.view.resetDevicePixelRatio);

      String? executedSql;
      int executorCalls = 0;

      await tester.pumpWidget(
        MaterialApp(
          theme: PacerTheme.lightTheme,
          home: GovernanceGuardScreen(
            initialTabIndex: 1,
            initialInstanceId: 201,
            instancesLoader: () async => sampleInstances,
            databasesLoader: (_) async => const ['shop_db'],
            tablesLoader: (_, __) async => const ['orders'],
            queryAccessLoader: () async => const [],
            dataExportLoader: () async => const [],
            inspectionReportsLoader: ({instanceId}) async => const [],
            driftRecordsLoader: ({limit = 30}) async => const [],
            emergencyQueryExecutor: ({
              required int instanceId,
              required String dbName,
              required String sql,
              int limit = 20,
            }) async {
              executorCalls++;
              executedSql = sql;
              return sampleLookupResult;
            },
          ),
        ),
      );
      await tester.pumpAndSettle();

      await tester.enterText(
        find.byKey(const Key('gov_lookup_key_col_field')),
        'order_no',
      );
      await tester.enterText(
        find.byKey(const Key('gov_lookup_key_val_field')),
        'ORD20260001',
      );
      await tester.ensureVisible(find.byKey(const Key('gov_lookup_execute_btn')));
      await tester.pumpAndSettle();
      await tester.tap(find.byKey(const Key('gov_lookup_execute_btn')));
      await tester.pumpAndSettle();

      expect(executorCalls, 1);
      expect(
        executedSql,
        "SELECT * FROM `orders` WHERE `order_no` = 'ORD20260001' LIMIT 20",
      );
      expect(find.byKey(const Key('gov_lookup_row_card_0')), findsOneWidget);
      expect(find.byKey(const Key('gov_masked_badge_0_mobile')), findsOneWidget);
      expect(find.byKey(const Key('gov_masked_badge_0_id_card')), findsOneWidget);
      expect(find.text('138****8821'), findsOneWidget);

      // 切换至受控只读 SQL 模式并尝试写操作，验证客户端守卫立即拦截且不调用后端
      await tester.ensureVisible(find.byKey(const Key('gov_lookup_mode_sql')));
      await tester.pumpAndSettle();
      await tester.tap(find.byKey(const Key('gov_lookup_mode_sql')));
      await tester.pumpAndSettle();
      await tester.enterText(
        find.byKey(const Key('gov_lookup_sql_field')),
        'DELETE FROM orders WHERE id = 88001',
      );
      await tester.ensureVisible(find.byKey(const Key('gov_lookup_execute_btn')));
      await tester.pumpAndSettle();
      await tester.tap(find.byKey(const Key('gov_lookup_execute_btn')));
      await tester.pumpAndSettle();

      expect(executorCalls, 1);
      expect(find.byKey(const Key('gov_lookup_error_banner')), findsOneWidget);
    });

    testWidgets(
        'Tab 3 displays OUT_OF_BAND_UNAUTHORIZED drift alerts and triggers live inspection in dark theme',
        (WidgetTester tester) async {
      tester.view.physicalSize = const Size(900, 1400);
      tester.view.devicePixelRatio = 1.0;
      addTearDown(tester.view.resetPhysicalSize);
      addTearDown(tester.view.resetDevicePixelRatio);

      int? inspectedInstanceId;

      await tester.pumpWidget(
        MaterialApp(
          theme: PacerTheme.darkTheme,
          home: GovernanceGuardScreen(
            initialTabIndex: 0,
            initialInstanceId: 201,
            instancesLoader: () async => sampleInstances,
            databasesLoader: (_) async => const ['shop_db'],
            tablesLoader: (_, __) async => const ['orders'],
            queryAccessLoader: () async => const [],
            dataExportLoader: () async => const [],
            inspectionReportsLoader: ({instanceId}) async => sampleReports,
            driftRecordsLoader: ({limit = 30}) async => sampleDrifts,
            inspectionGenerator: (instanceId) async {
              inspectedInstanceId = instanceId;
              return MobileInspectionReportItem(
                id: 502,
                reportCode: 'INSP-LIVE-502',
                instanceId: instanceId,
                instanceName: 'prod-core-orders',
                healthScore: 95,
                summaryText: '实时巡检通过，连接水位与主从延迟正常',
                createdAt: DateTime(2026, 12, 26, 12, 0),
              );
            },
          ),
        ),
      );
      await tester.pumpAndSettle();

      // 切换至第 3 页签：巡检与漂移告警
      await tester.tap(find.byKey(const Key('gov_tab_inspection')));
      await tester.pumpAndSettle();

      expect(find.text('OUT_OF_BAND_UNAUTHORIZED'), findsOneWidget);
      expect(find.byKey(const Key('gov_drift_card_601')), findsOneWidget);
      expect(find.byKey(const Key('gov_drift_card_602')), findsOneWidget);

      // 仅看计划外高危漂移
      await tester.tap(find.byKey(const Key('gov_drift_filter_unauthorized')));
      await tester.pumpAndSettle();
      expect(find.byKey(const Key('gov_drift_card_601')), findsOneWidget);
      expect(find.byKey(const Key('gov_drift_card_602')), findsNothing);

      // 触发实时巡检
      await tester.tap(find.byKey(const Key('gov_insp_generate_btn')));
      await tester.pumpAndSettle();

      expect(inspectedInstanceId, 201);
      await tester.scrollUntilVisible(
        find.byKey(const Key('gov_insp_report_card_INSP-LIVE-502')),
        200,
        scrollable: find.byType(Scrollable).first,
      );
      expect(
        find.byKey(const Key('gov_insp_report_card_INSP-LIVE-502')),
        findsOneWidget,
      );
      expect(find.text('95'), findsOneWidget);
    });

    testWidgets('DashboardScreen displays Governance Guard quick-entry card',
        (WidgetTester tester) async {
      ApiService().enterSandboxDemoMode(airGappedOverride: false);
      addTearDown(() => ApiService().exitSandboxDemoMode());

      await tester.pumpWidget(
        MaterialApp(
          theme: PacerTheme.lightTheme,
          home: const DashboardScreen(),
        ),
      );
      await tester.pumpAndSettle();
      expect(
        find.byKey(const Key('dashboard_governance_guard_card')),
        findsOneWidget,
      );
      expect(
        find.byKey(const Key('dashboard_gov_pill_approvals')),
        findsOneWidget,
      );
      expect(
        find.byKey(const Key('dashboard_gov_pill_lookup')),
        findsOneWidget,
      );
      expect(
        find.byKey(const Key('dashboard_gov_pill_inspection')),
        findsOneWidget,
      );
    });
  });
}
