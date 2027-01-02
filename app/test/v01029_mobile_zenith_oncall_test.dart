import 'dart:convert';
import 'dart:io';
import 'package:flutter/material.dart';
import 'package:flutter_test/flutter_test.dart';
import 'package:http/http.dart' as http;
import 'package:pacer_app/l10n/app_localizations.dart';
import 'package:pacer_app/models/db_instance_model.dart';
import 'package:pacer_app/models/ticket_model.dart';
import 'package:pacer_app/screens/governance_guard_screen.dart';
import 'package:pacer_app/screens/ticket_detail_screen.dart';
import 'package:pacer_app/services/api_service.dart';
import 'package:pacer_app/services/app_lock_gate_service.dart';
import 'package:pacer_app/services/auth_service.dart';
import 'package:pacer_app/services/encrypted_offline_cache_service.dart';
import 'package:pacer_app/services/offline_push_gateway_service.dart';
import 'package:pacer_app/services/ticket_service.dart';
import 'package:pacer_app/theme/pacer_theme.dart';
import 'package:pacer_app/widgets/governance/change_calendar_conflict_card.dart';
import 'package:pacer_app/widgets/governance/jit_ephemeral_access_card.dart';
import 'package:pacer_app/widgets/governance/replication_topology_lag_card.dart';
import 'package:pacer_app/widgets/ticket/ticket_blast_and_quality_card.dart';
import 'package:pacer_app/widgets/ticket/ticket_rollback_snapshot_card.dart';
import 'package:pacer_app/widgets/ticket/ticket_timeline_and_meta_card.dart';
import 'package:shared_preferences/shared_preferences.dart';

class _ZenithMockHttpClient extends http.BaseClient {
  final Future<http.StreamedResponse> Function(http.BaseRequest request) handler;

  _ZenithMockHttpClient(this.handler);

  @override
  Future<http.StreamedResponse> send(http.BaseRequest request) =>
      handler(request);
}

void main() {
  TestWidgetsFlutterBinding.ensureInitialized();

  final sampleTicket = const SqlTicket(
    id: 9901,
    instanceId: 301,
    ticketNo: 'TK-2027-9901',
    title: '核心交易库批量状态修正与回滚前镜像快照保护',
    instanceName: 'prod-trade-primary',
    dbName: 'trade_core',
    changeType: 'DML',
    status: TicketStatus.pending,
    riskLevel: RiskLevel.high,
    riskScore: 89,
    submitter: '研发-林工',
    submitTime: '2027-01-02 18:10',
    scheduledTime: '2027-01-02 23:30:00',
    sqlPreview: 'UPDATE orders SET status = 2 WHERE batch_id = 88;',
    expectedRows: 2400,
  );

  final sampleDetail = SqlTicketDetail(
    ticket: sampleTicket,
    fullSql:
        'UPDATE `orders` SET `status` = 2 WHERE `batch_id` = 88;\n'
        'UPDATE `order_items` SET `settled` = 1 WHERE `batch_id` = 88;',
    rollbackSql:
        'UPDATE `orders` SET `status` = 1 WHERE `id` IN (1001, 1002);',
    astRiskRules: const ['命中大批量 DML 规则，需启用变更前逆向快照'],
    dbaSuggestions: const ['建议开启失败即熔断保护（Fail-Closed）'],
    dryRunPassed: true,
    dryRunAffectedRows: 2400,
    timeline: const [
      ApprovalStep(
        nodeName: '研发发起',
        operator: '林工',
        time: '2027-01-02 18:10',
        status: 'COMPLETED',
        comment: '已完成预发验证',
      ),
      ApprovalStep(
        nodeName: '核心 DBA 复核',
        operator: '张首席',
        time: '2027-01-02 18:15',
        status: 'PENDING',
      ),
    ],
  );

  final sampleInstance = const DbInstance(
    id: 301,
    instanceName: 'prod-trade-primary',
    dbType: 'MySQL 8.0',
    env: 'PROD',
    host: '10.10.1.11',
    port: 3306,
    qps: 7200,
    activeConnections: 210,
    maxConnections: 2000,
    replicationLagMs: 2,
    status: DbHealthStatus.healthy,
    clusterRole: '主控写节点',
  );

  final sampleSnapshot = TicketRollbackSnapshotItem(
    id: 501,
    ticketId: 9901,
    instanceId: 301,
    dbName: 'trade_core',
    statementCount: 2,
    backedUpRows: 2400,
    failClosedEnforced: true,
    rollbackSql:
        'UPDATE `orders` SET `status` = 1 WHERE `id` = 1001;\n'
        'UPDATE `orders` SET `status` = 1 WHERE `id` = 1002;',
    snapshotSha256:
        'a94a8fe5ccb19ba61c4c0873d391e987982fbbd3e3b0c44298fc1c149afbf4c8',
    status: 'READY',
    createdAt: DateTime(2027, 1, 2, 18, 12),
  );

  final sampleCalendar = ChangeCalendarSummary.fromJson({
    'startDate': '2027-01-02',
    'endDate': '2027-01-05',
    'events': [
      {
        'id': 'ev-1',
        'refCode': 'TK-2027-9901',
        'title': '核心订单表索引与状态订正',
        'instanceName': 'prod-trade-primary',
        'dbName': 'trade_core',
        'tables': ['orders', 'order_items'],
        'windowLabel': '01-02 22:00 ~ 22:30',
        'hasCollision': true,
        'inFreezeWindow': true,
      },
      {
        'id': 'ev-2',
        'refCode': 'TK-2027-9902',
        'title': '订单表归档窗口任务',
        'instanceName': 'prod-trade-primary',
        'dbName': 'trade_core',
        'tables': ['orders'],
        'windowLabel': '01-02 22:15 ~ 23:00',
        'hasCollision': true,
        'inFreezeWindow': false,
      },
    ],
    'conflicts': [
      {
        'conflictType': 'FREEZE_WINDOW_OVERLAP',
        'severity': 'CRITICAL',
        'instanceName': 'prod-trade-primary',
        'tableName': 'orders',
        'windowLabel': '01-02 20:00 ~ 23:00 大促封网窗口',
        'description': '工单 TK-2027-9901 落入生产核心库大促封网窗口，禁止放行',
        'involvedRefs': ['TK-2027-9901', 'FW-PROMO-01'],
      },
      {
        'conflictType': 'SAME_TABLE_COLLISION',
        'severity': 'HIGH',
        'instanceName': 'prod-trade-primary',
        'tableName': 'orders',
        'windowLabel': '01-02 22:15 ~ 22:30',
        'description': '同一目标表 trade_core.orders 存在 2 个重叠变更任务，可能触发元数据锁等待',
        'involvedRefs': ['TK-2027-9901', 'TK-2027-9902'],
      },
    ],
    'recommendedSlots': [
      {
        'slotLabel': '2027-01-03 03:00 ~ 04:00',
        'riskScore': 8,
        'reason': '业务流量波谷期且无同库表并发变更与封网约束',
      },
      {
        'slotLabel': '2027-01-03 04:30 ~ 05:30',
        'riskScore': 12,
        'reason': '低峰窗口，主从复制带宽充裕',
      },
    ],
  });

  final sampleTopology = ReplicationTopologySummary.fromJson({
    'maxLagSec': 14.6,
    'maxLagBytes': 2621440,
    'gtidOrLsnStatus': 'GTID_GAP_3_TX',
    'failoverReadinessScore': 62,
    'readOnlyDriftWarnings': [
      '从库 prod-trade-replica-02 未开启 read_only，存在误写脑裂风险',
    ],
    'summary': '检测到 1 个从库只读属性漂移且复制延迟偏高，建议修复后再切换',
    'nodes': [
      {
        'instanceId': 301,
        'instanceName': 'prod-trade-primary',
        'role': 'PRIMARY',
        'dbType': 'MySQL 8.0',
        'host': '10.10.1.11',
        'port': 3306,
        'readOnly': false,
        'gtidExecuted': '3e11fa47:1-98010',
      },
      {
        'instanceId': 302,
        'instanceName': 'prod-trade-replica-01',
        'role': 'REPLICA',
        'dbType': 'MySQL 8.0',
        'host': '10.10.1.12',
        'port': 3306,
        'readOnly': true,
        'superReadOnly': true,
        'lagSeconds': 0.8,
        'lagBytes': 4096,
        'gtidGap': '0 tx',
      },
      {
        'instanceId': 303,
        'instanceName': 'prod-trade-replica-02',
        'role': 'REPLICA',
        'dbType': 'MySQL 8.0',
        'host': '10.10.1.13',
        'port': 3306,
        'readOnly': false,
        'readOnlyDrift': true,
        'lagSeconds': 14.6,
        'lagBytes': 2621440,
        'gtidGap': '3 tx',
      },
    ],
  });

  setUp(() async {
    SharedPreferences.setMockInitialValues({});
    AppLockGateService().resetForTest();
    EncryptedOfflineCacheService().setClockForTest(null);
    OfflinePushGatewayService().resetForTest();
    ApiService().resetTestOverrides();
    ApiService().exitSandboxDemoMode();
    AuthService().setCurrentUserForTest(null);
    TicketService().clear();
    await LocaleController.instance.setLocale('zh-CN');
  });

  tearDown(() async {
    AppLockGateService().resetForTest();
    EncryptedOfflineCacheService().setClockForTest(null);
    ApiService().resetTestOverrides();
    ApiService().exitSandboxDemoMode();
    await AuthService().logout();
    OfflinePushGatewayService().resetForTest();
  });

  group('1. /api/v1/zenith-gov/** DTO Models & ApiService Contract', () {
    test('JitEphemeralGrantItem parses V18 columns, transcript JSON, and formats live TTL countdown', () {
      final now = DateTime(2027, 1, 2, 20, 0, 0);
      final grant = JitEphemeralGrantItem.fromJson({
        'id': 71,
        'grant_code': 'JIT-2027-0071',
        'username': 'sre_chen',
        'instance_id': 301,
        'instance_name': 'prod-trade-primary',
        'db_name': 'trade_core',
        'privilege_scope': 'READ_ONLY',
        'table_scope': 'orders,order_items',
        'duration_minutes': 30,
        'reason': '排查大促支付状态延迟',
        'status': 'ACTIVE',
        'approved_by': 'dba_chief',
        'expires_at': DateTime(2027, 1, 2, 20, 12, 35).toIso8601String(),
        'session_transcript_json': jsonEncode([
          {
            'sql': 'SELECT id, status FROM orders WHERE id = 1001 LIMIT 1',
            'status': 'OK',
            'durationMs': 14,
            'executedAt': '20:01:02',
          },
        ]),
      });

      expect(grant.id, 71);
      expect(grant.grantCode, 'JIT-2027-0071');
      expect(grant.isActiveAt(now), isTrue);
      expect(grant.formatCountdown(now), '12:35');
      expect(grant.transcript.length, 1);
      expect(grant.transcript.first.durationMs, 14);
      expect(grant.targetDisplay, 'prod-trade-primary / trade_core');

      final revoked = grant.copyWith(status: 'REVOKED', revokeReason: '值班熔断');
      expect(revoked.isRevoked, isTrue);
      expect(revoked.isActiveAt(now), isFalse);
    });

    test('ChangeCalendarSummary parses events, freeze-window overlaps, table collisions, and safe slots', () {
      expect(sampleCalendar.totalEvents, 2);
      expect(sampleCalendar.totalConflicts, 2);
      expect(sampleCalendar.freezeConflictCount, 1);
      expect(sampleCalendar.tableCollisionCount, 1);
      expect(sampleCalendar.hasConflicts, isTrue);
      expect(sampleCalendar.recommendedSlots.length, 2);
      expect(sampleCalendar.conflicts.first.isFreezeConflict, isTrue);
      expect(sampleCalendar.conflicts.last.isTableCollision, isTrue);
    });

    test('ReplicationTopologySummary parses Primary->Replica lag, GTID/LSN gap, read_only drift, and readiness 0..100', () {
      expect(sampleTopology.primaryNodes.length, 1);
      expect(sampleTopology.replicaNodes.length, 2);
      expect(sampleTopology.maxLagSec, closeTo(14.6, 0.01));
      expect(
        ReplicationTopologySummary.formatLagBytes(sampleTopology.maxLagBytes),
        '2.50 MB',
      );
      expect(sampleTopology.hasReadOnlyDrift, isTrue);
      expect(sampleTopology.failoverReadinessScore, 62);
      expect(sampleTopology.isFailoverReady, isFalse);

      final clamped = ReplicationTopologySummary.fromJson({
        'failoverReadinessScore': 145,
        'nodes': [],
      });
      expect(clamped.failoverReadinessScore, 100);
    });

    test('TicketRollbackSnapshotItem & RollbackRestoreTicketResult parse V18 snake_case & camelCase payloads', () {
      final parsed = TicketRollbackSnapshotItem.fromJson({
        'id': 501,
        'ticket_id': 9901,
        'instance_id': 301,
        'db_name': 'trade_core',
        'statement_count': 2,
        'backed_up_rows': 2400,
        'fail_closed_enforced': 1,
        'rollback_sql': 'UPDATE orders SET status = 1 WHERE id = 1001;',
        'snapshot_sha256':
            'a94a8fe5ccb19ba61c4c0873d391e987982fbbd3e3b0c44298fc1c149afbf4c8',
        'status': 'READY',
      });
      expect(parsed.failClosedEnforced, isTrue);
      expect(parsed.backedUpRows, 2400);
      expect(parsed.shortSha256, startsWith('a94a8fe5ccb1'));
      expect(parsed.hasRestoreTicket, isFalse);

      final res = RollbackRestoreTicketResult.fromJson({
        'snapshotId': 501,
        'restoreTicketId': 9955,
        'restoreTicketNo': 'TK-2027-9955',
        'status': 'RESTORE_TICKET_CREATED',
        'message': '已生成逆向回滚工单 TK-2027-9955',
      });
      expect(res.restoreTicketId, 9955);
      expect(res.restoreTicketNo, 'TK-2027-9955');
    });

    test('ApiService hits all 9 exact /api/v1/zenith-gov/** endpoints', () async {
      final visited = <String>[];
      ApiService().configureForTest(
        httpClient: _ZenithMockHttpClient((req) async {
          visited.add('${req.method} ${req.url.path}');
          switch (req.url.path) {
            case '/api/v1/zenith-gov/jit/grants':
              return http.StreamedResponse(
                Stream.value(utf8.encode(jsonEncode({
                  'code': '00000',
                  'data': [
                    {
                      'id': 81,
                      'grantCode': 'JIT-81',
                      'username': 'dev_li',
                      'dbName': 'trade_core',
                      'status': 'PENDING',
                    },
                  ],
                }))),
                200,
              );
            case '/api/v1/zenith-gov/jit/grants/81/approve':
              return http.StreamedResponse(
                Stream.value(utf8.encode(jsonEncode({
                  'code': '00000',
                  'data': {
                    'id': 81,
                    'username': 'dev_li',
                    'status': 'ACTIVE',
                    'ephemeralToken': 'jit_once_secret',
                  },
                }))),
                200,
              );
            case '/api/v1/zenith-gov/jit/grants/81/reject':
              return http.StreamedResponse(
                Stream.value(utf8.encode(jsonEncode({
                  'code': '00000',
                  'data': {'id': 81, 'username': 'dev_li', 'status': 'REJECTED'},
                }))),
                200,
              );
            case '/api/v1/zenith-gov/jit/grants/81/revoke':
              return http.StreamedResponse(
                Stream.value(utf8.encode(jsonEncode({
                  'code': '00000',
                  'data': {
                    'id': 81,
                    'username': 'dev_li',
                    'status': 'REVOKED',
                    'revokeReason': '紧急熔断',
                  },
                }))),
                200,
              );
            case '/api/v1/zenith-gov/jit/grants/81/transcript':
              return http.StreamedResponse(
                Stream.value(utf8.encode(jsonEncode({
                  'code': '00000',
                  'data': {
                    'transcript': [
                      {
                        'sql': 'SELECT COUNT(*) FROM orders',
                        'status': 'OK',
                        'durationMs': 11,
                      },
                    ],
                  },
                }))),
                200,
              );
            case '/api/v1/zenith-gov/change-calendar':
              return http.StreamedResponse(
                Stream.value(utf8.encode(jsonEncode({
                  'code': '00000',
                  'data': {
                    'events': [],
                    'conflicts': [],
                    'recommendedSlots': [
                      {'slotLabel': '03:00 ~ 04:00', 'riskScore': 5},
                    ],
                  },
                }))),
                200,
              );
            case '/api/v1/zenith-gov/replication/topology':
              return http.StreamedResponse(
                Stream.value(utf8.encode(jsonEncode({
                  'code': '00000',
                  'data': {
                    'failoverReadinessScore': 95,
                    'maxLagSec': 0.3,
                    'nodes': [
                      {
                        'instanceId': 301,
                        'instanceName': 'primary-1',
                        'role': 'PRIMARY',
                      },
                    ],
                  },
                }))),
                200,
              );
            case '/api/v1/zenith-gov/rollback-snapshots':
              return http.StreamedResponse(
                Stream.value(utf8.encode(jsonEncode({
                  'code': '00000',
                  'data': [
                    {
                      'id': 501,
                      'ticketId': 9901,
                      'backedUpRows': 2400,
                      'failClosedEnforced': 1,
                      'snapshotSha256': 'abcd1234',
                      'rollbackSql': 'UPDATE orders SET status = 1;',
                    },
                  ],
                }))),
                200,
              );
            case '/api/v1/zenith-gov/rollback-snapshots/501/create-restore-ticket':
              return http.StreamedResponse(
                Stream.value(utf8.encode(jsonEncode({
                  'code': '00000',
                  'data': {
                    'snapshotId': 501,
                    'restoreTicketId': 9955,
                    'restoreTicketNo': 'TK-2027-9955',
                    'status': 'RESTORE_TICKET_CREATED',
                  },
                }))),
                200,
              );
            default:
              return http.StreamedResponse(const Stream.empty(), 404);
          }
        }),
      );

      final grants = await ApiService().fetchJitGrants(status: 'PENDING');
      expect(grants.length, 1);

      final approved = await ApiService().approveJitGrant(81, comment: 'ok');
      expect(approved.status, 'ACTIVE');
      expect(approved.oneTimeToken, 'jit_once_secret');

      final rejected = await ApiService().rejectJitGrant(81, comment: 'deny');
      expect(rejected.isRejected, isTrue);

      final revoked = await ApiService().revokeJitGrantNow(81, reason: '紧急熔断');
      expect(revoked.isRevoked, isTrue);

      final transcript = await ApiService().fetchJitTranscript(81);
      expect(transcript.first.sql, contains('SELECT COUNT(*)'));

      final cal = await ApiService().fetchChangeCalendar(instanceId: 301);
      expect(cal.recommendedSlots.length, 1);

      final topo = await ApiService().fetchReplicationTopology(instanceId: 301);
      expect(topo.failoverReadinessScore, 95);

      final snaps = await ApiService().fetchTicketRollbackSnapshots(9901);
      expect(snaps.first.failClosedEnforced, isTrue);

      final restoreRes = await ApiService().createRollbackRestoreTicket(501);
      expect(restoreRes.restoreTicketId, 9955);

      expect(visited, [
        'GET /api/v1/zenith-gov/jit/grants',
        'POST /api/v1/zenith-gov/jit/grants/81/approve',
        'POST /api/v1/zenith-gov/jit/grants/81/reject',
        'POST /api/v1/zenith-gov/jit/grants/81/revoke',
        'GET /api/v1/zenith-gov/jit/grants/81/transcript',
        'GET /api/v1/zenith-gov/change-calendar',
        'POST /api/v1/zenith-gov/replication/topology',
        'GET /api/v1/zenith-gov/rollback-snapshots',
        'POST /api/v1/zenith-gov/rollback-snapshots/501/create-restore-ticket',
      ]);
    });
  });

  group('2. TicketDetail Extracted Cards & V18 Rollback Snapshot Card (Light & Dark)', () {
    testWidgets('TicketBlastAndQualityCard preserves keys & triggers callbacks in Light & Dark themes',
        (WidgetTester tester) async {
      var refreshCalls = 0;
      var runSuiteCalls = 0;
      final blast = ColumnBlastRadiusResult.fromJson({
        'riskGrade': 'HIGH',
        'impactedCount': 1,
        'impactedTargets': [
          {
            'sourceTable': 'orders',
            'sourceColumn': 'status',
            'targetType': 'VIEW',
            'targetName': 'v_order_daily',
            'targetColumn': 'order_status',
            'riskLevel': 'HIGH',
          },
        ],
      });
      final assertions = [
        SqlQualityAssertionItem.fromJson({
          'id': 881,
          'suiteName': '订单状态不变量',
          'assertionType': 'ZERO_ROWS',
          'severity': 'BLOCKER',
          'lastStatus': 'PASSED',
        }),
      ];

      for (final theme in [PacerTheme.lightTheme, PacerTheme.darkTheme]) {
        await tester.pumpWidget(
          MaterialApp(
            theme: theme,
            home: Scaffold(
              body: SingleChildScrollView(
                child: TicketBlastAndQualityCard(
                  blastRadius: blast,
                  qualityAssertions: assertions,
                  onRefreshBlastRadius: () => refreshCalls++,
                  onRunQualitySuite: () => runSuiteCalls++,
                ),
              ),
            ),
          ),
        );
        await tester.pumpAndSettle();
        expect(tester.takeException(), isNull);
        expect(find.byKey(const Key('ticket_blast_radius_card')), findsOneWidget);
        expect(find.byKey(const Key('ticket_quality_assertions_card')), findsOneWidget);
        expect(find.byKey(const Key('ticket_quality_assertion_881')), findsOneWidget);
      }

      await tester.tap(find.byKey(const Key('ticket_blast_radius_refresh_btn')));
      await tester.tap(find.byKey(const Key('ticket_quality_run_suite_btn')));
      await tester.pump();
      expect(refreshCalls, 1);
      expect(runSuiteCalls, 1);
    });

    testWidgets('TicketRollbackSnapshotCard displays row count, failClosedEnforced, SHA-256, SQL & creates restore ticket in Light & Dark themes',
        (WidgetTester tester) async {
      int? createdForSnapshotId;

      for (final theme in [PacerTheme.lightTheme, PacerTheme.darkTheme]) {
        await tester.pumpWidget(
          MaterialApp(
            theme: theme,
            home: Scaffold(
              body: SingleChildScrollView(
                child: TicketRollbackSnapshotCard(
                  snapshots: [sampleSnapshot],
                  onRefresh: () {},
                  onCreateRestoreTicket: (snap) async {
                    createdForSnapshotId = snap.id;
                  },
                ),
              ),
            ),
          ),
        );
        await tester.pumpAndSettle();
        expect(tester.takeException(), isNull);
        expect(find.byKey(const Key('ticket_rollback_snapshot_card')), findsOneWidget);
        expect(find.byKey(const Key('ticket_rollback_fail_closed_501')), findsOneWidget);
        expect(find.byKey(const Key('ticket_rollback_sha256_501')), findsOneWidget);
        expect(find.textContaining('2400'), findsWidgets);
        expect(find.text('生成逆向回滚工单'), findsOneWidget);
      }

      await tester.tap(find.byKey(const Key('ticket_rollback_create_restore_btn_501')));
      await tester.pumpAndSettle();
      expect(createdForSnapshotId, 501);
    });

    testWidgets('TicketRollbackSnapshotCard disables restore action offline and renders created restore badge',
        (WidgetTester tester) async {
      final restoredSnap = sampleSnapshot.copyWith(
        restoreTicketId: 9955,
        restoreTicketNo: 'TK-2027-9955',
        status: 'RESTORE_TICKET_CREATED',
      );
      await tester.pumpWidget(
        MaterialApp(
          theme: PacerTheme.darkTheme,
          home: Scaffold(
            body: SingleChildScrollView(
              child: TicketRollbackSnapshotCard(
                snapshots: [restoredSnap],
                isOfflineReadOnly: true,
                onRefresh: () {},
                onCreateRestoreTicket: (_) async {},
              ),
            ),
          ),
        ),
      );
      await tester.pumpAndSettle();
      expect(tester.takeException(), isNull);
      expect(find.byKey(const Key('ticket_rollback_restored_badge_501')), findsOneWidget);
      final btn = tester.widget<ButtonStyleButton>(
        find.byKey(const Key('ticket_rollback_create_restore_btn_501')),
      );
      expect(btn.onPressed, isNull);
    });

    testWidgets('TicketTimelineAndMetaCard renders metadata, statement progress, BPMN flow & timeline in Light & Dark themes',
        (WidgetTester tester) async {
      tester.view.physicalSize = const Size(900, 1400);
      tester.view.devicePixelRatio = 1.0;
      addTearDown(tester.view.resetPhysicalSize);
      addTearDown(tester.view.resetDevicePixelRatio);

      for (final theme in [PacerTheme.lightTheme, PacerTheme.darkTheme]) {
        await tester.pumpWidget(
          MaterialApp(
            theme: theme,
            home: Scaffold(
              body: TicketTimelineAndMetaCard(
                ticket: sampleTicket,
                detail: sampleDetail,
              ),
            ),
          ),
        );
        await tester.pumpAndSettle();
        expect(tester.takeException(), isNull);
        expect(find.byKey(const Key('ticket_timeline_and_meta_card')), findsOneWidget);
        expect(find.byKey(const Key('ticket_meta_and_progress_card')), findsOneWidget);
        expect(find.textContaining('语句数: 2 条'), findsOneWidget);
        await tester.scrollUntilVisible(
          find.textContaining('核心 DBA 复核'),
          200,
          scrollable: find.byType(Scrollable).first,
        );
        expect(find.textContaining('核心 DBA 复核'), findsOneWidget);
      }
    });

    testWidgets('TicketDetailScreen loads V18 Rollback Snapshot in Tab 2 and triggers 1-tap restore ticket creation',
        (WidgetTester tester) async {
      tester.view.physicalSize = const Size(900, 1500);
      tester.view.devicePixelRatio = 1.0;
      addTearDown(tester.view.resetPhysicalSize);
      addTearDown(tester.view.resetDevicePixelRatio);

      int? restoredSnapId;

      await tester.pumpWidget(
        MaterialApp(
          theme: PacerTheme.darkTheme,
          home: TicketDetailScreen(
            ticket: sampleTicket,
            detailLoader: (_) async => sampleDetail,
            commentsLoader: (_) async => const [],
            blastRadiusAnalyzer: ({
              required int instanceId,
              required String dbName,
              required String sql,
            }) async =>
                const ColumnBlastRadiusResult(),
            qualityAssertionsLoader: ({int? instanceId, String? dbName}) async =>
                const [],
            rollbackSnapshotsLoader: (_) async => [sampleSnapshot],
            restoreTicketCreator: (snapId) async {
              restoredSnapId = snapId;
              return const RollbackRestoreTicketResult(
                snapshotId: 501,
                restoreTicketId: 9955,
                restoreTicketNo: 'TK-2027-9955',
                status: 'RESTORE_TICKET_CREATED',
              );
            },
          ),
        ),
      );
      await tester.pumpAndSettle();
      expect(tester.takeException(), isNull);

      await tester.tap(find.text('逆向回滚脚本'));
      await tester.pumpAndSettle();

      expect(find.byKey(const Key('ticket_rollback_snapshot_card')), findsOneWidget);
      await tester.tap(find.byKey(const Key('ticket_rollback_create_restore_btn_501')));
      await tester.pumpAndSettle();

      expect(restoredSnapId, 501);
      expect(find.byKey(const Key('ticket_rollback_restored_badge_501')), findsOneWidget);
    });
  });

  group('3. Mobile On-Call Zenith Cards & GovernanceGuardScreen Integration', () {
    testWidgets('JitEphemeralAccessCard shows live TTL countdown, Approve/Reject, Instant Revoke & SQL transcript in Light & Dark themes',
        (WidgetTester tester) async {
      var now = DateTime(2027, 1, 2, 20, 0, 0);
      final grants = [
        JitEphemeralGrantItem(
          id: 91,
          grantCode: 'JIT-0091',
          username: 'dev_wang',
          instanceName: 'prod-trade-primary',
          dbName: 'trade_core',
          privilegeScope: 'READ_ONLY',
          durationMinutes: 30,
          reason: '线上异常对账核查',
          status: 'PENDING',
        ),
        JitEphemeralGrantItem(
          id: 92,
          grantCode: 'JIT-0092',
          username: 'sre_zhao',
          instanceName: 'prod-trade-primary',
          dbName: 'trade_core',
          privilegeScope: 'READ_WRITE',
          durationMinutes: 15,
          reason: '紧急订正结算异常',
          status: 'ACTIVE',
          approvedBy: 'dba_chief',
          expiresAt: DateTime(2027, 1, 2, 20, 5, 10),
        ),
      ];

      final events = <String>[];
      final transcripts = <int, List<JitTranscriptEntry>>{
        92: const [
          JitTranscriptEntry(
            sql: 'SELECT * FROM orders WHERE id = 8801 LIMIT 5',
            status: 'OK',
            durationMs: 9,
            executedAt: '20:00:01',
          ),
        ],
      };

      for (final theme in [PacerTheme.lightTheme, PacerTheme.darkTheme]) {
        await tester.pumpWidget(
          MaterialApp(
            theme: theme,
            home: Scaffold(
              body: SingleChildScrollView(
                child: JitEphemeralAccessCard(
                  grants: grants,
                  loadedTranscripts: transcripts,
                  clock: () => now,
                  onRefresh: () {},
                  onApprove: (g) async => events.add('approve:${g.id}'),
                  onReject: (g) async => events.add('reject:${g.id}'),
                  onRevokeNow: (g) async => events.add('revoke:${g.id}'),
                  onLoadTranscript: (g) async => events.add('transcript:${g.id}'),
                ),
              ),
            ),
          ),
        );
        await tester.pumpAndSettle();
        expect(tester.takeException(), isNull);
        expect(find.byKey(const Key('gov_jit_grant_card_91')), findsOneWidget);
        expect(find.byKey(const Key('gov_jit_grant_card_92')), findsOneWidget);
        expect(find.textContaining('05:10'), findsOneWidget);
      }

      // Advance clock by 2 seconds and pump 2 seconds -> live TTL ticks down
      now = now.add(const Duration(seconds: 2));
      await tester.pump(const Duration(seconds: 2));
      expect(find.textContaining('05:08'), findsOneWidget);

      await tester.tap(find.byKey(const Key('gov_jit_approve_91')));
      await tester.tap(find.byKey(const Key('gov_jit_reject_91')));
      await tester.tap(find.byKey(const Key('gov_jit_revoke_92')));
      await tester.tap(find.byKey(const Key('gov_jit_transcript_btn_92')));
      await tester.pumpAndSettle();

      expect(events, ['approve:91', 'reject:91', 'revoke:92', 'transcript:92']);
      expect(find.byKey(const Key('gov_jit_transcript_panel_92')), findsOneWidget);
      expect(find.textContaining('WHERE id = 8801'), findsOneWidget);
    });

    testWidgets('ChangeCalendarConflictCard renders freeze & same-table conflicts and safe slots in Light & Dark themes',
        (WidgetTester tester) async {
      for (final theme in [PacerTheme.lightTheme, PacerTheme.darkTheme]) {
        await tester.pumpWidget(
          MaterialApp(
            theme: theme,
            home: Scaffold(
              body: SingleChildScrollView(
                child: ChangeCalendarConflictCard(
                  calendar: sampleCalendar,
                  onRefresh: () {},
                ),
              ),
            ),
          ),
        );
        await tester.pumpAndSettle();
        expect(tester.takeException(), isNull);
        expect(find.byKey(const Key('gov_change_calendar_section')), findsOneWidget);
        expect(find.byKey(const Key('gov_change_cal_conflict_0')), findsOneWidget);
        expect(find.byKey(const Key('gov_change_cal_conflict_1')), findsOneWidget);
        expect(find.byKey(const Key('gov_change_cal_event_ev-1')), findsOneWidget);
        expect(find.byKey(const Key('gov_change_cal_slot_0')), findsOneWidget);
      }
    });

    testWidgets('ReplicationTopologyLagCard renders lag, GTID gap, read_only drift warning & readiness score in Light & Dark themes',
        (WidgetTester tester) async {
      for (final theme in [PacerTheme.lightTheme, PacerTheme.darkTheme]) {
        await tester.pumpWidget(
          MaterialApp(
            theme: theme,
            home: Scaffold(
              body: SingleChildScrollView(
                child: ReplicationTopologyLagCard(
                  topology: sampleTopology,
                  onRefresh: () {},
                ),
              ),
            ),
          ),
        );
        await tester.pumpAndSettle();
        expect(tester.takeException(), isNull);
        expect(find.byKey(const Key('gov_repl_topology_section')), findsOneWidget);
        expect(find.byKey(const Key('gov_repl_readiness_score')), findsOneWidget);
        expect(find.text('62 / 100'), findsOneWidget);
        expect(find.byKey(const Key('gov_repl_readonly_drift_banner')), findsOneWidget);
        expect(find.byKey(const Key('gov_repl_node_301')), findsOneWidget);
        expect(find.byKey(const Key('gov_repl_node_303')), findsOneWidget);
        expect(find.textContaining('2.50 MB'), findsWidgets);
      }
    });

    testWidgets('Material-ancestor safety: all 4 new Zenith cards mount cleanly without outer Scaffold',
        (WidgetTester tester) async {
      tester.view.physicalSize = const Size(900, 1800);
      tester.view.devicePixelRatio = 1.0;
      addTearDown(tester.view.resetPhysicalSize);
      addTearDown(tester.view.resetDevicePixelRatio);

      await tester.pumpWidget(
        MaterialApp(
          theme: PacerTheme.lightTheme,
          home: SingleChildScrollView(
            child: Column(
              children: [
                TicketRollbackSnapshotCard(
                  snapshots: [sampleSnapshot],
                  onRefresh: () {},
                  onCreateRestoreTicket: (_) async {},
                ),
                JitEphemeralAccessCard(
                  grants: [
                    JitEphemeralGrantItem(
                      id: 95,
                      username: 'sre_safe',
                      instanceName: 'prod-a',
                      dbName: 'db_a',
                      status: 'ACTIVE',
                      expiresAt: DateTime.now().add(const Duration(minutes: 10)),
                    ),
                  ],
                  enableLiveTicker: false,
                  onRefresh: () {},
                  onApprove: (_) async {},
                  onReject: (_) async {},
                  onRevokeNow: (_) async {},
                  onLoadTranscript: (_) async {},
                ),
                ChangeCalendarConflictCard(
                  calendar: sampleCalendar,
                  onRefresh: () {},
                ),
                ReplicationTopologyLagCard(
                  topology: sampleTopology,
                  onRefresh: () {},
                ),
              ],
            ),
          ),
        ),
      );
      await tester.pumpAndSettle();
      expect(tester.takeException(), isNull);
    });

    testWidgets('GovernanceGuardScreen Tab 1 wires JitEphemeralAccessCard Approve, Instant Revoke & Transcript in Dark Theme',
        (WidgetTester tester) async {
      tester.view.physicalSize = const Size(900, 1600);
      tester.view.devicePixelRatio = 1.0;
      addTearDown(tester.view.resetPhysicalSize);
      addTearDown(tester.view.resetDevicePixelRatio);

      int? revokedId;

      await tester.pumpWidget(
        MaterialApp(
          theme: PacerTheme.darkTheme,
          home: GovernanceGuardScreen(
            initialTabIndex: 0,
            initialInstanceId: 301,
            instancesLoader: () async => [sampleInstance],
            databasesLoader: (_) async => const ['trade_core'],
            tablesLoader: (_, __) async => const ['orders'],
            queryAccessLoader: () async => const [],
            dataExportLoader: () async => const [],
            inspectionReportsLoader: ({instanceId}) async => const [],
            driftRecordsLoader: ({limit = 30}) async => const [],
            jitGrantsLoader: ({status, instanceId}) async => [
              JitEphemeralGrantItem(
                id: 105,
                grantCode: 'JIT-105',
                username: 'oncall_wu',
                instanceName: 'prod-trade-primary',
                dbName: 'trade_core',
                privilegeScope: 'READ_WRITE',
                status: 'ACTIVE',
                expiresAt: DateTime.now().add(const Duration(minutes: 20)),
              ),
            ],
            jitGrantRevoker: (grantId, {reason}) async {
              revokedId = grantId;
              return const JitEphemeralGrantItem(
                id: 105,
                grantCode: 'JIT-105',
                username: 'oncall_wu',
                instanceName: 'prod-trade-primary',
                dbName: 'trade_core',
                status: 'REVOKED',
                revokeReason: '已紧急熔断',
              );
            },
            jitTranscriptLoader: (_) async => const [
              JitTranscriptEntry(
                sql: 'UPDATE orders SET retry_cnt = 0 WHERE id = 77',
                status: 'OK',
                durationMs: 22,
              ),
            ],
          ),
        ),
      );
      await tester.pumpAndSettle();
      expect(tester.takeException(), isNull);

      await tester.scrollUntilVisible(
        find.byKey(const Key('gov_jit_revoke_105')),
        250,
        scrollable: find.byType(Scrollable).first,
      );
      await tester.tap(find.byKey(const Key('gov_jit_transcript_btn_105')));
      await tester.pumpAndSettle();
      expect(find.textContaining('retry_cnt = 0'), findsOneWidget);

      await tester.tap(find.byKey(const Key('gov_jit_revoke_105')));
      await tester.pumpAndSettle();
      expect(revokedId, 105);
      expect(find.text('REVOKED'), findsOneWidget);
    });

    testWidgets('GovernanceGuardScreen Tab 3 wires ReplicationTopologyLagCard & ChangeCalendarConflictCard cleanly',
        (WidgetTester tester) async {
      tester.view.physicalSize = const Size(900, 1600);
      tester.view.devicePixelRatio = 1.0;
      addTearDown(tester.view.resetPhysicalSize);
      addTearDown(tester.view.resetDevicePixelRatio);

      await tester.pumpWidget(
        MaterialApp(
          theme: PacerTheme.lightTheme,
          home: GovernanceGuardScreen(
            initialTabIndex: 2,
            initialInstanceId: 301,
            instancesLoader: () async => [sampleInstance],
            databasesLoader: (_) async => const ['trade_core'],
            tablesLoader: (_, __) async => const ['orders'],
            queryAccessLoader: () async => const [],
            dataExportLoader: () async => const [],
            inspectionReportsLoader: ({instanceId}) async => const [],
            driftRecordsLoader: ({limit = 30}) async => const [],
            replicationTopologyLoader: ({instanceId}) async => sampleTopology,
            changeCalendarLoader: ({startDate, endDate, instanceId}) async =>
                sampleCalendar,
          ),
        ),
      );
      await tester.pumpAndSettle();
      expect(tester.takeException(), isNull);

      await tester.scrollUntilVisible(
        find.byKey(const Key('gov_repl_topology_section')),
        250,
        scrollable: find.byType(Scrollable).first,
      );
      expect(find.byKey(const Key('gov_repl_readonly_drift_banner')), findsOneWidget);

      await tester.scrollUntilVisible(
        find.byKey(const Key('gov_change_calendar_section')),
        250,
        scrollable: find.byType(Scrollable).first,
      );
      expect(find.byKey(const Key('gov_change_cal_conflict_0')), findsOneWidget);
      expect(find.byKey(const Key('gov_change_cal_slot_0')), findsOneWidget);
    });
  });

  group('4. Line Budgets, 17-Locale Parity & Copy Policy Compliance', () {
    const locales17 = [
      'ar', 'de', 'en', 'es', 'fr', 'hi', 'id', 'it', 'ja',
      'ko', 'nl', 'pt', 'ru', 'tr', 'vi', 'zh-CN', 'zh-TW',
    ];

    const v01029Keys = [
      'ticketRollbackSnapshotTitle',
      'ticketRollbackSnapshotEmpty',
      'ticketRollbackBackedUpRows',
      'ticketRollbackStatementsCount',
      'ticketRollbackFailClosedOn',
      'ticketRollbackFailClosedOff',
      'ticketRollbackSha256Label',
      'ticketRollbackSqlPreview',
      'ticketRollbackCreateRestoreBtn',
      'ticketRollbackRestoreCreatedBadge',
      'ticketRollbackRestoreCreatedToast',
      'govJitTitle',
      'govJitEmpty',
      'govJitTtlRemaining',
      'govJitDurationBadge',
      'govJitApproveAction',
      'govJitRejectAction',
      'govJitInstantRevokeAction',
      'govJitTranscriptAction',
      'govJitTranscriptEmpty',
      'govJitRevokedToast',
      'govChangeCalTitle',
      'govChangeCalEmpty',
      'govChangeCalConflictsTitle',
      'govChangeCalFreezeBadge',
      'govChangeCalTableCollisionBadge',
      'govChangeCalSafeSlotsTitle',
      'govChangeCalNoConflicts',
      'govReplTopoTitle',
      'govReplTopoEmpty',
      'govReplReadinessScoreLabel',
      'govReplMaxLagLabel',
      'govReplGtidGapLabel',
      'govReplReadOnlyDriftTitle',
      'govReplReadOnlyOk',
      'govReplReadOnlyDriftBadge',
      'govReplPrimaryBadge',
      'govReplReplicaBadge',
    ];

    test('ticket_detail_screen.dart is strictly < 1,600 lines and extracted widgets exist', () {
      final f = File('lib/screens/ticket_detail_screen.dart');
      expect(f.existsSync(), isTrue);
      final lines = f.readAsLinesSync().length;
      expect(
        lines,
        lessThan(1600),
        reason: 'ticket_detail_screen.dart has $lines lines (must be < 1600)',
      );
      for (final path in [
        'lib/widgets/ticket/ticket_blast_and_quality_card.dart',
        'lib/widgets/ticket/ticket_rollback_snapshot_card.dart',
        'lib/widgets/ticket/ticket_timeline_and_meta_card.dart',
      ]) {
        expect(File(path).existsSync(), isTrue, reason: 'Missing $path');
      }
    });

    test('governance_guard_screen.dart is strictly < 2,200 lines and all 3 new Zenith cards exist', () {
      final f = File('lib/screens/governance_guard_screen.dart');
      expect(f.existsSync(), isTrue);
      final lines = f.readAsLinesSync().length;
      expect(
        lines,
        lessThan(2200),
        reason: 'governance_guard_screen.dart has $lines lines (must be < 2200)',
      );
      for (final path in [
        'lib/widgets/governance/jit_ephemeral_access_card.dart',
        'lib/widgets/governance/change_calendar_conflict_card.dart',
        'lib/widgets/governance/replication_topology_lag_card.dart',
      ]) {
        expect(File(path).existsSync(), isTrue, reason: 'Missing $path');
      }
    });

    test('all 17 mobile locale JSON files share 100% identical keys, placeholders, and zero forbidden terms', () {
      final forbiddenRe = RegExp(
        r'\b(Flutter|Dart|Tauri|Rust|Electron|Spring\s*Boot|Vue\s*3|React\s*1[89]|ArkTS|ArkWeb|CodeMirror|Monaco\s*Editor|ECharts|WebCrypto|WebAssembly|WASM|SQLCipher|BLAKE3|Chromium|WebView2|WKWebView|Tailwind\s*CSS|GitHub)\b',
        caseSensitive: false,
      );
      final placeholderRe = RegExp(r'\{[a-zA-Z0-9_]+\}');

      final enMap = jsonDecode(File('assets/i18n/en.json').readAsStringSync())
          as Map<String, dynamic>;
      final enKeys = enMap.keys.toSet();
      for (final k in v01029Keys) {
        expect(enKeys.contains(k), isTrue, reason: 'Missing $k in en.json');
      }

      for (final code in locales17) {
        final file = File('assets/i18n/$code.json');
        expect(file.existsSync(), isTrue, reason: 'Missing $code.json');
        final map = jsonDecode(file.readAsStringSync()) as Map<String, dynamic>;
        expect(map.keys.toSet(), enKeys, reason: 'Key mismatch in $code.json');

        for (final entry in map.entries) {
          final text = entry.value.toString();
          expect(text.trim().isNotEmpty, isTrue);
          expect(
            forbiddenRe.hasMatch(text),
            isFalse,
            reason: 'Forbidden copy term in $code.json[${entry.key}]: $text',
          );
          final enPhs = placeholderRe
              .allMatches(enMap[entry.key].toString())
              .map((m) => m.group(0)!)
              .toSet();
          final locPhs = placeholderRe
              .allMatches(text)
              .map((m) => m.group(0)!)
              .toSet();
          expect(
            locPhs,
            enPhs,
            reason: 'Placeholder mismatch in $code.json[${entry.key}]',
          );
        }
      }
    });

    test('new ticket and governance Dart UI files contain zero forbidden tech-stack or GitHub exposure', () {
      final forbiddenRe = RegExp(
        r'(Rust\s*\+|\bTauri\b|\bVue\s*3\b|\bReact\s*1[89]\b|\bElectron\b|\bSpring\s*Boot\b|\bGitHub\s*(?:Actions|Releases?|源码|仓库)\b|github\.com/wmsir)',
        caseSensitive: false,
      );
      for (final path in [
        'lib/screens/ticket_detail_screen.dart',
        'lib/screens/governance_guard_screen.dart',
        'lib/widgets/ticket/ticket_blast_and_quality_card.dart',
        'lib/widgets/ticket/ticket_rollback_snapshot_card.dart',
        'lib/widgets/ticket/ticket_timeline_and_meta_card.dart',
        'lib/widgets/ticket/ticket_approval_dialogs.dart',
        'lib/widgets/governance/jit_ephemeral_access_card.dart',
        'lib/widgets/governance/change_calendar_conflict_card.dart',
        'lib/widgets/governance/replication_topology_lag_card.dart',
        'lib/widgets/governance/gov_approvals_and_ai_sections.dart',
      ]) {
        final content = File(path).readAsStringSync();
        expect(
          forbiddenRe.hasMatch(content),
          isFalse,
          reason: 'Forbidden copy pattern detected in $path',
        );
      }
    });
  });
}
