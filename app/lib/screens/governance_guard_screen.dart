import 'dart:async';
import 'package:flutter/material.dart';
import 'package:flutter/services.dart';
import '../l10n/app_localizations.dart';
import '../models/compliance_models.dart';
import '../models/db_instance_model.dart';
import '../services/api_service.dart';
import '../services/cluster_service.dart';
import '../services/offline_push_gateway_service.dart';
import '../theme/pacer_theme.dart';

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

/// 4 合 1 移动端治理与应急台：
/// - Tab 1: 授权与导出审批（临时库表查询权限 + 异步数据导出工单）
/// - Tab 2: 受控脱敏应急点查（单条只读 SELECT · 强制 LIMIT <= 20 · 卡片流动态脱敏展示）
/// - Tab 3: 巡检与漂移告警（实例健康评分巡检 + OUT_OF_BAND_UNAUTHORIZED 计划外漂移高危告警）
/// - Tab 4: CDC 延迟告警 · 运营零 SQL 快捷卡片 · AI 排障根因摘要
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
    this.pushGatewayService,
  });

  @override
  State<GovernanceGuardScreen> createState() => _GovernanceGuardScreenState();
}

class _GovernanceGuardScreenState extends State<GovernanceGuardScreen>
    with SingleTickerProviderStateMixin {
  late final TabController _tabController;

  // 实例与库表上下文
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
  String _approvalFilter = 'PENDING'; // ALL | PENDING | QUERY_ACCESS | DATA_EXPORT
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

  // Tab 3: 巡检与漂移告警 + 数据库内核参数漂移基线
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

  // Tab 4: CDC 延迟告警 · 运营零 SQL 快捷卡片 · AI 排障根因摘要 · 锁屏离线推送网关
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
    if (_tabController.index == 3 && !_opsAndCdcLoadedOnce && !_loadingOpsAndCdc) {
      _loadOpsAndCdc();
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
    final tasks = <Future<void>>[
      _loadInstances(),
      _loadApprovals(),
      _loadInspectionAndDrift(),
      _loadDbParamSnapshots(),
    ];
    if (widget.initialTabIndex == 3 ||
        widget.cdcPipelinesLoader != null ||
        widget.opsActionCardsLoader != null ||
        widget.pushGatewayService != null) {
      tasks.add(_loadOpsAndCdc());
    }
    await Future.wait(tasks);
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
        (ApiService().isSandboxDemoMode || widget.inspectionReportsLoader != null)) {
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
      final results = await Future.wait([
        cdcLoader(),
        cardsLoader(),
      ]);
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
      builder: (_) => _OpsActionCardRunDialog(card: card),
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
          backgroundColor: res.success ? PacerTheme.riskLow : PacerTheme.riskHigh,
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
        await _loadInspectionAndDrift();
        break;
      default:
        await _loadOpsAndCdc();
        break;
    }
  }

  Future<void> _handleQueryAccessAction(
    QueryAccessApprovalItem item, {
    required bool approve,
  }) async {
    final actionKey = 'qa_${item.id}';
    if (_submittingApprovalKeys.contains(actionKey)) return;

    final comment = await _promptApprovalComment(
      title: approve ? '批准临时库表查询授权' : '驳回查询权限申请',
      summary:
          '${item.displayApplicant} 申请访问 ${item.instanceName} / ${item.dbName}（表：${item.tablesDisplay}，有效期 ${item.expireHours}h）',
      approve: approve,
      defaultComment: approve ? '同意按最小范围限时只读查询' : '',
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

    final comment = await _promptApprovalComment(
      title: approve ? '批准受控脱敏导出工单' : '驳回数据导出申请',
      summary:
          '${item.displayApplicant} 申请导出 ${item.instanceName} / ${item.dbName}（上限 ${item.maxRows} 行 · ${item.format}）',
      approve: approve,
      defaultComment: approve ? '同意执行服务端脱敏与水印导出' : '',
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

  Future<String?> _promptApprovalComment({
    required String title,
    required String summary,
    required bool approve,
    required String defaultComment,
  }) {
    return showDialog<String>(
      context: context,
      builder: (_) => _ApprovalCommentDialog(
        title: title,
        summary: summary,
        approve: approve,
        defaultComment: defaultComment,
      ),
    );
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
      SnackBar(
        content: Text(toast),
        backgroundColor: PacerTheme.riskLow,
      ),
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
          labelStyle: const TextStyle(fontSize: 12.5, fontWeight: FontWeight.w600),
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

  // =========================================================================
  // Tab 1: 授权与导出审批
  // =========================================================================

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
        ? _queryAccessItems
            .where((x) => !onlyPending || x.isPending)
            .toList()
        : const <QueryAccessApprovalItem>[];
    final visibleDe = showDe
        ? _dataExportItems
            .where((x) => !onlyPending || x.isPending)
            .toList()
        : const <DataExportApprovalItem>[];

    return RefreshIndicator(
      onRefresh: _loadApprovals,
      child: ListView(
        physics: const AlwaysScrollableScrollPhysics(),
        padding: const EdgeInsets.all(16),
        children: [
          Row(
            children: [
              _buildMetricPill(
                '待审查询授权',
                '$_pendingQueryAccessCount',
                PacerTheme.primaryBlue,
                isDark,
              ),
              const SizedBox(width: 8),
              _buildMetricPill(
                '待审数据导出',
                '$_pendingDataExportCount',
                PacerTheme.riskMedium,
                isDark,
              ),
              const SizedBox(width: 8),
              _buildMetricPill(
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
            _buildErrorBox(
              _approvalsError!,
              onRetry: _loadApprovals,
              isDark: isDark,
            )
          else if (visibleQa.isEmpty && visibleDe.isEmpty)
            _buildEmptyBox(
              icon: Icons.verified_outlined,
              title: '当前无匹配的查询授权或导出审批单',
              subtitle: '下拉刷新可实时同步最新待审批任务',
              borderColor: borderColor,
              subtleText: subtleText,
            )
          else ...[
            if (visibleQa.isNotEmpty) ...[
              _buildSectionHeader(
                icon: Icons.vpn_key_outlined,
                title: appTr('govQueryAccessSection'),
                count: visibleQa.length,
                color: PacerTheme.primaryBlue,
              ),
              const SizedBox(height: 8),
              ...visibleQa.map(
                (item) => _buildQueryAccessCard(
                  context,
                  item,
                  isDark,
                  subtleText,
                  borderColor,
                ),
              ),
              const SizedBox(height: 8),
            ],
            if (visibleDe.isNotEmpty) ...[
              _buildSectionHeader(
                icon: Icons.file_download_outlined,
                title: appTr('govDataExportSection'),
                count: visibleDe.length,
                color: PacerTheme.riskMedium,
              ),
              const SizedBox(height: 8),
              ...visibleDe.map(
                (item) => _buildDataExportCard(
                  context,
                  item,
                  isDark,
                  subtleText,
                  borderColor,
                ),
              ),
            ],
          ],
        ],
      ),
    );
  }

  Widget _buildQueryAccessCard(
    BuildContext context,
    QueryAccessApprovalItem item,
    bool isDark,
    Color subtleText,
    Color borderColor,
  ) {
    final cs = Theme.of(context).colorScheme;
    final busy = _submittingApprovalKeys.contains('qa_${item.id}');
    final statusColor = _approvalStatusColor(item.status);

    return Card(
      margin: const EdgeInsets.only(bottom: 12),
      elevation: 0,
      shape: RoundedRectangleBorder(
        borderRadius: BorderRadius.circular(14),
        side: BorderSide(
          color: item.isPending
              ? PacerTheme.primaryBlue.withValues(alpha: 0.45)
              : borderColor,
          width: item.isPending ? 1.3 : 1,
        ),
      ),
      child: Padding(
        padding: const EdgeInsets.all(14),
        child: Column(
          crossAxisAlignment: CrossAxisAlignment.start,
          children: [
            Row(
              children: [
                _buildTagChip('#QA-${item.id}', cs.primary, monospace: true),
                const SizedBox(width: 6),
                _buildTagChip(item.statusLabel, statusColor),
                const Spacer(),
                _buildTagChip(
                  '限时 ${item.expireHours}h',
                  PacerTheme.accentCyan,
                ),
              ],
            ),
            const SizedBox(height: 10),
            Row(
              children: [
                Icon(Icons.dns_outlined, size: 15, color: subtleText),
                const SizedBox(width: 6),
                Expanded(
                  child: Text(
                    '${item.instanceName} / ${item.dbName}',
                    style: TextStyle(
                      fontSize: 13.5,
                      fontWeight: FontWeight.bold,
                      color: cs.onSurface,
                    ),
                    overflow: TextOverflow.ellipsis,
                  ),
                ),
              ],
            ),
            const SizedBox(height: 8),
            Wrap(
              spacing: 6,
              runSpacing: 6,
              children: item.tableNames.isEmpty
                  ? [_buildTagChip('整库 (*)', PacerTheme.riskMedium)]
                  : item.tableNames
                      .map(
                        (t) => _buildTagChip(
                          t == '*' ? '整库 (*)' : t,
                          t == '*'
                              ? PacerTheme.riskMedium
                              : PacerTheme.primaryBlue,
                          monospace: t != '*',
                        ),
                      )
                      .toList(),
            ),
            if (item.reason.trim().isNotEmpty) ...[
              const SizedBox(height: 8),
              Text(
                item.reason,
                style: TextStyle(
                  fontSize: 12.5,
                  color: cs.onSurface.withValues(alpha: 0.85),
                  height: 1.4,
                ),
              ),
            ],
            const SizedBox(height: 8),
            Wrap(
              spacing: 12,
              runSpacing: 4,
              children: [
                Text(
                  '申请人：${item.displayApplicant}',
                  style: TextStyle(fontSize: 11.5, color: subtleText),
                ),
                if (item.createdAt != null)
                  Text(
                    '提交：${formatCompactTimestamp(item.createdAt)}',
                    style: TextStyle(fontSize: 11.5, color: subtleText),
                  ),
              ],
            ),
            if (!item.isPending &&
                (item.approveComment?.isNotEmpty == true ||
                    item.displayApprover.isNotEmpty)) ...[
              const SizedBox(height: 8),
              Container(
                width: double.infinity,
                padding:
                    const EdgeInsets.symmetric(horizontal: 10, vertical: 7),
                decoration: BoxDecoration(
                  color: statusColor.withValues(alpha: isDark ? 0.16 : 0.08),
                  borderRadius: BorderRadius.circular(8),
                ),
                child: Text(
                  '${item.displayApprover.isNotEmpty ? "${item.displayApprover} · " : ""}${item.approveComment ?? item.statusLabel}',
                  style: TextStyle(fontSize: 11.5, color: statusColor),
                ),
              ),
            ],
            if (item.isPending) ...[
              const SizedBox(height: 12),
              Row(
                mainAxisAlignment: MainAxisAlignment.end,
                children: [
                  OutlinedButton.icon(
                    key: Key('gov_qa_reject_${item.id}'),
                    style: OutlinedButton.styleFrom(
                      foregroundColor: PacerTheme.riskHigh,
                      side: const BorderSide(color: PacerTheme.riskHigh),
                      padding: const EdgeInsets.symmetric(
                        horizontal: 12,
                        vertical: 8,
                      ),
                    ),
                    onPressed: busy
                        ? null
                        : () => _handleQueryAccessAction(item, approve: false),
                    icon: const Icon(Icons.close, size: 16),
                    label: Text(appTr('reject')),
                  ),
                  const SizedBox(width: 10),
                  ElevatedButton.icon(
                    key: Key('gov_qa_approve_${item.id}'),
                    style: ElevatedButton.styleFrom(
                      backgroundColor: PacerTheme.riskLow,
                      foregroundColor: Colors.white,
                      padding: const EdgeInsets.symmetric(
                        horizontal: 14,
                        vertical: 8,
                      ),
                    ),
                    onPressed: busy
                        ? null
                        : () => _handleQueryAccessAction(item, approve: true),
                    icon: busy
                        ? const SizedBox(
                            width: 14,
                            height: 14,
                            child: CircularProgressIndicator(
                              strokeWidth: 2,
                              color: Colors.white,
                            ),
                          )
                        : const Icon(Icons.check, size: 16),
                    label: Text(appTr('approve')),
                  ),
                ],
              ),
            ],
          ],
        ),
      ),
    );
  }

  Widget _buildDataExportCard(
    BuildContext context,
    DataExportApprovalItem item,
    bool isDark,
    Color subtleText,
    Color borderColor,
  ) {
    final cs = Theme.of(context).colorScheme;
    final busy = _submittingApprovalKeys.contains('de_${item.id}');
    final statusColor = _approvalStatusColor(item.status);
    final codeBg = isDark ? const Color(0xFF0F172A) : const Color(0xFFF8FAFC);

    return Card(
      margin: const EdgeInsets.only(bottom: 12),
      elevation: 0,
      shape: RoundedRectangleBorder(
        borderRadius: BorderRadius.circular(14),
        side: BorderSide(
          color: item.isPending
              ? PacerTheme.riskMedium.withValues(alpha: 0.55)
              : borderColor,
          width: item.isPending ? 1.3 : 1,
        ),
      ),
      child: Padding(
        padding: const EdgeInsets.all(14),
        child: Column(
          crossAxisAlignment: CrossAxisAlignment.start,
          children: [
            Row(
              children: [
                _buildTagChip(
                  '#EXP-${item.id}',
                  PacerTheme.riskMedium,
                  monospace: true,
                ),
                const SizedBox(width: 6),
                _buildTagChip(item.statusLabel, statusColor),
                const Spacer(),
                _buildTagChip(
                  item.isEncryptedArchive ? '加密压缩包' : item.format,
                  item.isEncryptedArchive
                      ? PacerTheme.primaryBlue
                      : PacerTheme.accentCyan,
                ),
                const SizedBox(width: 6),
                Text(
                  '≤ ${item.maxRows} 行',
                  style: TextStyle(
                    fontSize: 11.5,
                    fontWeight: FontWeight.w600,
                    color: subtleText,
                  ),
                ),
              ],
            ),
            const SizedBox(height: 10),
            Row(
              children: [
                Icon(Icons.storage_outlined, size: 15, color: subtleText),
                const SizedBox(width: 6),
                Expanded(
                  child: Text(
                    '${item.instanceName} / ${item.dbName}',
                    style: TextStyle(
                      fontSize: 13.5,
                      fontWeight: FontWeight.bold,
                      color: cs.onSurface,
                    ),
                    overflow: TextOverflow.ellipsis,
                  ),
                ),
              ],
            ),
            if (item.sqlText.trim().isNotEmpty) ...[
              const SizedBox(height: 8),
              Container(
                width: double.infinity,
                padding: const EdgeInsets.all(10),
                decoration: BoxDecoration(
                  color: codeBg,
                  borderRadius: BorderRadius.circular(8),
                  border: Border.all(color: borderColor),
                ),
                child: Text(
                  item.sqlText.trim(),
                  maxLines: 4,
                  overflow: TextOverflow.ellipsis,
                  style: TextStyle(
                    fontFamily: 'monospace',
                    fontSize: 11.5,
                    color: cs.onSurface,
                    height: 1.4,
                  ),
                ),
              ),
            ],
            if (item.reason.trim().isNotEmpty) ...[
              const SizedBox(height: 8),
              Text(
                '导出用途：${item.reason}',
                style: TextStyle(
                  fontSize: 12,
                  color: cs.onSurface.withValues(alpha: 0.85),
                ),
              ),
            ],
            const SizedBox(height: 8),
            Wrap(
              spacing: 12,
              runSpacing: 4,
              children: [
                Text(
                  '申请人：${item.displayApplicant}',
                  style: TextStyle(fontSize: 11.5, color: subtleText),
                ),
                if (item.createdAt != null)
                  Text(
                    '提交：${formatCompactTimestamp(item.createdAt)}',
                    style: TextStyle(fontSize: 11.5, color: subtleText),
                  ),
              ],
            ),
            if (!item.isPending &&
                (item.approveComment?.isNotEmpty == true ||
                    item.displayApprover.isNotEmpty)) ...[
              const SizedBox(height: 8),
              Container(
                width: double.infinity,
                padding:
                    const EdgeInsets.symmetric(horizontal: 10, vertical: 7),
                decoration: BoxDecoration(
                  color: statusColor.withValues(alpha: isDark ? 0.16 : 0.08),
                  borderRadius: BorderRadius.circular(8),
                ),
                child: Text(
                  '${item.displayApprover.isNotEmpty ? "${item.displayApprover} · " : ""}${item.approveComment ?? item.statusLabel}',
                  style: TextStyle(fontSize: 11.5, color: statusColor),
                ),
              ),
            ],
            if (item.isPending) ...[
              const SizedBox(height: 12),
              Row(
                mainAxisAlignment: MainAxisAlignment.end,
                children: [
                  OutlinedButton.icon(
                    key: Key('gov_de_reject_${item.id}'),
                    style: OutlinedButton.styleFrom(
                      foregroundColor: PacerTheme.riskHigh,
                      side: const BorderSide(color: PacerTheme.riskHigh),
                      padding: const EdgeInsets.symmetric(
                        horizontal: 12,
                        vertical: 8,
                      ),
                    ),
                    onPressed: busy
                        ? null
                        : () => _handleDataExportAction(item, approve: false),
                    icon: const Icon(Icons.close, size: 16),
                    label: Text(appTr('reject')),
                  ),
                  const SizedBox(width: 10),
                  ElevatedButton.icon(
                    key: Key('gov_de_approve_${item.id}'),
                    style: ElevatedButton.styleFrom(
                      backgroundColor: PacerTheme.riskLow,
                      foregroundColor: Colors.white,
                      padding: const EdgeInsets.symmetric(
                        horizontal: 14,
                        vertical: 8,
                      ),
                    ),
                    onPressed: busy
                        ? null
                        : () => _handleDataExportAction(item, approve: true),
                    icon: busy
                        ? const SizedBox(
                            width: 14,
                            height: 14,
                            child: CircularProgressIndicator(
                              strokeWidth: 2,
                              color: Colors.white,
                            ),
                          )
                        : const Icon(Icons.check, size: 16),
                    label: Text(appTr('approve')),
                  ),
                ],
              ),
            ],
          ],
        ),
      ),
    );
  }

  // =========================================================================
  // Tab 2: 受控脱敏应急点查
  // =========================================================================

  Widget _buildEmergencyLookupTab(
    BuildContext context,
    bool isDark,
    Color subtleText,
    Color borderColor,
  ) {
    final cs = Theme.of(context).colorScheme;
    final codeBg = isDark ? const Color(0xFF0F172A) : const Color(0xFFF8FAFC);

    return ListView(
      padding: const EdgeInsets.all(16),
      children: [
        // 合规安全防护声明条
        Container(
          padding: const EdgeInsets.all(12),
          decoration: BoxDecoration(
            color: PacerTheme.primaryBlue.withValues(alpha: isDark ? 0.16 : 0.07),
            borderRadius: BorderRadius.circular(12),
            border: Border.all(
              color: PacerTheme.primaryBlue.withValues(alpha: 0.3),
            ),
          ),
          child: Row(
            crossAxisAlignment: CrossAxisAlignment.start,
            children: [
              const Icon(
                Icons.shield_outlined,
                color: PacerTheme.primaryBlue,
                size: 18,
              ),
              const SizedBox(width: 8),
              Expanded(
                child: Text(
                  '仅允许单条只读 SELECT · 强制 LIMIT ≤ 20 · 全程经服务端动态脱敏、行配额限制与审计留痕',
                  style: TextStyle(
                    fontSize: 12,
                    color: cs.onSurface,
                    height: 1.4,
                  ),
                ),
              ),
            ],
          ),
        ),
        const SizedBox(height: 14),

        // 目标实例选择
        _buildInstanceDropdown(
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
        const SizedBox(height: 12),

        // 检索模式切换
        Row(
          children: [
            ChoiceChip(
              key: const Key('gov_lookup_mode_structured'),
              label: const Text('主键 / 索引等值点查'),
              selected: _structuredMode,
              onSelected: (_) => setState(() {
                _structuredMode = true;
                _lookupError = null;
              }),
            ),
            const SizedBox(width: 8),
            ChoiceChip(
              key: const Key('gov_lookup_mode_sql'),
              label: const Text('受控只读 SQL'),
              selected: !_structuredMode,
              onSelected: (_) => setState(() {
                _structuredMode = false;
                _lookupError = null;
                if (_rawSqlCtrl.text.trim().isEmpty &&
                    _tableCtrl.text.trim().isNotEmpty &&
                    _keyValCtrl.text.trim().isNotEmpty) {
                  _rawSqlCtrl.text = _previewStructuredSql();
                }
              }),
            ),
          ],
        ),
        const SizedBox(height: 12),

        // 数据库名称 + 快捷候选
        TextField(
          key: const Key('gov_lookup_db_field'),
          controller: _dbCtrl,
          decoration: const InputDecoration(
            labelText: '目标数据库名 (dbName)',
            hintText: '如 shop_db',
            prefixIcon: Icon(Icons.dataset_outlined, size: 18),
            isDense: true,
          ),
          onSubmitted: (val) {
            if (_selectedInstanceId != null && val.trim().isNotEmpty) {
              _loadTablesForDatabase(_selectedInstanceId!, val.trim());
            }
          },
        ),
        if (_databases.isNotEmpty) ...[
          const SizedBox(height: 8),
          SizedBox(
            height: 32,
            child: ListView.separated(
              scrollDirection: Axis.horizontal,
              itemCount: _databases.length.clamp(0, 12),
              separatorBuilder: (_, __) => const SizedBox(width: 6),
              itemBuilder: (_, idx) {
                final db = _databases[idx];
                return ActionChip(
                  label: Text(db, style: const TextStyle(fontSize: 11.5)),
                  visualDensity: VisualDensity.compact,
                  onPressed: () {
                    setState(() => _dbCtrl.text = db);
                    if (_selectedInstanceId != null) {
                      _loadTablesForDatabase(_selectedInstanceId!, db);
                    }
                  },
                );
              },
            ),
          ),
        ],
        const SizedBox(height: 12),

        if (_structuredMode) ...[
          TextField(
            key: const Key('gov_lookup_table_field'),
            controller: _tableCtrl,
            onChanged: (_) => setState(() {}),
            decoration: const InputDecoration(
              labelText: '数据表名 (table)',
              hintText: '如 orders / user_profile',
              prefixIcon: Icon(Icons.table_chart_outlined, size: 18),
              isDense: true,
            ),
          ),
          if (_tables.isNotEmpty) ...[
            const SizedBox(height: 8),
            SizedBox(
              height: 32,
              child: ListView.separated(
                scrollDirection: Axis.horizontal,
                itemCount: _tables.length.clamp(0, 12),
                separatorBuilder: (_, __) => const SizedBox(width: 6),
                itemBuilder: (_, idx) {
                  final tbl = _tables[idx];
                  return ActionChip(
                    label: Text(tbl, style: const TextStyle(fontSize: 11.5)),
                    visualDensity: VisualDensity.compact,
                    onPressed: () => setState(() => _tableCtrl.text = tbl),
                  );
                },
              ),
            ),
          ],
          const SizedBox(height: 12),
          Row(
            children: [
              Expanded(
                flex: 4,
                child: TextField(
                  key: const Key('gov_lookup_key_col_field'),
                  controller: _keyColCtrl,
                  onChanged: (_) => setState(() {}),
                  decoration: const InputDecoration(
                    labelText: '主键 / 索引列',
                    hintText: 'id / order_no',
                    isDense: true,
                  ),
                ),
              ),
              const SizedBox(width: 10),
              Expanded(
                flex: 6,
                child: TextField(
                  key: const Key('gov_lookup_key_val_field'),
                  controller: _keyValCtrl,
                  onChanged: (_) => setState(() {}),
                  decoration: const InputDecoration(
                    labelText: '等值条件 (=)',
                    hintText: '输入精确主键值或单号',
                    isDense: true,
                  ),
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
              _previewStructuredSql(),
              style: TextStyle(
                fontFamily: 'monospace',
                fontSize: 11.5,
                color: cs.onSurface.withValues(alpha: 0.85),
              ),
            ),
          ),
        ] else ...[
          TextField(
            key: const Key('gov_lookup_sql_field'),
            controller: _rawSqlCtrl,
            maxLines: 4,
            style: const TextStyle(fontFamily: 'monospace', fontSize: 12.5),
            decoration: const InputDecoration(
              labelText: '单条只读 SELECT 语句（自动收敛 LIMIT ≤ 20）',
              hintText: 'SELECT id, order_no, mobile FROM orders WHERE id = 1001',
              alignLabelWithHint: true,
            ),
          ),
        ],
        const SizedBox(height: 10),

        // 行数上限（硬锁 <= 20）
        Row(
          children: [
            Text(
              '返回行数上限：',
              style: TextStyle(fontSize: 12, color: subtleText),
            ),
            const SizedBox(width: 8),
            for (final n in const [5, 10, 20]) ...[
              ChoiceChip(
                label: Text('LIMIT $n', style: const TextStyle(fontSize: 11.5)),
                selected: _lookupLimit == n,
                visualDensity: VisualDensity.compact,
                onSelected: (_) => setState(() => _lookupLimit = n),
              ),
              const SizedBox(width: 6),
            ],
          ],
        ),
        const SizedBox(height: 12),

        SizedBox(
          width: double.infinity,
          child: ElevatedButton.icon(
            key: const Key('gov_lookup_execute_btn'),
            onPressed: _executingLookup ? null : _handleExecuteEmergencyLookup,
            icon: _executingLookup
                ? const SizedBox(
                    width: 16,
                    height: 16,
                    child: CircularProgressIndicator(
                      strokeWidth: 2,
                      color: Colors.white,
                    ),
                  )
                : const Icon(Icons.search, size: 18),
            label: Text(
              _executingLookup ? '正在安全点查与动态脱敏...' : appTr('govLookupExecute'),
            ),
          ),
        ),

        if (_lookupError != null) ...[
          const SizedBox(height: 12),
          Container(
            key: const Key('gov_lookup_error_banner'),
            padding: const EdgeInsets.all(12),
            decoration: BoxDecoration(
              color: PacerTheme.riskHigh.withValues(alpha: isDark ? 0.18 : 0.08),
              borderRadius: BorderRadius.circular(10),
              border: Border.all(
                color: PacerTheme.riskHigh.withValues(alpha: 0.4),
              ),
            ),
            child: Row(
              crossAxisAlignment: CrossAxisAlignment.start,
              children: [
                const Icon(
                  Icons.gpp_bad_outlined,
                  color: PacerTheme.riskHigh,
                  size: 18,
                ),
                const SizedBox(width: 8),
                Expanded(
                  child: Text(
                    _lookupError!,
                    style: const TextStyle(
                      fontSize: 12.5,
                      color: PacerTheme.riskHigh,
                    ),
                  ),
                ),
              ],
            ),
          ),
        ],

        if (_lookupResult != null) ...[
          const SizedBox(height: 16),
          _buildLookupResultStream(
            context,
            _lookupResult!,
            isDark,
            subtleText,
            borderColor,
          ),
        ],
      ],
    );
  }

  Widget _buildLookupResultStream(
    BuildContext context,
    EmergencyLookupResult result,
    bool isDark,
    Color subtleText,
    Color borderColor,
  ) {
    final cs = Theme.of(context).colorScheme;
    final cols = result.effectiveColumns;

    return Column(
      crossAxisAlignment: CrossAxisAlignment.start,
      children: [
        // 结果概览 + 脱敏列汇总徽标
        Container(
          width: double.infinity,
          padding: const EdgeInsets.all(12),
          decoration: BoxDecoration(
            color: cs.surface,
            borderRadius: BorderRadius.circular(12),
            border: Border.all(color: borderColor),
          ),
          child: Column(
            crossAxisAlignment: CrossAxisAlignment.start,
            children: [
              Wrap(
                spacing: 8,
                runSpacing: 6,
                crossAxisAlignment: WrapCrossAlignment.center,
                children: [
                  _buildTagChip(
                    '命中 ${result.rows.length} 行',
                    PacerTheme.primaryBlue,
                  ),
                  _buildTagChip(
                    '${result.durationMs} ms',
                    PacerTheme.accentCyan,
                  ),
                  _buildTagChip(
                    result.routeNode.toUpperCase() == 'SLAVE'
                        ? '只读从库路由'
                        : result.routeNode,
                    PacerTheme.riskLow,
                  ),
                  if (result.maskedColumnCount > 0)
                    _buildTagChip(
                      '${appTr('govMaskedBadge')} ${result.maskedColumnCount} 列',
                      PacerTheme.riskMedium,
                    ),
                ],
              ),
              if (result.maskedColumnCount > 0) ...[
                const SizedBox(height: 8),
                Wrap(
                  spacing: 6,
                  runSpacing: 6,
                  children: result.maskedColumns.entries
                      .map(
                        (e) => Container(
                          padding: const EdgeInsets.symmetric(
                            horizontal: 7,
                            vertical: 3,
                          ),
                          decoration: BoxDecoration(
                            color: PacerTheme.riskMedium
                                .withValues(alpha: isDark ? 0.2 : 0.1),
                            borderRadius: BorderRadius.circular(6),
                            border: Border.all(
                              color: PacerTheme.riskMedium.withValues(alpha: 0.35),
                            ),
                          ),
                          child: Row(
                            mainAxisSize: MainAxisSize.min,
                            children: [
                              const Icon(
                                Icons.verified_user_outlined,
                                size: 12,
                                color: PacerTheme.riskMedium,
                              ),
                              const SizedBox(width: 4),
                              Text(
                                '${e.key} · ${e.value}',
                                style: const TextStyle(
                                  fontSize: 11,
                                  fontWeight: FontWeight.w600,
                                  color: PacerTheme.riskMedium,
                                ),
                              ),
                            ],
                          ),
                        ),
                      )
                      .toList(),
                ),
              ],
            ],
          ),
        ),
        const SizedBox(height: 12),

        if (result.rows.isEmpty)
          _buildEmptyBox(
            icon: Icons.search_off_outlined,
            title: '未查询到匹配记录',
            subtitle: '请确认主键值或索引条件是否正确',
            borderColor: borderColor,
            subtleText: subtleText,
          )
        else
          ...List.generate(result.rows.length, (idx) {
            final row = result.rows[idx];
            return Card(
              key: Key('gov_lookup_row_card_$idx'),
              margin: const EdgeInsets.only(bottom: 10),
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
                        _buildTagChip(
                          '记录 #${idx + 1}',
                          cs.primary,
                          monospace: true,
                        ),
                        const Spacer(),
                        Text(
                          '${cols.length} 字段',
                          style: TextStyle(fontSize: 11, color: subtleText),
                        ),
                      ],
                    ),
                    const SizedBox(height: 10),
                    ...cols.map((col) {
                      final isMasked = result.isColumnMasked(col);
                      final ruleName = result.maskRuleOf(col);
                      final rawVal = row[col];
                      final displayVal =
                          rawVal == null ? 'NULL' : rawVal.toString();

                      return Container(
                        margin: const EdgeInsets.only(bottom: 6),
                        padding: const EdgeInsets.symmetric(
                          horizontal: 10,
                          vertical: 7,
                        ),
                        decoration: BoxDecoration(
                          color: isMasked
                              ? PacerTheme.riskMedium
                                  .withValues(alpha: isDark ? 0.14 : 0.07)
                              : (isDark
                                  ? const Color(0xFF0F172A)
                                  : const Color(0xFFF8FAFC)),
                          borderRadius: BorderRadius.circular(8),
                          border: Border.all(
                            color: isMasked
                                ? PacerTheme.riskMedium.withValues(alpha: 0.35)
                                : borderColor.withValues(alpha: 0.7),
                          ),
                        ),
                        child: Row(
                          crossAxisAlignment: CrossAxisAlignment.start,
                          children: [
                            Expanded(
                              flex: 4,
                              child: Wrap(
                                spacing: 5,
                                runSpacing: 4,
                                crossAxisAlignment: WrapCrossAlignment.center,
                                children: [
                                  Text(
                                    col,
                                    style: TextStyle(
                                      fontFamily: 'monospace',
                                      fontSize: 11.5,
                                      fontWeight: FontWeight.w600,
                                      color: subtleText,
                                    ),
                                  ),
                                  if (isMasked)
                                    Container(
                                      key: Key('gov_masked_badge_${idx}_$col'),
                                      padding: const EdgeInsets.symmetric(
                                        horizontal: 5,
                                        vertical: 1.5,
                                      ),
                                      decoration: BoxDecoration(
                                        color: PacerTheme.riskMedium
                                            .withValues(alpha: 0.16),
                                        borderRadius: BorderRadius.circular(4),
                                      ),
                                      child: Text(
                                        ruleName != null && ruleName != '动态脱敏'
                                            ? '${appTr('govMaskedBadge')}·$ruleName'
                                            : appTr('govMaskedBadge'),
                                        style: const TextStyle(
                                          fontSize: 9.5,
                                          fontWeight: FontWeight.bold,
                                          color: PacerTheme.riskMedium,
                                        ),
                                      ),
                                    ),
                                ],
                              ),
                            ),
                            const SizedBox(width: 8),
                            Expanded(
                              flex: 5,
                              child: SelectableText(
                                displayVal,
                                textAlign: TextAlign.end,
                                style: TextStyle(
                                  fontFamily: 'monospace',
                                  fontSize: 12,
                                  fontWeight: isMasked
                                      ? FontWeight.w600
                                      : FontWeight.normal,
                                  color: rawVal == null
                                      ? subtleText
                                      : (isMasked
                                          ? PacerTheme.riskMedium
                                          : cs.onSurface),
                                ),
                              ),
                            ),
                          ],
                        ),
                      );
                    }),
                  ],
                ),
              ),
            );
          }),
      ],
    );
  }

  // =========================================================================
  // Tab 3: 巡检与漂移告警
  // =========================================================================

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
      onRefresh: _loadInspectionAndDrift,
      child: ListView(
        physics: const AlwaysScrollableScrollPhysics(),
        padding: const EdgeInsets.all(16),
        children: [
          // 实时巡检触发区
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
                    onSelected: (newId) =>
                        setState(() => _selectedInstanceId = newId),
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

          // 核心态势汇总条
          Row(
            children: [
              _buildMetricPill(
                '计划外高危漂移',
                '$_unauthorizedDriftCount',
                _unauthorizedDriftCount > 0
                    ? PacerTheme.riskHigh
                    : PacerTheme.riskLow,
                isDark,
              ),
              const SizedBox(width: 8),
              _buildMetricPill(
                '工单合规变更',
                '$authorizedCount',
                PacerTheme.accentCyan,
                isDark,
              ),
              const SizedBox(width: 8),
              _buildMetricPill(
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
            _buildErrorBox(
              _healthError!,
              onRetry: _loadInspectionAndDrift,
              isDark: isDark,
            )
          else ...[
            // Section A: OUT_OF_BAND_UNAUTHORIZED 计划外漂移高危告警
            Row(
              children: [
                Expanded(
                  child: _buildSectionHeader(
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
              _buildEmptyBox(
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
                (item) => _buildDriftAlertCard(
                  context,
                  item,
                  isDark,
                  subtleText,
                  borderColor,
                ),
              ),
            const SizedBox(height: 16),

            // Section B: 纳管实例健康评分报告
            _buildSectionHeader(
              icon: Icons.monitor_heart_outlined,
              title: appTr('govInspectionReports'),
              count: _inspectionReports.length,
              color: PacerTheme.primaryBlue,
            ),
            const SizedBox(height: 8),
            if (_inspectionReports.isEmpty)
              _buildEmptyBox(
                icon: Icons.assessment_outlined,
                title: '暂无实例健康巡检报告',
                subtitle: '选择上方纳管实例并点击「触发实时巡检」生成健康评分',
                borderColor: borderColor,
                subtleText: subtleText,
              )
            else
              ..._inspectionReports.map(
                (report) => _buildInspectionReportCard(
                  context,
                  report,
                  isDark,
                  subtleText,
                  borderColor,
                ),
              ),
            const SizedBox(height: 16),

            // Section C: 数据库内核参数漂移与 CIS/高并发安全基线摘要
            _buildDbParamDriftSection(
              context,
              isDark,
              subtleText,
              borderColor,
            ),
          ],
        ],
      ),
    );
  }

  Widget _buildDbParamDriftSection(
    BuildContext context,
    bool isDark,
    Color subtleText,
    Color borderColor,
  ) {
    final cs = Theme.of(context).colorScheme;
    final totalViolations = _dbParamSnapshots.fold<int>(
      0,
      (sum, item) => sum + item.violationCount,
    );

    return Column(
      key: const Key('gov_param_drift_section'),
      crossAxisAlignment: CrossAxisAlignment.start,
      children: [
        _buildSectionHeader(
          icon: Icons.tune_outlined,
          title: appTr('paramDriftSectionTitle'),
          count: _dbParamSnapshots.length,
          color: totalViolations > 0
              ? PacerTheme.riskMedium
              : PacerTheme.primaryBlue,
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
                Wrap(
                  spacing: 8,
                  runSpacing: 8,
                  children: [
                    ElevatedButton.icon(
                      key: const Key('gov_param_capture_btn'),
                      onPressed:
                          (_selectedInstanceId == null || _capturingDbParam)
                              ? null
                              : _handleCaptureDbParamSnapshot,
                      icon: _capturingDbParam
                          ? const SizedBox(
                              width: 14,
                              height: 14,
                              child: CircularProgressIndicator(
                                strokeWidth: 2,
                                color: Colors.white,
                              ),
                            )
                          : const Icon(Icons.camera_alt_outlined, size: 16),
                      label: Text(
                        appTr('paramDriftCaptureAction'),
                        style: const TextStyle(fontSize: 12),
                      ),
                    ),
                    OutlinedButton.icon(
                      key: const Key('gov_param_compare_btn'),
                      onPressed: (_comparingDbParams ||
                              (_dbParamSnapshots.length < 2 &&
                                  _selectedInstanceId == null))
                          ? null
                          : _handleCompareDbParamSnapshots,
                      icon: _comparingDbParams
                          ? const SizedBox(
                              width: 14,
                              height: 14,
                              child: CircularProgressIndicator(strokeWidth: 2),
                            )
                          : const Icon(Icons.compare_arrows_outlined, size: 16),
                      label: Text(
                        appTr('paramDriftCompareAction'),
                        style: const TextStyle(fontSize: 12),
                      ),
                    ),
                  ],
                ),
                if (_dbParamError != null) ...[
                  const SizedBox(height: 8),
                  Text(
                    _dbParamError!,
                    style: TextStyle(fontSize: 12, color: subtleText),
                  ),
                ],
                if (_loadingDbParams)
                  const Padding(
                    padding: EdgeInsets.symmetric(vertical: 16),
                    child: Center(
                      child: SizedBox(
                        width: 20,
                        height: 20,
                        child: CircularProgressIndicator(strokeWidth: 2),
                      ),
                    ),
                  )
                else if (_dbParamSnapshots.isEmpty) ...[
                  const SizedBox(height: 10),
                  Text(
                    appTr('paramDriftEmpty'),
                    style: TextStyle(fontSize: 12, color: subtleText),
                  ),
                ] else ...[
                  const SizedBox(height: 10),
                  ..._dbParamSnapshots.take(4).map((snap) {
                    final badgeColor = snap.isCompliant
                        ? PacerTheme.riskLow
                        : (snap.highSeverityViolationCount > 0
                            ? PacerTheme.riskHigh
                            : PacerTheme.riskMedium);
                    return Container(
                      key: Key('gov_param_snapshot_${snap.id}'),
                      width: double.infinity,
                      margin: const EdgeInsets.only(bottom: 8),
                      padding: const EdgeInsets.all(10),
                      decoration: BoxDecoration(
                        color: isDark
                            ? const Color(0xFF0F172A)
                            : const Color(0xFFF8FAFC),
                        borderRadius: BorderRadius.circular(10),
                        border: Border.all(
                          color: snap.highSeverityViolationCount > 0
                              ? PacerTheme.riskHigh.withValues(alpha: 0.45)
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
                                  snap.snapshotLabel,
                                  style: TextStyle(
                                    fontSize: 13,
                                    fontWeight: FontWeight.bold,
                                    color: cs.onSurface,
                                  ),
                                  overflow: TextOverflow.ellipsis,
                                ),
                              ),
                              const SizedBox(width: 6),
                              _buildTagChip(
                                snap.isCompliant
                                    ? appTr('paramDriftCompliantBadge')
                                    : appTr(
                                        'paramDriftViolationsBadge',
                                        {'count': snap.violationCount},
                                      ),
                                badgeColor,
                              ),
                            ],
                          ),
                          const SizedBox(height: 4),
                          Wrap(
                            spacing: 6,
                            runSpacing: 4,
                            children: [
                              _buildTagChip(snap.dbType, PacerTheme.primaryBlue),
                              _buildTagChip(
                                '${snap.variableCount} 项内核参数',
                                subtleText,
                              ),
                              if (snap.createdAt != null)
                                _buildTagChip(
                                  formatCompactTimestamp(snap.createdAt),
                                  subtleText,
                                ),
                            ],
                          ),
                          if (snap.violations.isNotEmpty) ...[
                            const SizedBox(height: 6),
                            ...snap.violations.take(3).map(
                              (v) => Padding(
                                padding: const EdgeInsets.only(top: 3),
                                child: Text(
                                  '• ${v.paramName}: ${v.currentValue} (建议 ${v.recommendedValue})',
                                  style: TextStyle(
                                    fontFamily: 'monospace',
                                    fontSize: 11,
                                    color: v.isHighRisk
                                        ? PacerTheme.riskHigh
                                        : PacerTheme.riskMedium,
                                  ),
                                ),
                              ),
                            ),
                          ],
                        ],
                      ),
                    );
                  }),
                ],
                if (_dbParamCompareResult != null) ...[
                  const SizedBox(height: 10),
                  Container(
                    key: const Key('gov_param_compare_result_card'),
                    width: double.infinity,
                    padding: const EdgeInsets.all(10),
                    decoration: BoxDecoration(
                      color: PacerTheme.primaryBlue
                          .withValues(alpha: isDark ? 0.16 : 0.06),
                      borderRadius: BorderRadius.circular(10),
                      border: Border.all(
                        color: PacerTheme.primaryBlue.withValues(alpha: 0.35),
                      ),
                    ),
                    child: Column(
                      crossAxisAlignment: CrossAxisAlignment.start,
                      children: [
                        Text(
                          '参数漂移比对：${_dbParamCompareResult!.leftLabel} ↔ ${_dbParamCompareResult!.rightLabel}',
                          style: TextStyle(
                            fontSize: 12.5,
                            fontWeight: FontWeight.bold,
                            color: cs.onSurface,
                          ),
                        ),
                        const SizedBox(height: 4),
                        Text(
                          '共检出 ${_dbParamCompareResult!.diffCount} 项参数差异（高危/安全敏感 ${_dbParamCompareResult!.highRiskDiffCount} 项）',
                          style: TextStyle(fontSize: 11.5, color: subtleText),
                        ),
                        ..._dbParamCompareResult!.diffs.take(5).map(
                          (d) => Padding(
                            padding: const EdgeInsets.only(top: 4),
                            child: Text(
                              '${d.paramName}: ${d.leftValue} → ${d.rightValue}',
                              style: TextStyle(
                                fontFamily: 'monospace',
                                fontSize: 11,
                                color: d.isHighRisk
                                    ? PacerTheme.riskHigh
                                    : cs.onSurface,
                              ),
                            ),
                          ),
                        ),
                      ],
                    ),
                  ),
                ],
              ],
            ),
          ),
        ),
      ],
    );
  }

  Widget _buildDriftAlertCard(
    BuildContext context,
    MobileDriftAlertItem item,
    bool isDark,
    Color subtleText,
    Color borderColor,
  ) {
    final cs = Theme.of(context).colorScheme;
    final isUnauthorized = item.isOutOfBandUnauthorized;
    final accent = isUnauthorized
        ? PacerTheme.riskHigh
        : (item.hasDrift ? PacerTheme.accentCyan : PacerTheme.riskLow);
    final codeBg = isDark ? const Color(0xFF0F172A) : const Color(0xFFF8FAFC);

    return Card(
      key: Key('gov_drift_card_${item.id}'),
      margin: const EdgeInsets.only(bottom: 12),
      elevation: 0,
      shape: RoundedRectangleBorder(
        borderRadius: BorderRadius.circular(14),
        side: BorderSide(
          color: isUnauthorized
              ? PacerTheme.riskHigh.withValues(alpha: 0.7)
              : borderColor,
          width: isUnauthorized ? 1.5 : 1,
        ),
      ),
      child: Padding(
        padding: const EdgeInsets.all(14),
        child: Column(
          crossAxisAlignment: CrossAxisAlignment.start,
          children: [
            Wrap(
              spacing: 6,
              runSpacing: 6,
              crossAxisAlignment: WrapCrossAlignment.center,
              children: [
                Container(
                  padding: const EdgeInsets.symmetric(
                    horizontal: 8,
                    vertical: 3,
                  ),
                  decoration: BoxDecoration(
                    color: accent.withValues(alpha: isDark ? 0.22 : 0.12),
                    borderRadius: BorderRadius.circular(6),
                  ),
                  child: Text(
                    isUnauthorized
                        ? appTr('govOutOfBandBadge')
                        : item.originLabel,
                    style: TextStyle(
                      fontSize: 11,
                      fontWeight: FontWeight.bold,
                      color: accent,
                    ),
                  ),
                ),
                if (isUnauthorized)
                  _buildTagChip(
                    MobileDriftAlertItem.originOutOfBandUnauthorized,
                    PacerTheme.riskHigh,
                    monospace: true,
                  ),
                if (item.matchedTicketNo?.isNotEmpty == true)
                  _buildTagChip(
                    '关联工单 ${item.matchedTicketNo}',
                    PacerTheme.accentCyan,
                    monospace: true,
                  ),
              ],
            ),
            const SizedBox(height: 10),
            Row(
              children: [
                Icon(Icons.dns_outlined, size: 15, color: subtleText),
                const SizedBox(width: 6),
                Expanded(
                  child: Text(
                    '${item.instanceName} / ${item.dbName}',
                    style: TextStyle(
                      fontSize: 13.5,
                      fontWeight: FontWeight.bold,
                      color: cs.onSurface,
                    ),
                    overflow: TextOverflow.ellipsis,
                  ),
                ),
              ],
            ),
            if (item.hasDrift) ...[
              const SizedBox(height: 8),
              Wrap(
                spacing: 8,
                runSpacing: 4,
                children: [
                  _buildTagChip('缺失表 ${item.addedTables}', PacerTheme.riskMedium),
                  _buildTagChip('未登记新增 ${item.removedTables}', PacerTheme.riskHigh),
                  _buildTagChip('结构变更 ${item.modifiedTables}', PacerTheme.primaryBlue),
                ],
              ),
            ],
            if (item.diffSummary.trim().isNotEmpty) ...[
              const SizedBox(height: 8),
              Text(
                item.diffSummary.trim(),
                maxLines: 4,
                overflow: TextOverflow.ellipsis,
                style: TextStyle(
                  fontSize: 12,
                  color: cs.onSurface.withValues(alpha: 0.88),
                  height: 1.4,
                ),
              ),
            ],
            if (item.diffDdl.trim().isNotEmpty) ...[
              const SizedBox(height: 8),
              Container(
                width: double.infinity,
                padding: const EdgeInsets.all(10),
                decoration: BoxDecoration(
                  color: codeBg,
                  borderRadius: BorderRadius.circular(8),
                  border: Border.all(color: borderColor),
                ),
                child: Column(
                  crossAxisAlignment: CrossAxisAlignment.start,
                  children: [
                    Row(
                      children: [
                        Text(
                          '基线修复参考 DDL',
                          style: TextStyle(
                            fontSize: 11,
                            fontWeight: FontWeight.w600,
                            color: subtleText,
                          ),
                        ),
                        const Spacer(),
                        TextButton.icon(
                          style: TextButton.styleFrom(
                            padding: const EdgeInsets.symmetric(horizontal: 6),
                            minimumSize: const Size(0, 26),
                            tapTargetSize: MaterialTapTargetSize.shrinkWrap,
                          ),
                          onPressed: () =>
                              _copyText(item.diffDdl, '已复制结构修复 DDL'),
                          icon: const Icon(Icons.copy_outlined, size: 13),
                          label: const Text('复制 DDL', style: TextStyle(fontSize: 11)),
                        ),
                      ],
                    ),
                    const SizedBox(height: 4),
                    Text(
                      item.diffDdl.trim(),
                      maxLines: 3,
                      overflow: TextOverflow.ellipsis,
                      style: TextStyle(
                        fontFamily: 'monospace',
                        fontSize: 11.5,
                        color: cs.onSurface,
                      ),
                    ),
                  ],
                ),
              ),
            ],
            const SizedBox(height: 8),
            Row(
              children: [
                if (item.checkedBy.isNotEmpty)
                  Text(
                    '巡检来源：${item.checkedBy}',
                    style: TextStyle(fontSize: 11, color: subtleText),
                  ),
                const Spacer(),
                if (item.checkedAt != null)
                  Text(
                    formatCompactTimestamp(item.checkedAt),
                    style: TextStyle(fontSize: 11, color: subtleText),
                  ),
              ],
            ),
          ],
        ),
      ),
    );
  }

  Widget _buildInspectionReportCard(
    BuildContext context,
    MobileInspectionReportItem report,
    bool isDark,
    Color subtleText,
    Color borderColor,
  ) {
    final cs = Theme.of(context).colorScheme;
    final scoreColor = report.isHealthy
        ? PacerTheme.riskLow
        : (report.isWarning ? PacerTheme.riskMedium : PacerTheme.riskHigh);

    return Card(
      key: Key('gov_insp_report_card_${report.reportCode}'),
      margin: const EdgeInsets.only(bottom: 12),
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
                Container(
                  width: 52,
                  height: 52,
                  decoration: BoxDecoration(
                    shape: BoxShape.circle,
                    color: scoreColor.withValues(alpha: isDark ? 0.2 : 0.12),
                    border: Border.all(
                      color: scoreColor.withValues(alpha: 0.6),
                      width: 2,
                    ),
                  ),
                  alignment: Alignment.center,
                  child: Column(
                    mainAxisSize: MainAxisSize.min,
                    children: [
                      Text(
                        '${report.healthScore}',
                        style: TextStyle(
                          fontSize: 17,
                          fontWeight: FontWeight.bold,
                          color: scoreColor,
                          height: 1.0,
                        ),
                      ),
                      Text(
                        report.gradeLabel,
                        style: TextStyle(
                          fontSize: 9.5,
                          fontWeight: FontWeight.w600,
                          color: scoreColor,
                        ),
                      ),
                    ],
                  ),
                ),
                const SizedBox(width: 12),
                Expanded(
                  child: Column(
                    crossAxisAlignment: CrossAxisAlignment.start,
                    children: [
                      Text(
                        report.instanceName,
                        style: TextStyle(
                          fontSize: 14,
                          fontWeight: FontWeight.bold,
                          color: cs.onSurface,
                        ),
                        overflow: TextOverflow.ellipsis,
                      ),
                      const SizedBox(height: 3),
                      Wrap(
                        spacing: 8,
                        runSpacing: 4,
                        children: [
                          Text(
                            report.reportCode,
                            style: TextStyle(
                              fontFamily: 'monospace',
                              fontSize: 11,
                              color: subtleText,
                            ),
                          ),
                          if (report.createdAt != null)
                            Text(
                              formatCompactTimestamp(report.createdAt),
                              style: TextStyle(fontSize: 11, color: subtleText),
                            ),
                        ],
                      ),
                    ],
                  ),
                ),
              ],
            ),
            const SizedBox(height: 10),
            Text(
              report.summaryText,
              style: TextStyle(
                fontSize: 12.5,
                color: cs.onSurface.withValues(alpha: 0.88),
                height: 1.4,
              ),
            ),
            if (report.findings.isNotEmpty) ...[
              const SizedBox(height: 10),
              ...report.findings.take(5).map((f) {
                final fColor = f.isHigh
                    ? PacerTheme.riskHigh
                    : (f.isMedium ? PacerTheme.riskMedium : PacerTheme.riskLow);
                return Padding(
                  padding: const EdgeInsets.only(bottom: 6),
                  child: Row(
                    crossAxisAlignment: CrossAxisAlignment.start,
                    children: [
                      Container(
                        margin: const EdgeInsets.only(top: 2),
                        width: 7,
                        height: 7,
                        decoration: BoxDecoration(
                          shape: BoxShape.circle,
                          color: fColor,
                        ),
                      ),
                      const SizedBox(width: 8),
                      Expanded(
                        child: Text(
                          '${f.title}：${f.detail}',
                          style: TextStyle(
                            fontSize: 12,
                            color: cs.onSurface.withValues(alpha: 0.85),
                          ),
                        ),
                      ),
                    ],
                  ),
                );
              }),
            ],
          ],
        ),
      ),
    );
  }

  // =========================================================================
  // Tab 4: CDC 同步链路延迟告警 · 运营零 SQL 快捷卡片 · AI 排障根因摘要
  // =========================================================================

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
      onRefresh: _loadOpsAndCdc,
      child: ListView(
        physics: const AlwaysScrollableScrollPhysics(),
        padding: const EdgeInsets.all(16),
        children: [
          Row(
            children: [
              _buildMetricPill(
                'CDC 延迟告警',
                '$_cdcAlertCount',
                _cdcAlertCount > 0 ? PacerTheme.riskHigh : PacerTheme.riskLow,
                isDark,
              ),
              const SizedBox(width: 8),
              _buildMetricPill(
                '同步链路数',
                '${_cdcPipelines.length}',
                PacerTheme.primaryBlue,
                isDark,
              ),
              const SizedBox(width: 8),
              _buildMetricPill(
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
              child: _buildErrorBox(
                _opsAndCdcError!,
                onRetry: _loadOpsAndCdc,
                isDark: isDark,
              ),
            )
          else ...[
            // Section 1: CDC 同步链路延迟告警
            Row(
              children: [
                Expanded(
                  child: _buildSectionHeader(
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
              _buildEmptyBox(
                icon: Icons.sync_alt_outlined,
                title: appTr('govCdcEmpty'),
                subtitle: '下拉刷新同步实时 CDC 链路位点与延迟指标',
                borderColor: borderColor,
                subtleText: subtleText,
              )
            else
              ...visiblePipelines.map(
                (pipe) => _buildCdcPipelineCard(
                  context,
                  pipe,
                  isDark,
                  subtleText,
                  borderColor,
                ),
              ),
            const SizedBox(height: 16),

            // Section 2: 运营零 SQL 快捷卡片
            _buildSectionHeader(
              icon: Icons.bolt_outlined,
              title: appTr('govOpsCardsSectionTitle'),
              count: _opsActionCards.length,
              color: PacerTheme.accentCyan,
            ),
            const SizedBox(height: 8),
            if (_opsActionCards.isEmpty)
              _buildEmptyBox(
                icon: Icons.view_carousel_outlined,
                title: appTr('govOpsCardsEmpty'),
                subtitle: '管理员配置参数化运营卡片后，可在此零 SQL 一键填参执行',
                borderColor: borderColor,
                subtleText: subtleText,
              )
            else
              ..._opsActionCards.map(
                (card) => _buildOpsActionCardTile(
                  context,
                  card,
                  isDark,
                  subtleText,
                  borderColor,
                ),
              ),

            if (_lastOpsCardResult != null) ...[
              const SizedBox(height: 8),
              _buildOpsCardResultPanel(
                context,
                _lastOpsCardTitle ?? '快捷卡片结果',
                _lastOpsCardResult!,
                isDark,
                subtleText,
                borderColor,
              ),
            ],
            const SizedBox(height: 16),
          ],

          // Section 3: AI 排障根因摘要
          _buildSectionHeader(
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
            _buildAiRcaSummaryCard(
              context,
              _aiRcaSummary!,
              isDark,
              subtleText,
              borderColor,
            ),
          ],
          const SizedBox(height: 16),

          // Section 4: 锁屏离线推送网关配置
          _buildOfflinePushGatewaySection(
            context,
            isDark,
            subtleText,
            borderColor,
          ),
        ],
      ),
    );
  }

  Widget _buildOfflinePushGatewaySection(
    BuildContext context,
    bool isDark,
    Color subtleText,
    Color borderColor,
  ) {
    final cs = Theme.of(context).colorScheme;
    final eventLabels = const <String, String>{
      'ticket.approval': '工单审批提醒',
      'breakglass.activated': '应急破窗激活',
      'cdc.alert': 'CDC 延迟告警',
      'schema.drift': '结构漂移告警',
    };

    return Column(
      key: const Key('gov_offline_push_section'),
      crossAxisAlignment: CrossAxisAlignment.start,
      children: [
        _buildSectionHeader(
          icon: Icons.notifications_active_outlined,
          title: appTr('offlinePushTitle'),
          count: _pushService.subscriptions.length,
          color: PacerTheme.accentCyan,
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
                Text(
                  appTr('offlinePushSubtitle'),
                  style: TextStyle(fontSize: 12, color: subtleText),
                ),
                const SizedBox(height: 8),
                Wrap(
                  spacing: 6,
                  runSpacing: 6,
                  children: [
                    _buildTagChip(
                      '${appTr('offlinePushDeviceId')}: ${_pushService.deviceId.isNotEmpty ? _pushService.deviceId : '待初始化'}',
                      PacerTheme.primaryBlue,
                      monospace: true,
                    ),
                    _buildTagChip(_pushService.platform, subtleText),
                  ],
                ),
                const SizedBox(height: 10),
                DropdownButtonFormField<String>(
                  key: const Key('gov_push_channel_dropdown'),
                  value: _pushChannel,
                  decoration: InputDecoration(
                    labelText: appTr('offlinePushChannelLabel'),
                    isDense: true,
                  ),
                  items: OfflinePushGatewayService.supportedChannels
                      .map(
                        (ch) => DropdownMenuItem<String>(
                          value: ch,
                          child: Text(ch),
                        ),
                      )
                      .toList(),
                  onChanged: (val) {
                    if (val != null) setState(() => _pushChannel = val);
                  },
                ),
                const SizedBox(height: 10),
                TextField(
                  key: const Key('gov_push_endpoint_field'),
                  controller: _pushEndpointCtrl,
                  decoration: InputDecoration(
                    labelText: appTr('offlinePushEndpointLabel'),
                    hintText: 'https://push.internal.example/v1/notify',
                    isDense: true,
                  ),
                ),
                const SizedBox(height: 10),
                TextField(
                  key: const Key('gov_push_secret_field'),
                  controller: _pushSecretCtrl,
                  obscureText: true,
                  decoration: InputDecoration(
                    labelText: appTr('offlinePushSecretLabel'),
                    isDense: true,
                  ),
                ),
                const SizedBox(height: 10),
                Text(
                  appTr('offlinePushEventsLabel'),
                  style: TextStyle(
                    fontSize: 12,
                    fontWeight: FontWeight.w600,
                    color: cs.onSurface,
                  ),
                ),
                const SizedBox(height: 6),
                Wrap(
                  spacing: 6,
                  runSpacing: 6,
                  children: OfflinePushGatewayService.supportedEventTypes
                      .map((ev) {
                    final selected = _pushSelectedEvents.contains(ev);
                    return FilterChip(
                      key: Key('gov_push_event_$ev'),
                      label: Text(
                        eventLabels[ev] ?? ev,
                        style: const TextStyle(fontSize: 11.5),
                      ),
                      visualDensity: VisualDensity.compact,
                      selected: selected,
                      onSelected: (on) {
                        setState(() {
                          if (on) {
                            _pushSelectedEvents.add(ev);
                          } else {
                            _pushSelectedEvents.remove(ev);
                          }
                        });
                        _pushService.setEventEnabled(ev, on);
                      },
                    );
                  }).toList(),
                ),
                const SizedBox(height: 12),
                Wrap(
                  spacing: 8,
                  runSpacing: 8,
                  children: [
                    ElevatedButton.icon(
                      key: const Key('gov_push_register_btn'),
                      onPressed:
                          _pushRegistering ? null : _handleRegisterOfflinePush,
                      icon: _pushRegistering
                          ? const SizedBox(
                              width: 14,
                              height: 14,
                              child: CircularProgressIndicator(
                                strokeWidth: 2,
                                color: Colors.white,
                              ),
                            )
                          : const Icon(Icons.save_outlined, size: 16),
                      label: Text(
                        appTr('offlinePushRegisterAction'),
                        style: const TextStyle(fontSize: 12),
                      ),
                    ),
                    OutlinedButton.icon(
                      key: const Key('gov_push_test_btn'),
                      onPressed: _pushTesting ? null : _handleSendPushTestWake,
                      icon: _pushTesting
                          ? const SizedBox(
                              width: 14,
                              height: 14,
                              child: CircularProgressIndicator(strokeWidth: 2),
                            )
                          : const Icon(Icons.bolt_outlined, size: 16),
                      label: Text(
                        appTr('offlinePushTestAction'),
                        style: const TextStyle(fontSize: 12),
                      ),
                    ),
                  ],
                ),
                if (_pushStatusMessage != null) ...[
                  const SizedBox(height: 8),
                  Text(
                    _pushStatusMessage!,
                    key: const Key('gov_push_status_text'),
                    style: TextStyle(
                      fontSize: 12,
                      color: _pushStatusIsError
                          ? PacerTheme.riskHigh
                          : PacerTheme.riskLow,
                    ),
                  ),
                ],
              ],
            ),
          ),
        ),
      ],
    );
  }

  Widget _buildCdcPipelineCard(
    BuildContext context,
    MobileCdcPipelineItem pipe,
    bool isDark,
    Color subtleText,
    Color borderColor,
  ) {
    final cs = Theme.of(context).colorScheme;
    final lagColor = pipe.hasAlert
        ? PacerTheme.riskHigh
        : (pipe.isWarningLag ? PacerTheme.riskMedium : PacerTheme.riskLow);

    return Card(
      key: Key('gov_cdc_card_${pipe.id}'),
      margin: const EdgeInsets.only(bottom: 10),
      elevation: 0,
      shape: RoundedRectangleBorder(
        borderRadius: BorderRadius.circular(14),
        side: BorderSide(
          color: pipe.hasAlert
              ? PacerTheme.riskHigh.withValues(alpha: 0.7)
              : borderColor,
          width: pipe.hasAlert ? 1.5 : 1,
        ),
      ),
      child: Padding(
        padding: const EdgeInsets.all(14),
        child: Column(
          crossAxisAlignment: CrossAxisAlignment.start,
          children: [
            Row(
              children: [
                Expanded(
                  child: Text(
                    pipe.pipelineName,
                    style: TextStyle(
                      fontSize: 14,
                      fontWeight: FontWeight.bold,
                      color: cs.onSurface,
                    ),
                    overflow: TextOverflow.ellipsis,
                  ),
                ),
                const SizedBox(width: 8),
                _buildTagChip(pipe.formattedLag, lagColor, monospace: true),
              ],
            ),
            const SizedBox(height: 6),
            Text(
              '${pipe.sourceInstanceName}/${pipe.sourceDbName}  →  ${pipe.targetInstanceName}/${pipe.targetDbName}',
              style: TextStyle(fontSize: 12, color: subtleText),
              overflow: TextOverflow.ellipsis,
            ),
            const SizedBox(height: 8),
            Wrap(
              spacing: 6,
              runSpacing: 6,
              children: [
                _buildTagChip(pipe.statusLabel, lagColor),
                _buildTagChip('已同步 ${pipe.rowsSynced} 行', PacerTheme.primaryBlue),
                _buildTagChip(
                  '校验 ${pipe.checksumStatus}',
                  pipe.isChecksumMismatch
                      ? PacerTheme.riskHigh
                      : PacerTheme.accentCyan,
                ),
                if (pipe.checkpointPos.isNotEmpty)
                  _buildTagChip(
                    pipe.checkpointPos,
                    subtleText,
                    monospace: true,
                  ),
              ],
            ),
            if (pipe.lastError != null && pipe.lastError!.trim().isNotEmpty) ...[
              const SizedBox(height: 8),
              Container(
                width: double.infinity,
                padding: const EdgeInsets.all(8),
                decoration: BoxDecoration(
                  color: PacerTheme.riskHigh.withValues(alpha: isDark ? 0.2 : 0.08),
                  borderRadius: BorderRadius.circular(8),
                ),
                child: Text(
                  pipe.lastError!.trim(),
                  style: const TextStyle(
                    fontSize: 11.5,
                    color: PacerTheme.riskHigh,
                  ),
                ),
              ),
            ],
          ],
        ),
      ),
    );
  }

  Widget _buildOpsActionCardTile(
    BuildContext context,
    MobileOpsActionCard card,
    bool isDark,
    Color subtleText,
    Color borderColor,
  ) {
    final cs = Theme.of(context).colorScheme;
    final kindColor =
        card.isApprovedPatch ? PacerTheme.riskMedium : PacerTheme.accentCyan;

    return Card(
      key: Key('gov_ops_card_${card.id}'),
      margin: const EdgeInsets.only(bottom: 10),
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
                Expanded(
                  child: Text(
                    card.title,
                    style: TextStyle(
                      fontSize: 14,
                      fontWeight: FontWeight.bold,
                      color: cs.onSurface,
                    ),
                  ),
                ),
                _buildTagChip(card.actionKindLabel, kindColor),
              ],
            ),
            const SizedBox(height: 4),
            Wrap(
              spacing: 6,
              runSpacing: 4,
              children: [
                _buildTagChip(card.cardCode, PacerTheme.primaryBlue, monospace: true),
                _buildTagChip(card.dbName, subtleText, monospace: true),
                _buildTagChip('${card.formFields.length} 个参数', subtleText),
                _buildTagChip('已执行 ${card.runCount} 次', PacerTheme.riskLow),
              ],
            ),
            if (card.description.trim().isNotEmpty) ...[
              const SizedBox(height: 6),
              Text(
                card.description.trim(),
                style: TextStyle(fontSize: 12, color: subtleText, height: 1.35),
              ),
            ],
            const SizedBox(height: 10),
            Align(
              alignment: Alignment.centerRight,
              child: ElevatedButton.icon(
                key: Key('gov_ops_card_run_${card.id}'),
                style: ElevatedButton.styleFrom(
                  padding: const EdgeInsets.symmetric(horizontal: 14, vertical: 8),
                ),
                onPressed: () => _handleRunOpsActionCard(card),
                icon: const Icon(Icons.play_arrow_rounded, size: 17),
                label: Text(
                  appTr('govOpsCardsRun'),
                  style: const TextStyle(fontSize: 12),
                ),
              ),
            ),
          ],
        ),
      ),
    );
  }

  Widget _buildOpsCardResultPanel(
    BuildContext context,
    String title,
    OpsActionExecutionResult result,
    bool isDark,
    Color subtleText,
    Color borderColor,
  ) {
    final cs = Theme.of(context).colorScheme;
    return Card(
      key: const Key('gov_ops_card_result_panel'),
      elevation: 0,
      shape: RoundedRectangleBorder(
        borderRadius: BorderRadius.circular(14),
        side: BorderSide(color: PacerTheme.riskLow.withValues(alpha: 0.55)),
      ),
      child: Padding(
        padding: const EdgeInsets.all(14),
        child: Column(
          crossAxisAlignment: CrossAxisAlignment.start,
          children: [
            Row(
              children: [
                const Icon(
                  Icons.check_circle_outline,
                  size: 18,
                  color: PacerTheme.riskLow,
                ),
                const SizedBox(width: 6),
                Expanded(
                  child: Text(
                    '执行结果 · $title',
                    style: TextStyle(
                      fontSize: 13.5,
                      fontWeight: FontWeight.bold,
                      color: cs.onSurface,
                    ),
                  ),
                ),
                if (result.durationMs > 0)
                  Text(
                    '${result.durationMs} ms',
                    style: TextStyle(fontSize: 11, color: subtleText),
                  ),
              ],
            ),
            if (result.createdApprovalTicket) ...[
              const SizedBox(height: 8),
              _buildTagChip(
                '审批工单：${result.ticketNo ?? '#${result.ticketId}'}',
                PacerTheme.primaryBlue,
                monospace: true,
              ),
            ],
            if (result.message.isNotEmpty) ...[
              const SizedBox(height: 6),
              Text(
                result.message,
                style: TextStyle(fontSize: 12, color: cs.onSurface),
              ),
            ],
            if (result.rows.isNotEmpty) ...[
              const SizedBox(height: 8),
              ...result.rows.take(5).map((row) {
                return Container(
                  width: double.infinity,
                  margin: const EdgeInsets.only(bottom: 6),
                  padding: const EdgeInsets.all(8),
                  decoration: BoxDecoration(
                    color: isDark
                        ? const Color(0xFF0F172A)
                        : const Color(0xFFF8FAFC),
                    borderRadius: BorderRadius.circular(8),
                    border: Border.all(color: borderColor),
                  ),
                  child: Column(
                    crossAxisAlignment: CrossAxisAlignment.start,
                    children: row.entries
                        .map(
                          (e) => Text(
                            '${e.key}: ${e.value ?? 'NULL'}',
                            style: TextStyle(
                              fontFamily: 'monospace',
                              fontSize: 11.5,
                              color: cs.onSurface,
                            ),
                          ),
                        )
                        .toList(),
                  ),
                );
              }),
            ],
          ],
        ),
      ),
    );
  }

  Widget _buildAiRcaSummaryCard(
    BuildContext context,
    AiRcaSummary rca,
    bool isDark,
    Color subtleText,
    Color borderColor,
  ) {
    final cs = Theme.of(context).colorScheme;
    final sevColor = rca.isHighSeverity
        ? PacerTheme.riskHigh
        : (rca.severity == 'MEDIUM' ? PacerTheme.riskMedium : PacerTheme.riskLow);
    final codeBg = isDark ? const Color(0xFF0F172A) : const Color(0xFFF8FAFC);

    return Card(
      key: const Key('gov_ai_rca_result_card'),
      elevation: 0,
      shape: RoundedRectangleBorder(
        borderRadius: BorderRadius.circular(14),
        side: BorderSide(color: sevColor.withValues(alpha: 0.55)),
      ),
      child: Padding(
        padding: const EdgeInsets.all(14),
        child: Column(
          crossAxisAlignment: CrossAxisAlignment.start,
          children: [
            Wrap(
              spacing: 6,
              runSpacing: 6,
              children: [
                _buildTagChip('风险等级 ${rca.severity}', sevColor),
                _buildTagChip('置信度 ${rca.confidence}%', PacerTheme.primaryBlue),
              ],
            ),
            const SizedBox(height: 8),
            Text(
              rca.summary,
              style: TextStyle(
                fontSize: 13.5,
                fontWeight: FontWeight.bold,
                color: cs.onSurface,
                height: 1.4,
              ),
            ),
            if (rca.rootCauses.isNotEmpty) ...[
              const SizedBox(height: 12),
              Text(
                appTr('govAiRcaRootCauses'),
                style: TextStyle(
                  fontSize: 12.5,
                  fontWeight: FontWeight.bold,
                  color: cs.onSurface,
                ),
              ),
              const SizedBox(height: 6),
              ...rca.rootCauses.map(
                (cause) => Padding(
                  padding: const EdgeInsets.only(bottom: 4),
                  child: Row(
                    crossAxisAlignment: CrossAxisAlignment.start,
                    children: [
                      Icon(Icons.chevron_right, size: 16, color: sevColor),
                      const SizedBox(width: 4),
                      Expanded(
                        child: Text(
                          cause,
                          style: TextStyle(
                            fontSize: 12,
                            color: cs.onSurface.withValues(alpha: 0.9),
                            height: 1.35,
                          ),
                        ),
                      ),
                    ],
                  ),
                ),
              ),
            ],
            if (rca.evidenceChain.isNotEmpty) ...[
              const SizedBox(height: 12),
              Text(
                appTr('govAiRcaEvidence'),
                style: TextStyle(
                  fontSize: 12.5,
                  fontWeight: FontWeight.bold,
                  color: cs.onSurface,
                ),
              ),
              const SizedBox(height: 6),
              ...rca.evidenceChain.map(
                (ev) => Container(
                  width: double.infinity,
                  margin: const EdgeInsets.only(bottom: 6),
                  padding: const EdgeInsets.all(8),
                  decoration: BoxDecoration(
                    color: codeBg,
                    borderRadius: BorderRadius.circular(8),
                    border: Border.all(color: borderColor),
                  ),
                  child: Column(
                    crossAxisAlignment: CrossAxisAlignment.start,
                    children: [
                      Text(
                        ev.tool.isNotEmpty ? '${ev.title} (${ev.tool})' : ev.title,
                        style: TextStyle(
                          fontSize: 11.5,
                          fontWeight: FontWeight.w600,
                          color: cs.onSurface,
                        ),
                      ),
                      if (ev.detail.isNotEmpty) ...[
                        const SizedBox(height: 2),
                        Text(
                          ev.detail,
                          style: TextStyle(fontSize: 11.5, color: subtleText),
                        ),
                      ],
                    ],
                  ),
                ),
              ),
            ],
            if (rca.recommendedIndexes.isNotEmpty) ...[
              const SizedBox(height: 12),
              Text(
                appTr('govAiRcaIndexes'),
                style: TextStyle(
                  fontSize: 12.5,
                  fontWeight: FontWeight.bold,
                  color: cs.onSurface,
                ),
              ),
              const SizedBox(height: 6),
              ...rca.recommendedIndexes.map(
                (idx) => Container(
                  width: double.infinity,
                  margin: const EdgeInsets.only(bottom: 6),
                  padding: const EdgeInsets.all(8),
                  decoration: BoxDecoration(
                    color: codeBg,
                    borderRadius: BorderRadius.circular(8),
                    border: Border.all(color: borderColor),
                  ),
                  child: Column(
                    crossAxisAlignment: CrossAxisAlignment.start,
                    children: [
                      Row(
                        children: [
                          Expanded(
                            child: Text(
                              idx.ddl,
                              style: TextStyle(
                                fontFamily: 'monospace',
                                fontSize: 11.5,
                                color: cs.onSurface,
                              ),
                            ),
                          ),
                          IconButton(
                            tooltip: appTr('oncallCopyDdl'),
                            icon: const Icon(Icons.copy_outlined, size: 15),
                            onPressed: () =>
                                _copyText(idx.ddl, '已复制 AI 推荐索引 DDL'),
                          ),
                        ],
                      ),
                      if (idx.reason.isNotEmpty)
                        Text(
                          idx.reason,
                          style: TextStyle(fontSize: 11, color: subtleText),
                        ),
                    ],
                  ),
                ),
              ),
            ],
            if (rca.rewrittenSql != null && rca.rewrittenSql!.isNotEmpty) ...[
              const SizedBox(height: 10),
              Container(
                width: double.infinity,
                padding: const EdgeInsets.all(10),
                decoration: BoxDecoration(
                  color: codeBg,
                  borderRadius: BorderRadius.circular(8),
                  border: Border.all(color: borderColor),
                ),
                child: Column(
                  crossAxisAlignment: CrossAxisAlignment.start,
                  children: [
                    Row(
                      children: [
                        Text(
                          '推荐改写 SQL',
                          style: TextStyle(
                            fontSize: 11.5,
                            fontWeight: FontWeight.w600,
                            color: subtleText,
                          ),
                        ),
                        const Spacer(),
                        TextButton.icon(
                          style: TextButton.styleFrom(
                            padding: const EdgeInsets.symmetric(horizontal: 6),
                            minimumSize: const Size(0, 26),
                            tapTargetSize: MaterialTapTargetSize.shrinkWrap,
                          ),
                          onPressed: () =>
                              _copyText(rca.rewrittenSql!, '已复制改写 SQL'),
                          icon: const Icon(Icons.copy_outlined, size: 13),
                          label: const Text('复制', style: TextStyle(fontSize: 11)),
                        ),
                      ],
                    ),
                    const SizedBox(height: 4),
                    Text(
                      rca.rewrittenSql!,
                      style: TextStyle(
                        fontFamily: 'monospace',
                        fontSize: 11.5,
                        color: cs.onSurface,
                      ),
                    ),
                  ],
                ),
              ),
            ],
            if (rca.safetyChecks.isNotEmpty) ...[
              const SizedBox(height: 10),
              Text(
                appTr('govAiRcaSafetyChecks'),
                style: TextStyle(
                  fontSize: 12,
                  fontWeight: FontWeight.bold,
                  color: cs.onSurface,
                ),
              ),
              const SizedBox(height: 4),
              Wrap(
                spacing: 6,
                runSpacing: 6,
                children: rca.safetyChecks
                    .map((chk) => _buildTagChip(chk, PacerTheme.riskLow))
                    .toList(),
              ),
            ],
          ],
        ),
      ),
    );
  }

  // =========================================================================
  // 公共组件
  // =========================================================================

  Widget _buildInstanceDropdown({
    required Key key,
    required Color subtleText,
    required ValueChanged<int> onSelected,
  }) {
    if (_loadingInstances) {
      return const Row(
        children: [
          SizedBox(
            width: 16,
            height: 16,
            child: CircularProgressIndicator(strokeWidth: 2),
          ),
          SizedBox(width: 8),
          Text('正在加载纳管实例列表...', style: TextStyle(fontSize: 12.5)),
        ],
      );
    }
    if (_instances.isEmpty) {
      return Row(
        children: [
          Icon(Icons.dns_outlined, size: 18, color: subtleText),
          const SizedBox(width: 8),
          Expanded(
            child: Text(
              '暂无已授权实例，请刷新同步',
              style: TextStyle(fontSize: 12.5, color: subtleText),
            ),
          ),
          TextButton(onPressed: _loadInstances, child: Text(appTr('refresh'))),
        ],
      );
    }
    return DropdownButtonFormField<int>(
      key: key,
      value: _selectedInstanceId,
      isExpanded: true,
      decoration: InputDecoration(
        labelText: appTr('oncallSelectInstance'),
        prefixIcon: const Icon(Icons.dns_outlined, size: 18),
        isDense: true,
        contentPadding: const EdgeInsets.symmetric(horizontal: 12, vertical: 10),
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
                  style: const TextStyle(fontSize: 13),
                ),
              ),
              const SizedBox(width: 6),
              _buildTagChip(
                inst.env,
                inst.env == 'PROD'
                    ? PacerTheme.riskHigh
                    : PacerTheme.accentCyan,
              ),
            ],
          ),
        );
      }).toList(),
      onChanged: (newId) {
        if (newId != null && newId != _selectedInstanceId) {
          onSelected(newId);
        }
      },
    );
  }

  Widget _buildSectionHeader({
    required IconData icon,
    required String title,
    required int count,
    required Color color,
  }) {
    final cs = Theme.of(context).colorScheme;
    return Row(
      children: [
        Icon(icon, size: 18, color: color),
        const SizedBox(width: 6),
        Expanded(
          child: Text(
            '$title ($count)',
            style: TextStyle(
              fontSize: 13.5,
              fontWeight: FontWeight.bold,
              color: cs.onSurface,
            ),
          ),
        ),
      ],
    );
  }

  Widget _buildTagChip(String text, Color color, {bool monospace = false}) {
    return Container(
      padding: const EdgeInsets.symmetric(horizontal: 7, vertical: 2.5),
      decoration: BoxDecoration(
        color: color.withValues(alpha: 0.13),
        borderRadius: BorderRadius.circular(6),
      ),
      child: Text(
        text,
        style: TextStyle(
          fontFamily: monospace ? 'monospace' : null,
          fontSize: 11,
          fontWeight: FontWeight.w600,
          color: color,
        ),
      ),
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
    required VoidCallback onRetry,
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
          const SizedBox(height: 10),
          OutlinedButton.icon(
            onPressed: onRetry,
            icon: const Icon(Icons.refresh, size: 16),
            label: Text(appTr('retry')),
          ),
        ],
      ),
    );
  }

  Widget _buildEmptyBox({
    required IconData icon,
    required String title,
    required String subtitle,
    required Color borderColor,
    required Color subtleText,
  }) {
    return Container(
      padding: const EdgeInsets.symmetric(vertical: 34, horizontal: 16),
      decoration: BoxDecoration(
        color: Theme.of(context).colorScheme.surface,
        borderRadius: BorderRadius.circular(14),
        border: Border.all(color: borderColor),
      ),
      child: Column(
        children: [
          Icon(icon, size: 38, color: subtleText),
          const SizedBox(height: 8),
          Text(
            title,
            style: TextStyle(
              fontSize: 13.5,
              fontWeight: FontWeight.w600,
              color: Theme.of(context).colorScheme.onSurface,
            ),
          ),
          const SizedBox(height: 4),
          Text(
            subtitle,
            textAlign: TextAlign.center,
            style: TextStyle(fontSize: 11.5, color: subtleText),
          ),
        ],
      ),
    );
  }

  Color _approvalStatusColor(String status) {
    switch (status.trim().toUpperCase()) {
      case 'PENDING':
        return PacerTheme.riskMedium;
      case 'APPROVED':
      case 'COMPLETED':
        return PacerTheme.riskLow;
      case 'REJECTED':
      case 'FAILED':
        return PacerTheme.riskHigh;
      default:
        return PacerTheme.accentCyan;
    }
  }
}

class _ApprovalCommentDialog extends StatefulWidget {
  final String title;
  final String summary;
  final bool approve;
  final String defaultComment;

  const _ApprovalCommentDialog({
    required this.title,
    required this.summary,
    required this.approve,
    required this.defaultComment,
  });

  @override
  State<_ApprovalCommentDialog> createState() => _ApprovalCommentDialogState();
}

class _ApprovalCommentDialogState extends State<_ApprovalCommentDialog> {
  late final TextEditingController _ctrl;
  String? _errorMsg;

  @override
  void initState() {
    super.initState();
    _ctrl = TextEditingController(text: widget.defaultComment);
  }

  @override
  void dispose() {
    _ctrl.dispose();
    super.dispose();
  }

  @override
  Widget build(BuildContext context) {
    final cs = Theme.of(context).colorScheme;
    return AlertDialog(
      shape: RoundedRectangleBorder(
        borderRadius: BorderRadius.circular(16),
      ),
      title: Row(
        children: [
          Icon(
            widget.approve ? Icons.check_circle_outline : Icons.block_outlined,
            color: widget.approve ? PacerTheme.riskLow : PacerTheme.riskHigh,
            size: 20,
          ),
          const SizedBox(width: 8),
          Expanded(
            child: Text(
              widget.title,
              style: const TextStyle(
                fontSize: 15.5,
                fontWeight: FontWeight.bold,
              ),
            ),
          ),
        ],
      ),
      content: SizedBox(
        width: 360,
        child: SingleChildScrollView(
          child: Column(
            mainAxisSize: MainAxisSize.min,
            crossAxisAlignment: CrossAxisAlignment.start,
            children: [
              Text(
                widget.summary,
                style: TextStyle(
                  fontSize: 12.5,
                  color: cs.onSurface.withValues(alpha: 0.78),
                  height: 1.4,
                ),
              ),
              const SizedBox(height: 12),
              TextField(
                key: const Key('gov_approval_comment_field'),
                controller: _ctrl,
                maxLines: 3,
                decoration: InputDecoration(
                  labelText: widget.approve ? '审批意见（可选）' : '驳回原因（必填）',
                  hintText: widget.approve ? '输入审批备注...' : '请说明驳回原因...',
                  errorText: _errorMsg,
                ),
              ),
            ],
          ),
        ),
      ),
      actions: [
        TextButton(
          onPressed: () => Navigator.of(context).pop(),
          child: Text(appTr('cancel')),
        ),
        ElevatedButton(
          key: const Key('gov_approval_confirm_btn'),
          style: ElevatedButton.styleFrom(
            backgroundColor:
                widget.approve ? PacerTheme.riskLow : PacerTheme.riskHigh,
            foregroundColor: Colors.white,
          ),
          onPressed: () {
            final text = _ctrl.text.trim();
            if (!widget.approve && text.isEmpty) {
              setState(() => _errorMsg = '驳回操作必须填写具体原因');
              return;
            }
            Navigator.of(context).pop(text);
          },
          child: Text(widget.approve ? appTr('approve') : appTr('reject')),
        ),
      ],
    );
  }
}

class _OpsActionCardRunDialog extends StatefulWidget {
  final MobileOpsActionCard card;

  const _OpsActionCardRunDialog({required this.card});

  @override
  State<_OpsActionCardRunDialog> createState() => _OpsActionCardRunDialogState();
}

class _OpsActionCardRunDialogState extends State<_OpsActionCardRunDialog> {
  final Map<String, TextEditingController> _controllers = {};
  final Map<String, String> _enumValues = {};
  String? _validationError;

  @override
  void initState() {
    super.initState();
    for (final field in widget.card.formFields) {
      if (field.isEnum) {
        _enumValues[field.name] = field.defaultValue.isNotEmpty &&
                field.options.contains(field.defaultValue)
            ? field.defaultValue
            : field.options.first;
      } else {
        _controllers[field.name] =
            TextEditingController(text: field.defaultValue);
      }
    }
  }

  @override
  void dispose() {
    for (final ctrl in _controllers.values) {
      ctrl.dispose();
    }
    super.dispose();
  }

  void _submit() {
    final params = <String, dynamic>{};
    for (final field in widget.card.formFields) {
      if (field.isEnum) {
        params[field.name] = _enumValues[field.name] ?? '';
        continue;
      }
      final raw = (_controllers[field.name]?.text ?? '').trim();
      if (field.required && raw.isEmpty) {
        setState(() => _validationError = '请填写必填参数：${field.label}');
        return;
      }
      if (raw.isNotEmpty && field.isNumber) {
        final numVal = num.tryParse(raw);
        if (numVal == null) {
          setState(() => _validationError = '参数 ${field.label} 必须为有效数字');
          return;
        }
        params[field.name] = numVal;
      } else {
        params[field.name] = raw;
      }
    }
    Navigator.of(context).pop(params);
  }

  @override
  Widget build(BuildContext context) {
    return AlertDialog(
      shape: RoundedRectangleBorder(borderRadius: BorderRadius.circular(16)),
      title: Text(
        widget.card.title,
        style: const TextStyle(fontSize: 15.5, fontWeight: FontWeight.bold),
      ),
      content: SizedBox(
        width: 360,
        child: SingleChildScrollView(
          child: Column(
            mainAxisSize: MainAxisSize.min,
            crossAxisAlignment: CrossAxisAlignment.start,
            children: [
              if (widget.card.description.isNotEmpty) ...[
                Text(
                  widget.card.description,
                  style: const TextStyle(fontSize: 12, color: Color(0xFF64748B)),
                ),
                const SizedBox(height: 12),
              ],
              ...widget.card.formFields.map((field) {
                if (field.isEnum) {
                  return Padding(
                    padding: const EdgeInsets.only(bottom: 10),
                    child: DropdownButtonFormField<String>(
                      key: Key('gov_ops_param_${field.name}'),
                      value: _enumValues[field.name],
                      decoration: InputDecoration(
                        labelText: field.label,
                        isDense: true,
                      ),
                      items: field.options
                          .map((opt) => DropdownMenuItem(
                                value: opt,
                                child: Text(opt),
                              ))
                          .toList(),
                      onChanged: (v) {
                        if (v != null) {
                          setState(() => _enumValues[field.name] = v);
                        }
                      },
                    ),
                  );
                }
                return Padding(
                  padding: const EdgeInsets.only(bottom: 10),
                  child: TextField(
                    key: Key('gov_ops_param_${field.name}'),
                    controller: _controllers[field.name],
                    keyboardType:
                        field.isNumber ? TextInputType.number : TextInputType.text,
                    decoration: InputDecoration(
                      labelText: field.required ? '${field.label} *' : field.label,
                      hintText: field.placeholder.isNotEmpty
                          ? field.placeholder
                          : '请输入 ${field.label}',
                      isDense: true,
                    ),
                  ),
                );
              }),
              if (_validationError != null)
                Text(
                  _validationError!,
                  style: const TextStyle(fontSize: 12, color: PacerTheme.riskHigh),
                ),
            ],
          ),
        ),
      ),
      actions: [
        TextButton(
          onPressed: () => Navigator.of(context).pop(),
          child: Text(appTr('cancel')),
        ),
        ElevatedButton(
          key: const Key('gov_ops_card_confirm_run_btn'),
          onPressed: _submit,
          child: Text(appTr('govOpsCardsRun')),
        ),
      ],
    );
  }
}
