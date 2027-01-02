import 'dart:convert';
import 'dart:ui' as ui;
import 'package:flutter/material.dart';
import 'package:flutter/services.dart';
import 'package:intl/intl.dart' hide TextDirection;
import 'package:shared_preferences/shared_preferences.dart';

class AppLocaleOption {
  const AppLocaleOption({
    required this.code,
    required this.nativeName,
    this.isRtl = false,
  });

  final String code;
  final String nativeName;
  final bool isRtl;
}

class LocaleController extends ChangeNotifier {
  LocaleController._();

  static final LocaleController instance = LocaleController._();

  static const String _prefKey = 'pacer_locale_v1';

  static const List<AppLocaleOption> supportedLocales = [
    AppLocaleOption(code: 'en', nativeName: 'English'),
    AppLocaleOption(code: 'zh-CN', nativeName: '简体中文'),
    AppLocaleOption(code: 'zh-TW', nativeName: '繁體中文'),
    AppLocaleOption(code: 'de', nativeName: 'Deutsch'),
    AppLocaleOption(code: 'ja', nativeName: '日本語'),
    AppLocaleOption(code: 'hi', nativeName: 'हिन्दी'),
    AppLocaleOption(code: 'fr', nativeName: 'Français'),
    AppLocaleOption(code: 'ru', nativeName: 'Русский'),
    AppLocaleOption(code: 'it', nativeName: 'Italiano'),
    AppLocaleOption(code: 'pt', nativeName: 'Português'),
    AppLocaleOption(code: 'ko', nativeName: '한국어'),
    AppLocaleOption(code: 'es', nativeName: 'Español'),
    AppLocaleOption(code: 'tr', nativeName: 'Türkçe'),
    AppLocaleOption(code: 'id', nativeName: 'Bahasa Indonesia'),
    AppLocaleOption(code: 'nl', nativeName: 'Nederlands'),
    AppLocaleOption(code: 'ar', nativeName: 'العربية', isRtl: true),
    AppLocaleOption(code: 'vi', nativeName: 'Tiếng Việt'),
  ];

  static final Set<String> _supportedCodes =
      supportedLocales.map((e) => e.code).toSet();

  String _preference = 'auto';
  String _localeCode = 'en';
  Map<String, String> _enMessages = const {};
  Map<String, String> _messages = const {};

  String get preference => _preference;
  String get localeCode => _localeCode;
  bool get isFollowingSystem => _preference == 'auto';
  bool get isRtl => _localeCode == 'ar';
  ui.TextDirection get textDirection =>
      isRtl ? ui.TextDirection.rtl : ui.TextDirection.ltr;

  String get currentNativeName => nativeNameOf(_localeCode);

  static String nativeNameOf(String code) {
    final norm = normalizeLocale(code);
    for (final opt in supportedLocales) {
      if (opt.code == norm) return opt.nativeName;
    }
    return 'English';
  }

  static String normalizeLocale(String? raw) {
    if (raw == null || raw.trim().isEmpty) return 'en';
    final cleaned = raw.trim().replaceAll('_', '-');
    if (_supportedCodes.contains(cleaned)) return cleaned;
    final lower = cleaned.toLowerCase();
    if (lower == 'en' || lower.startsWith('en-')) return 'en';
    if (lower == 'zh' ||
        lower == 'zh-cn' ||
        lower == 'zh-sg' ||
        lower.startsWith('zh-hans')) {
      return 'zh-CN';
    }
    if (lower == 'zh-tw' ||
        lower == 'zh-hk' ||
        lower == 'zh-mo' ||
        lower.startsWith('zh-hant')) {
      return 'zh-TW';
    }
    final base = lower.split('-').first;
    if (_supportedCodes.contains(base)) return base;
    return 'en';
  }

  static String detectSystemLocale() {
    try {
      final dispatcher = WidgetsBinding.instance.platformDispatcher;
      final locales = dispatcher.locales;
      for (final loc in locales) {
        final tag = loc.toLanguageTag();
        final norm = normalizeLocale(tag);
        if (norm != 'en' || tag.toLowerCase().startsWith('en')) {
          return norm;
        }
      }
      return normalizeLocale(dispatcher.locale.toLanguageTag());
    } catch (_) {
      return 'en';
    }
  }

  Future<Map<String, String>> _loadBundle(String code) async {
    try {
      final raw = await rootBundle.loadString('assets/i18n/$code.json');
      final decoded = jsonDecode(raw);
      if (decoded is Map<String, dynamic>) {
        return decoded.map((k, v) => MapEntry(k, v?.toString() ?? ''));
      }
    } catch (_) {
      // Fallback handled by caller
    }
    return const {};
  }

  Future<void> init() async {
    String? saved;
    try {
      final sp = await SharedPreferences.getInstance();
      saved = sp.getString(_prefKey);
    } catch (_) {
      saved = null;
    }
    _preference = (saved == null || saved.isEmpty || saved == 'auto')
        ? 'auto'
        : normalizeLocale(saved);
    _localeCode = _preference == 'auto' ? detectSystemLocale() : _preference;
    _enMessages = await _loadBundle('en');
    _messages = _localeCode == 'en'
        ? _enMessages
        : await _loadBundle(_localeCode);
    if (_messages.isEmpty) {
      _messages = _enMessages;
    }
    notifyListeners();
  }

  Future<void> setLocale(String code) async {
    if (code == 'auto') {
      _preference = 'auto';
      _localeCode = detectSystemLocale();
    } else {
      final norm = normalizeLocale(code);
      _preference = norm;
      _localeCode = norm;
    }
    try {
      final sp = await SharedPreferences.getInstance();
      await sp.setString(_prefKey, _preference);
    } catch (_) {
      // ignore storage errors
    }
    if (_enMessages.isEmpty) {
      _enMessages = await _loadBundle('en');
    }
    _messages = _localeCode == 'en'
        ? _enMessages
        : await _loadBundle(_localeCode);
    if (_messages.isEmpty) {
      _messages = _enMessages;
    }
    notifyListeners();
  }

  static const Map<String, String> _builtinFallbackMessages = {
    'navOnCall': '应急运维',
    'oncallTitle': '值班应急运维台',
    'oncallTabSessions': '活跃与阻塞会话',
    'oncallTabSlowSql': 'Top 慢 SQL 与索引建议',
    'oncallSelectInstance': '选择目标实例',
    'oncallKillWithMfa': 'MFA 核验并强杀',
    'oncallDiagnoseIndex': '智能索引诊断',
    'oncallCopyDdl': '一键复制 DDL',
    'oncallQuickAction': '应急运维 / 查杀会话',
    'oncallBlockingTag': '阻塞 / 锁等待',
    'navGovernance': '治理应急',
    'govGuardTitle': '移动治理与应急台',
    'govGuardSubtitle': '查询与导出审批 · 受控脱敏点查 · 巡检与漂移告警',
    'govTabApprovals': '授权与导出审批',
    'govTabLookup': '受控脱敏点查',
    'govTabInspection': '巡检与漂移告警',
    'govQueryAccessSection': '临时库表查询权限申请',
    'govDataExportSection': '异步数据导出工单',
    'govLookupExecute': '执行受控脱敏点查 (LIMIT ≤ 20)',
    'govMaskedBadge': '已脱敏',
    'govTriggerInspection': '触发实时巡检',
    'govInspectionReports': '纳管实例健康评分报告',
    'govDriftAlerts': '结构漂移高危告警',
    'govOutOfBandBadge': '计划外未授权漂移',
    'sandboxEnterButton': '进入本地演示沙箱',
    'sandboxDemoBanner': '演示沙箱模式（非生产真实数据）',
    'sandboxExitButton': '退出沙箱',
    'sandboxDisabledAirGapped': '离线隔离模式已禁用本地演示沙箱',
    'sseConnected': '实时推送已连接',
    'sseConnecting': '正在连接实时流',
    'sseReconnecting': '实时流重连中',
    'sseDisconnected': '实时流未连接',
    'sseSandboxSkipped': '沙箱离线模式',
    'sseRecentAlerts': '实时告警动态',
    'stepUpMethodBiometric': '指纹 / 面容生物核验',
    'stepUpMethodPasskey': '通行密钥核验',
    'stepUpMethodTotp': '动态口令 (TOTP)',
    'stepUpBiometricAction': '触发指纹 / 面容核验',
    'stepUpPasskeyAction': '使用通行密钥签名核验',
    'stepUpFallbackTotpNotice': '当前设备暂不支持生物识别或通行密钥，已自动回退至 6 位动态口令 (TOTP)',
    'govTabOpsAi': 'CDC · 卡片 · AI 诊断',
    'govCdcSectionTitle': 'CDC 同步链路延迟告警',
    'govCdcOnlyAlerts': '仅看延迟告警',
    'govCdcEmpty': '暂无 CDC 同步链路记录',
    'govOpsCardsSectionTitle': '运营零 SQL 快捷卡片',
    'govOpsCardsRun': '填参执行',
    'govOpsCardsEmpty': '暂无可用的运营快捷卡片',
    'govAiRcaSectionTitle': 'AI 排障根因摘要',
    'govAiRcaRun': '运行 AI 根因诊断',
    'govAiRcaInputHint': '输入故障现象、表名或慢 SQL（选填）',
    'govAiRcaRootCauses': '核心根因结论',
    'govAiRcaEvidence': '只读取证证据链',
    'govAiRcaIndexes': '推荐索引与优化建议',
    'govAiRcaSafetyChecks': '安全合规校核',
    'offlineReadOnlyBanner': '离线缓存只读快照（联网后可提交审批）',
    'offlineViewCachedSnapshot': '查看离线只读缓存',
    'offlineReadOnlyHint': '当前网络不可达，仅支持离线查看已缓存的工单详情与 SQL；联网后可提交审批。',
    'offlineApprovalDisabled': '离线只读模式下禁止提交审批、驳回或执行操作',
    'offlineCacheSectionTitle': '加密离线审批缓存',
    'offlineCacheClearTitle': '清除加密离线审批缓存',
    'offlineCacheClearSubtitle': '当前已缓存 {count} 份会话级加密只读快照，退出登录自动销毁',
    'offlineCacheClearedToast': '已安全销毁全部加密离线审批缓存',
    'offlinePushTitle': '锁屏离线推送网关',
    'offlinePushSubtitle': '配置审批与高危告警离线推送通道与锁屏唤醒路由',
    'offlinePushDeviceId': '本机设备标识',
    'offlinePushEndpointLabel': '推送网关回调地址',
    'offlinePushSecretLabel': '签名鉴权密钥（选填）',
    'offlinePushChannelLabel': '推送通道',
    'offlinePushEventsLabel': '订阅告警事件',
    'offlinePushRegisterAction': '注册推送订阅',
    'offlinePushTestAction': '发送测试唤醒',
    'offlinePushRegisteredToast': '锁屏离线推送订阅已生效',
    'offlinePushTestSuccess': '已发送锁屏测试唤醒消息',
    'blastRadiusTitle': '字段级变更爆炸半径',
    'blastRadiusRunAction': '评估爆炸半径',
    'blastRadiusNoImpact': '未发现受影响的下游视图、报表或数据接口',
    'blastRadiusImpactedCount': '预计影响 {count} 个下游对象',
    'qualityAssertionsTitle': 'SQL 业务质量断言核验',
    'qualityAssertionsRunAction': '运行断言套件',
    'qualityAssertionsEmpty': '暂无关联的业务质量断言规则',
    'qualityAssertionsBlockerBadge': '阻断级失败',
    'paramDriftSectionTitle': '内核参数漂移与安全基线',
    'paramDriftCaptureAction': '采集参数快照',
    'paramDriftCompareAction': '对比参数差异',
    'paramDriftEmpty': '暂无内核参数基线快照',
    'paramDriftViolationsBadge': '{count} 项基线偏离',
    'paramDriftCompliantBadge': '符合安全基线',
    'appLockTitle': '应用安全锁与离线门禁',
    'appLockSubtitle': '6 位安全 PIN 保护加密离线审批缓存与后台超时自动锁定',
    'appLockSetupTitle': '设置 6 位应用安全 PIN',
    'appLockConfirmPinHint': '请再次输入 6 位安全 PIN 以确认',
    'appLockUnlockTitle': '解锁加密离线审批门禁',
    'appLockUnlockSubtitle': '请输入 6 位安全 PIN 或使用生物识别解锁',
    'appLockEnabledBadge': '已启用 PIN 门禁',
    'appLockDisabledBadge': '未启用',
    'appLockAutoLockLabel': '后台空闲自动锁定时间',
    'appLockAutoLockValue': '{seconds} 秒',
    'appLockWrongPinError': '安全 PIN 校验未通过，还可尝试 {remaining} 次',
    'appLockLockoutBanner': '连续输错已达上限，请等待 {seconds} 秒后再试',
    'appLockPinMismatch': '两次输入的 6 位安全 PIN 不一致，请重新输入',
    'appLockSavedToast': '6 位应用安全 PIN 已启用',
    'appLockDisabledToast': '已关闭应用安全锁',
    'appLockDisableAction': '关闭安全锁',
    'appLockLockNowAction': '立即锁定',
    'appLockGateLockedBanner': '加密离线缓存已锁定，请完成 PIN 核验后查看',
    'appLockUnlockAction': '输入 PIN 解锁',
    'govAshTitle': 'ASH 活跃会话等待事件研判',
    'govAshSampleAction': '实时采样',
    'govAshEmpty': '当前窗口暂无活跃等待事件样本',
    'govAshTopBlockers': '根阻塞源会话快速处置',
    'govAshQuickKillAction': 'MFA 强杀阻塞源',
    'govShardWaveTitle': '逻辑分片组健康与灰度波次控制',
    'govShardWaveEmpty': '暂无已纳管的逻辑分片组',
    'govShardHealthyCount': '{healthy}/{total} 分片健康',
    'govShardPauseAction': '暂停波次',
    'govShardResumeAction': '恢复发布',
    'govShardAbortAction': '紧急中止',
    'govShardWaveUpdatedToast': '分片发布波次指令已下发：{action}',
    'govDataApiWatchTitle': '核心数据服务接口关注看板',
    'govDataApiWatchEmpty': '暂无已发布的数据服务接口',
    'govDataApiPinnedBadge': '已置顶',
    'govDataApiQuickFilter': '动态过滤速览',
    'govDataApiRunPreview': '预览脱敏结果',
    'ticketRollbackSnapshotTitle': '变更前逆向回滚快照',
    'ticketRollbackSnapshotEmpty': '该工单暂未生成变更前逆向回滚快照',
    'ticketRollbackBackedUpRows': '已备份 {count} 行',
    'ticketRollbackStatementsCount': '{count} 条语句',
    'ticketRollbackFailClosedOn': '失败即熔断已开启',
    'ticketRollbackFailClosedOff': '未开启失败熔断',
    'ticketRollbackSha256Label': '快照校验指纹',
    'ticketRollbackSqlPreview': '逆向回滚 SQL 预览',
    'ticketRollbackCreateRestoreBtn': '生成逆向回滚工单',
    'ticketRollbackRestoreCreatedBadge': '已生成恢复工单 #{id}',
    'ticketRollbackRestoreCreatedToast': '已基于快照生成逆向回滚工单 #{id}',
    'govJitTitle': 'JIT 零常设特权临时授权',
    'govJitEmpty': '当前暂无待审或生效中的 JIT 临时特权授权',
    'govJitTtlRemaining': '剩余 {ttl}',
    'govJitDurationBadge': '申请 {minutes} 分钟',
    'govJitApproveAction': '一键批准',
    'govJitRejectAction': '驳回',
    'govJitInstantRevokeAction': '立即熔断吊销',
    'govJitTranscriptAction': '会话 SQL 回放',
    'govJitTranscriptEmpty': '该临时授权会话暂无 SQL 执行记录',
    'govJitRevokedToast': '已立即熔断吊销 JIT 临时特权 #{id}',
    'govChangeCalTitle': '变更日历与封网冲突雷达',
    'govChangeCalEmpty': '当前时间窗口暂无排期变更任务',
    'govChangeCalConflictsTitle': '碰撞与封网冲突告警',
    'govChangeCalFreezeBadge': '封网窗口冲突',
    'govChangeCalTableCollisionBadge': '同表并发碰撞',
    'govChangeCalSafeSlotsTitle': '推荐低风险错峰窗口',
    'govChangeCalNoConflicts': '当前排期无同表碰撞或封网窗口冲突',
    'govReplTopoTitle': '主从复制拓扑与切换就绪度',
    'govReplTopoEmpty': '暂无纳管实例的主从复制拓扑数据',
    'govReplReadinessScoreLabel': '主从切换就绪评分',
    'govReplMaxLagLabel': '最大复制延迟',
    'govReplGtidGapLabel': '位点 / GTID 差距',
    'govReplReadOnlyDriftTitle': '检测到从库只读属性漂移告警',
    'govReplReadOnlyOk': '只读保护正常',
    'govReplReadOnlyDriftBadge': '只读属性漂移',
    'govReplPrimaryBadge': '主库',
    'govReplReplicaBadge': '从库',
    'approve': '批准通过',
    'reject': '驳回',
    'cancel': '取消',
    'refresh': '刷新',
    'retry': '重试',
  };

  String t(String key, [Map<String, Object?>? params]) {
    var text = _messages[key] ??
        _enMessages[key] ??
        _builtinFallbackMessages[key] ??
        key;
    if (params != null && params.isNotEmpty) {
      params.forEach((k, v) {
        text = text.replaceAll('{$k}', '${v ?? ''}');
      });
    }
    return text;
  }

  String get _intlLocale => _localeCode.replaceAll('-', '_');

  String formatNumber(num value) {
    try {
      return NumberFormat.decimalPattern(_intlLocale).format(value);
    } catch (_) {
      return NumberFormat.decimalPattern('en_US').format(value);
    }
  }

  String formatCurrency(num value, {String currencyName = 'USD'}) {
    try {
      return NumberFormat.simpleCurrency(
        locale: _intlLocale,
        name: currencyName,
      ).format(value);
    } catch (_) {
      return '$currencyName ${formatNumber(value)}';
    }
  }

  String formatDate(DateTime dt) {
    try {
      return DateFormat.yMMMd(_intlLocale).format(dt);
    } catch (_) {
      return DateFormat('yyyy-MM-dd').format(dt);
    }
  }

  String formatDateTime(DateTime dt) {
    try {
      return DateFormat.yMMMd(_intlLocale).add_Hm().format(dt);
    } catch (_) {
      return DateFormat('yyyy-MM-dd HH:mm').format(dt);
    }
  }
}

String appTr(String key, [Map<String, Object?>? params]) =>
    LocaleController.instance.t(key, params);
