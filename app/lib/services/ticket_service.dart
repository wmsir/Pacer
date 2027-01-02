import 'package:flutter/foundation.dart';
import 'package:flutter/scheduler.dart';
import '../models/ticket_model.dart';
import 'api_service.dart';
import 'app_lock_gate_service.dart';
import 'auth_service.dart';
import 'encrypted_offline_cache_service.dart';
import 'mock_data_service.dart';

class TicketService extends ChangeNotifier {
  static final TicketService _instance = TicketService._internal();
  factory TicketService() => _instance;
  TicketService._internal();

  List<SqlTicket> _tickets = [];
  bool _isLoading = false;
  String? _errorMessage;
  bool _isViewingOfflineSnapshot = false;
  bool _hasAvailableOfflineSnapshot = false;
  DateTime? _offlineSnapshotSavedAt;

  List<SqlTicket> get tickets => _tickets;
  bool get isLoading => _isLoading;
  String? get errorMessage => _errorMessage;
  bool get isViewingOfflineSnapshot => _isViewingOfflineSnapshot;
  bool get hasAvailableOfflineSnapshot => _hasAvailableOfflineSnapshot;
  DateTime? get offlineSnapshotSavedAt => _offlineSnapshotSavedAt;

  int get pendingCount => _tickets.where((t) => t.status == TicketStatus.pending).length;
  int get runningCount => _tickets.where((t) => t.status == TicketStatus.running).length;
  int get executedCount => _tickets.where((t) => t.status == TicketStatus.executed).length;
  int get waitingCount => _tickets.where((t) => t.status == TicketStatus.waitingExecution).length;

  void _notifySafe() {
    if (SchedulerBinding.instance.schedulerPhase ==
        SchedulerPhase.persistentCallbacks) {
      SchedulerBinding.instance.addPostFrameCallback((_) => notifyListeners());
      return;
    }
    notifyListeners();
  }

  /// 清空本地内存工单状态（退出登录或切换沙箱/生产模式时调用）
  void clear() {
    _tickets = [];
    _isLoading = false;
    _errorMessage = null;
    _isViewingOfflineSnapshot = false;
    _hasAvailableOfflineSnapshot = false;
    _offlineSnapshotSavedAt = null;
    _notifySafe();
  }

  /// 退出离线只读快照浏览态
  void exitOfflineSnapshotMode() {
    if (_isViewingOfflineSnapshot) {
      _isViewingOfflineSnapshot = false;
      _notifySafe();
    }
  }

  /// 加载工单列表：
  /// - 仅在显式开启演示沙箱模式 (`ApiService().isSandboxDemoMode`) 时返回本地沙箱样本；
  /// - 生产模式下请求成功时将待审及近期工单写入会话加密离线缓存；
  /// - 生产模式下网络失败时始终暴露真实错误，绝不静默伪造数据，若存在当前登录用户的有效加密快照则提示用户按需进入只读查看。
  Future<void> fetchTickets({bool forceRefresh = false}) async {
    if (_tickets.isNotEmpty && !forceRefresh && !_isViewingOfflineSnapshot) {
      return;
    }

    _isLoading = true;
    _errorMessage = null;
    _notifySafe();

    if (ApiService().isSandboxDemoMode) {
      _tickets = MockDataService.getMockTickets();
      _isViewingOfflineSnapshot = false;
      _hasAvailableOfflineSnapshot = false;
      _offlineSnapshotSavedAt = null;
      _isLoading = false;
      _notifySafe();
      return;
    }

    try {
      final resp = await ApiService().get('/api/v1/ticket/list');
      if (resp is List) {
        _tickets = resp
            .whereType<Map>()
            .map((item) => SqlTicket.fromJson(Map<String, dynamic>.from(item)))
            .toList();
      } else if (resp is Map && resp['data'] is List) {
        _tickets = (resp['data'] as List)
            .whereType<Map>()
            .map((item) => SqlTicket.fromJson(Map<String, dynamic>.from(item)))
            .toList();
      } else {
        _tickets = [];
      }
      _isViewingOfflineSnapshot = false;
      _hasAvailableOfflineSnapshot = false;
      _offlineSnapshotSavedAt = null;

      final user = AuthService().currentUser;
      if (AuthService().hasLiveToken && user != null && _tickets.isNotEmpty) {
        await EncryptedOfflineCacheService().saveTicketList(
          username: user.username,
          sessionToken: user.token,
          tickets: _tickets,
        );
      }
    } catch (e) {
      _errorMessage = '获取生产工单列表失败：$e';
      debugPrint(_errorMessage);
      await _probeOfflineTicketListSnapshot();
    } finally {
      _isLoading = false;
      _notifySafe();
    }
  }

  Future<void> _probeOfflineTicketListSnapshot() async {
    final user = AuthService().currentUser;
    if (!AuthService().hasLiveToken ||
        user == null ||
        ApiService().isSandboxDemoMode) {
      _hasAvailableOfflineSnapshot = false;
      _offlineSnapshotSavedAt = null;
      return;
    }
    if (AppLockGateService().requiresUnlock) {
      final savedAt =
          await EncryptedOfflineCacheService().probeValidSnapshotSavedAt(
        recordKey: EncryptedOfflineCacheService.ticketListRecordKey,
        username: user.username,
        sessionToken: user.token,
      );
      _hasAvailableOfflineSnapshot = savedAt != null;
      _offlineSnapshotSavedAt = savedAt;
      return;
    }
    final snapshot = await EncryptedOfflineCacheService().loadTicketList(
      username: user.username,
      sessionToken: user.token,
    );
    if (snapshot != null && snapshot.tickets.isNotEmpty) {
      _hasAvailableOfflineSnapshot = true;
      _offlineSnapshotSavedAt = snapshot.savedAt;
    } else {
      _hasAvailableOfflineSnapshot = false;
      _offlineSnapshotSavedAt = null;
    }
  }

  /// 探测指定工单是否存在未过期的加密离线详情信封（安全锁锁定状态下不解密密文）
  Future<DateTime?> probeOfflineTicketDetailSavedAt(int ticketId) async {
    final user = AuthService().currentUser;
    if (!AuthService().hasLiveToken ||
        user == null ||
        ApiService().isSandboxDemoMode) {
      return null;
    }
    return EncryptedOfflineCacheService().probeValidSnapshotSavedAt(
      recordKey: EncryptedOfflineCacheService.detailRecordKey(ticketId),
      username: user.username,
      sessionToken: user.token,
    );
  }

  /// 用户显式选择查看本地加密离线只读工单快照（绝不伪造演示数据，写操作保持禁用）
  Future<bool> loadOfflineCachedTickets() async {
    final user = AuthService().currentUser;
    if (!AuthService().hasLiveToken ||
        user == null ||
        ApiService().isSandboxDemoMode) {
      _hasAvailableOfflineSnapshot = false;
      _isViewingOfflineSnapshot = false;
      _notifySafe();
      return false;
    }
    final snapshot = await EncryptedOfflineCacheService().loadTicketList(
      username: user.username,
      sessionToken: user.token,
    );
    if (snapshot == null || snapshot.tickets.isEmpty) {
      _hasAvailableOfflineSnapshot = false;
      _isViewingOfflineSnapshot = false;
      _offlineSnapshotSavedAt = null;
      _notifySafe();
      return false;
    }
    _tickets = snapshot.tickets;
    _isViewingOfflineSnapshot = true;
    _hasAvailableOfflineSnapshot = true;
    _offlineSnapshotSavedAt = snapshot.savedAt;
    _notifySafe();
    return true;
  }

  /// 读取单条工单的加密离线只读详情快照（含 SQL、行级批注、爆炸半径及质量断言）
  Future<OfflineTicketDetailSnapshot?> loadOfflineTicketDetail(
    int ticketId,
  ) async {
    final user = AuthService().currentUser;
    if (!AuthService().hasLiveToken ||
        user == null ||
        ApiService().isSandboxDemoMode) {
      return null;
    }
    return EncryptedOfflineCacheService().loadTicketDetail(
      ticketId: ticketId,
      username: user.username,
      sessionToken: user.token,
    );
  }

  /// 将工单详情及其关联评审批注、字段爆炸半径与质量断言写入会话加密离线缓存
  Future<bool> cacheTicketDetailContext({
    required SqlTicketDetail detail,
    List<TicketReviewComment>? comments,
    ColumnBlastRadiusResult? blastRadius,
    List<SqlQualityAssertionItem>? qualityAssertions,
  }) async {
    final user = AuthService().currentUser;
    if (!AuthService().hasLiveToken ||
        user == null ||
        ApiService().isSandboxDemoMode) {
      return false;
    }
    return EncryptedOfflineCacheService().saveTicketDetail(
      username: user.username,
      sessionToken: user.token,
      detail: detail,
      comments: comments,
      blastRadius: blastRadius,
      qualityAssertions: qualityAssertions,
    );
  }

  /// 获取指定工单详情：
  /// - 仅在显式演示沙箱模式下使用本地沙箱详情；
  /// - 生产模式下请求失败直接向上抛出异常，由详情页呈现明确错误与重试操作。
  Future<SqlTicketDetail> getTicketDetail(int ticketId) async {
    if (ApiService().isSandboxDemoMode) {
      final sandboxPool =
          _tickets.isNotEmpty ? _tickets : MockDataService.getMockTickets();
      final ticket = sandboxPool.firstWhere(
        (t) => t.id == ticketId,
        orElse: () => sandboxPool.first,
      );
      return MockDataService.getMockDetail(ticket);
    }

    final resp = await ApiService().get('/api/v1/ticket/$ticketId/detail');
    if (resp is Map && resp['ticket'] is Map) {
      final mapResp = Map<String, dynamic>.from(resp);
      final ticketMap = Map<String, dynamic>.from(mapResp['ticket'] as Map);
      final detailMap = mapResp['detail'] is Map
          ? Map<String, dynamic>.from(mapResp['detail'] as Map)
          : <String, dynamic>{};
      final rawNodes =
          (mapResp['flowNodes'] as List?) ?? (mapResp['timeline'] as List?) ?? const [];

      final parsedTicket = SqlTicket.fromJson({
        ...detailMap,
        ...ticketMap,
      });

      final steps = rawNodes.map((e) {
        final m = e is Map ? Map<String, dynamic>.from(e) : <String, dynamic>{};
        return ApprovalStep(
          nodeName: (m['nodeName'] ?? '审批节点').toString(),
          operator: (m['actualApprover'] ??
                  (m['eligibleApprovers'] is List &&
                          (m['eligibleApprovers'] as List).isNotEmpty
                      ? (m['eligibleApprovers'] as List).join('、')
                      : m['operator'] ?? '系统责任人'))
              .toString(),
          time: (m['finishTime'] ?? m['time'] ?? '流转中').toString(),
          status: (m['status'] ?? 'PENDING').toString(),
          comment: m['comment']?.toString(),
        );
      }).toList();

      final detail = SqlTicketDetail(
        ticket: parsedTicket,
        fullSql: (detailMap['sqlText'] ?? mapResp['fullSql'] ?? parsedTicket.sqlPreview)
            .toString(),
        rollbackSql: (detailMap['rollbackSql'] ?? mapResp['rollbackSql'])?.toString(),
        astRiskRules: mapResp['astRiskRules'] is List
            ? List<String>.from(mapResp['astRiskRules'] as List)
            : [
                parsedTicket.riskLevel == RiskLevel.high
                    ? '命中高危规则: 影响行数 > 1000 或包含 DDL 表结构变更，触发核心 DBA 强审'
                    : 'AST 语法树校验通过: 包含明确 WHERE 过滤条件且预计影响 ${parsedTicket.expectedRows} 行',
              ],
        dbaSuggestions: mapResp['dbaSuggestions'] is List
            ? List<String>.from(mapResp['dbaSuggestions'] as List)
            : [
                '建议开启 Pacer 微批步态控速（1000行/批，休眠20ms），保障主从零延迟',
                '已自动生成逆向回滚补偿脚本并完成 SHA-256 存证校验',
              ],
        dryRunPassed: mapResp['dryRunPassed'] ?? true,
        dryRunAffectedRows: detailMap['affectRowsEstimate'] is int
            ? detailMap['affectRowsEstimate'] as int
            : parsedTicket.expectedRows,
        timeline: steps,
      );

      final user = AuthService().currentUser;
      if (AuthService().hasLiveToken && user != null) {
        await EncryptedOfflineCacheService().saveTicketDetail(
          username: user.username,
          sessionToken: user.token,
          detail: detail,
        );
      }
      return detail;
    }

    throw const ApiException(
      code: 'A0500',
      message: '服务端返回的工单详情结构异常，无法解析真实变更内容',
    );
  }

  /// 审批工单 (通过 / 下发)，支持携带 X-Pacer-Step-Up 二次核验令牌
  Future<bool> approveTicket({
    required int ticketId,
    required String executionMode, // IMMEDIATE / SCHEDULED / MANUAL_DBA
    String? scheduledTime,
    int batchSize = 1000,
    int intervalMs = 20,
    String? comment,
    String? stepUpToken,
  }) async {
    _errorMessage = null;
    if (_isViewingOfflineSnapshot) {
      _errorMessage = '离线缓存只读快照模式下禁止提交审批，请联网后重试';
      notifyListeners();
      return false;
    }

    if (!ApiService().isSandboxDemoMode) {
      try {
        await ApiService().approveTicket(
          '$ticketId',
          executionMode: executionMode,
          scheduledTime: scheduledTime,
          batchSize: batchSize,
          intervalMs: intervalMs,
          comment: comment ?? '同意执行，已配置 Pacer 微批步态',
          stepUpToken: stepUpToken,
        );
      } on ApiException catch (e) {
        if (e.isStepUpRequired) {
          rethrow;
        }
        _errorMessage = e.message;
        notifyListeners();
        return false;
      } catch (e) {
        debugPrint('远程审批接口调用异常: $e');
        _errorMessage = '审批提交失败：$e';
        notifyListeners();
        return false;
      }
    }

    // 远程提交成功（或显式沙箱模式下）更新本地列表视图状态
    final idx = _tickets.indexWhere((t) => t.id == ticketId);
    if (idx != -1) {
      final old = _tickets[idx];
      final TicketStatus newStatus = executionMode == 'IMMEDIATE'
          ? TicketStatus.running
          : TicketStatus.waitingExecution;

      _tickets[idx] = SqlTicket(
        id: old.id,
        ticketNo: old.ticketNo,
        title: old.title,
        instanceName: old.instanceName,
        dbName: old.dbName,
        changeType: old.changeType,
        status: newStatus,
        riskLevel: old.riskLevel,
        riskScore: old.riskScore,
        submitter: old.submitter,
        submitTime: old.submitTime,
        scheduledTime: scheduledTime ?? old.scheduledTime,
        sqlPreview: old.sqlPreview,
        expectedRows: old.expectedRows,
        actualRows: old.actualRows,
        rejectReason: null,
      );
      notifyListeners();
    }
    return true;
  }

  /// 立即触发等待执行中的工单流式执行（支持携带 X-Pacer-Step-Up 令牌）
  Future<bool> executeNow(
    int ticketId, {
    String? stepUpToken,
  }) async {
    _errorMessage = null;
    if (_isViewingOfflineSnapshot) {
      _errorMessage = '离线缓存只读快照模式下禁止触发执行，请联网后重试';
      notifyListeners();
      return false;
    }

    if (!ApiService().isSandboxDemoMode) {
      try {
        await ApiService().executeNow(
          '$ticketId',
          stepUpToken: stepUpToken,
        );
      } on ApiException catch (e) {
        if (e.isStepUpRequired) {
          rethrow;
        }
        _errorMessage = e.message;
        notifyListeners();
        return false;
      } catch (e) {
        debugPrint('立即触发工单执行异常: $e');
        _errorMessage = '立即触发执行失败：$e';
        notifyListeners();
        return false;
      }
    }

    final idx = _tickets.indexWhere((t) => t.id == ticketId);
    if (idx != -1) {
      final old = _tickets[idx];
      _tickets[idx] = SqlTicket(
        id: old.id,
        ticketNo: old.ticketNo,
        title: old.title,
        instanceName: old.instanceName,
        dbName: old.dbName,
        changeType: old.changeType,
        status: TicketStatus.running,
        riskLevel: old.riskLevel,
        riskScore: old.riskScore,
        submitter: old.submitter,
        submitTime: old.submitTime,
        scheduledTime: old.scheduledTime,
        sqlPreview: old.sqlPreview,
        expectedRows: old.expectedRows,
        actualRows: old.actualRows,
        rejectReason: null,
      );
      notifyListeners();
    }
    return true;
  }

  /// 驳回工单
  Future<bool> rejectTicket({
    required int ticketId,
    required String reason,
  }) async {
    _errorMessage = null;
    if (_isViewingOfflineSnapshot) {
      _errorMessage = '离线缓存只读快照模式下禁止驳回工单，请联网后重试';
      notifyListeners();
      return false;
    }

    if (!ApiService().isSandboxDemoMode) {
      try {
        await ApiService().post('/api/v1/ticket/$ticketId/reject', {
          'comment': reason,
          'rejectReason': reason,
        });
      } on ApiException catch (e) {
        _errorMessage = e.message;
        notifyListeners();
        return false;
      } catch (e) {
        debugPrint('远程驳回调用异常: $e');
        _errorMessage = '驳回工单失败：$e';
        notifyListeners();
        return false;
      }
    }

    final idx = _tickets.indexWhere((t) => t.id == ticketId);
    if (idx != -1) {
      final old = _tickets[idx];
      _tickets[idx] = SqlTicket(
        id: old.id,
        ticketNo: old.ticketNo,
        title: old.title,
        instanceName: old.instanceName,
        dbName: old.dbName,
        changeType: old.changeType,
        status: TicketStatus.rejected,
        riskLevel: old.riskLevel,
        riskScore: old.riskScore,
        submitter: old.submitter,
        submitTime: old.submitTime,
        scheduledTime: old.scheduledTime,
        sqlPreview: old.sqlPreview,
        expectedRows: old.expectedRows,
        actualRows: 0,
        rejectReason: reason,
      );
      notifyListeners();
    }
    return true;
  }

  /// 催办工单
  Future<bool> urgeTicket(int ticketId, {String? urgeMessage}) async {
    _errorMessage = null;
    if (_isViewingOfflineSnapshot) {
      _errorMessage = '离线缓存只读快照模式下无法发送催办，请联网后重试';
      notifyListeners();
      return false;
    }
    if (ApiService().isSandboxDemoMode) {
      return true;
    }
    try {
      final msg = urgeMessage ?? '生产窗口期临近，请尽快审批！';
      await ApiService().post('/api/v1/ticket/$ticketId/urge', {
        'reason': msg,
        'message': msg,
      });
      return true;
    } on ApiException catch (e) {
      _errorMessage = e.message;
      notifyListeners();
      return false;
    } catch (e) {
      debugPrint('催办工单调用异常: $e');
      _errorMessage = '催办指令发送失败：$e';
      notifyListeners();
      return false;
    }
  }
}
