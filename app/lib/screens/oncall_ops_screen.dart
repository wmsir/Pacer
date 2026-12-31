import 'package:flutter/material.dart';
import 'package:flutter/services.dart';
import '../l10n/app_localizations.dart';
import '../models/db_instance_model.dart';
import '../models/oncall_ops_models.dart';
import '../services/api_service.dart';
import '../services/cluster_service.dart';
import '../theme/pacer_theme.dart';
import '../widgets/step_up_mfa_dialog.dart';

export '../models/oncall_ops_models.dart';

typedef OnCallInstancesLoader = Future<List<DbInstance>> Function();
typedef OnCallSessionsLoader = Future<List<DbSessionItem>> Function(int instanceId);
typedef OnCallSessionKiller = Future<void> Function(
  int instanceId,
  int sessionId, {
  String? stepUpToken,
});
typedef OnCallSlowQueriesLoader = Future<List<SlowQueryItem>> Function(int instanceId);
typedef OnCallIndexAdvisorLoader = Future<IndexAdvisorResult> Function(
  int instanceId,
  String sqlText, {
  String? dbName,
});
typedef OnCallStepUpRequester = Future<String?> Function(
  BuildContext context,
  int instanceId,
  int sessionId,
);

/// 移动端值班应急运维台：活跃/阻塞会话 MFA 核验强杀 + Top 慢 SQL 智能索引诊断
class OnCallOpsScreen extends StatefulWidget {
  final int? initialInstanceId;
  final OnCallInstancesLoader? instancesLoader;
  final OnCallSessionsLoader? sessionsLoader;
  final OnCallSessionKiller? sessionKiller;
  final OnCallSlowQueriesLoader? slowQueriesLoader;
  final OnCallIndexAdvisorLoader? indexAdvisorLoader;
  final OnCallStepUpRequester? stepUpTokenRequester;

  const OnCallOpsScreen({
    super.key,
    this.initialInstanceId,
    this.instancesLoader,
    this.sessionsLoader,
    this.sessionKiller,
    this.slowQueriesLoader,
    this.indexAdvisorLoader,
    this.stepUpTokenRequester,
  });

  @override
  State<OnCallOpsScreen> createState() => _OnCallOpsScreenState();
}

class _OnCallOpsScreenState extends State<OnCallOpsScreen>
    with SingleTickerProviderStateMixin {
  late final TabController _tabController;

  List<DbInstance> _instances = [];
  int? _selectedInstanceId;
  bool _loadingInstances = true;

  List<DbSessionItem> _sessions = [];
  bool _loadingSessions = false;
  String? _sessionsError;
  String _sessionFilter = 'ALL'; // ALL | ACTIVE | BLOCKING
  final Set<int> _killingSessionIds = {};

  List<SlowQueryItem> _slowQueries = [];
  bool _loadingSlowQueries = false;
  String? _slowQueriesError;

  final Map<int, IndexAdvisorResult> _advisorResults = {};
  final Map<int, String> _advisorErrors = {};
  final Set<int> _diagnosingIndices = {};

  @override
  void initState() {
    super.initState();
    _tabController = TabController(length: 2, vsync: this);
    LocaleController.instance.addListener(_onLocaleChange);
    _bootstrap();
  }

  void _onLocaleChange() {
    if (mounted) setState(() {});
  }

  @override
  void dispose() {
    LocaleController.instance.removeListener(_onLocaleChange);
    _tabController.dispose();
    super.dispose();
  }

  Future<void> _bootstrap() async {
    setState(() => _loadingInstances = true);
    try {
      List<DbInstance> loaded;
      if (widget.instancesLoader != null) {
        loaded = await widget.instancesLoader!();
      } else {
        if (ClusterService().instances.isEmpty) {
          await ClusterService().fetchInstances();
        }
        loaded = List<DbInstance>.from(ClusterService().instances);
      }
      if (!mounted) return;

      int? chosenId;
      if (widget.initialInstanceId != null &&
          loaded.any((i) => i.id == widget.initialInstanceId)) {
        chosenId = widget.initialInstanceId;
      } else if (loaded.isNotEmpty) {
        chosenId = loaded.first.id;
      }

      setState(() {
        _instances = loaded;
        _selectedInstanceId = chosenId;
        _loadingInstances = false;
      });

      if (chosenId != null) {
        await _refreshActiveInstanceData(chosenId);
      }
    } catch (e) {
      if (!mounted) return;
      setState(() {
        _loadingInstances = false;
        _sessionsError = '加载数据库实例列表失败：$e';
      });
    }
  }

  Future<void> _refreshActiveInstanceData(int instanceId) async {
    await Future.wait([
      _loadSessions(instanceId),
      _loadSlowQueries(instanceId),
    ]);
  }

  Future<void> _loadSessions(int instanceId) async {
    setState(() {
      _loadingSessions = true;
      _sessionsError = null;
    });
    try {
      final loader = widget.sessionsLoader ?? ApiService().fetchInstanceSessions;
      final list = await loader(instanceId);
      if (!mounted || _selectedInstanceId != instanceId) return;
      // 阻塞和长耗时会话置顶展示，便于值班秒级处置
      final sorted = List<DbSessionItem>.from(list)
        ..sort((a, b) {
          if (a.isBlocking != b.isBlocking) return a.isBlocking ? -1 : 1;
          if (a.isActive != b.isActive) return a.isActive ? -1 : 1;
          return b.timeSeconds.compareTo(a.timeSeconds);
        });
      setState(() {
        _sessions = sorted;
        _loadingSessions = false;
      });
    } catch (e) {
      if (!mounted || _selectedInstanceId != instanceId) return;
      setState(() {
        _loadingSessions = false;
        _sessionsError = '获取会话列表失败：$e';
      });
    }
  }

  Future<void> _loadSlowQueries(int instanceId) async {
    setState(() {
      _loadingSlowQueries = true;
      _slowQueriesError = null;
      _advisorResults.clear();
      _advisorErrors.clear();
    });
    try {
      final loader = widget.slowQueriesLoader ??
          (id) => ApiService().fetchSlowQueries(id);
      final list = await loader(instanceId);
      if (!mounted || _selectedInstanceId != instanceId) return;
      setState(() {
        _slowQueries = list;
        _loadingSlowQueries = false;
      });
    } catch (e) {
      if (!mounted || _selectedInstanceId != instanceId) return;
      setState(() {
        _loadingSlowQueries = false;
        _slowQueriesError = '拉取慢查询分析数据失败：$e';
      });
    }
  }

  Future<void> _handleKillSession(DbSessionItem session) async {
    final instanceId = _selectedInstanceId;
    if (instanceId == null || _killingSessionIds.contains(session.id)) return;

    final String? stepUpToken;
    if (widget.stepUpTokenRequester != null) {
      stepUpToken = await widget.stepUpTokenRequester!(
        context,
        instanceId,
        session.id,
      );
    } else {
      stepUpToken = await StepUpMfaDialog.show(
        context,
        actionCode: 'SESSION_KILL',
        targetRef: '$instanceId:${session.id}',
        actionTitle: '强杀数据库会话 #${session.id}',
        hintMessage:
            '终止线上活跃或阻塞会话前须完成二次身份核验，验证通过后将立即携带安全令牌下发 KILL 指令。',
      );
    }

    if (!mounted || stepUpToken == null || stepUpToken.trim().isEmpty) return;

    setState(() => _killingSessionIds.add(session.id));
    try {
      final killer = widget.sessionKiller ?? ApiService().killInstanceSession;
      await killer(instanceId, session.id, stepUpToken: stepUpToken.trim());
      if (!mounted) return;
      ScaffoldMessenger.of(context).showSnackBar(
        SnackBar(
          content: Text('会话 #${session.id} 已通过 MFA 核验并安全终止'),
          backgroundColor: PacerTheme.riskLow,
        ),
      );
      await _loadSessions(instanceId);
    } catch (e) {
      if (!mounted) return;
      ScaffoldMessenger.of(context).showSnackBar(
        SnackBar(
          content: Text('终止会话 #${session.id} 失败：$e'),
          backgroundColor: PacerTheme.riskHigh,
        ),
      );
    } finally {
      if (mounted) {
        setState(() => _killingSessionIds.remove(session.id));
      }
    }
  }

  Future<void> _handleDiagnoseSlowSql(int index, SlowQueryItem item) async {
    final instanceId = _selectedInstanceId;
    if (instanceId == null || _diagnosingIndices.contains(index)) return;

    setState(() {
      _diagnosingIndices.add(index);
      _advisorErrors.remove(index);
    });
    try {
      final advisor =
          widget.indexAdvisorLoader ?? ApiService().analyzeSlowQueryIndex;
      final res = await advisor(
        instanceId,
        item.effectiveSql,
        dbName: item.schemaName.isNotEmpty ? item.schemaName : null,
      );
      if (!mounted) return;
      setState(() {
        _advisorResults[index] = res;
      });
    } catch (e) {
      if (!mounted) return;
      setState(() {
        _advisorErrors[index] = '智能索引诊断失败：$e';
      });
    } finally {
      if (mounted) {
        setState(() => _diagnosingIndices.remove(index));
      }
    }
  }

  Future<void> _copyDdl(String ddl) async {
    await Clipboard.setData(ClipboardData(text: ddl));
    if (!mounted) return;
    ScaffoldMessenger.of(context).showSnackBar(
      const SnackBar(
        content: Text('已复制索引 DDL 至剪贴板'),
        backgroundColor: PacerTheme.riskLow,
      ),
    );
  }

  List<DbSessionItem> get _filteredSessions {
    switch (_sessionFilter) {
      case 'ACTIVE':
        return _sessions.where((s) => s.isActive).toList();
      case 'BLOCKING':
        return _sessions.where((s) => s.isBlocking).toList();
      default:
        return _sessions;
    }
  }

  @override
  Widget build(BuildContext context) {
    final theme = Theme.of(context);
    final cs = theme.colorScheme;
    final isDark = theme.brightness == Brightness.dark;
    final borderColor =
        isDark ? const Color(0xFF334155) : const Color(0xFFE2E8F0);
    final subtleText =
        isDark ? const Color(0xFF94A3B8) : const Color(0xFF64748B);

    return Scaffold(
      appBar: AppBar(
        title: Text(appTr('oncallTitle')),
        actions: [
          IconButton(
            tooltip: appTr('refresh'),
            icon: const Icon(Icons.refresh),
            onPressed: _selectedInstanceId == null
                ? _bootstrap
                : () => _refreshActiveInstanceData(_selectedInstanceId!),
          ),
        ],
        bottom: TabBar(
          controller: _tabController,
          labelColor: cs.primary,
          unselectedLabelColor: subtleText,
          indicatorColor: cs.primary,
          tabs: [
            Tab(
              icon: const Icon(Icons.bolt_outlined, size: 18),
              text: appTr('oncallTabSessions'),
            ),
            Tab(
              icon: const Icon(Icons.speed_outlined, size: 18),
              text: appTr('oncallTabSlowSql'),
            ),
          ],
        ),
      ),
      body: Column(
        children: [
          // 顶部目标实例切换栏
          Container(
            width: double.infinity,
            padding: const EdgeInsets.fromLTRB(16, 12, 16, 12),
            decoration: BoxDecoration(
              color: cs.surface,
              border: Border(bottom: BorderSide(color: borderColor)),
            ),
            child: _loadingInstances
                ? const Row(
                    children: [
                      SizedBox(
                        width: 18,
                        height: 18,
                        child: CircularProgressIndicator(strokeWidth: 2),
                      ),
                      SizedBox(width: 10),
                      Text('正在加载目标实例清单...'),
                    ],
                  )
                : _instances.isEmpty
                    ? Row(
                        children: [
                          Icon(Icons.dns_outlined, size: 18, color: subtleText),
                          const SizedBox(width: 8),
                          Expanded(
                            child: Text(
                              '暂无可操作的数据库实例，请先登录或刷新同步',
                              style: TextStyle(fontSize: 13, color: subtleText),
                            ),
                          ),
                          TextButton(
                            onPressed: _bootstrap,
                            child: Text(appTr('refresh')),
                          ),
                        ],
                      )
                    : DropdownButtonFormField<int>(
                        key: const Key('oncall_instance_selector'),
                        value: _selectedInstanceId,
                        isExpanded: true,
                        decoration: InputDecoration(
                          labelText: appTr('oncallSelectInstance'),
                          prefixIcon: const Icon(Icons.dns_outlined, size: 18),
                          isDense: true,
                          contentPadding: const EdgeInsets.symmetric(
                            horizontal: 12,
                            vertical: 10,
                          ),
                        ),
                        items: _instances.map((inst) {
                          return DropdownMenuItem<int>(
                            value: inst.id,
                            child: Row(
                              children: [
                                Container(
                                  width: 8,
                                  height: 8,
                                  decoration: BoxDecoration(
                                    shape: BoxShape.circle,
                                    color: inst.statusColor,
                                  ),
                                ),
                                const SizedBox(width: 8),
                                Expanded(
                                  child: Text(
                                    '${inst.instanceName} (${inst.dbType})',
                                    overflow: TextOverflow.ellipsis,
                                    style: const TextStyle(fontSize: 13.5),
                                  ),
                                ),
                                const SizedBox(width: 6),
                                Container(
                                  padding: const EdgeInsets.symmetric(
                                    horizontal: 6,
                                    vertical: 1.5,
                                  ),
                                  decoration: BoxDecoration(
                                    color: inst.env == 'PROD'
                                        ? PacerTheme.riskHigh.withValues(alpha: 0.14)
                                        : PacerTheme.accentCyan.withValues(alpha: 0.14),
                                    borderRadius: BorderRadius.circular(4),
                                  ),
                                  child: Text(
                                    inst.env,
                                    style: TextStyle(
                                      fontSize: 10,
                                      fontWeight: FontWeight.bold,
                                      color: inst.env == 'PROD'
                                          ? PacerTheme.riskHigh
                                          : PacerTheme.accentCyan,
                                    ),
                                  ),
                                ),
                              ],
                            ),
                          );
                        }).toList(),
                        onChanged: (newId) {
                          if (newId == null || newId == _selectedInstanceId) {
                            return;
                          }
                          setState(() => _selectedInstanceId = newId);
                          _refreshActiveInstanceData(newId);
                        },
                      ),
          ),

          // 应急运维双页签主体
          Expanded(
            child: TabBarView(
              controller: _tabController,
              children: [
                _buildSessionsTab(context, isDark, subtleText, borderColor),
                _buildSlowQueriesTab(context, isDark, subtleText, borderColor),
              ],
            ),
          ),
        ],
      ),
    );
  }

  // =========================================================================
  // Tab 1: 活跃与阻塞会话
  // =========================================================================

  Widget _buildSessionsTab(
    BuildContext context,
    bool isDark,
    Color subtleText,
    Color borderColor,
  ) {
    final activeCount = _sessions.where((s) => s.isActive).length;
    final blockingCount = _sessions.where((s) => s.isBlocking).length;
    final longCount = _sessions.where((s) => s.isLongRunning).length;
    final visible = _filteredSessions;

    return RefreshIndicator(
      onRefresh: () async {
        if (_selectedInstanceId != null) {
          await _loadSessions(_selectedInstanceId!);
        }
      },
      child: ListView(
        physics: const AlwaysScrollableScrollPhysics(),
        padding: const EdgeInsets.all(16),
        children: [
          // 实时会话状态汇总条
          Row(
            children: [
              _buildMetricPill(
                '全部会话',
                '${_sessions.length}',
                PacerTheme.primaryBlue,
                isDark,
              ),
              const SizedBox(width: 8),
              _buildMetricPill(
                '活跃执行',
                '$activeCount',
                PacerTheme.accentCyan,
                isDark,
              ),
              const SizedBox(width: 8),
              _buildMetricPill(
                '阻塞等待',
                '$blockingCount',
                blockingCount > 0 ? PacerTheme.riskHigh : PacerTheme.riskLow,
                isDark,
              ),
              const SizedBox(width: 8),
              _buildMetricPill(
                '慢执行 ≥10s',
                '$longCount',
                longCount > 0 ? PacerTheme.riskMedium : subtleText,
                isDark,
              ),
            ],
          ),
          const SizedBox(height: 12),

          // 筛选胶囊
          SingleChildScrollView(
            scrollDirection: Axis.horizontal,
            child: Row(
              children: [
                ChoiceChip(
                  label: Text('全部 (${_sessions.length})'),
                  selected: _sessionFilter == 'ALL',
                  onSelected: (_) => setState(() => _sessionFilter = 'ALL'),
                ),
                const SizedBox(width: 8),
                ChoiceChip(
                  label: Text('仅活跃 ($activeCount)'),
                  selected: _sessionFilter == 'ACTIVE',
                  onSelected: (_) => setState(() => _sessionFilter = 'ACTIVE'),
                ),
                const SizedBox(width: 8),
                ChoiceChip(
                  label: Text('仅阻塞 ($blockingCount)'),
                  selected: _sessionFilter == 'BLOCKING',
                  onSelected: (_) => setState(() => _sessionFilter = 'BLOCKING'),
                ),
              ],
            ),
          ),
          const SizedBox(height: 12),

          if (_loadingSessions)
            const Padding(
              padding: EdgeInsets.symmetric(vertical: 48),
              child: Center(child: CircularProgressIndicator()),
            )
          else if (_sessionsError != null)
            _buildErrorBox(
              _sessionsError!,
              onRetry: _selectedInstanceId == null
                  ? null
                  : () => _loadSessions(_selectedInstanceId!),
              isDark: isDark,
            )
          else if (visible.isEmpty)
            _buildEmptyBox(
              icon: Icons.verified_outlined,
              title: '当前无匹配的活动或阻塞会话',
              subtitle: '下拉刷新可实时同步目标实例最新会话状态',
              isDark: isDark,
              borderColor: borderColor,
              subtleText: subtleText,
            )
          else
            ...visible.map(
              (session) => _buildSessionCard(
                context,
                session,
                isDark,
                subtleText,
                borderColor,
              ),
            ),
        ],
      ),
    );
  }

  Widget _buildSessionCard(
    BuildContext context,
    DbSessionItem session,
    bool isDark,
    Color subtleText,
    Color borderColor,
  ) {
    final cs = Theme.of(context).colorScheme;
    final killing = _killingSessionIds.contains(session.id);
    final timeColor = session.timeSeconds >= 30
        ? PacerTheme.riskHigh
        : (session.timeSeconds >= 10
            ? PacerTheme.riskMedium
            : PacerTheme.riskLow);
    final codeBg = isDark ? const Color(0xFF0F172A) : const Color(0xFFF8FAFC);

    return Card(
      margin: const EdgeInsets.only(bottom: 12),
      elevation: 0,
      shape: RoundedRectangleBorder(
        borderRadius: BorderRadius.circular(14),
        side: BorderSide(
          color: session.isBlocking
              ? PacerTheme.riskHigh.withValues(alpha: 0.7)
              : borderColor,
          width: session.isBlocking ? 1.4 : 1,
        ),
      ),
      child: Padding(
        padding: const EdgeInsets.all(14),
        child: Column(
          crossAxisAlignment: CrossAxisAlignment.start,
          children: [
            Row(
              children: [
                Container(
                  padding: const EdgeInsets.symmetric(
                    horizontal: 8,
                    vertical: 3,
                  ),
                  decoration: BoxDecoration(
                    color: cs.primary.withValues(alpha: 0.12),
                    borderRadius: BorderRadius.circular(6),
                  ),
                  child: Text(
                    '#${session.id}',
                    style: TextStyle(
                      fontFamily: 'monospace',
                      fontSize: 12,
                      fontWeight: FontWeight.bold,
                      color: cs.primary,
                    ),
                  ),
                ),
                const SizedBox(width: 8),
                Container(
                  padding: const EdgeInsets.symmetric(
                    horizontal: 7,
                    vertical: 3,
                  ),
                  decoration: BoxDecoration(
                    color: timeColor.withValues(alpha: 0.14),
                    borderRadius: BorderRadius.circular(6),
                  ),
                  child: Text(
                    '${session.timeSeconds}s',
                    style: TextStyle(
                      fontSize: 11.5,
                      fontWeight: FontWeight.bold,
                      color: timeColor,
                    ),
                  ),
                ),
                const SizedBox(width: 6),
                if (session.isBlocking)
                  Container(
                    padding: const EdgeInsets.symmetric(
                      horizontal: 7,
                      vertical: 3,
                    ),
                    decoration: BoxDecoration(
                      color: PacerTheme.riskHigh.withValues(alpha: 0.15),
                      borderRadius: BorderRadius.circular(6),
                    ),
                    child: Text(
                      appTr('oncallBlockingTag'),
                      style: const TextStyle(
                        fontSize: 11,
                        fontWeight: FontWeight.bold,
                        color: PacerTheme.riskHigh,
                      ),
                    ),
                  ),
                const Spacer(),
                Text(
                  session.command,
                  style: TextStyle(
                    fontSize: 11.5,
                    fontWeight: FontWeight.w600,
                    color: subtleText,
                  ),
                ),
              ],
            ),
            const SizedBox(height: 8),
            Wrap(
              spacing: 12,
              runSpacing: 4,
              children: [
                Text(
                  '账号：${session.user}@${session.host}',
                  style: TextStyle(fontSize: 12, color: subtleText),
                ),
                if (session.db.isNotEmpty)
                  Text(
                    '库名：${session.db}',
                    style: TextStyle(fontSize: 12, color: subtleText),
                  ),
                if (session.state.isNotEmpty)
                  Text(
                    '状态：${session.state}',
                    style: TextStyle(
                      fontSize: 12,
                      fontWeight: session.isBlocking
                          ? FontWeight.w600
                          : FontWeight.normal,
                      color: session.isBlocking
                          ? PacerTheme.riskHigh
                          : subtleText,
                    ),
                  ),
              ],
            ),
            const SizedBox(height: 10),
            Container(
              width: double.infinity,
              padding: const EdgeInsets.all(10),
              decoration: BoxDecoration(
                color: codeBg,
                borderRadius: BorderRadius.circular(8),
                border: Border.all(color: borderColor),
              ),
              child: Text(
                session.sqlPreview,
                maxLines: 4,
                overflow: TextOverflow.ellipsis,
                style: TextStyle(
                  fontFamily: 'monospace',
                  fontSize: 12,
                  color: cs.onSurface,
                  height: 1.4,
                ),
              ),
            ),
            const SizedBox(height: 10),
            Align(
              alignment: Alignment.centerRight,
              child: ElevatedButton.icon(
                key: Key('oncall_kill_btn_${session.id}'),
                style: ElevatedButton.styleFrom(
                  backgroundColor: PacerTheme.riskHigh,
                  foregroundColor: Colors.white,
                  padding: const EdgeInsets.symmetric(
                    horizontal: 14,
                    vertical: 8,
                  ),
                ),
                onPressed: killing ? null : () => _handleKillSession(session),
                icon: killing
                    ? const SizedBox(
                        width: 14,
                        height: 14,
                        child: CircularProgressIndicator(
                          strokeWidth: 2,
                          color: Colors.white,
                        ),
                      )
                    : const Icon(Icons.verified_user_outlined, size: 16),
                label: Text(
                  killing ? '正在强杀...' : appTr('oncallKillWithMfa'),
                  style: const TextStyle(fontSize: 12.5),
                ),
              ),
            ),
          ],
        ),
      ),
    );
  }

  // =========================================================================
  // Tab 2: Top 慢 SQL 与智能索引建议
  // =========================================================================

  Widget _buildSlowQueriesTab(
    BuildContext context,
    bool isDark,
    Color subtleText,
    Color borderColor,
  ) {
    return RefreshIndicator(
      onRefresh: () async {
        if (_selectedInstanceId != null) {
          await _loadSlowQueries(_selectedInstanceId!);
        }
      },
      child: ListView(
        physics: const AlwaysScrollableScrollPhysics(),
        padding: const EdgeInsets.all(16),
        children: [
          if (_loadingSlowQueries)
            const Padding(
              padding: EdgeInsets.symmetric(vertical: 48),
              child: Center(child: CircularProgressIndicator()),
            )
          else if (_slowQueriesError != null)
            _buildErrorBox(
              _slowQueriesError!,
              onRetry: _selectedInstanceId == null
                  ? null
                  : () => _loadSlowQueries(_selectedInstanceId!),
              isDark: isDark,
            )
          else if (_slowQueries.isEmpty)
            _buildEmptyBox(
              icon: Icons.speed_outlined,
              title: '当前实例暂无 Top 慢查询记录',
              subtitle: '下拉刷新重新采集慢查询统计数据',
              isDark: isDark,
              borderColor: borderColor,
              subtleText: subtleText,
            )
          else
            ...List.generate(
              _slowQueries.length,
              (index) => _buildSlowQueryCard(
                context,
                index,
                _slowQueries[index],
                isDark,
                subtleText,
                borderColor,
              ),
            ),
        ],
      ),
    );
  }

  Widget _buildSlowQueryCard(
    BuildContext context,
    int index,
    SlowQueryItem item,
    bool isDark,
    Color subtleText,
    Color borderColor,
  ) {
    final cs = Theme.of(context).colorScheme;
    final diagnosing = _diagnosingIndices.contains(index);
    final advisorResult = _advisorResults[index];
    final advisorError = _advisorErrors[index];
    final codeBg = isDark ? const Color(0xFF0F172A) : const Color(0xFFF8FAFC);

    return Card(
      margin: const EdgeInsets.only(bottom: 14),
      elevation: 0,
      shape: RoundedRectangleBorder(
        borderRadius: BorderRadius.circular(14),
        side: BorderSide(color: borderColor),
      ),
      child: Padding(
        padding: const EdgeInsets.all(14),
        child: Column(
          crossAxisAlignment: CrossAxisAlignment.start,
          children: [
            Row(
              children: [
                if (item.schemaName.isNotEmpty) ...[
                  Container(
                    padding: const EdgeInsets.symmetric(
                      horizontal: 8,
                      vertical: 3,
                    ),
                    decoration: BoxDecoration(
                      color: PacerTheme.accentCyan.withValues(alpha: 0.14),
                      borderRadius: BorderRadius.circular(6),
                    ),
                    child: Text(
                      item.schemaName,
                      style: const TextStyle(
                        fontSize: 11.5,
                        fontWeight: FontWeight.bold,
                        color: PacerTheme.accentCyan,
                      ),
                    ),
                  ),
                  const SizedBox(width: 8),
                ],
                if (item.fullScan)
                  Container(
                    padding: const EdgeInsets.symmetric(
                      horizontal: 7,
                      vertical: 3,
                    ),
                    decoration: BoxDecoration(
                      color: PacerTheme.riskHigh.withValues(alpha: 0.14),
                      borderRadius: BorderRadius.circular(6),
                    ),
                    child: const Text(
                      '全表扫描',
                      style: TextStyle(
                        fontSize: 11,
                        fontWeight: FontWeight.bold,
                        color: PacerTheme.riskHigh,
                      ),
                    ),
                  ),
                const Spacer(),
                Text(
                  '均耗 ${item.avgMs.toStringAsFixed(1)} ms',
                  style: TextStyle(
                    fontSize: 12,
                    fontWeight: FontWeight.bold,
                    color: item.avgMs >= 500
                        ? PacerTheme.riskHigh
                        : PacerTheme.riskMedium,
                  ),
                ),
              ],
            ),
            const SizedBox(height: 8),
            Wrap(
              spacing: 12,
              runSpacing: 4,
              children: [
                Text(
                  '执行次数：${item.execCount}',
                  style: TextStyle(fontSize: 11.5, color: subtleText),
                ),
                Text(
                  '最大耗时：${item.maxMs.toStringAsFixed(1)} ms',
                  style: TextStyle(fontSize: 11.5, color: subtleText),
                ),
                Text(
                  '扫描行数：${item.rowsExamined}',
                  style: TextStyle(fontSize: 11.5, color: subtleText),
                ),
              ],
            ),
            const SizedBox(height: 10),
            Container(
              width: double.infinity,
              padding: const EdgeInsets.all(10),
              decoration: BoxDecoration(
                color: codeBg,
                borderRadius: BorderRadius.circular(8),
                border: Border.all(color: borderColor),
              ),
              child: Text(
                item.effectiveSql,
                maxLines: 5,
                overflow: TextOverflow.ellipsis,
                style: TextStyle(
                  fontFamily: 'monospace',
                  fontSize: 12,
                  color: cs.onSurface,
                  height: 1.4,
                ),
              ),
            ),
            const SizedBox(height: 10),
            Align(
              alignment: Alignment.centerRight,
              child: ElevatedButton.icon(
                key: Key('oncall_diagnose_btn_$index'),
                onPressed: diagnosing
                    ? null
                    : () => _handleDiagnoseSlowSql(index, item),
                icon: diagnosing
                    ? const SizedBox(
                        width: 14,
                        height: 14,
                        child: CircularProgressIndicator(
                          strokeWidth: 2,
                          color: Colors.white,
                        ),
                      )
                    : const Icon(Icons.auto_fix_high_outlined, size: 16),
                label: Text(
                  diagnosing ? '诊断分析中...' : appTr('oncallDiagnoseIndex'),
                  style: const TextStyle(fontSize: 12.5),
                ),
              ),
            ),

            if (advisorError != null) ...[
              const SizedBox(height: 10),
              Text(
                advisorError,
                style: const TextStyle(
                  fontSize: 12,
                  color: PacerTheme.riskHigh,
                ),
              ),
            ],

            if (advisorResult != null) ...[
              const SizedBox(height: 12),
              Divider(height: 1, color: borderColor),
              const SizedBox(height: 10),
              _buildIndexAdvisorPanel(
                context,
                advisorResult,
                isDark,
                subtleText,
                borderColor,
              ),
            ],
          ],
        ),
      ),
    );
  }

  Widget _buildIndexAdvisorPanel(
    BuildContext context,
    IndexAdvisorResult result,
    bool isDark,
    Color subtleText,
    Color borderColor,
  ) {
    final cs = Theme.of(context).colorScheme;
    final ddlBg = isDark ? const Color(0xFF0B1120) : const Color(0xFFF1F5F9);

    return Column(
      crossAxisAlignment: CrossAxisAlignment.start,
      children: [
        Row(
          children: [
            Icon(Icons.lightbulb_outline, size: 16, color: cs.primary),
            const SizedBox(width: 6),
            Text(
              '智能索引诊断结论',
              style: TextStyle(
                fontSize: 13,
                fontWeight: FontWeight.bold,
                color: cs.onSurface,
              ),
            ),
            const Spacer(),
            Container(
              padding: const EdgeInsets.symmetric(horizontal: 6, vertical: 2),
              decoration: BoxDecoration(
                color: (result.isLiveSchema
                        ? PacerTheme.riskLow
                        : PacerTheme.accentCyan)
                    .withValues(alpha: 0.14),
                borderRadius: BorderRadius.circular(4),
              ),
              child: Text(
                result.isLiveSchema ? '实时库基数分析' : '静态语法分析',
                style: TextStyle(
                  fontSize: 10.5,
                  fontWeight: FontWeight.bold,
                  color: result.isLiveSchema
                      ? PacerTheme.riskLow
                      : PacerTheme.accentCyan,
                ),
              ),
            ),
          ],
        ),
        const SizedBox(height: 8),

        if (result.recommendations.isEmpty)
          Text(
            '当前 SQL 已命中现有索引覆盖或未提取到可建索引的过滤列。',
            style: TextStyle(fontSize: 12, color: subtleText),
          )
        else
          ...result.recommendations.map(
            (rec) => Container(
              margin: const EdgeInsets.only(bottom: 10),
              padding: const EdgeInsets.all(10),
              decoration: BoxDecoration(
                color: cs.primary.withValues(alpha: isDark ? 0.1 : 0.05),
                borderRadius: BorderRadius.circular(10),
                border: Border.all(
                  color: cs.primary.withValues(alpha: 0.3),
                ),
              ),
              child: Column(
                crossAxisAlignment: CrossAxisAlignment.start,
                children: [
                  Row(
                    children: [
                      // 1..3 星级推荐标识
                      Row(
                        mainAxisSize: MainAxisSize.min,
                        children: List.generate(
                          3,
                          (i) => Icon(
                            i < rec.stars ? Icons.star : Icons.star_border,
                            size: 16,
                            color: const Color(0xFFF59E0B),
                          ),
                        ),
                      ),
                      const SizedBox(width: 8),
                      Container(
                        padding: const EdgeInsets.symmetric(
                          horizontal: 6,
                          vertical: 2,
                        ),
                        decoration: BoxDecoration(
                          color: PacerTheme.riskLow.withValues(alpha: 0.14),
                          borderRadius: BorderRadius.circular(4),
                        ),
                        child: Text(
                          '预计降耗 ${rec.estimatedReductionPct}%',
                          style: const TextStyle(
                            fontSize: 11,
                            fontWeight: FontWeight.bold,
                            color: PacerTheme.riskLow,
                          ),
                        ),
                      ),
                      const Spacer(),
                      TextButton.icon(
                        key: Key('oncall_copy_ddl_${rec.indexName}'),
                        style: TextButton.styleFrom(
                          padding: const EdgeInsets.symmetric(horizontal: 8),
                          minimumSize: const Size(0, 30),
                          tapTargetSize: MaterialTapTargetSize.shrinkWrap,
                        ),
                        onPressed: () => _copyDdl(rec.ddl),
                        icon: const Icon(Icons.copy_outlined, size: 15),
                        label: Text(
                          appTr('oncallCopyDdl'),
                          style: const TextStyle(fontSize: 11.5),
                        ),
                      ),
                    ],
                  ),
                  const SizedBox(height: 6),
                  Text(
                    rec.reason,
                    style: TextStyle(
                      fontSize: 12,
                      color: cs.onSurface,
                      height: 1.4,
                    ),
                  ),
                  const SizedBox(height: 8),
                  Container(
                    width: double.infinity,
                    padding: const EdgeInsets.all(8),
                    decoration: BoxDecoration(
                      color: ddlBg,
                      borderRadius: BorderRadius.circular(6),
                      border: Border.all(color: borderColor),
                    ),
                    child: SelectableText(
                      rec.ddl,
                      style: TextStyle(
                        fontFamily: 'monospace',
                        fontSize: 11.5,
                        color: cs.onSurface,
                      ),
                    ),
                  ),
                ],
              ),
            ),
          ),

        if (result.redundantIndexes.isNotEmpty) ...[
          const SizedBox(height: 4),
          ...result.redundantIndexes.map(
            (red) => Container(
              margin: const EdgeInsets.only(bottom: 8),
              padding: const EdgeInsets.all(10),
              decoration: BoxDecoration(
                color: PacerTheme.riskMedium.withValues(alpha: 0.1),
                borderRadius: BorderRadius.circular(8),
                border: Border.all(
                  color: PacerTheme.riskMedium.withValues(alpha: 0.4),
                ),
              ),
              child: Column(
                crossAxisAlignment: CrossAxisAlignment.start,
                children: [
                  Row(
                    children: [
                      const Icon(
                        Icons.layers_clear_outlined,
                        size: 15,
                        color: PacerTheme.riskMedium,
                      ),
                      const SizedBox(width: 6),
                      Expanded(
                        child: Text(
                          '检测到冗余前缀索引：${red.redundantIndex}',
                          style: const TextStyle(
                            fontSize: 12,
                            fontWeight: FontWeight.bold,
                            color: PacerTheme.riskMedium,
                          ),
                        ),
                      ),
                      if (red.dropDdl.isNotEmpty)
                        TextButton(
                          onPressed: () => _copyDdl(red.dropDdl),
                          child: const Text('复制清理 DDL', style: TextStyle(fontSize: 11)),
                        ),
                    ],
                  ),
                  Text(
                    red.reason,
                    style: TextStyle(fontSize: 11.5, color: subtleText),
                  ),
                ],
              ),
            ),
          ),
        ],

        if (result.warnings.isNotEmpty)
          ...result.warnings.map(
            (w) => Padding(
              padding: const EdgeInsets.only(top: 4),
              child: Row(
                crossAxisAlignment: CrossAxisAlignment.start,
                children: [
                  const Icon(
                    Icons.info_outline,
                    size: 14,
                    color: PacerTheme.riskMedium,
                  ),
                  const SizedBox(width: 6),
                  Expanded(
                    child: Text(
                      w,
                      style: TextStyle(fontSize: 11.5, color: subtleText),
                    ),
                  ),
                ],
              ),
            ),
          ),
      ],
    );
  }

  Widget _buildMetricPill(
    String label,
    String value,
    Color accent,
    bool isDark,
  ) {
    return Expanded(
      child: Container(
        padding: const EdgeInsets.symmetric(vertical: 8, horizontal: 8),
        decoration: BoxDecoration(
          color: accent.withValues(alpha: isDark ? 0.16 : 0.08),
          borderRadius: BorderRadius.circular(10),
          border: Border.all(color: accent.withValues(alpha: 0.28)),
        ),
        child: Column(
          children: [
            Text(
              value,
              style: TextStyle(
                fontSize: 16,
                fontWeight: FontWeight.bold,
                color: accent,
              ),
            ),
            const SizedBox(height: 2),
            Text(
              label,
              maxLines: 1,
              overflow: TextOverflow.ellipsis,
              style: TextStyle(
                fontSize: 10.5,
                color: isDark ? const Color(0xFFCBD5E1) : const Color(0xFF475569),
              ),
            ),
          ],
        ),
      ),
    );
  }

  Widget _buildErrorBox(
    String message, {
    VoidCallback? onRetry,
    required bool isDark,
  }) {
    return Container(
      padding: const EdgeInsets.all(16),
      decoration: BoxDecoration(
        color: PacerTheme.riskHigh.withValues(alpha: isDark ? 0.18 : 0.08),
        borderRadius: BorderRadius.circular(12),
        border: Border.all(color: PacerTheme.riskHigh.withValues(alpha: 0.35)),
      ),
      child: Column(
        children: [
          Text(
            message,
            style: const TextStyle(fontSize: 13, color: PacerTheme.riskHigh),
          ),
          if (onRetry != null) ...[
            const SizedBox(height: 10),
            OutlinedButton.icon(
              onPressed: onRetry,
              icon: const Icon(Icons.refresh, size: 16),
              label: Text(appTr('retry')),
            ),
          ],
        ],
      ),
    );
  }

  Widget _buildEmptyBox({
    required IconData icon,
    required String title,
    required String subtitle,
    required bool isDark,
    required Color borderColor,
    required Color subtleText,
  }) {
    return Container(
      padding: const EdgeInsets.symmetric(vertical: 42, horizontal: 16),
      decoration: BoxDecoration(
        color: Theme.of(context).colorScheme.surface,
        borderRadius: BorderRadius.circular(14),
        border: Border.all(color: borderColor),
      ),
      child: Column(
        children: [
          Icon(icon, size: 42, color: subtleText),
          const SizedBox(height: 10),
          Text(
            title,
            style: TextStyle(
              fontSize: 14,
              fontWeight: FontWeight.w600,
              color: Theme.of(context).colorScheme.onSurface,
            ),
          ),
          const SizedBox(height: 4),
          Text(
            subtitle,
            textAlign: TextAlign.center,
            style: TextStyle(fontSize: 12, color: subtleText),
          ),
        ],
      ),
    );
  }
}
