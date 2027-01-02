import 'dart:async';
import 'package:flutter/foundation.dart' show kDebugMode;
import 'package:flutter/material.dart';
import 'package:flutter/services.dart';
import '../l10n/app_localizations.dart';
import '../models/compliance_models.dart';
import '../models/ticket_model.dart';
import '../services/api_service.dart';
import '../services/app_lock_gate_service.dart';
import '../services/auth_service.dart';
import '../services/encrypted_offline_cache_service.dart';
import '../services/ticket_service.dart';
import '../theme/pacer_theme.dart';
import '../widgets/governance/app_lock_pin_sheet.dart';
import '../widgets/step_up_mfa_dialog.dart';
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

class TicketDetailScreen extends StatefulWidget {
  final SqlTicket ticket;
  final bool initialOfflineReadOnly;
  final OfflineTicketDetailSnapshot? initialOfflineSnapshot;
  final TicketDetailLoader? detailLoader;
  final TicketBlastRadiusAnalyzer? blastRadiusAnalyzer;
  final TicketQualityAssertionsLoader? qualityAssertionsLoader;
  final TicketQualitySuiteRunner? qualitySuiteRunner;
  final ReviewCommentsLoader? commentsLoader;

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
  });

  @override
  State<TicketDetailScreen> createState() => _TicketDetailScreenState();
}

class _TicketDetailScreenState extends State<TicketDetailScreen> with SingleTickerProviderStateMixin {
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
      final savedAt =
          await TicketService().probeOfflineTicketDetailSavedAt(widget.ticket.id);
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
    final cached = await TicketService().loadOfflineTicketDetail(widget.ticket.id);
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
        final savedAt =
            await TicketService().probeOfflineTicketDetailSavedAt(widget.ticket.id);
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
        widget.qualityAssertionsLoader == null) {
      return;
    }
    await Future.wait([
      _refreshBlastRadius(detail),
      _refreshQualityAssertions(detail),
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

  Future<void> _refreshQualityAssertions([SqlTicketDetail? explicitDetail]) async {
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

  void _showRejectDialog() {
    final reasonController = TextEditingController();
    showDialog<void>(
      context: context,
      builder: (ctx) => AlertDialog(
        title: const Text('驳回变更工单', style: TextStyle(fontSize: 16, fontWeight: FontWeight.bold)),
        content: Column(
          mainAxisSize: MainAxisSize.min,
          crossAxisAlignment: CrossAxisAlignment.start,
          children: [
            const Text('请填写具体的风控违规原因或修改建议：', style: TextStyle(fontSize: 13, color: Color(0xFF64748B))),
            const SizedBox(height: 10),
            TextField(
              controller: reasonController,
              maxLines: 3,
              decoration: const InputDecoration(
                hintText: '如：未命中复合索引、批量操作缺少限制、请收敛权限等',
                hintStyle: TextStyle(fontSize: 12),
              ),
            ),
          ],
        ),
        actions: [
          TextButton(
            onPressed: () => Navigator.of(ctx).pop(),
            child: const Text('取消'),
          ),
          ElevatedButton(
            style: ElevatedButton.styleFrom(backgroundColor: PacerTheme.riskHigh),
            onPressed: () async {
              final reason = reasonController.text.trim();
              if (reason.isEmpty) {
                ScaffoldMessenger.of(context).showSnackBar(
                  const SnackBar(
                    content: Text('请先填写驳回原因后再提交'),
                    backgroundColor: PacerTheme.riskMedium,
                  ),
                );
                return;
              }
              Navigator.of(ctx).pop();
              try {
                final success = await TicketService().rejectTicket(
                  ticketId: widget.ticket.id,
                  reason: reason,
                );
                if (!mounted) return;
                if (success) {
                  ScaffoldMessenger.of(context).showSnackBar(
                    const SnackBar(content: Text('已驳回工单，并触发告警通知申请人')),
                  );
                  Navigator.of(context).pop();
                } else {
                  ScaffoldMessenger.of(context).showSnackBar(
                    SnackBar(
                      content: Text(TicketService().errorMessage ?? '驳回工单失败，请检查网络连接后重试'),
                      backgroundColor: PacerTheme.riskHigh,
                    ),
                  );
                }
              } catch (e) {
                if (!mounted) return;
                ScaffoldMessenger.of(context).showSnackBar(
                  SnackBar(
                    content: Text('驳回工单异常：$e'),
                    backgroundColor: PacerTheme.riskHigh,
                  ),
                );
              }
            },
            child: const Text('确认驳回'),
          ),
        ],
      ),
    ).whenComplete(() {
      WidgetsBinding.instance.addPostFrameCallback((_) {
        reasonController.dispose();
      });
    });
  }

  void _showUrgeDialog() {
    showDialog<void>(
      context: context,
      builder: (ctx) => AlertDialog(
        title: const Text('生产工单催办', style: TextStyle(fontSize: 16, fontWeight: FontWeight.bold)),
        content: const Text(
          '将向当前审批席、生产 DBA 及架构专家发送多渠道加急短信与通知，确定催办？',
          style: TextStyle(fontSize: 13, color: Color(0xFF475569)),
        ),
        actions: [
          TextButton(
            onPressed: () => Navigator.of(ctx).pop(),
            child: const Text('取消'),
          ),
          ElevatedButton(
            onPressed: () async {
              Navigator.of(ctx).pop();
              try {
                final success = await TicketService().urgeTicket(widget.ticket.id);
                if (!mounted) return;
                if (success) {
                  ScaffoldMessenger.of(context).showSnackBar(
                    const SnackBar(content: Text('催办指令已发出，当前排队优先级已提升')),
                  );
                } else {
                  ScaffoldMessenger.of(context).showSnackBar(
                    const SnackBar(
                      content: Text('催办指令发送失败，请检查网络连接后重试'),
                      backgroundColor: PacerTheme.riskHigh,
                    ),
                  );
                }
              } catch (e) {
                if (!mounted) return;
                ScaffoldMessenger.of(context).showSnackBar(
                  SnackBar(
                    content: Text('催办请求异常：$e'),
                    backgroundColor: PacerTheme.riskHigh,
                  ),
                );
              }
            },
            child: const Text('发送催办'),
          ),
        ],
      ),
    );
  }

  void _showApprovalSheet() {
    String executionMode = 'SCHEDULED';
    int batchSize = 1000;
    int intervalMs = 20;
    final commentController = TextEditingController(text: '同意执行，已配置 Pacer 微批步态安全控速');
    final credentialController = TextEditingController();
    bool obscureCredential = true;
    final now = DateTime.now();
    DateTime scheduledDate = DateTime(now.year, now.month, now.day, 23, 30);
    if (scheduledDate.isBefore(now)) {
      scheduledDate = scheduledDate.add(const Duration(days: 1));
    }

    String formatDateTime(DateTime dt) {
      return '${dt.year}-${dt.month.toString().padLeft(2, '0')}-${dt.day.toString().padLeft(2, '0')} '
          '${dt.hour.toString().padLeft(2, '0')}:${dt.minute.toString().padLeft(2, '0')}:00';
    }

    showModalBottomSheet<void>(
      context: context,
      isScrollControlled: true,
      backgroundColor: Colors.transparent,
      builder: (ctx) => StatefulBuilder(
        builder: (sheetCtx, setSheetState) {
          final bottomInset = MediaQuery.of(sheetCtx).viewInsets.bottom;
          final maxHeight = MediaQuery.of(sheetCtx).size.height * 0.85;
          return Padding(
            padding: EdgeInsets.only(bottom: bottomInset),
            child: ConstrainedBox(
              constraints: BoxConstraints(maxHeight: maxHeight),
              child: Container(
                decoration: BoxDecoration(
                  color: Theme.of(sheetCtx).colorScheme.surface,
                  borderRadius: const BorderRadius.vertical(top: Radius.circular(20)),
                ),
                padding: const EdgeInsets.fromLTRB(20, 16, 20, 20),
                child: Column(
                  mainAxisSize: MainAxisSize.min,
                  crossAxisAlignment: CrossAxisAlignment.start,
                  children: [
                    // 顶部把手与标题
                    Center(
                      child: Container(
                        width: 40,
                        height: 4,
                        decoration: BoxDecoration(
                          color: const Color(0xFFCBD5E1),
                          borderRadius: BorderRadius.circular(2),
                        ),
                      ),
                    ),
                    const SizedBox(height: 16),
                    Row(
                      children: [
                        const Icon(Icons.verified, color: PacerTheme.accentCyan, size: 22),
                        const SizedBox(width: 8),
                        Expanded(
                          child: Text(
                            'Pacer 生产审批与步态配置',
                            style: TextStyle(
                              fontSize: 17,
                              fontWeight: FontWeight.bold,
                              color: Theme.of(sheetCtx).colorScheme.onSurface,
                            ),
                            overflow: TextOverflow.ellipsis,
                          ),
                        ),
                        IconButton(
                          icon: const Icon(Icons.close, size: 20),
                          onPressed: () => Navigator.of(ctx).pop(),
                        ),
                      ],
                    ),
                    const Divider(height: 20),

                    Flexible(
                      child: SingleChildScrollView(
                        child: Column(
                          crossAxisAlignment: CrossAxisAlignment.start,
                          children: [
                            // 执行模式选择
                            const Text(
                              '1. 选择执行模式 (Execution Mode)',
                              style: TextStyle(fontSize: 13, fontWeight: FontWeight.bold, color: Color(0xFF334155)),
                            ),
                            const SizedBox(height: 8),
                            Row(
                              children: [
                                _buildModeOption(
                                  label: '定时低峰窗口',
                                  value: 'SCHEDULED',
                                  icon: Icons.alarm,
                                  selected: executionMode == 'SCHEDULED',
                                  onTap: () => setSheetState(() => executionMode = 'SCHEDULED'),
                                ),
                                const SizedBox(width: 8),
                                _buildModeOption(
                                  label: '立即流式执行',
                                  value: 'IMMEDIATE',
                                  icon: Icons.flash_on,
                                  selected: executionMode == 'IMMEDIATE',
                                  onTap: () => setSheetState(() => executionMode = 'IMMEDIATE'),
                                ),
                                const SizedBox(width: 8),
                                _buildModeOption(
                                  label: '线下 DBA 托管',
                                  value: 'MANUAL_DBA',
                                  icon: Icons.shield,
                                  selected: executionMode == 'MANUAL_DBA',
                                  onTap: () => setSheetState(() => executionMode = 'MANUAL_DBA'),
                                ),
                              ],
                            ),

                            if (executionMode == 'SCHEDULED') ...[
                              const SizedBox(height: 14),
                              Container(
                                padding: const EdgeInsets.all(12),
                                decoration: BoxDecoration(
                                  color: const Color(0xFFFAF5FF),
                                  borderRadius: BorderRadius.circular(10),
                                  border: Border.all(color: const Color(0xFFE9D5FF)),
                                ),
                                child: Column(
                                  crossAxisAlignment: CrossAxisAlignment.start,
                                  children: [
                                    Row(
                                      children: [
                                        const Icon(Icons.calendar_month, color: Color(0xFF8B5CF6), size: 18),
                                        const SizedBox(width: 8),
                                        Expanded(
                                          child: Text(
                                            '计划执行窗口: ${formatDateTime(scheduledDate)}',
                                            style: const TextStyle(
                                              fontSize: 12.5,
                                              color: Color(0xFF6D28D9),
                                              fontWeight: FontWeight.bold,
                                            ),
                                          ),
                                        ),
                                        TextButton.icon(
                                          style: TextButton.styleFrom(
                                            padding: const EdgeInsets.symmetric(horizontal: 8, vertical: 4),
                                            minimumSize: Size.zero,
                                            tapTargetSize: MaterialTapTargetSize.shrinkWrap,
                                          ),
                                          onPressed: () async {
                                            final pickedDate = await showDatePicker(
                                              context: sheetCtx,
                                              initialDate: scheduledDate,
                                              firstDate: DateTime.now(),
                                              lastDate: DateTime.now().add(const Duration(days: 30)),
                                            );
                                            if (pickedDate == null || !sheetCtx.mounted) return;
                                            final pickedTime = await showTimePicker(
                                              context: sheetCtx,
                                              initialTime: TimeOfDay.fromDateTime(scheduledDate),
                                            );
                                            if (pickedTime == null) return;
                                            setSheetState(() {
                                              scheduledDate = DateTime(
                                                pickedDate.year,
                                                pickedDate.month,
                                                pickedDate.day,
                                                pickedTime.hour,
                                                pickedTime.minute,
                                              );
                                            });
                                          },
                                          icon: const Icon(Icons.edit_calendar, size: 15, color: Color(0xFF7C3AED)),
                                          label: const Text('自定义时间', style: TextStyle(fontSize: 12, color: Color(0xFF7C3AED))),
                                        ),
                                      ],
                                    ),
                                    const SizedBox(height: 8),
                                    Wrap(
                                      spacing: 8,
                                      children: [
                                        ActionChip(
                                          label: const Text('🌙 今晚 23:30', style: TextStyle(fontSize: 11)),
                                          visualDensity: VisualDensity.compact,
                                          onPressed: () {
                                            final n = DateTime.now();
                                            setSheetState(() {
                                              scheduledDate = DateTime(n.year, n.month, n.day, 23, 30);
                                            });
                                          },
                                        ),
                                        ActionChip(
                                          label: const Text('⏰ 次日凌晨 02:00', style: TextStyle(fontSize: 11)),
                                          visualDensity: VisualDensity.compact,
                                          onPressed: () {
                                            final n = DateTime.now().add(const Duration(days: 1));
                                            setSheetState(() {
                                              scheduledDate = DateTime(n.year, n.month, n.day, 2, 0);
                                            });
                                          },
                                        ),
                                        ActionChip(
                                          label: const Text('🌅 次日清晨 05:00', style: TextStyle(fontSize: 11)),
                                          visualDensity: VisualDensity.compact,
                                          onPressed: () {
                                            final n = DateTime.now().add(const Duration(days: 1));
                                            setSheetState(() {
                                              scheduledDate = DateTime(n.year, n.month, n.day, 5, 0);
                                            });
                                          },
                                        ),
                                      ],
                                    ),
                                  ],
                                ),
                              ),
                            ],

                            const SizedBox(height: 20),
                            // Pacer 微批步态控制调节
                            Container(
                              padding: const EdgeInsets.all(14),
                              decoration: BoxDecoration(
                                color: const Color(0xFFF0FDF4),
                                borderRadius: BorderRadius.circular(10),
                                border: Border.all(color: const Color(0xFFBBF7D0)),
                              ),
                              child: Column(
                                crossAxisAlignment: CrossAxisAlignment.start,
                                children: [
                                  const Row(
                                    children: [
                                      Icon(Icons.tune, color: Color(0xFF10B981), size: 18),
                                      SizedBox(width: 6),
                                      Expanded(
                                        child: Text(
                                          '2. 稳骥 Pacer 微批步态安全控速 (零抖动引擎)',
                                          style: TextStyle(fontSize: 13, fontWeight: FontWeight.bold, color: Color(0xFF065F46)),
                                        ),
                                      ),
                                    ],
                                  ),
                                  const SizedBox(height: 12),
                                  // 单批切片大小
                                  Row(
                                    mainAxisAlignment: MainAxisAlignment.spaceBetween,
                                    children: [
                                      const Text('单批数据量 (Rows/Batch):', style: TextStyle(fontSize: 12, color: Color(0xFF374151))),
                                      Text('$batchSize 行/批', style: const TextStyle(fontSize: 13, fontWeight: FontWeight.bold, color: PacerTheme.primaryBlue)),
                                    ],
                                  ),
                                  Slider(
                                    value: batchSize.toDouble(),
                                    min: 500,
                                    max: 5000,
                                    divisions: 9,
                                    activeColor: const Color(0xFF10B981),
                                    onChanged: (val) {
                                      setSheetState(() => batchSize = val.toInt());
                                    },
                                  ),

                                  // 微批休眠间隔
                                  Row(
                                    mainAxisAlignment: MainAxisAlignment.spaceBetween,
                                    children: [
                                      const Text('批次休眠间隔 (Interval):', style: TextStyle(fontSize: 12, color: Color(0xFF374151))),
                                      Text('$intervalMs ms', style: const TextStyle(fontSize: 13, fontWeight: FontWeight.bold, color: PacerTheme.primaryBlue)),
                                    ],
                                  ),
                                  Slider(
                                    value: intervalMs.toDouble(),
                                    min: 10,
                                    max: 100,
                                    divisions: 9,
                                    activeColor: const Color(0xFF10B981),
                                    onChanged: (val) {
                                      setSheetState(() => intervalMs = val.toInt());
                                    },
                                  ),

                                  const Divider(color: Color(0xFFBBF7D0), height: 16),
                                  Text(
                                    '💡 步态推演预估: 吞吐约 ${(batchSize / (intervalMs + 5) * 1000).toInt()} 行/秒，锁持有耗时 < 3ms，主从复制延迟增量 ~0ms。',
                                    style: const TextStyle(fontSize: 11, color: Color(0xFF047857)),
                                  ),
                                ],
                              ),
                            ),

                            const SizedBox(height: 20),
                            // DBA 审批意见
                            const Text(
                              '3. 审批决策批注',
                              style: TextStyle(fontSize: 13, fontWeight: FontWeight.bold, color: Color(0xFF334155)),
                            ),
                            const SizedBox(height: 8),
                            TextField(
                              controller: commentController,
                              maxLines: 2,
                              decoration: const InputDecoration(
                                hintText: '输入审批批注...',
                                hintStyle: TextStyle(fontSize: 12),
                              ),
                            ),

                            const SizedBox(height: 16),
                            // 安全核验口令（正式环境必填）
                            Text(
                              kDebugMode ? '4. 安全密码 / 口令二次核验（调试模式选填）' : '4. 安全密码 / 口令二次核验（必填）',
                              style: const TextStyle(fontSize: 13, fontWeight: FontWeight.bold, color: Color(0xFF334155)),
                            ),
                            const SizedBox(height: 8),
                            TextField(
                              controller: credentialController,
                              obscureText: obscureCredential,
                              decoration: InputDecoration(
                                hintText: '请输入当前审批账号密码或访问令牌以确认放行',
                                hintStyle: const TextStyle(fontSize: 12),
                                prefixIcon: const Icon(Icons.lock_outline, size: 18),
                                suffixIcon: IconButton(
                                  icon: Icon(
                                    obscureCredential ? Icons.visibility_off : Icons.visibility,
                                    size: 18,
                                  ),
                                  onPressed: () => setSheetState(() => obscureCredential = !obscureCredential),
                                ),
                              ),
                            ),
                          ],
                        ),
                      ),
                    ),

                    const SizedBox(height: 12),
                    ElevatedButton.icon(
                      onPressed: () async {
                        final commentText = commentController.text.trim();
                        final secret = credentialController.text.trim();
                        if (!kDebugMode && secret.isEmpty) {
                          ScaffoldMessenger.of(context).showSnackBar(
                            const SnackBar(
                              content: Text('请先输入当前账号密码或安全口令完成审批核验'),
                              backgroundColor: PacerTheme.riskMedium,
                            ),
                          );
                          return;
                        }
                        Navigator.of(ctx).pop();

                        final verified = await AuthService().loginWithBiometrics(passwordOrToken: secret);
                        if (!mounted) return;
                        if (!verified) {
                          ScaffoldMessenger.of(context).showSnackBar(
                            SnackBar(
                              content: Text(AuthService().lastError ?? '身份核验未通过，已取消审批操作'),
                              backgroundColor: PacerTheme.riskHigh,
                            ),
                          );
                          return;
                        }

                        final formattedDate = formatDateTime(scheduledDate);
                        await _approveWithStepUpRetry(
                          executionMode: executionMode,
                          scheduledTime:
                              executionMode == 'SCHEDULED' ? formattedDate : null,
                          batchSize: batchSize,
                          intervalMs: intervalMs,
                          comment: commentText,
                        );
                      },
                      icon: const Icon(Icons.verified_user_outlined, size: 20),
                      label: const Center(
                        child: Text('安全核验并批准执行', style: TextStyle(fontSize: 15, fontWeight: FontWeight.bold)),
                      ),
                    ),
                  ],
                ),
              ),
            ),
          );
        },
      ),
    ).whenComplete(() {
      WidgetsBinding.instance.addPostFrameCallback((_) {
        commentController.dispose();
        credentialController.dispose();
      });
    });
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

  Widget _buildModeOption({
    required String label,
    required String value,
    required IconData icon,
    required bool selected,
    required VoidCallback onTap,
  }) {
    return Expanded(
      child: InkWell(
        onTap: onTap,
        borderRadius: BorderRadius.circular(8),
        child: Container(
          padding: const EdgeInsets.symmetric(vertical: 10, horizontal: 6),
          decoration: BoxDecoration(
            color: selected ? PacerTheme.primaryBlue.withValues(alpha: 0.08) : const Color(0xFFF8FAFC),
            borderRadius: BorderRadius.circular(8),
            border: Border.all(
              color: selected ? PacerTheme.primaryBlue : const Color(0xFFE2E8F0),
              width: selected ? 1.5 : 1,
            ),
          ),
          child: Column(
            children: [
              Icon(icon, size: 20, color: selected ? PacerTheme.primaryBlue : const Color(0xFF64748B)),
              const SizedBox(height: 4),
              Text(
                label,
                textAlign: TextAlign.center,
                style: TextStyle(
                  fontSize: 11,
                  fontWeight: selected ? FontWeight.bold : FontWeight.normal,
                  color: selected ? PacerTheme.primaryBlue : const Color(0xFF475569),
                ),
              ),
            ],
          ),
        ),
      ),
    );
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
              Clipboard.setData(ClipboardData(text: '稳骥工单 ${ticket.ticketNo} - ${ticket.title}'));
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
              ? Center(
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
                )
              : _detailError != null
              ? Center(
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
                          style: const TextStyle(
                            fontSize: 13.5,
                            color: PacerTheme.riskHigh,
                          ),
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
                )
              : Column(
                  children: [
                    if (_isOfflineReadOnly)
                      Container(
                        key: const Key('ticket_detail_offline_banner'),
                        width: double.infinity,
                        color: PacerTheme.riskMedium
                            .withValues(alpha: isDark ? 0.24 : 0.12),
                        padding: const EdgeInsets.symmetric(
                          horizontal: 14,
                          vertical: 9,
                        ),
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
                      ),

                    // 1. 顶部基础信息与 AST 风控得分面板
                    Container(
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

                      // 目标数据库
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

                      // AST 风控预检条
                      Container(
                        padding: const EdgeInsets.all(12),
                        decoration: BoxDecoration(
                          color: ticket.riskColor.withValues(alpha: 0.08),
                          borderRadius: BorderRadius.circular(8),
                          border: Border.all(color: ticket.riskColor.withValues(alpha: 0.3)),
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
                ),

                // 2. Tab 切换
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

                // 3. Tab 内容
                Expanded(
                  child: TabBarView(
                    controller: _tabController,
                    children: [
                      // SQL 变更脚本 + 字段爆炸半径 & SQL 质量断言核验 + PR 行级评审批注
                      _buildSqlAndCommentsTab(
                        _detail?.fullSql ?? ticket.sqlPreview,
                        'SQL 变更',
                      ),

                      // 逆向回滚脚本
                      _buildSqlViewer(
                        _detail?.rollbackSql ?? '-- 未配置自动回滚脚本',
                        '回滚脚本',
                      ),

                      // 风控规则与审批流转
                      _buildAuditAndTimelineView(),
                    ],
                  ),
                ),

                // 4. 底部审批 / 立即执行操作栏（离线只读快照状态下全部写按钮强制禁用）
                if (ticket.status == TicketStatus.pending)
                  Container(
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
                                onPressed:
                                    _isOfflineReadOnly ? null : _showUrgeDialog,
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
                                onPressed:
                                    _isOfflineReadOnly ? null : _showRejectDialog,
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
                                      : _showApprovalSheet,
                                  icon: const Icon(
                                    Icons.check_circle_outline,
                                    size: 18,
                                  ),
                                  label: const Text('审批通过 / 配置步态'),
                                ),
                              ),
                            ],
                          ),
                        ],
                      ),
                    ),
                  )
                else if (ticket.status == TicketStatus.waitingExecution)
                  Container(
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
                  ),
              ],
            ),
    );
  }

  Widget _buildSqlAndCommentsTab(String sqlText, String typeName) {
    final lines = sqlText.replaceAll('\r\n', '\n').split('\n');
    return ListView(
      padding: EdgeInsets.zero,
      children: [
        Container(
          color: const Color(0xFF0F172A),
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
        _buildColumnBlastRadiusCard(),
        _buildSqlQualityAssertionsCard(),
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

  Widget _buildColumnBlastRadiusCard() {
    final theme = Theme.of(context);
    final cs = theme.colorScheme;
    final isDark = theme.brightness == Brightness.dark;
    final borderColor =
        isDark ? const Color(0xFF334155) : const Color(0xFFE2E8F0);
    final subtleText =
        isDark ? const Color(0xFF94A3B8) : const Color(0xFF64748B);
    final blast = _blastRadius;
    final accentColor = blast == null
        ? PacerTheme.primaryBlue
        : (blast.isHighRisk
            ? PacerTheme.riskHigh
            : (blast.isMediumRisk ? PacerTheme.riskMedium : PacerTheme.riskLow));

    return Container(
      key: const Key('ticket_blast_radius_card'),
      margin: const EdgeInsets.fromLTRB(12, 12, 12, 0),
      padding: const EdgeInsets.all(14),
      decoration: BoxDecoration(
        color: cs.surface,
        borderRadius: BorderRadius.circular(14),
        border: Border.all(
          color: blast != null && blast.isHighRisk
              ? PacerTheme.riskHigh.withValues(alpha: 0.55)
              : borderColor,
        ),
      ),
      child: Column(
        crossAxisAlignment: CrossAxisAlignment.start,
        children: [
          Row(
            children: [
              Icon(Icons.hub_outlined, size: 18, color: accentColor),
              const SizedBox(width: 6),
              Expanded(
                child: Text(
                  appTr('blastRadiusTitle'),
                  style: TextStyle(
                    fontSize: 14,
                    fontWeight: FontWeight.bold,
                    color: cs.onSurface,
                  ),
                ),
              ),
              if (blast != null)
                Container(
                  padding: const EdgeInsets.symmetric(
                    horizontal: 8,
                    vertical: 3,
                  ),
                  decoration: BoxDecoration(
                    color: accentColor.withValues(alpha: 0.14),
                    borderRadius: BorderRadius.circular(10),
                  ),
                  child: Text(
                    blast.riskGradeLabel,
                    style: TextStyle(
                      fontSize: 11,
                      fontWeight: FontWeight.bold,
                      color: accentColor,
                    ),
                  ),
                ),
              const SizedBox(width: 6),
              TextButton.icon(
                key: const Key('ticket_blast_radius_refresh_btn'),
                style: TextButton.styleFrom(
                  visualDensity: VisualDensity.compact,
                  padding:
                      const EdgeInsets.symmetric(horizontal: 8, vertical: 4),
                ),
                onPressed: (_isOfflineReadOnly || _loadingBlastRadius)
                    ? null
                    : () => _refreshBlastRadius(),
                icon: _loadingBlastRadius
                    ? const SizedBox(
                        width: 12,
                        height: 12,
                        child: CircularProgressIndicator(strokeWidth: 2),
                      )
                    : const Icon(Icons.radar_outlined, size: 15),
                label: Text(
                  appTr('blastRadiusRunAction'),
                  style: const TextStyle(fontSize: 11.5),
                ),
              ),
            ],
          ),
          const SizedBox(height: 8),
          if (_loadingBlastRadius)
            const Padding(
              padding: EdgeInsets.symmetric(vertical: 12),
              child: Center(
                child: SizedBox(
                  width: 20,
                  height: 20,
                  child: CircularProgressIndicator(strokeWidth: 2),
                ),
              ),
            )
          else if (blast != null) ...[
            Text(
              blast.hasImpacts
                  ? appTr(
                      'blastRadiusImpactedCount',
                      {'count': blast.effectiveImpactedCount},
                    )
                  : appTr('blastRadiusNoImpact'),
              style: TextStyle(
                fontSize: 12.5,
                fontWeight: FontWeight.w600,
                color: blast.hasImpacts ? accentColor : PacerTheme.riskLow,
              ),
            ),
            if (blast.summary.isNotEmpty) ...[
              const SizedBox(height: 4),
              Text(
                blast.summary,
                style: TextStyle(fontSize: 12, color: subtleText, height: 1.35),
              ),
            ],
            if (blast.droppedColumns.isNotEmpty ||
                blast.modifiedColumns.isNotEmpty) ...[
              const SizedBox(height: 8),
              Wrap(
                spacing: 6,
                runSpacing: 6,
                children: [
                  ...blast.droppedColumns.map(
                    (col) => _buildMiniChip('DROP $col', PacerTheme.riskHigh),
                  ),
                  ...blast.modifiedColumns.map(
                    (col) =>
                        _buildMiniChip('MODIFY $col', PacerTheme.riskMedium),
                  ),
                ],
              ),
            ],
            if (blast.impactedObjects.isNotEmpty) ...[
              const SizedBox(height: 10),
              ...blast.impactedObjects.take(6).map((obj) {
                final objColor =
                    obj.isHighRisk ? PacerTheme.riskHigh : PacerTheme.accentCyan;
                return Container(
                  width: double.infinity,
                  margin: const EdgeInsets.only(bottom: 6),
                  padding: const EdgeInsets.all(9),
                  decoration: BoxDecoration(
                    color: isDark
                        ? const Color(0xFF0F172A)
                        : const Color(0xFFF8FAFC),
                    borderRadius: BorderRadius.circular(8),
                    border: Border.all(color: borderColor),
                  ),
                  child: Column(
                    crossAxisAlignment: CrossAxisAlignment.start,
                    children: [
                      Wrap(
                        spacing: 6,
                        runSpacing: 4,
                        crossAxisAlignment: WrapCrossAlignment.center,
                        children: [
                          _buildMiniChip(obj.targetTypeLabel, objColor),
                          Text(
                            obj.targetName,
                            style: TextStyle(
                              fontSize: 12.5,
                              fontWeight: FontWeight.bold,
                              color: cs.onSurface,
                            ),
                          ),
                          if (obj.inheritedMaskLevel != null)
                            _buildMiniChip(
                              '脱敏 ${obj.inheritedMaskLevel}',
                              PacerTheme.riskMedium,
                            ),
                        ],
                      ),
                      if (obj.sourceColumn.isNotEmpty ||
                          obj.targetColumn.isNotEmpty) ...[
                        const SizedBox(height: 4),
                        Text(
                          '${obj.sourceTable.isNotEmpty ? '${obj.sourceTable}.' : ''}${obj.sourceColumn} → ${obj.targetColumn}',
                          style: TextStyle(
                            fontFamily: 'monospace',
                            fontSize: 11,
                            color: subtleText,
                          ),
                        ),
                      ],
                    ],
                  ),
                );
              }),
            ],
          ] else if (_blastRadiusError != null)
            Text(
              _blastRadiusError!,
              style: TextStyle(fontSize: 12, color: subtleText),
            )
          else
            Text(
              appTr('blastRadiusNoImpact'),
              style: TextStyle(fontSize: 12, color: subtleText),
            ),
        ],
      ),
    );
  }

  Widget _buildSqlQualityAssertionsCard() {
    final theme = Theme.of(context);
    final cs = theme.colorScheme;
    final isDark = theme.brightness == Brightness.dark;
    final borderColor =
        isDark ? const Color(0xFF334155) : const Color(0xFFE2E8F0);
    final subtleText =
        isDark ? const Color(0xFF94A3B8) : const Color(0xFF64748B);
    final blockerFailedCount = _lastSuiteRun?.blockerFailedCount ??
        _qualityAssertions.where((a) => a.isBlockerFailed).length;
    final passedCount = _lastSuiteRun?.passedCount ??
        _qualityAssertions.where((a) => a.isPassed).length;

    return Container(
      key: const Key('ticket_quality_assertions_card'),
      margin: const EdgeInsets.fromLTRB(12, 12, 12, 0),
      padding: const EdgeInsets.all(14),
      decoration: BoxDecoration(
        color: cs.surface,
        borderRadius: BorderRadius.circular(14),
        border: Border.all(
          color: blockerFailedCount > 0
              ? PacerTheme.riskHigh.withValues(alpha: 0.6)
              : borderColor,
        ),
      ),
      child: Column(
        crossAxisAlignment: CrossAxisAlignment.start,
        children: [
          Row(
            children: [
              Icon(
                Icons.rule_folder_outlined,
                size: 18,
                color: blockerFailedCount > 0
                    ? PacerTheme.riskHigh
                    : PacerTheme.riskLow,
              ),
              const SizedBox(width: 6),
              Expanded(
                child: Text(
                  appTr('qualityAssertionsTitle'),
                  style: TextStyle(
                    fontSize: 14,
                    fontWeight: FontWeight.bold,
                    color: cs.onSurface,
                  ),
                ),
              ),
              FilledButton.tonalIcon(
                key: const Key('ticket_quality_run_suite_btn'),
                style: FilledButton.styleFrom(
                  visualDensity: VisualDensity.compact,
                  padding:
                      const EdgeInsets.symmetric(horizontal: 10, vertical: 6),
                ),
                onPressed: (_isOfflineReadOnly || _runningQualitySuite)
                    ? null
                    : _runQualityAssertionSuite,
                icon: _runningQualitySuite
                    ? const SizedBox(
                        width: 13,
                        height: 13,
                        child: CircularProgressIndicator(strokeWidth: 2),
                      )
                    : const Icon(Icons.playlist_play_rounded, size: 16),
                label: Text(
                  appTr('qualityAssertionsRunAction'),
                  style: const TextStyle(fontSize: 11.5),
                ),
              ),
            ],
          ),
          const SizedBox(height: 8),
          if (_qualityAssertions.isNotEmpty)
            Padding(
              padding: const EdgeInsets.only(bottom: 8),
              child: Wrap(
                spacing: 6,
                runSpacing: 6,
                children: [
                  _buildMiniChip(
                    '通过 $passedCount/${_qualityAssertions.length}',
                    PacerTheme.riskLow,
                  ),
                  if (blockerFailedCount > 0)
                    _buildMiniChip(
                      '${appTr('qualityAssertionsBlockerBadge')} ($blockerFailedCount)',
                      PacerTheme.riskHigh,
                    ),
                ],
              ),
            ),
          if (_loadingQualityAssertions)
            const Padding(
              padding: EdgeInsets.symmetric(vertical: 12),
              child: Center(
                child: SizedBox(
                  width: 20,
                  height: 20,
                  child: CircularProgressIndicator(strokeWidth: 2),
                ),
              ),
            )
          else if (_qualityAssertions.isEmpty)
            Text(
              _qualityAssertionsError ?? appTr('qualityAssertionsEmpty'),
              style: TextStyle(fontSize: 12, color: subtleText),
            )
          else
            ..._qualityAssertions.take(6).map((item) {
              final statusColor = item.isPassed
                  ? PacerTheme.riskLow
                  : (item.isFailed ? PacerTheme.riskHigh : PacerTheme.riskMedium);
              return Container(
                key: Key('ticket_quality_assertion_${item.id}'),
                width: double.infinity,
                margin: const EdgeInsets.only(bottom: 6),
                padding: const EdgeInsets.all(9),
                decoration: BoxDecoration(
                  color: isDark
                      ? const Color(0xFF0F172A)
                      : const Color(0xFFF8FAFC),
                  borderRadius: BorderRadius.circular(8),
                  border: Border.all(
                    color: item.isBlockerFailed
                        ? PacerTheme.riskHigh.withValues(alpha: 0.5)
                        : borderColor,
                  ),
                ),
                child: Column(
                  crossAxisAlignment: CrossAxisAlignment.start,
                  children: [
                    Row(
                      children: [
                        Expanded(
                          child: Text(
                            item.suiteName,
                            style: TextStyle(
                              fontSize: 12.5,
                              fontWeight: FontWeight.bold,
                              color: cs.onSurface,
                            ),
                            overflow: TextOverflow.ellipsis,
                          ),
                        ),
                        const SizedBox(width: 6),
                        _buildMiniChip(item.statusLabel, statusColor),
                      ],
                    ),
                    const SizedBox(height: 4),
                    Wrap(
                      spacing: 6,
                      runSpacing: 4,
                      children: [
                        _buildMiniChip(
                          item.assertionType,
                          PacerTheme.primaryBlue,
                        ),
                        _buildMiniChip(
                          item.severity,
                          item.isBlocker
                              ? PacerTheme.riskHigh
                              : PacerTheme.riskMedium,
                        ),
                        if (item.targetTable.isNotEmpty)
                          _buildMiniChip(item.targetTable, subtleText),
                      ],
                    ),
                    if (item.lastDetail.trim().isNotEmpty) ...[
                      const SizedBox(height: 4),
                      Text(
                        item.lastDetail.trim(),
                        style: TextStyle(fontSize: 11.5, color: subtleText),
                      ),
                    ],
                  ],
                ),
              );
            }),
        ],
      ),
    );
  }

  Widget _buildMiniChip(String text, Color color) {
    return Container(
      padding: const EdgeInsets.symmetric(horizontal: 7, vertical: 2.5),
      decoration: BoxDecoration(
        color: color.withValues(alpha: 0.13),
        borderRadius: BorderRadius.circular(6),
      ),
      child: Text(
        text,
        style: TextStyle(
          fontSize: 11,
          fontWeight: FontWeight.w600,
          color: color,
        ),
      ),
    );
  }

  Widget _buildSqlViewer(String sqlText, String typeName) {
    return Container(
      color: const Color(0xFF0F172A),
      padding: const EdgeInsets.all(16),
      child: Column(
        crossAxisAlignment: CrossAxisAlignment.start,
        children: [
          Row(
            children: [
              const Icon(Icons.code, color: Color(0xFF38BDF8), size: 16),
              const SizedBox(width: 6),
              Text(
                '$typeName (只读推演视图)',
                style: const TextStyle(color: Color(0xFF94A3B8), fontSize: 12, fontWeight: FontWeight.bold),
              ),
              const Spacer(),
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
                    Text('复制文本', style: TextStyle(color: Color(0xFF38BDF8), fontSize: 12)),
                  ],
                ),
              ),
            ],
          ),
          const SizedBox(height: 12),
          const Divider(color: Color(0xFF334155), height: 1),
          const SizedBox(height: 12),
          Expanded(
            child: SingleChildScrollView(
              child: SelectableText(
                sqlText,
                style: const TextStyle(
                  fontFamily: 'monospace',
                  color: Color(0xFFE2E8F0),
                  fontSize: 13,
                  height: 1.5,
                ),
              ),
            ),
          ),
        ],
      ),
    );
  }

  Widget _buildAuditAndTimelineView() {
    final rules = _detail?.astRiskRules ?? [];
    final suggestions = _detail?.dbaSuggestions ?? [];
    final steps = _detail?.timeline ?? [];
    final isHighRisk = widget.ticket.riskLevel == RiskLevel.high ||
        widget.ticket.changeType == 'DDL' ||
        widget.ticket.expectedRows > 1000;

    return ListView(
      padding: const EdgeInsets.all(16),
      children: [
        // 0. BPMN 2.0 智能条件分支全景看板 (移动端 5 阶段卡片)
        _buildMobileBpmnFlowCard(isHighRisk),
        const SizedBox(height: 18),

        // AST 命中的风控规则
        const Text('AST 语义扫描命中规则', style: TextStyle(fontSize: 14, fontWeight: FontWeight.bold, color: Color(0xFF0F172A))),
        const SizedBox(height: 8),
        ...rules.map((rule) => Container(
              margin: const EdgeInsets.only(bottom: 8),
              padding: const EdgeInsets.all(10),
              decoration: BoxDecoration(
                color: const Color(0xFFFEF2F2),
                borderRadius: BorderRadius.circular(6),
                border: Border.all(color: const Color(0xFFFECACA)),
              ),
              child: Text(rule, style: const TextStyle(fontSize: 12, color: Color(0xFF991B1B), height: 1.4)),
            )),

        const SizedBox(height: 16),
        // DBA 决策建议
        const Text('Pacer 智能决策建议', style: TextStyle(fontSize: 14, fontWeight: FontWeight.bold, color: Color(0xFF0F172A))),
        const SizedBox(height: 8),
        ...suggestions.map((sug) => Container(
              margin: const EdgeInsets.only(bottom: 8),
              padding: const EdgeInsets.all(10),
              decoration: BoxDecoration(
                color: const Color(0xFFF0FDF4),
                borderRadius: BorderRadius.circular(6),
                border: Border.all(color: const Color(0xFFBBF7D0)),
              ),
              child: Text(sug, style: const TextStyle(fontSize: 12, color: Color(0xFF166534), height: 1.4)),
            )),

        const SizedBox(height: 16),
        // 审批轨迹 Timeline
        const Text('工单审批与流转轨迹', style: TextStyle(fontSize: 14, fontWeight: FontWeight.bold, color: Color(0xFF0F172A))),
        const SizedBox(height: 12),
        ...steps.map((step) => Padding(
              padding: const EdgeInsets.only(bottom: 16),
              child: Row(
                crossAxisAlignment: CrossAxisAlignment.start,
                children: [
                  Column(
                    children: [
                      Container(
                        width: 12,
                        height: 12,
                        decoration: const BoxDecoration(
                          shape: BoxShape.circle,
                          color: PacerTheme.accentCyan,
                        ),
                      ),
                      Container(
                        width: 2,
                        height: 40,
                        color: const Color(0xFFCBD5E1),
                      ),
                    ],
                  ),
                  const SizedBox(width: 12),
                  Expanded(
                    child: Column(
                      crossAxisAlignment: CrossAxisAlignment.start,
                      children: [
                        Row(
                          children: [
                            Text(step.nodeName, style: const TextStyle(fontSize: 13, fontWeight: FontWeight.bold, color: Color(0xFF1E293B))),
                            const Spacer(),
                            Text(step.time, style: const TextStyle(fontSize: 11, color: Color(0xFF94A3B8))),
                          ],
                        ),
                        const SizedBox(height: 2),
                        Text('经办人: ${step.operator} · 状态: ${step.status}', style: const TextStyle(fontSize: 12, color: Color(0xFF64748B))),
                        if (step.comment != null) ...[
                          const SizedBox(height: 4),
                          Text('意见: ${step.comment}', style: const TextStyle(fontSize: 12, color: Color(0xFF334155))),
                        ],
                      ],
                    ),
                  ),
                ],
              ),
            )),
      ],
    );
  }

  Widget _buildMobileBpmnFlowCard(bool isHighRisk) {
    return Container(
      padding: const EdgeInsets.all(14),
      decoration: BoxDecoration(
        color: Colors.white,
        borderRadius: BorderRadius.circular(12),
        border: Border.all(color: const Color(0xFFCBD5E1)),
        boxShadow: [
          BoxShadow(
            color: Colors.black.withValues(alpha: 0.03),
            blurRadius: 8,
            offset: const Offset(0, 2),
          ),
        ],
      ),
      child: Column(
        crossAxisAlignment: CrossAxisAlignment.start,
        children: [
          Row(
            children: [
              Container(
                padding: const EdgeInsets.all(5),
                decoration: BoxDecoration(
                  color: const Color(0xFFEFF6FF),
                  borderRadius: BorderRadius.circular(6),
                ),
                child: const Icon(Icons.account_tree_outlined, size: 16, color: Color(0xFF2563EB)),
              ),
              const SizedBox(width: 8),
              const Expanded(
                child: Text(
                  'BPMN 2.0 智能条件分支流转图',
                  style: TextStyle(fontSize: 13.5, fontWeight: FontWeight.bold, color: Color(0xFF0F172A)),
                ),
              ),
              Container(
                padding: const EdgeInsets.symmetric(horizontal: 8, vertical: 3),
                decoration: BoxDecoration(
                  color: isHighRisk ? const Color(0xFFFEF2F2) : const Color(0xFFEFF6FF),
                  borderRadius: BorderRadius.circular(12),
                  border: Border.all(
                    color: isHighRisk ? const Color(0xFFFCA5A5) : const Color(0xFF93C5FD),
                  ),
                ),
                child: Text(
                  isHighRisk ? '🔥 命中左分支 (DBA复核)' : '⚡ 命中右分支 (组长初审)',
                  style: TextStyle(
                    fontSize: 10.5,
                    fontWeight: FontWeight.bold,
                    color: isHighRisk ? const Color(0xFFDC2626) : const Color(0xFF1D4ED8),
                  ),
                ),
              ),
            ],
          ),
          const SizedBox(height: 8),
          Container(
            width: double.infinity,
            padding: const EdgeInsets.symmetric(horizontal: 10, vertical: 6),
            decoration: BoxDecoration(
              color: const Color(0xFFFFFBEB),
              borderRadius: BorderRadius.circular(6),
              border: Border.all(color: const Color(0xFFFDE68A)),
            ),
            child: Text(
              'SpEL 排他网关: #{affectRows > 1000 || hasDdl == true} (当前预估 ${widget.ticket.expectedRows} 行)',
              style: const TextStyle(fontSize: 11, fontFamily: 'monospace', color: Color(0xFFB45309)),
            ),
          ),
          const SizedBox(height: 12),
          // 5阶段节点流转展示
          Row(
            children: [
              _buildStagePill('01 发起', '已提交', const Color(0xFF10B981), true),
              _buildStageArrow(),
              _buildStagePill('02 网关', isHighRisk ? 'TRUE' : 'FALSE', const Color(0xFFD97706), true),
              _buildStageArrow(),
              Expanded(
                child: Column(
                  children: [
                    Container(
                      width: double.infinity,
                      padding: const EdgeInsets.symmetric(horizontal: 8, vertical: 6),
                      decoration: BoxDecoration(
                        color: isHighRisk ? const Color(0xFFFEF2F2) : const Color(0xFFF8FAFC),
                        borderRadius: BorderRadius.circular(8),
                        border: Border.all(
                          color: isHighRisk ? const Color(0xFFDC2626) : const Color(0xFFCBD5E1),
                          width: isHighRisk ? 1.5 : 1,
                        ),
                      ),
                      child: Text(
                        '🔥 核心DBA安全复核',
                        textAlign: TextAlign.center,
                        style: TextStyle(
                          fontSize: 10.5,
                          fontWeight: isHighRisk ? FontWeight.bold : FontWeight.normal,
                          color: isHighRisk ? const Color(0xFFB91C1C) : const Color(0xFF94A3B8),
                        ),
                      ),
                    ),
                    const SizedBox(height: 4),
                    Container(
                      width: double.infinity,
                      padding: const EdgeInsets.symmetric(horizontal: 8, vertical: 6),
                      decoration: BoxDecoration(
                        color: !isHighRisk ? const Color(0xFFEFF6FF) : const Color(0xFFF8FAFC),
                        borderRadius: BorderRadius.circular(8),
                        border: Border.all(
                          color: !isHighRisk ? const Color(0xFF2563EB) : const Color(0xFFCBD5E1),
                          width: !isHighRisk ? 1.5 : 1,
                        ),
                      ),
                      child: Text(
                        '⚡ 开发组长初审',
                        textAlign: TextAlign.center,
                        style: TextStyle(
                          fontSize: 10.5,
                          fontWeight: !isHighRisk ? FontWeight.bold : FontWeight.normal,
                          color: !isHighRisk ? const Color(0xFF1D4ED8) : const Color(0xFF94A3B8),
                        ),
                      ),
                    ),
                  ],
                ),
              ),
              _buildStageArrow(),
              _buildStagePill(
                '04 执行',
                widget.ticket.status == TicketStatus.executed ? '已完成' : 'JDBC流式',
                const Color(0xFF059669),
                widget.ticket.status == TicketStatus.executed || widget.ticket.status == TicketStatus.running,
              ),
            ],
          ),
        ],
      ),
    );
  }

  Widget _buildStagePill(String step, String label, Color color, bool active) {
    return Container(
      padding: const EdgeInsets.symmetric(horizontal: 8, vertical: 8),
      decoration: BoxDecoration(
        color: active ? color.withValues(alpha: 0.1) : const Color(0xFFF8FAFC),
        borderRadius: BorderRadius.circular(8),
        border: Border.all(color: active ? color : const Color(0xFFCBD5E1)),
      ),
      child: Column(
        children: [
          Text(step, style: TextStyle(fontSize: 9.5, fontWeight: FontWeight.bold, color: active ? color : const Color(0xFF64748B))),
          const SizedBox(height: 2),
          Text(label, style: TextStyle(fontSize: 10.5, fontWeight: FontWeight.w600, color: active ? const Color(0xFF0F172A) : const Color(0xFF94A3B8))),
        ],
      ),
    );
  }

  Widget _buildStageArrow() {
    return const Padding(
      padding: EdgeInsets.symmetric(horizontal: 3),
      child: Icon(Icons.arrow_forward, size: 13, color: Color(0xFF94A3B8)),
    );
  }
}
