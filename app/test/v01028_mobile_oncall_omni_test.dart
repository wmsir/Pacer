import 'dart:convert';
import 'dart:io';
import 'dart:typed_data';
import 'package:flutter/material.dart';
import 'package:flutter_test/flutter_test.dart';
import 'package:http/http.dart' as http;
import 'package:pacer_app/l10n/app_localizations.dart';
import 'package:pacer_app/models/db_instance_model.dart';
import 'package:pacer_app/models/ticket_model.dart';
import 'package:pacer_app/models/user_model.dart';
import 'package:pacer_app/screens/governance_guard_screen.dart';
import 'package:pacer_app/screens/profile_screen.dart';
import 'package:pacer_app/screens/ticket_detail_screen.dart';
import 'package:pacer_app/screens/ticket_list_screen.dart';
import 'package:pacer_app/services/api_service.dart';
import 'package:pacer_app/services/app_lock_gate_service.dart';
import 'package:pacer_app/services/auth_service.dart';
import 'package:pacer_app/services/encrypted_offline_cache_service.dart';
import 'package:pacer_app/services/offline_push_gateway_service.dart';
import 'package:pacer_app/services/ticket_service.dart';
import 'package:pacer_app/theme/pacer_theme.dart';
import 'package:pacer_app/widgets/governance/app_lock_pin_sheet.dart';
import 'package:pacer_app/widgets/governance/ash_wait_triage_card.dart';
import 'package:pacer_app/widgets/governance/data_api_watchlist_card.dart';
import 'package:pacer_app/widgets/governance/shard_wave_control_card.dart';
import 'package:shared_preferences/shared_preferences.dart';

class _MockRoutingClient extends http.BaseClient {
  final Future<http.StreamedResponse> Function(http.BaseRequest request) handler;

  _MockRoutingClient(this.handler);

  @override
  Future<http.StreamedResponse> send(http.BaseRequest request) =>
      handler(request);
}

class _OfflineHttpClient extends http.BaseClient {
  @override
  Future<http.StreamedResponse> send(http.BaseRequest request) async {
    throw const SocketException('Simulated offline network');
  }
}

String _makeJwt(int expEpochSeconds) {
  final h = base64Url
      .encode(utf8.encode('{"alg":"HS256","typ":"JWT"}'))
      .replaceAll('=', '');
  final p = base64Url
      .encode(utf8.encode('{"sub":"dba_oncall","exp":$expEpochSeconds}'))
      .replaceAll('=', '');
  return '$h.$p.sig_test_2028';
}

Future<void> _enterPinOnKeypad(WidgetTester tester, String sixDigits) async {
  for (final ch in sixDigits.split('')) {
    final keyFinder = find.byKey(Key('app_lock_key_$ch'));
    await tester.ensureVisible(keyFinder);
    await tester.tap(keyFinder);
    await tester.pump();
  }
  await tester.pumpAndSettle();
}

void main() {
  TestWidgetsFlutterBinding.ensureInitialized();

  final sampleTicket = const SqlTicket(
    id: 9801,
    instanceId: 201,
    ticketNo: 'TK-2027-9801',
    title: '核心账务分片表联合索引在线扩容',
    instanceName: 'prod-core-ledger',
    dbName: 'ledger_db',
    changeType: 'DDL',
    status: TicketStatus.pending,
    riskLevel: RiskLevel.high,
    riskScore: 91,
    submitter: '研发-周工',
    submitTime: '2027-01-02 16:00',
    sqlPreview: 'ALTER TABLE ledger_entries ADD INDEX idx_acct_ts(account_id, created_at);',
    expectedRows: 50000,
  );

  final sampleDetail = SqlTicketDetail(
    ticket: sampleTicket,
    fullSql:
        'ALTER TABLE `ledger_entries` ADD INDEX `idx_acct_ts` (`account_id`, `created_at`);',
    rollbackSql:
        'ALTER TABLE `ledger_entries` DROP INDEX `idx_acct_ts`;',
    astRiskRules: const ['命中大表 DDL 规则，需在低峰窗口执行'],
    dbaSuggestions: const ['已核验分片灰度策略'],
    dryRunPassed: true,
    dryRunAffectedRows: 50000,
    timeline: const [],
  );

  final sampleInstance = const DbInstance(
    id: 201,
    instanceName: 'prod-core-ledger',
    dbType: 'MySQL 8.0',
    env: 'PROD',
    host: '10.0.8.12',
    port: 3306,
    qps: 6100,
    activeConnections: 190,
    maxConnections: 2000,
    replicationLagMs: 1,
    status: DbHealthStatus.healthy,
    clusterRole: '主控写节点',
  );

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

  group('1. Pure-Dart PBKDF2-HMAC-SHA256 & AppLockGateService Security', () {
    test('PureDartPbkdf2 matches standard PBKDF2-HMAC-SHA256 test vectors', () {
      // Standard PBKDF2-HMAC-SHA256 vector: P="password", S="salt", c=1, dkLen=32
      expect(
        PureDartPbkdf2.deriveHex(
          password: utf8.encode('password'),
          salt: utf8.encode('salt'),
          iterations: 1,
          dkLen: 32,
        ),
        '120fb6cffcf8b32c43e7225256c4f837a86548c92ccc35480805987cb70be17b',
      );
      // Standard PBKDF2-HMAC-SHA256 vector: P="password", S="salt", c=2, dkLen=32
      expect(
        PureDartPbkdf2.deriveHex(
          password: utf8.encode('password'),
          salt: utf8.encode('salt'),
          iterations: 2,
          dkLen: 32,
        ),
        'ae4d0c95af6b46d32d0adff928f06dd02a303f8ef3c251dfd6e2d85a95474c43',
      );
      // Standard PBKDF2-HMAC-SHA256 vector: P="password", S="salt", c=4096, dkLen=32
      expect(
        PureDartPbkdf2.deriveHex(
          password: utf8.encode('password'),
          salt: utf8.encode('salt'),
          iterations: 4096,
          dkLen: 32,
        ),
        'c5e478d59288c841aa530db6845c4c8d962893a001ce4e11a4963873aa98134a',
      );
    });

    test('setupPin validates 6-digit format, persists PBKDF2 hash without plaintext PIN, and verifies constant-time', () async {
      final lock = AppLockGateService.detached();
      expect(await lock.setupPin('12345'), isFalse);
      expect(await lock.setupPin('1234567'), isFalse);
      expect(await lock.setupPin('12ab56'), isFalse);
      expect(lock.isPinEnabled, isFalse);

      final ok = await lock.setupPin(
        '258036',
        autoLockAfterSec: 60,
        biometricUnlockEnabled: true,
        iterations: 1200,
        saltOverride: Uint8List.fromList(List<int>.generate(16, (i) => i + 1)),
      );
      expect(ok, isTrue);
      expect(lock.isPinEnabled, isTrue);
      expect(lock.autoLockAfterSec, 60);
      expect(lock.biometricUnlockEnabled, isTrue);
      expect(lock.isLocked, isFalse);

      final sp = await SharedPreferences.getInstance();
      for (final k in sp.getKeys()) {
        expect(sp.get(k).toString(), isNot(contains('258036')));
      }

      lock.lockNow();
      expect(lock.requiresUnlock, isTrue);

      final wrong = await lock.verifyPin('999999');
      expect(wrong.unlocked, isFalse);
      expect(wrong.remainingAttempts, 4);
      expect(lock.requiresUnlock, isTrue);

      final right = await lock.verifyPin('258036');
      expect(right.unlocked, isTrue);
      expect(right.remainingAttempts, 5);
      expect(lock.requiresUnlock, isFalse);
    });

    test('enforces 5-attempt lockout cooldown, blocks biometric bypass during cooldown, and recovers after expiry', () async {
      var now = DateTime(2027, 1, 2, 14, 0, 0);
      final lock = AppLockGateService.detached(
        clock: () => now,
        biometricHook: (_) async => true,
        lockoutCooldownSec: 90,
      );
      await lock.setupPin(
        '654321',
        biometricUnlockEnabled: true,
        iterations: 500,
      );
      lock.lockNow();

      for (var attempt = 1; attempt <= 4; attempt++) {
        final res = await lock.verifyPin('00000$attempt');
        expect(res.unlocked, isFalse);
        expect(res.lockedOut, isFalse);
        expect(res.remainingAttempts, 5 - attempt);
      }

      // 5th wrong attempt triggers lockout cooldown
      final fifth = await lock.verifyPin('000005');
      expect(fifth.unlocked, isFalse);
      expect(fifth.lockedOut, isTrue);
      expect(fifth.remainingAttempts, 0);
      expect(fifth.remainingLockoutSec, 90);
      expect(lock.isLockedOut, isTrue);

      // Even the correct PIN and biometric hook MUST be rejected during active cooldown
      final blockedCorrect = await lock.verifyPin('654321');
      expect(blockedCorrect.unlocked, isFalse);
      expect(blockedCorrect.lockedOut, isTrue);

      final blockedBio = await lock.unlockWithBiometric();
      expect(blockedBio.unlocked, isFalse);
      expect(blockedBio.lockedOut, isTrue);

      // Advance clock past 90s cooldown -> correct PIN unlocks cleanly
      now = now.add(const Duration(seconds: 91));
      expect(lock.isLockedOut, isFalse);
      final recovered = await lock.verifyPin('654321');
      expect(recovered.unlocked, isTrue);
      expect(lock.requiresUnlock, isFalse);
    });

    test('platform biometric unlock hook abstraction unlocks when enabled and falls back cleanly on failure', () async {
      var bioResult = false;
      final lock = AppLockGateService.detached(
        biometricHook: (_) async => bioResult,
      );
      await lock.setupPin(
        '112233',
        biometricUnlockEnabled: false,
        iterations: 400,
      );
      lock.lockNow();

      // Disabled biometric option refuses unlock
      final disabledAttempt = await lock.unlockWithBiometric();
      expect(disabledAttempt.unlocked, isFalse);
      expect(lock.requiresUnlock, isTrue);

      await lock.setBiometricUnlockEnabled(true);
      final failedBio = await lock.unlockWithBiometric();
      expect(failedBio.unlocked, isFalse);
      expect(lock.requiresUnlock, isTrue);

      bioResult = true;
      final okBio = await lock.unlockWithBiometric();
      expect(okBio.unlocked, isTrue);
      expect(lock.requiresUnlock, isFalse);
    });

    test('background idle timeout (default 120s & custom threshold) auto-locks on resume', () async {
      var now = DateTime(2027, 1, 2, 15, 0, 0);
      final lock = AppLockGateService.detached(clock: () => now);
      await lock.setupPin('778899', iterations: 400);
      expect(lock.autoLockAfterSec, 120);
      expect(lock.requiresUnlock, isFalse);

      // Background for 119s (< 120s) -> remains unlocked on resume
      lock.onLifecycleStateChanged(AppLifecycleState.paused);
      now = now.add(const Duration(seconds: 119));
      lock.onLifecycleStateChanged(AppLifecycleState.resumed);
      expect(lock.requiresUnlock, isFalse);

      // Background for 120s (>= 120s) -> auto-locks immediately on resume
      lock.onLifecycleStateChanged(AppLifecycleState.paused);
      now = now.add(const Duration(seconds: 120));
      lock.onLifecycleStateChanged(AppLifecycleState.resumed);
      expect(lock.requiresUnlock, isTrue);

      // Unlock and reconfigure autoLockAfterSec to 30s
      await lock.verifyPin('778899');
      await lock.setAutoLockAfterSec(30);
      lock.onLifecycleStateChanged(AppLifecycleState.paused);
      now = now.add(const Duration(seconds: 31));
      lock.onLifecycleStateChanged(AppLifecycleState.resumed);
      expect(lock.requiresUnlock, isTrue);
    });

    test('EncryptedOfflineCacheService blocks decryption while AppLockGateService is locked and unblocks after verifyPin', () async {
      final token = _makeJwt(
        DateTime.now().add(const Duration(hours: 3)).millisecondsSinceEpoch ~/ 1000,
      );
      final cache = EncryptedOfflineCacheService();
      await cache.saveTicketList(
        username: 'dba_oncall',
        sessionToken: token,
        tickets: [sampleTicket],
      );
      await cache.saveTicketDetail(
        username: 'dba_oncall',
        sessionToken: token,
        detail: sampleDetail,
      );

      await AppLockGateService().setupPin('314159', iterations: 500);
      AppLockGateService().lockNow();
      expect(AppLockGateService().requiresUnlock, isTrue);

      // Metadata probe succeeds without decrypting, while decryption returns null
      expect(
        await cache.probeValidSnapshotSavedAt(
          recordKey: EncryptedOfflineCacheService.ticketListRecordKey,
          username: 'dba_oncall',
          sessionToken: token,
        ),
        isNotNull,
      );
      expect(
        await cache.loadTicketList(username: 'dba_oncall', sessionToken: token),
        isNull,
      );
      expect(
        await cache.loadTicketDetail(
          ticketId: sampleTicket.id,
          username: 'dba_oncall',
          sessionToken: token,
        ),
        isNull,
      );

      // Unlock PIN -> encrypted offline cache decrypts immediately
      final unlocked = await AppLockGateService().verifyPin('314159');
      expect(unlocked.unlocked, isTrue);
      final listSnap =
          await cache.loadTicketList(username: 'dba_oncall', sessionToken: token);
      final detailSnap = await cache.loadTicketDetail(
        ticketId: sampleTicket.id,
        username: 'dba_oncall',
        sessionToken: token,
      );
      expect(listSnap?.tickets.first.ticketNo, 'TK-2027-9801');
      expect(detailSnap?.detail.fullSql, contains('idx_acct_ts'));
    });

    test('AuthService.logout() wipes AppLockGateService PIN credentials, lockout state, and encrypted offline cache', () async {
      final token = _makeJwt(
        DateTime.now().add(const Duration(hours: 2)).millisecondsSinceEpoch ~/ 1000,
      );
      AuthService().setCurrentUserForTest(
        UserProfile(
          username: 'dba_oncall',
          nickname: '值班专家',
          role: 'DBA',
          phone: '',
          email: 'oncall@fwpt.cn',
          dataScope: 'PROD',
          token: token,
          isDemo: false,
        ),
      );
      await EncryptedOfflineCacheService().saveTicketList(
        username: 'dba_oncall',
        sessionToken: token,
        tickets: [sampleTicket],
      );
      await AppLockGateService().setupPin('908070', iterations: 400);
      AppLockGateService().lockNow();
      expect(AppLockGateService().isPinEnabled, isTrue);
      expect(AppLockGateService().requiresUnlock, isTrue);

      await AuthService().logout();

      expect(AppLockGateService().isPinEnabled, isFalse);
      expect(AppLockGateService().requiresUnlock, isFalse);
      expect((await EncryptedOfflineCacheService().getStats()).entryCount, 0);
      final sp = await SharedPreferences.getInstance();
      expect(
        sp.getKeys().where((k) => k.startsWith(AppLockGateService.storagePrefix)),
        isEmpty,
      );
    });
  });

  group('2. /api/v1/omni-gov Models & ApiService Contract', () {
    test('parses AshTimelineSnapshot stacked buckets, category totals, and root blockers', () {
      final snap = AshTimelineSnapshot.fromJson({
        'instanceId': 201,
        'minutes': 30,
        'buckets': [
          {
            'bucketTime': '16:10',
            'CPU': 6,
            'IO': 4,
            'LOCK': 5,
            'NETWORK': 1,
            'COMMIT': 2,
          },
          {
            'bucketTime': '16:15',
            'CPU': 2,
            'IO': 1,
            'LOCK': 3,
            'NETWORK': 0,
            'COMMIT': 1,
          },
        ],
        'rootBlockers': [
          {
            'blockingSessionId': '4409',
            'dbName': 'ledger_db',
            'waitCategory': 'LOCK',
            'waitEvent': 'innodb_row_lock_wait',
            'blockedCount': 7,
            'sampleSql': 'UPDATE ledger_entries SET balance = balance - 100 WHERE id = 9',
          },
        ],
      });

      expect(snap.instanceId, 201);
      expect(snap.countForCategory('CPU'), 8);
      expect(snap.countForCategory('LOCK'), 8);
      expect(snap.countForCategory('IO'), 5);
      expect(snap.totalWaitEvents, 25);
      expect(snap.topBlockers.length, 1);
      expect(snap.topBlockers.first.numericSessionId, 4409);
      expect(snap.topBlockers.first.blockedCount, 7);
    });

    test('parses LogicalShardGroupItem stringified shard_topology_json & wave rollout control state', () {
      final group = LogicalShardGroupItem.fromJson({
        'id': 12,
        'group_code': 'SHARD_LEDGER_64',
        'title': '核心账务 64 分片组',
        'logical_table_pattern': 'ledger_entries_{00..63}',
        'shard_key_column': 'account_id',
        'routing_strategy': 'HASH_MOD',
        'shard_topology_json': jsonEncode([
          {'shardId': 's00', 'instanceId': 201, 'dbName': 'ledger_00', 'status': 'ONLINE'},
          {'shardId': 's01', 'instanceId': 201, 'dbName': 'ledger_01', 'status': 'ONLINE'},
          {'shardId': 's02', 'instanceId': 202, 'dbName': 'ledger_02', 'status': 'DEGRADED'},
        ]),
        'last_rollout_status': 'RUNNING',
        'last_rollout_json': jsonEncode({
          'status': 'RUNNING',
          'currentStage': 'STAGE_2_GRAY',
          'completedShards': 1,
          'totalShards': 3,
          'message': '金丝雀首分片断言通过，正在推进灰度批次',
        }),
      });

      expect(group.shardCount, 3);
      expect(group.healthyShardCount, 2);
      expect(group.isAllShardsHealthy, isFalse);
      expect(group.effectiveWaveStatus, 'RUNNING');
      expect(group.rolloutWave?.currentStage, 'STAGE_2_GRAY');

      final paused = group.copyWithWaveResult(
        ShardWaveControlResult.fromJson({
          'groupId': 12,
          'action': 'PAUSE',
          'status': 'PAUSED',
          'message': '值班人员已手动暂停灰度波次',
        }),
      );
      expect(paused.effectiveWaveStatus, 'PAUSED');
      expect(paused.rolloutWave?.isPaused, isTrue);
    });

    test('parses PublishedDataApiWatchItem & DataApiDynamicQueryResult accurately', () {
      final api = PublishedDataApiWatchItem.fromJson({
        'id': 33,
        'apiCode': 'API_ORDER_SUMMARY',
        'title': '订单实时对账摘要服务',
        'pathSlug': 'order-reconcile-summary',
        'instanceId': 201,
        'dbName': 'ledger_db',
        'qpsLimit': 120,
        'cacheTtlSec': 30,
        'callCount': 4820,
        'tokenPrefix': 'pcr_live',
        'paramsSchemaJson': '[{"name":"status"},{"name":"merchant_id"}]',
      });
      expect(api.id, 33);
      expect(api.filterableFields, ['status', 'merchant_id']);
      expect(api.callCount, 4820);

      final res = DataApiDynamicQueryResult.fromJson({
        'rows': [
          {'order_no': 'ORD-1', 'mobile': '138****0001', 'status': 'PAID'},
        ],
        'durationMs': 9,
        'cacheHit': true,
        'maskedColumns': ['mobile'],
      }, fallbackSlug: api.pathSlug);
      expect(res.pathSlug, 'order-reconcile-summary');
      expect(res.effectiveColumns, ['order_no', 'mobile', 'status']);
      expect(res.cacheHit, isTrue);
      expect(res.maskedColumns, ['mobile']);
    });

    test('ApiService hits exact /api/v1/omni-gov/* endpoints for ASH, Shard Waves, and Dynamic Data API query', () async {
      final seen = <String>[];
      String? capturedApiTokenHeader;
      Map<String, dynamic>? capturedWaveBody;
      Map<String, dynamic>? capturedDynamicQueryBody;

      ApiService().configureForTest(
        httpClient: _MockRoutingClient((req) async {
          seen.add('${req.method} ${req.url.path}');
          final rawBody = req is http.Request ? req.body : '';
          final bodyMap = rawBody.isNotEmpty
              ? jsonDecode(rawBody) as Map<String, dynamic>
              : <String, dynamic>{};

          switch (req.url.path) {
            case '/api/v1/omni-gov/ash/timeline':
              return http.StreamedResponse(
                Stream.value(utf8.encode(jsonEncode({
                  'code': '00000',
                  'data': {
                    'instanceId': 201,
                    'categoryTotals': {'CPU': 4, 'LOCK': 2},
                    'rootBlockers': [],
                  },
                }))),
                200,
              );
            case '/api/v1/omni-gov/ash/sample':
              return http.StreamedResponse(
                Stream.value(utf8.encode(jsonEncode({
                  'code': '00000',
                  'data': {
                    'instanceId': 201,
                    'categoryTotals': {'CPU': 5, 'IO': 2, 'LOCK': 1},
                  },
                }))),
                200,
              );
            case '/api/v1/omni-gov/shards/groups':
              return http.StreamedResponse(
                Stream.value(utf8.encode(jsonEncode({
                  'code': '00000',
                  'data': [
                    {
                      'id': 12,
                      'groupCode': 'SHARD_LEDGER',
                      'title': '账务分片组',
                      'shards': [
                        {'shardId': 's0', 'status': 'ONLINE'},
                      ],
                      'lastRolloutStatus': 'RUNNING',
                    },
                  ],
                }))),
                200,
              );
            case '/api/v1/omni-gov/shards/groups/12/rollout/control':
              capturedWaveBody = bodyMap;
              return http.StreamedResponse(
                Stream.value(utf8.encode(jsonEncode({
                  'code': '00000',
                  'data': {
                    'groupId': 12,
                    'action': bodyMap['action'],
                    'status': 'PAUSED',
                  },
                }))),
                200,
              );
            case '/api/v1/nextgen-gov/data-apis':
              return http.StreamedResponse(
                Stream.value(utf8.encode(jsonEncode({
                  'code': '00000',
                  'data': [
                    {
                      'id': 33,
                      'title': '订单对账服务',
                      'pathSlug': 'orders-feed',
                      'qpsLimit': 100,
                      'callCount': 88,
                    },
                  ],
                }))),
                200,
              );
            case '/api/v1/omni-gov/data-apis/orders-feed/query':
              capturedApiTokenHeader = req.headers['X-Pacer-Api-Token'];
              capturedDynamicQueryBody = bodyMap;
              return http.StreamedResponse(
                Stream.value(utf8.encode(jsonEncode({
                  'code': '00000',
                  'data': {
                    'rows': [
                      {'id': 1, 'status': 'PAID'},
                    ],
                    'durationMs': 6,
                  },
                }))),
                200,
              );
            default:
              return http.StreamedResponse(const Stream.empty(), 404);
          }
        }),
      );

      final ash = await ApiService().fetchAshTimeline(instanceId: 201);
      expect(ash.totalWaitEvents, 6);

      final sampled =
          await ApiService().captureAshSample(instanceId: 201, dbName: 'ledger_db');
      expect(sampled.totalWaitEvents, 8);

      final groups = await ApiService().fetchLogicalShardGroups();
      expect(groups.length, 1);

      final waveRes = await ApiService().controlShardRolloutWave(
        groupId: 12,
        action: 'pause',
      );
      expect(waveRes.status, 'PAUSED');
      expect(capturedWaveBody?['action'], 'PAUSE');

      await expectLater(
        ApiService().controlShardRolloutWave(groupId: 12, action: 'INVALID'),
        throwsA(isA<ApiException>()),
      );

      final apis = await ApiService().fetchPublishedDataApis(instanceId: 201);
      expect(apis.first.pathSlug, 'orders-feed');

      final queryRes = await ApiService().queryPublishedDataApiDynamic(
        pathSlug: 'orders-feed',
        scopeToken: 'pcr_tok_secret',
        filters: const [
          DataApiDynamicFilterRule(field: 'status', operator: 'eq', value: 'PAID'),
        ],
        limit: 10,
      );
      expect(queryRes.rows.length, 1);
      expect(capturedApiTokenHeader, 'pcr_tok_secret');
      expect(capturedDynamicQueryBody?['where'], {
        'status': {'eq': 'PAID'},
      });

      expect(
        seen,
        [
          'GET /api/v1/omni-gov/ash/timeline',
          'POST /api/v1/omni-gov/ash/sample',
          'GET /api/v1/omni-gov/shards/groups',
          'POST /api/v1/omni-gov/shards/groups/12/rollout/control',
          'GET /api/v1/nextgen-gov/data-apis',
          'POST /api/v1/omni-gov/data-apis/orders-feed/query',
        ],
      );
    });
  });

  group('3. Omni Widgets, Material Ancestor Safety & Light/Dark Rendering', () {
    testWidgets('AshWaitTriageCard renders stacked category bars and executes MFA blocker kill in Light & Dark themes',
        (WidgetTester tester) async {
      final timeline = AshTimelineSnapshot(
        instanceId: 201,
        categoryTotals: const {
          'CPU': 5,
          'IO': 3,
          'LOCK': 4,
          'NETWORK': 1,
          'COMMIT': 2,
        },
        topBlockers: const [
          AshBlockerSessionItem(
            sessionId: '7712',
            dbName: 'ledger_db',
            waitCategory: 'LOCK',
            waitEvent: 'row_lock_wait',
            blockedCount: 6,
            sampleSql: 'UPDATE accounts SET frozen = 1 WHERE id = 42',
          ),
        ],
      );

      var sampleClicks = 0;
      String? killedSid;

      for (final theme in [PacerTheme.lightTheme, PacerTheme.darkTheme]) {
        await tester.pumpWidget(
          MaterialApp(
            theme: theme,
            home: Scaffold(
              body: SingleChildScrollView(
                child: AshWaitTriageCard(
                  timeline: timeline,
                  onRefresh: () {},
                  onCaptureSample: () => sampleClicks++,
                  onKillBlocker: (b) async => killedSid = b.sessionId,
                ),
              ),
            ),
          ),
        );
        await tester.pumpAndSettle();
        expect(tester.takeException(), isNull);
        expect(find.byKey(const Key('gov_ash_stacked_bar')), findsOneWidget);
        expect(find.byKey(const Key('gov_ash_segment_CPU')), findsOneWidget);
        expect(find.byKey(const Key('gov_ash_segment_LOCK')), findsOneWidget);
        expect(find.byKey(const Key('gov_ash_blocker_7712')), findsOneWidget);
      }

      await tester.tap(find.byKey(const Key('gov_ash_sample_btn')));
      await tester.pump();
      expect(sampleClicks, 1);

      await tester.tap(find.byKey(const Key('gov_ash_kill_btn_7712')));
      await tester.pumpAndSettle();
      expect(killedSid, '7712');
    });

    testWidgets('ShardWaveControlCard renders shard health & dispatches Pause / Resume / Abort in Light & Dark themes',
        (WidgetTester tester) async {
      final groups = [
        LogicalShardGroupItem.fromJson({
          'id': 19,
          'groupCode': 'SHARD_ORDERS_16',
          'title': '交易订单 16 分片集群',
          'logicalTablePattern': 'orders_{00..15}',
          'shardKeyColumn': 'buyer_id',
          'routingStrategy': 'HASH_MOD',
          'shards': [
            {'shardId': 's0', 'status': 'ONLINE'},
            {'shardId': 's1', 'status': 'ONLINE'},
          ],
          'lastRolloutStatus': 'RUNNING',
          'rollout': {
            'status': 'RUNNING',
            'currentStage': 'STAGE_1_CANARY',
            'completedShards': 1,
            'totalShards': 2,
          },
        }),
      ];

      final actions = <String>[];

      for (final theme in [PacerTheme.lightTheme, PacerTheme.darkTheme]) {
        await tester.pumpWidget(
          MaterialApp(
            theme: theme,
            home: Scaffold(
              body: SingleChildScrollView(
                child: ShardWaveControlCard(
                  shardGroups: groups,
                  onRefresh: () {},
                  onControlWave: (g, act) async => actions.add('${g.id}:$act'),
                ),
              ),
            ),
          ),
        );
        await tester.pumpAndSettle();
        expect(tester.takeException(), isNull);
        expect(find.byKey(const Key('gov_shard_group_card_19')), findsOneWidget);
      }

      await tester.tap(find.byKey(const Key('gov_shard_pause_19')));
      await tester.tap(find.byKey(const Key('gov_shard_resume_19')));
      await tester.tap(find.byKey(const Key('gov_shard_abort_19')));
      await tester.pumpAndSettle();
      expect(actions, ['19:PAUSE', '19:RESUME', '19:ABORT']);
    });

    testWidgets('DataApiWatchlistCard pins APIs, refreshes, and executes Dynamic Filter Quick View in Light & Dark themes',
        (WidgetTester tester) async {
      final apis = const [
        PublishedDataApiWatchItem(
          id: 41,
          title: '商户结算流水接口',
          pathSlug: 'merchant-settlement',
          dbName: 'ledger_db',
          qpsLimit: 80,
          cacheTtlSec: 60,
          callCount: 320,
          filterableFields: ['status'],
        ),
        PublishedDataApiWatchItem(
          id: 42,
          title: '实名核验脱敏查询接口',
          pathSlug: 'kyc-masked-view',
          dbName: 'user_db',
          qpsLimit: 50,
          cacheTtlSec: 0,
          callCount: 910,
          filterableFields: ['region'],
        ),
      ];

      final pinned = <int>{41};
      List<DataApiDynamicFilterRule>? capturedFilters;

      for (final theme in [PacerTheme.lightTheme, PacerTheme.darkTheme]) {
        await tester.pumpWidget(
          MaterialApp(
            theme: theme,
            home: Scaffold(
              body: SingleChildScrollView(
                child: DataApiWatchlistCard(
                  apis: apis,
                  pinnedApiIds: pinned,
                  onRefresh: () {},
                  onTogglePin: (id) => pinned.add(id),
                  onQuickQuery: ({
                    required String pathSlug,
                    String? scopeToken,
                    List<DataApiDynamicFilterRule> filters = const [],
                    int limit = 20,
                  }) async {
                    capturedFilters = filters;
                    return DataApiDynamicQueryResult(
                      pathSlug: pathSlug,
                      rows: const [
                        {'merchant': 'M-800', 'phone': '139****6677'},
                      ],
                      durationMs: 11,
                      cacheHit: true,
                    );
                  },
                ),
              ),
            ),
          ),
        );
        await tester.pumpAndSettle();
        expect(tester.takeException(), isNull);
        expect(find.byKey(const Key('gov_data_api_card_41')), findsOneWidget);
      }

      await tester.tap(find.byKey(const Key('gov_data_api_quick_view_toggle_41')));
      await tester.pumpAndSettle();
      await tester.enterText(
        find.byKey(const Key('gov_data_api_filter_val_41')),
        'SETTLED',
      );
      await tester.tap(find.byKey(const Key('gov_data_api_query_btn_41')));
      await tester.pumpAndSettle();

      expect(capturedFilters?.first.field, 'status');
      expect(capturedFilters?.first.value, 'SETTLED');
      expect(find.textContaining('139****6677'), findsOneWidget);
    });

    testWidgets('AppLockPinSheet completes 2-step PIN setup and unlocks locked gate in Light & Dark themes',
        (WidgetTester tester) async {
      tester.view.physicalSize = const Size(800, 1200);
      tester.view.devicePixelRatio = 1.0;
      addTearDown(tester.view.resetPhysicalSize);
      addTearDown(tester.view.resetDevicePixelRatio);

      final lock = AppLockGateService.detached(
        biometricHook: (_) async => true,
      );
      var setupDone = false;

      await tester.pumpWidget(
        MaterialApp(
          theme: PacerTheme.lightTheme,
          home: Scaffold(
            body: AppLockPinSheet(
              mode: AppLockPinMode.setup,
              service: lock,
              onCompleted: (ok) => setupDone = ok,
            ),
          ),
        ),
      );
      await tester.pumpAndSettle();
      expect(tester.takeException(), isNull);

      await tester.tap(find.byKey(const Key('app_lock_timeout_chip_60')));
      await tester.tap(find.byKey(const Key('app_lock_bio_switch')));
      await tester.pumpAndSettle();

      await _enterPinOnKeypad(tester, '246810');
      await _enterPinOnKeypad(tester, '246810');

      expect(setupDone, isTrue);
      expect(lock.isPinEnabled, isTrue);
      expect(lock.autoLockAfterSec, 60);
      expect(lock.biometricUnlockEnabled, isTrue);

      // Lock and render unlock sheet in Dark Theme
      lock.lockNow();
      var unlockedDone = false;
      await tester.pumpWidget(
        MaterialApp(
          theme: PacerTheme.darkTheme,
          home: Scaffold(
            body: AppLockPinSheet(
              mode: AppLockPinMode.unlock,
              service: lock,
              onCompleted: (ok) => unlockedDone = ok,
            ),
          ),
        ),
      );
      await tester.pumpAndSettle();
      expect(tester.takeException(), isNull);

      await _enterPinOnKeypad(tester, '246810');
      expect(unlockedDone, isTrue);
      expect(lock.requiresUnlock, isFalse);
    });

    testWidgets('TicketListScreen & TicketDetailScreen guard encrypted offline cache behind PIN unlock when enabled',
        (WidgetTester tester) async {
      tester.view.physicalSize = const Size(900, 1400);
      tester.view.devicePixelRatio = 1.0;
      addTearDown(tester.view.resetPhysicalSize);
      addTearDown(tester.view.resetDevicePixelRatio);

      final validToken = _makeJwt(
        DateTime.now().add(const Duration(hours: 3)).millisecondsSinceEpoch ~/ 1000,
      );
      AuthService().setCurrentUserForTest(
        UserProfile(
          username: 'dba_oncall',
          nickname: '值班DBA',
          role: 'DBA',
          phone: '',
          email: 'oncall@fwpt.cn',
          dataScope: 'PROD',
          token: validToken,
          isDemo: false,
        ),
      );
      await EncryptedOfflineCacheService().saveTicketList(
        username: 'dba_oncall',
        sessionToken: validToken,
        tickets: [sampleTicket],
      );
      await EncryptedOfflineCacheService().saveTicketDetail(
        username: 'dba_oncall',
        sessionToken: validToken,
        detail: sampleDetail,
      );

      await AppLockGateService().setupPin('135790', iterations: 400);
      AppLockGateService().lockNow();

      ApiService().configureForTest(
        httpClient: _OfflineHttpClient(),
        requestTimeout: const Duration(milliseconds: 120),
      );

      await tester.pumpWidget(
        MaterialApp(
          theme: PacerTheme.lightTheme,
          home: const TicketListScreen(),
        ),
      );
      await tester.pumpAndSettle();

      // Offline cache button is visible, but ticket title is NOT decrypted yet
      expect(
        find.byKey(const Key('ticket_list_view_offline_cache_btn')),
        findsOneWidget,
      );
      expect(find.text('TK-2027-9801'), findsNothing);

      // Tapping view offline cache opens AppLockPinSheet gate
      await tester.tap(find.byKey(const Key('ticket_list_view_offline_cache_btn')));
      await tester.pumpAndSettle();
      expect(find.byKey(const Key('app_lock_pin_sheet')), findsOneWidget);

      await _enterPinOnKeypad(tester, '135790');
      expect(find.text('TK-2027-9801'), findsOneWidget);

      // Re-lock and verify TicketDetailScreen offline view also enforces lock gate
      AppLockGateService().lockNow();
      await tester.pumpWidget(
        MaterialApp(
          theme: PacerTheme.darkTheme,
          home: TicketDetailScreen(
            ticket: sampleTicket,
            initialOfflineReadOnly: true,
          ),
        ),
      );
      await tester.pumpAndSettle();

      expect(
        find.byKey(const Key('ticket_detail_app_lock_gate_card')),
        findsOneWidget,
      );
      expect(find.textContaining('idx_acct_ts'), findsNothing);

      await tester.tap(find.byKey(const Key('ticket_detail_unlock_pin_btn')));
      await tester.pumpAndSettle();
      await _enterPinOnKeypad(tester, '135790');

      expect(find.byKey(const Key('ticket_detail_offline_banner')), findsOneWidget);
      expect(find.textContaining('idx_acct_ts'), findsWidgets);
    });

    testWidgets('ProfileScreen exposes App-Lock PIN settings with Material-safe tiles in Light & Dark themes',
        (WidgetTester tester) async {
      tester.view.physicalSize = const Size(900, 1400);
      tester.view.devicePixelRatio = 1.0;
      addTearDown(tester.view.resetPhysicalSize);
      addTearDown(tester.view.resetDevicePixelRatio);

      await AppLockGateService().setupPin('864209', iterations: 300);

      for (final theme in [PacerTheme.lightTheme, PacerTheme.darkTheme]) {
        await tester.pumpWidget(
          MaterialApp(
            theme: theme,
            home: const ProfileScreen(),
          ),
        );
        await tester.pumpAndSettle();
        expect(tester.takeException(), isNull);
        expect(
          find.byKey(const Key('profile_app_lock_pin_tile')),
          findsOneWidget,
        );
      }

      await tester.tap(find.byKey(const Key('profile_app_lock_pin_tile')));
      await tester.pumpAndSettle();
      expect(tester.takeException(), isNull);
      expect(
        find.byKey(const Key('profile_app_lock_manage_sheet')),
        findsOneWidget,
      );
      await tester.tap(find.byKey(const Key('profile_app_lock_lock_now_btn')));
      await tester.pumpAndSettle();
      expect(AppLockGateService().requiresUnlock, isTrue);
    });

    testWidgets('GovernanceGuardScreen integrates ASH, Shard Wave, and Data API Watchlist cards in Dark Theme',
        (WidgetTester tester) async {
      tester.view.physicalSize = const Size(900, 1600);
      tester.view.devicePixelRatio = 1.0;
      addTearDown(tester.view.resetPhysicalSize);
      addTearDown(tester.view.resetDevicePixelRatio);

      String? killedToken;
      String? controlledAction;

      await tester.pumpWidget(
        MaterialApp(
          theme: PacerTheme.darkTheme,
          home: GovernanceGuardScreen(
            initialTabIndex: 2,
            initialInstanceId: 201,
            instancesLoader: () async => [sampleInstance],
            databasesLoader: (_) async => const ['ledger_db'],
            tablesLoader: (_, __) async => const ['ledger_entries'],
            queryAccessLoader: () async => const [],
            dataExportLoader: () async => const [],
            inspectionReportsLoader: ({instanceId}) async => const [],
            driftRecordsLoader: ({limit = 30}) async => const [],
            ashTimelineLoader: ({required int instanceId, int minutes = 30}) async =>
                const AshTimelineSnapshot(
              instanceId: 201,
              categoryTotals: {'CPU': 3, 'LOCK': 5},
              topBlockers: [
                AshBlockerSessionItem(
                  sessionId: '5501',
                  waitCategory: 'LOCK',
                  waitEvent: 'mdl_lock_wait',
                  blockedCount: 4,
                ),
              ],
            ),
            ashStepUpRequester: (_, __, ___) async => 'step_up_tok_ash',
            ashBlockerKiller: (instId, sid, {stepUpToken}) async {
              killedToken = '$instId:$sid:$stepUpToken';
            },
            shardGroupsLoader: () async => [
              LogicalShardGroupItem.fromJson({
                'id': 88,
                'groupCode': 'SHARD_CORE',
                'title': '核心账本分片组',
                'shards': [
                  {'shardId': 's0', 'status': 'ONLINE'},
                ],
                'lastRolloutStatus': 'RUNNING',
              }),
            ],
            shardWaveController: ({
              required int groupId,
              required String action,
            }) async {
              controlledAction = '$groupId:$action';
              return ShardWaveControlResult(
                groupId: groupId,
                action: action,
                status: 'PAUSED',
              );
            },
            cdcPipelinesLoader: ({instanceId}) async => const [],
            opsActionCardsLoader: () async => const [],
            dataApisLoader: ({instanceId}) async => const [
              PublishedDataApiWatchItem(
                id: 66,
                title: '账务月度汇总接口',
                pathSlug: 'ledger-monthly',
                callCount: 150,
              ),
            ],
          ),
        ),
      );
      await tester.pumpAndSettle();
      expect(tester.takeException(), isNull);

      await tester.scrollUntilVisible(
        find.byKey(const Key('gov_ash_kill_btn_5501')),
        250,
        scrollable: find.byType(Scrollable).first,
      );
      await tester.tap(find.byKey(const Key('gov_ash_kill_btn_5501')));
      await tester.pumpAndSettle();
      expect(killedToken, '201:5501:step_up_tok_ash');

      await tester.scrollUntilVisible(
        find.byKey(const Key('gov_shard_pause_88')),
        250,
        scrollable: find.byType(Scrollable).first,
      );
      await tester.tap(find.byKey(const Key('gov_shard_pause_88')));
      await tester.pumpAndSettle();
      expect(controlledAction, '88:PAUSE');

      // Switch to Tab 4 and verify DataApiWatchlistCard renders
      await tester.tap(find.byKey(const Key('gov_tab_ops_ai')));
      await tester.pumpAndSettle();
      await tester.scrollUntilVisible(
        find.byKey(const Key('gov_data_api_card_66')),
        250,
        scrollable: find.byType(Scrollable).first,
      );
      expect(find.byKey(const Key('gov_data_api_card_66')), findsOneWidget);
    });
  });

  group('4. 17-Locale Parity, Copy Policy & Monolith Line Budget', () {
    const locales17 = [
      'ar', 'de', 'en', 'es', 'fr', 'hi', 'id', 'it', 'ja',
      'ko', 'nl', 'pt', 'ru', 'tr', 'vi', 'zh-CN', 'zh-TW',
    ];

    const v01028Keys = [
      'appLockTitle',
      'appLockSubtitle',
      'appLockSetupTitle',
      'appLockConfirmPinHint',
      'appLockUnlockTitle',
      'appLockUnlockSubtitle',
      'appLockEnabledBadge',
      'appLockDisabledBadge',
      'appLockAutoLockLabel',
      'appLockAutoLockValue',
      'appLockWrongPinError',
      'appLockLockoutBanner',
      'appLockPinMismatch',
      'appLockSavedToast',
      'appLockDisabledToast',
      'appLockDisableAction',
      'appLockLockNowAction',
      'appLockGateLockedBanner',
      'appLockUnlockAction',
      'govAshTitle',
      'govAshSampleAction',
      'govAshEmpty',
      'govAshTopBlockers',
      'govAshQuickKillAction',
      'govShardWaveTitle',
      'govShardWaveEmpty',
      'govShardHealthyCount',
      'govShardPauseAction',
      'govShardResumeAction',
      'govShardAbortAction',
      'govShardWaveUpdatedToast',
      'govDataApiWatchTitle',
      'govDataApiWatchEmpty',
      'govDataApiPinnedBadge',
      'govDataApiQuickFilter',
      'govDataApiRunPreview',
    ];

    test('all 17 locale JSON bundles share 100% identical keys, placeholders, and zero forbidden tech-stack terms', () {
      final forbiddenRe = RegExp(
        r'\b(Flutter|Dart|Tauri|Rust|Electron|Spring\s*Boot|Vue\s*3|React\s*1[89]|ArkTS|ArkWeb|CodeMirror|Monaco\s*Editor|ECharts|WebCrypto|WebAssembly|WASM|SQLCipher|BLAKE3|Chromium|WebView2|WKWebView|Tailwind\s*CSS|GitHub)\b',
        caseSensitive: false,
      );
      final placeholderRe = RegExp(r'\{[a-zA-Z0-9_]+\}');

      final enMap = jsonDecode(File('assets/i18n/en.json').readAsStringSync())
          as Map<String, dynamic>;
      final enKeys = enMap.keys.toSet();
      for (final reqKey in v01028Keys) {
        expect(enKeys.contains(reqKey), isTrue, reason: 'Missing $reqKey in en.json');
      }

      for (final code in locales17) {
        final f = File('assets/i18n/$code.json');
        expect(f.existsSync(), isTrue, reason: 'Missing $code.json');
        final map = jsonDecode(f.readAsStringSync()) as Map<String, dynamic>;
        expect(map.keys.toSet(), enKeys, reason: 'Key set mismatch in $code.json');

        for (final entry in map.entries) {
          final text = entry.value.toString();
          expect(text.trim().isNotEmpty, isTrue, reason: 'Empty ${entry.key} in $code.json');
          expect(
            forbiddenRe.hasMatch(text),
            isFalse,
            reason: 'Forbidden term in $code.json[${entry.key}]: $text',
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

    test('governance_guard_screen.dart stays strictly under 2,200 lines after modular widget extraction', () {
      final screenFile = File('lib/screens/governance_guard_screen.dart');
      expect(screenFile.existsSync(), isTrue);
      final lineCount = screenFile.readAsLinesSync().length;
      expect(
        lineCount,
        lessThan(2200),
        reason: 'governance_guard_screen.dart has $lineCount lines (must be < 2200)',
      );

      for (final extracted in [
        'lib/widgets/governance/ash_wait_triage_card.dart',
        'lib/widgets/governance/shard_wave_control_card.dart',
        'lib/widgets/governance/data_api_watchlist_card.dart',
        'lib/widgets/governance/app_lock_pin_sheet.dart',
        'lib/widgets/governance/ops_lineage_cards.dart',
        'lib/widgets/governance/compliance_param_push_cards.dart',
      ]) {
        expect(File(extracted).existsSync(), isTrue, reason: 'Missing $extracted');
      }
    });
  });
}
