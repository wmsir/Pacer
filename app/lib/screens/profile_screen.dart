import 'dart:convert';
import 'package:flutter/material.dart';
import 'package:http/http.dart' as http;
import 'package:shared_preferences/shared_preferences.dart';
import '../config/app_config.dart';
import '../l10n/app_localizations.dart';
import '../services/app_lock_gate_service.dart';
import '../services/auth_service.dart';
import '../services/encrypted_offline_cache_service.dart';
import '../services/offline_push_gateway_service.dart';
import '../theme/pacer_theme.dart';
import '../widgets/governance/app_lock_pin_sheet.dart';
import 'break_glass_screen.dart';
import 'login_screen.dart';
import 'network_diagnostics_screen.dart';
import 'qr_scanner_screen.dart';

class ProfileScreen extends StatefulWidget {
  const ProfileScreen({super.key});

  @override
  State<ProfileScreen> createState() => _ProfileScreenState();
}

class _ProfileScreenState extends State<ProfileScreen> {
  bool _biometricEnabled = true;
  bool _pushNotifications = true;
  OfflineCacheStats _cacheStats = const OfflineCacheStats();
  String _pushDeviceId = '';

  @override
  void initState() {
    super.initState();
    _loadPrefs();
    _loadCacheAndPushStats();
    LocaleController.instance.addListener(_onLocaleChange);
    AppLockGateService().addListener(_onLocaleChange);
  }

  Future<void> _loadCacheAndPushStats() async {
    final stats = await EncryptedOfflineCacheService().getStats();
    final deviceId = await OfflinePushGatewayService().ensureDeviceId();
    if (!mounted) return;
    setState(() {
      _cacheStats = stats;
      _pushDeviceId = deviceId;
    });
  }

  Future<void> _clearEncryptedOfflineCache() async {
    final removed = await EncryptedOfflineCacheService().purgeAll();
    await _loadCacheAndPushStats();
    if (!mounted) return;
    ScaffoldMessenger.of(context).showSnackBar(
      SnackBar(
        content: Text(
          removed > 0
              ? '${appTr('offlineCacheClearedToast')}（已销毁 $removed 份快照）'
              : appTr('offlineCacheClearedToast'),
        ),
        backgroundColor: PacerTheme.riskLow,
      ),
    );
  }

  Future<void> _showOfflinePushSettingsSheet() async {
    final pushService = OfflinePushGatewayService();
    await pushService.ensureDeviceId();
    if (!mounted) return;

    final endpointCtrl = TextEditingController(text: pushService.endpointUrl);
    final secretCtrl = TextEditingController();
    var selectedChannel = pushService.pushChannel;
    final selectedEvents = Set<String>.from(pushService.enabledEvents);
    var busy = false;
    String? feedbackMsg;
    var isError = false;

    const eventLabels = <String, String>{
      'ticket.approval': '工单审批提醒',
      'breakglass.activated': '应急破窗激活',
      'cdc.alert': 'CDC 延迟告警',
      'schema.drift': '结构漂移告警',
    };

    await showModalBottomSheet<void>(
      context: context,
      isScrollControlled: true,
      shape: const RoundedRectangleBorder(
        borderRadius: BorderRadius.vertical(top: Radius.circular(18)),
      ),
      builder: (sheetCtx) => StatefulBuilder(
        builder: (ctx, setSheetState) {
          final isDark = Theme.of(ctx).brightness == Brightness.dark;
          final borderColor =
              isDark ? const Color(0xFF334155) : const Color(0xFFE2E8F0);
          return SafeArea(
            child: Padding(
              padding: EdgeInsets.fromLTRB(
                16,
                16,
                16,
                MediaQuery.of(ctx).viewInsets.bottom + 16,
              ),
              child: SingleChildScrollView(
                child: Column(
                  mainAxisSize: MainAxisSize.min,
                  crossAxisAlignment: CrossAxisAlignment.start,
                  children: [
                    Row(
                      children: [
                        const Icon(
                          Icons.notifications_active_outlined,
                          color: PacerTheme.accentCyan,
                          size: 20,
                        ),
                        const SizedBox(width: 8),
                        Expanded(
                          child: Text(
                            appTr('offlinePushTitle'),
                            style: const TextStyle(
                              fontSize: 16,
                              fontWeight: FontWeight.bold,
                            ),
                          ),
                        ),
                        IconButton(
                          icon: const Icon(Icons.close, size: 20),
                          onPressed: () => Navigator.of(sheetCtx).pop(),
                        ),
                      ],
                    ),
                    Text(
                      '${appTr('offlinePushDeviceId')}: ${pushService.deviceId}',
                      style: const TextStyle(
                        fontFamily: 'monospace',
                        fontSize: 11.5,
                        color: Color(0xFF64748B),
                      ),
                    ),
                    const SizedBox(height: 12),
                    DropdownButtonFormField<String>(
                      value: selectedChannel,
                      decoration: InputDecoration(
                        labelText: appTr('offlinePushChannelLabel'),
                        isDense: true,
                      ),
                      items: OfflinePushGatewayService.supportedChannels
                          .map((ch) => DropdownMenuItem(value: ch, child: Text(ch)))
                          .toList(),
                      onChanged: (v) {
                        if (v != null) setSheetState(() => selectedChannel = v);
                      },
                    ),
                    const SizedBox(height: 10),
                    TextField(
                      key: const Key('profile_push_endpoint_field'),
                      controller: endpointCtrl,
                      decoration: InputDecoration(
                        labelText: appTr('offlinePushEndpointLabel'),
                        hintText: 'https://push.internal.example/v1/notify',
                        isDense: true,
                      ),
                    ),
                    const SizedBox(height: 10),
                    TextField(
                      controller: secretCtrl,
                      obscureText: true,
                      decoration: InputDecoration(
                        labelText: appTr('offlinePushSecretLabel'),
                        isDense: true,
                      ),
                    ),
                    const SizedBox(height: 10),
                    Material(
                      color: Theme.of(ctx).colorScheme.surface,
                      shape: RoundedRectangleBorder(
                        borderRadius: BorderRadius.circular(12),
                        side: BorderSide(color: borderColor),
                      ),
                      clipBehavior: Clip.antiAlias,
                      child: Column(
                        children: OfflinePushGatewayService.supportedEventTypes
                            .map((ev) {
                          return SwitchListTile(
                            dense: true,
                            title: Text(
                              eventLabels[ev] ?? ev,
                              style: const TextStyle(fontSize: 13),
                            ),
                            subtitle: Text(
                              ev,
                              style: const TextStyle(
                                fontFamily: 'monospace',
                                fontSize: 11,
                              ),
                            ),
                            value: selectedEvents.contains(ev),
                            onChanged: (on) {
                              setSheetState(() {
                                if (on) {
                                  selectedEvents.add(ev);
                                } else {
                                  selectedEvents.remove(ev);
                                }
                              });
                              pushService.setEventEnabled(ev, on);
                            },
                          );
                        }).toList(),
                      ),
                    ),
                    if (feedbackMsg != null) ...[
                      const SizedBox(height: 8),
                      Text(
                        feedbackMsg!,
                        style: TextStyle(
                          fontSize: 12,
                          color: isError
                              ? PacerTheme.riskHigh
                              : PacerTheme.riskLow,
                        ),
                      ),
                    ],
                    const SizedBox(height: 12),
                    Row(
                      children: [
                        Expanded(
                          child: OutlinedButton.icon(
                            onPressed: busy
                                ? null
                                : () async {
                                    setSheetState(() {
                                      busy = true;
                                      feedbackMsg = null;
                                    });
                                    try {
                                      final res =
                                          await pushService.sendTestWakePing();
                                      setSheetState(() {
                                        busy = false;
                                        feedbackMsg = res.message;
                                        isError = !res.success;
                                      });
                                    } catch (e) {
                                      setSheetState(() {
                                        busy = false;
                                        feedbackMsg = '测试唤醒失败：$e';
                                        isError = true;
                                      });
                                    }
                                  },
                            icon: const Icon(Icons.bolt_outlined, size: 16),
                            label: Text(appTr('offlinePushTestAction')),
                          ),
                        ),
                        const SizedBox(width: 10),
                        Expanded(
                          child: ElevatedButton.icon(
                            onPressed: busy
                                ? null
                                : () async {
                                    setSheetState(() {
                                      busy = true;
                                      feedbackMsg = null;
                                    });
                                    try {
                                      await pushService.registerSubscription(
                                        endpointUrl: endpointCtrl.text,
                                        pushChannel: selectedChannel,
                                        authSecret: secretCtrl.text.trim().isNotEmpty
                                            ? secretCtrl.text.trim()
                                            : null,
                                        eventTypes: selectedEvents.toList(),
                                      );
                                      setSheetState(() {
                                        busy = false;
                                        feedbackMsg =
                                            appTr('offlinePushRegisteredToast');
                                        isError = false;
                                      });
                                    } catch (e) {
                                      setSheetState(() {
                                        busy = false;
                                        feedbackMsg = '注册失败：$e';
                                        isError = true;
                                      });
                                    }
                                  },
                            icon: const Icon(Icons.save_outlined, size: 16),
                            label: Text(appTr('offlinePushRegisterAction')),
                          ),
                        ),
                      ],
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
        endpointCtrl.dispose();
        secretCtrl.dispose();
      });
    });
    if (mounted) {
      await _loadCacheAndPushStats();
    }
  }

  void _onLocaleChange() {
    if (mounted) setState(() {});
  }

  @override
  void dispose() {
    LocaleController.instance.removeListener(_onLocaleChange);
    AppLockGateService().removeListener(_onLocaleChange);
    super.dispose();
  }

  Future<void> _showAppLockSettingsSheet() async {
    final lockSvc = AppLockGateService();
    if (!lockSvc.isPinEnabled) {
      final created = await AppLockPinSheet.showSetup(context);
      if (!mounted) return;
      if (created) {
        setState(() {});
        ScaffoldMessenger.of(context).showSnackBar(
          SnackBar(
            content: Text(appTr('appLockSavedToast')),
            backgroundColor: PacerTheme.riskLow,
          ),
        );
      }
      return;
    }

    await showModalBottomSheet<void>(
      context: context,
      isScrollControlled: true,
      shape: const RoundedRectangleBorder(
        borderRadius: BorderRadius.vertical(top: Radius.circular(18)),
      ),
      builder: (sheetCtx) => StatefulBuilder(
        builder: (ctx, setSheetState) {
          final isDark = Theme.of(ctx).brightness == Brightness.dark;
          final borderColor =
              isDark ? const Color(0xFF334155) : const Color(0xFFE2E8F0);
          return Material(
            key: const Key('profile_app_lock_manage_sheet'),
            color: Theme.of(ctx).colorScheme.surface,
            borderRadius:
                const BorderRadius.vertical(top: Radius.circular(18)),
            child: SafeArea(
              child: Padding(
                padding: const EdgeInsets.fromLTRB(16, 16, 16, 20),
                child: Column(
                  mainAxisSize: MainAxisSize.min,
                  crossAxisAlignment: CrossAxisAlignment.start,
                  children: [
                    Row(
                      children: [
                        const Icon(
                          Icons.enhanced_encryption_outlined,
                          color: PacerTheme.primaryBlue,
                          size: 20,
                        ),
                        const SizedBox(width: 8),
                        Expanded(
                          child: Text(
                            appTr('appLockTitle'),
                            style: const TextStyle(
                              fontSize: 16,
                              fontWeight: FontWeight.bold,
                            ),
                          ),
                        ),
                        IconButton(
                          icon: const Icon(Icons.close, size: 20),
                          onPressed: () => Navigator.of(sheetCtx).pop(),
                        ),
                      ],
                    ),
                    Text(
                      appTr('appLockSubtitle'),
                      style: const TextStyle(
                        fontSize: 12,
                        color: Color(0xFF64748B),
                      ),
                    ),
                    const SizedBox(height: 14),
                    Text(
                      appTr('appLockAutoLockLabel'),
                      style: const TextStyle(
                        fontSize: 12.5,
                        fontWeight: FontWeight.w600,
                      ),
                    ),
                    const SizedBox(height: 6),
                    Wrap(
                      spacing: 8,
                      runSpacing: 6,
                      children:
                          AppLockGateService.presetAutoLockSeconds.map((sec) {
                        return ChoiceChip(
                          key: Key('profile_app_lock_timeout_$sec'),
                          label: Text(
                            appTr('appLockAutoLockValue', {'seconds': sec}),
                            style: const TextStyle(fontSize: 11.5),
                          ),
                          visualDensity: VisualDensity.compact,
                          selected: lockSvc.autoLockAfterSec == sec,
                          onSelected: (_) async {
                            await lockSvc.setAutoLockAfterSec(sec);
                            setSheetState(() {});
                          },
                        );
                      }).toList(),
                    ),
                    const SizedBox(height: 12),
                    Material(
                      color: isDark
                          ? const Color(0xFF0F172A)
                          : const Color(0xFFF8FAFC),
                      shape: RoundedRectangleBorder(
                        borderRadius: BorderRadius.circular(12),
                        side: BorderSide(color: borderColor),
                      ),
                      clipBehavior: Clip.antiAlias,
                      child: SwitchListTile(
                        key: const Key('profile_app_lock_bio_switch'),
                        dense: true,
                        title: Text(
                          appTr('biometricUnlock'),
                          style: const TextStyle(fontSize: 13),
                        ),
                        value: lockSvc.biometricUnlockEnabled,
                        onChanged: (val) async {
                          await lockSvc.setBiometricUnlockEnabled(val);
                          setSheetState(() {});
                        },
                      ),
                    ),
                    const SizedBox(height: 14),
                    Row(
                      children: [
                        Expanded(
                          child: OutlinedButton.icon(
                            key: const Key('profile_app_lock_lock_now_btn'),
                            onPressed: () {
                              lockSvc.lockNow();
                              Navigator.of(sheetCtx).pop();
                            },
                            icon: const Icon(Icons.lock_outline, size: 16),
                            label: Text(appTr('appLockLockNowAction')),
                          ),
                        ),
                        const SizedBox(width: 10),
                        Expanded(
                          child: OutlinedButton.icon(
                            key: const Key('profile_app_lock_disable_btn'),
                            style: OutlinedButton.styleFrom(
                              foregroundColor: PacerTheme.riskHigh,
                              side:
                                  const BorderSide(color: PacerTheme.riskHigh),
                            ),
                            onPressed: () async {
                              final ok =
                                  await AppLockPinSheet.ensureUnlocked(ctx);
                              if (!ok) return;
                              await lockSvc.disablePin();
                              if (!sheetCtx.mounted) return;
                              Navigator.of(sheetCtx).pop();
                              if (mounted) {
                                ScaffoldMessenger.of(context).showSnackBar(
                                  SnackBar(
                                    content:
                                        Text(appTr('appLockDisabledToast')),
                                  ),
                                );
                              }
                            },
                            icon: const Icon(Icons.lock_open, size: 16),
                            label: Text(appTr('appLockDisableAction')),
                          ),
                        ),
                      ],
                    ),
                  ],
                ),
              ),
            ),
          );
        },
      ),
    );
  }

  Future<void> _showLanguagePicker() async {
    final ctrl = LocaleController.instance;
    await showModalBottomSheet<void>(
      context: context,
      isScrollControlled: true,
      shape: const RoundedRectangleBorder(
        borderRadius: BorderRadius.vertical(top: Radius.circular(18)),
      ),
      builder: (sheetCtx) {
        return SafeArea(
          child: SizedBox(
            height: MediaQuery.of(sheetCtx).size.height * 0.72,
            child: Column(
              children: [
                Padding(
                  padding: const EdgeInsets.fromLTRB(16, 14, 16, 8),
                  child: Row(
                    children: [
                      const Icon(Icons.language, color: PacerTheme.primaryBlue, size: 20),
                      const SizedBox(width: 8),
                      Expanded(
                        child: Text(
                          ctrl.t('languageSection'),
                          style: const TextStyle(fontSize: 16, fontWeight: FontWeight.bold),
                        ),
                      ),
                      IconButton(
                        icon: const Icon(Icons.close, size: 20),
                        onPressed: () => Navigator.of(sheetCtx).pop(),
                      ),
                    ],
                  ),
                ),
                const Divider(height: 1),
                Expanded(
                  child: ListView(
                    children: [
                      ListTile(
                        title: Text(ctrl.t('languageFollowSystem')),
                        subtitle: Text(
                          LocaleController.nativeNameOf(LocaleController.detectSystemLocale()),
                          style: const TextStyle(fontSize: 12),
                        ),
                        trailing: ctrl.isFollowingSystem
                            ? const Icon(Icons.check, color: PacerTheme.primaryBlue)
                            : null,
                        onTap: () async {
                          await ctrl.setLocale('auto');
                          if (!sheetCtx.mounted) return;
                          Navigator.of(sheetCtx).pop();
                          if (mounted) {
                            ScaffoldMessenger.of(context).showSnackBar(
                              SnackBar(content: Text('${ctrl.t('languageUpdated')}: ${ctrl.currentNativeName}')),
                            );
                          }
                        },
                      ),
                      const Divider(height: 1),
                      ...LocaleController.supportedLocales.map((opt) {
                        final selected = !ctrl.isFollowingSystem && ctrl.localeCode == opt.code;
                        return ListTile(
                          title: Text(opt.nativeName),
                          trailing: selected
                              ? const Icon(Icons.check, color: PacerTheme.primaryBlue)
                              : null,
                          onTap: () async {
                            await ctrl.setLocale(opt.code);
                            if (!sheetCtx.mounted) return;
                            Navigator.of(sheetCtx).pop();
                            if (mounted) {
                              ScaffoldMessenger.of(context).showSnackBar(
                                SnackBar(content: Text('${ctrl.t('languageUpdated')}: ${opt.nativeName}')),
                              );
                            }
                          },
                        );
                      }),
                    ],
                  ),
                ),
              ],
            ),
          ),
        );
      },
    );
  }

  Future<void> _loadPrefs() async {
    try {
      final sp = await SharedPreferences.getInstance();
      if (!mounted) return;
      setState(() {
        _biometricEnabled = sp.getBool('pacer_biometric_enabled') ?? true;
        _pushNotifications = sp.getBool('pacer_push_notifications') ?? true;
      });
    } catch (_) {}
  }

  Future<void> _savePref(String key, bool val) async {
    try {
      final sp = await SharedPreferences.getInstance();
      await sp.setBool(key, val);
    } catch (_) {}
  }

  @override
  Widget build(BuildContext context) {
    final user = AuthService().currentUser;
    final l10n = LocaleController.instance;

    return Scaffold(
      appBar: AppBar(
        title: Text(l10n.t('profileTitle')),
      ),
      body: ListView(
        padding: const EdgeInsets.all(16),
        children: [
          // 用户资料名片
          Container(
            padding: const EdgeInsets.all(20),
            decoration: BoxDecoration(
              gradient: const LinearGradient(
                colors: [Color(0xFF1E3A8A), Color(0xFF0F172A)],
                begin: Alignment.topLeft,
                end: Alignment.bottomRight,
              ),
              borderRadius: BorderRadius.circular(16),
              boxShadow: [
                BoxShadow(
                  color: const Color(0xFF1E3A8A).withValues(alpha: 0.2),
                  blurRadius: 12,
                  offset: const Offset(0, 4),
                ),
              ],
            ),
            child: Column(
              crossAxisAlignment: CrossAxisAlignment.start,
              children: [
                Row(
                  children: [
                    CircleAvatar(
                      radius: 28,
                      backgroundColor: PacerTheme.accentCyan,
                      child: Text(
                        (user?.nickname.isNotEmpty == true ? user!.nickname.substring(0, 1) : 'DBA'),
                        style: const TextStyle(fontSize: 22, fontWeight: FontWeight.bold, color: Colors.white),
                      ),
                    ),
                    const SizedBox(width: 14),
                    Expanded(
                      child: Column(
                        crossAxisAlignment: CrossAxisAlignment.start,
                        children: [
                          Row(
                            children: [
                              Text(
                                user?.nickname ?? '生产专家',
                                style: const TextStyle(color: Colors.white, fontSize: 17, fontWeight: FontWeight.bold),
                              ),
                              if (user?.isDemo == true) ...[
                                const SizedBox(width: 6),
                                Container(
                                  padding: const EdgeInsets.symmetric(horizontal: 6, vertical: 2),
                                  decoration: BoxDecoration(
                                    color: const Color(0xFFF59E0B),
                                    borderRadius: BorderRadius.circular(4),
                                  ),
                                  child: Text(l10n.t('demoBadge'), style: const TextStyle(color: Colors.white, fontSize: 10, fontWeight: FontWeight.bold)),
                                ),
                              ],
                            ],
                          ),
                          const SizedBox(height: 4),
                          Text(
                            user?.roleDesc ?? l10n.t('roleDba'),
                            style: const TextStyle(color: Color(0xFF93C5FD), fontSize: 12),
                          ),
                        ],
                      ),
                    ),
                  ],
                ),
                const SizedBox(height: 16),
                const Divider(color: Colors.white24, height: 1),
                const SizedBox(height: 12),
                Row(
                  children: [
                    const Icon(Icons.security, color: Color(0xFF38BDF8), size: 14),
                    const SizedBox(width: 6),
                    Expanded(
                      child: Text(
                        '授权数据范围: ${user?.dataScope ?? "全业务集群"}',
                        style: const TextStyle(color: Color(0xFFE2E8F0), fontSize: 12),
                        overflow: TextOverflow.ellipsis,
                      ),
                    ),
                  ],
                ),
              ],
            ),
          ),
          const SizedBox(height: 20),

          // 界面语言设置（16 种语言 / 17 区域原生名称，支持热更新与阿拉伯语 RTL）
          _buildSectionHeader(l10n.t('languageSection')),
          _buildSettingsGroup([
            ListTile(
              leading: const Icon(Icons.language, color: PacerTheme.primaryBlue, size: 20),
              title: Text(l10n.t('languageSection'), style: const TextStyle(fontSize: 14, fontWeight: FontWeight.w500)),
              subtitle: Text(l10n.t('languageHint'), style: const TextStyle(fontSize: 11, color: Color(0xFF64748B))),
              trailing: Row(
                mainAxisSize: MainAxisSize.min,
                children: [
                  Text(
                    l10n.isFollowingSystem
                        ? '${l10n.t('languageFollowSystem')} (${l10n.currentNativeName})'
                        : l10n.currentNativeName,
                    style: const TextStyle(fontSize: 12, color: PacerTheme.primaryBlue, fontWeight: FontWeight.w600),
                  ),
                  const SizedBox(width: 4),
                  const Icon(Icons.chevron_right, size: 20, color: Color(0xFF94A3B8)),
                ],
              ),
              onTap: _showLanguagePicker,
            ),
          ]),
          const SizedBox(height: 16),

          // 安全与设置卡片
          _buildSectionHeader('安全风控与审批设置'),
          _buildSettingsGroup([
            ListTile(
              key: const Key('profile_app_lock_pin_tile'),
              leading: const Icon(
                Icons.enhanced_encryption_outlined,
                color: PacerTheme.primaryBlue,
                size: 20,
              ),
              title: Text(
                appTr('appLockTitle'),
                style: const TextStyle(
                  fontSize: 14,
                  fontWeight: FontWeight.w500,
                ),
              ),
              subtitle: Text(
                AppLockGateService().isPinEnabled
                    ? '${appTr('appLockEnabledBadge')} · ${appTr('appLockAutoLockValue', {'seconds': AppLockGateService().autoLockAfterSec})}'
                    : appTr('appLockSubtitle'),
                style: const TextStyle(
                  fontSize: 11,
                  color: Color(0xFF64748B),
                ),
              ),
              trailing: Row(
                mainAxisSize: MainAxisSize.min,
                children: [
                  Text(
                    AppLockGateService().isPinEnabled
                        ? appTr('appLockEnabledBadge')
                        : appTr('appLockDisabledBadge'),
                    style: TextStyle(
                      fontSize: 11.5,
                      fontWeight: FontWeight.w600,
                      color: AppLockGateService().isPinEnabled
                          ? PacerTheme.riskLow
                          : const Color(0xFF94A3B8),
                    ),
                  ),
                  const SizedBox(width: 4),
                  const Icon(
                    Icons.chevron_right,
                    size: 20,
                    color: Color(0xFF94A3B8),
                  ),
                ],
              ),
              onTap: _showAppLockSettingsSheet,
            ),
            const Divider(height: 1, indent: 16),
            ListTile(
              leading: const Icon(
                Icons.emergency_outlined,
                color: PacerTheme.riskHigh,
                size: 20,
              ),
              title: const Text(
                '双人应急破窗通道',
                style: TextStyle(fontSize: 14, fontWeight: FontWeight.w500),
              ),
              subtitle: const Text(
                '紧急豁免联合确认与 24h 事后复盘补审',
                style: TextStyle(fontSize: 11, color: Color(0xFF64748B)),
              ),
              trailing: const Icon(
                Icons.chevron_right,
                size: 20,
                color: Color(0xFF94A3B8),
              ),
              onTap: () {
                Navigator.of(context).push(
                  MaterialPageRoute(builder: (_) => const BreakGlassScreen()),
                );
              },
            ),
            const Divider(height: 1, indent: 16),
            SwitchListTile(
              title: const Text('指纹 / 面容快速签批', style: TextStyle(fontSize: 14, fontWeight: FontWeight.w500)),
              subtitle: const Text('高危工单二次人脸或生物加签', style: TextStyle(fontSize: 11, color: Color(0xFF64748B))),
              value: _biometricEnabled,
              activeColor: PacerTheme.primaryBlue,
              onChanged: (val) {
                setState(() => _biometricEnabled = val);
                _savePref('pacer_biometric_enabled', val);
              },
            ),
            const Divider(height: 1, indent: 16),
            SwitchListTile(
              title: const Text('高危工单强提醒 (生产告警专线/钉钉)', style: TextStyle(fontSize: 14, fontWeight: FontWeight.w500)),
              subtitle: const Text('收到待办后即时推送至移动审批端', style: TextStyle(fontSize: 11, color: Color(0xFF64748B))),
              value: _pushNotifications,
              activeColor: PacerTheme.primaryBlue,
              onChanged: (val) {
                setState(() => _pushNotifications = val);
                _savePref('pacer_push_notifications', val);
              },
            ),
          ]),
          const SizedBox(height: 16),

          // 专线网络与系统管理
          _buildSectionHeader('专线网络与授权管理'),
          _buildSettingsGroup([
            ListTile(
              leading: const Icon(Icons.qr_code_scanner, color: PacerTheme.primaryBlue, size: 20),
              title: const Text('扫码授权 Web 控制台登录', style: TextStyle(fontSize: 14, fontWeight: FontWeight.w500)),
              subtitle: const Text('扫描桌面浏览器二维码快速授权', style: TextStyle(fontSize: 11, color: Color(0xFF64748B))),
              trailing: const Icon(Icons.chevron_right, size: 20, color: Color(0xFF94A3B8)),
              onTap: () {
                Navigator.of(context).push(
                  MaterialPageRoute(builder: (_) => const QrScannerScreen()),
                );
              },
            ),
            const Divider(height: 1, indent: 16),
            ListTile(
              leading: const Icon(Icons.wifi_tethering, color: PacerTheme.accentCyan, size: 20),
              title: const Text('高可用专线与链路诊断', style: TextStyle(fontSize: 14, fontWeight: FontWeight.w500)),
              trailing: const Icon(Icons.chevron_right, size: 20, color: Color(0xFF94A3B8)),
              onTap: () {
                Navigator.of(context).push(
                  MaterialPageRoute(builder: (_) => const NetworkDiagnosticsScreen()),
                );
              },
            ),
            const Divider(height: 1, indent: 16),
            ListTile(
              key: const Key('profile_offline_push_tile'),
              leading: const Icon(
                Icons.notifications_active_outlined,
                color: PacerTheme.accentCyan,
                size: 20,
              ),
              title: Text(
                appTr('offlinePushTitle'),
                style: const TextStyle(fontSize: 14, fontWeight: FontWeight.w500),
              ),
              subtitle: Text(
                _pushDeviceId.isNotEmpty
                    ? '${appTr('offlinePushDeviceId')}: $_pushDeviceId'
                    : appTr('offlinePushSubtitle'),
                style: const TextStyle(fontSize: 11, color: Color(0xFF64748B)),
                overflow: TextOverflow.ellipsis,
              ),
              trailing: const Icon(
                Icons.chevron_right,
                size: 20,
                color: Color(0xFF94A3B8),
              ),
              onTap: _showOfflinePushSettingsSheet,
            ),
            const Divider(height: 1, indent: 16),
            ListTile(
              key: const Key('profile_clear_encrypted_cache_tile'),
              leading: const Icon(
                Icons.cleaning_services_outlined,
                color: Color(0xFF64748B),
                size: 20,
              ),
              title: Text(
                appTr('offlineCacheClearTitle'),
                style: const TextStyle(fontSize: 14, fontWeight: FontWeight.w500),
              ),
              subtitle: Text(
                appTr(
                  'offlineCacheClearSubtitle',
                  {'count': _cacheStats.entryCount},
                ),
                style: const TextStyle(fontSize: 11, color: Color(0xFF64748B)),
              ),
              trailing: const Icon(
                Icons.chevron_right,
                size: 20,
                color: Color(0xFF94A3B8),
              ),
              onTap: _clearEncryptedOfflineCache,
            ),
            const Divider(height: 1, indent: 16),
            ListTile(
              leading: const Icon(Icons.feedback_outlined, color: PacerTheme.primaryBlue, size: 20),
              title: const Text('意见反馈与官方回复', style: TextStyle(fontSize: 14, fontWeight: FontWeight.w500)),
              subtitle: const Text('需使用正式账号登录，支持查看官方工单回复', style: TextStyle(fontSize: 11, color: Color(0xFF64748B))),
              trailing: const Icon(Icons.chevron_right, size: 20, color: Color(0xFF94A3B8)),
              onTap: _showFeedbackDialog,
            ),
            const Divider(height: 1, indent: 16),
            ListTile(
              leading: const Icon(Icons.info_outline, color: Color(0xFF64748B), size: 20),
              title: const Text('关于稳骥 PacerSQL', style: TextStyle(fontSize: 14, fontWeight: FontWeight.w500)),
              trailing: const Text(AppConfig.appVersion, style: TextStyle(fontSize: 12, color: Color(0xFF94A3B8))),
              onTap: _showAboutDialog,
            ),
            const Divider(height: 1, indent: 16),
            ListTile(
              leading: const Icon(Icons.person_off_outlined, color: Color(0xFFDC2626), size: 20),
              title: const Text('永久注销账号', style: TextStyle(fontSize: 14, fontWeight: FontWeight.w500, color: Color(0xFFDC2626))),
              subtitle: const Text('个人信息保护法自助注销通道（不可撤销）', style: TextStyle(fontSize: 11, color: Color(0xFF94A3B8))),
              trailing: const Icon(Icons.chevron_right, size: 20, color: Color(0xFF94A3B8)),
              onTap: _showDeleteAccountDialog,
            ),
          ]),
          const SizedBox(height: 24),

          // 退出登录按钮
          OutlinedButton(
            style: OutlinedButton.styleFrom(
              padding: const EdgeInsets.symmetric(vertical: 14),
              side: const BorderSide(color: Color(0xFFCBD5E1)),
            ),
            onPressed: () async {
              await AuthService().logout();
              if (!context.mounted) return;
              Navigator.of(context).pushAndRemoveUntil(
                MaterialPageRoute(builder: (_) => const LoginScreen()),
                (route) => false,
              );
            },
            child: Text(l10n.t('logout'), style: const TextStyle(color: Color(0xFFEF4444), fontSize: 14, fontWeight: FontWeight.bold)),
          ),
          const SizedBox(height: 24),

          // 官方网站与支持
          Center(
            child: Column(
              children: [
                const Text(
                  '官方网站: ${AppConfig.officialWebsite}',
                  style: TextStyle(color: Color(0xFF64748B), fontSize: 12, fontWeight: FontWeight.w600),
                ),
                const SizedBox(height: 4),
                Text(
                  '官方技术专线: ${AppConfig.officialEmail}',
                  style: const TextStyle(color: Color(0xFF94A3B8), fontSize: 11),
                ),
              ],
            ),
          ),
        ],
      ),
    );
  }

  Widget _buildSectionHeader(String title) {
    return Padding(
      padding: const EdgeInsets.only(left: 4, bottom: 8),
      child: Text(
        title,
        style: const TextStyle(fontSize: 12, fontWeight: FontWeight.bold, color: Color(0xFF64748B)),
      ),
    );
  }

  Widget _buildSettingsGroup(List<Widget> children) {
    final isDark = Theme.of(context).brightness == Brightness.dark;
    return Material(
      color: Theme.of(context).colorScheme.surface,
      shape: RoundedRectangleBorder(
        borderRadius: BorderRadius.circular(12),
        side: BorderSide(
          color: isDark ? const Color(0xFF334155) : const Color(0xFFE2E8F0),
        ),
      ),
      clipBehavior: Clip.antiAlias,
      child: Column(children: children),
    );
  }

  void _showFeedbackDialog() {
    final user = AuthService().currentUser;
    if (user == null || user.isDemo || user.token.isEmpty) {
      ScaffoldMessenger.of(context).showSnackBar(
        const SnackBar(content: Text('请先使用正式 FWPT 账号登录后再提交意见反馈或查看官方回复')),
      );
      return;
    }
    final titleCtrl = TextEditingController();
    final contentCtrl = TextEditingController();
    final contactCtrl = TextEditingController(text: user.email);
    String category = 'feature';
    int rating = 5;
    bool submitting = false;
    bool showMine = false;
    bool loadingMine = false;
    List<dynamic> myItems = [];

    Future<void> loadMine(void Function(void Function()) setDlg) async {
      setDlg(() => loadingMine = true);
      try {
        final resp = await http.get(
          Uri.parse('https://fwpt.cn/api/v1/inquiry/feedback/mine?app_key=pacer'),
          headers: {'Authorization': 'Bearer ${user.token}', 'Accept': 'application/json'},
        ).timeout(const Duration(seconds: 12));
        if (resp.statusCode == 200) {
          final parsed = jsonDecode(resp.body) as Map<String, dynamic>;
          final data = parsed['data'];
          if (data is Map && data['items'] is List) {
            setDlg(() => myItems = List<dynamic>.from(data['items'] as List));
          }
        }
      } catch (_) {} finally {
        setDlg(() => loadingMine = false);
      }
    }

    showDialog(
      context: context,
      builder: (ctx) => StatefulBuilder(
        builder: (ctx, setDlg) => AlertDialog(
          title: Row(
            children: [
              const Expanded(child: Text('意见反馈与官方回复', style: TextStyle(fontSize: 16, fontWeight: FontWeight.bold))),
              TextButton(
                onPressed: () {
                  setDlg(() => showMine = !showMine);
                  if (showMine) loadMine(setDlg);
                },
                child: Text(showMine ? '去提交' : '我的反馈'),
              ),
            ],
          ),
          content: SizedBox(
            width: 360,
            child: SingleChildScrollView(
              child: showMine
                  ? (loadingMine
                      ? const Padding(padding: EdgeInsets.all(20), child: Center(child: CircularProgressIndicator()))
                      : myItems.isEmpty
                          ? const Padding(padding: EdgeInsets.all(16), child: Text('暂无历史反馈记录'))
                          : Column(
                              mainAxisSize: MainAxisSize.min,
                              children: myItems.map((it) {
                                final m = it as Map<String, dynamic>;
                                final reply = (m['admin_reply'] ?? '').toString();
                                return Container(
                                  width: double.infinity,
                                  margin: const EdgeInsets.only(bottom: 8),
                                  padding: const EdgeInsets.all(10),
                                  decoration: BoxDecoration(
                                    color: const Color(0xFFF8FAFC),
                                    borderRadius: BorderRadius.circular(8),
                                    border: Border.all(color: const Color(0xFFE2E8F0)),
                                  ),
                                  child: Column(
                                    crossAxisAlignment: CrossAxisAlignment.start,
                                    children: [
                                      Text('${m['ticket_no'] ?? ''} · ${m['status'] ?? ''}', style: const TextStyle(fontSize: 11, color: Color(0xFF64748B))),
                                      const SizedBox(height: 4),
                                      Text((m['content'] ?? '').toString(), style: const TextStyle(fontSize: 13)),
                                      if (reply.isNotEmpty) ...[
                                        const SizedBox(height: 6),
                                        Container(
                                          width: double.infinity,
                                          padding: const EdgeInsets.all(8),
                                          decoration: BoxDecoration(
                                            color: const Color(0xFFEFF6FF),
                                            borderRadius: BorderRadius.circular(6),
                                          ),
                                          child: Text('官方回复：$reply', style: const TextStyle(fontSize: 12, color: Color(0xFF1D4ED8))),
                                        ),
                                      ],
                                    ],
                                  ),
                                );
                              }).toList(),
                            ))
                  : Column(
                      mainAxisSize: MainAxisSize.min,
                      crossAxisAlignment: CrossAxisAlignment.start,
                      children: [
                        DropdownButtonFormField<String>(
                          value: category,
                          decoration: const InputDecoration(labelText: '反馈类型', isDense: true),
                          items: const [
                            DropdownMenuItem(value: 'feature', child: Text('功能建议')),
                            DropdownMenuItem(value: 'bug', child: Text('故障 / Bug')),
                            DropdownMenuItem(value: 'ux', child: Text('交互体验')),
                            DropdownMenuItem(value: 'other', child: Text('其他')),
                          ],
                          onChanged: (v) => setDlg(() => category = v ?? 'feature'),
                        ),
                        const SizedBox(height: 8),
                        Row(
                          children: [
                            const Text('满意度：', style: TextStyle(fontSize: 12)),
                            ...List.generate(5, (i) => IconButton(
                              padding: EdgeInsets.zero,
                              constraints: const BoxConstraints(minWidth: 28, minHeight: 28),
                              icon: Icon(i < rating ? Icons.star : Icons.star_border, color: Colors.amber, size: 20),
                              onPressed: () => setDlg(() => rating = i + 1),
                            )),
                          ],
                        ),
                        TextField(
                          controller: titleCtrl,
                          decoration: const InputDecoration(labelText: '标题（选填）', isDense: true),
                        ),
                        const SizedBox(height: 8),
                        TextField(
                          controller: contentCtrl,
                          maxLines: 4,
                          decoration: const InputDecoration(labelText: '详细说明（至少 4 个字）', border: OutlineInputBorder()),
                        ),
                        const SizedBox(height: 8),
                        TextField(
                          controller: contactCtrl,
                          decoration: const InputDecoration(labelText: '联系方式（选填）', isDense: true),
                        ),
                      ],
                    ),
            ),
          ),
          actions: [
            TextButton(onPressed: () => Navigator.of(ctx).pop(), child: const Text('关闭')),
            if (!showMine)
              ElevatedButton(
                onPressed: submitting
                    ? null
                    : () async {
                        if (contentCtrl.text.trim().length < 4) {
                          ScaffoldMessenger.of(context).showSnackBar(const SnackBar(content: Text('反馈内容请至少填写 4 个字')));
                          return;
                        }
                        setDlg(() => submitting = true);
                        try {
                          final resp = await http.post(
                            Uri.parse('https://fwpt.cn/api/v1/inquiry/feedback/submit'),
                            headers: {
                              'Authorization': 'Bearer ${user.token}',
                              'Content-Type': 'application/json',
                            },
                            body: jsonEncode({
                              'app_key': 'pacer',
                              'app_name': '稳骥 PacerSQL',
                              'category': category,
                              'rating': rating,
                              'title': titleCtrl.text.trim(),
                              'content': contentCtrl.text.trim(),
                              'contact': contactCtrl.text.trim(),
                              'app_version': AppConfig.appVersion,
                              'channel': 'mobile-flutter',
                            }),
                          ).timeout(const Duration(seconds: 15));
                          final j = jsonDecode(resp.body) as Map<String, dynamic>;
                          if (resp.statusCode == 200 && j['code'] == '00000') {
                            contentCtrl.clear();
                            titleCtrl.clear();
                            if (mounted) {
                              ScaffoldMessenger.of(context).showSnackBar(
                                SnackBar(content: Text('反馈已提交（工单号 ${j['data']?['ticket_no'] ?? ''}）')),
                              );
                            }
                            setDlg(() => showMine = true);
                            await loadMine(setDlg);
                          } else {
                            if (mounted) {
                              ScaffoldMessenger.of(context).showSnackBar(
                                SnackBar(content: Text((j['message'] ?? '提交失败').toString())),
                              );
                            }
                          }
                        } catch (e) {
                          if (mounted) {
                            ScaffoldMessenger.of(context).showSnackBar(SnackBar(content: Text('提交失败: $e')));
                          }
                        } finally {
                          setDlg(() => submitting = false);
                        }
                      },
                child: Text(submitting ? '提交中...' : '提交反馈'),
              ),
          ],
        ),
      ),
    );
  }

  void _showDeleteAccountDialog() {
    final user = AuthService().currentUser;
    if (user == null || user.isDemo || user.token.isEmpty) {
      ScaffoldMessenger.of(context).showSnackBar(
        const SnackBar(content: Text('当前为演示账号，无需注销；直接退出登录即可')),
      );
      return;
    }
    final pwdCtrl = TextEditingController();
    bool busy = false;
    showDialog(
      context: context,
      builder: (ctx) => StatefulBuilder(
        builder: (ctx, setDlg) => AlertDialog(
          title: const Text('永久注销账号（不可撤销）', style: TextStyle(color: Color(0xFFDC2626), fontSize: 16, fontWeight: FontWeight.bold)),
          content: Column(
            mainAxisSize: MainAxisSize.min,
            children: [
              const Text('注销后将立即撤销所有登录令牌并停用账号。请输入当前密码以确认操作：', style: TextStyle(fontSize: 13)),
              const SizedBox(height: 10),
              TextField(
                controller: pwdCtrl,
                obscureText: true,
                decoration: const InputDecoration(labelText: '当前登录密码', border: OutlineInputBorder()),
              ),
            ],
          ),
          actions: [
            TextButton(onPressed: () => Navigator.of(ctx).pop(), child: const Text('取消')),
            ElevatedButton(
              style: ElevatedButton.styleFrom(backgroundColor: const Color(0xFFDC2626)),
              onPressed: busy
                  ? null
                  : () async {
                      if (pwdCtrl.text.isEmpty) return;
                      setDlg(() => busy = true);
                      try {
                        final resp = await http.post(
                          Uri.parse('https://fwpt.cn/api/v1/user/delete-account'),
                          headers: {
                            'Authorization': 'Bearer ${user.token}',
                            'Content-Type': 'application/json',
                          },
                          body: jsonEncode({'password': pwdCtrl.text, 'confirm': 'DELETE'}),
                        ).timeout(const Duration(seconds: 15));
                        final j = jsonDecode(resp.body) as Map<String, dynamic>;
                        if (resp.statusCode == 200 && (j['code'] == '00000' || j['code'] == 0)) {
                          await AuthService().logout();
                          if (ctx.mounted) {
                            Navigator.of(ctx).pop();
                          }
                          if (!mounted) return;
                          Navigator.of(context).pushAndRemoveUntil(
                            MaterialPageRoute(builder: (_) => const LoginScreen()),
                            (route) => false,
                          );
                        } else if (mounted) {
                          ScaffoldMessenger.of(context).showSnackBar(
                            SnackBar(content: Text((j['message'] ?? j['msg'] ?? '注销失败').toString())),
                          );
                        }
                      } catch (e) {
                        if (mounted) {
                          ScaffoldMessenger.of(context).showSnackBar(SnackBar(content: Text('注销失败: $e')));
                        }
                      } finally {
                        setDlg(() => busy = false);
                      }
                    },
              child: Text(busy ? '注销中...' : '确认注销', style: const TextStyle(color: Colors.white)),
            ),
          ],
        ),
      ),
    );
  }

  void _showAboutDialog() {
    showDialog(
      context: context,
      builder: (ctx) => AlertDialog(
        title: Row(
          children: [
            ClipRRect(
              borderRadius: BorderRadius.circular(8),
              child: SizedBox(
                width: 32,
                height: 32,
                child: Image.asset('assets/icon/app_icon.png', fit: BoxFit.cover),
              ),
            ),
            const SizedBox(width: 10),
            const Text('稳骥 PacerSQL', style: TextStyle(fontSize: 17, fontWeight: FontWeight.bold)),
          ],
        ),
        content: Column(
          mainAxisSize: MainAxisSize.min,
          crossAxisAlignment: CrossAxisAlignment.start,
          children: [
            const Text(
              '稳骥 PacerSQL 移动审批端是面向企业级生产数据库变更的移动风控与流式微批步态控制中心。',
              style: TextStyle(fontSize: 13, color: Color(0xFF334155), height: 1.4),
            ),
            const SizedBox(height: 12),
            const Text('• 客户端版本: ${AppConfig.appVersion} (${AppConfig.buildNumber})', style: TextStyle(fontSize: 12, color: Color(0xFF64748B))),
            const Text('• 官方网站: ${AppConfig.officialWebsite}', style: TextStyle(fontSize: 12, color: Color(0xFF64748B))),
            const Text('• 联系邮箱: ${AppConfig.officialEmail}', style: TextStyle(fontSize: 12, color: Color(0xFF64748B))),
            const Text('• SLA 生产稳定性: 99.9%', style: TextStyle(fontSize: 12, color: Color(0xFF64748B))),
            const SizedBox(height: 10),
            const Text(
              '高可用专线自适应网络架构支持公网核心主站、直连节点及容灾专线自动降级与离线容灾。',
              style: TextStyle(fontSize: 11, color: Color(0xFF0284C7)),
            ),
          ],
        ),
        actions: [
          ElevatedButton(
            onPressed: () => Navigator.of(ctx).pop(),
            child: const Text('我知道了'),
          ),
        ],
      ),
    );
  }
}
