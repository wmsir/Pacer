import 'dart:async';
import 'dart:math';
import 'package:flutter/foundation.dart';
import 'package:flutter/material.dart';
import 'package:shared_preferences/shared_preferences.dart';
import '../models/ticket_model.dart';
import '../screens/break_glass_screen.dart';
import '../screens/governance_guard_screen.dart';
import '../screens/ticket_detail_screen.dart';
import 'api_service.dart';
import 'ticket_service.dart';

export '../models/governance_mobile_models.dart'
    show MobilePushSubscriptionItem, MobilePushTestResult;

/// 锁屏离线推送唤醒路由目标类型
enum PushWakeDestination {
  ticketDetail,
  breakGlass,
  governanceGuard,
  dashboard,
}

/// 标准化锁屏唤醒深链路由模型
class PushWakeRouteTarget {
  final PushWakeDestination destination;
  final String eventType;
  final int? ticketId;
  final int? breakGlassRecordId;
  final int? governanceTabIndex;
  final String rawDeepLink;
  final String? title;

  const PushWakeRouteTarget({
    required this.destination,
    required this.eventType,
    this.ticketId,
    this.breakGlassRecordId,
    this.governanceTabIndex,
    this.rawDeepLink = '',
    this.title,
  });

  @override
  String toString() =>
      'PushWakeRouteTarget($destination, event=$eventType, ticketId=$ticketId, tab=$governanceTabIndex)';
}

typedef PushRegisterHandler = Future<MobilePushSubscriptionItem> Function({
  required String deviceId,
  required String platform,
  required String pushChannel,
  required String endpointUrl,
  String? authSecret,
  required List<String> eventTypes,
  bool enabled,
});

typedef PushListHandler = Future<List<MobilePushSubscriptionItem>> Function();

typedef PushTestHandler = Future<MobilePushTestResult> Function({
  String? deviceId,
  int? subscriptionId,
  String? title,
  String? deepLink,
});

/// 锁屏离线推送网关客户端（/api/v1/nextgen-gov/mobile-push/*）
///
/// - 持久化本机设备标识 (deviceId) 与通道订阅偏好至 SharedPreferences；
/// - 管理 4 类核心告警事件开关：ticket.approval、breakglass.activated、cdc.alert、schema.drift；
/// - 支持注册推送订阅、拉取订阅列表、发送锁屏唤醒测试通知以及解析/分发唤醒深链路由。
class OfflinePushGatewayService extends ChangeNotifier {
  static const String prefDeviceIdKey = 'pacer_push_device_id_v1';
  static const String prefEndpointUrlKey = 'pacer_push_endpoint_url_v1';
  static const String prefChannelKey = 'pacer_push_channel_v1';
  static const String prefPlatformKey = 'pacer_push_platform_v1';
  static const String prefEnabledKey = 'pacer_push_enabled_v1';
  static const String prefEventsKey = 'pacer_push_event_types_v1';

  static const List<String> supportedEventTypes = [
    'ticket.approval',
    'breakglass.activated',
    'cdc.alert',
    'schema.drift',
  ];

  static const List<String> supportedChannels = [
    'WEBHOOK',
    'APNS',
    'FCM',
    'HMS',
    'PUSH_GATEWAY',
  ];

  static final OfflinePushGatewayService _instance =
      OfflinePushGatewayService._internal();
  factory OfflinePushGatewayService() => _instance;
  OfflinePushGatewayService._internal()
      : _registerHandler = null,
        _listHandler = null,
        _testHandler = null;

  /// 独立实例构造器，便于单元测试隔离注入接口桩
  OfflinePushGatewayService.detached({
    PushRegisterHandler? registerHandler,
    PushListHandler? listHandler,
    PushTestHandler? testHandler,
  })  : _registerHandler = registerHandler,
        _listHandler = listHandler,
        _testHandler = testHandler;

  final PushRegisterHandler? _registerHandler;
  final PushListHandler? _listHandler;
  final PushTestHandler? _testHandler;

  final StreamController<PushWakeRouteTarget> _wakeRouteController =
      StreamController<PushWakeRouteTarget>.broadcast();

  String _deviceId = '';
  String _endpointUrl = '';
  String _pushChannel = 'WEBHOOK';
  String _platform = _detectDefaultPlatform();
  bool _enabled = true;
  Set<String> _enabledEvents = Set<String>.from(supportedEventTypes);
  List<MobilePushSubscriptionItem> _subscriptions = const [];
  PushWakeRouteTarget? _pendingWakeRoute;
  bool _initialized = false;

  Stream<PushWakeRouteTarget> get wakeRoutes => _wakeRouteController.stream;
  String get deviceId => _deviceId;
  String get endpointUrl => _endpointUrl;
  String get pushChannel => _pushChannel;
  String get platform => _platform;
  bool get enabled => _enabled;
  Set<String> get enabledEvents => Set<String>.unmodifiable(_enabledEvents);
  List<MobilePushSubscriptionItem> get subscriptions =>
      List<MobilePushSubscriptionItem>.unmodifiable(_subscriptions);
  PushWakeRouteTarget? get pendingWakeRoute => _pendingWakeRoute;

  static String _detectDefaultPlatform() {
    if (kIsWeb) return 'WEB';
    switch (defaultTargetPlatform) {
      case TargetPlatform.iOS:
        return 'IOS';
      case TargetPlatform.android:
        return 'ANDROID';
      case TargetPlatform.macOS:
        return 'MACOS';
      case TargetPlatform.windows:
        return 'WINDOWS';
      case TargetPlatform.linux:
        return 'LINUX';
      case TargetPlatform.fuchsia:
        return 'ANDROID';
    }
  }

  static String _generateDeviceId() {
    final rng = Random.secure();
    const chars = 'abcdefghijklmnopqrstuvwxyz0123456789';
    final buf = StringBuffer('pacer-mob-');
    for (var i = 0; i < 16; i++) {
      buf.write(chars[rng.nextInt(chars.length)]);
    }
    return buf.toString();
  }

  /// 确保已加载或生成并持久化本机唯一 deviceId 及事件偏好
  Future<String> ensureDeviceId() async {
    if (_initialized && _deviceId.isNotEmpty) {
      return _deviceId;
    }
    try {
      final sp = await SharedPreferences.getInstance();
      final existingId = (sp.getString(prefDeviceIdKey) ?? '').trim();
      if (existingId.isNotEmpty) {
        _deviceId = existingId;
      } else {
        _deviceId = _generateDeviceId();
        await sp.setString(prefDeviceIdKey, _deviceId);
      }

      _endpointUrl = (sp.getString(prefEndpointUrlKey) ?? '').trim();
      final savedChannel =
          (sp.getString(prefChannelKey) ?? '').trim().toUpperCase();
      if (supportedChannels.contains(savedChannel)) {
        _pushChannel = savedChannel;
      }
      final savedPlatform =
          (sp.getString(prefPlatformKey) ?? '').trim().toUpperCase();
      if (savedPlatform.isNotEmpty) {
        _platform = savedPlatform;
      }
      _enabled = sp.getBool(prefEnabledKey) ?? true;

      final savedEvents = sp.getStringList(prefEventsKey);
      if (savedEvents != null) {
        final valid = savedEvents
            .map((e) => e.trim())
            .where((e) => supportedEventTypes.contains(e))
            .toSet();
        _enabledEvents = valid;
      } else {
        _enabledEvents = Set<String>.from(supportedEventTypes);
      }
    } catch (_) {
      if (_deviceId.isEmpty) {
        _deviceId = _generateDeviceId();
      }
    }

    _initialized = true;
    notifyListeners();
    return _deviceId;
  }

  bool isEventEnabled(String eventType) => _enabledEvents.contains(eventType);

  /// 切换单类推送事件开关并持久化
  Future<void> setEventEnabled(String eventType, bool active) async {
    if (!supportedEventTypes.contains(eventType)) return;
    await ensureDeviceId();
    if (active) {
      _enabledEvents.add(eventType);
    } else {
      _enabledEvents.remove(eventType);
    }
    try {
      final sp = await SharedPreferences.getInstance();
      await sp.setStringList(prefEventsKey, _enabledEvents.toList()..sort());
    } catch (_) {}
    notifyListeners();
  }

  /// 批量更新本地推送配置（通道、回调地址、启停开关、订阅事件）
  Future<void> saveLocalConfig({
    String? endpointUrl,
    String? pushChannel,
    String? platform,
    bool? enabled,
    List<String>? eventTypes,
  }) async {
    await ensureDeviceId();
    if (endpointUrl != null) _endpointUrl = endpointUrl.trim();
    if (pushChannel != null && pushChannel.trim().isNotEmpty) {
      _pushChannel = pushChannel.trim().toUpperCase();
    }
    if (platform != null && platform.trim().isNotEmpty) {
      _platform = platform.trim().toUpperCase();
    }
    if (enabled != null) _enabled = enabled;
    if (eventTypes != null) {
      _enabledEvents = eventTypes
          .map((e) => e.trim())
          .where((e) => supportedEventTypes.contains(e))
          .toSet();
    }

    try {
      final sp = await SharedPreferences.getInstance();
      await sp.setString(prefEndpointUrlKey, _endpointUrl);
      await sp.setString(prefChannelKey, _pushChannel);
      await sp.setString(prefPlatformKey, _platform);
      await sp.setBool(prefEnabledKey, _enabled);
      await sp.setStringList(prefEventsKey, _enabledEvents.toList()..sort());
    } catch (_) {}
    notifyListeners();
  }

  /// 向后端注册或更新设备离线推送订阅（POST /api/v1/nextgen-gov/mobile-push/register）
  Future<MobilePushSubscriptionItem> registerSubscription({
    required String endpointUrl,
    String? pushChannel,
    String? platform,
    String? authSecret,
    List<String>? eventTypes,
    bool? enabled,
  }) async {
    final cleanEndpoint = endpointUrl.trim();
    if (cleanEndpoint.isEmpty) {
      throw const ApiException(
        code: 'A0400',
        message: '请填写有效的锁屏离线推送网关回调地址',
      );
    }
    final uri = Uri.tryParse(cleanEndpoint);
    if (uri == null ||
        !(uri.scheme == 'https' || uri.scheme == 'http') ||
        uri.host.isEmpty) {
      throw const ApiException(
        code: 'A0400',
        message: '推送网关地址必须以 https:// 或 http:// 开头并包含有效主机名',
      );
    }

    final resolvedDeviceId = await ensureDeviceId();
    final resolvedChannel =
        (pushChannel ?? _pushChannel).trim().toUpperCase();
    final resolvedPlatform =
        (platform ?? _platform).trim().toUpperCase();
    final resolvedEnabled = enabled ?? _enabled;
    final resolvedEvents = (eventTypes ?? _enabledEvents.toList())
        .map((e) => e.trim())
        .where((e) => supportedEventTypes.contains(e))
        .toList();
    if (resolvedEvents.isEmpty) {
      throw const ApiException(
        code: 'A0400',
        message: '请至少勾选一项需要推送的告警事件通道',
      );
    }

    await saveLocalConfig(
      endpointUrl: cleanEndpoint,
      pushChannel: resolvedChannel,
      platform: resolvedPlatform,
      enabled: resolvedEnabled,
      eventTypes: resolvedEvents,
    );

    final registrar =
        _registerHandler ?? ApiService().registerMobilePushSubscription;
    final saved = await registrar(
      deviceId: resolvedDeviceId,
      platform: resolvedPlatform,
      pushChannel: resolvedChannel,
      endpointUrl: cleanEndpoint,
      authSecret: authSecret,
      eventTypes: resolvedEvents,
      enabled: resolvedEnabled,
    );

    _subscriptions = [
      saved,
      ..._subscriptions.where(
        (item) => item.deviceId != saved.deviceId && item.id != saved.id,
      ),
    ];
    notifyListeners();
    return saved;
  }

  /// 查询当前账号的离线推送订阅清单（GET /api/v1/nextgen-gov/mobile-push/list）
  Future<List<MobilePushSubscriptionItem>> listSubscriptions() async {
    await ensureDeviceId();
    final loader = _listHandler ?? ApiService().fetchMobilePushSubscriptions;
    final items = await loader();
    _subscriptions = items;

    // 若服务端已存在本机订阅记录，回填本地配置状态
    for (final item in items) {
      if (item.deviceId == _deviceId) {
        await saveLocalConfig(
          endpointUrl: item.endpointUrl,
          pushChannel: item.pushChannel,
          platform: item.platform,
          enabled: item.enabled,
          eventTypes: item.eventTypes,
        );
        break;
      }
    }
    notifyListeners();
    return items;
  }

  /// 发送锁屏离线测试唤醒通知（POST /api/v1/nextgen-gov/mobile-push/test）
  Future<MobilePushTestResult> sendTestWakePing({
    int? subscriptionId,
    String? title,
    String? deepLink,
  }) async {
    final resolvedDeviceId = await ensureDeviceId();
    final sender = _testHandler ?? ApiService().sendMobilePushTestWake;
    return sender(
      deviceId: resolvedDeviceId,
      subscriptionId: subscriptionId,
      title: title ?? '稳骥 Pacer 锁屏离线唤醒链路测试',
      deepLink: deepLink ?? 'pacer://governance/cdc',
    );
  }

  /// 解析锁屏离线推送唤醒深链（支持 pacer:// 与 https://fwpt.cn/pacer/* 格式）
  static PushWakeRouteTarget parseWakeDeepLink(
    String rawLink, {
    String? fallbackEventType,
    String? title,
  }) {
    final trimmed = rawLink.trim();
    final uri = Uri.tryParse(trimmed);
    final normalizedEvent = (fallbackEventType ?? '').trim().toLowerCase();

    if (uri != null) {
      final host = uri.host.toLowerCase();
      final segments = uri.pathSegments
          .map((s) => s.trim().toLowerCase())
          .where((s) => s.isNotEmpty)
          .toList();
      final allParts = <String>[
        if (host.isNotEmpty && uri.scheme.toLowerCase() == 'pacer') host,
        ...segments,
      ];

      final queryTicketId = int.tryParse(
        (uri.queryParameters['ticketId'] ?? uri.queryParameters['id'] ?? '').trim(),
      );
      final queryRecordId = int.tryParse(
        (uri.queryParameters['recordId'] ?? '').trim(),
      );

      if (allParts.contains('ticket') ||
          allParts.contains('tickets') ||
          allParts.contains('approval')) {
        int? ticketId = queryTicketId;
        for (final part in allParts.reversed) {
          final parsed = int.tryParse(part);
          if (parsed != null && parsed > 0) {
            ticketId = parsed;
            break;
          }
        }
        return PushWakeRouteTarget(
          destination: PushWakeDestination.ticketDetail,
          eventType:
              normalizedEvent.isNotEmpty ? normalizedEvent : 'ticket.approval',
          ticketId: ticketId,
          rawDeepLink: trimmed,
          title: title,
        );
      }

      if (allParts.contains('break-glass') ||
          allParts.contains('breakglass')) {
        int? recordId = queryRecordId;
        for (final part in allParts.reversed) {
          final parsed = int.tryParse(part);
          if (parsed != null && parsed > 0) {
            recordId = parsed;
            break;
          }
        }
        return PushWakeRouteTarget(
          destination: PushWakeDestination.breakGlass,
          eventType: normalizedEvent.isNotEmpty
              ? normalizedEvent
              : 'breakglass.activated',
          breakGlassRecordId: recordId,
          rawDeepLink: trimmed,
          title: title,
        );
      }

      if (allParts.contains('cdc')) {
        return PushWakeRouteTarget(
          destination: PushWakeDestination.governanceGuard,
          eventType: normalizedEvent.isNotEmpty ? normalizedEvent : 'cdc.alert',
          governanceTabIndex: 3,
          rawDeepLink: trimmed,
          title: title,
        );
      }

      if (allParts.contains('drift') ||
          allParts.contains('schema-drift') ||
          allParts.contains('params') ||
          allParts.contains('db-params')) {
        return PushWakeRouteTarget(
          destination: PushWakeDestination.governanceGuard,
          eventType:
              normalizedEvent.isNotEmpty ? normalizedEvent : 'schema.drift',
          governanceTabIndex: 2,
          rawDeepLink: trimmed,
          title: title,
        );
      }

      if (allParts.contains('governance')) {
        final tabParam = int.tryParse(uri.queryParameters['tab'] ?? '');
        return PushWakeRouteTarget(
          destination: PushWakeDestination.governanceGuard,
          eventType: normalizedEvent.isNotEmpty ? normalizedEvent : 'schema.drift',
          governanceTabIndex: (tabParam ?? 2).clamp(0, 3),
          rawDeepLink: trimmed,
          title: title,
        );
      }
    }

    switch (normalizedEvent) {
      case 'ticket.approval':
        return PushWakeRouteTarget(
          destination: PushWakeDestination.ticketDetail,
          eventType: 'ticket.approval',
          rawDeepLink: trimmed,
          title: title,
        );
      case 'breakglass.activated':
        return PushWakeRouteTarget(
          destination: PushWakeDestination.breakGlass,
          eventType: 'breakglass.activated',
          rawDeepLink: trimmed,
          title: title,
        );
      case 'cdc.alert':
        return PushWakeRouteTarget(
          destination: PushWakeDestination.governanceGuard,
          eventType: 'cdc.alert',
          governanceTabIndex: 3,
          rawDeepLink: trimmed,
          title: title,
        );
      case 'schema.drift':
        return PushWakeRouteTarget(
          destination: PushWakeDestination.governanceGuard,
          eventType: 'schema.drift',
          governanceTabIndex: 2,
          rawDeepLink: trimmed,
          title: title,
        );
      default:
        return PushWakeRouteTarget(
          destination: PushWakeDestination.dashboard,
          eventType: normalizedEvent.isNotEmpty ? normalizedEvent : 'message',
          rawDeepLink: trimmed,
          title: title,
        );
    }
  }

  /// 从锁屏推送通知 JSON 载荷构造标准化唤醒路由目标
  static PushWakeRouteTarget parsePushPayload(Map<String, dynamic> payload) {
    final eventType =
        (payload['eventType'] ?? payload['event'] ?? payload['type'] ?? '')
            .toString()
            .trim()
            .toLowerCase();
    final deepLink =
        (payload['deepLink'] ?? payload['wakeDeepLink'] ?? payload['url'] ?? '')
            .toString()
            .trim();
    final title = (payload['title'] ?? payload['summary'])?.toString();
    final ticketId = payload['ticketId'] is int
        ? payload['ticketId'] as int
        : int.tryParse(payload['ticketId']?.toString() ?? '');
    final recordId = payload['recordId'] is int
        ? payload['recordId'] as int
        : int.tryParse(payload['recordId']?.toString() ?? '');

    if (deepLink.isNotEmpty) {
      final parsed = parseWakeDeepLink(
        deepLink,
        fallbackEventType: eventType,
        title: title,
      );
      if (parsed.destination == PushWakeDestination.ticketDetail &&
          parsed.ticketId == null &&
          ticketId != null) {
        return PushWakeRouteTarget(
          destination: parsed.destination,
          eventType: parsed.eventType,
          ticketId: ticketId,
          rawDeepLink: deepLink,
          title: title,
        );
      }
      return parsed;
    }

    if (ticketId != null && ticketId > 0) {
      return PushWakeRouteTarget(
        destination: PushWakeDestination.ticketDetail,
        eventType: eventType.isNotEmpty ? eventType : 'ticket.approval',
        ticketId: ticketId,
        title: title,
      );
    }

    if (eventType == 'breakglass.activated') {
      return PushWakeRouteTarget(
        destination: PushWakeDestination.breakGlass,
        eventType: eventType,
        breakGlassRecordId: recordId,
        title: title,
      );
    }

    return parseWakeDeepLink(
      '',
      fallbackEventType: eventType,
      title: title,
    );
  }

  /// 派发唤醒深链事件并记录待消费路由
  PushWakeRouteTarget dispatchWakeDeepLink(
    String rawLink, {
    String? fallbackEventType,
    String? title,
  }) {
    final target = parseWakeDeepLink(
      rawLink,
      fallbackEventType: fallbackEventType,
      title: title,
    );
    _pendingWakeRoute = target;
    if (!_wakeRouteController.isClosed) {
      _wakeRouteController.add(target);
    }
    notifyListeners();
    return target;
  }

  /// 处理系统锁屏推送载荷并广播唤醒目标
  PushWakeRouteTarget handleIncomingPushPayload(Map<String, dynamic> payload) {
    final target = parsePushPayload(payload);
    _pendingWakeRoute = target;
    if (!_wakeRouteController.isClosed) {
      _wakeRouteController.add(target);
    }
    notifyListeners();
    return target;
  }

  PushWakeRouteTarget? consumePendingWakeRoute() {
    final target = _pendingWakeRoute;
    _pendingWakeRoute = null;
    return target;
  }

  /// 将锁屏唤醒目标安全路由至对应业务页面
  Future<void> navigateToWakeTarget(
    BuildContext context,
    PushWakeRouteTarget target,
  ) async {
    if (!context.mounted) return;
    switch (target.destination) {
      case PushWakeDestination.ticketDetail:
        final ticketId = target.ticketId;
        if (ticketId == null || ticketId <= 0) return;
        SqlTicket? matched;
        for (final t in TicketService().tickets) {
          if (t.id == ticketId) {
            matched = t;
            break;
          }
        }
        matched ??= SqlTicket(
          id: ticketId,
          ticketNo: 'TK-$ticketId',
          title: target.title?.trim().isNotEmpty == true
              ? target.title!.trim()
              : '待审批变更工单 #$ticketId',
          instanceName: '生产数据库集群',
          dbName: '',
          changeType: 'DDL',
          status: TicketStatus.pending,
          riskLevel: RiskLevel.medium,
          riskScore: 60,
          submitter: '审批中心',
          submitTime: '',
          sqlPreview: '-- 正在同步工单 SQL 变更内容...',
        );
        await Navigator.of(context).push(
          MaterialPageRoute(
            builder: (_) => TicketDetailScreen(ticket: matched!),
          ),
        );
        break;
      case PushWakeDestination.breakGlass:
        await Navigator.of(context).push(
          MaterialPageRoute(builder: (_) => const BreakGlassScreen()),
        );
        break;
      case PushWakeDestination.governanceGuard:
        await Navigator.of(context).push(
          MaterialPageRoute(
            builder: (_) => GovernanceGuardScreen(
              initialTabIndex: (target.governanceTabIndex ?? 2).clamp(0, 3),
            ),
          ),
        );
        break;
      case PushWakeDestination.dashboard:
        break;
    }
  }

  @visibleForTesting
  void resetForTest() {
    _initialized = false;
    _deviceId = '';
    _endpointUrl = '';
    _pushChannel = 'WEBHOOK';
    _platform = _detectDefaultPlatform();
    _enabled = true;
    _enabledEvents = Set<String>.from(supportedEventTypes);
    _subscriptions = const [];
    _pendingWakeRoute = null;
  }

  @override
  void dispose() {
    if (!identical(this, _instance)) {
      _wakeRouteController.close();
      super.dispose();
    }
  }
}
