import 'package:flutter/material.dart';
import '../../l10n/app_localizations.dart';
import '../../services/app_lock_gate_service.dart';
import '../../theme/pacer_theme.dart';

enum AppLockPinMode {
  setup,
  unlock,
}

/// 应用安全锁 6 位数字 PIN 设置与离线加密缓存解锁面板
class AppLockPinSheet extends StatefulWidget {
  final AppLockPinMode mode;
  final AppLockGateService? service;
  final String? subtitle;
  final ValueChanged<bool>? onCompleted;

  const AppLockPinSheet({
    super.key,
    required this.mode,
    this.service,
    this.subtitle,
    this.onCompleted,
  });

  /// 打开 6 位安全 PIN 设置底部面板，设置成功返回 true
  static Future<bool> showSetup(
    BuildContext context, {
    AppLockGateService? service,
  }) async {
    final res = await showModalBottomSheet<bool>(
      context: context,
      isScrollControlled: true,
      shape: const RoundedRectangleBorder(
        borderRadius: BorderRadius.vertical(top: Radius.circular(18)),
      ),
      builder: (sheetCtx) => AppLockPinSheet(
        mode: AppLockPinMode.setup,
        service: service,
        onCompleted: (ok) => Navigator.of(sheetCtx).pop(ok),
      ),
    );
    return res == true;
  }

  /// 打开 6 位安全 PIN 解锁底部面板，核验通过返回 true
  static Future<bool> showUnlock(
    BuildContext context, {
    AppLockGateService? service,
    String? subtitle,
  }) async {
    final svc = service ?? AppLockGateService();
    if (!svc.requiresUnlock) return true;
    final res = await showModalBottomSheet<bool>(
      context: context,
      isScrollControlled: true,
      isDismissible: true,
      shape: const RoundedRectangleBorder(
        borderRadius: BorderRadius.vertical(top: Radius.circular(18)),
      ),
      builder: (sheetCtx) => AppLockPinSheet(
        mode: AppLockPinMode.unlock,
        service: svc,
        subtitle: subtitle,
        onCompleted: (ok) => Navigator.of(sheetCtx).pop(ok),
      ),
    );
    return res == true;
  }

  /// 若当前处于安全锁锁定状态则弹出 PIN 解锁门禁；未启用或已解锁时直接返回 true
  static Future<bool> ensureUnlocked(
    BuildContext context, {
    AppLockGateService? service,
    String? subtitle,
  }) async {
    final svc = service ?? AppLockGateService();
    if (!svc.requiresUnlock) return true;
    return showUnlock(context, service: svc, subtitle: subtitle);
  }

  @override
  State<AppLockPinSheet> createState() => _AppLockPinSheetState();
}

class _AppLockPinSheetState extends State<AppLockPinSheet> {
  late AppLockGateService _svc;
  String _enteredDigits = '';
  String? _firstSetupPin;
  late int _selectedAutoLockSec;
  late bool _biometricEnabled;
  bool _busy = false;
  String? _errorText;

  @override
  void initState() {
    super.initState();
    _svc = widget.service ?? AppLockGateService();
    _selectedAutoLockSec = _svc.autoLockAfterSec;
    _biometricEnabled = _svc.biometricUnlockEnabled;
  }

  @override
  void didUpdateWidget(covariant AppLockPinSheet oldWidget) {
    super.didUpdateWidget(oldWidget);
    if (oldWidget.mode != widget.mode || oldWidget.service != widget.service) {
      _svc = widget.service ?? AppLockGateService();
      _enteredDigits = '';
      _firstSetupPin = null;
      _errorText = null;
      _busy = false;
      _selectedAutoLockSec = _svc.autoLockAfterSec;
      _biometricEnabled = _svc.biometricUnlockEnabled;
    }
  }

  bool get _isConfirmingSetup =>
      widget.mode == AppLockPinMode.setup && _firstSetupPin != null;

  Future<void> _onDigitTap(String digit) async {
    if (_busy) return;
    if (widget.mode == AppLockPinMode.unlock && _svc.isLockedOut) {
      setState(() {
        _errorText = appTr(
          'appLockLockoutBanner',
          {'seconds': _svc.remainingLockoutSec},
        );
      });
      return;
    }
    if (_enteredDigits.length >= AppLockGateService.pinDigits) return;

    final next = '$_enteredDigits$digit';
    setState(() {
      _enteredDigits = next;
      _errorText = null;
    });

    if (next.length == AppLockGateService.pinDigits) {
      await _handleSixDigitsComplete(next);
    }
  }

  void _onBackspace() {
    if (_busy || _enteredDigits.isEmpty) return;
    setState(() {
      _enteredDigits = _enteredDigits.substring(0, _enteredDigits.length - 1);
      _errorText = null;
    });
  }

  void _onClear() {
    if (_busy) return;
    setState(() {
      _enteredDigits = '';
      _errorText = null;
    });
  }

  Future<void> _handleSixDigitsComplete(String pin) async {
    if (widget.mode == AppLockPinMode.setup) {
      if (_firstSetupPin == null) {
        setState(() {
          _firstSetupPin = pin;
          _enteredDigits = '';
          _errorText = null;
        });
        return;
      }
      if (pin != _firstSetupPin) {
        setState(() {
          _firstSetupPin = null;
          _enteredDigits = '';
          _errorText = appTr('appLockPinMismatch');
        });
        return;
      }
      setState(() => _busy = true);
      final saved = await _svc.setupPin(
        pin,
        autoLockAfterSec: _selectedAutoLockSec,
        biometricUnlockEnabled: _biometricEnabled,
      );
      if (!mounted) return;
      setState(() {
        _busy = false;
        if (saved) _enteredDigits = '';
      });
      if (saved) {
        if (widget.onCompleted != null) {
          widget.onCompleted!(true);
        }
      } else {
        setState(() {
          _enteredDigits = '';
          _errorText = appTr('appLockPinMismatch');
        });
      }
      return;
    }

    // Unlock mode
    setState(() => _busy = true);
    final res = await _svc.verifyPin(pin);
    if (!mounted) return;
    setState(() {
      _busy = false;
      if (res.unlocked) _enteredDigits = '';
    });

    if (res.unlocked) {
      if (widget.onCompleted != null) {
        widget.onCompleted!(true);
      }
      return;
    }

    setState(() {
      _enteredDigits = '';
      _errorText = res.lockedOut
          ? appTr('appLockLockoutBanner', {'seconds': res.remainingLockoutSec})
          : appTr('appLockWrongPinError', {'remaining': res.remainingAttempts});
    });
  }

  Future<void> _handleBiometricUnlock() async {
    if (_busy) return;
    setState(() {
      _busy = true;
      _errorText = null;
    });
    final res = await _svc.unlockWithBiometric(
      reason: appTr('appLockUnlockSubtitle'),
    );
    if (!mounted) return;
    setState(() => _busy = false);
    if (res.unlocked) {
      if (widget.onCompleted != null) {
        widget.onCompleted!(true);
      }
      return;
    }
    setState(() {
      _errorText = res.lockedOut
          ? appTr('appLockLockoutBanner', {'seconds': res.remainingLockoutSec})
          : (res.errorMessage ?? appTr('appLockUnlockSubtitle'));
    });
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
    final lockedOut = widget.mode == AppLockPinMode.unlock && _svc.isLockedOut;

    final title = widget.mode == AppLockPinMode.setup
        ? appTr('appLockSetupTitle')
        : appTr('appLockUnlockTitle');
    final subtitleText = widget.mode == AppLockPinMode.setup
        ? (_isConfirmingSetup
            ? appTr('appLockConfirmPinHint')
            : appTr('appLockSubtitle'))
        : (widget.subtitle ?? appTr('appLockUnlockSubtitle'));

    return Material(
      key: const Key('app_lock_pin_sheet'),
      color: cs.surface,
      borderRadius: const BorderRadius.vertical(top: Radius.circular(18)),
      child: SafeArea(
        child: SingleChildScrollView(
          padding: EdgeInsets.fromLTRB(
            20,
            16,
            20,
            MediaQuery.of(context).viewInsets.bottom + 20,
          ),
          child: Column(
            mainAxisSize: MainAxisSize.min,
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
                      title,
                      style: TextStyle(
                        fontSize: 16,
                        fontWeight: FontWeight.bold,
                        color: cs.onSurface,
                      ),
                    ),
                  ),
                  if (widget.onCompleted != null)
                    IconButton(
                      key: const Key('app_lock_close_btn'),
                      icon: const Icon(Icons.close, size: 20),
                      onPressed: () => widget.onCompleted!(false),
                    ),
                ],
              ),
              const SizedBox(height: 6),
              Align(
                alignment: Alignment.centerLeft,
                child: Text(
                  subtitleText,
                  style: TextStyle(fontSize: 12.5, color: subtleText),
                ),
              ),
              const SizedBox(height: 16),

              if (lockedOut)
                Container(
                  key: const Key('app_lock_lockout_banner'),
                  width: double.infinity,
                  margin: const EdgeInsets.only(bottom: 14),
                  padding: const EdgeInsets.all(10),
                  decoration: BoxDecoration(
                    color:
                        PacerTheme.riskHigh.withValues(alpha: isDark ? 0.2 : 0.1),
                    borderRadius: BorderRadius.circular(10),
                    border: Border.all(
                      color: PacerTheme.riskHigh.withValues(alpha: 0.45),
                    ),
                  ),
                  child: Row(
                    children: [
                      const Icon(
                        Icons.timer_outlined,
                        size: 18,
                        color: PacerTheme.riskHigh,
                      ),
                      const SizedBox(width: 8),
                      Expanded(
                        child: Text(
                          appTr(
                            'appLockLockoutBanner',
                            {'seconds': _svc.remainingLockoutSec},
                          ),
                          style: const TextStyle(
                            fontSize: 12,
                            fontWeight: FontWeight.w600,
                            color: PacerTheme.riskHigh,
                          ),
                        ),
                      ),
                    ],
                  ),
                ),

              // 6 位圆点进度指示器
              Row(
                key: const Key('app_lock_pin_dots'),
                mainAxisAlignment: MainAxisAlignment.center,
                children: List.generate(AppLockGateService.pinDigits, (idx) {
                  final filled = idx < _enteredDigits.length;
                  return AnimatedContainer(
                    duration: const Duration(milliseconds: 120),
                    margin: const EdgeInsets.symmetric(horizontal: 7),
                    width: 15,
                    height: 15,
                    decoration: BoxDecoration(
                      shape: BoxShape.circle,
                      color: filled ? PacerTheme.primaryBlue : Colors.transparent,
                      border: Border.all(
                        color: filled ? PacerTheme.primaryBlue : borderColor,
                        width: 2,
                      ),
                    ),
                  );
                }),
              ),

              if (_errorText != null) ...[
                const SizedBox(height: 10),
                Text(
                  _errorText!,
                  key: const Key('app_lock_error_text'),
                  textAlign: TextAlign.center,
                  style: const TextStyle(
                    fontSize: 12,
                    fontWeight: FontWeight.w600,
                    color: PacerTheme.riskHigh,
                  ),
                ),
              ],

              if (widget.mode == AppLockPinMode.setup) ...[
                const SizedBox(height: 14),
                Align(
                  alignment: Alignment.centerLeft,
                  child: Text(
                    appTr('appLockAutoLockLabel'),
                    style: TextStyle(
                      fontSize: 12,
                      fontWeight: FontWeight.w600,
                      color: cs.onSurface,
                    ),
                  ),
                ),
                const SizedBox(height: 6),
                Wrap(
                  spacing: 8,
                  runSpacing: 6,
                  children: AppLockGateService.presetAutoLockSeconds.map((sec) {
                    return ChoiceChip(
                      key: Key('app_lock_timeout_chip_$sec'),
                      label: Text(
                        appTr('appLockAutoLockValue', {'seconds': sec}),
                        style: const TextStyle(fontSize: 11.5),
                      ),
                      visualDensity: VisualDensity.compact,
                      selected: _selectedAutoLockSec == sec,
                      onSelected: (_) =>
                          setState(() => _selectedAutoLockSec = sec),
                    );
                  }).toList(),
                ),
                const SizedBox(height: 10),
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
                    key: const Key('app_lock_bio_switch'),
                    dense: true,
                    title: Text(
                      appTr('biometricUnlock'),
                      style: const TextStyle(fontSize: 13),
                    ),
                    value: _biometricEnabled,
                    onChanged: (val) =>
                        setState(() => _biometricEnabled = val),
                  ),
                ),
              ],

              const SizedBox(height: 16),

              // 3x4 纯数字安全键盘（Material 包裹确保水波纹安全）
              _buildKeypadGrid(context, isDark, borderColor, lockedOut),

              if (widget.mode == AppLockPinMode.unlock &&
                  _svc.biometricUnlockEnabled &&
                  !lockedOut) ...[
                const SizedBox(height: 12),
                SizedBox(
                  width: double.infinity,
                  child: OutlinedButton.icon(
                    key: const Key('app_lock_biometric_btn'),
                    onPressed: _busy ? null : _handleBiometricUnlock,
                    icon: const Icon(Icons.fingerprint, size: 18),
                    label: Text(appTr('biometricUnlock')),
                  ),
                ),
              ],
            ],
          ),
        ),
      ),
    );
  }

  Widget _buildKeypadGrid(
    BuildContext context,
    bool isDark,
    Color borderColor,
    bool disabled,
  ) {
    final rows = const [
      ['1', '2', '3'],
      ['4', '5', '6'],
      ['7', '8', '9'],
      ['C', '0', '<'],
    ];

    return Column(
      children: rows.map((row) {
        return Padding(
          padding: const EdgeInsets.only(bottom: 8),
          child: Row(
            children: row.map((label) {
              return Expanded(
                child: Padding(
                  padding: const EdgeInsets.symmetric(horizontal: 4),
                  child: _buildKeyButton(
                    context,
                    label: label,
                    isDark: isDark,
                    borderColor: borderColor,
                    disabled: disabled || _busy,
                  ),
                ),
              );
            }).toList(),
          ),
        );
      }).toList(),
    );
  }

  Widget _buildKeyButton(
    BuildContext context, {
    required String label,
    required bool isDark,
    required Color borderColor,
    required bool disabled,
  }) {
    final cs = Theme.of(context).colorScheme;
    final isClear = label == 'C';
    final isBack = label == '<';
    final btnKey = isClear
        ? const Key('app_lock_key_clear')
        : (isBack
            ? const Key('app_lock_key_backspace')
            : Key('app_lock_key_$label'));

    return Material(
      color: isDark ? const Color(0xFF0F172A) : const Color(0xFFF8FAFC),
      shape: RoundedRectangleBorder(
        borderRadius: BorderRadius.circular(10),
        side: BorderSide(color: borderColor),
      ),
      clipBehavior: Clip.antiAlias,
      child: InkWell(
        key: btnKey,
        onTap: disabled
            ? null
            : () {
                if (isClear) {
                  _onClear();
                } else if (isBack) {
                  _onBackspace();
                } else {
                  _onDigitTap(label);
                }
              },
        child: SizedBox(
          height: 46,
          child: Center(
            child: isBack
                ? Icon(
                    Icons.backspace_outlined,
                    size: 18,
                    color: disabled ? cs.onSurface.withValues(alpha: 0.35) : cs.onSurface,
                  )
                : Text(
                    isClear ? 'CLR' : label,
                    style: TextStyle(
                      fontSize: isClear ? 12.5 : 17,
                      fontWeight: FontWeight.bold,
                      color: disabled
                          ? cs.onSurface.withValues(alpha: 0.35)
                          : cs.onSurface,
                    ),
                  ),
          ),
        ),
      ),
    );
  }
}
