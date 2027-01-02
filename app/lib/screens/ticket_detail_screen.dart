import 'dart:async';
import 'package:flutter/material.dart';
import 'package:flutter/services.dart';
import '../l10n/app_localizations.dart';
import '../models/compliance_models.dart';
import '../models/governance_mobile_models.dart';
import '../models/ticket_model.dart';
import '../services/api_service.dart';
import '../services/app_lock_gate_service.dart';
import '../services/encrypted_offline_cache_service.dart';
import '../services/ticket_service.dart';
import '../theme/pacer_theme.dart';
import '../widgets/governance/app_lock_pin_sheet.dart';
import '../widgets/step_up_mfa_dialog.dart';
import '../widgets/ticket/ticket_approval_dialogs.dart';
import '../widgets/ticket/ticket_blast_and_quality_card.dart';
import '../widgets/ticket/ticket_rollback_snapshot_card.dart';
import '../widgets/ticket/ticket_timeline_and_meta_card.dart';
import '../widgets/ticket_pr_comments_card.dart';

typedef TicketDetailLoader = Future<SqlTicketDetail> Function(int ticketId);
typedef TicketBlastRadiusAnalyzer = Future<ColumnBlastRadiusResult> Function({
  required int instanceId,
  required String dbName,
  required String sql,
});
typedef TicketQualityAssertionsLoader = Future<List<SqlQualityAssertionItem>>
    Function({
  int? instanceId,
  String? dbName,
});
typedef TicketQualitySuiteRunner = Future<SqlQualitySuiteRunResult> Function({
  required int instanceId,
  String? dbName,
  int? ticketId,
});
typedef TicketRollbackSnapshotsLoader = Future<List<TicketRollbackSnapshotItem>>
    Function(int ticketId);
typedef TicketRestoreTicketCreator = Future<RollbackRestoreTicketResult>
    Function(int snapshotId);

class TicketDetailScreen extends StatefulWidget {
  final SqlTicket ticket;
  final bool initialOfflineReadOnly;
  final OfflineTicketDetailSnapshot? initialOfflineSnapshot;
  final TicketDetailLoader? detailLoader;
  final TicketBlastRadiusAnalyzer? blastRadiusAnalyzer;
  final TicketQualityAssertionsLoader? qualityAssertionsLoader;
  final TicketQualitySuiteRunner? qualitySuiteRunner;
  final ReviewCommentsLoader? commentsLoader;
  final TicketRollbackSnapshotsLoader? rollbackSnapshotsLoader;
  final TicketRestoreTicketCreator? restoreTicketCreator;

  const TicketDetailScreen({
    super.key,
    required this.ticket,
    this.initialOfflineReadOnly = false,
    this.initialOfflineSnapshot,
    this.detailLoader,
    this.blastRadiusAnalyzer,
    this.qualityAssertionsLoader,
    this.qualitySuiteRunner,
    this.commentsLoader,
    this.rollbackSnapshotsLoader,
    this.restoreTicketCreator,
  });

  @override
  State<TicketDetailScreen> createState() => _TicketDetailScreenState();
}

class _TicketDetailScreenState extends State<TicketDetailScreen>
    with SingleTickerProviderStateMixin {
  late TabController _tabController;
  final GlobalKey<TicketPrCommentsCardState> _commentsCardKey =
      GlobalKey<TicketPrCommentsCardState>();
  SqlTicketDetail? _detail;
  bool _isLoading = true;
  bool _executingNow = false;
  String? _detailError;

  // 离线只读加密快照状态
  bool _isOfflineReadOnly = false;
  DateTime? _offlineSavedAt;
  OfflineTicketDetailSnapshot? _availableOfflineSnapshot;
  bool _hasLockedOfflineSnapshot = false;
  List<TicketReviewComment> _cachedComments = const [];

  // 字段级变更爆炸半径 & SQL 质量断言核验状态
  ColumnBlastRadiusResult? _blastRadius;
  bool _loadingBlastRadius = false;
  String? _blastRadiusError;
  List<SqlQualityAssertionItem> _qualityAssertions = const [];
  SqlQualitySuiteRunResult? _lastSuiteRun;
  bool _loadingQualityAssertions = false;
  bool _runningQualitySuite = false;
  String? _qualityAssertionsError;

  // V18 变更前逆向回滚快照状态
  List<TicketRollbackSnapshotItem> _rollbackSnapshots = const [];
  bool _loadingRollbackSnapshots = false;
  String? _rollbackSnapshotsError;
  final Set<int> _creatingRestoreIds = {};

  @override
  void initState() {
    super.initState();
    _tabController = TabController(length: 3, vsync: this);
    AppLockGateService().addListener(_onAppLockStateChanged);
    if (widget.initialOfflineSnapshot != null) {
      if (AppLockGateService().requiresUnlock) {
        _isOfflineReadOnly = true;
        _hasLockedOfflineSnapshot = true;
        _isLoading = false;
      } else {
        _applyOfflineSnapshot(widget.initialOfflineSnapshot!);
      }
    } else if (widget.initialOfflineReadOnly) {
      _loadOfflineSnapshotDirectly();
    } else {
      _loadDetail();
    }
  }

  void _onAppLockStateChanged() {
    if (!mounted) return;
    if (!AppLockGateService().requiresUnlock &&
        _hasLockedOfflineSnapshot &&
        _detail == null) {
      if (widget.initialOfflineSnapshot != null) {
        setState(() {
          _hasLockedOfflineSnapshot = false;
          _applyOfflineSnapshot(widget.initialOfflineSnapshot!);
        });
        return;
      }
      _loadOfflineSnapshotDirectly();
      return;
    }
    setState(() {});
  }

  void _applyOfflineSnapshot(OfflineTicketDetailSnapshot snapshot) {
    _detail = snapshot.detail;
    _cachedComments = snapshot.comments;
    _blastRadius = snapshot.blastRadius;
    _qualityAssertions = snapshot.qualityAssertions;
    _offlineSavedAt = snapshot.savedAt;
    _availableOfflineSnapshot = snapshot;
    _isOfflineReadOnly = true;
    _detailError = null;
    _isLoading = false;
  }

  Future<void> _loadOfflineSnapshotDirectly() async {
    if (AppLockGateService().requiresUnlock) {
      final savedAt = await TicketService()
          .probeOfflineTicketDetailSavedAt(widget.ticket.id);
      if (!mounted) return;
      setState(() {
        _isOfflineReadOnly = true;
        _hasLockedOfflineSnapshot = savedAt != null;
        _offlineSavedAt = savedAt;
        _isLoading = false;
        if (savedAt == null) {
          _isOfflineReadOnly = false;
          _detailError = '当前处于离线状态且未找到该工单的本地加密缓存快照，请联网后重新拉取。';
        }
      });
      return;
    }
    setState(() {
      _isLoading = true;
      _detailError = null;
    });
    final cached =
        await TicketService().loadOfflineTicketDetail(widget.ticket.id);
    if (!mounted) return;
    if (cached != null) {
      setState(() {
        _hasLockedOfflineSnapshot = false;
        _applyOfflineSnapshot(cached);
      });
      return;
    }
    setState(() {
      _isOfflineReadOnly = false;
      _isLoading = false;
      _detailError = '当前处于离线状态且未找到该工单的本地加密缓存快照，请联网后重新拉取。';
    });
  }

  Future<void> _loadDetail() async {
    setState(() {
      _isLoading = true;
      _detailError = null;
      _availableOfflineSnapshot = null;
    });
    try {
      final loader = widget.detailLoader ?? TicketService().getTicketDetail;
      final detail = await loader(widget.ticket.id);
      if (!mounted) return;
      setState(() {
        _detail = detail;
        _isOfflineReadOnly = false;
        _offlineSavedAt = null;
        _isLoading = false;
      });
      unawaited(_loadGovernanceVerification(detail));
    } catch (e) {
      OfflineTicketDetailSnapshot? cached;
      var lockedAvailable = false;
      if (AppLockGateService().requiresUnlock) {
        final savedAt = await TicketService()
            .probeOfflineTicketDetailSavedAt(widget.ticket.id);
        lockedAvailable = savedAt != null;
      } else {
        cached =
            await TicketService().loadOfflineTicketDetail(widget.ticket.id);
      }
      if (!mounted) return;
      setState(() {
        _detailError = '加载生产工单详情失败：$e';
        _availableOfflineSnapshot = cached;
        _hasLockedOfflineSnapshot = lockedAvailable;
        _isLoading = false;
      });
    }
  }

  int _resolveInstanceId([SqlTicketDetail? detail]) {
    return detail?.ticket.instanceId ?? widget.ticket.instanceId ?? 1;
  }

  Future<void> _loadGovernanceVerification(SqlTicketDetail detail) async {
    if (_isOfflineReadOnly) return;
    if (ApiService().isSandboxDemoMode &&
        widget.blastRadiusAnalyzer == null &&
        widget.qualityAssertionsLoader == null &&
        widget.rollbackSnapshotsLoader == null) {
      return;
    }
    await Future.wait([
      _refreshBlastRadius(detail),
      _refreshQualityAssertions(detail),
      _refreshRollbackSnapshots(detail),
    ]);
  }

  Future<void> _refreshBlastRadius([SqlTicketDetail? explicitDetail]) async {
    final detail = explicitDetail ?? _detail;
    if (detail == null || _isOfflineReadOnly) return;
    setState(() {
      _loadingBlastRadius = true;
      _blastRadiusError = null;
    });
    try {
      final analyzer = widget.blastRadiusAnalyzer ??
          ({
            required int instanceId,
            required String dbName,
            required String sql,
          }) =>
              ApiService().analyzeColumnBlastRadius(
                instanceId: instanceId,
                dbName: dbName,
                sql: sql,
              );
      final result = await analyzer(
        instanceId: _resolveInstanceId(detail),
        dbName: detail.ticket.dbName,
        sql: detail.fullSql,
      );
      if (!mounted) return;
      setState(() {
        _blastRadius = result;
        _loadingBlastRadius = false;
      });
      unawaited(_persistOfflineDetailContext());
    } catch (e) {
      if (!mounted) return;
      setState(() {
        _loadingBlastRadius = false;
        _blastRadiusError = '暂未获取到字段级爆炸半径数据（$e）';
      });
    }
  }

  Future<void> _refreshQualityAssertions([
    SqlTicketDetail? explicitDetail,
  ]) async {
    final detail = explicitDetail ?? _detail;
    if (detail == null || _isOfflineReadOnly) return;
    setState(() {
      _loadingQualityAssertions = true;
      _qualityAssertionsError = null;
    });
    try {
      final loader = widget.qualityAssertionsLoader ??
          ({int? instanceId, String? dbName}) =>
              ApiService().fetchSqlQualityAssertions(
                instanceId: instanceId,
                dbName: dbName,
              );
      final list = await loader(
        instanceId: _resolveInstanceId(detail),
        dbName: detail.ticket.dbName,
      );
      if (!mounted) return;
      setState(() {
        _qualityAssertions = list;
        _loadingQualityAssertions = false;
      });
      unawaited(_persistOfflineDetailContext());
    } catch (e) {
      if (!mounted) return;
      setState(() {
        _loadingQualityAssertions = false;
        _qualityAssertionsError = '暂未加载到业务质量断言规则（$e）';
      });
    }
  }

  Future<void> _refreshRollbackSnapshots([
    SqlTicketDetail? explicitDetail,
    bool manual = false,
  ]) async {
    final detail = explicitDetail ?? _detail;
    if (detail == null || _isOfflineReadOnly) return;
    if (!manual &&
        widget.rollbackSnapshotsLoader == null &&
        (ApiService().isSandboxDemoMode || widget.detailLoader != null)) {
      return;
    }
    setState(() {
      _loadingRollbackSnapshots = true;
      _rollbackSnapshotsError = null;
    });
    try {
      final loader = widget.rollbackSnapshotsLoader ??
          ApiService().fetchTicketRollbackSnapshots;
      final list = await loader(detail.ticket.id);
      if (!mounted) return;
      setState(() {
        _rollbackSnapshots = list;
        _loadingRollbackSnapshots = false;
      });
    } catch (e) {
      if (!mounted) return;
      setState(() {
        _loadingRollbackSnapshots = false;
        _rollbackSnapshotsError = '暂未获取到变更前逆向回滚快照（$e）';
      });
    }
  }

  Future<void> _handleCreateRestoreTicket(
    TicketRollbackSnapshotItem snapshot,
  ) async {
    if (_isOfflineReadOnly || _creatingRestoreIds.contains(snapshot.id)) return;
    setState(() => _creatingRestoreIds.add(snapshot.id));
    try {
      final creator = widget.restoreTicketCreator ??
          ApiService().createRollbackRestoreTicket;
      final res = await creator(snapshot.id);
      if (!mounted) return;
      setState(() {
        _rollbackSnapshots = _rollbackSnapshots.map((item) {
          if (item.id != snapshot.id) return item;
          if (res.snapshot != null) return res.snapshot!;
          return item.copyWith(
            restoreTicketId: res.restoreTicketId ?? snapshot.id,
            restoreTicketNo: res.restoreTicketNo,
            status: res.status,
          );
        }).toList();
      });
      final createdLabel =
          res.restoreTicketNo ?? '${res.restoreTicketId ?? snapshot.id}';
      ScaffoldMessenger.of(context).showSnackBar(
        SnackBar(
          content: Text(
            res.message.isNotEmpty
                ? res.message
                : appTr('ticketRollbackRestoreCreatedToast', {
                    'id': createdLabel,
                  }),
          ),
          backgroundColor: PacerTheme.riskLow,
        ),
      );
    } catch (e) {
      if (!mounted) return;
      ScaffoldMessenger.of(context).showSnackBar(
        SnackBar(
          content: Text('生成逆向回滚工单失败：$e'),
          backgroundColor: PacerTheme.riskHigh,
        ),
      );
    } finally {
      if (mounted) {
        setState(() => _creatingRestoreIds.remove(snapshot.id));
      }
    }
  }

  Future<void> _runQualityAssertionSuite() async {
    final detail = _detail;
    if (detail == null || _isOfflineReadOnly || _runningQualitySuite) return;
    setState(() {
      _runningQualitySuite = true;
      _qualityAssertionsError = null;
    });
    try {
      final runner = widget.qualitySuiteRunner ??
          ({required int instanceId, String? dbName, int? ticketId}) =>
              ApiService().runSqlQualityAssertionSuite(
                instanceId: instanceId,
                dbName: dbName,
                ticketId: ticketId,
              );
      final runResult = await runner(
        instanceId: _resolveInstanceId(detail),
        dbName: detail.ticket.dbName,
        ticketId: detail.ticket.id,
      );
      if (!mounted) return;
      setState(() {
        _lastSuiteRun = runResult;
        if (runResult.results.isNotEmpty) {
          _qualityAssertions = runResult.results;
        }
        _runningQualitySuite = false;
      });
      unawaited(_persistOfflineDetailContext());
      ScaffoldMessenger.of(context).showSnackBar(
        SnackBar(
          content: Text(
            runResult.blocked
                ? 'SQL 质量断言存在 ${runResult.blockerFailedCount} 项阻断级失败，请审慎核查'
                : 'SQL 质量断言执行完成：通过 ${runResult.passedCount}/${runResult.totalCount}',
          ),
          backgroundColor:
              runResult.blocked ? PacerTheme.riskHigh : PacerTheme.riskLow,
        ),
      );
    } catch (e) {
      if (!mounted) return;
      setState(() {
        _runningQualitySuite = false;
        _qualityAssertionsError = '运行 SQL 质量断言套件失败：$e';
      });
    }
  }

  Future<void> _persistOfflineDetailContext() async {
    final detail = _detail;
    if (detail == null || _isOfflineReadOnly) return;
    await TicketService().cacheTicketDetailContext(
      detail: detail,
      comments: _cachedComments.isNotEmpty ? _cachedComments : null,
      blastRadius: _blastRadius,
      qualityAssertions:
          _qualityAssertions.isNotEmpty ? _qualityAssertions : null,
    );
  }

  @override
  void dispose() {
    AppLockGateService().removeListener(_onAppLockStateChanged);
    _tabController.dispose();
    super.dispose();
  }

  Future<void> _unlockAndViewOfflineDetail() async {
    final unlocked = await AppLockPinSheet.ensureUnlocked(context);
    if (!unlocked || !mounted) return;
    if (_availableOfflineSnapshot != null) {
      setState(() {
        _hasLockedOfflineSnapshot = false;
        _applyOfflineSnapshot(_availableOfflineSnapshot!);
      });
      return;
    }
    if (widget.initialOfflineSnapshot != null) {
      setState(() {
        _hasLockedOfflineSnapshot = false;
        _applyOfflineSnapshot(widget.initialOfflineSnapshot!);
      });
      return;
    }
    await _loadOfflineSnapshotDirectly();
  }

  Future<void> _approveWithStepUpRetry({
    required String executionMode,
    String? scheduledTime,
    required int batchSize,
    required int intervalMs,
    required String comment,
    String? stepUpToken,
    bool isRetry = false,
  }) async {
    try {
      final success = await TicketService().approveTicket(
        ticketId: widget.ticket.id,
        executionMode: executionMode,
        scheduledTime: scheduledTime,
        batchSize: batchSize,
        intervalMs: intervalMs,
        comment: comment,
        stepUpToken: stepUpToken,
      );
      if (!mounted) return;
      if (success) {
        ScaffoldMessenger.of(context).showSnackBar(
          const SnackBar(
            content: Text('✓ 身份核验通过！工单已批准，微批步态已同步集群'),
            backgroundColor: Color(0xFF10B981),
            duration: Duration(seconds: 3),
          ),
        );
        Navigator.of(context).pop();
      } else {
        ScaffoldMessenger.of(context).showSnackBar(
          SnackBar(
            content: Text(
              TicketService().errorMessage ?? '工单审批提交失败，请检查网络连接后重试',
            ),
            backgroundColor: PacerTheme.riskHigh,
          ),
        );
      }
    } catch (e) {
      if (!mounted) return;
      if (!isRetry && StepUpMfaDialog.isStepUpRequiredError(e)) {
        final verifiedToken = await StepUpMfaDialog.show(
          context,
          actionCode: 'DANGEROUS_DDL',
          targetRef: '${widget.ticket.id}',
          actionTitle: '高危工单审批放行 (${widget.ticket.ticketNo})',
        );
        if (!mounted) return;
        if (verifiedToken != null && verifiedToken.isNotEmpty) {
          await _approveWithStepUpRetry(
            executionMode: executionMode,
            scheduledTime: scheduledTime,
            batchSize: batchSize,
            intervalMs: intervalMs,
            comment: comment,
            stepUpToken: verifiedToken,
            isRetry: true,
          );
        } else {
          ScaffoldMessenger.of(context).showSnackBar(
            const SnackBar(
              content: Text('已取消高危操作二次身份核验，工单未放行'),
              backgroundColor: PacerTheme.riskMedium,
            ),
          );
        }
        return;
      }
      ScaffoldMessenger.of(context).showSnackBar(
        SnackBar(
          content: Text('工单审批请求异常：$e'),
          backgroundColor: PacerTheme.riskHigh,
        ),
      );
    }
  }

  Future<void> _executeNowWithStepUpRetry({
    String? stepUpToken,
    bool isRetry = false,
  }) async {
    if (_executingNow && !isRetry) return;
    setState(() => _executingNow = true);
    try {
      final success = await TicketService().executeNow(
        widget.ticket.id,
        stepUpToken: stepUpToken,
      );
      if (!mounted) return;
      if (success) {
        ScaffoldMessenger.of(context).showSnackBar(
          const SnackBar(
            content: Text('✓ 已触发工单流式执行，系统正按微批步态安全下发'),
            backgroundColor: Color(0xFF10B981),
          ),
        );
        Navigator.of(context).pop();
      } else {
        ScaffoldMessenger.of(context).showSnackBar(
          SnackBar(
            content: Text(
              TicketService().errorMessage ?? '立即触发执行失败，请检查网络连接后重试',
            ),
            backgroundColor: PacerTheme.riskHigh,
          ),
        );
      }
    } catch (e) {
      if (!mounted) return;
      if (!isRetry && StepUpMfaDialog.isStepUpRequiredError(e)) {
        setState(() => _executingNow = false);
        final verifiedToken = await StepUpMfaDialog.show(
          context,
          actionCode: 'DANGEROUS_DDL',
          targetRef: '${widget.ticket.id}',
          actionTitle: '立即触发高危工单执行 (${widget.ticket.ticketNo})',
        );
        if (!mounted) return;
        if (verifiedToken != null && verifiedToken.isNotEmpty) {
          await _executeNowWithStepUpRetry(
            stepUpToken: verifiedToken,
            isRetry: true,
          );
        } else {
          ScaffoldMessenger.of(context).showSnackBar(
            const SnackBar(
              content: Text('已取消高危操作二次身份核验，未触发执行'),
              backgroundColor: PacerTheme.riskMedium,
            ),
          );
        }
        return;
      }
      ScaffoldMessenger.of(context).showSnackBar(
        SnackBar(
          content: Text('立即触发执行异常：$e'),
          backgroundColor: PacerTheme.riskHigh,
        ),
      );
    } finally {
      if (mounted) {
        setState(() => _executingNow = false);
      }
    }
  }

  @override
  Widget build(BuildContext context) {
    final ticket = _detail?.ticket ?? widget.ticket;
    final theme = Theme.of(context);
    final cs = theme.colorScheme;
    final isDark = theme.brightness == Brightness.dark;
    final surfaceColor = cs.surface;
    final borderColor =
        isDark ? const Color(0xFF334155) : const Color(0xFFE2E8F0);
    final subtleText =
        isDark ? const Color(0xFF94A3B8) : const Color(0xFF64748B);

    return Scaffold(
      appBar: AppBar(
        title: Text(ticket.ticketNo),
        actions: [
          IconButton(
            icon: const Icon(Icons.share_outlined),
            onPressed: () {
              Clipboard.setData(
                ClipboardData(text: '稳骥工单 ${ticket.ticketNo} - ${ticket.title}'),
              );
              ScaffoldMessenger.of(context).showSnackBar(
                const SnackBar(content: Text('工单摘要已复制至剪贴板')),
              );
            },
          ),
        ],
      ),
      body: _isLoading
          ? const Center(child: CircularProgressIndicator())
          : (_isOfflineReadOnly && AppLockGateService().requiresUnlock)
              ? _buildAppLockGateCard(borderColor)
              : _detailError != null
                  ? _buildDetailErrorView(subtleText)
                  : Column(
                      children: [
                        if (_isOfflineReadOnly) _buildOfflineBanner(isDark),
                        _buildHeaderRiskPanel(
                          ticket,
                          surfaceColor: surfaceColor,
                          cs: cs,
                          subtleText: subtleText,
                        ),
                        Container(
                          color: surfaceColor,
                          child: TabBar(
                            controller: _tabController,
                            labelColor: cs.primary,
                            unselectedLabelColor: subtleText,
                            indicatorColor: cs.primary,
                            tabs: const [
                              Tab(text: 'SQL 变更脚本'),
                              Tab(text: '逆向回滚脚本'),
                              Tab(text: '风控与审批轨迹'),
                            ],
                          ),
                        ),
                        Divider(height: 1, color: borderColor),
                        Expanded(
                          child: TabBarView(
                            controller: _tabController,
                            children: [
                              _buildSqlAndCommentsTab(
                                _detail?.fullSql ?? ticket.sqlPreview,
                                'SQL 变更',
                              ),
                              _buildRollbackTab(
                                _detail?.rollbackSql ?? '-- 未配置自动回滚脚本',
                              ),
                              TicketTimelineAndMetaCard(
                                ticket: ticket,
                                detail: _detail,
                              ),
                            ],
                          ),
                        ),
                        _buildBottomActionBar(
                          ticket,
                          surfaceColor: surfaceColor,
                          borderColor: borderColor,
                          subtleText: subtleText,
                        ),
                      ],
                    ),
    );
  }

  Widget _buildAppLockGateCard(Color borderColor) {
    return Center(
      child: Padding(
        padding: const EdgeInsets.all(24),
        child: Card(
          key: const Key('ticket_detail_app_lock_gate_card'),
          elevation: 0,
          shape: RoundedRectangleBorder(
            borderRadius: BorderRadius.circular(14),
            side: BorderSide(color: borderColor),
          ),
          child: Padding(
            padding: const EdgeInsets.all(20),
            child: Column(
              mainAxisSize: MainAxisSize.min,
              children: [
                const Icon(
                  Icons.enhanced_encryption_outlined,
                  size: 42,
                  color: PacerTheme.primaryBlue,
                ),
                const SizedBox(height: 12),
                Text(
                  appTr('appLockGateLockedBanner'),
                  textAlign: TextAlign.center,
                  style: const TextStyle(
                    fontSize: 13.5,
                    fontWeight: FontWeight.bold,
                  ),
                ),
                const SizedBox(height: 14),
                ElevatedButton.icon(
                  key: const Key('ticket_detail_unlock_pin_btn'),
                  onPressed: _unlockAndViewOfflineDetail,
                  icon: const Icon(Icons.lock_open, size: 16),
                  label: Text(appTr('appLockUnlockAction')),
                ),
              ],
            ),
          ),
        ),
      ),
    );
  }

  Widget _buildDetailErrorView(Color subtleText) {
    return Center(
      child: Padding(
        padding: const EdgeInsets.all(24),
        child: Column(
          mainAxisSize: MainAxisSize.min,
          children: [
            const Icon(
              Icons.cloud_off_outlined,
              size: 44,
              color: PacerTheme.riskHigh,
            ),
            const SizedBox(height: 12),
            Text(
              _detailError!,
              textAlign: TextAlign.center,
              style: const TextStyle(fontSize: 13.5, color: PacerTheme.riskHigh),
            ),
            const SizedBox(height: 16),
            ElevatedButton.icon(
              onPressed: _loadDetail,
              icon: const Icon(Icons.refresh, size: 18),
              label: const Text('重新拉取真实工单详情'),
            ),
            if (_availableOfflineSnapshot != null ||
                _hasLockedOfflineSnapshot) ...[
              const SizedBox(height: 12),
              OutlinedButton.icon(
                key: const Key('ticket_detail_view_offline_cache_btn'),
                onPressed: _unlockAndViewOfflineDetail,
                icon: const Icon(Icons.offline_pin_outlined, size: 18),
                label: Text(appTr('offlineViewCachedSnapshot')),
              ),
              const SizedBox(height: 6),
              Text(
                appTr('offlineReadOnlyBanner'),
                style: TextStyle(fontSize: 11.5, color: subtleText),
              ),
            ],
          ],
        ),
      ),
    );
  }

  Widget _buildOfflineBanner(bool isDark) {
    return Container(
      key: const Key('ticket_detail_offline_banner'),
      width: double.infinity,
      color: PacerTheme.riskMedium.withValues(alpha: isDark ? 0.24 : 0.12),
      padding: const EdgeInsets.symmetric(horizontal: 14, vertical: 9),
      child: Row(
        children: [
          const Icon(
            Icons.lock_clock_outlined,
            size: 18,
            color: PacerTheme.riskMedium,
          ),
          const SizedBox(width: 8),
          Expanded(
            child: Column(
              crossAxisAlignment: CrossAxisAlignment.start,
              children: [
                Text(
                  appTr('offlineReadOnlyBanner'),
                  style: const TextStyle(
                    fontSize: 12.5,
                    fontWeight: FontWeight.bold,
                    color: PacerTheme.riskMedium,
                  ),
                ),
                if (_offlineSavedAt != null)
                  Text(
                    '本地加密快照时间：${formatCompactTimestamp(_offlineSavedAt)}',
                    style: TextStyle(
                      fontSize: 11,
                      color: isDark
                          ? const Color(0xFFFDE68A)
                          : const Color(0xFF92400E),
                    ),
                  ),
              ],
            ),
          ),
          TextButton(
            key: const Key('ticket_detail_offline_retry_btn'),
            onPressed: _loadDetail,
            child: Text(appTr('refresh')),
          ),
        ],
      ),
    );
  }

  Widget _buildHeaderRiskPanel(
    SqlTicket ticket, {
    required Color surfaceColor,
    required ColorScheme cs,
    required Color subtleText,
  }) {
    return Container(
      color: surfaceColor,
      padding: const EdgeInsets.all(16),
      child: Column(
        crossAxisAlignment: CrossAxisAlignment.start,
        children: [
          Row(
            children: [
              Container(
                padding: const EdgeInsets.symmetric(horizontal: 6, vertical: 2),
                decoration: BoxDecoration(
                  color: PacerTheme.primaryBlue.withValues(alpha: 0.1),
                  borderRadius: BorderRadius.circular(4),
                ),
                child: Text(
                  ticket.changeType,
                  style: const TextStyle(
                    fontSize: 11,
                    fontWeight: FontWeight.bold,
                    color: PacerTheme.primaryBlue,
                  ),
                ),
              ),
              const SizedBox(width: 8),
              Expanded(
                child: Text(
                  ticket.title,
                  style: TextStyle(
                    fontSize: 16,
                    fontWeight: FontWeight.bold,
                    color: cs.onSurface,
                  ),
                ),
              ),
            ],
          ),
          const SizedBox(height: 12),
          Row(
            children: [
              Icon(Icons.dns, size: 14, color: subtleText),
              const SizedBox(width: 6),
              Text(
                '${ticket.instanceName} / ${ticket.dbName}',
                style: TextStyle(
                  fontSize: 13,
                  color: cs.onSurface.withValues(alpha: 0.85),
                  fontWeight: FontWeight.w500,
                ),
              ),
            ],
          ),
          const SizedBox(height: 12),
          Container(
            padding: const EdgeInsets.all(12),
            decoration: BoxDecoration(
              color: ticket.riskColor.withValues(alpha: 0.08),
              borderRadius: BorderRadius.circular(8),
              border: Border.all(
                color: ticket.riskColor.withValues(alpha: 0.3),
              ),
            ),
            child: Row(
              children: [
                Container(
                  padding: const EdgeInsets.all(8),
                  decoration: BoxDecoration(
                    color: ticket.riskColor.withValues(alpha: 0.15),
                    shape: BoxShape.circle,
                  ),
                  child: Icon(Icons.shield, color: ticket.riskColor, size: 24),
                ),
                const SizedBox(width: 12),
                Expanded(
                  child: Column(
                    crossAxisAlignment: CrossAxisAlignment.start,
                    children: [
                      Row(
                        children: [
                          Text(
                            'AST 风控评分: ${ticket.riskScore} / 100',
                            style: TextStyle(
                              fontSize: 13,
                              fontWeight: FontWeight.bold,
                              color: ticket.riskColor,
                            ),
                          ),
                          const SizedBox(width: 8),
                          Text(
                            ticket.riskLabel,
                            style: TextStyle(
                              fontSize: 11,
                              fontWeight: FontWeight.w600,
                              color: ticket.riskColor,
                            ),
                          ),
                        ],
                      ),
                      const SizedBox(height: 2),
                      Text(
                        'Dry-Run 推演: 影响预估 ${ticket.expectedRows} 行 | 语法合规通过',
                        style: TextStyle(fontSize: 11, color: subtleText),
                      ),
                    ],
                  ),
                ),
              ],
            ),
          ),
        ],
      ),
    );
  }

  Widget _buildBottomActionBar(
    SqlTicket ticket, {
    required Color surfaceColor,
    required Color borderColor,
    required Color subtleText,
  }) {
    if (ticket.status == TicketStatus.pending) {
      return Container(
        padding: const EdgeInsets.symmetric(horizontal: 16, vertical: 12),
        decoration: BoxDecoration(
          color: surfaceColor,
          border: Border(top: BorderSide(color: borderColor)),
          boxShadow: [
            BoxShadow(
              color: Colors.black.withValues(alpha: 0.06),
              blurRadius: 8,
              offset: const Offset(0, -2),
            ),
          ],
        ),
        child: SafeArea(
          child: Column(
            mainAxisSize: MainAxisSize.min,
            children: [
              if (_isOfflineReadOnly)
                Padding(
                  padding: const EdgeInsets.only(bottom: 8),
                  child: Row(
                    children: [
                      const Icon(
                        Icons.info_outline,
                        size: 14,
                        color: PacerTheme.riskMedium,
                      ),
                      const SizedBox(width: 6),
                      Expanded(
                        child: Text(
                          appTr('offlineApprovalDisabled'),
                          style: const TextStyle(
                            fontSize: 11.5,
                            color: PacerTheme.riskMedium,
                            fontWeight: FontWeight.w500,
                          ),
                        ),
                      ),
                    ],
                  ),
                ),
              Row(
                children: [
                  OutlinedButton(
                    key: const Key('ticket_detail_urge_btn'),
                    onPressed: _isOfflineReadOnly
                        ? null
                        : () => showTicketUrgeDialog(
                              context: context,
                              ticketId: widget.ticket.id,
                            ),
                    style: OutlinedButton.styleFrom(
                      side: BorderSide(color: borderColor),
                      padding: const EdgeInsets.symmetric(
                        horizontal: 14,
                        vertical: 12,
                      ),
                    ),
                    child: const Text('催办'),
                  ),
                  const SizedBox(width: 8),
                  OutlinedButton(
                    key: const Key('ticket_detail_reject_btn'),
                    onPressed: _isOfflineReadOnly
                        ? null
                        : () => showTicketRejectDialog(
                              context: context,
                              ticketId: widget.ticket.id,
                              onRejectedSuccess: () {
                                if (mounted) Navigator.of(context).pop();
                              },
                            ),
                    style: OutlinedButton.styleFrom(
                      side: BorderSide(
                        color: _isOfflineReadOnly
                            ? borderColor
                            : const Color(0xFFFCA5A5),
                      ),
                      padding: const EdgeInsets.symmetric(
                        horizontal: 14,
                        vertical: 12,
                      ),
                    ),
                    child: Text(
                      '驳回',
                      style: TextStyle(
                        color: _isOfflineReadOnly
                            ? subtleText
                            : PacerTheme.riskHigh,
                      ),
                    ),
                  ),
                  const SizedBox(width: 8),
                  Expanded(
                    child: ElevatedButton.icon(
                      key: const Key('ticket_detail_approve_btn'),
                      onPressed: _isOfflineReadOnly
                          ? null
                          : () => showTicketApprovalSheet(
                                context: context,
                                onCommit: ({
                                  required String executionMode,
                                  String? scheduledTime,
                                  required int batchSize,
                                  required int intervalMs,
                                  required String comment,
                                }) =>
                                    _approveWithStepUpRetry(
                                  executionMode: executionMode,
                                  scheduledTime: scheduledTime,
                                  batchSize: batchSize,
                                  intervalMs: intervalMs,
                                  comment: comment,
                                ),
                              ),
                      icon: const Icon(Icons.check_circle_outline, size: 18),
                      label: const Text('审批通过 / 配置步态'),
                    ),
                  ),
                ],
              ),
            ],
          ),
        ),
      );
    }

    if (ticket.status == TicketStatus.waitingExecution) {
      return Container(
        padding: const EdgeInsets.symmetric(horizontal: 16, vertical: 12),
        decoration: BoxDecoration(
          color: surfaceColor,
          border: Border(top: BorderSide(color: borderColor)),
          boxShadow: [
            BoxShadow(
              color: Colors.black.withValues(alpha: 0.06),
              blurRadius: 8,
              offset: const Offset(0, -2),
            ),
          ],
        ),
        child: SafeArea(
          child: SizedBox(
            width: double.infinity,
            child: ElevatedButton.icon(
              key: const Key('ticket_detail_execute_now_btn'),
              onPressed: (_executingNow || _isOfflineReadOnly)
                  ? null
                  : () => _executeNowWithStepUpRetry(),
              icon: _executingNow
                  ? const SizedBox(
                      width: 16,
                      height: 16,
                      child: CircularProgressIndicator(
                        strokeWidth: 2,
                        color: Colors.white,
                      ),
                    )
                  : const Icon(Icons.flash_on, size: 18),
              label: Text(_executingNow ? '正在触发执行...' : '立即触发流式执行'),
            ),
          ),
        ),
      );
    }

    return const SizedBox.shrink();
  }

  Widget _buildSqlAndCommentsTab(String sqlText, String typeName) {
    final lines = sqlText.replaceAll('\r\n', '\n').split('\n');
    return ListView(
      padding: EdgeInsets.zero,
      children: [
        Material(
          color: const Color(0xFF0F172A),
          child: Padding(
            padding: const EdgeInsets.all(14),
            child: Column(
              crossAxisAlignment: CrossAxisAlignment.start,
              children: [
                Row(
                  children: [
                    const Icon(Icons.code, color: Color(0xFF38BDF8), size: 16),
                    const SizedBox(width: 6),
                    Expanded(
                      child: Text(
                        '$typeName (轻点行号可添加批注)',
                        style: const TextStyle(
                          color: Color(0xFF94A3B8),
                          fontSize: 12,
                          fontWeight: FontWeight.bold,
                        ),
                        overflow: TextOverflow.ellipsis,
                      ),
                    ),
                    InkWell(
                      onTap: () {
                        Clipboard.setData(ClipboardData(text: sqlText));
                        ScaffoldMessenger.of(context).showSnackBar(
                          SnackBar(content: Text('$typeName 已复制到剪贴板')),
                        );
                      },
                      child: const Row(
                        children: [
                          Icon(Icons.copy, size: 14, color: Color(0xFF38BDF8)),
                          SizedBox(width: 4),
                          Text(
                            '复制文本',
                            style: TextStyle(
                              color: Color(0xFF38BDF8),
                              fontSize: 12,
                            ),
                          ),
                        ],
                      ),
                    ),
                  ],
                ),
                const SizedBox(height: 10),
                const Divider(color: Color(0xFF334155), height: 1),
                const SizedBox(height: 8),
                SingleChildScrollView(
                  scrollDirection: Axis.horizontal,
                  child: Column(
                    crossAxisAlignment: CrossAxisAlignment.start,
                    children: List.generate(lines.length, (index) {
                      final lineNo = index + 1;
                      return InkWell(
                        onTap: () => _commentsCardKey.currentState
                            ?.openAddCommentDialog(initialLine: lineNo),
                        child: Padding(
                          padding: const EdgeInsets.symmetric(vertical: 2),
                          child: Row(
                            crossAxisAlignment: CrossAxisAlignment.start,
                            children: [
                              SizedBox(
                                width: 38,
                                child: Text(
                                  'L$lineNo',
                                  style: const TextStyle(
                                    fontFamily: 'monospace',
                                    fontSize: 11.5,
                                    color: Color(0xFF64748B),
                                  ),
                                ),
                              ),
                              Text(
                                lines[index].isEmpty ? ' ' : lines[index],
                                style: const TextStyle(
                                  fontFamily: 'monospace',
                                  color: Color(0xFFE2E8F0),
                                  fontSize: 12.5,
                                  height: 1.45,
                                ),
                              ),
                            ],
                          ),
                        ),
                      );
                    }),
                  ),
                ),
              ],
            ),
          ),
        ),
        TicketBlastAndQualityCard(
          blastRadius: _blastRadius,
          loadingBlastRadius: _loadingBlastRadius,
          blastRadiusError: _blastRadiusError,
          qualityAssertions: _qualityAssertions,
          lastSuiteRun: _lastSuiteRun,
          loadingQualityAssertions: _loadingQualityAssertions,
          runningQualitySuite: _runningQualitySuite,
          qualityAssertionsError: _qualityAssertionsError,
          isOfflineReadOnly: _isOfflineReadOnly,
          onRefreshBlastRadius: () => _refreshBlastRadius(),
          onRunQualitySuite: _runQualityAssertionSuite,
        ),
        TicketPrCommentsCard(
          key: _commentsCardKey,
          ticketId: '${widget.ticket.id}',
          sqlText: sqlText,
          readOnly: _isOfflineReadOnly,
          offlineComments: _cachedComments,
          loader: widget.commentsLoader,
          onCommentsLoaded: (list) {
            _cachedComments = list;
            unawaited(_persistOfflineDetailContext());
          },
        ),
      ],
    );
  }

  Widget _buildRollbackTab(String rollbackSqlText) {
    return ListView(
      padding: const EdgeInsets.only(bottom: 16),
      children: [
        TicketRollbackSnapshotCard(
          snapshots: _rollbackSnapshots,
          loading: _loadingRollbackSnapshots,
          errorMessage: _rollbackSnapshotsError,
          creatingRestoreIds: _creatingRestoreIds,
          isOfflineReadOnly: _isOfflineReadOnly,
          onRefresh: () => _refreshRollbackSnapshots(_detail, true),
          onCreateRestoreTicket: _handleCreateRestoreTicket,
        ),
        Padding(
          padding: const EdgeInsets.symmetric(horizontal: 12),
          child: ClipRRect(
            borderRadius: BorderRadius.circular(14),
            child: Material(
              color: const Color(0xFF0F172A),
              child: Padding(
                padding: const EdgeInsets.all(16),
                child: Column(
                  crossAxisAlignment: CrossAxisAlignment.start,
                  children: [
                    Row(
                      children: [
                        const Icon(
                          Icons.code,
                          color: Color(0xFF38BDF8),
                          size: 16,
                        ),
                        const SizedBox(width: 6),
                        const Expanded(
                          child: Text(
                            '回滚脚本 (只读推演视图)',
                            style: TextStyle(
                              color: Color(0xFF94A3B8),
                              fontSize: 12,
                              fontWeight: FontWeight.bold,
                            ),
                          ),
                        ),
                        InkWell(
                          onTap: () {
                            Clipboard.setData(
                              ClipboardData(text: rollbackSqlText),
                            );
                            ScaffoldMessenger.of(context).showSnackBar(
                              const SnackBar(content: Text('回滚脚本 已复制到剪贴板')),
                            );
                          },
                          child: const Row(
                            children: [
                              Icon(
                                Icons.copy,
                                size: 14,
                                color: Color(0xFF38BDF8),
                              ),
                              SizedBox(width: 4),
                              Text(
                                '复制文本',
                                style: TextStyle(
                                  color: Color(0xFF38BDF8),
                                  fontSize: 12,
                                ),
                              ),
                            ],
                          ),
                        ),
                      ],
                    ),
                    const SizedBox(height: 12),
                    const Divider(color: Color(0xFF334155), height: 1),
                    const SizedBox(height: 12),
                    SelectableText(
                      rollbackSqlText,
                      style: const TextStyle(
                        fontFamily: 'monospace',
                        color: Color(0xFFE2E8F0),
                        fontSize: 13,
                        height: 1.5,
                      ),
                    ),
                  ],
                ),
              ),
            ),
          ),
        ),
      ],
    );
  }
}
