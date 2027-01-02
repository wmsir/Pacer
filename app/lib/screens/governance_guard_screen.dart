import 'dart:async';
import 'package:flutter/material.dart';
import 'package:flutter/services.dart';
import 'package:shared_preferences/shared_preferences.dart';
import '../l10n/app_localizations.dart';
import '../models/db_instance_model.dart';
import '../services/api_service.dart';
import '../services/cluster_service.dart';
import '../services/offline_push_gateway_service.dart';
import '../theme/pacer_theme.dart';
import '../widgets/governance/ash_wait_triage_card.dart';
import '../widgets/governance/compliance_param_push_cards.dart';
import '../widgets/governance/data_api_watchlist_card.dart';
import '../widgets/governance/emergency_lookup_card.dart';
import '../widgets/governance/ops_lineage_cards.dart';
import '../widgets/governance/shard_wave_control_card.dart';
import '../widgets/step_up_mfa_dialog.dart';

export '../models/governance_mobile_models.dart';

typedef GovInstancesLoader = Future<List<DbInstance>> Function();
typedef GovDatabasesLoader = Future<List<String>> Function(int instanceId);
typedef GovTablesLoader = Future<List<String>> Function(
  int instanceId,
  String dbName,
);
typedef GovQueryAccessLoader = Future<List<QueryAccessApprovalItem>> Function();
typedef GovQueryAccessApprover = Future<QueryAccessApprovalItem> Function(
  int requestId, {
  String? comment,
});
typedef GovQueryAccessRejector = Future<QueryAccessApprovalItem> Function(
  int requestId,
  String comment,
);
typedef GovDataExportLoader = Future<List<DataExportApprovalItem>> Function();
typedef GovDataExportApprover = Future<DataExportApprovalItem> Function(
  int taskId, {
  String? comment,
});
typedef GovDataExportRejector = Future<DataExportApprovalItem> Function(
  int taskId,
  String comment,
);
typedef GovEmergencyQueryExecutor = Future<EmergencyLookupResult> Function({
  required int instanceId,
  required String dbName,
  required String sql,
  int limit,
});
typedef GovInspectionReportsLoader = Future<List<MobileInspectionReportItem>>
    Function({int? instanceId});
typedef GovInspectionGenerator = Future<MobileInspectionReportItem> Function(
  int instanceId,
);
typedef GovDriftRecordsLoader = Future<List<MobileDriftAlertItem>> Function({
  int limit,
});
typedef GovCdcPipelinesLoader = Future<List<MobileCdcPipelineItem>> Function({
  int? instanceId,
});
typedef GovOpsActionCardsLoader = Future<List<MobileOpsActionCard>> Function();
typedef GovOpsActionCardExecutor = Future<OpsActionExecutionResult> Function(
  int cardId,
  Map<String, dynamic> params,
);
typedef GovAiRcaDiagnoser = Future<AiRcaSummary> Function({
  required int instanceId,
  String? dbName,
  String? sql,
  String? question,
});
typedef GovDbParamSnapshotsLoader = Future<List<DbParamBaselineSnapshotItem>>
    Function({int? instanceId});
typedef GovDbParamSnapshotCapturer = Future<DbParamBaselineSnapshotItem>
    Function({required int instanceId, String? snapshotLabel});
typedef GovDbParamComparer = Future<DbParamCompareResult> Function({
  int? leftSnapshotId,
  int? rightSnapshotId,
  int? leftInstanceId,
  int? rightInstanceId,
});
typedef GovAshTimelineLoader = Future<AshTimelineSnapshot> Function({
  required int instanceId,
  int minutes,
});
typedef GovAshSampleCapturer = Future<AshTimelineSnapshot> Function({
  required int instanceId,
  String? dbName,
});
typedef GovAshBlockerKiller = Future<void> Function(
  int instanceId,
  int sessionId, {
  String? stepUpToken,
});
typedef GovAshStepUpRequester = Future<String?> Function(
  BuildContext context,
  int instanceId,
  String sessionId,
);
typedef GovShardGroupsLoader = Future<List<LogicalShardGroupItem>> Function();
typedef GovShardWaveController = Future<ShardWaveControlResult> Function({
  required int groupId,
  required String action,
});
typedef GovDataApisLoader = Future<List<PublishedDataApiWatchItem>> Function({
  int? instanceId,
});

/// 4 合 1 移动端治理与应急台：
/// - Tab 1: 授权与导出审批（临时库表查询权限 + 异步数据导出工单）
/// - Tab 2: 受控脱敏应急点查（单条只读 SELECT · 强制 LIMIT <= 20 · 卡片流动态脱敏展示）
/// - Tab 3: 巡检与漂移告警 · ASH 等待研判与阻塞源强杀 · 逻辑分片灰度波次应急控制 · 内核参数漂移
/// - Tab 4: CDC 延迟告警 · 运营零 SQL 快捷卡片 · AI 排障根因摘要 · 核心数据服务看板 · 锁屏离线推送网关
class GovernanceGuardScreen extends StatefulWidget {
  final int initialTabIndex;
  final int? initialInstanceId;
  final GovInstancesLoader? instancesLoader;
  final GovDatabasesLoader? databasesLoader;
  final GovTablesLoader? tablesLoader;
  final GovQueryAccessLoader? queryAccessLoader;
  final GovQueryAccessApprover? queryAccessApprover;
  final GovQueryAccessRejector? queryAccessRejector;
  final GovDataExportLoader? dataExportLoader;
  final GovDataExportApprover? dataExportApprover;
  final GovDataExportRejector? dataExportRejector;
  final GovEmergencyQueryExecutor? emergencyQueryExecutor;
  final GovInspectionReportsLoader? inspectionReportsLoader;
  final GovInspectionGenerator? inspectionGenerator;
  final GovDriftRecordsLoader? driftRecordsLoader;
  final GovCdcPipelinesLoader? cdcPipelinesLoader;
  final GovOpsActionCardsLoader? opsActionCardsLoader;
  final GovOpsActionCardExecutor? opsActionCardExecutor;
  final GovAiRcaDiagnoser? aiRcaDiagnoser;
  final GovDbParamSnapshotsLoader? dbParamSnapshotsLoader;
  final GovDbParamSnapshotCapturer? dbParamSnapshotCapturer;
  final GovDbParamComparer? dbParamComparer;
  final GovAshTimelineLoader? ashTimelineLoader;
  final GovAshSampleCapturer? ashSampleCapturer;
  final GovAshBlockerKiller? ashBlockerKiller;
  final GovAshStepUpRequester? ashStepUpRequester;
  final GovShardGroupsLoader? shardGroupsLoader;
  final GovShardWaveController? shardWaveController;
  final GovDataApisLoader? dataApisLoader;
  final DataApiQuickQuerier? dataApiQuickQuerier;
  final OfflinePushGatewayService? pushGatewayService;

  const GovernanceGuardScreen({
    super.key,
    this.initialTabIndex = 0,
    this.initialInstanceId,
    this.instancesLoader,
    this.databasesLoader,
    this.tablesLoader,
    this.queryAccessLoader,
    this.queryAccessApprover,
    this.queryAccessRejector,
    this.dataExportLoader,
    this.dataExportApprover,
    this.dataExportRejector,
    this.emergencyQueryExecutor,
    this.inspectionReportsLoader,
    this.inspectionGenerator,
    this.driftRecordsLoader,
    this.cdcPipelinesLoader,
    this.opsActionCardsLoader,
    this.opsActionCardExecutor,
    this.aiRcaDiagnoser,
    this.dbParamSnapshotsLoader,
    this.dbParamSnapshotCapturer,
    this.dbParamComparer,
    this.ashTimelineLoader,
    this.ashSampleCapturer,
    this.ashBlockerKiller,
    this.ashStepUpRequester,
    this.shardGroupsLoader,
    this.shardWaveController,
    this.dataApisLoader,
    this.dataApiQuickQuerier,
    this.pushGatewayService,
  });

  @override
  State<GovernanceGuardScreen> createState() => _GovernanceGuardScreenState();
}

class _GovernanceGuardScreenState extends State<GovernanceGuardScreen>
    with SingleTickerProviderStateMixin {
  static const String _pinnedApisPrefKey = 'pacer_gov_pinned_data_apis_v1';

  late final TabController _tabController;

  List<DbInstance> _instances = [];
  int? _selectedInstanceId;
  bool _loadingInstances = true;
  List<String> _databases = [];
  List<String> _tables = [];

  // Tab 1: 授权与导出审批
  List<QueryAccessApprovalItem> _queryAccessItems = [];
  List<DataExportApprovalItem> _dataExportItems = [];
  bool _loadingApprovals = false;
  String? _approvalsError;
  String _approvalFilter = 'PENDING';
  final Set<String> _submittingApprovalKeys = {};

  // Tab 2: 受控脱敏应急点查
  bool _structuredMode = true;
  final TextEditingController _dbCtrl = TextEditingController();
  final TextEditingController _tableCtrl = TextEditingController();
  final TextEditingController _keyColCtrl = TextEditingController(text: 'id');
  final TextEditingController _keyValCtrl = TextEditingController();
  final TextEditingController _rawSqlCtrl = TextEditingController();
  int _lookupLimit = EmergencyLookupSqlGuard.maxEmergencyRows;
  bool _executingLookup = false;
  String? _lookupError;
  EmergencyLookupResult? _lookupResult;

  // Tab 3: 巡检 · 漂移 · 内核参数 · ASH 等待研判 · 逻辑分片波次控制
  List<MobileInspectionReportItem> _inspectionReports = [];
  List<MobileDriftAlertItem> _driftRecords = [];
  bool _loadingHealthAndDrift = false;
  bool _generatingInspection = false;
  String? _healthError;
  bool _onlyUnauthorizedDrift = false;

  List<DbParamBaselineSnapshotItem> _dbParamSnapshots = [];
  DbParamCompareResult? _dbParamCompareResult;
  bool _loadingDbParams = false;
  bool _capturingDbParam = false;
  bool _comparingDbParams = false;
  String? _dbParamError;

  AshTimelineSnapshot? _ashTimeline;
  bool _loadingAsh = false;
  bool _samplingAsh = false;
  String? _ashError;
  final Set<String> _killingAshSessionIds = {};

  List<LogicalShardGroupItem> _shardGroups = [];
  bool _loadingShardGroups = false;
  String? _shardGroupsError;
  final Set<String> _controllingShardWaveKeys = {};

  // Tab 4: CDC · 运营零 SQL 卡片 · AI 根因 · 数据服务看板 · 锁屏离线推送网关
  List<MobileCdcPipelineItem> _cdcPipelines = [];
  List<MobileOpsActionCard> _opsActionCards = [];
  bool _loadingOpsAndCdc = false;
  bool _opsAndCdcLoadedOnce = false;
  String? _opsAndCdcError;
  bool _onlyCdcAlerts = false;
  final TextEditingController _aiRcaInputCtrl = TextEditingController();
  bool _runningAiRca = false;
  String? _aiRcaError;
  AiRcaSummary? _aiRcaSummary;
  OpsActionExecutionResult? _lastOpsCardResult;
  String? _lastOpsCardTitle;

  List<PublishedDataApiWatchItem> _dataApis = [];
  Set<int> _pinnedDataApiIds = {};
  bool _loadingDataApis = false;
  String? _dataApisError;

  late final OfflinePushGatewayService _pushService;
  final TextEditingController _pushEndpointCtrl = TextEditingController();
  final TextEditingController _pushSecretCtrl = TextEditingController();
  String _pushChannel = 'WEBHOOK';
  Set<String> _pushSelectedEvents =
      Set<String>.from(OfflinePushGatewayService.supportedEventTypes);
  bool _pushRegistering = false;
  bool _pushTesting = false;
  String? _pushStatusMessage;
  bool _pushStatusIsError = false;

  @override
  void initState() {
    super.initState();
    _pushService = widget.pushGatewayService ?? OfflinePushGatewayService();
    _tabController = TabController(
      length: 4,
      vsync: this,
      initialIndex: widget.initialTabIndex.clamp(0, 3),
    );
    _tabController.addListener(_onTabChanged);
    LocaleController.instance.addListener(_onLocaleChanged);
    _bootstrap();
  }

  void _onTabChanged() {
    if (_tabController.index == 3 &&
        !_opsAndCdcLoadedOnce &&
        !_loadingOpsAndCdc) {
      _loadOpsAndCdc();
      _loadDataApiWatchlist();
    }
  }

  void _onLocaleChanged() {
    if (mounted) setState(() {});
  }

  @override
  void dispose() {
    _tabController.removeListener(_onTabChanged);
    LocaleController.instance.removeListener(_onLocaleChanged);
    _tabController.dispose();
    _dbCtrl.dispose();
    _tableCtrl.dispose();
    _keyColCtrl.dispose();
    _keyValCtrl.dispose();
    _rawSqlCtrl.dispose();
    _aiRcaInputCtrl.dispose();
    _pushEndpointCtrl.dispose();
    _pushSecretCtrl.dispose();
    super.dispose();
  }

  Future<void> _bootstrap() async {
    unawaited(_initPushGatewaySection());
    unawaited(_loadPinnedDataApiIds());
    await _loadInstances();
    final tasks = <Future<void>>[
      _loadApprovals(),
      _loadInspectionAndDrift(),
      _loadDbParamSnapshots(),
      _loadAshTimeline(),
      _loadShardGroups(),
    ];
    if (widget.initialTabIndex == 3 ||
        widget.cdcPipelinesLoader != null ||
        widget.opsActionCardsLoader != null ||
        widget.pushGatewayService != null) {
      tasks.add(_loadOpsAndCdc());
    }
    if (widget.initialTabIndex == 3 || widget.dataApisLoader != null) {
      tasks.add(_loadDataApiWatchlist());
    }
    await Future.wait(tasks);
  }

  Future<void> _loadPinnedDataApiIds() async {
    try {
      final sp = await SharedPreferences.getInstance();
      final list = sp.getStringList(_pinnedApisPrefKey) ?? const [];
      final ids = list.map(int.tryParse).whereType<int>().toSet();
      if (mounted) setState(() => _pinnedDataApiIds = ids);
    } catch (_) {}
  }

  Future<void> _togglePinDataApi(int apiId) async {
    setState(() {
      if (_pinnedDataApiIds.contains(apiId)) {
        _pinnedDataApiIds.remove(apiId);
      } else {
        _pinnedDataApiIds.add(apiId);
      }
    });
    try {
      final sp = await SharedPreferences.getInstance();
      await sp.setStringList(
        _pinnedApisPrefKey,
        _pinnedDataApiIds.map((e) => '$e').toList(),
      );
    } catch (_) {}
  }

  Future<void> _loadInstances() async {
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
        await _loadDatabasesForInstance(chosenId);
      }
    } catch (_) {
      if (!mounted) return;
      setState(() => _loadingInstances = false);
    }
  }

  Future<void> _loadDatabasesForInstance(int instanceId) async {
    try {
      final loader =
          widget.databasesLoader ?? ApiService().fetchInstanceDatabases;
      final dbs = await loader(instanceId);
      if (!mounted || _selectedInstanceId != instanceId) return;
      setState(() {
        _databases = dbs;
        if (_dbCtrl.text.trim().isEmpty && dbs.isNotEmpty) {
          _dbCtrl.text = dbs.first;
        }
      });
      if (_dbCtrl.text.trim().isNotEmpty) {
        await _loadTablesForDatabase(instanceId, _dbCtrl.text.trim());
      }
    } catch (_) {
      if (!mounted) return;
      setState(() {
        _databases = [];
        _tables = [];
      });
    }
  }

  Future<void> _loadTablesForDatabase(int instanceId, String dbName) async {
    if (dbName.trim().isEmpty) return;
    try {
      final loader = widget.tablesLoader ?? ApiService().fetchDatabaseTables;
      final tbls = await loader(instanceId, dbName.trim());
      if (!mounted || _selectedInstanceId != instanceId) return;
      setState(() {
        _tables = tbls;
        if (_tableCtrl.text.trim().isEmpty && tbls.isNotEmpty) {
          _tableCtrl.text = tbls.first;
        }
      });
    } catch (_) {
      if (!mounted) return;
      setState(() => _tables = []);
    }
  }

  Future<void> _loadApprovals() async {
    setState(() {
      _loadingApprovals = true;
      _approvalsError = null;
    });
    try {
      final qaLoader = widget.queryAccessLoader ??
          () => ApiService().fetchQueryAccessApprovals();
      final deLoader = widget.dataExportLoader ??
          () => ApiService().fetchDataExportApprovals();
      final results = await Future.wait([qaLoader(), deLoader()]);
      if (!mounted) return;
      setState(() {
        _queryAccessItems = results[0] as List<QueryAccessApprovalItem>;
        _dataExportItems = results[1] as List<DataExportApprovalItem>;
        _loadingApprovals = false;
      });
    } catch (e) {
      if (!mounted) return;
      setState(() {
        _loadingApprovals = false;
        _approvalsError = '加载待审查询授权与导出工单失败：$e';
      });
    }
  }

  Future<void> _loadInspectionAndDrift() async {
    setState(() {
      _loadingHealthAndDrift = true;
      _healthError = null;
    });
    try {
      final inspLoader = widget.inspectionReportsLoader ??
          ({int? instanceId}) =>
              ApiService().fetchInspectionReports(instanceId: instanceId);
      final driftLoader = widget.driftRecordsLoader ??
          ({int limit = 30}) =>
              ApiService().fetchSchemaDriftRecords(limit: limit);

      final results = await Future.wait([
        inspLoader(),
        driftLoader(limit: 30),
      ]);
      if (!mounted) return;
      setState(() {
        _inspectionReports = results[0] as List<MobileInspectionReportItem>;
        _driftRecords = results[1] as List<MobileDriftAlertItem>;
        _loadingHealthAndDrift = false;
      });
    } catch (e) {
      if (!mounted) return;
      setState(() {
        _loadingHealthAndDrift = false;
        _healthError = '拉取巡检报告与结构漂移告警失败：$e';
      });
    }
  }

  Future<void> _loadDbParamSnapshots() async {
    if (widget.dbParamSnapshotsLoader == null &&
        (ApiService().isSandboxDemoMode ||
            widget.inspectionReportsLoader != null)) {
      return;
    }
    setState(() {
      _loadingDbParams = true;
      _dbParamError = null;
    });
    try {
      final loader = widget.dbParamSnapshotsLoader ??
          ({int? instanceId}) =>
              ApiService().fetchDbParamSnapshots(instanceId: instanceId);
      final list = await loader(instanceId: _selectedInstanceId);
      if (!mounted) return;
      setState(() {
        _dbParamSnapshots = list;
        _loadingDbParams = false;
      });
    } catch (e) {
      if (!mounted) return;
      setState(() {
        _loadingDbParams = false;
        _dbParamError = '暂未加载到内核参数基线快照（$e）';
      });
    }
  }

  Future<void> _loadAshTimeline() async {
    final instanceId = _selectedInstanceId;
    if (instanceId == null) return;
    if (widget.ashTimelineLoader == null &&
        (ApiService().isSandboxDemoMode ||
            widget.inspectionReportsLoader != null)) {
      return;
    }
    setState(() {
      _loadingAsh = true;
      _ashError = null;
    });
    try {
      final loader = widget.ashTimelineLoader ??
          ({required int instanceId, int minutes = 30}) =>
              ApiService().fetchAshTimeline(
                instanceId: instanceId,
                minutes: minutes,
              );
      final snap = await loader(instanceId: instanceId, minutes: 30);
      if (!mounted) return;
      setState(() {
        _ashTimeline = snap;
        _loadingAsh = false;
      });
    } catch (e) {
      if (!mounted) return;
      setState(() {
        _loadingAsh = false;
        _ashError = '获取 ASH 等待事件样本失败：$e';
      });
    }
  }

  Future<void> _handleCaptureAshSample() async {
    final instanceId = _selectedInstanceId;
    if (instanceId == null || _samplingAsh) return;
    setState(() {
      _samplingAsh = true;
      _ashError = null;
    });
    try {
      final capturer = widget.ashSampleCapturer ??
          ({required int instanceId, String? dbName}) =>
              ApiService().captureAshSample(
                instanceId: instanceId,
                dbName: dbName,
              );
      final snap = await capturer(
        instanceId: instanceId,
        dbName: _dbCtrl.text.trim().isNotEmpty ? _dbCtrl.text.trim() : null,
      );
      if (!mounted) return;
      setState(() {
        _ashTimeline = snap;
        _samplingAsh = false;
      });
    } catch (e) {
      if (!mounted) return;
      setState(() {
        _samplingAsh = false;
        _ashError = 'ASH 实时采样失败：$e';
      });
    }
  }

  Future<void> _handleKillAshBlocker(AshBlockerSessionItem blocker) async {
    final instanceId = _selectedInstanceId;
    final numericSid = blocker.numericSessionId;
    if (instanceId == null ||
        numericSid == null ||
        _killingAshSessionIds.contains(blocker.sessionId)) {
      return;
    }

    final String? stepUpToken;
    if (widget.ashStepUpRequester != null) {
      stepUpToken = await widget.ashStepUpRequester!(
        context,
        instanceId,
        blocker.sessionId,
      );
    } else {
      stepUpToken = await StepUpMfaDialog.show(
        context,
        actionCode: 'SESSION_KILL',
        targetRef: '$instanceId:${blocker.sessionId}',
        actionTitle: '强杀根阻塞会话 #${blocker.sessionId}',
        hintMessage: '终止线上阻塞源会话前须完成二次身份核验，验证通过后立即下发终止指令。',
      );
    }
    if (!mounted || stepUpToken == null || stepUpToken.trim().isEmpty) return;

    setState(() => _killingAshSessionIds.add(blocker.sessionId));
    try {
      final killer =
          widget.ashBlockerKiller ?? ApiService().killInstanceSession;
      await killer(instanceId, numericSid, stepUpToken: stepUpToken.trim());
      if (!mounted) return;
      ScaffoldMessenger.of(context).showSnackBar(
        SnackBar(
          content: Text('根阻塞会话 #${blocker.sessionId} 已通过二次核验并安全终止'),
          backgroundColor: PacerTheme.riskLow,
        ),
      );
      await _loadAshTimeline();
    } catch (e) {
      if (!mounted) return;
      ScaffoldMessenger.of(context).showSnackBar(
        SnackBar(
          content: Text('终止阻塞会话 #${blocker.sessionId} 失败：$e'),
          backgroundColor: PacerTheme.riskHigh,
        ),
      );
    } finally {
      if (mounted) {
        setState(() => _killingAshSessionIds.remove(blocker.sessionId));
      }
    }
  }

  Future<void> _loadShardGroups() async {
    if (widget.shardGroupsLoader == null &&
        (ApiService().isSandboxDemoMode ||
            widget.inspectionReportsLoader != null)) {
      return;
    }
    setState(() {
      _loadingShardGroups = true;
      _shardGroupsError = null;
    });
    try {
      final loader =
          widget.shardGroupsLoader ?? () => ApiService().fetchLogicalShardGroups();
      final groups = await loader();
      if (!mounted) return;
      setState(() {
        _shardGroups = groups;
        _loadingShardGroups = false;
      });
    } catch (e) {
      if (!mounted) return;
      setState(() {
        _loadingShardGroups = false;
        _shardGroupsError = '拉取逻辑分片组状态失败：$e';
      });
    }
  }

  Future<void> _handleControlShardWave(
    LogicalShardGroupItem group,
    String action,
  ) async {
    final busyKey = '${group.id}_$action';
    if (_controllingShardWaveKeys.contains(busyKey)) return;
    setState(() => _controllingShardWaveKeys.add(busyKey));
    try {
      final ctrl = widget.shardWaveController ??
          ({required int groupId, required String action}) =>
              ApiService().controlShardRolloutWave(
                groupId: groupId,
                action: action,
              );
      final res = await ctrl(groupId: group.id, action: action);
      if (!mounted) return;
      setState(() {
        _shardGroups = _shardGroups
            .map((g) => g.id == group.id ? g.copyWithWaveResult(res) : g)
            .toList();
      });
      ScaffoldMessenger.of(context).showSnackBar(
        SnackBar(
          content: Text(
            res.message.isNotEmpty
                ? res.message
                : appTr('govShardWaveUpdatedToast', {'action': res.action}),
          ),
          backgroundColor: action == 'ABORT'
              ? PacerTheme.riskHigh
              : PacerTheme.riskLow,
        ),
      );
    } catch (e) {
      if (!mounted) return;
      ScaffoldMessenger.of(context).showSnackBar(
        SnackBar(
          content: Text('分片波次控制指令下发失败：$e'),
          backgroundColor: PacerTheme.riskHigh,
        ),
      );
    } finally {
      if (mounted) {
        setState(() => _controllingShardWaveKeys.remove(busyKey));
      }
    }
  }

  Future<void> _loadDataApiWatchlist() async {
    if (widget.dataApisLoader == null &&
        (ApiService().isSandboxDemoMode ||
            widget.cdcPipelinesLoader != null ||
            widget.inspectionReportsLoader != null)) {
      return;
    }
    setState(() {
      _loadingDataApis = true;
      _dataApisError = null;
    });
    try {
      final loader = widget.dataApisLoader ??
          ({int? instanceId}) =>
              ApiService().fetchPublishedDataApis(instanceId: instanceId);
      final list = await loader(instanceId: _selectedInstanceId);
      if (!mounted) return;
      setState(() {
        _dataApis = list;
        _loadingDataApis = false;
      });
    } catch (e) {
      if (!mounted) return;
      setState(() {
        _loadingDataApis = false;
        _dataApisError = '拉取已发布数据服务列表失败：$e';
      });
    }
  }

  Future<void> _handleCaptureDbParamSnapshot() async {
    final instanceId = _selectedInstanceId;
    if (instanceId == null || _capturingDbParam) return;
    setState(() {
      _capturingDbParam = true;
      _dbParamError = null;
    });
    try {
      final capturer = widget.dbParamSnapshotCapturer ??
          ({required int instanceId, String? snapshotLabel}) =>
              ApiService().captureDbParamSnapshot(
                instanceId: instanceId,
                snapshotLabel: snapshotLabel,
              );
      final created = await capturer(instanceId: instanceId);
      if (!mounted) return;
      setState(() {
        _dbParamSnapshots = [
          created,
          ..._dbParamSnapshots.where((s) => s.id != created.id),
        ];
        _capturingDbParam = false;
      });
      ScaffoldMessenger.of(context).showSnackBar(
        SnackBar(
          content: Text(
            '已采集参数快照「${created.snapshotLabel}」，检出 ${created.violationCount} 项安全基线偏离',
          ),
          backgroundColor:
              created.isCompliant ? PacerTheme.riskLow : PacerTheme.riskMedium,
        ),
      );
    } catch (e) {
      if (!mounted) return;
      setState(() {
        _capturingDbParam = false;
        _dbParamError = '采集内核参数快照失败：$e';
      });
    }
  }

  Future<void> _handleCompareDbParamSnapshots() async {
    if (_comparingDbParams) return;
    final hasTwoSnapshots = _dbParamSnapshots.length >= 2;
    if (!hasTwoSnapshots && _selectedInstanceId == null) return;
    setState(() {
      _comparingDbParams = true;
      _dbParamError = null;
    });
    try {
      final comparer = widget.dbParamComparer ??
          ({
            int? leftSnapshotId,
            int? rightSnapshotId,
            int? leftInstanceId,
            int? rightInstanceId,
          }) =>
              ApiService().compareDbParamSnapshots(
                leftSnapshotId: leftSnapshotId,
                rightSnapshotId: rightSnapshotId,
                leftInstanceId: leftInstanceId,
                rightInstanceId: rightInstanceId,
              );
      final res = await comparer(
        leftSnapshotId: hasTwoSnapshots ? _dbParamSnapshots[1].id : null,
        rightSnapshotId: hasTwoSnapshots ? _dbParamSnapshots[0].id : null,
        leftInstanceId: hasTwoSnapshots ? null : _selectedInstanceId,
        rightInstanceId: hasTwoSnapshots ? null : _selectedInstanceId,
      );
      if (!mounted) return;
      setState(() {
        _dbParamCompareResult = res;
        _comparingDbParams = false;
      });
    } catch (e) {
      if (!mounted) return;
      setState(() {
        _comparingDbParams = false;
        _dbParamError = '对比内核参数差异失败：$e';
      });
    }
  }

  Future<void> _initPushGatewaySection() async {
    await _pushService.ensureDeviceId();
    if (!mounted) return;
    setState(() {
      if (_pushEndpointCtrl.text.trim().isEmpty &&
          _pushService.endpointUrl.isNotEmpty) {
        _pushEndpointCtrl.text = _pushService.endpointUrl;
      }
      _pushChannel = _pushService.pushChannel;
      _pushSelectedEvents = Set<String>.from(_pushService.enabledEvents);
    });
    if (widget.pushGatewayService != null) {
      try {
        await _pushService.listSubscriptions();
        if (mounted) {
          setState(() {
            if (_pushService.endpointUrl.isNotEmpty) {
              _pushEndpointCtrl.text = _pushService.endpointUrl;
            }
            _pushChannel = _pushService.pushChannel;
            _pushSelectedEvents = Set<String>.from(_pushService.enabledEvents);
          });
        }
      } catch (_) {}
    }
  }

  Future<void> _handleRegisterOfflinePush() async {
    if (_pushRegistering) return;
    setState(() {
      _pushRegistering = true;
      _pushStatusMessage = null;
      _pushStatusIsError = false;
    });
    try {
      final sub = await _pushService.registerSubscription(
        endpointUrl: _pushEndpointCtrl.text,
        pushChannel: _pushChannel,
        authSecret: _pushSecretCtrl.text.trim().isNotEmpty
            ? _pushSecretCtrl.text.trim()
            : null,
        eventTypes: _pushSelectedEvents.toList(),
        enabled: true,
      );
      if (!mounted) return;
      setState(() {
        _pushRegistering = false;
        _pushStatusMessage =
            '${appTr('offlinePushRegisteredToast')}（${sub.pushChannel} · ${sub.eventTypes.length} 类事件）';
        _pushStatusIsError = false;
      });
      ScaffoldMessenger.of(context).showSnackBar(
        SnackBar(
          content: Text(appTr('offlinePushRegisteredToast')),
          backgroundColor: PacerTheme.riskLow,
        ),
      );
    } catch (e) {
      if (!mounted) return;
      setState(() {
        _pushRegistering = false;
        _pushStatusMessage = '注册推送订阅失败：$e';
        _pushStatusIsError = true;
      });
    }
  }

  Future<void> _handleSendPushTestWake() async {
    if (_pushTesting) return;
    setState(() {
      _pushTesting = true;
      _pushStatusMessage = null;
      _pushStatusIsError = false;
    });
    try {
      final res = await _pushService.sendTestWakePing();
      if (!mounted) return;
      setState(() {
        _pushTesting = false;
        _pushStatusMessage = res.message.isNotEmpty
            ? res.message
            : appTr('offlinePushTestSuccess');
        _pushStatusIsError = !res.success;
      });
      ScaffoldMessenger.of(context).showSnackBar(
        SnackBar(
          content: Text(
            res.message.isNotEmpty
                ? res.message
                : appTr('offlinePushTestSuccess'),
          ),
          backgroundColor:
              res.success ? PacerTheme.riskLow : PacerTheme.riskHigh,
        ),
      );
    } catch (e) {
      if (!mounted) return;
      setState(() {
        _pushTesting = false;
        _pushStatusMessage = '发送锁屏唤醒测试失败：$e';
        _pushStatusIsError = true;
      });
    }
  }

  Future<void> _loadOpsAndCdc() async {
    setState(() {
      _loadingOpsAndCdc = true;
      _opsAndCdcLoadedOnce = true;
      _opsAndCdcError = null;
    });
    try {
      final cdcLoader = widget.cdcPipelinesLoader ??
          ({int? instanceId}) =>
              ApiService().fetchCdcPipelines(instanceId: instanceId);
      final cardsLoader = widget.opsActionCardsLoader ??
          () => ApiService().fetchOpsActionCards();
      final results = await Future.wait([cdcLoader(), cardsLoader()]);
      if (!mounted) return;
      setState(() {
        _cdcPipelines = results[0] as List<MobileCdcPipelineItem>;
        _opsActionCards = results[1] as List<MobileOpsActionCard>;
        _loadingOpsAndCdc = false;
      });
    } catch (e) {
      if (!mounted) return;
      setState(() {
        _loadingOpsAndCdc = false;
        _opsAndCdcError = '拉取 CDC 链路与运营快捷卡片失败：$e';
      });
    }
  }

  Future<void> _handleRunOpsActionCard(MobileOpsActionCard card) async {
    final params = await showDialog<Map<String, dynamic>>(
      context: context,
      builder: (_) => GovOpsActionCardRunDialog(card: card),
    );
    if (!mounted || params == null) return;

    try {
      final executor =
          widget.opsActionCardExecutor ?? ApiService().executeOpsActionCard;
      final res = await executor(card.id, params);
      if (!mounted) return;
      setState(() {
        _lastOpsCardTitle = card.title;
        _lastOpsCardResult = res;
      });
      final toast = res.createdApprovalTicket
          ? '已提交受审单行订正工单 ${res.ticketNo ?? '#${res.ticketId ?? ''}'}'
          : (res.message.isNotEmpty
              ? res.message
              : '快捷卡片执行完成，返回 ${res.rows.length} 条记录');
      ScaffoldMessenger.of(context).showSnackBar(
        SnackBar(
          content: Text(toast),
          backgroundColor:
              res.success ? PacerTheme.riskLow : PacerTheme.riskHigh,
        ),
      );
    } catch (e) {
      if (!mounted) return;
      ScaffoldMessenger.of(context).showSnackBar(
        SnackBar(
          content: Text('执行运营快捷卡片失败：$e'),
          backgroundColor: PacerTheme.riskHigh,
        ),
      );
    }
  }

  Future<void> _handleRunAiRca() async {
    final instanceId = _selectedInstanceId;
    if (instanceId == null || _runningAiRca) {
      setState(() => _aiRcaError = '请先选择目标数据库实例');
      return;
    }

    final rawInput = _aiRcaInputCtrl.text.trim();
    final upper = rawInput.toUpperCase();
    final looksLikeSql = upper.startsWith('SELECT') ||
        upper.startsWith('UPDATE') ||
        upper.startsWith('DELETE') ||
        upper.startsWith('WITH') ||
        upper.startsWith('ALTER');

    setState(() {
      _runningAiRca = true;
      _aiRcaError = null;
    });

    try {
      final diagnoser = widget.aiRcaDiagnoser ?? ApiService().runAiRcaDiagnosis;
      final summary = await diagnoser(
        instanceId: instanceId,
        dbName: _dbCtrl.text.trim().isNotEmpty ? _dbCtrl.text.trim() : null,
        sql: looksLikeSql ? rawInput : null,
        question: looksLikeSql
            ? '请针对该 SQL 结合实时慢查询、锁等待与索引元数据输出根因摘要'
            : (rawInput.isNotEmpty ? rawInput : '请对该实例执行只读巡检与根因排障'),
      );
      if (!mounted) return;
      setState(() {
        _aiRcaSummary = summary;
        _runningAiRca = false;
      });
    } catch (e) {
      if (!mounted) return;
      setState(() {
        _runningAiRca = false;
        _aiRcaError = 'AI 排障根因诊断失败：$e';
      });
    }
  }

  Future<void> _refreshCurrentTab() async {
    switch (_tabController.index) {
      case 0:
        await _loadApprovals();
        break;
      case 1:
        if (_selectedInstanceId != null) {
          await _loadDatabasesForInstance(_selectedInstanceId!);
        } else {
          await _loadInstances();
        }
        break;
      case 2:
        await Future.wait([
          _loadInspectionAndDrift(),
          _loadDbParamSnapshots(),
          _loadAshTimeline(),
          _loadShardGroups(),
        ]);
        break;
      default:
        await Future.wait([
          _loadOpsAndCdc(),
          _loadDataApiWatchlist(),
        ]);
        break;
    }
  }

  Future<void> _handleQueryAccessAction(
    QueryAccessApprovalItem item, {
    required bool approve,
  }) async {
    final actionKey = 'qa_${item.id}';
    if (_submittingApprovalKeys.contains(actionKey)) return;

    final comment = await showDialog<String>(
      context: context,
      builder: (_) => GovApprovalCommentDialog(
        title: approve ? '批准临时库表查询授权' : '驳回查询权限申请',
        summary:
            '${item.displayApplicant} 申请访问 ${item.instanceName} / ${item.dbName}（表：${item.tablesDisplay}，有效期 ${item.expireHours}h）',
        approve: approve,
        defaultComment: approve ? '同意按最小范围限时只读查询' : '',
      ),
    );
    if (!mounted || comment == null) return;

    setState(() => _submittingApprovalKeys.add(actionKey));
    try {
      final updated = approve
          ? await (widget.queryAccessApprover ??
              ApiService().approveQueryAccess)(item.id, comment: comment)
          : await (widget.queryAccessRejector ??
              ApiService().rejectQueryAccess)(item.id, comment);
      if (!mounted) return;
      setState(() {
        _queryAccessItems = _queryAccessItems
            .map((x) => x.id == item.id ? updated : x)
            .toList();
      });
      ScaffoldMessenger.of(context).showSnackBar(
        SnackBar(
          content: Text(
            approve
                ? '已批准 #${item.id} 临时查询授权，到期后系统将自动回收'
                : '已驳回 #${item.id} 临时查询权限申请',
          ),
          backgroundColor: approve ? PacerTheme.riskLow : PacerTheme.riskMedium,
        ),
      );
    } catch (e) {
      if (!mounted) return;
      ScaffoldMessenger.of(context).showSnackBar(
        SnackBar(
          content: Text('操作失败：$e'),
          backgroundColor: PacerTheme.riskHigh,
        ),
      );
    } finally {
      if (mounted) setState(() => _submittingApprovalKeys.remove(actionKey));
    }
  }

  Future<void> _handleDataExportAction(
    DataExportApprovalItem item, {
    required bool approve,
  }) async {
    final actionKey = 'de_${item.id}';
    if (_submittingApprovalKeys.contains(actionKey)) return;

    final comment = await showDialog<String>(
      context: context,
      builder: (_) => GovApprovalCommentDialog(
        title: approve ? '批准受控脱敏导出工单' : '驳回数据导出申请',
        summary:
            '${item.displayApplicant} 申请导出 ${item.instanceName} / ${item.dbName}（上限 ${item.maxRows} 行 · ${item.format}）',
        approve: approve,
        defaultComment: approve ? '同意执行服务端脱敏与水印导出' : '',
      ),
    );
    if (!mounted || comment == null) return;

    setState(() => _submittingApprovalKeys.add(actionKey));
    try {
      final updated = approve
          ? await (widget.dataExportApprover ??
              ApiService().approveDataExport)(item.id, comment: comment)
          : await (widget.dataExportRejector ??
              ApiService().rejectDataExport)(item.id, comment);
      if (!mounted) return;
      setState(() {
        _dataExportItems = _dataExportItems
            .map((x) => x.id == item.id ? updated : x)
            .toList();
      });
      ScaffoldMessenger.of(context).showSnackBar(
        SnackBar(
          content: Text(
            approve
                ? '已批准导出工单 #${item.id}，后台已启动脱敏导出'
                : '已驳回导出工单 #${item.id}',
          ),
          backgroundColor: approve ? PacerTheme.riskLow : PacerTheme.riskMedium,
        ),
      );
    } catch (e) {
      if (!mounted) return;
      ScaffoldMessenger.of(context).showSnackBar(
        SnackBar(
          content: Text('操作失败：$e'),
          backgroundColor: PacerTheme.riskHigh,
        ),
      );
    } finally {
      if (mounted) setState(() => _submittingApprovalKeys.remove(actionKey));
    }
  }

  String _previewStructuredSql() {
    try {
      return EmergencyLookupSqlGuard.buildPointLookupSql(
        tableName: _tableCtrl.text,
        keyColumn: _keyColCtrl.text,
        keyValue: _keyValCtrl.text,
        limit: _lookupLimit,
      );
    } catch (_) {
      return 'SELECT * FROM `<table_name>` WHERE `<index_col>` = \'<value>\' LIMIT $_lookupLimit';
    }
  }

  Future<void> _handleExecuteEmergencyLookup() async {
    final instanceId = _selectedInstanceId;
    if (instanceId == null) {
      setState(() => _lookupError = '请先选择已授权的目标数据库实例');
      return;
    }
    final dbName = _dbCtrl.text.trim();
    if (dbName.isEmpty) {
      setState(() => _lookupError = '请填写目标数据库名称');
      return;
    }

    String guardedSql;
    try {
      if (_structuredMode) {
        guardedSql = EmergencyLookupSqlGuard.buildPointLookupSql(
          tableName: _tableCtrl.text,
          keyColumn: _keyColCtrl.text,
          keyValue: _keyValCtrl.text,
          limit: _lookupLimit,
        );
      } else {
        guardedSql = EmergencyLookupSqlGuard.enforceReadOnlySelectLimit(
          _rawSqlCtrl.text,
          maxRows: _lookupLimit,
        );
      }
    } on ApiException catch (e) {
      setState(() => _lookupError = e.message);
      return;
    } catch (e) {
      setState(() => _lookupError = 'SQL 安全校验未通过：$e');
      return;
    }

    setState(() {
      _executingLookup = true;
      _lookupError = null;
    });

    try {
      final executor = widget.emergencyQueryExecutor ??
          ApiService().executeEmergencyReadOnlyQuery;
      final res = await executor(
        instanceId: instanceId,
        dbName: dbName,
        sql: guardedSql,
        limit: _lookupLimit,
      );
      if (!mounted) return;
      if (!res.success && (res.errorMessage?.isNotEmpty ?? false)) {
        setState(() {
          _executingLookup = false;
          _lookupError = res.errorMessage;
        });
        return;
      }
      setState(() {
        _executingLookup = false;
        _lookupResult = res;
      });
    } catch (e) {
      if (!mounted) return;
      setState(() {
        _executingLookup = false;
        _lookupError = '执行受控脱敏点查失败：$e';
      });
    }
  }

  Future<void> _handleGenerateInspection() async {
    final instanceId = _selectedInstanceId;
    if (instanceId == null || _generatingInspection) return;

    setState(() => _generatingInspection = true);
    try {
      final generator =
          widget.inspectionGenerator ?? ApiService().generateInspectionReport;
      final created = await generator(instanceId);
      if (!mounted) return;
      setState(() {
        _inspectionReports = [
          created,
          ..._inspectionReports.where((r) => r.reportCode != created.reportCode),
        ];
        _generatingInspection = false;
      });
      ScaffoldMessenger.of(context).showSnackBar(
        SnackBar(
          content: Text(
            '实时巡检完成：${created.instanceName} 健康评分 ${created.healthScore} 分（${created.gradeLabel}）',
          ),
          backgroundColor: created.isHealthy
              ? PacerTheme.riskLow
              : (created.isWarning
                  ? PacerTheme.riskMedium
                  : PacerTheme.riskHigh),
        ),
      );
    } catch (e) {
      if (!mounted) return;
      setState(() => _generatingInspection = false);
      ScaffoldMessenger.of(context).showSnackBar(
        SnackBar(
          content: Text('触发实时巡检失败：$e'),
          backgroundColor: PacerTheme.riskHigh,
        ),
      );
    }
  }

  Future<void> _copyText(String text, String toast) async {
    await Clipboard.setData(ClipboardData(text: text));
    if (!mounted) return;
    ScaffoldMessenger.of(context).showSnackBar(
      SnackBar(content: Text(toast), backgroundColor: PacerTheme.riskLow),
    );
  }

  int get _pendingQueryAccessCount =>
      _queryAccessItems.where((x) => x.isPending).length;

  int get _pendingDataExportCount =>
      _dataExportItems.where((x) => x.isPending).length;

  int get _unauthorizedDriftCount =>
      _driftRecords.where((d) => d.isOutOfBandUnauthorized).length;

  int get _cdcAlertCount => _cdcPipelines.where((p) => p.hasAlert).length;

  @override
  Widget build(BuildContext context) {
    final theme = Theme.of(context);
    final cs = theme.colorScheme;
    final isDark = theme.brightness == Brightness.dark;
    final borderColor =
        isDark ? const Color(0xFF334155) : const Color(0xFFE2E8F0);
    final subtleText =
        isDark ? const Color(0xFF94A3B8) : const Color(0xFF64748B);
    final totalPending = _pendingQueryAccessCount + _pendingDataExportCount;

    return Scaffold(
      appBar: AppBar(
        title: Text(appTr('govGuardTitle')),
        actions: [
          IconButton(
            tooltip: appTr('refresh'),
            icon: const Icon(Icons.refresh),
            onPressed: _refreshCurrentTab,
          ),
        ],
        bottom: TabBar(
          controller: _tabController,
          isScrollable: true,
          tabAlignment: TabAlignment.start,
          labelColor: cs.primary,
          unselectedLabelColor: subtleText,
          indicatorColor: cs.primary,
          labelStyle:
              const TextStyle(fontSize: 12.5, fontWeight: FontWeight.w600),
          tabs: [
            Tab(
              key: const Key('gov_tab_approvals'),
              icon: Badge(
                isLabelVisible: totalPending > 0,
                label: Text('$totalPending'),
                backgroundColor: PacerTheme.riskHigh,
                child: const Icon(Icons.fact_check_outlined, size: 18),
              ),
              text: appTr('govTabApprovals'),
            ),
            Tab(
              key: const Key('gov_tab_lookup'),
              icon: const Icon(Icons.manage_search_outlined, size: 18),
              text: appTr('govTabLookup'),
            ),
            Tab(
              key: const Key('gov_tab_inspection'),
              icon: Badge(
                isLabelVisible: _unauthorizedDriftCount > 0,
                label: Text('$_unauthorizedDriftCount'),
                backgroundColor: PacerTheme.riskHigh,
                child: const Icon(Icons.health_and_safety_outlined, size: 18),
              ),
              text: appTr('govTabInspection'),
            ),
            Tab(
              key: const Key('gov_tab_ops_ai'),
              icon: Badge(
                isLabelVisible: _cdcAlertCount > 0,
                label: Text('$_cdcAlertCount'),
                backgroundColor: PacerTheme.riskHigh,
                child: const Icon(Icons.auto_awesome_outlined, size: 18),
              ),
              text: appTr('govTabOpsAi'),
            ),
          ],
        ),
      ),
      body: TabBarView(
        controller: _tabController,
        children: [
          _buildApprovalsTab(context, isDark, subtleText, borderColor),
          _buildEmergencyLookupTab(context, isDark, subtleText, borderColor),
          _buildInspectionAndDriftTab(context, isDark, subtleText, borderColor),
          _buildCdcOpsAndAiRcaTab(context, isDark, subtleText, borderColor),
        ],
      ),
    );
  }

  Widget _buildApprovalsTab(
    BuildContext context,
    bool isDark,
    Color subtleText,
    Color borderColor,
  ) {
    final showQa = _approvalFilter != 'DATA_EXPORT';
    final showDe = _approvalFilter != 'QUERY_ACCESS';
    final onlyPending = _approvalFilter == 'PENDING';

    final visibleQa = showQa
        ? _queryAccessItems.where((x) => !onlyPending || x.isPending).toList()
        : const <QueryAccessApprovalItem>[];
    final visibleDe = showDe
        ? _dataExportItems.where((x) => !onlyPending || x.isPending).toList()
        : const <DataExportApprovalItem>[];

    return RefreshIndicator(
      onRefresh: _loadApprovals,
      child: ListView(
        physics: const AlwaysScrollableScrollPhysics(),
        padding: const EdgeInsets.all(16),
        children: [
          Row(
            children: [
              GovUiHelpers.metricPill(
                '待审查询授权',
                '$_pendingQueryAccessCount',
                PacerTheme.primaryBlue,
                isDark,
              ),
              const SizedBox(width: 8),
              GovUiHelpers.metricPill(
                '待审数据导出',
                '$_pendingDataExportCount',
                PacerTheme.riskMedium,
                isDark,
              ),
              const SizedBox(width: 8),
              GovUiHelpers.metricPill(
                '总待办审批',
                '${_pendingQueryAccessCount + _pendingDataExportCount}',
                (_pendingQueryAccessCount + _pendingDataExportCount) > 0
                    ? PacerTheme.riskHigh
                    : PacerTheme.riskLow,
                isDark,
              ),
            ],
          ),
          const SizedBox(height: 12),
          SingleChildScrollView(
            scrollDirection: Axis.horizontal,
            child: Row(
              children: [
                ChoiceChip(
                  label: Text(
                    '仅待审批 (${_pendingQueryAccessCount + _pendingDataExportCount})',
                  ),
                  selected: _approvalFilter == 'PENDING',
                  onSelected: (_) => setState(() => _approvalFilter = 'PENDING'),
                ),
                const SizedBox(width: 8),
                ChoiceChip(
                  label: Text(
                    '全部 (${_queryAccessItems.length + _dataExportItems.length})',
                  ),
                  selected: _approvalFilter == 'ALL',
                  onSelected: (_) => setState(() => _approvalFilter = 'ALL'),
                ),
                const SizedBox(width: 8),
                ChoiceChip(
                  label: Text('查询授权 (${_queryAccessItems.length})'),
                  selected: _approvalFilter == 'QUERY_ACCESS',
                  onSelected: (_) =>
                      setState(() => _approvalFilter = 'QUERY_ACCESS'),
                ),
                const SizedBox(width: 8),
                ChoiceChip(
                  label: Text('导出工单 (${_dataExportItems.length})'),
                  selected: _approvalFilter == 'DATA_EXPORT',
                  onSelected: (_) =>
                      setState(() => _approvalFilter = 'DATA_EXPORT'),
                ),
              ],
            ),
          ),
          const SizedBox(height: 14),
          if (_loadingApprovals)
            const Padding(
              padding: EdgeInsets.symmetric(vertical: 48),
              child: Center(child: CircularProgressIndicator()),
            )
          else if (_approvalsError != null)
            GovUiHelpers.errorBox(
              _approvalsError!,
              onRetry: _loadApprovals,
              isDark: isDark,
            )
          else if (visibleQa.isEmpty && visibleDe.isEmpty)
            GovUiHelpers.emptyBox(
              context,
              icon: Icons.verified_outlined,
              title: '当前无匹配的查询授权或导出审批单',
              subtitle: '下拉刷新可实时同步最新待审批任务',
              borderColor: borderColor,
              subtleText: subtleText,
            )
          else ...[
            if (visibleQa.isNotEmpty) ...[
              GovUiHelpers.sectionHeader(
                context,
                icon: Icons.vpn_key_outlined,
                title: appTr('govQueryAccessSection'),
                count: visibleQa.length,
                color: PacerTheme.primaryBlue,
              ),
              const SizedBox(height: 8),
              ...visibleQa.map(
                (item) => GovQueryAccessApprovalCard(
                  item: item,
                  busy: _submittingApprovalKeys.contains('qa_${item.id}'),
                  onApprove: () =>
                      _handleQueryAccessAction(item, approve: true),
                  onReject: () =>
                      _handleQueryAccessAction(item, approve: false),
                ),
              ),
              const SizedBox(height: 8),
            ],
            if (visibleDe.isNotEmpty) ...[
              GovUiHelpers.sectionHeader(
                context,
                icon: Icons.file_download_outlined,
                title: appTr('govDataExportSection'),
                count: visibleDe.length,
                color: PacerTheme.riskMedium,
              ),
              const SizedBox(height: 8),
              ...visibleDe.map(
                (item) => GovDataExportApprovalCard(
                  item: item,
                  busy: _submittingApprovalKeys.contains('de_${item.id}'),
                  onApprove: () =>
                      _handleDataExportAction(item, approve: true),
                  onReject: () =>
                      _handleDataExportAction(item, approve: false),
                ),
              ),
            ],
          ],
        ],
      ),
    );
  }

  Widget _buildEmergencyLookupTab(
    BuildContext context,
    bool isDark,
    Color subtleText,
    Color borderColor,
  ) {
    return GovEmergencyLookupTabView(
      instanceDropdown: _buildInstanceDropdown(
        key: const Key('gov_lookup_instance_selector'),
        subtleText: subtleText,
        onSelected: (newId) {
          setState(() {
            _selectedInstanceId = newId;
            _databases = [];
            _tables = [];
          });
          _loadDatabasesForInstance(newId);
        },
      ),
      structuredMode: _structuredMode,
      dbCtrl: _dbCtrl,
      tableCtrl: _tableCtrl,
      keyColCtrl: _keyColCtrl,
      keyValCtrl: _keyValCtrl,
      rawSqlCtrl: _rawSqlCtrl,
      databases: _databases,
      tables: _tables,
      lookupLimit: _lookupLimit,
      executingLookup: _executingLookup,
      lookupError: _lookupError,
      lookupResult: _lookupResult,
      previewStructuredSql: _previewStructuredSql(),
      onModeChanged: (isStructured) => setState(() {
        _structuredMode = isStructured;
        _lookupError = null;
        if (!isStructured &&
            _rawSqlCtrl.text.trim().isEmpty &&
            _tableCtrl.text.trim().isNotEmpty &&
            _keyValCtrl.text.trim().isNotEmpty) {
          _rawSqlCtrl.text = _previewStructuredSql();
        }
      }),
      onDatabaseSubmitted: (val) {
        if (_selectedInstanceId != null && val.trim().isNotEmpty) {
          _loadTablesForDatabase(_selectedInstanceId!, val.trim());
        }
      },
      onDatabasePicked: (db) {
        setState(() => _dbCtrl.text = db);
        if (_selectedInstanceId != null) {
          _loadTablesForDatabase(_selectedInstanceId!, db);
        }
      },
      onTablePicked: (tbl) => setState(() => _tableCtrl.text = tbl),
      onFieldEdited: () => setState(() {}),
      onLimitChanged: (n) => setState(() => _lookupLimit = n),
      onExecute: _handleExecuteEmergencyLookup,
    );
  }

  Widget _buildInspectionAndDriftTab(
    BuildContext context,
    bool isDark,
    Color subtleText,
    Color borderColor,
  ) {
    final visibleDrifts = _onlyUnauthorizedDrift
        ? _driftRecords.where((d) => d.isOutOfBandUnauthorized).toList()
        : _driftRecords;
    final authorizedCount =
        _driftRecords.where((d) => d.isAuthorizedTicket).length;

    return RefreshIndicator(
      onRefresh: () async {
        await Future.wait([
          _loadInspectionAndDrift(),
          _loadDbParamSnapshots(),
          _loadAshTimeline(),
          _loadShardGroups(),
        ]);
      },
      child: ListView(
        physics: const AlwaysScrollableScrollPhysics(),
        padding: const EdgeInsets.all(16),
        children: [
          Card(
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
                  _buildInstanceDropdown(
                    key: const Key('gov_insp_instance_selector'),
                    subtleText: subtleText,
                    onSelected: (newId) {
                      setState(() => _selectedInstanceId = newId);
                      _loadAshTimeline();
                      _loadDbParamSnapshots();
                    },
                  ),
                  const SizedBox(height: 10),
                  SizedBox(
                    width: double.infinity,
                    child: ElevatedButton.icon(
                      key: const Key('gov_insp_generate_btn'),
                      onPressed:
                          (_selectedInstanceId == null || _generatingInspection)
                              ? null
                              : _handleGenerateInspection,
                      icon: _generatingInspection
                          ? const SizedBox(
                              width: 15,
                              height: 15,
                              child: CircularProgressIndicator(
                                strokeWidth: 2,
                                color: Colors.white,
                              ),
                            )
                          : const Icon(Icons.radar_outlined, size: 18),
                      label: Text(
                        _generatingInspection
                            ? '正在实时采集健康指标...'
                            : appTr('govTriggerInspection'),
                      ),
                    ),
                  ),
                ],
              ),
            ),
          ),
          const SizedBox(height: 14),
          Row(
            children: [
              GovUiHelpers.metricPill(
                '计划外高危漂移',
                '$_unauthorizedDriftCount',
                _unauthorizedDriftCount > 0
                    ? PacerTheme.riskHigh
                    : PacerTheme.riskLow,
                isDark,
              ),
              const SizedBox(width: 8),
              GovUiHelpers.metricPill(
                '工单合规变更',
                '$authorizedCount',
                PacerTheme.accentCyan,
                isDark,
              ),
              const SizedBox(width: 8),
              GovUiHelpers.metricPill(
                '巡检报告数',
                '${_inspectionReports.length}',
                PacerTheme.primaryBlue,
                isDark,
              ),
            ],
          ),
          const SizedBox(height: 14),
          if (_loadingHealthAndDrift)
            const Padding(
              padding: EdgeInsets.symmetric(vertical: 48),
              child: Center(child: CircularProgressIndicator()),
            )
          else if (_healthError != null)
            GovUiHelpers.errorBox(
              _healthError!,
              onRetry: _loadInspectionAndDrift,
              isDark: isDark,
            )
          else ...[
            Row(
              children: [
                Expanded(
                  child: GovUiHelpers.sectionHeader(
                    context,
                    icon: Icons.warning_amber_rounded,
                    title: appTr('govDriftAlerts'),
                    count: visibleDrifts.length,
                    color: PacerTheme.riskHigh,
                  ),
                ),
                ChoiceChip(
                  key: const Key('gov_drift_filter_unauthorized'),
                  label: const Text(
                    '仅看计划外高危',
                    style: TextStyle(fontSize: 11.5),
                  ),
                  visualDensity: VisualDensity.compact,
                  selected: _onlyUnauthorizedDrift,
                  onSelected: (selected) =>
                      setState(() => _onlyUnauthorizedDrift = selected),
                ),
              ],
            ),
            const SizedBox(height: 8),
            if (visibleDrifts.isEmpty)
              GovUiHelpers.emptyBox(
                context,
                icon: Icons.verified_user_outlined,
                title: _onlyUnauthorizedDrift
                    ? '当前无计划外未授权结构漂移告警'
                    : '暂无结构漂移巡检记录',
                subtitle: '持续监听纳管库表结构基线变化',
                borderColor: borderColor,
                subtleText: subtleText,
              )
            else
              ...visibleDrifts.map(
                (item) => GovDriftAlertCard(item: item, onCopyText: _copyText),
              ),
            const SizedBox(height: 16),
            GovUiHelpers.sectionHeader(
              context,
              icon: Icons.monitor_heart_outlined,
              title: appTr('govInspectionReports'),
              count: _inspectionReports.length,
              color: PacerTheme.primaryBlue,
            ),
            const SizedBox(height: 8),
            if (_inspectionReports.isEmpty)
              GovUiHelpers.emptyBox(
                context,
                icon: Icons.assessment_outlined,
                title: '暂无实例健康巡检报告',
                subtitle: '选择上方纳管实例并点击「触发实时巡检」生成健康评分',
                borderColor: borderColor,
                subtleText: subtleText,
              )
            else
              ..._inspectionReports.map(
                (report) => GovInspectionReportCard(report: report),
              ),
            const SizedBox(height: 16),
            GovDbParamDriftSection(
              selectedInstanceId: _selectedInstanceId,
              snapshots: _dbParamSnapshots,
              compareResult: _dbParamCompareResult,
              loading: _loadingDbParams,
              capturing: _capturingDbParam,
              comparing: _comparingDbParams,
              errorMessage: _dbParamError,
              onCapture: _handleCaptureDbParamSnapshot,
              onCompare: _handleCompareDbParamSnapshots,
            ),
            const SizedBox(height: 16),
            AshWaitTriageCard(
              timeline: _ashTimeline,
              loading: _loadingAsh,
              sampling: _samplingAsh,
              errorMessage: _ashError,
              killingSessionIds: _killingAshSessionIds,
              onRefresh: _loadAshTimeline,
              onCaptureSample: _handleCaptureAshSample,
              onKillBlocker: _handleKillAshBlocker,
            ),
            const SizedBox(height: 16),
            ShardWaveControlCard(
              shardGroups: _shardGroups,
              loading: _loadingShardGroups,
              errorMessage: _shardGroupsError,
              controllingKeys: _controllingShardWaveKeys,
              onRefresh: _loadShardGroups,
              onControlWave: _handleControlShardWave,
            ),
          ],
        ],
      ),
    );
  }

  Widget _buildCdcOpsAndAiRcaTab(
    BuildContext context,
    bool isDark,
    Color subtleText,
    Color borderColor,
  ) {
    final cs = Theme.of(context).colorScheme;
    final visiblePipelines = _onlyCdcAlerts
        ? _cdcPipelines.where((p) => p.hasAlert).toList()
        : _cdcPipelines;

    return RefreshIndicator(
      onRefresh: () async {
        await Future.wait([_loadOpsAndCdc(), _loadDataApiWatchlist()]);
      },
      child: ListView(
        physics: const AlwaysScrollableScrollPhysics(),
        padding: const EdgeInsets.all(16),
        children: [
          Row(
            children: [
              GovUiHelpers.metricPill(
                'CDC 延迟告警',
                '$_cdcAlertCount',
                _cdcAlertCount > 0 ? PacerTheme.riskHigh : PacerTheme.riskLow,
                isDark,
              ),
              const SizedBox(width: 8),
              GovUiHelpers.metricPill(
                '同步链路数',
                '${_cdcPipelines.length}',
                PacerTheme.primaryBlue,
                isDark,
              ),
              const SizedBox(width: 8),
              GovUiHelpers.metricPill(
                '零 SQL 卡片',
                '${_opsActionCards.length}',
                PacerTheme.accentCyan,
                isDark,
              ),
            ],
          ),
          const SizedBox(height: 14),
          if (_loadingOpsAndCdc)
            const Padding(
              padding: EdgeInsets.symmetric(vertical: 32),
              child: Center(child: CircularProgressIndicator()),
            )
          else if (_opsAndCdcError != null)
            Padding(
              padding: const EdgeInsets.only(bottom: 14),
              child: GovUiHelpers.errorBox(
                _opsAndCdcError!,
                onRetry: _loadOpsAndCdc,
                isDark: isDark,
              ),
            )
          else ...[
            Row(
              children: [
                Expanded(
                  child: GovUiHelpers.sectionHeader(
                    context,
                    icon: Icons.sync_problem_outlined,
                    title: appTr('govCdcSectionTitle'),
                    count: visiblePipelines.length,
                    color: _cdcAlertCount > 0
                        ? PacerTheme.riskHigh
                        : PacerTheme.primaryBlue,
                  ),
                ),
                ChoiceChip(
                  key: const Key('gov_cdc_filter_alerts'),
                  label: Text(
                    appTr('govCdcOnlyAlerts'),
                    style: const TextStyle(fontSize: 11.5),
                  ),
                  visualDensity: VisualDensity.compact,
                  selected: _onlyCdcAlerts,
                  onSelected: (v) => setState(() => _onlyCdcAlerts = v),
                ),
              ],
            ),
            const SizedBox(height: 8),
            if (visiblePipelines.isEmpty)
              GovUiHelpers.emptyBox(
                context,
                icon: Icons.sync_alt_outlined,
                title: appTr('govCdcEmpty'),
                subtitle: '下拉刷新同步实时 CDC 链路位点与延迟指标',
                borderColor: borderColor,
                subtleText: subtleText,
              )
            else
              ...visiblePipelines.map((pipe) => GovCdcPipelineCard(pipe: pipe)),
            const SizedBox(height: 16),
            GovUiHelpers.sectionHeader(
              context,
              icon: Icons.bolt_outlined,
              title: appTr('govOpsCardsSectionTitle'),
              count: _opsActionCards.length,
              color: PacerTheme.accentCyan,
            ),
            const SizedBox(height: 8),
            if (_opsActionCards.isEmpty)
              GovUiHelpers.emptyBox(
                context,
                icon: Icons.view_carousel_outlined,
                title: appTr('govOpsCardsEmpty'),
                subtitle: '管理员配置参数化运营卡片后，可在此零 SQL 一键填参执行',
                borderColor: borderColor,
                subtleText: subtleText,
              )
            else
              ..._opsActionCards.map(
                (card) => GovOpsActionCardTile(
                  card: card,
                  onRun: () => _handleRunOpsActionCard(card),
                ),
              ),
            if (_lastOpsCardResult != null) ...[
              const SizedBox(height: 8),
              GovOpsCardResultPanel(
                title: _lastOpsCardTitle ?? '快捷卡片结果',
                result: _lastOpsCardResult!,
              ),
            ],
            const SizedBox(height: 16),
          ],
          GovUiHelpers.sectionHeader(
            context,
            icon: Icons.psychology_alt_outlined,
            title: appTr('govAiRcaSectionTitle'),
            count: _aiRcaSummary == null ? 0 : _aiRcaSummary!.rootCauses.length,
            color: PacerTheme.primaryBlue,
          ),
          const SizedBox(height: 8),
          Card(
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
                  _buildInstanceDropdown(
                    key: const Key('gov_ai_rca_instance_selector'),
                    subtleText: subtleText,
                    onSelected: (newId) =>
                        setState(() => _selectedInstanceId = newId),
                  ),
                  const SizedBox(height: 10),
                  TextField(
                    key: const Key('gov_ai_rca_input'),
                    controller: _aiRcaInputCtrl,
                    maxLines: 3,
                    style: TextStyle(fontSize: 12.5, color: cs.onSurface),
                    decoration: InputDecoration(
                      labelText: appTr('govAiRcaSectionTitle'),
                      hintText: appTr('govAiRcaInputHint'),
                      hintStyle: const TextStyle(fontSize: 12),
                      border: const OutlineInputBorder(),
                    ),
                  ),
                  const SizedBox(height: 10),
                  SizedBox(
                    width: double.infinity,
                    child: ElevatedButton.icon(
                      key: const Key('gov_ai_rca_run_btn'),
                      onPressed:
                          (_selectedInstanceId == null || _runningAiRca)
                              ? null
                              : _handleRunAiRca,
                      icon: _runningAiRca
                          ? const SizedBox(
                              width: 15,
                              height: 15,
                              child: CircularProgressIndicator(
                                strokeWidth: 2,
                                color: Colors.white,
                              ),
                            )
                          : const Icon(Icons.auto_awesome, size: 18),
                      label: Text(
                        _runningAiRca
                            ? '正在采集只读取证链路并生成根因摘要...'
                            : appTr('govAiRcaRun'),
                      ),
                    ),
                  ),
                  if (_aiRcaError != null) ...[
                    const SizedBox(height: 10),
                    Text(
                      _aiRcaError!,
                      style: const TextStyle(
                        fontSize: 12,
                        color: PacerTheme.riskHigh,
                      ),
                    ),
                  ],
                ],
              ),
            ),
          ),
          if (_aiRcaSummary != null) ...[
            const SizedBox(height: 12),
            GovAiRcaSummaryCard(rca: _aiRcaSummary!, onCopyText: _copyText),
          ],
          const SizedBox(height: 16),
          GovOfflinePushGatewaySection(
            pushService: _pushService,
            endpointCtrl: _pushEndpointCtrl,
            secretCtrl: _pushSecretCtrl,
            selectedChannel: _pushChannel,
            selectedEvents: _pushSelectedEvents,
            registering: _pushRegistering,
            testing: _pushTesting,
            statusMessage: _pushStatusMessage,
            statusIsError: _pushStatusIsError,
            onChannelChanged: (val) => setState(() => _pushChannel = val),
            onToggleEvent: (ev, on) {
              setState(() {
                if (on) {
                  _pushSelectedEvents.add(ev);
                } else {
                  _pushSelectedEvents.remove(ev);
                }
              });
              _pushService.setEventEnabled(ev, on);
            },
            onRegister: _handleRegisterOfflinePush,
            onTestWake: _handleSendPushTestWake,
          ),
          const SizedBox(height: 16),
          DataApiWatchlistCard(
            apis: _dataApis,
            pinnedApiIds: _pinnedDataApiIds,
            loading: _loadingDataApis,
            errorMessage: _dataApisError,
            onRefresh: _loadDataApiWatchlist,
            onTogglePin: _togglePinDataApi,
            onQuickQuery: widget.dataApiQuickQuerier ??
                ({
                  required String pathSlug,
                  String? scopeToken,
                  List<DataApiDynamicFilterRule> filters = const [],
                  int limit = 20,
                }) =>
                    ApiService().queryPublishedDataApiDynamic(
                      pathSlug: pathSlug,
                      scopeToken: scopeToken,
                      filters: filters,
                      limit: limit,
                    ),
          ),
        ],
      ),
    );
  }

  Widget _buildInstanceDropdown({
    required Key key,
    required Color subtleText,
    required ValueChanged<int> onSelected,
  }) {
    return GovInstanceDropdownField(
      dropdownKey: key,
      instances: _instances,
      selectedInstanceId: _selectedInstanceId,
      loading: _loadingInstances,
      subtleText: subtleText,
      onReload: _loadInstances,
      onSelected: onSelected,
    );
  }
}
