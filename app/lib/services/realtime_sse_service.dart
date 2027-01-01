import 'dart:async';
import 'dart:convert';
import 'dart:math';
import 'package:flutter/foundation.dart';
import 'package:http/http.dart' as http;
import 'api_service.dart';

/// 实时推送流连接状态
enum RealtimeConnectionState {
  disconnected,
  connecting,
  connected,
  reconnecting,
  sandboxSkipped,
}

/// 标准化实时推送事件模型（支持 ticket.approval / schema.drift / cdc.alert / breakglass.activated）
class RealtimePushEvent {
  static const String typeTicketApproval = 'ticket.approval';
  static const String typeSchemaDrift = 'schema.drift';
  static const String typeCdcAlert = 'cdc.alert';
  static const String typeBreakglassActivated = 'breakglass.activated';
  static const String typeConnected = 'connected';
  static const String typeHeartbeat = 'heartbeat';

  final String? id;
  final String event;
  final String rawEvent;
  final String rawData;
  final Map<String, dynamic>? jsonData;
  final DateTime receivedAt;

  const RealtimePushEvent({
    this.id,
    required this.event,
    required this.rawEvent,
    required this.rawData,
    this.jsonData,
    required this.receivedAt,
  });

  bool get isTicketApproval => event == typeTicketApproval;
  bool get isSchemaDrift => event == typeSchemaDrift;
  bool get isCdcAlert => event == typeCdcAlert;
  bool get isBreakglassActivated => event == typeBreakglassActivated;
  bool get isHeartbeat => event == typeHeartbeat;
  bool get isConnected => event == typeConnected;

  bool get isBusinessAlert =>
      isTicketApproval || isSchemaDrift || isCdcAlert || isBreakglassActivated;

  String get title {
    final map = jsonData;
    if (map != null) {
      final candidate = (map['title'] ?? map['summary'] ?? map['message'] ?? '')
          .toString()
          .trim();
      if (candidate.isNotEmpty) return candidate;
    }
    switch (event) {
      case typeTicketApproval:
        return '待审批变更工单状态已更新';
      case typeSchemaDrift:
        return '检测到数据库表结构漂移告警';
      case typeCdcAlert:
        return '检测到 CDC 同步链路延迟告警';
      case typeBreakglassActivated:
        return '双人应急破窗通道已激活';
      default:
        return rawData.isNotEmpty ? rawData : event;
    }
  }

  /// 将后端或网关可能返回的别名事件名归一化为统一标准事件类型
  static String normalizeEventType(String rawName, Map<String, dynamic>? data) {
    final candidate = rawName.trim().isNotEmpty
        ? rawName.trim()
        : (data?['event'] ?? data?['type'] ?? 'message').toString().trim();
    final lower = candidate.toLowerCase();
    switch (lower) {
      case 'ticket.approval':
      case 'ticket_approval':
      case 'pending_approvals_changed':
      case 'ticket_progress':
        return typeTicketApproval;
      case 'schema.drift':
      case 'schema_drift':
        return typeSchemaDrift;
      case 'cdc.alert':
      case 'cdc_alert':
      case 'cdc.lag':
        return typeCdcAlert;
      case 'breakglass.activated':
      case 'breakglass_activated':
      case 'break_glass.activated':
      case 'security_alert':
        return typeBreakglassActivated;
      case 'connected':
        return typeConnected;
      case 'heartbeat':
      case 'ping':
        return typeHeartbeat;
      default:
        return lower.isEmpty ? 'message' : lower;
    }
  }
}

/// 符合 WHATWG Server-Sent Events (text/event-stream) 协议的增量帧解析器
class SseEventParser {
  String _lineCarry = '';
  String _currentEvent = '';
  String? _currentId;
  String? _lastEventId;
  int? _retryMs;
  final List<String> _dataLines = [];

  String? get lastEventId => _lastEventId;
  int? get retryMs => _retryMs;

  /// 向解析器喂入任意分段文本块，返回本批次完整解析出的全部 SSE 事件
  List<RealtimePushEvent> addChunk(String chunk, {DateTime? now}) {
    if (chunk.isEmpty) return const [];
    final normalized = chunk.replaceAll('\r\n', '\n').replaceAll('\r', '\n');
    final combined = '$_lineCarry$normalized';
    final lines = combined.split('\n');
    _lineCarry = lines.removeLast();

    final emitted = <RealtimePushEvent>[];
    for (final line in lines) {
      final evt = _processLine(line, now: now);
      if (evt != null) {
        emitted.add(evt);
      }
    }
    return emitted;
  }

  /// 流结束时刷出最后尚未以空行终止的残留事件
  List<RealtimePushEvent> flush({DateTime? now}) {
    final emitted = <RealtimePushEvent>[];
    if (_lineCarry.isNotEmpty) {
      final evt = _processLine(_lineCarry, now: now);
      if (evt != null) emitted.add(evt);
      _lineCarry = '';
    }
    final trailing = _dispatchBuffer(now: now);
    if (trailing != null) emitted.add(trailing);
    return emitted;
  }

  RealtimePushEvent? _processLine(String line, {DateTime? now}) {
    if (line.isEmpty) {
      return _dispatchBuffer(now: now);
    }
    if (line.startsWith(':')) {
      // SSE 注释/心跳保活帧
      return null;
    }

    final colonIdx = line.indexOf(':');
    final String field;
    String value;
    if (colonIdx == -1) {
      field = line;
      value = '';
    } else {
      field = line.substring(0, colonIdx);
      value = line.substring(colonIdx + 1);
      if (value.startsWith(' ')) {
        value = value.substring(1);
      }
    }

    switch (field) {
      case 'event':
        _currentEvent = value;
        break;
      case 'data':
        _dataLines.add(value);
        break;
      case 'id':
        if (!value.contains('\u0000')) {
          _currentId = value;
          _lastEventId = value;
        }
        break;
      case 'retry':
        final parsed = int.tryParse(value.trim());
        if (parsed != null && parsed >= 0) {
          _retryMs = parsed;
        }
        break;
    }
    return null;
  }

  RealtimePushEvent? _dispatchBuffer({DateTime? now}) {
    if (_dataLines.isEmpty && _currentEvent.isEmpty) {
      return null;
    }
    final rawData = _dataLines.join('\n');
    final rawEvent = _currentEvent;
    final id = _currentId ?? _lastEventId;

    Map<String, dynamic>? parsedJson;
    final trimmed = rawData.trim();
    if (trimmed.startsWith('{') && trimmed.endsWith('}')) {
      try {
        final decoded = jsonDecode(trimmed);
        if (decoded is Map) {
          parsedJson = Map<String, dynamic>.from(decoded);
        }
      } catch (_) {
        parsedJson = null;
      }
    }

    final canonical = RealtimePushEvent.normalizeEventType(rawEvent, parsedJson);

    _currentEvent = '';
    _currentId = null;
    _dataLines.clear();

    return RealtimePushEvent(
      id: id,
      event: canonical,
      rawEvent: rawEvent.isEmpty ? canonical : rawEvent,
      rawData: rawData,
      jsonData: parsedJson,
      receivedAt: now ?? DateTime.now(),
    );
  }

  void resetFrame() {
    _lineCarry = '';
    _currentEvent = '';
    _currentId = null;
    _dataLines.clear();
  }
}

typedef SseHttpClientFactory = http.Client Function();
typedef SseBackoffCalculator = Duration Function(int attempt);

/// 基于 package:http 流式连接 (/api/v1/realtime/stream) 的企业级实时 SSE 推送客户端
class RealtimeSseService {
  static const String primaryStreamPath = '/api/v1/realtime/stream';
  static const String fallbackStreamPath = '/api/v1/stream/events';

  static final RealtimeSseService _instance = RealtimeSseService._internal();
  factory RealtimeSseService() => _instance;
  RealtimeSseService._internal()
      : _clientFactory = http.Client.new,
        _baseUrlProvider = (() => ApiService().currentGateway.baseUrl),
        _authTokenProvider = (() => ApiService().authToken),
        _isSandboxProvider = (() => ApiService().isSandboxDemoMode),
        _initialBackoff = const Duration(seconds: 1),
        _maxBackoff = const Duration(seconds: 30),
        _backoffCalculator = null,
        _maxReconnectAttempts = null;

  /// 独立实例化入口，便于单元测试注入自定义流式 Client 与退避策略
  RealtimeSseService.detached({
    required SseHttpClientFactory clientFactory,
    required String Function() baseUrlProvider,
    String? Function()? authTokenProvider,
    bool Function()? isSandboxProvider,
    Duration initialBackoff = const Duration(milliseconds: 200),
    Duration maxBackoff = const Duration(seconds: 5),
    SseBackoffCalculator? backoffCalculator,
    int? maxReconnectAttempts,
  })  : _clientFactory = clientFactory,
        _baseUrlProvider = baseUrlProvider,
        _authTokenProvider = authTokenProvider ?? (() => null),
        _isSandboxProvider = isSandboxProvider ?? (() => false),
        _initialBackoff = initialBackoff,
        _maxBackoff = maxBackoff,
        _backoffCalculator = backoffCalculator,
        _maxReconnectAttempts = maxReconnectAttempts;

  final SseHttpClientFactory _clientFactory;
  final String Function() _baseUrlProvider;
  final String? Function() _authTokenProvider;
  final bool Function() _isSandboxProvider;
  final Duration _initialBackoff;
  final Duration _maxBackoff;
  final SseBackoffCalculator? _backoffCalculator;
  final int? _maxReconnectAttempts;

  final StreamController<RealtimePushEvent> _eventController =
      StreamController<RealtimePushEvent>.broadcast();
  final ValueNotifier<RealtimeConnectionState> stateNotifier =
      ValueNotifier<RealtimeConnectionState>(RealtimeConnectionState.disconnected);
  final List<RealtimePushEvent> _recentEvents = <RealtimePushEvent>[];

  http.Client? _activeClient;
  StreamSubscription<String>? _streamSub;
  Timer? _reconnectTimer;
  String? _lastEventId;
  int _reconnectAttempt = 0;
  bool _manuallyStopped = false;
  bool _disposed = false;
  int _activeConsumers = 0;
  String _activePath = primaryStreamPath;
  DateTime? _lastConnectedAt;
  String? _lastError;

  Stream<RealtimePushEvent> get events => _eventController.stream;
  RealtimeConnectionState get connectionState => stateNotifier.value;
  bool get isConnected => connectionState == RealtimeConnectionState.connected;
  List<RealtimePushEvent> get recentEvents => List.unmodifiable(_recentEvents);
  String? get lastEventId => _lastEventId;
  int get reconnectAttempt => _reconnectAttempt;
  DateTime? get lastConnectedAt => _lastConnectedAt;
  String? get lastError => _lastError;

  /// 计算指数退避重连等待时长
  Duration computeBackoffDelay(int attempt) {
    final customCalculator = _backoffCalculator;
    if (customCalculator != null) {
      return customCalculator(attempt);
    }
    final safeAttempt = attempt < 1 ? 1 : attempt;
    final exp = pow(2, min(safeAttempt - 1, 10)).toInt();
    final ms = min(
      _initialBackoff.inMilliseconds * exp,
      _maxBackoff.inMilliseconds,
    );
    return Duration(milliseconds: ms);
  }

  /// UI 视图挂载时登记引用计数；非沙箱且存在有效令牌时自动建连
  void attachConsumer() {
    if (_disposed) return;
    _activeConsumers++;
    if (_isSandboxProvider()) {
      _setState(RealtimeConnectionState.sandboxSkipped);
      return;
    }
    final token = _authTokenProvider();
    if (token != null && token.trim().isNotEmpty) {
      if (connectionState == RealtimeConnectionState.disconnected ||
          connectionState == RealtimeConnectionState.sandboxSkipped) {
        unawaited(connect());
      }
    }
  }

  /// UI 视图卸载时回收引用计数，归零时自动断开并清理全部定时器
  void detachConsumer() {
    if (_activeConsumers > 0) {
      _activeConsumers--;
    }
    if (_activeConsumers == 0) {
      disconnect();
    }
  }

  /// 建立 SSE 实时流长连接（沙箱模式下自动跳过，绝不发起生产请求）
  Future<void> connect({String? streamPath}) async {
    if (_disposed) return;
    if (_isSandboxProvider()) {
      disconnect();
      _setState(RealtimeConnectionState.sandboxSkipped);
      return;
    }

    _manuallyStopped = false;
    _reconnectTimer?.cancel();
    _reconnectTimer = null;
    if (streamPath != null && streamPath.trim().isNotEmpty) {
      _activePath = streamPath.trim();
    } else {
      _activePath = primaryStreamPath;
    }

    await _openConnection();
  }

  Future<void> _openConnection() async {
    if (_disposed || _manuallyStopped) return;
    if (_isSandboxProvider()) {
      _setState(RealtimeConnectionState.sandboxSkipped);
      return;
    }

    _closeCurrentStream();
    _setState(
      _reconnectAttempt > 0
          ? RealtimeConnectionState.reconnecting
          : RealtimeConnectionState.connecting,
    );

    final client = _clientFactory();
    _activeClient = client;

    try {
      final base = _baseUrlProvider().trim().replaceAll(RegExp(r'/+$'), '');
      final uri = Uri.parse('$base$_activePath');
      final request = http.Request('GET', uri);
      request.headers['Accept'] = 'text/event-stream';
      request.headers['Cache-Control'] = 'no-cache';
      request.headers['X-Pacer-Client'] = 'mobile';

      final token = _authTokenProvider()?.trim();
      if (token != null && token.isNotEmpty) {
        request.headers['Authorization'] = 'Bearer $token';
      }
      if (_lastEventId != null && _lastEventId!.isNotEmpty) {
        request.headers['Last-Event-ID'] = _lastEventId!;
      }

      final response = await client.send(request);
      if (_disposed || _manuallyStopped) {
        client.close();
        return;
      }

      // 若 /api/v1/realtime/stream 返回 404/405，平滑兼容 /api/v1/stream/events
      if ((response.statusCode == 404 || response.statusCode == 405) &&
          _activePath == primaryStreamPath) {
        _activePath = fallbackStreamPath;
        _closeCurrentStream();
        await _openConnection();
        return;
      }

      if (response.statusCode < 200 || response.statusCode >= 300) {
        _lastError = 'SSE 握手失败 (HTTP ${response.statusCode})';
        _scheduleReconnect();
        return;
      }

      _reconnectAttempt = 0;
      _lastError = null;
      _lastConnectedAt = DateTime.now();
      _setState(RealtimeConnectionState.connected);

      final parser = SseEventParser();
      _streamSub = response.stream
          .transform(const Utf8Decoder(allowMalformed: true))
          .listen(
        (chunk) {
          final parsed = parser.addChunk(chunk);
          if (parser.lastEventId != null && parser.lastEventId!.isNotEmpty) {
            _lastEventId = parser.lastEventId;
          }
          for (final evt in parsed) {
            _emitEvent(evt);
          }
        },
        onError: (Object err) {
          _lastError = '实时流传输中断：$err';
          _scheduleReconnect();
        },
        onDone: () {
          final remaining = parser.flush();
          if (parser.lastEventId != null && parser.lastEventId!.isNotEmpty) {
            _lastEventId = parser.lastEventId;
          }
          for (final evt in remaining) {
            _emitEvent(evt);
          }
          if (!_manuallyStopped && !_disposed) {
            _scheduleReconnect();
          }
        },
        cancelOnError: true,
      );
    } catch (e) {
      _lastError = '实时推送连接失败：$e';
      if (!_manuallyStopped && !_disposed) {
        _scheduleReconnect();
      }
    }
  }

  void _emitEvent(RealtimePushEvent event) {
    if (_disposed) return;
    if (event.isBusinessAlert) {
      _recentEvents.insert(0, event);
      if (_recentEvents.length > 20) {
        _recentEvents.removeRange(20, _recentEvents.length);
      }
    }
    if (!_eventController.isClosed) {
      _eventController.add(event);
    }
  }

  void _scheduleReconnect() {
    _closeCurrentStream();
    if (_disposed || _manuallyStopped || _isSandboxProvider()) {
      return;
    }
    final maxAttempts = _maxReconnectAttempts;
    if (maxAttempts != null && _reconnectAttempt >= maxAttempts) {
      _setState(RealtimeConnectionState.disconnected);
      return;
    }

    _reconnectAttempt++;
    _setState(RealtimeConnectionState.reconnecting);
    final delay = computeBackoffDelay(_reconnectAttempt);
    _reconnectTimer?.cancel();
    _reconnectTimer = Timer(delay, () {
      if (!_disposed && !_manuallyStopped) {
        unawaited(_openConnection());
      }
    });
  }

  void _closeCurrentStream() {
    final sub = _streamSub;
    _streamSub = null;
    if (sub != null) {
      unawaited(sub.cancel());
    }
    final client = _activeClient;
    _activeClient = null;
    client?.close();
  }

  void _setState(RealtimeConnectionState next) {
    if (_disposed) return;
    if (stateNotifier.value != next) {
      stateNotifier.value = next;
    }
  }

  /// 主动断开实时推送流并停止一切后台重连定时器
  void disconnect() {
    _manuallyStopped = true;
    _reconnectTimer?.cancel();
    _reconnectTimer = null;
    _closeCurrentStream();
    _reconnectAttempt = 0;
    if (!_disposed) {
      _setState(
        _isSandboxProvider()
            ? RealtimeConnectionState.sandboxSkipped
            : RealtimeConnectionState.disconnected,
      );
    }
  }

  /// 彻底释放资源（仅用于独立实例或应用终止）
  Future<void> dispose() async {
    _disposed = true;
    _manuallyStopped = true;
    _reconnectTimer?.cancel();
    _reconnectTimer = null;
    final sub = _streamSub;
    _streamSub = null;
    if (sub != null) {
      await sub.cancel();
    }
    _activeClient?.close();
    _activeClient = null;
    if (!_eventController.isClosed) {
      await _eventController.close();
    }
    stateNotifier.dispose();
  }
}
