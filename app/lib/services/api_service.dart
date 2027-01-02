import 'dart:async';
import 'dart:convert';
import 'package:flutter/foundation.dart';
import 'package:http/http.dart' as http;
import '../config/app_config.dart';
import '../models/compliance_models.dart';
import '../models/governance_mobile_models.dart';
import '../models/oncall_ops_models.dart';
import 'encrypted_offline_cache_service.dart';
import 'fwpt_telemetry_service.dart';

export '../models/compliance_models.dart'
    show
        ApiException,
        BreakGlassRecord,
        StepUpStatus,
        StepUpVerifyResult,
        TicketReviewComment,
        isStepUpMfaRequiredError;
export '../models/governance_mobile_models.dart'
    show
        AiRcaEvidenceItem,
        AiRcaIndexSuggestion,
        AiRcaSummary,
        AshBlockerSessionItem,
        AshTimelineSnapshot,
        AshWaitBucket,
        ColumnBlastRadiusResult,
        ColumnImpactObject,
        DataApiDynamicFilterRule,
        DataApiDynamicQueryResult,
        DataExportApprovalItem,
        DbParamBaselineSnapshotItem,
        DbParamCompareResult,
        DbParamDiffEntry,
        DbParamViolationItem,
        EmergencyLookupResult,
        EmergencyLookupSqlGuard,
        InspectionFindingItem,
        LogicalShardGroupItem,
        LogicalShardNodeItem,
        MobileCdcPipelineItem,
        MobileDriftAlertItem,
        MobileInspectionReportItem,
        MobileOpsActionCard,
        MobilePushSubscriptionItem,
        MobilePushTestResult,
        OpsActionExecutionResult,
        OpsActionFieldSpec,
        PublishedDataApiWatchItem,
        QueryAccessApprovalItem,
        ShardRolloutWaveState,
        ShardWaveControlResult,
        SqlQualityAssertionItem,
        SqlQualitySuiteRunResult;

class GatewayLatency {
  final GatewayNode node;
  final int? latencyMs;
  final bool isAvailable;

  const GatewayLatency({
    required this.node,
    this.latencyMs,
    this.isAvailable = false,
  });
}

class ApiService {
  static final ApiService _instance = ApiService._internal();
  factory ApiService() => _instance;
  ApiService._internal();

  static const String stepUpHeaderName = 'X-Pacer-Step-Up';

  GatewayNode _currentGateway = AppConfig.gatewayNodes.first;
  String? _authToken;
  final ValueNotifier<bool> sandboxDemoModeNotifier = ValueNotifier<bool>(false);
  http.Client? _httpClientOverride;
  Duration _requestTimeout = const Duration(milliseconds: 5000);

  GatewayNode get currentGateway => _currentGateway;
  String? get authToken => _authToken;

  /// 是否显式进入本地演示沙箱模式（绝不在生产网络失败时静默自动开启）
  bool get isSandboxDemoMode => sandboxDemoModeNotifier.value;

  /// 当前是否处于企业离线隔离模式（编译期宏或服务端运行期策略）
  bool get isAirGappedMode => FwptTelemetryService.isAirGappedEffective;

  /// 仅供单元测试注入自定义 HTTP Client 与超时时间
  @visibleForTesting
  void configureForTest({
    http.Client? httpClient,
    Duration? requestTimeout,
  }) {
    _httpClientOverride = httpClient;
    if (requestTimeout != null) {
      _requestTimeout = requestTimeout;
    }
  }

  /// 重置测试注入配置
  @visibleForTesting
  void resetTestOverrides() {
    _httpClientOverride = null;
    _requestTimeout = const Duration(milliseconds: 5000);
  }

  void setAuthToken(String? token) {
    final previous = _authToken;
    _authToken = token;
    final clean = token?.trim() ?? '';
    if (clean.isEmpty) {
      if (previous != null && previous.trim().isNotEmpty) {
        unawaited(EncryptedOfflineCacheService().purgeAll());
      }
    } else if (EncryptedOfflineCacheService().isTokenExpired(clean)) {
      unawaited(EncryptedOfflineCacheService().purgeAll());
    }
  }

  void switchGateway(GatewayNode node) {
    _currentGateway = node;
    debugPrint('已切换主网关节点至: ${node.name} (${node.baseUrl})');
  }

  /// 仅允许通过登录页显式按钮进入本地演示沙箱；离线隔离模式下强制禁用
  bool enterSandboxDemoMode({bool? airGappedOverride}) {
    final airGapped = airGappedOverride ?? isAirGappedMode;
    if (airGapped) {
      sandboxDemoModeNotifier.value = false;
      return false;
    }
    sandboxDemoModeNotifier.value = true;
    return true;
  }

  /// 退出本地演示沙箱模式，恢复真实生产接口请求
  void exitSandboxDemoMode() {
    if (sandboxDemoModeNotifier.value) {
      sandboxDemoModeNotifier.value = false;
    }
  }

  Future<http.Response> _performGet(Uri uri, {Map<String, String>? headers}) {
    final client = _httpClientOverride;
    if (client != null) {
      return client.get(uri, headers: headers);
    }
    return http.get(uri, headers: headers);
  }

  Future<http.Response> _performPost(
    Uri uri, {
    Map<String, String>? headers,
    Object? body,
  }) {
    final client = _httpClientOverride;
    if (client != null) {
      return client.post(uri, headers: headers, body: body);
    }
    return http.post(uri, headers: headers, body: body);
  }

  Future<http.Response> _performHead(Uri uri) {
    final client = _httpClientOverride;
    if (client != null) {
      return client.head(uri);
    }
    return http.head(uri);
  }

  Map<String, String> _getHeaders({Map<String, String>? extraHeaders}) {
    final headers = <String, String>{
      'Content-Type': 'application/json; charset=UTF-8',
      'Accept': 'application/json',
      'X-Pacer-Client': 'mobile',
      'X-Client-Platform': 'Pacer-Mobile',
      'X-Client-Version': AppConfig.appVersion,
    };
    if (_authToken != null && _authToken!.isNotEmpty) {
      headers['Authorization'] = 'Bearer $_authToken';
    }
    if (extraHeaders != null) {
      extraHeaders.forEach((key, value) {
        if (value.trim().isNotEmpty) {
          headers[key] = value.trim();
        }
      });
    }
    return headers;
  }

  dynamic _parseGatewayResponse(http.Response response, GatewayNode node) {
    final rawText = utf8.decode(response.bodyBytes).trim();
    dynamic decoded;
    if (rawText.isNotEmpty) {
      try {
        decoded = jsonDecode(rawText);
      } catch (_) {
        decoded = null;
      }
    }

    if (response.statusCode >= 200 && response.statusCode < 300) {
      if (node.baseUrl != _currentGateway.baseUrl) {
        _currentGateway = node; // 自动转移
      }
      if (decoded is Map<String, dynamic> && decoded.containsKey('code')) {
        final code = decoded['code']?.toString().trim() ?? '';
        if (code.isNotEmpty && code != '00000' && code != '0' && code != '200') {
          throw ApiException(
            code: code,
            message: (decoded['message'] ?? decoded['msg'] ?? '请求处理失败').toString(),
            statusCode: response.statusCode,
          );
        }
        if (decoded.containsKey('data')) {
          return decoded['data'];
        }
      }
      return decoded;
    }

    if (response.statusCode == 401) {
      unawaited(EncryptedOfflineCacheService().purgeAll());
    }

    // 4xx 结构化业务异常（如 A0428 二次身份核验拦截、A0403 越权拦截、A0400 校验错误）直接抛出
    if (response.statusCode >= 400 &&
        response.statusCode < 500 &&
        decoded is Map<String, dynamic> &&
        (decoded.containsKey('code') ||
            decoded.containsKey('message') ||
            decoded.containsKey('msg'))) {
      final code = (decoded['code'] ?? 'HTTP_${response.statusCode}').toString();
      final msg =
          (decoded['message'] ?? decoded['msg'] ?? '请求被拒绝 (${response.statusCode})')
              .toString();
      throw ApiException(
        code: code,
        message: msg,
        statusCode: response.statusCode,
      );
    }

    throw _GatewayRetryException('HTTP ${response.statusCode}');
  }

  /// 拉取服务端公开安全配置，若启用企业离线隔离模式（airGappedMode=true）立即阻断一切外部遥测
  Future<void> syncServerPublicConfig() async {
    try {
      final resp = await get('/api/v1/auth/public-config');
      if (resp is Map && resp['airGappedMode'] == true) {
        FwptTelemetryService.setAirGappedRuntime(true);
      }
    } catch (_) {
      // 网络暂不可达时保持现有编译期离线策略
    }
  }

  /// 测试单个网关节点的连通延迟 (ms)
  Future<GatewayLatency> pingGateway(GatewayNode node) async {
    final stopwatch = Stopwatch()..start();
    try {
      final url = Uri.parse('${node.baseUrl}/api/v1/health');
      final response =
          await _performGet(url).timeout(const Duration(milliseconds: 3500));
      stopwatch.stop();
      if (response.statusCode >= 200 && response.statusCode < 500) {
        return GatewayLatency(
          node: node,
          latencyMs: stopwatch.elapsedMilliseconds,
          isAvailable: true,
        );
      }
    } catch (_) {
      // 备用方式：如果 /api/v1/health 不通，尝试根路径探测
      try {
        final rootUrl = Uri.parse(node.baseUrl);
        final rootResp = await _performHead(rootUrl)
            .timeout(const Duration(milliseconds: 2500));
        stopwatch.stop();
        if (rootResp.statusCode < 500) {
          return GatewayLatency(
            node: node,
            latencyMs: stopwatch.elapsedMilliseconds,
            isAvailable: true,
          );
        }
      } catch (_) {}
    }
    stopwatch.stop();
    return GatewayLatency(
      node: node,
      latencyMs: null,
      isAvailable: false,
    );
  }

  /// 三网自适应诊断：并行探测所有网关节点（不可达时绝不静默切换为模拟/沙箱模式）
  Future<List<GatewayLatency>> probeAllGateways() async {
    final futures =
        AppConfig.gatewayNodes.map((node) => pingGateway(node)).toList();
    final results = await Future.wait(futures);

    // 如果当前选中的网关不可用，自动切换到第一个可用节点
    final available = results.where((r) => r.isAvailable).toList();
    if (available.isNotEmpty) {
      final currentStillOk =
          available.any((r) => r.node.baseUrl == _currentGateway.baseUrl);
      if (!currentStillOk) {
        // 按延迟从低到高排序，自动选择最快节点
        available.sort(
          (a, b) => (a.latencyMs ?? 9999).compareTo(b.latencyMs ?? 9999),
        );
        switchGateway(available.first.node);
      }
    }
    return results;
  }

  /// 通用 GET 请求，集成多节点故障转移，失败时明确抛出真实错误（严禁静默降级为演示数据）
  Future<dynamic> get(
    String path, {
    Map<String, String>? extraHeaders,
  }) async {
    if (isSandboxDemoMode) {
      throw const ApiException(
        code: 'SANDBOX_DEMO_MODE',
        message: '当前处于演示沙箱模式（非生产真实数据），已隔离生产网络请求',
      );
    }

    // 优先尝试当前网关
    final nodesToTry = [
      _currentGateway,
      ...AppConfig.gatewayNodes
          .where((n) => n.baseUrl != _currentGateway.baseUrl),
    ];

    Object? lastError;
    for (var node in nodesToTry) {
      try {
        final uri = Uri.parse('${node.baseUrl}$path');
        final response = await _performGet(
          uri,
          headers: _getHeaders(extraHeaders: extraHeaders),
        ).timeout(_requestTimeout);
        return _parseGatewayResponse(response, node);
      } on ApiException {
        rethrow;
      } catch (e) {
        lastError = e;
        debugPrint('网关 ${node.name} 请求异常: $e，尝试备用节点...');
      }
    }

    throw ApiException(
      code: 'NETWORK_UNREACHABLE',
      message: '无法连接生产服务网关（${lastError ?? '请求超时'}），请检查网络连通性或网关配置',
    );
  }

  /// 通用 POST 请求（支持附加安全核验请求头如 X-Pacer-Step-Up，失败时直接暴露真实错误）
  Future<dynamic> post(
    String path,
    Map<String, dynamic> body, {
    Map<String, String>? extraHeaders,
  }) async {
    if (isSandboxDemoMode) {
      throw const ApiException(
        code: 'SANDBOX_DEMO_MODE',
        message: '当前处于演示沙箱模式（非生产真实数据），已隔离生产网络请求',
      );
    }

    final nodesToTry = [
      _currentGateway,
      ...AppConfig.gatewayNodes
          .where((n) => n.baseUrl != _currentGateway.baseUrl),
    ];

    Object? lastError;
    for (var node in nodesToTry) {
      try {
        final uri = Uri.parse('${node.baseUrl}$path');
        final response = await _performPost(
          uri,
          headers: _getHeaders(extraHeaders: extraHeaders),
          body: jsonEncode(body),
        ).timeout(_requestTimeout + const Duration(milliseconds: 1000));
        return _parseGatewayResponse(response, node);
      } on ApiException {
        rethrow;
      } catch (e) {
        lastError = e;
        debugPrint('网关 ${node.name} 请求异常: $e');
      }
    }

    throw ApiException(
      code: 'NETWORK_UNREACHABLE',
      message: '生产网关请求失败或超时（${lastError ?? '连接超时'}），操作未提交，请重试',
    );
  }

  // =========================================================================
  // P2 / P3 企业级协同评审、Step-Up 二次核验与双人应急破窗 API
  // =========================================================================

  /// 查询工单 SQL 行级评审批注列表
  Future<List<TicketReviewComment>> fetchTicketReviewComments(
    String ticketId,
  ) async {
    final resp = await get('/api/v1/ticket/$ticketId/review-comments');
    if (resp is List) {
      return resp
          .whereType<Map>()
          .map((item) => TicketReviewComment.fromJson(Map<String, dynamic>.from(item)))
          .toList();
    }
    if (resp is Map && resp['data'] is List) {
      return (resp['data'] as List)
          .whereType<Map>()
          .map((item) => TicketReviewComment.fromJson(Map<String, dynamic>.from(item)))
          .toList();
    }
    return [];
  }

  /// 新增 SQL 行级评审批注
  Future<TicketReviewComment> addTicketReviewComment(
    String ticketId,
    int lineNumber,
    String content, {
    int? endLineNumber,
    int? revisionNo,
  }) async {
    final payload = <String, dynamic>{
      'lineNumber': lineNumber,
      'content': content.trim(),
    };
    if (endLineNumber != null) {
      payload['endLineNumber'] = endLineNumber;
    }
    if (revisionNo != null) {
      payload['revisionNo'] = revisionNo;
    }
    final resp = await post('/api/v1/ticket/$ticketId/review-comments', payload);
    if (resp is Map) {
      return TicketReviewComment.fromJson(Map<String, dynamic>.from(resp));
    }
    throw const ApiException(code: 'A0500', message: '创建行级批注返回格式异常');
  }

  /// 标记或重新打开 SQL 行级评审批注
  Future<TicketReviewComment> resolveTicketReviewComment(
    String ticketId,
    int commentId,
    bool resolved,
  ) async {
    final resp = await post(
      '/api/v1/ticket/$ticketId/review-comments/$commentId/resolve',
      {'resolved': resolved},
    );
    if (resp is Map) {
      return TicketReviewComment.fromJson(Map<String, dynamic>.from(resp));
    }
    throw const ApiException(code: 'A0500', message: '更新批注状态返回格式异常');
  }

  /// 获取当前用户的二次身份核验策略状态及 2FA 绑定情况
  Future<StepUpStatus> fetchStepUpStatus() async {
    final resp = await get('/api/v1/compliance/step-up/status');
    if (resp is Map) {
      return StepUpStatus.fromJson(Map<String, dynamic>.from(resp));
    }
    return const StepUpStatus();
  }

  /// 提交动态口令或密码回退完成二次身份核验，签发短期 X-Pacer-Step-Up 令牌
  Future<StepUpVerifyResult> verifyStepUpMfa(
    String actionCode,
    String targetRef, {
    String? totpCode,
    String? passwordFallback,
  }) async {
    final payload = <String, dynamic>{
      'actionCode': actionCode,
      'targetRef': targetRef,
    };
    if (totpCode != null && totpCode.trim().isNotEmpty) {
      payload['totpCode'] = totpCode.trim();
    }
    if (passwordFallback != null && passwordFallback.trim().isNotEmpty) {
      payload['passwordFallback'] = passwordFallback.trim();
    }
    final resp = await post('/api/v1/compliance/step-up/verify', payload);
    if (resp is Map) {
      final result = StepUpVerifyResult.fromJson(Map<String, dynamic>.from(resp));
      if (result.stepUpToken.isEmpty) {
        throw const ApiException(code: 'A0500', message: '未获取到有效的二次核验令牌');
      }
      return result;
    }
    throw const ApiException(code: 'A0500', message: '二次身份核验返回格式异常');
  }

  /// 审批工单（支持携带可选 X-Pacer-Step-Up 令牌头）
  Future<dynamic> approveTicket(
    String ticketId, {
    String executionMode = 'IMMEDIATE',
    String? scheduledTime,
    int batchSize = 1000,
    int intervalMs = 20,
    String? comment,
    String? stepUpToken,
  }) async {
    final headers = (stepUpToken != null && stepUpToken.trim().isNotEmpty)
        ? {stepUpHeaderName: stepUpToken.trim()}
        : null;
    return post(
      '/api/v1/ticket/$ticketId/approve',
      {
        'executionMode': executionMode,
        'scheduledTime': scheduledTime,
        'batchSize': batchSize,
        'intervalMs': intervalMs,
        'comment': comment ?? '同意执行，已配置 Pacer 微批步态',
      },
      extraHeaders: headers,
    );
  }

  /// 立即触发待执行工单流式执行（支持携带可选 X-Pacer-Step-Up 令牌头）
  Future<dynamic> executeNow(
    String ticketId, {
    String? stepUpToken,
  }) async {
    final headers = (stepUpToken != null && stepUpToken.trim().isNotEmpty)
        ? {stepUpHeaderName: stepUpToken.trim()}
        : null;
    return post(
      '/api/v1/ticket/$ticketId/execute-now',
      const {},
      extraHeaders: headers,
    );
  }

  /// 查询双人应急破窗台账列表
  Future<List<BreakGlassRecord>> fetchBreakGlassRecords({String? status}) async {
    final query = (status != null && status.trim().isNotEmpty)
        ? '?status=${Uri.encodeQueryComponent(status.trim())}'
        : '';
    final resp = await get('/api/v1/break-glass/records$query');
    if (resp is List) {
      return resp
          .whereType<Map>()
          .map((item) => BreakGlassRecord.fromJson(Map<String, dynamic>.from(item)))
          .toList();
    }
    if (resp is Map && resp['data'] is List) {
      return (resp['data'] as List)
          .whereType<Map>()
          .map((item) => BreakGlassRecord.fromJson(Map<String, dynamic>.from(item)))
          .toList();
    }
    return [];
  }

  /// 第二复核人输入确认码与可选 2FA 动态口令，联合激活应急破窗窗口
  Future<BreakGlassRecord> confirmBreakGlass(
    int recordId,
    String confirmCode, {
    String? totpCode,
  }) async {
    final payload = <String, dynamic>{
      'confirmCode': confirmCode.trim(),
    };
    if (totpCode != null && totpCode.trim().isNotEmpty) {
      payload['coApproverTotpCode'] = totpCode.trim();
    }
    final resp = await post('/api/v1/break-glass/$recordId/confirm', payload);
    if (resp is Map) {
      return BreakGlassRecord.fromJson(Map<String, dynamic>.from(resp));
    }
    throw const ApiException(code: 'A0500', message: '联合确认破窗返回格式异常');
  }

  /// 提交 24 小时强制事后复盘补审
  Future<BreakGlassRecord> submitBreakGlassPostReview(
    int recordId,
    String reviewNotes,
    String rootCause,
    bool verifiedOk,
  ) async {
    final resp = await post('/api/v1/break-glass/$recordId/post-review', {
      'reviewNotes': reviewNotes.trim(),
      'rootCause': rootCause.trim(),
      'verifiedOk': verifiedOk,
    });
    if (resp is Map) {
      return BreakGlassRecord.fromJson(Map<String, dynamic>.from(resp));
    }
    throw const ApiException(code: 'A0500', message: '提交事后补审返回格式异常');
  }

  // =========================================================================
  // P5 值班应急运维：活跃/阻塞会话查杀（MFA Step-Up）与慢 SQL 智能索引诊断
  // =========================================================================

  /// 查询目标实例当前活跃及阻塞会话列表
  Future<List<DbSessionItem>> fetchInstanceSessions(int instanceId) async {
    final resp = await get('/api/v1/instance/$instanceId/sessions');
    if (resp is List) {
      return resp
          .whereType<Map>()
          .map((item) => DbSessionItem.fromJson(Map<String, dynamic>.from(item)))
          .toList();
    }
    if (resp is Map && resp['data'] is List) {
      return (resp['data'] as List)
          .whereType<Map>()
          .map((item) => DbSessionItem.fromJson(Map<String, dynamic>.from(item)))
          .toList();
    }
    return [];
  }

  /// 携带二次身份核验令牌 (X-Pacer-Step-Up) 强杀指定数据库会话进程
  Future<void> killInstanceSession(
    int instanceId,
    int sessionId, {
    String? stepUpToken,
  }) async {
    final headers = (stepUpToken != null && stepUpToken.trim().isNotEmpty)
        ? {stepUpHeaderName: stepUpToken.trim()}
        : null;
    await post(
      '/api/v1/instance/$instanceId/sessions/$sessionId/kill',
      const {},
      extraHeaders: headers,
    );
  }

  /// 查询目标实例 Top 慢查询指纹与耗时排行
  Future<List<SlowQueryItem>> fetchSlowQueries(
    int instanceId, {
    String? dbName,
    int limit = 30,
  }) async {
    final params = <String>[
      'instanceId=$instanceId',
      'limit=$limit',
    ];
    if (dbName != null && dbName.trim().isNotEmpty) {
      params.add('dbName=${Uri.encodeQueryComponent(dbName.trim())}');
    }
    final resp = await get('/api/v1/slow-query/analyze?${params.join('&')}');
    if (resp is Map && resp['items'] is List) {
      return (resp['items'] as List)
          .whereType<Map>()
          .map((item) => SlowQueryItem.fromJson(Map<String, dynamic>.from(item)))
          .toList();
    }
    if (resp is List) {
      return resp
          .whereType<Map>()
          .map((item) => SlowQueryItem.fromJson(Map<String, dynamic>.from(item)))
          .toList();
    }
    return [];
  }

  /// 调用智能基数感知索引建议引擎生成可执行 CREATE INDEX DDL
  Future<IndexAdvisorResult> analyzeSlowQueryIndex(
    int instanceId,
    String sqlText, {
    String? dbName,
  }) async {
    final payload = <String, dynamic>{
      'instanceId': instanceId,
      'sqlText': sqlText,
    };
    if (dbName != null && dbName.trim().isNotEmpty) {
      payload['dbName'] = dbName.trim();
    }
    final resp = await post('/api/v1/slow-query/index-advisor', payload);
    if (resp is Map) {
      return IndexAdvisorResult.fromJson(Map<String, dynamic>.from(resp));
    }
    throw const ApiException(code: 'A0500', message: '智能索引诊断返回格式异常');
  }

  // =========================================================================
  // P6 移动治理与应急台：库表权限/导出审批、受控脱敏点查、健康巡检与漂移告警
  // =========================================================================

  Future<dynamic> _getWithAliasFallback(
    String primaryPath,
    String fallbackPath,
  ) async {
    try {
      return await get(primaryPath);
    } on ApiException catch (e) {
      if (e.statusCode == 404 || e.statusCode == 405) {
        return get(fallbackPath);
      }
      rethrow;
    } catch (_) {
      return get(fallbackPath);
    }
  }

  Future<dynamic> _postWithAliasFallback(
    String primaryPath,
    String fallbackPath,
    Map<String, dynamic> body,
  ) async {
    try {
      return await post(primaryPath, body);
    } on ApiException catch (e) {
      if (e.statusCode == 404 || e.statusCode == 405) {
        return post(fallbackPath, body);
      }
      rethrow;
    } catch (_) {
      return post(fallbackPath, body);
    }
  }

  /// 查询临时库表查询权限申请列表（兼容 /api/v1/query-access 与 /api/v1/query-access/list）
  Future<List<QueryAccessApprovalItem>> fetchQueryAccessApprovals({
    String? status,
    bool onlyMine = false,
  }) async {
    final params = <String>['onlyMine=$onlyMine'];
    if (status != null && status.trim().isNotEmpty) {
      params.add('status=${Uri.encodeQueryComponent(status.trim())}');
    }
    final qs = '?${params.join('&')}';
    final resp = await _getWithAliasFallback(
      '/api/v1/query-access$qs',
      '/api/v1/query-access/list$qs',
    );
    return _extractList(resp)
        .map((item) => QueryAccessApprovalItem.fromJson(item))
        .toList();
  }

  /// 审批通过临时库表查询权限申请
  Future<QueryAccessApprovalItem> approveQueryAccess(
    int requestId, {
    String? comment,
  }) async {
    final resp = await post(
      '/api/v1/query-access/$requestId/approve',
      {'comment': (comment != null && comment.trim().isNotEmpty) ? comment.trim() : '同意临时查询授权'},
    );
    if (resp is Map) {
      return QueryAccessApprovalItem.fromJson(Map<String, dynamic>.from(resp));
    }
    throw const ApiException(code: 'A0500', message: '审批查询权限返回格式异常');
  }

  /// 驳回临时库表查询权限申请
  Future<QueryAccessApprovalItem> rejectQueryAccess(
    int requestId,
    String comment,
  ) async {
    final trimmed = comment.trim();
    if (trimmed.isEmpty) {
      throw const ApiException(code: 'A0400', message: '请填写驳回原因');
    }
    final resp = await post(
      '/api/v1/query-access/$requestId/reject',
      {'comment': trimmed},
    );
    if (resp is Map) {
      return QueryAccessApprovalItem.fromJson(Map<String, dynamic>.from(resp));
    }
    throw const ApiException(code: 'A0500', message: '驳回查询权限返回格式异常');
  }

  /// 查询异步数据导出工单列表（兼容 /api/v1/data-export 与 /api/v1/data-export/list）
  Future<List<DataExportApprovalItem>> fetchDataExportApprovals({
    String? status,
    bool onlyMine = false,
  }) async {
    final params = <String>['onlyMine=$onlyMine'];
    if (status != null && status.trim().isNotEmpty) {
      params.add('status=${Uri.encodeQueryComponent(status.trim())}');
    }
    final qs = '?${params.join('&')}';
    final resp = await _getWithAliasFallback(
      '/api/v1/data-export$qs',
      '/api/v1/data-export/list$qs',
    );
    return _extractList(resp)
        .map((item) => DataExportApprovalItem.fromJson(item))
        .toList();
  }

  /// 审批通过异步数据导出工单并启动后台脱敏导出
  Future<DataExportApprovalItem> approveDataExport(
    int taskId, {
    String? comment,
  }) async {
    final resp = await post(
      '/api/v1/data-export/$taskId/approve',
      {'comment': (comment != null && comment.trim().isNotEmpty) ? comment.trim() : '同意受控脱敏导出'},
    );
    if (resp is Map) {
      return DataExportApprovalItem.fromJson(Map<String, dynamic>.from(resp));
    }
    throw const ApiException(code: 'A0500', message: '审批导出工单返回格式异常');
  }

  /// 驳回异步数据导出工单
  Future<DataExportApprovalItem> rejectDataExport(
    int taskId,
    String comment,
  ) async {
    final trimmed = comment.trim();
    if (trimmed.isEmpty) {
      throw const ApiException(code: 'A0400', message: '请填写驳回原因');
    }
    final resp = await post(
      '/api/v1/data-export/$taskId/reject',
      {'comment': trimmed},
    );
    if (resp is Map) {
      return DataExportApprovalItem.fromJson(Map<String, dynamic>.from(resp));
    }
    throw const ApiException(code: 'A0500', message: '驳回导出工单返回格式异常');
  }

  /// 查询实例下可用数据库列表（用于移动端应急点查库名联动）
  Future<List<String>> fetchInstanceDatabases(int instanceId) async {
    final resp = await get('/api/v1/instance/$instanceId/databases');
    if (resp is List) {
      return resp.map((e) => e.toString().trim()).where((s) => s.isNotEmpty).toList();
    }
    if (resp is Map && resp['data'] is List) {
      return (resp['data'] as List)
          .map((e) => e.toString().trim())
          .where((s) => s.isNotEmpty)
          .toList();
    }
    return [];
  }

  /// 查询指定数据库下的数据表清单（用于移动端应急点查表名联动）
  Future<List<String>> fetchDatabaseTables(int instanceId, String dbName) async {
    final encodedDb = Uri.encodeComponent(dbName.trim());
    final resp = await get('/api/v1/instance/$instanceId/databases/$encodedDb/tables');
    final rawList = resp is List
        ? resp
        : (resp is Map && resp['data'] is List ? resp['data'] as List : const []);
    final tables = <String>[];
    for (final item in rawList) {
      if (item is String && item.trim().isNotEmpty) {
        tables.add(item.trim());
      } else if (item is Map) {
        final name = (item['tableName'] ?? item['name'] ?? '').toString().trim();
        if (name.isNotEmpty) tables.add(name);
      }
    }
    return tables;
  }

  /// 执行受控脱敏应急点查：
  /// 客户端侧先通过 EmergencyLookupSqlGuard 强制校验单条只读 SELECT 且 LIMIT <= 20，
  /// 再交由服务端执行 AST 动态脱敏与行配额管控（兼容 /api/v1/ticket/query 与 /api/v1/query/execute）。
  Future<EmergencyLookupResult> executeEmergencyReadOnlyQuery({
    required int instanceId,
    required String dbName,
    required String sql,
    int limit = EmergencyLookupSqlGuard.maxEmergencyRows,
  }) async {
    final clampedLimit = limit.clamp(1, EmergencyLookupSqlGuard.maxEmergencyRows);
    final guardedSql = EmergencyLookupSqlGuard.enforceReadOnlySelectLimit(
      sql,
      maxRows: clampedLimit,
    );
    final payload = <String, dynamic>{
      'instanceId': instanceId,
      'dbName': dbName.trim(),
      'sql': guardedSql,
      'limit': clampedLimit,
      'page': 1,
      'pageSize': clampedLimit,
    };
    final resp = await _postWithAliasFallback(
      '/api/v1/ticket/query',
      '/api/v1/query/execute',
      payload,
    );
    if (resp is Map) {
      return EmergencyLookupResult.fromJson(Map<String, dynamic>.from(resp));
    }
    throw const ApiException(code: 'A0500', message: '应急点查返回格式异常');
  }

  /// 查询纳管实例健康巡检报告列表
  Future<List<MobileInspectionReportItem>> fetchInspectionReports({
    int? instanceId,
    int limit = 20,
  }) async {
    final params = <String>['limit=$limit'];
    if (instanceId != null) {
      params.add('instanceId=$instanceId');
    }
    final resp = await get('/api/v1/inspection/reports?${params.join('&')}');
    return _extractList(resp)
        .map((item) => MobileInspectionReportItem.fromJson(item))
        .toList();
  }

  /// 触发目标实例实时健康巡检并返回最新报告
  Future<MobileInspectionReportItem> generateInspectionReport(int instanceId) async {
    final resp = await post(
      '/api/v1/inspection/generate?instanceId=$instanceId',
      {'instanceId': instanceId},
    );
    if (resp is Map) {
      return MobileInspectionReportItem.fromJson(Map<String, dynamic>.from(resp));
    }
    throw const ApiException(code: 'A0500', message: '生成健康巡检报告返回格式异常');
  }

  /// 查询表结构漂移巡检告警记录列表
  Future<List<MobileDriftAlertItem>> fetchSchemaDriftRecords({
    int? baselineId,
    int limit = 30,
  }) async {
    final params = <String>['limit=$limit'];
    if (baselineId != null) {
      params.add('baselineId=$baselineId');
    }
    final resp = await get('/api/v1/schema-drift/records?${params.join('&')}');
    return _extractList(resp)
        .map((item) => MobileDriftAlertItem.fromJson(item))
        .toList();
  }

  // =========================================================================
  // P7 生物识别 / Passkey 二次核验、CDC 延迟告警、零 SQL 运营卡片与 AI RCA 摘要
  // =========================================================================

  /// 提交原生生物识别核验凭据换取短期 X-Pacer-Step-Up 令牌
  Future<StepUpVerifyResult> verifyStepUpBiometric({
    required String actionCode,
    required String targetRef,
    required String biometricProof,
  }) async {
    final resp = await post('/api/v1/compliance/step-up/verify', {
      'actionCode': actionCode,
      'targetRef': targetRef,
      'verifyMethod': 'BIOMETRIC',
      'biometricProof': biometricProof,
    });
    if (resp is Map) {
      final result = StepUpVerifyResult.fromJson(Map<String, dynamic>.from(resp));
      if (result.stepUpToken.isEmpty) {
        throw const ApiException(code: 'A0500', message: '未获取到有效的生物核验令牌');
      }
      return result;
    }
    throw const ApiException(code: 'A0500', message: '生物识别核验返回格式异常');
  }

  /// 获取通行密钥断言挑战选项（优先 /api/v1/auth/passkey/assertion/options，自动兼容 /api/v1/compliance/passkey/step-up/options）
  Future<Map<String, dynamic>> fetchPasskeyAssertionOptions({
    required String actionCode,
    required String targetRef,
  }) async {
    final resp = await _postWithAliasFallback(
      '/api/v1/auth/passkey/assertion/options',
      '/api/v1/compliance/passkey/step-up/options',
      {
        'actionCode': actionCode,
        'targetRef': targetRef,
      },
    );
    if (resp is Map) {
      return Map<String, dynamic>.from(resp);
    }
    throw const ApiException(code: 'A0500', message: '通行密钥挑战选项返回格式异常');
  }

  /// 验签通行密钥断言并签发短期 X-Pacer-Step-Up 令牌（优先 /api/v1/auth/passkey/assertion/verify）
  Future<StepUpVerifyResult> verifyPasskeyAssertion({
    required String actionCode,
    required String targetRef,
    required Map<String, dynamic> assertion,
  }) async {
    final payload = <String, dynamic>{
      ...assertion,
      'actionCode': actionCode,
      'targetRef': targetRef,
    };
    final resp = await _postWithAliasFallback(
      '/api/v1/auth/passkey/assertion/verify',
      '/api/v1/compliance/passkey/step-up/verify',
      payload,
    );
    if (resp is Map) {
      final result = StepUpVerifyResult.fromJson(Map<String, dynamic>.from(resp));
      if (result.stepUpToken.isEmpty) {
        throw const ApiException(code: 'A0500', message: '通行密钥核验未返回有效令牌');
      }
      return result;
    }
    throw const ApiException(code: 'A0500', message: '通行密钥验签返回格式异常');
  }

  /// 查询 CDC 流式同步链路与延迟告警状态 (/api/v1/platform-parity/cdc/pipelines)
  Future<List<MobileCdcPipelineItem>> fetchCdcPipelines({
    int? instanceId,
  }) async {
    final query = instanceId != null ? '?instanceId=$instanceId' : '';
    final resp = await get('/api/v1/platform-parity/cdc/pipelines$query');
    return _extractList(resp)
        .map((item) => MobileCdcPipelineItem.fromJson(item))
        .toList();
  }

  /// 查询可用运营零 SQL 快捷操作卡片 (/api/v1/platform-parity/action-cards)
  Future<List<MobileOpsActionCard>> fetchOpsActionCards({
    String? category,
  }) async {
    final query = (category != null && category.trim().isNotEmpty)
        ? '?category=${Uri.encodeQueryComponent(category.trim())}'
        : '';
    final resp = await get('/api/v1/platform-parity/action-cards$query');
    return _extractList(resp)
        .map((item) => MobileOpsActionCard.fromJson(item))
        .where((card) => card.enabled)
        .toList();
  }

  /// 执行运营零 SQL 快捷操作卡片（参数严格走服务端绑定，零拼接注入风险）
  Future<OpsActionExecutionResult> executeOpsActionCard(
    int cardId,
    Map<String, dynamic> params,
  ) async {
    final resp = await post(
      '/api/v1/platform-parity/action-cards/$cardId/execute',
      {
        'params': params,
        'parameters': params,
      },
    );
    if (resp is Map) {
      return OpsActionExecutionResult.fromJson(Map<String, dynamic>.from(resp));
    }
    throw const ApiException(code: 'A0500', message: '快捷操作卡片执行返回格式异常');
  }

  /// 发起 AI 排障只读工具链根因诊断摘要 (/api/v1/ai/agent/diagnose)
  Future<AiRcaSummary> runAiRcaDiagnosis({
    required int instanceId,
    String? dbName,
    String? sql,
    String? question,
  }) async {
    final payload = <String, dynamic>{
      'instanceId': instanceId,
      if (dbName != null && dbName.trim().isNotEmpty) 'dbName': dbName.trim(),
      if (sql != null && sql.trim().isNotEmpty) 'sql': sql.trim(),
      if (question != null && question.trim().isNotEmpty)
        'question': question.trim(),
    };
    final resp = await post('/api/v1/ai/agent/diagnose', payload);
    if (resp is Map) {
      return AiRcaSummary.fromJson(Map<String, dynamic>.from(resp));
    }
    throw const ApiException(code: 'A0500', message: 'AI 排障诊断返回格式异常');
  }

  // =========================================================================
  // P8 Next-Gen 移动治理增强：字段爆炸半径、SQL 质量断言、内核参数漂移与离线推送网关
  // =========================================================================

  /// 评估变更 SQL 的字段级下游血缘爆炸半径 (/api/v1/nextgen-gov/lineage/impact-radius)
  Future<ColumnBlastRadiusResult> analyzeColumnBlastRadius({
    required int instanceId,
    required String dbName,
    required String sql,
    String? tableName,
  }) async {
    final payload = <String, dynamic>{
      'instanceId': instanceId,
      'dbName': dbName.trim(),
      'ddlSql': sql,
      'sql': sql,
      'sqlText': sql,
      if (tableName != null && tableName.trim().isNotEmpty)
        'tableName': tableName.trim(),
    };
    final resp = await post('/api/v1/nextgen-gov/lineage/impact-radius', payload);
    if (resp is Map) {
      return ColumnBlastRadiusResult.fromJson(Map<String, dynamic>.from(resp));
    }
    throw const ApiException(code: 'A0500', message: '字段级爆炸半径评估返回格式异常');
  }

  /// 查询已配置的 SQL 业务质量断言规则列表 (/api/v1/nextgen-gov/quality-assertions)
  Future<List<SqlQualityAssertionItem>> fetchSqlQualityAssertions({
    int? instanceId,
    String? dbName,
    String? suiteName,
    bool? bindToTicketExecution,
  }) async {
    final params = <String>[];
    if (instanceId != null) params.add('instanceId=$instanceId');
    if (dbName != null && dbName.trim().isNotEmpty) {
      params.add('dbName=${Uri.encodeQueryComponent(dbName.trim())}');
    }
    if (suiteName != null && suiteName.trim().isNotEmpty) {
      params.add('suiteName=${Uri.encodeQueryComponent(suiteName.trim())}');
    }
    if (bindToTicketExecution != null) {
      params.add('onlyTicketBound=$bindToTicketExecution');
      params.add('bindToTicketExecution=$bindToTicketExecution');
    }
    final qs = params.isEmpty ? '' : '?${params.join('&')}';
    final resp = await get('/api/v1/nextgen-gov/quality-assertions$qs');
    return _extractList(resp)
        .map((item) => SqlQualityAssertionItem.fromJson(item))
        .toList();
  }

  /// 执行 SQL 业务质量断言套件并返回校验结果 (/api/v1/nextgen-gov/quality-assertions/run-suite)
  Future<SqlQualitySuiteRunResult> runSqlQualityAssertionSuite({
    required int instanceId,
    String? dbName,
    String? suiteName,
    List<int>? assertionIds,
    int? ticketId,
  }) async {
    final payload = <String, dynamic>{
      'instanceId': instanceId,
      if (dbName != null && dbName.trim().isNotEmpty) 'dbName': dbName.trim(),
      if (suiteName != null && suiteName.trim().isNotEmpty)
        'suiteName': suiteName.trim(),
      if (assertionIds != null && assertionIds.isNotEmpty)
        'assertionIds': assertionIds,
      if (ticketId != null) 'ticketId': ticketId,
    };
    final resp = await post(
      '/api/v1/nextgen-gov/quality-assertions/run-suite',
      payload,
    );
    if (resp is Map) {
      return SqlQualitySuiteRunResult.fromJson(Map<String, dynamic>.from(resp));
    }
    throw const ApiException(code: 'A0500', message: 'SQL 质量断言套件执行返回格式异常');
  }

  /// 查询数据库内核参数基线快照列表 (/api/v1/nextgen-gov/db-params/snapshots)
  Future<List<DbParamBaselineSnapshotItem>> fetchDbParamSnapshots({
    int? instanceId,
    int limit = 20,
  }) async {
    final params = <String>['limit=$limit'];
    if (instanceId != null) params.add('instanceId=$instanceId');
    final resp =
        await get('/api/v1/nextgen-gov/db-params/snapshots?${params.join('&')}');
    return _extractList(resp)
        .map((item) => DbParamBaselineSnapshotItem.fromJson(item))
        .toList();
  }

  /// 采集目标数据库实例内核参数并评估安全基线 (/api/v1/nextgen-gov/db-params/capture)
  Future<DbParamBaselineSnapshotItem> captureDbParamSnapshot({
    required int instanceId,
    String? snapshotLabel,
  }) async {
    final resp = await post('/api/v1/nextgen-gov/db-params/capture', {
      'instanceId': instanceId,
      if (snapshotLabel != null && snapshotLabel.trim().isNotEmpty)
        'snapshotLabel': snapshotLabel.trim(),
    });
    if (resp is Map) {
      return DbParamBaselineSnapshotItem.fromJson(
        Map<String, dynamic>.from(resp),
      );
    }
    throw const ApiException(code: 'A0500', message: '采集数据库内核参数快照返回格式异常');
  }

  /// 并排对比两个内核参数基线快照或实例的参数漂移 (/api/v1/nextgen-gov/db-params/compare)
  Future<DbParamCompareResult> compareDbParamSnapshots({
    int? leftSnapshotId,
    int? rightSnapshotId,
    int? leftInstanceId,
    int? rightInstanceId,
  }) async {
    final payload = <String, dynamic>{
      if (leftSnapshotId != null) 'leftSnapshotId': leftSnapshotId,
      if (rightSnapshotId != null) 'rightSnapshotId': rightSnapshotId,
      if (leftInstanceId != null) 'leftInstanceId': leftInstanceId,
      if (rightInstanceId != null) 'rightInstanceId': rightInstanceId,
    };
    final resp = await post('/api/v1/nextgen-gov/db-params/compare', payload);
    if (resp is Map) {
      return DbParamCompareResult.fromJson(Map<String, dynamic>.from(resp));
    }
    throw const ApiException(code: 'A0500', message: '对比数据库内核参数返回格式异常');
  }

  /// 注册或更新移动端锁屏离线推送订阅 (/api/v1/nextgen-gov/mobile-push/register)
  Future<MobilePushSubscriptionItem> registerMobilePushSubscription({
    required String deviceId,
    required String platform,
    required String pushChannel,
    required String endpointUrl,
    String? authSecret,
    required List<String> eventTypes,
    bool enabled = true,
  }) async {
    final payload = <String, dynamic>{
      'deviceId': deviceId.trim(),
      'platform': platform.trim().toUpperCase(),
      'pushChannel': pushChannel.trim().toUpperCase(),
      'endpointUrl': endpointUrl.trim(),
      if (authSecret != null && authSecret.trim().isNotEmpty)
        'authSecret': authSecret.trim(),
      'eventTypes': eventTypes.join(','),
      'eventTypeList': eventTypes,
      'enabled': enabled ? 1 : 0,
    };
    final resp = await post('/api/v1/nextgen-gov/mobile-push/register', payload);
    if (resp is Map) {
      return MobilePushSubscriptionItem.fromJson(
        Map<String, dynamic>.from(resp),
      );
    }
    throw const ApiException(code: 'A0500', message: '注册离线推送订阅返回格式异常');
  }

  /// 查询当前用户的移动端锁屏离线推送订阅列表 (/api/v1/nextgen-gov/mobile-push/list)
  Future<List<MobilePushSubscriptionItem>> fetchMobilePushSubscriptions() async {
    final resp = await get('/api/v1/nextgen-gov/mobile-push/list');
    return _extractList(resp)
        .map((item) => MobilePushSubscriptionItem.fromJson(item))
        .toList();
  }

  /// 向已注册设备发送锁屏离线推送唤醒测试 (/api/v1/nextgen-gov/mobile-push/test)
  Future<MobilePushTestResult> sendMobilePushTestWake({
    String? deviceId,
    int? subscriptionId,
    String? title,
    String? deepLink,
  }) async {
    final payload = <String, dynamic>{
      if (deviceId != null && deviceId.trim().isNotEmpty)
        'deviceId': deviceId.trim(),
      if (subscriptionId != null) 'subscriptionId': subscriptionId,
      if (title != null && title.trim().isNotEmpty) 'title': title.trim(),
      if (deepLink != null && deepLink.trim().isNotEmpty)
        'deepLink': deepLink.trim(),
    };
    final resp = await post('/api/v1/nextgen-gov/mobile-push/test', payload);
    if (resp is Map) {
      return MobilePushTestResult.fromJson(Map<String, dynamic>.from(resp));
    }
    throw const ApiException(code: 'A0500', message: '发送离线推送测试唤醒返回格式异常');
  }

  // =========================================================================
  // P9 Omni 移动值班与治理增强：ASH 等待研判、分片波次控制、核心数据服务看板
  // =========================================================================

  /// 查询目标实例 ASH 活跃会话等待时间轴与根阻塞源快照 (/api/v1/omni-gov/ash/timeline)
  Future<AshTimelineSnapshot> fetchAshTimeline({
    required int instanceId,
    int minutes = 30,
  }) async {
    final clampedMinutes = minutes.clamp(1, 1440);
    final resp = await get(
      '/api/v1/omni-gov/ash/timeline?instanceId=$instanceId&minutes=$clampedMinutes',
    );
    if (resp is Map) {
      return AshTimelineSnapshot.fromJson(
        Map<String, dynamic>.from(resp),
        fallbackInstanceId: instanceId,
      );
    }
    if (resp is List) {
      return AshTimelineSnapshot.fromJson(
        {'instanceId': instanceId, 'samples': resp},
        fallbackInstanceId: instanceId,
      );
    }
    throw const ApiException(code: 'A0500', message: '获取 ASH 等待事件时间轴返回格式异常');
  }

  /// 触发目标实例 ASH 实时采样 (/api/v1/omni-gov/ash/sample)
  Future<AshTimelineSnapshot> captureAshSample({
    required int instanceId,
    String? dbName,
  }) async {
    final payload = <String, dynamic>{
      'instanceId': instanceId,
      if (dbName != null && dbName.trim().isNotEmpty) 'dbName': dbName.trim(),
    };
    final resp = await post('/api/v1/omni-gov/ash/sample', payload);
    if (resp is Map) {
      return AshTimelineSnapshot.fromJson(
        Map<String, dynamic>.from(resp),
        fallbackInstanceId: instanceId,
      );
    }
    throw const ApiException(code: 'A0500', message: 'ASH 实时采样返回格式异常');
  }

  /// 查询已纳管的逻辑分片组及金丝雀发布波次健康态 (/api/v1/omni-gov/shards/groups)
  Future<List<LogicalShardGroupItem>> fetchLogicalShardGroups({
    bool includeDisabled = false,
  }) async {
    final qs = includeDisabled ? '?includeDisabled=true' : '';
    final resp = await get('/api/v1/omni-gov/shards/groups$qs');
    return _extractList(resp)
        .map((item) => LogicalShardGroupItem.fromJson(item))
        .toList();
  }

  /// 对多分片金丝雀发布波次下发应急暂停、恢复或中止指令 (/api/v1/omni-gov/shards/groups/{id}/rollout/control)
  Future<ShardWaveControlResult> controlShardRolloutWave({
    required int groupId,
    required String action,
    String? reason,
    String? stepUpToken,
  }) async {
    final normAction = action.trim().toUpperCase();
    if (!ShardWaveControlResult.allowedActions.contains(normAction)) {
      throw ApiException(
        code: 'A0400',
        message: '不支持的分片波次控制动作: $action（仅允许 PAUSE / RESUME / ABORT）',
      );
    }
    final headers = (stepUpToken != null && stepUpToken.trim().isNotEmpty)
        ? {stepUpHeaderName: stepUpToken.trim()}
        : null;
    final resp = await post(
      '/api/v1/omni-gov/shards/groups/$groupId/rollout/control',
      {
        'groupId': groupId,
        'action': normAction,
        if (reason != null && reason.trim().isNotEmpty) 'reason': reason.trim(),
      },
      extraHeaders: headers,
    );
    if (resp is Map) {
      return ShardWaveControlResult.fromJson(
        Map<String, dynamic>.from(resp),
        fallbackGroupId: groupId,
        fallbackAction: normAction,
      );
    }
    throw const ApiException(code: 'A0500', message: '分片波次控制返回格式异常');
  }

  /// 执行逻辑分片只读广播点查 (/api/v1/omni-gov/shards/groups/{id}/query)
  Future<EmergencyLookupResult> executeShardBroadcastQuery({
    required int groupId,
    required String sql,
    int maxRowsPerShard = 10,
    int maxTotalRows = 20,
  }) async {
    final guardedSql = EmergencyLookupSqlGuard.enforceReadOnlySelectLimit(
      sql,
      maxRows: maxTotalRows.clamp(1, EmergencyLookupSqlGuard.maxEmergencyRows),
    );
    final resp = await post(
      '/api/v1/omni-gov/shards/groups/$groupId/query',
      {
        'sql': guardedSql,
        'maxRowsPerShard': maxRowsPerShard.clamp(1, 20),
        'maxTotalRows': maxTotalRows.clamp(1, 20),
      },
    );
    if (resp is Map) {
      return EmergencyLookupResult.fromJson(Map<String, dynamic>.from(resp));
    }
    throw const ApiException(code: 'A0500', message: '逻辑分片广播查询返回格式异常');
  }

  /// 查询已发布的受控脱敏数据服务接口列表 (/api/v1/nextgen-gov/data-apis)
  Future<List<PublishedDataApiWatchItem>> fetchPublishedDataApis({
    int? instanceId,
    bool includeDisabled = false,
  }) async {
    final params = <String>[];
    if (instanceId != null) params.add('instanceId=$instanceId');
    if (includeDisabled) params.add('includeDisabled=true');
    final qs = params.isEmpty ? '' : '?${params.join('&')}';
    final resp = await _getWithAliasFallback(
      '/api/v1/nextgen-gov/data-apis$qs',
      '/api/v1/omni-gov/data-apis$qs',
    );
    return _extractList(resp)
        .map((item) => PublishedDataApiWatchItem.fromJson(item))
        .toList();
  }

  /// 调用受控数据服务接口动态过滤速览 (/api/v1/omni-gov/data-apis/{slug}/query)
  Future<DataApiDynamicQueryResult> queryPublishedDataApiDynamic({
    required String pathSlug,
    String? scopeToken,
    List<DataApiDynamicFilterRule> filters = const [],
    List<String>? selectFields,
    String? orderBy,
    int limit = 20,
    int offset = 0,
  }) async {
    final cleanSlug = pathSlug.trim();
    if (cleanSlug.isEmpty) {
      throw const ApiException(code: 'A0400', message: '数据服务接口路径标识不能为空');
    }
    final clampedLimit = limit.clamp(1, 50);
    final whereMap = <String, dynamic>{};
    for (final f in filters) {
      if (f.field.trim().isNotEmpty) {
        whereMap[f.field.trim()] = {f.operator.trim().toLowerCase(): f.value};
      }
    }
    final payload = <String, dynamic>{
      'filters': filters.map((f) => f.toJson()).toList(),
      if (whereMap.isNotEmpty) 'where': whereMap,
      if (selectFields != null && selectFields.isNotEmpty)
        'selectFields': selectFields,
      if (orderBy != null && orderBy.trim().isNotEmpty)
        'orderBy': orderBy.trim(),
      'limit': clampedLimit,
      'offset': offset < 0 ? 0 : offset,
      if (scopeToken != null && scopeToken.trim().isNotEmpty)
        'scopeToken': scopeToken.trim(),
    };
    final headers = (scopeToken != null && scopeToken.trim().isNotEmpty)
        ? {'X-Pacer-Api-Token': scopeToken.trim()}
        : null;
    final resp = await post(
      '/api/v1/omni-gov/data-apis/${Uri.encodeComponent(cleanSlug)}/query',
      payload,
      extraHeaders: headers,
    );
    if (resp is Map) {
      return DataApiDynamicQueryResult.fromJson(
        Map<String, dynamic>.from(resp),
        fallbackSlug: cleanSlug,
      );
    }
    throw const ApiException(code: 'A0500', message: '数据服务接口动态查询返回格式异常');
  }

  // =========================================================================
  // P10 Zenith 移动值班与治理增强：JIT 零常设特权、变更日历冲突、主从复制拓扑与工单回滚快照
  // =========================================================================

  /// 查询待审与生效中的 JIT 零常设特权临时授权列表 (/api/v1/zenith-gov/jit/grants)
  Future<List<JitEphemeralGrantItem>> fetchJitGrants({
    String? status,
    int? instanceId,
  }) async {
    final params = <String>[];
    if (status != null && status.trim().isNotEmpty) {
      params.add('status=${Uri.encodeQueryComponent(status.trim().toUpperCase())}');
    }
    if (instanceId != null) {
      params.add('instanceId=$instanceId');
    }
    final qs = params.isEmpty ? '' : '?${params.join('&')}';
    final resp = await get('/api/v1/zenith-gov/jit/grants$qs');
    return _extractList(resp)
        .map((item) => JitEphemeralGrantItem.fromJson(item))
        .toList();
  }

  /// 一键批准 JIT 临时特权授权 (/api/v1/zenith-gov/jit/grants/{id}/approve)
  Future<JitEphemeralGrantItem> approveJitGrant(
    int grantId, {
    String? comment,
  }) async {
    final resp = await post(
      '/api/v1/zenith-gov/jit/grants/$grantId/approve',
      {
        if (comment != null && comment.trim().isNotEmpty)
          'comment': comment.trim(),
      },
    );
    if (resp is Map) {
      return JitEphemeralGrantItem.fromJson(Map<String, dynamic>.from(resp));
    }
    throw const ApiException(code: 'A0500', message: '批准 JIT 临时特权返回格式异常');
  }

  /// 驳回 JIT 临时特权授权申请 (/api/v1/zenith-gov/jit/grants/{id}/reject)
  Future<JitEphemeralGrantItem> rejectJitGrant(
    int grantId, {
    String? comment,
  }) async {
    final reason = (comment ?? '').trim();
    final resp = await post(
      '/api/v1/zenith-gov/jit/grants/$grantId/reject',
      {
        if (reason.isNotEmpty) 'comment': reason,
        if (reason.isNotEmpty) 'reason': reason,
      },
    );
    if (resp is Map) {
      return JitEphemeralGrantItem.fromJson(Map<String, dynamic>.from(resp));
    }
    throw const ApiException(code: 'A0500', message: '驳回 JIT 临时特权返回格式异常');
  }

  /// 一键紧急熔断吊销生效中的 JIT 临时特权 (/api/v1/zenith-gov/jit/grants/{id}/revoke)
  Future<JitEphemeralGrantItem> revokeJitGrantNow(
    int grantId, {
    String? reason,
  }) async {
    final revokeReason = (reason ?? '移动端值班一键紧急熔断吊销').trim();
    final resp = await post(
      '/api/v1/zenith-gov/jit/grants/$grantId/revoke',
      {'reason': revokeReason},
    );
    if (resp is Map) {
      return JitEphemeralGrantItem.fromJson(Map<String, dynamic>.from(resp));
    }
    throw const ApiException(code: 'A0500', message: '熔断吊销 JIT 临时特权返回格式异常');
  }

  /// 拉取 JIT 临时特权会话 SQL 执行回放轨迹 (/api/v1/zenith-gov/jit/grants/{id}/transcript)
  Future<List<JitTranscriptEntry>> fetchJitTranscript(int grantId) async {
    final resp = await get('/api/v1/zenith-gov/jit/grants/$grantId/transcript');
    if (resp is List) {
      return resp
          .whereType<Map>()
          .map((e) => JitTranscriptEntry.fromJson(Map<String, dynamic>.from(e)))
          .where((e) => e.sql.trim().isNotEmpty)
          .toList();
    }
    if (resp is Map) {
      final map = Map<String, dynamic>.from(resp);
      final raw = map['events'] ??
          map['transcript'] ??
          map['entries'] ??
          map['sessionTranscript'] ??
          map['items'] ??
          map['data'];
      if (raw is List) {
        return raw
            .whereType<Map>()
            .map(
              (e) => JitTranscriptEntry.fromJson(Map<String, dynamic>.from(e)),
            )
            .where((e) => e.sql.trim().isNotEmpty)
            .toList();
      }
      if (raw is String && raw.trim().isNotEmpty) {
        try {
          final decoded = jsonDecode(raw.trim());
          if (decoded is List) {
            return decoded
                .whereType<Map>()
                .map(
                  (e) =>
                      JitTranscriptEntry.fromJson(Map<String, dynamic>.from(e)),
                )
                .where((e) => e.sql.trim().isNotEmpty)
                .toList();
          }
        } catch (_) {}
      }
    }
    return const [];
  }

  /// 拉取企业变更日历、同表碰撞与封网冲突雷达摘要 (/api/v1/zenith-gov/change-calendar)
  Future<ChangeCalendarSummary> fetchChangeCalendar({
    String? startDate,
    String? endDate,
    int? instanceId,
  }) async {
    final params = <String>[];
    if (startDate != null && startDate.trim().isNotEmpty) {
      params.add('startDate=${Uri.encodeQueryComponent(startDate.trim())}');
    }
    if (endDate != null && endDate.trim().isNotEmpty) {
      params.add('endDate=${Uri.encodeQueryComponent(endDate.trim())}');
    }
    if (instanceId != null) {
      params.add('instanceId=$instanceId');
    }
    final qs = params.isEmpty ? '' : '?${params.join('&')}';
    final resp = await get('/api/v1/zenith-gov/change-calendar$qs');
    if (resp is Map) {
      return ChangeCalendarSummary.fromJson(Map<String, dynamic>.from(resp));
    }
    throw const ApiException(code: 'A0500', message: '获取变更日历与冲突摘要返回格式异常');
  }

  /// 探测纳管集群主从复制拓扑、复制延迟与切换就绪度 (/api/v1/zenith-gov/replication/topology)
  Future<ReplicationTopologySummary> fetchReplicationTopology({
    int? instanceId,
  }) async {
    final payload = <String, dynamic>{
      if (instanceId != null) 'instanceId': instanceId,
    };
    final resp = await post('/api/v1/zenith-gov/replication/topology', payload);
    if (resp is Map) {
      return ReplicationTopologySummary.fromJson(
        Map<String, dynamic>.from(resp),
      );
    }
    throw const ApiException(code: 'A0500', message: '探测主从复制拓扑返回格式异常');
  }

  /// 查询工单变更前逆向回滚快照列表 (/api/v1/zenith-gov/rollback-snapshots)
  Future<List<TicketRollbackSnapshotItem>> fetchTicketRollbackSnapshots(
    int ticketId,
  ) async {
    final resp =
        await get('/api/v1/zenith-gov/rollback-snapshots?ticketId=$ticketId');
    return _extractList(resp)
        .map((item) => TicketRollbackSnapshotItem.fromJson(item))
        .toList();
  }

  /// 基于变更前快照一键生成逆向回滚工单 (/api/v1/zenith-gov/rollback-snapshots/{id}/create-restore-ticket)
  Future<RollbackRestoreTicketResult> createRollbackRestoreTicket(
    int snapshotId,
  ) async {
    final resp = await post(
      '/api/v1/zenith-gov/rollback-snapshots/$snapshotId/create-restore-ticket',
      {'snapshotId': snapshotId},
    );
    if (resp is Map) {
      return RollbackRestoreTicketResult.fromJson(
        Map<String, dynamic>.from(resp),
        fallbackSnapshotId: snapshotId,
      );
    }
    throw const ApiException(code: 'A0500', message: '生成逆向回滚工单返回格式异常');
  }

  List<Map<String, dynamic>> _extractList(dynamic resp) {
    if (resp is List) {
      return resp
          .whereType<Map>()
          .map((item) => Map<String, dynamic>.from(item))
          .toList();
    }
    if (resp is Map) {
      final candidate = resp['data'] ?? resp['items'] ?? resp['records'] ?? resp['list'];
      if (candidate is List) {
        return candidate
            .whereType<Map>()
            .map((item) => Map<String, dynamic>.from(item))
            .toList();
      }
    }
    return const [];
  }
}

class _GatewayRetryException implements Exception {
  final String detail;
  const _GatewayRetryException(this.detail);

  @override
  String toString() => detail;
}
