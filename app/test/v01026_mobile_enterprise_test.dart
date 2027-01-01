import 'dart:async';
import 'dart:convert';
import 'dart:io';
import 'package:flutter/material.dart';
import 'package:flutter/services.dart';
import 'package:flutter_test/flutter_test.dart';
import 'package:http/http.dart' as http;
import 'package:pacer_app/models/db_instance_model.dart';
import 'package:pacer_app/screens/dashboard_screen.dart';
import 'package:pacer_app/screens/governance_guard_screen.dart';
import 'package:pacer_app/screens/home_navigation.dart';
import 'package:pacer_app/screens/login_screen.dart';
import 'package:pacer_app/services/api_service.dart';
import 'package:pacer_app/services/auth_service.dart';
import 'package:pacer_app/services/biometric_passkey_service.dart';
import 'package:pacer_app/services/cluster_service.dart';
import 'package:pacer_app/services/realtime_sse_service.dart';
import 'package:pacer_app/services/ticket_service.dart';
import 'package:pacer_app/theme/pacer_theme.dart';
import 'package:pacer_app/widgets/step_up_mfa_dialog.dart';

class _FailingHttpClient extends http.BaseClient {
  int callCount = 0;

  @override
  Future<http.StreamedResponse> send(http.BaseRequest request) async {
    callCount++;
    throw const SocketException('Simulated production gateway unreachable');
  }
}

class _RoutingSseClient extends http.BaseClient {
  final Future<http.StreamedResponse> Function(http.BaseRequest request) handler;

  _RoutingSseClient(this.handler);

  @override
  Future<http.StreamedResponse> send(http.BaseRequest request) => handler(request);
}

void main() {
  TestWidgetsFlutterBinding.ensureInitialized();

  tearDown(() async {
    ApiService().resetTestOverrides();
    ApiService().exitSandboxDemoMode();
    ApiService().setAuthToken(null);
    TicketService().clear();
    ClusterService().clear();
    RealtimeSseService().disconnect();
    TestDefaultBinaryMessengerBinding.instance.defaultBinaryMessenger
        .setMockMethodCallHandler(BiometricPasskeyService.defaultChannel, null);
  });

  group('1. No silent production mock fallback & explicit sandbox isolation', () {
    test('probeAllGateways never silently enables sandbox/mock mode when all gateways fail', () async {
      final failing = _FailingHttpClient();
      ApiService().configureForTest(
        httpClient: failing,
        requestTimeout: const Duration(milliseconds: 300),
      );
      ApiService().exitSandboxDemoMode();

      final results = await ApiService().probeAllGateways();
      expect(results, isNotEmpty);
      expect(results.every((r) => !r.isAvailable), isTrue);
      expect(ApiService().isSandboxDemoMode, isFalse);
      expect(failing.callCount, greaterThan(0));
    });

    test('TicketService and ClusterService surface real errors on network failure without MockDataService fallback', () async {
      final failing = _FailingHttpClient();
      ApiService().configureForTest(
        httpClient: failing,
        requestTimeout: const Duration(milliseconds: 300),
      );
      ApiService().exitSandboxDemoMode();

      await TicketService().fetchTickets(forceRefresh: true);
      expect(TicketService().tickets, isEmpty);
      expect(TicketService().errorMessage, isNotNull);
      expect(TicketService().errorMessage, contains('获取生产工单列表失败'));
      expect(ApiService().isSandboxDemoMode, isFalse);

      await expectLater(
        TicketService().getTicketDetail(1089),
        throwsA(isA<ApiException>()),
      );

      final approved = await TicketService().approveTicket(
        ticketId: 1089,
        executionMode: 'IMMEDIATE',
      );
      expect(approved, isFalse);
      expect(TicketService().errorMessage, isNotNull);

      await ClusterService().fetchInstances(forceRefresh: true);
      expect(ClusterService().instances, isEmpty);
      expect(ClusterService().errorMessage, isNotNull);
      expect(ClusterService().errorMessage, contains('无法获取生产数据库实例列表'));
    });

    test('enterSandboxDemoMode is blocked in airGappedMode and strictly isolated when explicitly entered', () async {
      expect(ApiService().enterSandboxDemoMode(airGappedOverride: true), isFalse);
      expect(ApiService().isSandboxDemoMode, isFalse);

      expect(ApiService().enterSandboxDemoMode(airGappedOverride: false), isTrue);
      expect(ApiService().isSandboxDemoMode, isTrue);

      await expectLater(
        ApiService().get('/api/v1/ticket/list'),
        throwsA(
          predicate<Object>(
            (e) => e is ApiException && e.code == 'SANDBOX_DEMO_MODE',
          ),
        ),
      );

      await TicketService().fetchTickets(forceRefresh: true);
      expect(TicketService().tickets, isNotEmpty);

      ApiService().exitSandboxDemoMode();
      expect(ApiService().isSandboxDemoMode, isFalse);
    });

    testWidgets('LoginScreen disables explicit sandbox button when airGappedMode is active',
        (WidgetTester tester) async {
      await tester.pumpWidget(
        MaterialApp(
          theme: PacerTheme.lightTheme,
          home: const LoginScreen(airGappedOverride: true),
        ),
      );
      await tester.pumpAndSettle();

      final btnFinder = find.byKey(const Key('login_enter_sandbox_btn'));
      expect(btnFinder, findsOneWidget);
      final button = tester.widget<ButtonStyleButton>(btnFinder);
      expect(button.onPressed, isNull);
      expect(find.byKey(const Key('login_sandbox_airgapped_hint')), findsOneWidget);

      await tester.pumpWidget(
        MaterialApp(
          theme: PacerTheme.lightTheme,
          home: const LoginScreen(airGappedOverride: false),
        ),
      );
      await tester.pumpAndSettle();

      final enabledBtn = tester.widget<ButtonStyleButton>(btnFinder);
      expect(enabledBtn.onPressed, isNotNull);
      expect(find.text('进入本地演示沙箱'), findsOneWidget);
    });

    testWidgets('HomeNavigation displays prominent non-dismissible amber sandbox banner only in sandbox mode',
        (WidgetTester tester) async {
      await AuthService().enterSandboxDemoMode(airGappedOverride: false);

      await tester.pumpWidget(
        MaterialApp(
          theme: PacerTheme.lightTheme,
          home: const HomeNavigation(),
        ),
      );
      await tester.pumpAndSettle();

      expect(find.byKey(const Key('sandbox_demo_banner')), findsOneWidget);
      expect(find.text('演示沙箱模式（非生产真实数据）'), findsOneWidget);
      expect(find.byKey(const Key('sandbox_exit_btn')), findsOneWidget);

      // Exit sandbox mode via API notifier -> banner disappears
      ApiService().exitSandboxDemoMode();
      await tester.pump();
      expect(find.byKey(const Key('sandbox_demo_banner')), findsNothing);
    });
  });

  group('2. Realtime SSE Push Stream Client', () {
    test('SseEventParser parses split chunks, multiline data, ids, comments, and all 4 canonical event types', () {
      final parser = SseEventParser();
      final events = <RealtimePushEvent>[];

      events.addAll(parser.addChunk(': keep-alive\r\nretry: 2500\r\nid: 101\r\nevent: ticket.app'));
      expect(events, isEmpty);
      expect(parser.retryMs, 2500);

      events.addAll(parser.addChunk('roval\r\ndata: {"ticketNo":"TK-9001",\r\ndata: "title":"待审批 DDL 变更"}\r\n\r\n'));
      expect(events.length, 1);
      expect(events.first.id, '101');
      expect(events.first.event, RealtimePushEvent.typeTicketApproval);
      expect(events.first.isTicketApproval, isTrue);
      expect(events.first.jsonData?['ticketNo'], 'TK-9001');
      expect(events.first.title, '待审批 DDL 变更');

      events.addAll(parser.addChunk(
        'id: 102\nevent: schema.drift\ndata: {"title":"检测到计划外字段新增"}\n\n'
        'id: 103\nevent: cdc.alert\ndata: {"lagMs":8200,"title":"订单同步链路延迟 8.2s"}\n\n'
        'id: 104\nevent: breakglass.activated\ndata: {"incidentNo":"INC-88"}\n\n',
      ));

      expect(events.length, 4);
      expect(events[1].isSchemaDrift, isTrue);
      expect(events[2].isCdcAlert, isTrue);
      expect(events[3].isBreakglassActivated, isTrue);
      expect(parser.lastEventId, '104');
    });

    test('RealtimeSseService streams /api/v1/realtime/stream with Bearer auth, reconnects with Last-Event-ID, and disposes cleanly', () async {
      final seenRequests = <http.BaseRequest>[];
      int attempt = 0;

      final service = RealtimeSseService.detached(
        baseUrlProvider: () => 'https://pacer.internal',
        authTokenProvider: () => 'live_bearer_token_xyz',
        isSandboxProvider: () => false,
        backoffCalculator: (_) => const Duration(milliseconds: 20),
        maxReconnectAttempts: 2,
        clientFactory: () => _RoutingSseClient((req) async {
          seenRequests.add(req);
          attempt++;
          final streamCtrl = StreamController<List<int>>();
          if (attempt == 1) {
            scheduleMicrotask(() {
              streamCtrl.add(utf8.encode(
                'id: ev-1\nevent: ticket.approval\ndata: {"title":"工单 #101 待审"}\n\n',
              ));
              streamCtrl.close(); // triggers reconnect
            });
          } else {
            scheduleMicrotask(() {
              streamCtrl.add(utf8.encode(
                'id: ev-2\nevent: cdc.alert\ndata: {"title":"CDC 延迟超过阈值"}\n\n',
              ));
            });
          }
          return http.StreamedResponse(
            streamCtrl.stream,
            200,
            headers: const {'content-type': 'text/event-stream'},
          );
        }),
      );

      final received = <RealtimePushEvent>[];
      final twoEventsReady = Completer<void>();
      final sub = service.events.listen((evt) {
        received.add(evt);
        if (received.length >= 2 && !twoEventsReady.isCompleted) {
          twoEventsReady.complete();
        }
      });

      await service.connect();
      await twoEventsReady.future.timeout(const Duration(seconds: 3));

      expect(seenRequests.length, greaterThanOrEqualTo(2));
      expect(seenRequests[0].url.path, '/api/v1/realtime/stream');
      expect(seenRequests[0].headers['Authorization'], 'Bearer live_bearer_token_xyz');
      expect(seenRequests[0].headers['Accept'], 'text/event-stream');
      expect(seenRequests[1].headers['Last-Event-ID'], 'ev-1');

      expect(received.length, 2);
      expect(received[0].isTicketApproval, isTrue);
      expect(received[1].isCdcAlert, isTrue);
      expect(service.computeBackoffDelay(1), const Duration(milliseconds: 20));

      await sub.cancel();
      await service.dispose();
    });

    test('RealtimeSseService automatically skips connection in sandbox mode and falls back from 404 to /api/v1/stream/events', () async {
      int sandboxCalls = 0;
      final sandboxSse = RealtimeSseService.detached(
        baseUrlProvider: () => 'https://pacer.internal',
        isSandboxProvider: () => true,
        clientFactory: () => _RoutingSseClient((req) async {
          sandboxCalls++;
          return http.StreamedResponse(const Stream.empty(), 200);
        }),
      );
      await sandboxSse.connect();
      expect(sandboxCalls, 0);
      expect(sandboxSse.connectionState, RealtimeConnectionState.sandboxSkipped);
      await sandboxSse.dispose();

      final paths = <String>[];
      final fallbackSse = RealtimeSseService.detached(
        baseUrlProvider: () => 'https://pacer.internal',
        isSandboxProvider: () => false,
        maxReconnectAttempts: 0,
        clientFactory: () => _RoutingSseClient((req) async {
          paths.add(req.url.path);
          if (req.url.path == '/api/v1/realtime/stream') {
            return http.StreamedResponse(const Stream.empty(), 404);
          }
          final c = StreamController<List<int>>();
          scheduleMicrotask(() {
            c.add(utf8.encode('id: 9\nevent: pending_approvals_changed\ndata: {"title":"待审变更"}\n\n'));
          });
          return http.StreamedResponse(c.stream, 200);
        }),
      );
      final received = <RealtimePushEvent>[];
      final firstReady = Completer<void>();
      final sub = fallbackSse.events.listen((evt) {
        received.add(evt);
        if (!firstReady.isCompleted) {
          firstReady.complete();
        }
      });
      await fallbackSse.connect();
      await firstReady.future.timeout(const Duration(seconds: 3));

      expect(paths, ['/api/v1/realtime/stream', '/api/v1/stream/events']);
      expect(received.length, 1);
      expect(received.first.isTicketApproval, isTrue);

      await sub.cancel();
      await fallbackSse.dispose();
    });

    test('RealtimeSseService computes bounded exponential backoff delays accurately', () async {
      final sse = RealtimeSseService.detached(
        baseUrlProvider: () => 'https://pacer.internal',
        initialBackoff: const Duration(seconds: 1),
        maxBackoff: const Duration(seconds: 10),
        clientFactory: () => _RoutingSseClient(
          (_) async => http.StreamedResponse(const Stream.empty(), 503),
        ),
      );
      expect(sse.computeBackoffDelay(1), const Duration(seconds: 1));
      expect(sse.computeBackoffDelay(2), const Duration(seconds: 2));
      expect(sse.computeBackoffDelay(3), const Duration(seconds: 4));
      expect(sse.computeBackoffDelay(4), const Duration(seconds: 8));
      expect(sse.computeBackoffDelay(5), const Duration(seconds: 10));
      expect(sse.computeBackoffDelay(10), const Duration(seconds: 10));
      await sse.dispose();
    });

    testWidgets('DashboardScreen displays realtime SSE badge in sandbox mode without opening live stream',
        (WidgetTester tester) async {
      ApiService().enterSandboxDemoMode(airGappedOverride: false);
      await tester.pumpWidget(
        MaterialApp(
          theme: PacerTheme.lightTheme,
          home: const DashboardScreen(),
        ),
      );
      await tester.pumpAndSettle();

      expect(find.byKey(const Key('realtime_sse_badge')), findsOneWidget);
      expect(find.text('沙箱离线模式'), findsOneWidget);
    });
  });

  group('3. Biometric & Passkey Step-Up Verification with TOTP Fallback', () {
    test('BiometricPasskeyService invokes cn.fwpt.pacer/biometrics channel and gracefully falls back when unavailable', () async {
      const service = BiometricPasskeyService();

      // Without mock handler -> MissingPluginException -> graceful TOTP fallback
      final capsUnavailable = await service.checkCapabilities();
      expect(capsUnavailable.biometricsAvailable, isFalse);
      expect(capsUnavailable.shouldFallbackToTotp, isTrue);

      await expectLater(
        service.performBiometricStepUp(actionCode: 'DANGEROUS_DDL', targetRef: '5001'),
        throwsA(isA<BiometricFallbackToTotpException>()),
      );

      // Register mock platform channel handler returning biometric verified token
      String? invokedMethod;
      TestDefaultBinaryMessengerBinding.instance.defaultBinaryMessenger
          .setMockMethodCallHandler(BiometricPasskeyService.defaultChannel, (call) async {
        invokedMethod = call.method;
        if (call.method == 'checkCapabilities') {
          return {
            'biometricsAvailable': true,
            'passkeyAvailable': true,
            'biometricType': 'face',
          };
        }
        if (call.method == 'authenticateBiometric') {
          return {
            'authenticated': true,
            'proofToken': 'bio_proof_signed_ok',
          };
        }
        return null;
      });

      final capsAvailable = await service.checkCapabilities();
      expect(capsAvailable.biometricsAvailable, isTrue);
      expect(capsAvailable.passkeyAvailable, isTrue);
      expect(capsAvailable.biometricType, 'face');

      String? capturedProof;
      final verifiedService = BiometricPasskeyService(
        biometricVerifier: ({
          required String actionCode,
          required String targetRef,
          required String biometricProof,
        }) async {
          capturedProof = biometricProof;
          return StepUpVerifyResult(
            stepUpToken: 'stepup_bio_tok_777',
            actionCode: actionCode,
            targetRef: targetRef,
            verifyMethod: 'BIOMETRIC',
          );
        },
      );
      final result = await verifiedService.performBiometricStepUp(
        actionCode: 'KILL_SESSION',
        targetRef: '9088',
      );
      expect(invokedMethod, 'authenticateBiometric');
      expect(capturedProof, 'bio_proof_signed_ok');
      expect(result.stepUpToken, 'stepup_bio_tok_777');
    });

    test('BiometricPasskeyService executes Passkey options -> platform assertion -> verify flow', () async {
      TestDefaultBinaryMessengerBinding.instance.defaultBinaryMessenger
          .setMockMethodCallHandler(BiometricPasskeyService.defaultChannel, (call) async {
        if (call.method == 'getPasskeyAssertion') {
          final args = Map<String, dynamic>.from(call.arguments as Map);
          expect(args['challenge'], 'ch_nonce_abc');
          expect(args['rpId'], 'pacer.fwpt.cn');
          return {
            'credentialId': 'cred_hw_01',
            'clientDataJson': 'eyJ0eXBlIjoid2ViYXV0aG4uZ2V0In0',
            'authenticatorData': 'SZYN5YgOjGh0NBcPZHZgW4_krrmihjLHmVzzuoMdl2MFAAAAAQ',
            'signature': 'MEUCIQDemoSig',
          };
        }
        return null;
      });

      Map<String, dynamic>? verifiedAssertion;
      final passkeyService = BiometricPasskeyService(
        optionsFetcher: ({required actionCode, required targetRef}) async => {
          'challenge': 'ch_nonce_abc',
          'rpId': 'pacer.fwpt.cn',
          'timeout': 60000,
          'allowCredentials': [
            {'id': 'cred_hw_01'},
          ],
        },
        assertionVerifier: ({required actionCode, required targetRef, required assertion}) async {
          verifiedAssertion = assertion;
          return StepUpVerifyResult(
            stepUpToken: 'stepup_passkey_tok_888',
            actionCode: actionCode,
            targetRef: targetRef,
            verifyMethod: 'PASSKEY',
          );
        },
      );

      final res = await passkeyService.performPasskeyStepUp(
        actionCode: 'DANGEROUS_DDL',
        targetRef: '3001',
      );
      expect(res.stepUpToken, 'stepup_passkey_tok_888');
      expect(verifiedAssertion?['credentialId'], 'cred_hw_01');
    });

    testWidgets('StepUpMfaDialog offers Biometric / Passkey / TOTP and falls back to TOTP when platform biometric is unavailable',
        (WidgetTester tester) async {
      TestDefaultBinaryMessengerBinding.instance.defaultBinaryMessenger
          .setMockMethodCallHandler(BiometricPasskeyService.defaultChannel, (call) async {
        throw MissingPluginException('Biometric hardware unavailable on device');
      });

      String? capturedToken;

      await tester.pumpWidget(
        MaterialApp(
          home: Builder(
            builder: (context) => Scaffold(
              body: ElevatedButton(
                onPressed: () async {
                  capturedToken = await StepUpMfaDialog.show(
                    context,
                    actionCode: 'DANGEROUS_DDL',
                    targetRef: '7001',
                    statusLoader: () async => const StepUpStatus(
                      stepUpMfaEnabled: true,
                      userTotpEnabled: true,
                      allowPasswordFallback: false,
                    ),
                    verifier: (action, target, {totpCode, passwordFallback}) async {
                      return StepUpVerifyResult(
                        stepUpToken: 'stepup_totp_after_fallback_$totpCode',
                        actionCode: action,
                        targetRef: target,
                      );
                    },
                  );
                },
                child: const Text('launch-mfa'),
              ),
            ),
          ),
        ),
      );

      await tester.tap(find.text('launch-mfa'));
      await tester.pumpAndSettle();

      expect(find.byKey(const Key('step_up_method_biometric')), findsOneWidget);
      expect(find.byKey(const Key('step_up_method_passkey')), findsOneWidget);
      expect(find.byKey(const Key('step_up_method_totp')), findsOneWidget);

      // Select Biometric and trigger when native plugin is missing -> auto-fallback to TOTP
      await tester.tap(find.byKey(const Key('step_up_method_biometric')));
      await tester.pumpAndSettle();
      expect(find.byKey(const Key('step_up_biometric_panel')), findsOneWidget);

      await tester.tap(find.byKey(const Key('step_up_submit_button')));
      await tester.pumpAndSettle();

      expect(find.byKey(const Key('step_up_fallback_notice')), findsOneWidget);
      expect(find.byKey(const Key('step_up_totp_field')), findsOneWidget);

      await tester.enterText(find.byKey(const Key('step_up_totp_field')), '246810');
      await tester.tap(find.byKey(const Key('step_up_submit_button')));
      await tester.pumpAndSettle();

      expect(capturedToken, 'stepup_totp_after_fallback_246810');
    });

    testWidgets('StepUpMfaDialog completes Passkey assertion verification end-to-end',
        (WidgetTester tester) async {
      TestDefaultBinaryMessengerBinding.instance.defaultBinaryMessenger
          .setMockMethodCallHandler(BiometricPasskeyService.defaultChannel, (call) async {
        if (call.method == 'getPasskeyAssertion') {
          return {
            'credentialId': 'cred_99',
            'signature': 'sig_ok_99',
          };
        }
        return null;
      });

      String? capturedToken;
      final mockService = BiometricPasskeyService(
        optionsFetcher: ({required actionCode, required targetRef}) async => {
          'challenge': 'passkey_nonce_99',
          'rpId': 'pacer.fwpt.cn',
        },
        assertionVerifier: ({required actionCode, required targetRef, required assertion}) async {
          return StepUpVerifyResult(
            stepUpToken: 'stepup_pk_${assertion['credentialId']}',
            actionCode: actionCode,
            targetRef: targetRef,
            verifyMethod: 'PASSKEY',
          );
        },
      );

      await tester.pumpWidget(
        MaterialApp(
          home: Builder(
            builder: (context) => Scaffold(
              body: ElevatedButton(
                onPressed: () async {
                  capturedToken = await StepUpMfaDialog.show(
                    context,
                    actionCode: 'KILL_SESSION',
                    targetRef: '888',
                    biometricPasskeyService: mockService,
                    statusLoader: () async => const StepUpStatus(
                      stepUpMfaEnabled: true,
                      userTotpEnabled: true,
                    ),
                  );
                },
                child: const Text('launch-pk'),
              ),
            ),
          ),
        ),
      );

      await tester.tap(find.text('launch-pk'));
      await tester.pumpAndSettle();

      await tester.tap(find.byKey(const Key('step_up_method_passkey')));
      await tester.pumpAndSettle();
      expect(find.byKey(const Key('step_up_passkey_panel')), findsOneWidget);

      await tester.tap(find.byKey(const Key('step_up_submit_button')));
      await tester.pumpAndSettle();

      expect(capturedToken, 'stepup_pk_cred_99');
    });
  });

  group('4. CDC Lag Alerts, Zero-SQL Ops Cards, AI RCA Summary & 17-Locale Parity', () {
    test('parses MobileCdcPipelineItem, MobileOpsActionCard, OpsActionExecutionResult, and AiRcaSummary safely', () {
      final cdc = MobileCdcPipelineItem.fromJson({
        'id': 12,
        'pipelineName': '订单主库 -> 报表数仓实时同步',
        'sourceInstanceId': 1,
        'sourceDbName': 'trade_db',
        'targetInstanceId': 2,
        'targetDbName': 'bi_trade_db',
        'lagMs': 6400,
        'rowsSynced': 185000,
        'checkpointPos': 'mysql-bin.000142:998120',
        'checksumStatus': 'MISMATCH',
        'status': 'RUNNING',
      });
      expect(cdc.isHighLag, isTrue);
      expect(cdc.isChecksumMismatch, isTrue);
      expect(cdc.hasAlert, isTrue);
      expect(cdc.formattedLag, '6.4 s');

      final card = MobileOpsActionCard.fromJson({
        'id': 21,
        'cardCode': 'OPS-ORD-LOOKUP',
        'title': '客服订单状态脱敏速查',
        'category': 'ORDER_OPS',
        'instanceId': 1,
        'dbName': 'trade_db',
        'actionKind': 'READ_LOOKUP',
        'formFieldsJson':
            '[{"name":"order_no","label":"订单编号","type":"string","required":true},{"name":"channel","label":"渠道","type":"enum","options":["APP","POS"]}]',
        'requireApproval': 0,
        'runCount': 42,
        'enabled': 1,
      });
      expect(card.formFields.length, 2);
      expect(card.formFields[1].isEnum, isTrue);
      expect(card.isApprovedPatch, isFalse);

      final execRes = OpsActionExecutionResult.fromJson({
        'success': true,
        'actionKind': 'APPROVED_PATCH',
        'ticketNo': 'TK-20261231-888',
        'ticketId': 888,
        'message': '已自动生成受审单行订正工单',
      });
      expect(execRes.createdApprovalTicket, isTrue);
      expect(execRes.ticketNo, 'TK-20261231-888');

      final rca = AiRcaSummary.fromJson({
        'summary': '表 orders 缺少联合索引导致全表扫描并引发锁等待堆积',
        'severity': 'HIGH',
        'confidence': 93,
        'evidenceChain': [
          {
            'tool': 'slow_query_top',
            'title': '高频慢 SQL 命中',
            'detail': '平均耗时 1820ms，扫描 120 万行',
          },
        ],
        'rootCauses': ['条件列 user_id + status 未建立联合索引'],
        'recommendedIndexes': [
          {
            'tableName': 'orders',
            'ddl': 'CREATE INDEX idx_orders_uid_status ON orders(user_id, status);',
            'reason': '消除全表扫描，预计降低 92% 扫描行数',
          },
        ],
        'rewrittenSql': 'SELECT id, status FROM orders WHERE user_id = ? AND status = ? LIMIT 50',
        'safetyChecks': ['仅使用只读采集工具', '已自动脱敏字面量敏感值'],
      });
      expect(rca.isHighSeverity, isTrue);
      expect(rca.confidence, 93);
      expect(rca.evidenceChain.length, 1);
      expect(rca.rootCauses.length, 1);
      expect(rca.recommendedIndexes.first.ddl, contains('CREATE INDEX'));
      expect(rca.safetyChecks.length, 2);
    });

    test('ApiService calls exact v0.10.26 endpoints for Passkey, CDC, Ops Action Cards, and AI RCA', () async {
      final hitEndpoints = <String>[];
      final fakeClient = _RoutingSseClient((req) async {
        hitEndpoints.add('${req.method} ${req.url.path}');
        Map<String, dynamic> body;
        switch (req.url.path) {
          case '/api/v1/auth/passkey/assertion/options':
            body = {
              'code': '00000',
              'data': {'challenge': 'c1', 'rpId': 'pacer.fwpt.cn'},
            };
            break;
          case '/api/v1/auth/passkey/assertion/verify':
            body = {
              'code': '00000',
              'data': {
                'stepUpToken': 'pk_tok_001',
                'actionCode': 'DANGEROUS_DDL',
                'verifyMethod': 'PASSKEY',
              },
            };
            break;
          case '/api/v1/platform-parity/cdc/pipelines':
            body = {
              'code': '00000',
              'data': [
                {
                  'id': 1,
                  'pipelineName': 'orders-cdc',
                  'sourceInstanceId': 1,
                  'sourceDbName': 'src',
                  'targetInstanceId': 2,
                  'targetDbName': 'dst',
                  'lagMs': 5200,
                },
              ],
            };
            break;
          case '/api/v1/platform-parity/action-cards':
            body = {
              'code': '00000',
              'data': [
                {
                  'id': 5,
                  'cardCode': 'C-5',
                  'title': '订单核查',
                  'instanceId': 1,
                  'dbName': 'src',
                  'enabled': 1,
                },
              ],
            };
            break;
          case '/api/v1/platform-parity/action-cards/5/execute':
            body = {
              'code': '00000',
              'data': {'success': true, 'message': 'ok', 'rows': []},
            };
            break;
          case '/api/v1/ai/agent/diagnose':
            body = {
              'code': '00000',
              'data': {
                'summary': '索引缺失导致慢查询',
                'severity': 'HIGH',
                'rootCauses': ['缺少联合索引'],
              },
            };
            break;
          default:
            return http.StreamedResponse(const Stream.empty(), 404);
        }
        return http.StreamedResponse(
          Stream.value(utf8.encode(jsonEncode(body))),
          200,
          headers: const {'content-type': 'application/json'},
        );
      });

      ApiService().configureForTest(
        httpClient: fakeClient,
        requestTimeout: const Duration(seconds: 2),
      );
      ApiService().exitSandboxDemoMode();

      final opts = await ApiService().fetchPasskeyAssertionOptions(
        actionCode: 'DANGEROUS_DDL',
        targetRef: '1',
      );
      expect(opts['challenge'], 'c1');

      final pkRes = await ApiService().verifyPasskeyAssertion(
        actionCode: 'DANGEROUS_DDL',
        targetRef: '1',
        assertion: const {'credentialId': 'cred_1', 'signature': 'sig_1'},
      );
      expect(pkRes.stepUpToken, 'pk_tok_001');

      final pipes = await ApiService().fetchCdcPipelines();
      expect(pipes.length, 1);
      expect(pipes.first.isHighLag, isTrue);

      final cards = await ApiService().fetchOpsActionCards();
      expect(cards.length, 1);

      final exec = await ApiService().executeOpsActionCard(5, {'id': '1'});
      expect(exec.success, isTrue);

      final rca = await ApiService().runAiRcaDiagnosis(
        instanceId: 1,
        question: '慢查询排查',
      );
      expect(rca.isHighSeverity, isTrue);

      expect(
        hitEndpoints,
        containsAll([
          'POST /api/v1/auth/passkey/assertion/options',
          'POST /api/v1/auth/passkey/assertion/verify',
          'GET /api/v1/platform-parity/cdc/pipelines',
          'GET /api/v1/platform-parity/action-cards',
          'POST /api/v1/platform-parity/action-cards/5/execute',
          'POST /api/v1/ai/agent/diagnose',
        ]),
      );
    });

    testWidgets('GovernanceGuardScreen Tab 4 displays CDC lag alerts, runs Zero-SQL ops card, and renders AI RCA summary',
        (WidgetTester tester) async {
      tester.view.physicalSize = const Size(900, 1600);
      tester.view.devicePixelRatio = 1.0;
      addTearDown(tester.view.resetPhysicalSize);
      addTearDown(tester.view.resetDevicePixelRatio);

      Map<String, dynamic>? capturedCardParams;
      String? capturedRcaQuestion;

      await tester.pumpWidget(
        MaterialApp(
          theme: PacerTheme.lightTheme,
          home: GovernanceGuardScreen(
            initialTabIndex: 3,
            initialInstanceId: 201,
            instancesLoader: () async => const [
              DbInstance(
                id: 201,
                instanceName: 'prod-core-orders',
                dbType: 'MySQL 8.0',
                env: 'PROD',
                host: '10.0.2.10',
                port: 3306,
                qps: 4200,
                activeConnections: 120,
                maxConnections: 2000,
                replicationLagMs: 2,
                status: DbHealthStatus.healthy,
                clusterRole: '主节点',
              ),
            ],
            databasesLoader: (_) async => const ['trade_db'],
            tablesLoader: (_, __) async => const ['orders'],
            queryAccessLoader: () async => const [],
            dataExportLoader: () async => const [],
            inspectionReportsLoader: ({instanceId}) async => const [],
            driftRecordsLoader: ({limit = 30}) async => const [],
            cdcPipelinesLoader: ({instanceId}) async => const [
              MobileCdcPipelineItem(
                id: 901,
                pipelineName: '核心订单 CDC 实时链路',
                sourceInstanceId: 201,
                sourceInstanceName: 'prod-core-orders',
                sourceDbName: 'trade_db',
                targetInstanceId: 202,
                targetInstanceName: 'bi-warehouse',
                targetDbName: 'dw_trade',
                lagMs: 7500,
                rowsSynced: 92000,
                checkpointPos: 'binlog.00088:44120',
                checksumStatus: 'MATCHED',
                status: 'RUNNING',
              ),
              MobileCdcPipelineItem(
                id: 902,
                pipelineName: '商品目录 CDC 链路',
                sourceInstanceId: 201,
                sourceInstanceName: 'prod-core-orders',
                sourceDbName: 'catalog_db',
                targetInstanceId: 202,
                targetInstanceName: 'bi-warehouse',
                targetDbName: 'dw_catalog',
                lagMs: 120,
                rowsSynced: 15000,
                status: 'RUNNING',
              ),
            ],
            opsActionCardsLoader: () async => const [
              MobileOpsActionCard(
                id: 77,
                cardCode: 'OPS-REFUND-CHECK',
                title: '订单退款状态快速核验',
                category: 'ORDER_OPS',
                description: '输入订单号即可执行只读脱敏查询，无需手写 SQL',
                instanceId: 201,
                dbName: 'trade_db',
                actionKind: 'READ_LOOKUP',
                formFields: [
                  OpsActionFieldSpec(
                    name: 'order_no',
                    label: '订单编号',
                    type: 'string',
                    required: true,
                  ),
                ],
                runCount: 15,
              ),
            ],
            opsActionCardExecutor: (cardId, params) async {
              capturedCardParams = params;
              return const OpsActionExecutionResult(
                success: true,
                actionKind: 'READ_LOOKUP',
                message: '已返回 1 条脱敏结果',
                rows: [
                  {'order_no': 'ORD-2026-99', 'refund_status': 'REFUNDED'},
                ],
                durationMs: 18,
              );
            },
            aiRcaDiagnoser: ({
              required int instanceId,
              String? dbName,
              String? sql,
              String? question,
            }) async {
              capturedRcaQuestion = question;
              return const AiRcaSummary(
                summary: '高频订单查询缺少联合索引造成热点锁等待',
                severity: 'HIGH',
                confidence: 96,
                evidenceChain: [
                  AiRcaEvidenceItem(
                    tool: 'blocking_tree',
                    title: '阻塞会话定位',
                    detail: '会话 #9088 持有行锁超过 30 秒',
                  ),
                ],
                rootCauses: ['orders 表缺少 (user_id, created_at) 联合索引'],
                recommendedIndexes: [
                  AiRcaIndexSuggestion(
                    tableName: 'orders',
                    ddl: 'CREATE INDEX idx_orders_uid_ct ON orders(user_id, created_at);',
                    reason: '降低扫描行数 95%',
                  ),
                ],
                safetyChecks: ['零写入只读采样校验通过'],
              );
            },
          ),
        ),
      );
      await tester.pumpAndSettle();

      // 1) Verify CDC lag alerts and filter toggle
      expect(find.byKey(const Key('gov_cdc_card_901')), findsOneWidget);
      expect(find.byKey(const Key('gov_cdc_card_902')), findsOneWidget);
      expect(find.text('7.5 s'), findsOneWidget);

      await tester.tap(find.byKey(const Key('gov_cdc_filter_alerts')));
      await tester.pumpAndSettle();
      expect(find.byKey(const Key('gov_cdc_card_901')), findsOneWidget);
      expect(find.byKey(const Key('gov_cdc_card_902')), findsNothing);

      // 2) Execute Zero-SQL Ops Action Card
      await tester.ensureVisible(find.byKey(const Key('gov_ops_card_run_77')));
      await tester.pumpAndSettle();
      await tester.tap(find.byKey(const Key('gov_ops_card_run_77')));
      await tester.pumpAndSettle();

      await tester.enterText(
        find.byKey(const Key('gov_ops_param_order_no')),
        'ORD-2026-99',
      );
      await tester.tap(find.byKey(const Key('gov_ops_card_confirm_run_btn')));
      await tester.pumpAndSettle();

      expect(capturedCardParams?['order_no'], 'ORD-2026-99');
      expect(find.byKey(const Key('gov_ops_card_result_panel')), findsOneWidget);
      expect(find.textContaining('REFUNDED'), findsOneWidget);

      // 3) Run AI RCA diagnosis
      await tester.scrollUntilVisible(
        find.byKey(const Key('gov_ai_rca_run_btn')),
        200,
        scrollable: find.byType(Scrollable).first,
      );
      await tester.enterText(
        find.byKey(const Key('gov_ai_rca_input')),
        '核心订单表响应突然变慢',
      );
      await tester.tap(find.byKey(const Key('gov_ai_rca_run_btn')));
      await tester.pumpAndSettle();

      expect(capturedRcaQuestion, '核心订单表响应突然变慢');
      await tester.scrollUntilVisible(
        find.byKey(const Key('gov_ai_rca_result_card')),
        200,
        scrollable: find.byType(Scrollable).first,
      );
      expect(find.byKey(const Key('gov_ai_rca_result_card')), findsOneWidget);
      expect(find.textContaining('高频订单查询缺少联合索引'), findsOneWidget);
      expect(find.textContaining('idx_orders_uid_ct'), findsOneWidget);
    });

    test('all 17 locale JSON files contain identical v0.10.26 keys with zero forbidden tech-stack jargon', () {
      const locales = [
        'ar',
        'de',
        'en',
        'es',
        'fr',
        'hi',
        'id',
        'it',
        'ja',
        'ko',
        'nl',
        'pt',
        'ru',
        'tr',
        'vi',
        'zh-CN',
        'zh-TW',
      ];
      const requiredNewKeys = [
        'sandboxEnterButton',
        'sandboxDemoBanner',
        'sandboxExitButton',
        'sandboxDisabledAirGapped',
        'sseConnected',
        'sseConnecting',
        'sseReconnecting',
        'sseDisconnected',
        'sseSandboxSkipped',
        'sseRecentAlerts',
        'stepUpMethodBiometric',
        'stepUpMethodPasskey',
        'stepUpMethodTotp',
        'stepUpBiometricAction',
        'stepUpPasskeyAction',
        'stepUpFallbackTotpNotice',
        'govTabOpsAi',
        'govCdcSectionTitle',
        'govCdcOnlyAlerts',
        'govCdcEmpty',
        'govOpsCardsSectionTitle',
        'govOpsCardsRun',
        'govOpsCardsEmpty',
        'govAiRcaSectionTitle',
        'govAiRcaRun',
        'govAiRcaInputHint',
        'govAiRcaRootCauses',
        'govAiRcaEvidence',
        'govAiRcaIndexes',
        'govAiRcaSafetyChecks',
      ];
      final forbiddenTechStack = RegExp(
        r'\b(Flutter|Tauri|Rust|Vue\s*3|React\s*19|Electron|ArkTS|Spring\s*Boot|WebView2|WebCrypto|SQLCipher|CodeMirror|ECharts)\b',
        caseSensitive: false,
      );

      final enMap = jsonDecode(File('assets/i18n/en.json').readAsStringSync())
          as Map<String, dynamic>;
      final enKeys = enMap.keys.toSet();
      for (final reqKey in requiredNewKeys) {
        expect(enKeys.contains(reqKey), isTrue, reason: 'Missing $reqKey in en.json');
      }

      for (final code in locales) {
        final file = File('assets/i18n/$code.json');
        expect(file.existsSync(), isTrue, reason: 'Missing locale file $code.json');
        final map = jsonDecode(file.readAsStringSync()) as Map<String, dynamic>;
        expect(map.keys.toSet(), enKeys, reason: 'Key parity mismatch in $code.json');
        for (final entry in map.entries) {
          final value = (entry.value ?? '').toString().trim();
          expect(value, isNotEmpty, reason: 'Empty value for ${entry.key} in $code.json');
          expect(
            forbiddenTechStack.hasMatch(value),
            isFalse,
            reason: 'Forbidden tech-stack term in $code.json[${entry.key}]: $value',
          );
        }
      }
    });
  });
}
