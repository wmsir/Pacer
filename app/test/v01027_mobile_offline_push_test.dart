import 'dart:convert';
import 'dart:io';
import 'package:flutter/material.dart';
import 'package:flutter_test/flutter_test.dart';
import 'package:http/http.dart' as http;
import 'package:pacer_app/models/db_instance_model.dart';
import 'package:pacer_app/models/ticket_model.dart';
import 'package:pacer_app/models/user_model.dart';
import 'package:pacer_app/screens/governance_guard_screen.dart';
import 'package:pacer_app/screens/profile_screen.dart';
import 'package:pacer_app/screens/ticket_detail_screen.dart';
import 'package:pacer_app/screens/ticket_list_screen.dart';
import 'package:pacer_app/services/api_service.dart';
import 'package:pacer_app/services/auth_service.dart';
import 'package:pacer_app/services/encrypted_offline_cache_service.dart';
import 'package:pacer_app/services/offline_push_gateway_service.dart';
import 'package:pacer_app/services/ticket_service.dart';
import 'package:pacer_app/theme/pacer_theme.dart';
import 'package:shared_preferences/shared_preferences.dart';

class _RoutingHttpClient extends http.BaseClient {
  final Future<http.StreamedResponse> Function(http.BaseRequest request) handler;

  _RoutingHttpClient(this.handler);

  @override
  Future<http.StreamedResponse> send(http.BaseRequest request) => handler(request);
}

class _UnreachableHttpClient extends http.BaseClient {
  @override
  Future<http.StreamedResponse> send(http.BaseRequest request) async {
    throw const SocketException('Simulated offline network');
  }
}

String _makeJwtWithExp(int expEpochSeconds) {
  final header = base64Url.encode(utf8.encode('{"alg":"HS256","typ":"JWT"}')).replaceAll('=', '');
  final payload = base64Url
      .encode(utf8.encode('{"sub":"dba_alice","exp":$expEpochSeconds}'))
      .replaceAll('=', '');
  return '$header.$payload.sig_demo_value';
}

void main() {
  TestWidgetsFlutterBinding.ensureInitialized();

  final sampleTicket = const SqlTicket(
    id: 9012,
    instanceId: 201,
    ticketNo: 'TK-2027-9012',
    title: '订单表清理历史冗余列并校准余额约束',
    instanceName: 'prod-core-orders',
    dbName: 'shop_db',
    changeType: 'DDL',
    status: TicketStatus.pending,
    riskLevel: RiskLevel.high,
    riskScore: 88,
    submitter: '研发-陈工',
    submitTime: '2027-01-02 10:20',
    sqlPreview: 'ALTER TABLE orders DROP COLUMN legacy_mobile;',
    expectedRows: 12000,
  );

  final sampleDetail = SqlTicketDetail(
    ticket: sampleTicket,
    fullSql: 'ALTER TABLE `orders` DROP COLUMN `legacy_mobile`;\n'
        'ALTER TABLE `orders` MODIFY COLUMN `amount` DECIMAL(18,2) NOT NULL;',
    rollbackSql: 'ALTER TABLE `orders` ADD COLUMN `legacy_mobile` VARCHAR(32);',
    astRiskRules: const ['命中 DDL 删列高危规则，需核验下游字段血缘'],
    dbaSuggestions: const ['建议开启微批步态并先运行业务质量断言'],
    dryRunPassed: true,
    dryRunAffectedRows: 12000,
    timeline: const [
      ApprovalStep(
        nodeName: '发起申请',
        operator: '研发-陈工',
        time: '2027-01-02 10:20',
        status: 'COMPLETED',
      ),
    ],
  );

  final sampleComments = [
    TicketReviewComment(
      id: 301,
      ticketId: '9012',
      lineNumber: 1,
      authorUsername: 'dba_alice',
      authorName: '爱丽丝',
      content: '确认下游报表已切换至 masked_mobile 字段后再放行',
      status: 'OPEN',
      createdAt: DateTime(2027, 1, 2, 10, 25),
    ),
  ];

  final sampleBlastRadius = ColumnBlastRadiusResult.fromJson({
    'riskGrade': 'CRITICAL',
    'impactedCount': 2,
    'parsedChanges': [
      {
        'tableName': 'orders',
        'columnName': 'legacy_mobile',
        'changeAction': 'DROP_COLUMN',
      },
      {
        'tableName': 'orders',
        'columnName': 'amount',
        'changeAction': 'MODIFY_COLUMN',
      },
    ],
    'impactedTargets': [
      {
        'sourceTable': 'orders',
        'sourceColumn': 'legacy_mobile',
        'targetType': 'VIEW',
        'targetName': 'v_order_customer_summary',
        'targetColumn': 'contact_phone',
        'inheritedMaskLevel': 'L3',
        'riskLevel': 'CRITICAL',
      },
      {
        'sourceTable': 'orders',
        'sourceColumn': 'amount',
        'targetType': 'REPORT_SUBSCRIPTION',
        'targetName': '每日财务结算对账表',
        'targetColumn': 'gross_amount',
        'riskLevel': 'HIGH',
      },
    ],
    'summary': '检测到删列操作将影响 2 个下游视图与定时报表对象',
  });

  final sampleAssertions = [
    SqlQualityAssertionItem.fromJson({
      'id': 701,
      'suiteName': '订单账务不变量套件',
      'instanceId': 201,
      'dbName': 'shop_db',
      'targetTable': 'orders',
      'assertionType': 'ZERO_ROWS',
      'assertionSql': 'SELECT id FROM orders WHERE amount < 0',
      'severity': 'BLOCKER',
      'bindToTicketExecution': 1,
      'lastStatus': 'PASSED',
      'lastDetail': '返回 0 行违规记录，满足 ZERO_ROWS 不变量',
    }),
    SqlQualityAssertionItem.fromJson({
      'id': 702,
      'suiteName': '对账总额校验',
      'instanceId': 201,
      'dbName': 'shop_db',
      'targetTable': 'orders',
      'assertionType': 'NON_NEGATIVE',
      'assertionSql': 'SELECT MIN(amount) FROM orders',
      'severity': 'BLOCKER',
      'lastStatus': 'FAILED',
      'lastDetail': '检出非法负值 [-10.00]，违反非负不变量',
    }),
  ];

  final sampleInstances = const [
    DbInstance(
      id: 201,
      instanceName: 'prod-core-orders',
      dbType: 'MySQL 8.0',
      env: 'PROD',
      host: '10.0.2.10',
      port: 3306,
      qps: 4800,
      activeConnections: 140,
      maxConnections: 2000,
      replicationLagMs: 1,
      status: DbHealthStatus.healthy,
      clusterRole: '主控写节点',
    ),
  ];

  setUp(() async {
    SharedPreferences.setMockInitialValues({});
    EncryptedOfflineCacheService().setClockForTest(null);
    OfflinePushGatewayService().resetForTest();
    ApiService().resetTestOverrides();
    ApiService().exitSandboxDemoMode();
    AuthService().setCurrentUserForTest(null);
    TicketService().clear();
  });

  tearDown(() async {
    EncryptedOfflineCacheService().setClockForTest(null);
    ApiService().resetTestOverrides();
    ApiService().exitSandboxDemoMode();
    await AuthService().logout();
    OfflinePushGatewayService().resetForTest();
  });

  group('1. Pure-Dart Crypto & Encrypted Read-Only Offline Approval Cache', () {
    test('PureDartSha256 matches official NIST SHA-256 and RFC 4231 HMAC-SHA256 vectors', () {
      expect(
        PureDartSha256.toHex(PureDartSha256.digest(utf8.encode(''))),
        'e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855',
      );
      expect(
        PureDartSha256.toHex(PureDartSha256.digest(utf8.encode('abc'))),
        'ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad',
      );
      // RFC 4231 Test Case 2: key = "Jefe", data = "what do ya want for nothing?"
      expect(
        PureDartSha256.toHex(
          PureDartSha256.hmac(
            utf8.encode('Jefe'),
            utf8.encode('what do ya want for nothing?'),
          ),
        ),
        '5bdcc146bf60754e6a042426089575c75a003f089d2739839dec58b964ec3843',
      );
    });

    test('encrypted offline cache roundtrips tickets, full SQL, PR comments, blast radius & assertions without storing plaintext', () async {
      final cache = EncryptedOfflineCacheService();
      final futureExp =
          DateTime.now().add(const Duration(hours: 4)).millisecondsSinceEpoch ~/ 1000;
      final token = _makeJwtWithExp(futureExp);

      final savedList = await cache.saveTicketList(
        username: 'dba_alice',
        sessionToken: token,
        tickets: [sampleTicket],
      );
      expect(savedList, isTrue);

      final savedDetail = await cache.saveTicketDetail(
        username: 'dba_alice',
        sessionToken: token,
        detail: sampleDetail,
        comments: sampleComments,
        blastRadius: sampleBlastRadius,
        qualityAssertions: sampleAssertions,
      );
      expect(savedDetail, isTrue);

      // Verify raw SharedPreferences contains ZERO plaintext SQL or comments
      final sp = await SharedPreferences.getInstance();
      final rawDetailEnvelope = sp.getString(
        EncryptedOfflineCacheService.storageKeyFor(
          EncryptedOfflineCacheService.detailRecordKey(9012),
        ),
      );
      expect(rawDetailEnvelope, isNotNull);
      expect(rawDetailEnvelope, isNot(contains('legacy_mobile')));
      expect(rawDetailEnvelope, isNot(contains('DROP COLUMN')));
      expect(rawDetailEnvelope, isNot(contains('v_order_customer_summary')));
      expect(rawDetailEnvelope, isNot(contains('masked_mobile')));

      final loadedList = await cache.loadTicketList(
        username: 'dba_alice',
        sessionToken: token,
      );
      expect(loadedList, isNotNull);
      expect(loadedList!.tickets.length, 1);
      expect(loadedList.tickets.first.ticketNo, 'TK-2027-9012');

      final loadedDetail = await cache.loadTicketDetail(
        ticketId: 9012,
        username: 'dba_alice',
        sessionToken: token,
      );
      expect(loadedDetail, isNotNull);
      expect(loadedDetail!.detail.fullSql, contains('DROP COLUMN `legacy_mobile`'));
      expect(loadedDetail.comments.length, 1);
      expect(loadedDetail.comments.first.content, contains('masked_mobile'));
      expect(loadedDetail.blastRadius?.riskGrade, 'CRITICAL');
      expect(loadedDetail.blastRadius?.impactedObjects.length, 2);
      expect(loadedDetail.qualityAssertions.length, 2);

      final stats = await cache.getStats();
      expect(stats.entryCount, 2);
      expect(stats.hasTicketList, isTrue);
      expect(stats.detailSnapshotCount, 1);
    });

    test('encrypted offline cache rejects ciphertext/MAC/header tampering and wrong session token', () async {
      final cache = EncryptedOfflineCacheService();
      const tokenA = 'live_session_token_alpha_2027';
      const tokenB = 'live_session_token_beta_2027';

      await cache.saveTicketList(
        username: 'dba_alice',
        sessionToken: tokenA,
        tickets: [sampleTicket],
      );

      // Different session token cannot decrypt or authenticate
      expect(
        await cache.loadTicketList(username: 'dba_alice', sessionToken: tokenB),
        isNull,
      );

      // Re-save and tamper a single byte in ciphertext
      await cache.saveTicketList(
        username: 'dba_alice',
        sessionToken: tokenA,
        tickets: [sampleTicket],
      );
      final sp = await SharedPreferences.getInstance();
      final storageKey = EncryptedOfflineCacheService.storageKeyFor(
        EncryptedOfflineCacheService.ticketListRecordKey,
      );
      final env = jsonDecode(sp.getString(storageKey)!) as Map<String, dynamic>;
      final ctBytes = base64Decode(env['ct'] as String);
      ctBytes[0] = ctBytes[0] ^ 0xFF;
      env['ct'] = base64Encode(ctBytes);
      await sp.setString(storageKey, jsonEncode(env));

      expect(
        await cache.loadTicketList(username: 'dba_alice', sessionToken: tokenA),
        isNull,
      );
      // Corrupted entry must be purged immediately
      expect(sp.getString(storageKey), isNull);

      // Re-save and tamper expiry timestamp
      await cache.saveTicketList(
        username: 'dba_alice',
        sessionToken: tokenA,
        tickets: [sampleTicket],
      );
      final env2 = jsonDecode(sp.getString(storageKey)!) as Map<String, dynamic>;
      env2['exp'] = (env2['exp'] as int) + 60000;
      await sp.setString(storageKey, jsonEncode(env2));
      expect(
        await cache.loadTicketList(username: 'dba_alice', sessionToken: tokenA),
        isNull,
      );
    });

    test('encrypted offline cache auto-purges ALL entries on AuthService.logout() and on token/TTL expiry', () async {
      final cache = EncryptedOfflineCacheService();
      final now = DateTime(2027, 1, 2, 12, 0);
      cache.setClockForTest(() => now);

      final validJwt = _makeJwtWithExp(
        now.add(const Duration(hours: 2)).millisecondsSinceEpoch ~/ 1000,
      );
      AuthService().setCurrentUserForTest(
        UserProfile(
          username: 'dba_alice',
          nickname: '爱丽丝',
          role: 'DBA',
          phone: '',
          email: 'alice@fwpt.cn',
          dataScope: 'PROD',
          token: validJwt,
          isDemo: false,
        ),
      );

      await cache.saveTicketList(
        username: 'dba_alice',
        sessionToken: validJwt,
        tickets: [sampleTicket],
      );
      await cache.saveTicketDetail(
        username: 'dba_alice',
        sessionToken: validJwt,
        detail: sampleDetail,
      );
      expect((await cache.getStats()).entryCount, 2);

      // Logout must purge ALL cached entries immediately
      await AuthService().logout();
      expect((await cache.getStats()).entryCount, 0);

      // Re-populate and advance clock past JWT expiry -> auto-purges all entries
      await cache.saveTicketList(
        username: 'dba_alice',
        sessionToken: validJwt,
        tickets: [sampleTicket],
      );
      await cache.saveTicketDetail(
        username: 'dba_alice',
        sessionToken: validJwt,
        detail: sampleDetail,
      );
      expect((await cache.getStats()).entryCount, 2);

      cache.setClockForTest(() => now.add(const Duration(hours: 3)));
      expect(
        await cache.loadTicketList(username: 'dba_alice', sessionToken: validJwt),
        isNull,
      );
      expect((await cache.getStats()).entryCount, 0);
    });

    test('TicketService caches live tickets, offers explicit offline opt-in on network error, and blocks writes offline', () async {
      final validToken = _makeJwtWithExp(
        DateTime.now().add(const Duration(hours: 3)).millisecondsSinceEpoch ~/ 1000,
      );
      AuthService().setCurrentUserForTest(
        UserProfile(
          username: 'dba_alice',
          nickname: '爱丽丝',
          role: 'DBA',
          phone: '',
          email: 'alice@fwpt.cn',
          dataScope: 'PROD',
          token: validToken,
          isDemo: false,
        ),
      );

      // Step 1: Online fetch succeeds and saves encrypted offline snapshot
      ApiService().configureForTest(
        httpClient: _RoutingHttpClient((req) async {
          if (req.url.path == '/api/v1/ticket/list') {
            return http.StreamedResponse(
              Stream.value(utf8.encode(jsonEncode({
                'code': '00000',
                'data': [sampleTicket.toJson()],
              }))),
              200,
              headers: const {'content-type': 'application/json'},
            );
          }
          return http.StreamedResponse(const Stream.empty(), 404);
        }),
      );
      await TicketService().fetchTickets(forceRefresh: true);
      expect(TicketService().tickets.length, 1);
      expect(TicketService().isViewingOfflineSnapshot, isFalse);

      // Step 2: Network goes offline -> fetchTickets keeps real error and flags available offline snapshot
      TicketService().clear();
      ApiService().configureForTest(
        httpClient: _UnreachableHttpClient(),
        requestTimeout: const Duration(milliseconds: 200),
      );
      await TicketService().fetchTickets(forceRefresh: true);
      expect(TicketService().tickets, isEmpty);
      expect(TicketService().errorMessage, contains('获取生产工单列表失败'));
      expect(TicketService().hasAvailableOfflineSnapshot, isTrue);
      expect(TicketService().isViewingOfflineSnapshot, isFalse);

      // Step 3: User opts in -> loads encrypted snapshot read-only; all write mutations blocked
      final loaded = await TicketService().loadOfflineCachedTickets();
      expect(loaded, isTrue);
      expect(TicketService().isViewingOfflineSnapshot, isTrue);
      expect(TicketService().tickets.length, 1);
      expect(TicketService().tickets.first.ticketNo, 'TK-2027-9012');

      expect(
        await TicketService().approveTicket(
          ticketId: 9012,
          executionMode: 'IMMEDIATE',
        ),
        isFalse,
      );
      expect(
        await TicketService().rejectTicket(ticketId: 9012, reason: 'test'),
        isFalse,
      );
      expect(await TicketService().executeNow(9012), isFalse);
      expect(await TicketService().urgeTicket(9012), isFalse);
    });

    test('ApiService auto-purges encrypted offline cache immediately on HTTP 401 token expiry response', () async {
      final cache = EncryptedOfflineCacheService();
      const token = 'session_tok_expiring_401';
      await cache.saveTicketList(
        username: 'dba_alice',
        sessionToken: token,
        tickets: [sampleTicket],
      );
      expect((await cache.getStats()).entryCount, 1);

      ApiService().configureForTest(
        httpClient: _RoutingHttpClient((req) async {
          return http.StreamedResponse(
            Stream.value(utf8.encode(jsonEncode({
              'code': 'A0230',
              'message': '登录会话已过期，请重新登录',
            }))),
            401,
            headers: const {'content-type': 'application/json'},
          );
        }),
      );

      await expectLater(
        ApiService().get('/api/v1/ticket/list'),
        throwsA(isA<ApiException>()),
      );
      // Wait one event-loop tick for unawaited purgeAll()
      await Future<void>.delayed(const Duration(milliseconds: 20));
      expect((await cache.getStats()).entryCount, 0);
    });
  });

  group('2. Lock-Screen Offline Push Gateway Client & Wake Deep-Link Routing', () {
    test('persists local deviceId and event toggles in SharedPreferences across restarts', () async {
      final svc = OfflinePushGatewayService.detached();
      final id1 = await svc.ensureDeviceId();
      expect(id1, startsWith('pacer-mob-'));
      expect(svc.enabledEvents, containsAll(OfflinePushGatewayService.supportedEventTypes));

      await svc.setEventEnabled('cdc.alert', false);
      expect(svc.isEventEnabled('cdc.alert'), isFalse);

      final svcReloaded = OfflinePushGatewayService.detached();
      final id2 = await svcReloaded.ensureDeviceId();
      expect(id2, id1);
      expect(svcReloaded.isEventEnabled('cdc.alert'), isFalse);
      expect(svcReloaded.isEventEnabled('ticket.approval'), isTrue);
    });

    test('calls /mobile-push/register, /mobile-push/list, and /mobile-push/test with exact payloads', () async {
      final calls = <String>[];
      Map<String, dynamic>? registeredBody;
      Map<String, dynamic>? testBody;

      ApiService().configureForTest(
        httpClient: _RoutingHttpClient((req) async {
          calls.add('${req.method} ${req.url.path}');
          final rawBody = req is http.Request ? req.body : '';
          final jsonBody = rawBody.isNotEmpty
              ? jsonDecode(rawBody) as Map<String, dynamic>
              : <String, dynamic>{};

          if (req.url.path == '/api/v1/nextgen-gov/mobile-push/register') {
            registeredBody = jsonBody;
            return http.StreamedResponse(
              Stream.value(utf8.encode(jsonEncode({
                'code': '00000',
                'data': {
                  'id': 51,
                  'username': 'dba_alice',
                  'deviceId': jsonBody['deviceId'],
                  'platform': jsonBody['platform'],
                  'pushChannel': jsonBody['pushChannel'],
                  'endpointUrl': jsonBody['endpointUrl'],
                  'eventTypes': jsonBody['eventTypes'],
                  'enabled': 1,
                  'hasAuthSecret': true,
                },
              }))),
              200,
            );
          }
          if (req.url.path == '/api/v1/nextgen-gov/mobile-push/list') {
            return http.StreamedResponse(
              Stream.value(utf8.encode(jsonEncode({
                'code': '00000',
                'data': [
                  {
                    'id': 51,
                    'username': 'dba_alice',
                    'deviceId': registeredBody?['deviceId'] ?? 'pacer-mob-1',
                    'platform': 'ANDROID',
                    'pushChannel': 'WEBHOOK',
                    'endpointUrl': 'https://push.enterprise.example/notify',
                    'eventTypes': 'ticket.approval,breakglass.activated',
                    'enabled': 1,
                  },
                ],
              }))),
              200,
            );
          }
          if (req.url.path == '/api/v1/nextgen-gov/mobile-push/test') {
            testBody = jsonBody;
            return http.StreamedResponse(
              Stream.value(utf8.encode(jsonEncode({
                'code': '00000',
                'data': {
                  'subscriptionId': 51,
                  'deviceId': jsonBody['deviceId'],
                  'delivered': true,
                  'httpStatus': 200,
                  'message': '推送网关已接收离线唤醒消息（HTTP 200）',
                },
              }))),
              200,
            );
          }
          return http.StreamedResponse(const Stream.empty(), 404);
        }),
      );

      final pushSvc = OfflinePushGatewayService();
      final sub = await pushSvc.registerSubscription(
        endpointUrl: 'https://push.enterprise.example/notify',
        pushChannel: 'WEBHOOK',
        authSecret: 'sec_hmac_2027',
        eventTypes: const ['ticket.approval', 'breakglass.activated'],
      );
      expect(sub.id, 51);
      expect(sub.hasAuthSecret, isTrue);
      expect(registeredBody?['eventTypes'], 'ticket.approval,breakglass.activated');
      expect(registeredBody?['authSecret'], 'sec_hmac_2027');

      final list = await pushSvc.listSubscriptions();
      expect(list.length, 1);
      expect(list.first.eventTypes, ['ticket.approval', 'breakglass.activated']);

      final ping = await pushSvc.sendTestWakePing(
        subscriptionId: 51,
        deepLink: 'pacer://ticket/9012',
      );
      expect(ping.success, isTrue);
      expect(ping.statusCode, 200);
      expect(testBody?['subscriptionId'], 51);
      expect(
        calls,
        [
          'POST /api/v1/nextgen-gov/mobile-push/register',
          'GET /api/v1/nextgen-gov/mobile-push/list',
          'POST /api/v1/nextgen-gov/mobile-push/test',
        ],
      );
    });

    test('parses lock-screen wake deep-links and push payloads cleanly into target routes', () {
      final ticketTarget = OfflinePushGatewayService.parseWakeDeepLink(
        'pacer://ticket/9012',
      );
      expect(ticketTarget.destination, PushWakeDestination.ticketDetail);
      expect(ticketTarget.ticketId, 9012);
      expect(ticketTarget.eventType, 'ticket.approval');

      final httpsTicket = OfflinePushGatewayService.parseWakeDeepLink(
        'https://fwpt.cn/pacer/tickets/8801',
      );
      expect(httpsTicket.destination, PushWakeDestination.ticketDetail);
      expect(httpsTicket.ticketId, 8801);

      final breakGlassTarget = OfflinePushGatewayService.parseWakeDeepLink(
        'pacer://break-glass/42',
      );
      expect(breakGlassTarget.destination, PushWakeDestination.breakGlass);
      expect(breakGlassTarget.breakGlassRecordId, 42);

      final cdcTarget = OfflinePushGatewayService.parseWakeDeepLink(
        'pacer://governance/cdc',
      );
      expect(cdcTarget.destination, PushWakeDestination.governanceGuard);
      expect(cdcTarget.governanceTabIndex, 3);

      final driftTarget = OfflinePushGatewayService.parsePushPayload({
        'eventType': 'schema.drift',
        'title': '检测到未授权结构漂移',
      });
      expect(driftTarget.destination, PushWakeDestination.governanceGuard);
      expect(driftTarget.governanceTabIndex, 2);

      final svc = OfflinePushGatewayService.detached();
      final emitted = <PushWakeRouteTarget>[];
      final sub = svc.wakeRoutes.listen(emitted.add);
      svc.handleIncomingPushPayload({
        'event': 'ticket.approval',
        'ticketId': 7711,
        'title': '高危 DDL 待审批',
      });
      expect(svc.pendingWakeRoute?.ticketId, 7711);
      final consumed = svc.consumePendingWakeRoute();
      expect(consumed?.ticketId, 7711);
      expect(svc.pendingWakeRoute, isNull);
      sub.cancel();
      svc.dispose();
    });

    test('rejects invalid push endpoint URLs or empty event lists before calling backend', () async {
      final svc = OfflinePushGatewayService.detached();
      await expectLater(
        svc.registerSubscription(endpointUrl: 'ftp://invalid.example'),
        throwsA(isA<ApiException>()),
      );
      await expectLater(
        svc.registerSubscription(
          endpointUrl: 'https://push.example/hook',
          eventTypes: const [],
        ),
        throwsA(isA<ApiException>()),
      );
    });
  });

  group('3. V16 Column Blast Radius, SQL Quality Assertions & DB Param Drift Models/APIs', () {
    test('parses ColumnBlastRadiusResult, SqlQualitySuiteRunResult, DbParamBaselineSnapshotItem, and DbParamCompareResult', () {
      expect(sampleBlastRadius.isHighRisk, isTrue);
      expect(sampleBlastRadius.droppedColumns, contains('orders.legacy_mobile'));
      expect(sampleBlastRadius.modifiedColumns, contains('orders.amount'));
      expect(sampleBlastRadius.impactedObjects.first.inheritedMaskLevel, 'L3');
      expect(sampleBlastRadius.impactedObjects.first.targetTypeLabel, '视图');

      final suite = SqlQualitySuiteRunResult.fromJson({
        'suiteName': '订单账务不变量套件',
        'totalAssertions': 2,
        'passedCount': 1,
        'failedCount': 1,
        'blockerFailedCount': 1,
        'blockerPassed': false,
        'gateDecision': 'BLOCK',
        'results': [
          {
            'id': 701,
            'suiteName': '订单账务不变量套件',
            'assertionType': 'ZERO_ROWS',
            'severity': 'BLOCKER',
            'status': 'PASSED',
            'detail': '0 rows',
          },
          {
            'id': 702,
            'suiteName': '订单账务不变量套件',
            'assertionType': 'NON_NEGATIVE',
            'severity': 'BLOCKER',
            'status': 'FAILED',
            'detail': 'negative value',
          },
        ],
      });
      expect(suite.blocked, isTrue);
      expect(suite.allPassed, isFalse);
      expect(suite.blockerFailedCount, 1);
      expect(suite.results.last.isBlockerFailed, isTrue);

      final snap = DbParamBaselineSnapshotItem.fromJson({
        'snapshot': {
          'id': 15,
          'instanceId': 201,
          'dbType': 'mysql',
          'snapshotLabel': 'PROD-基线-20270102',
          'variableCount': 412,
          'complianceScore': 70,
          'violations': [
            {
              'ruleCode': 'CIS_LOCAL_INFILE',
              'category': 'SECURITY',
              'severity': 'HIGH',
              'paramName': 'local_infile',
              'actualValue': 'ON',
              'recommendedValue': 'OFF',
              'advice': '关闭 local_infile',
            },
          ],
        },
      });
      expect(snap.id, 15);
      expect(snap.variableCount, 412);
      expect(snap.violationCount, 1);
      expect(snap.highSeverityViolationCount, 1);
      expect(snap.isCompliant, isFalse);
      expect(snap.violations.first.paramName, 'local_infile');

      final cmp = DbParamCompareResult.fromJson({
        'leftMeta': {'label': 'PROD-基线'},
        'rightMeta': {'label': 'STAGE-当前'},
        'totalParams': 412,
        'diffCount': 2,
        'diffs': [
          {
            'paramName': 'sync_binlog',
            'category': 'DURABILITY_REPLICATION',
            'leftValue': '1',
            'rightValue': '0',
            'severity': 'HIGH',
            'securitySensitive': true,
          },
        ],
      });
      expect(cmp.leftLabel, 'PROD-基线');
      expect(cmp.rightLabel, 'STAGE-当前');
      expect(cmp.totalCompared, 412);
      expect(cmp.diffCount, 2);
      expect(cmp.highRiskDiffCount, 1);
    });

    test('ApiService calls exact /api/v1/nextgen-gov/* routes for blast radius, quality assertions, and db-params', () async {
      final hitPaths = <String>[];
      ApiService().configureForTest(
        httpClient: _RoutingHttpClient((req) async {
          hitPaths.add('${req.method} ${req.url.path}');
          switch (req.url.path) {
            case '/api/v1/nextgen-gov/lineage/impact-radius':
              return http.StreamedResponse(
                Stream.value(utf8.encode(jsonEncode({
                  'code': '00000',
                  'data': sampleBlastRadius.toJson(),
                }))),
                200,
              );
            case '/api/v1/nextgen-gov/quality-assertions':
              return http.StreamedResponse(
                Stream.value(utf8.encode(jsonEncode({
                  'code': '00000',
                  'data': sampleAssertions.map((e) => e.toJson()).toList(),
                }))),
                200,
              );
            case '/api/v1/nextgen-gov/quality-assertions/run-suite':
              return http.StreamedResponse(
                Stream.value(utf8.encode(jsonEncode({
                  'code': '00000',
                  'data': {
                    'suiteName': '订单账务不变量套件',
                    'totalAssertions': 2,
                    'passedCount': 2,
                    'failedCount': 0,
                    'blockerFailedCount': 0,
                    'blockerPassed': true,
                  },
                }))),
                200,
              );
            case '/api/v1/nextgen-gov/db-params/snapshots':
              return http.StreamedResponse(
                Stream.value(utf8.encode(jsonEncode({
                  'code': '00000',
                  'data': [
                    {
                      'id': 1,
                      'instanceId': 201,
                      'dbType': 'mysql',
                      'snapshotLabel': 'snap-1',
                      'variableCount': 320,
                      'violations': [],
                    },
                  ],
                }))),
                200,
              );
            case '/api/v1/nextgen-gov/db-params/capture':
              return http.StreamedResponse(
                Stream.value(utf8.encode(jsonEncode({
                  'code': '00000',
                  'data': {
                    'snapshot': {
                      'id': 2,
                      'instanceId': 201,
                      'dbType': 'mysql',
                      'snapshotLabel': 'snap-2',
                      'variableCount': 325,
                      'violations': [],
                    },
                  },
                }))),
                200,
              );
            case '/api/v1/nextgen-gov/db-params/compare':
              return http.StreamedResponse(
                Stream.value(utf8.encode(jsonEncode({
                  'code': '00000',
                  'data': {
                    'leftMeta': {'label': 'snap-1'},
                    'rightMeta': {'label': 'snap-2'},
                    'totalParams': 325,
                    'diffCount': 1,
                    'diffs': [
                      {
                        'paramName': 'max_connections',
                        'leftValue': '1000',
                        'rightValue': '2000',
                      },
                    ],
                  },
                }))),
                200,
              );
            default:
              return http.StreamedResponse(const Stream.empty(), 404);
          }
        }),
      );

      final blast = await ApiService().analyzeColumnBlastRadius(
        instanceId: 201,
        dbName: 'shop_db',
        sql: 'ALTER TABLE orders DROP COLUMN legacy_mobile;',
      );
      expect(blast.isHighRisk, isTrue);

      final qaList = await ApiService().fetchSqlQualityAssertions(instanceId: 201);
      expect(qaList.length, 2);

      final suiteRes = await ApiService().runSqlQualityAssertionSuite(instanceId: 201);
      expect(suiteRes.allPassed, isTrue);

      final snaps = await ApiService().fetchDbParamSnapshots(instanceId: 201);
      expect(snaps.length, 1);

      final captured = await ApiService().captureDbParamSnapshot(instanceId: 201);
      expect(captured.id, 2);

      final cmp = await ApiService().compareDbParamSnapshots(
        leftSnapshotId: 1,
        rightSnapshotId: 2,
      );
      expect(cmp.diffCount, 1);

      expect(
        hitPaths,
        [
          'POST /api/v1/nextgen-gov/lineage/impact-radius',
          'GET /api/v1/nextgen-gov/quality-assertions',
          'POST /api/v1/nextgen-gov/quality-assertions/run-suite',
          'GET /api/v1/nextgen-gov/db-params/snapshots',
          'POST /api/v1/nextgen-gov/db-params/capture',
          'POST /api/v1/nextgen-gov/db-params/compare',
        ],
      );
    });
  });

  group('4. Widget Rendering in Light & Dark Themes', () {
    testWidgets('TicketListScreen lets user opt into encrypted offline snapshot when network is unreachable',
        (WidgetTester tester) async {
      final validToken = _makeJwtWithExp(
        DateTime.now().add(const Duration(hours: 3)).millisecondsSinceEpoch ~/ 1000,
      );
      AuthService().setCurrentUserForTest(
        UserProfile(
          username: 'dba_alice',
          nickname: '爱丽丝',
          role: 'DBA',
          phone: '',
          email: 'alice@fwpt.cn',
          dataScope: 'PROD',
          token: validToken,
          isDemo: false,
        ),
      );
      await EncryptedOfflineCacheService().saveTicketList(
        username: 'dba_alice',
        sessionToken: validToken,
        tickets: [sampleTicket],
      );
      ApiService().configureForTest(
        httpClient: _UnreachableHttpClient(),
        requestTimeout: const Duration(milliseconds: 150),
      );

      await tester.pumpWidget(
        MaterialApp(
          theme: PacerTheme.lightTheme,
          home: const TicketListScreen(),
        ),
      );
      await tester.pumpAndSettle();

      expect(find.byKey(const Key('ticket_list_error_banner')), findsOneWidget);
      expect(
        find.byKey(const Key('ticket_list_view_offline_cache_btn')),
        findsOneWidget,
      );

      await tester.tap(find.byKey(const Key('ticket_list_view_offline_cache_btn')));
      await tester.pumpAndSettle();

      expect(
        find.byKey(const Key('offline_readonly_snapshot_banner')),
        findsOneWidget,
      );
      expect(find.text('离线缓存只读快照（联网后可提交审批）'), findsOneWidget);
      expect(find.text('TK-2027-9012'), findsOneWidget);
    });

    testWidgets('TicketDetailScreen renders offline read-only snapshot with all approval write buttons disabled (Light Theme)',
        (WidgetTester tester) async {
      tester.view.physicalSize = const Size(900, 1400);
      tester.view.devicePixelRatio = 1.0;
      addTearDown(tester.view.resetPhysicalSize);
      addTearDown(tester.view.resetDevicePixelRatio);

      final offlineSnapshot = OfflineTicketDetailSnapshot(
        ticketId: sampleTicket.id,
        detail: sampleDetail,
        comments: sampleComments,
        blastRadius: sampleBlastRadius,
        qualityAssertions: sampleAssertions,
        savedAt: DateTime(2027, 1, 2, 11, 0),
        expiresAt: DateTime(2027, 1, 3, 11, 0),
        ownerUsername: 'dba_alice',
      );

      await tester.pumpWidget(
        MaterialApp(
          theme: PacerTheme.lightTheme,
          home: TicketDetailScreen(
            ticket: sampleTicket,
            initialOfflineSnapshot: offlineSnapshot,
          ),
        ),
      );
      await tester.pumpAndSettle();

      expect(find.byKey(const Key('ticket_detail_offline_banner')), findsOneWidget);
      expect(find.text('离线缓存只读快照（联网后可提交审批）'), findsOneWidget);
      expect(find.byKey(const Key('ticket_blast_radius_card')), findsOneWidget);
      expect(find.byKey(const Key('ticket_quality_assertions_card')), findsOneWidget);
      expect(find.text('v_order_customer_summary'), findsOneWidget);

      // All write buttons MUST be disabled in offline read-only mode
      final approveBtn = tester.widget<ButtonStyleButton>(
        find.byKey(const Key('ticket_detail_approve_btn')),
      );
      final rejectBtn = tester.widget<ButtonStyleButton>(
        find.byKey(const Key('ticket_detail_reject_btn')),
      );
      final urgeBtn = tester.widget<ButtonStyleButton>(
        find.byKey(const Key('ticket_detail_urge_btn')),
      );
      expect(approveBtn.onPressed, isNull);
      expect(rejectBtn.onPressed, isNull);
      expect(urgeBtn.onPressed, isNull);
    });

    testWidgets('TicketDetailScreen offers offline opt-in on fetch error and disables executeNow while offline (Dark Theme)',
        (WidgetTester tester) async {
      tester.view.physicalSize = const Size(900, 1400);
      tester.view.devicePixelRatio = 1.0;
      addTearDown(tester.view.resetPhysicalSize);
      addTearDown(tester.view.resetDevicePixelRatio);

      final waitingTicket = const SqlTicket(
        id: 9015,
        instanceId: 201,
        ticketNo: 'TK-2027-9015',
        title: '夜间窗口定时索引优化',
        instanceName: 'prod-core-orders',
        dbName: 'shop_db',
        changeType: 'DDL',
        status: TicketStatus.waitingExecution,
        riskLevel: RiskLevel.medium,
        riskScore: 55,
        submitter: '研发-陈工',
        submitTime: '2027-01-02 10:30',
        scheduledTime: '2027-01-02 23:30:00',
        sqlPreview: 'CREATE INDEX idx_orders_uid ON orders(user_id);',
      );
      final waitingDetail = SqlTicketDetail(
        ticket: waitingTicket,
        fullSql: 'CREATE INDEX idx_orders_uid ON orders(user_id);',
        astRiskRules: const ['定时低峰窗口执行'],
        dbaSuggestions: const ['已核对索引基数'],
        timeline: const [],
      );

      final validToken = _makeJwtWithExp(
        DateTime.now().add(const Duration(hours: 3)).millisecondsSinceEpoch ~/ 1000,
      );
      AuthService().setCurrentUserForTest(
        UserProfile(
          username: 'dba_alice',
          nickname: '爱丽丝',
          role: 'DBA',
          phone: '',
          email: 'alice@fwpt.cn',
          dataScope: 'PROD',
          token: validToken,
          isDemo: false,
        ),
      );
      await EncryptedOfflineCacheService().saveTicketDetail(
        username: 'dba_alice',
        sessionToken: validToken,
        detail: waitingDetail,
        blastRadius: sampleBlastRadius,
      );

      await tester.pumpWidget(
        MaterialApp(
          theme: PacerTheme.darkTheme,
          home: TicketDetailScreen(
            ticket: waitingTicket,
            detailLoader: (_) async => throw const ApiException(
              code: 'NETWORK_UNREACHABLE',
              message: '离线网络不可达',
            ),
          ),
        ),
      );
      await tester.pumpAndSettle();

      expect(
        find.byKey(const Key('ticket_detail_view_offline_cache_btn')),
        findsOneWidget,
      );
      await tester.tap(
        find.byKey(const Key('ticket_detail_view_offline_cache_btn')),
      );
      await tester.pumpAndSettle();

      expect(find.byKey(const Key('ticket_detail_offline_banner')), findsOneWidget);
      final execBtn = tester.widget<ButtonStyleButton>(
        find.byKey(const Key('ticket_detail_execute_now_btn')),
      );
      expect(execBtn.onPressed, isNull);
    });

    testWidgets('TicketDetailScreen renders Column Blast Radius & runs SQL Quality Assertion Suite in Dark Theme',
        (WidgetTester tester) async {
      tester.view.physicalSize = const Size(900, 1500);
      tester.view.devicePixelRatio = 1.0;
      addTearDown(tester.view.resetPhysicalSize);
      addTearDown(tester.view.resetDevicePixelRatio);

      int suiteRuns = 0;

      await tester.pumpWidget(
        MaterialApp(
          theme: PacerTheme.darkTheme,
          home: TicketDetailScreen(
            ticket: sampleTicket,
            detailLoader: (_) async => sampleDetail,
            commentsLoader: (_) async => sampleComments,
            blastRadiusAnalyzer: ({
              required int instanceId,
              required String dbName,
              required String sql,
            }) async =>
                sampleBlastRadius,
            qualityAssertionsLoader: ({int? instanceId, String? dbName}) async =>
                sampleAssertions,
            qualitySuiteRunner: ({
              required int instanceId,
              String? dbName,
              int? ticketId,
            }) async {
              suiteRuns++;
              return SqlQualitySuiteRunResult(
                suiteName: '订单账务不变量套件',
                totalCount: 2,
                passedCount: 1,
                failedCount: 1,
                blockerFailedCount: 1,
                allPassed: false,
                blocked: true,
                results: sampleAssertions,
              );
            },
          ),
        ),
      );
      await tester.pumpAndSettle();

      expect(find.byKey(const Key('ticket_blast_radius_card')), findsOneWidget);
      expect(find.text('极高危扩散'), findsOneWidget);
      expect(find.text('脱敏 L3'), findsOneWidget);
      expect(find.byKey(const Key('ticket_quality_assertions_card')), findsOneWidget);

      await tester.ensureVisible(
        find.byKey(const Key('ticket_quality_run_suite_btn')),
      );
      await tester.pumpAndSettle();
      await tester.tap(find.byKey(const Key('ticket_quality_run_suite_btn')));
      await tester.pumpAndSettle();

      expect(suiteRuns, 1);
      expect(find.textContaining('阻断级失败'), findsWidgets);
    });

    testWidgets('GovernanceGuardScreen Tab 3 renders DB Kernel Parameter Drift capture & compare in Dark Theme',
        (WidgetTester tester) async {
      tester.view.physicalSize = const Size(900, 1500);
      tester.view.devicePixelRatio = 1.0;
      addTearDown(tester.view.resetPhysicalSize);
      addTearDown(tester.view.resetDevicePixelRatio);

      int captureCalls = 0;
      int compareCalls = 0;

      await tester.pumpWidget(
        MaterialApp(
          theme: PacerTheme.darkTheme,
          home: GovernanceGuardScreen(
            initialTabIndex: 2,
            initialInstanceId: 201,
            instancesLoader: () async => sampleInstances,
            databasesLoader: (_) async => const ['shop_db'],
            tablesLoader: (_, __) async => const ['orders'],
            queryAccessLoader: () async => const [],
            dataExportLoader: () async => const [],
            inspectionReportsLoader: ({instanceId}) async => const [],
            driftRecordsLoader: ({limit = 30}) async => const [],
            dbParamSnapshotsLoader: ({instanceId}) async => [
              DbParamBaselineSnapshotItem.fromJson({
                'id': 31,
                'instanceId': 201,
                'dbType': 'mysql',
                'snapshotLabel': '基线快照-A',
                'variableCount': 410,
                'violations': [
                  {
                    'paramName': 'local_infile',
                    'actualValue': 'ON',
                    'recommendedValue': 'OFF',
                    'severity': 'HIGH',
                  },
                ],
              }),
            ],
            dbParamSnapshotCapturer: ({
              required int instanceId,
              String? snapshotLabel,
            }) async {
              captureCalls++;
              return DbParamBaselineSnapshotItem.fromJson({
                'id': 32,
                'instanceId': instanceId,
                'dbType': 'mysql',
                'snapshotLabel': '实时快照-B',
                'variableCount': 412,
                'violations': [],
              });
            },
            dbParamComparer: ({
              int? leftSnapshotId,
              int? rightSnapshotId,
              int? leftInstanceId,
              int? rightInstanceId,
            }) async {
              compareCalls++;
              return DbParamCompareResult.fromJson({
                'leftMeta': {'label': '基线快照-A'},
                'rightMeta': {'label': '实时快照-B'},
                'totalParams': 412,
                'diffCount': 1,
                'diffs': [
                  {
                    'paramName': 'local_infile',
                    'leftValue': 'ON',
                    'rightValue': 'OFF',
                    'severity': 'HIGH',
                  },
                ],
              });
            },
          ),
        ),
      );
      await tester.pumpAndSettle();

      await tester.scrollUntilVisible(
        find.byKey(const Key('gov_param_drift_section')),
        200,
        scrollable: find.byType(Scrollable).first,
      );
      expect(find.byKey(const Key('gov_param_snapshot_31')), findsOneWidget);

      await tester.ensureVisible(find.byKey(const Key('gov_param_capture_btn')));
      await tester.tap(find.byKey(const Key('gov_param_capture_btn')));
      await tester.pumpAndSettle();
      expect(captureCalls, 1);
      expect(find.byKey(const Key('gov_param_snapshot_32')), findsOneWidget);

      await tester.ensureVisible(find.byKey(const Key('gov_param_compare_btn')));
      await tester.tap(find.byKey(const Key('gov_param_compare_btn')));
      await tester.pumpAndSettle();
      expect(compareCalls, 1);
      expect(find.byKey(const Key('gov_param_compare_result_card')), findsOneWidget);
    });

    testWidgets('GovernanceGuardScreen Tab 4 configures Lock-Screen Offline Push Gateway in Light Theme',
        (WidgetTester tester) async {
      tester.view.physicalSize = const Size(900, 1500);
      tester.view.devicePixelRatio = 1.0;
      addTearDown(tester.view.resetPhysicalSize);
      addTearDown(tester.view.resetDevicePixelRatio);

      String? registeredEndpoint;
      int testWakeCount = 0;

      final mockPushService = OfflinePushGatewayService.detached(
        listHandler: () async => const [],
        registerHandler: ({
          required String deviceId,
          required String platform,
          required String pushChannel,
          required String endpointUrl,
          String? authSecret,
          required List<String> eventTypes,
          bool enabled = true,
        }) async {
          registeredEndpoint = endpointUrl;
          return MobilePushSubscriptionItem(
            id: 90,
            deviceId: deviceId,
            platform: platform,
            pushChannel: pushChannel,
            endpointUrl: endpointUrl,
            eventTypes: eventTypes,
          );
        },
        testHandler: ({
          String? deviceId,
          int? subscriptionId,
          String? title,
          String? deepLink,
        }) async {
          testWakeCount++;
          return const MobilePushTestResult(
            success: true,
            statusCode: 200,
            message: '锁屏测试唤醒送达成功',
          );
        },
      );

      await tester.pumpWidget(
        MaterialApp(
          theme: PacerTheme.lightTheme,
          home: GovernanceGuardScreen(
            initialTabIndex: 3,
            initialInstanceId: 201,
            instancesLoader: () async => sampleInstances,
            databasesLoader: (_) async => const ['shop_db'],
            tablesLoader: (_, __) async => const ['orders'],
            queryAccessLoader: () async => const [],
            dataExportLoader: () async => const [],
            inspectionReportsLoader: ({instanceId}) async => const [],
            driftRecordsLoader: ({limit = 30}) async => const [],
            cdcPipelinesLoader: ({instanceId}) async => const [],
            opsActionCardsLoader: () async => const [],
            pushGatewayService: mockPushService,
          ),
        ),
      );
      await tester.pumpAndSettle();

      await tester.scrollUntilVisible(
        find.byKey(const Key('gov_offline_push_section')),
        250,
        scrollable: find.byType(Scrollable).first,
      );
      await tester.scrollUntilVisible(
        find.byKey(const Key('gov_push_test_btn')),
        200,
        scrollable: find.byType(Scrollable).first,
      );

      await tester.enterText(
        find.byKey(const Key('gov_push_endpoint_field')),
        'https://push.corp.example/hook',
      );
      await tester.tap(find.byKey(const Key('gov_push_register_btn')));
      await tester.pumpAndSettle();
      expect(registeredEndpoint, 'https://push.corp.example/hook');

      await tester.tap(find.byKey(const Key('gov_push_test_btn')));
      await tester.pumpAndSettle();
      expect(testWakeCount, 1);
      expect(find.text('锁屏测试唤醒送达成功'), findsWidgets);

      mockPushService.dispose();
    });

    testWidgets('ProfileScreen displays Offline Push & Encrypted Offline Cache actions and wipes cache in Light & Dark themes',
        (WidgetTester tester) async {
      await EncryptedOfflineCacheService().saveTicketList(
        username: 'dba_alice',
        sessionToken: 'tok_profile_clear_test',
        tickets: [sampleTicket],
      );
      expect((await EncryptedOfflineCacheService().getStats()).entryCount, 1);

      for (final theme in [PacerTheme.lightTheme, PacerTheme.darkTheme]) {
        await tester.pumpWidget(
          MaterialApp(
            theme: theme,
            home: const ProfileScreen(),
          ),
        );
        await tester.pumpAndSettle();

        await tester.scrollUntilVisible(
          find.byKey(const Key('profile_offline_push_tile')),
          200,
        );
        expect(find.byKey(const Key('profile_offline_push_tile')), findsOneWidget);
        expect(
          find.byKey(const Key('profile_clear_encrypted_cache_tile')),
          findsOneWidget,
        );
      }

      // Open Offline Push Settings bottom sheet to verify Material-wrapped SwitchListTiles render cleanly
      await tester.tap(find.byKey(const Key('profile_offline_push_tile')));
      await tester.pumpAndSettle();
      expect(find.byKey(const Key('profile_push_endpoint_field')), findsOneWidget);
      await tester.tap(find.byIcon(Icons.close));
      await tester.pumpAndSettle();

      // Tap Clear Encrypted Offline Cache -> purges stored snapshots
      await tester.tap(
        find.byKey(const Key('profile_clear_encrypted_cache_tile')),
      );
      await tester.pumpAndSettle();
      expect((await EncryptedOfflineCacheService().getStats()).entryCount, 0);
    });
  });

  group('5. 17-Locale Key Parity & Zero Forbidden Tech-Stack Copy', () {
    const all17Locales = [
      'ar', 'de', 'en', 'es', 'fr', 'hi', 'id', 'it', 'ja',
      'ko', 'nl', 'pt', 'ru', 'tr', 'vi', 'zh-CN', 'zh-TW',
    ];

    const v01027Keys = [
      'offlineReadOnlyBanner',
      'offlineViewCachedSnapshot',
      'offlineReadOnlyHint',
      'offlineApprovalDisabled',
      'offlineCacheSectionTitle',
      'offlineCacheClearTitle',
      'offlineCacheClearSubtitle',
      'offlineCacheClearedToast',
      'offlinePushTitle',
      'offlinePushSubtitle',
      'offlinePushDeviceId',
      'offlinePushEndpointLabel',
      'offlinePushSecretLabel',
      'offlinePushChannelLabel',
      'offlinePushEventsLabel',
      'offlinePushRegisterAction',
      'offlinePushTestAction',
      'offlinePushRegisteredToast',
      'offlinePushTestSuccess',
      'blastRadiusTitle',
      'blastRadiusRunAction',
      'blastRadiusNoImpact',
      'blastRadiusImpactedCount',
      'qualityAssertionsTitle',
      'qualityAssertionsRunAction',
      'qualityAssertionsEmpty',
      'qualityAssertionsBlockerBadge',
      'paramDriftSectionTitle',
      'paramDriftCaptureAction',
      'paramDriftCompareAction',
      'paramDriftEmpty',
      'paramDriftViolationsBadge',
      'paramDriftCompliantBadge',
    ];

    test('all 17 locale JSON bundles share 100% identical keys including all v0.10.27 keys and zero forbidden copy', () {
      final forbiddenRe = RegExp(
        r'\b(Flutter|Tauri|Electron|Spring\s*Boot|Vue\s*3|React\s*1[89]|ArkTS|ArkWeb|WebCrypto|WebAssembly|SQLCipher|BLAKE3|Chromium|github\.com/wmsir|GitHub\s*Actions|GitHub\s*Releases?)\b',
        caseSensitive: false,
      );

      final enMap = jsonDecode(File('assets/i18n/en.json').readAsStringSync())
          as Map<String, dynamic>;
      final enKeys = enMap.keys.toSet();
      for (final k in v01027Keys) {
        expect(enKeys.contains(k), isTrue, reason: 'Missing key $k in en.json');
      }

      for (final code in all17Locales) {
        final f = File('assets/i18n/$code.json');
        expect(f.existsSync(), isTrue, reason: 'Missing $code.json');
        final map = jsonDecode(f.readAsStringSync()) as Map<String, dynamic>;
        expect(map.keys.toSet(), enKeys, reason: 'Key mismatch in $code.json');
        for (final entry in map.entries) {
          final val = entry.value.toString();
          expect(val.trim().isNotEmpty, isTrue, reason: 'Empty ${entry.key} in $code.json');
          expect(
            forbiddenRe.hasMatch(val),
            isFalse,
            reason: 'Forbidden tech-stack term in $code.json:${entry.key} -> $val',
          );
        }
      }
    });
  });
}
