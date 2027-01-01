import 'package:flutter/material.dart';
import 'package:flutter/services.dart';
import '../l10n/app_localizations.dart';
import '../services/api_service.dart';
import '../services/biometric_passkey_service.dart';
import '../theme/pacer_theme.dart';

typedef StepUpStatusLoader = Future<StepUpStatus> Function();
typedef StepUpVerifier = Future<StepUpVerifyResult> Function(
  String actionCode,
  String targetRef, {
  String? totpCode,
  String? passwordFallback,
});

/// 支持的二次身份核验方式
enum StepUpAuthMethod {
  biometric,
  passkey,
  totp,
  password,
}

/// 高危操作二次身份核验 (Step-Up MFA) 弹窗：
/// 支持「指纹 / 面容生物核验」「通行密钥核验」「动态口令 (TOTP)」及受控密码回退，
/// 当设备不支持生物识别或通行密钥时自动平滑回退至 6 位动态口令 (TOTP)。
class StepUpMfaDialog extends StatefulWidget {
  final String actionCode;
  final String targetRef;
  final String? actionTitle;
  final String? hintMessage;
  final StepUpStatusLoader? statusLoader;
  final StepUpVerifier? verifier;
  final BiometricPasskeyService? biometricPasskeyService;
  final StepUpAuthMethod? initialMethod;

  const StepUpMfaDialog({
    super.key,
    required this.actionCode,
    required this.targetRef,
    this.actionTitle,
    this.hintMessage,
    this.statusLoader,
    this.verifier,
    this.biometricPasskeyService,
    this.initialMethod,
  });

  /// 判断错误是否为 A0428 二次身份核验拦截
  static bool isStepUpRequiredError(Object? error) =>
      ApiException.isStepUpMfaError(error);

  /// 弹出二次身份核验对话框，核验通过后返回 X-Pacer-Step-Up 短期令牌；取消返回 null
  static Future<String?> show(
    BuildContext context, {
    required String actionCode,
    required String targetRef,
    String? actionTitle,
    String? hintMessage,
    StepUpStatusLoader? statusLoader,
    StepUpVerifier? verifier,
    BiometricPasskeyService? biometricPasskeyService,
    StepUpAuthMethod? initialMethod,
  }) {
    return showDialog<String>(
      context: context,
      barrierDismissible: false,
      builder: (_) => StepUpMfaDialog(
        actionCode: actionCode,
        targetRef: targetRef,
        actionTitle: actionTitle,
        hintMessage: hintMessage,
        statusLoader: statusLoader,
        verifier: verifier,
        biometricPasskeyService: biometricPasskeyService,
        initialMethod: initialMethod,
      ),
    );
  }

  @override
  State<StepUpMfaDialog> createState() => _StepUpMfaDialogState();
}

class _StepUpMfaDialogState extends State<StepUpMfaDialog> {
  final TextEditingController _totpController = TextEditingController();
  final TextEditingController _passwordController = TextEditingController();

  StepUpStatus _status = const StepUpStatus();
  StepUpAuthMethod _selectedMethod = StepUpAuthMethod.totp;
  bool _loadingStatus = true;
  bool _submitting = false;
  bool _obscurePassword = true;
  String? _errorText;
  String? _fallbackNotice;

  BiometricPasskeyService get _bioPasskeyService =>
      widget.biometricPasskeyService ?? const BiometricPasskeyService();

  @override
  void initState() {
    super.initState();
    _loadStatus();
  }

  Future<void> _loadStatus() async {
    setState(() {
      _loadingStatus = true;
      _errorText = null;
      _fallbackNotice = null;
    });
    try {
      final loader = widget.statusLoader ?? ApiService().fetchStepUpStatus;
      final status = await loader();
      if (!mounted) return;
      final defaultMethod = widget.initialMethod ??
          ((!status.userTotpEnabled && status.allowPasswordFallback)
              ? StepUpAuthMethod.password
              : StepUpAuthMethod.totp);
      setState(() {
        _status = status;
        _selectedMethod = defaultMethod;
        _loadingStatus = false;
      });
    } catch (_) {
      if (!mounted) return;
      setState(() {
        _status = const StepUpStatus(
          stepUpMfaEnabled: true,
          allowPasswordFallback: true,
          userTotpEnabled: true,
        );
        _selectedMethod = widget.initialMethod ?? StepUpAuthMethod.totp;
        _loadingStatus = false;
      });
    }
  }

  @override
  void dispose() {
    _totpController.dispose();
    _passwordController.dispose();
    super.dispose();
  }

  void _selectMethod(StepUpAuthMethod method) {
    if (_submitting) return;
    setState(() {
      _selectedMethod = method;
      _errorText = null;
      if (method != StepUpAuthMethod.totp) {
        _fallbackNotice = null;
      }
    });
  }

  Future<void> _submitBiometric() async {
    setState(() {
      _submitting = true;
      _errorText = null;
      _fallbackNotice = null;
    });
    try {
      final result = await _bioPasskeyService.performBiometricStepUp(
        actionCode: widget.actionCode,
        targetRef: widget.targetRef,
        reason: widget.actionTitle ?? '请通过指纹或面容完成高危操作二次核验',
      );
      if (!mounted) return;
      if (result.stepUpToken.isEmpty) {
        setState(() {
          _submitting = false;
          _errorText = '核验服务未返回有效令牌，请重试或切换动态口令';
        });
        return;
      }
      Navigator.of(context).pop(result.stepUpToken);
    } on BiometricFallbackToTotpException catch (e) {
      if (!mounted) return;
      setState(() {
        _submitting = false;
        if (e.cancelled) {
          _errorText = e.message;
        } else {
          _selectedMethod = StepUpAuthMethod.totp;
          _fallbackNotice = e.message.isNotEmpty
              ? e.message
              : appTr('stepUpFallbackTotpNotice');
        }
      });
    } on ApiException catch (e) {
      if (!mounted) return;
      setState(() {
        _submitting = false;
        _errorText = e.message;
      });
    } catch (e) {
      if (!mounted) return;
      setState(() {
        _submitting = false;
        _selectedMethod = StepUpAuthMethod.totp;
        _fallbackNotice = '${appTr('stepUpFallbackTotpNotice')} ($e)';
      });
    }
  }

  Future<void> _submitPasskey() async {
    setState(() {
      _submitting = true;
      _errorText = null;
      _fallbackNotice = null;
    });
    try {
      final result = await _bioPasskeyService.performPasskeyStepUp(
        actionCode: widget.actionCode,
        targetRef: widget.targetRef,
      );
      if (!mounted) return;
      if (result.stepUpToken.isEmpty) {
        setState(() {
          _submitting = false;
          _errorText = '通行密钥核验未返回有效令牌，请重试';
        });
        return;
      }
      Navigator.of(context).pop(result.stepUpToken);
    } on BiometricFallbackToTotpException catch (e) {
      if (!mounted) return;
      setState(() {
        _submitting = false;
        if (e.cancelled) {
          _errorText = e.message;
        } else {
          _selectedMethod = StepUpAuthMethod.totp;
          _fallbackNotice = e.message.isNotEmpty
              ? e.message
              : appTr('stepUpFallbackTotpNotice');
        }
      });
    } on ApiException catch (e) {
      if (!mounted) return;
      setState(() {
        _submitting = false;
        _errorText = e.message;
      });
    } catch (e) {
      if (!mounted) return;
      setState(() {
        _submitting = false;
        _selectedMethod = StepUpAuthMethod.totp;
        _fallbackNotice = '${appTr('stepUpFallbackTotpNotice')} ($e)';
      });
    }
  }

  Future<void> _submit() async {
    if (_selectedMethod == StepUpAuthMethod.biometric) {
      await _submitBiometric();
      return;
    }
    if (_selectedMethod == StepUpAuthMethod.passkey) {
      await _submitPasskey();
      return;
    }

    final totp = _totpController.text.trim();
    final password = _passwordController.text.trim();
    final usePassword = _selectedMethod == StepUpAuthMethod.password;

    if (usePassword) {
      if (password.isEmpty) {
        setState(() => _errorText = '请输入当前登录密码完成二次身份核验');
        return;
      }
    } else {
      if (totp.length < 6) {
        setState(() => _errorText = '请输入 6 位动态口令验证码或应急恢复码');
        return;
      }
    }

    setState(() {
      _submitting = true;
      _errorText = null;
    });

    try {
      final verifier = widget.verifier ?? ApiService().verifyStepUpMfa;
      final result = await verifier(
        widget.actionCode,
        widget.targetRef,
        totpCode: usePassword ? null : totp,
        passwordFallback: usePassword ? password : null,
      );
      if (!mounted) return;
      if (result.stepUpToken.isEmpty) {
        setState(() {
          _submitting = false;
          _errorText = '核验服务未返回有效令牌，请重试';
        });
        return;
      }
      Navigator.of(context).pop(result.stepUpToken);
    } on ApiException catch (e) {
      if (!mounted) return;
      setState(() {
        _submitting = false;
        _errorText = e.message;
      });
    } catch (e) {
      if (!mounted) return;
      setState(() {
        _submitting = false;
        _errorText = '二次身份核验失败，请检查验证码或网络状态：$e';
      });
    }
  }

  bool get _canSubmit {
    if (_loadingStatus || _submitting) return false;
    if (_selectedMethod == StepUpAuthMethod.biometric ||
        _selectedMethod == StepUpAuthMethod.passkey) {
      return true;
    }
    return !_status.requiresTotpBinding;
  }

  String get _submitButtonLabel {
    if (_submitting) return '核验中...';
    switch (_selectedMethod) {
      case StepUpAuthMethod.biometric:
        return appTr('stepUpBiometricAction');
      case StepUpAuthMethod.passkey:
        return appTr('stepUpPasskeyAction');
      case StepUpAuthMethod.totp:
      case StepUpAuthMethod.password:
        return '核验并继续';
    }
  }

  @override
  Widget build(BuildContext context) {
    final colorScheme = Theme.of(context).colorScheme;
    final ttlMin = (_status.ttlSeconds / 60).ceil();

    return AlertDialog(
      shape: RoundedRectangleBorder(borderRadius: BorderRadius.circular(18)),
      titlePadding: const EdgeInsets.fromLTRB(20, 20, 20, 10),
      contentPadding: const EdgeInsets.fromLTRB(20, 4, 20, 16),
      title: Row(
        children: [
          Container(
            padding: const EdgeInsets.all(8),
            decoration: BoxDecoration(
              color: PacerTheme.primaryBlue.withValues(alpha: 0.12),
              borderRadius: BorderRadius.circular(10),
            ),
            child: const Icon(
              Icons.verified_user_outlined,
              color: PacerTheme.primaryBlue,
              size: 22,
            ),
          ),
          const SizedBox(width: 12),
          const Expanded(
            child: Column(
              crossAxisAlignment: CrossAxisAlignment.start,
              children: [
                Text(
                  '高危操作二次身份核验',
                  style: TextStyle(fontSize: 16, fontWeight: FontWeight.bold),
                ),
                SizedBox(height: 2),
                Text(
                  '合规安全策略拦截 (A0428)',
                  style: TextStyle(
                    fontSize: 11.5,
                    fontWeight: FontWeight.w500,
                    color: Color(0xFF64748B),
                  ),
                ),
              ],
            ),
          ),
        ],
      ),
      content: SizedBox(
        width: 380,
        child: SingleChildScrollView(
          child: Column(
            mainAxisSize: MainAxisSize.min,
            crossAxisAlignment: CrossAxisAlignment.start,
            children: [
              Container(
                width: double.infinity,
                padding: const EdgeInsets.all(10),
                decoration: BoxDecoration(
                  color: const Color(0xFFFFFBEB),
                  borderRadius: BorderRadius.circular(10),
                  border: Border.all(color: const Color(0xFFFDE68A)),
                ),
                child: Column(
                  crossAxisAlignment: CrossAxisAlignment.start,
                  children: [
                    Text(
                      widget.actionTitle ?? '当前变更属于高危操作，需要再次核验操作人身份',
                      style: const TextStyle(
                        fontSize: 12.5,
                        fontWeight: FontWeight.w600,
                        color: Color(0xFF92400E),
                      ),
                    ),
                    const SizedBox(height: 4),
                    Text(
                      widget.hintMessage ??
                          '验证通过后将签发短期核验令牌（有效期约 $ttlMin 分钟）并自动继续原操作。',
                      style: const TextStyle(
                        fontSize: 11.5,
                        color: Color(0xFFB45309),
                        height: 1.35,
                      ),
                    ),
                  ],
                ),
              ),
              const SizedBox(height: 12),
              if (_loadingStatus)
                const Padding(
                  padding: EdgeInsets.symmetric(vertical: 20),
                  child: Center(
                    child: SizedBox(
                      width: 24,
                      height: 24,
                      child: CircularProgressIndicator(strokeWidth: 2.5),
                    ),
                  ),
                )
              else ...[
                // 核验方式选择器：指纹/面容生物核验 · 通行密钥核验 · 动态口令 (TOTP) [· 密码回退]
                Wrap(
                  spacing: 6,
                  runSpacing: 6,
                  children: [
                    ChoiceChip(
                      key: const Key('step_up_method_biometric'),
                      avatar: const Icon(Icons.fingerprint, size: 16),
                      label: Text(
                        appTr('stepUpMethodBiometric'),
                        style: const TextStyle(fontSize: 11.5),
                      ),
                      visualDensity: VisualDensity.compact,
                      selected: _selectedMethod == StepUpAuthMethod.biometric,
                      onSelected: _submitting
                          ? null
                          : (_) => _selectMethod(StepUpAuthMethod.biometric),
                    ),
                    ChoiceChip(
                      key: const Key('step_up_method_passkey'),
                      avatar: const Icon(Icons.key_outlined, size: 16),
                      label: Text(
                        appTr('stepUpMethodPasskey'),
                        style: const TextStyle(fontSize: 11.5),
                      ),
                      visualDensity: VisualDensity.compact,
                      selected: _selectedMethod == StepUpAuthMethod.passkey,
                      onSelected: _submitting
                          ? null
                          : (_) => _selectMethod(StepUpAuthMethod.passkey),
                    ),
                    ChoiceChip(
                      key: const Key('step_up_method_totp'),
                      avatar: const Icon(Icons.phonelink_lock_outlined, size: 16),
                      label: Text(
                        appTr('stepUpMethodTotp'),
                        style: const TextStyle(fontSize: 11.5),
                      ),
                      visualDensity: VisualDensity.compact,
                      selected: _selectedMethod == StepUpAuthMethod.totp,
                      onSelected: _submitting
                          ? null
                          : (_) => _selectMethod(StepUpAuthMethod.totp),
                    ),
                    if (!_status.userTotpEnabled && _status.allowPasswordFallback)
                      ChoiceChip(
                        key: const Key('step_up_method_password'),
                        avatar: const Icon(Icons.password_outlined, size: 16),
                        label: const Text(
                          '密码回退核验',
                          style: TextStyle(fontSize: 11.5),
                        ),
                        visualDensity: VisualDensity.compact,
                        selected: _selectedMethod == StepUpAuthMethod.password,
                        onSelected: _submitting
                            ? null
                            : (_) => _selectMethod(StepUpAuthMethod.password),
                      ),
                  ],
                ),
                const SizedBox(height: 12),

                if (_fallbackNotice != null && _fallbackNotice!.isNotEmpty) ...[
                  Container(
                    key: const Key('step_up_fallback_notice'),
                    width: double.infinity,
                    margin: const EdgeInsets.only(bottom: 10),
                    padding: const EdgeInsets.all(10),
                    decoration: BoxDecoration(
                      color: const Color(0xFFFFFBEB),
                      borderRadius: BorderRadius.circular(8),
                      border: Border.all(color: const Color(0xFFF59E0B)),
                    ),
                    child: Row(
                      crossAxisAlignment: CrossAxisAlignment.start,
                      children: [
                        const Icon(
                          Icons.info_outline,
                          size: 16,
                          color: Color(0xFFD97706),
                        ),
                        const SizedBox(width: 8),
                        Expanded(
                          child: Text(
                            _fallbackNotice!,
                            style: const TextStyle(
                              fontSize: 11.5,
                              color: Color(0xFF92400E),
                              height: 1.35,
                            ),
                          ),
                        ),
                      ],
                    ),
                  ),
                ],

                if (_selectedMethod == StepUpAuthMethod.biometric) ...[
                  Container(
                    key: const Key('step_up_biometric_panel'),
                    width: double.infinity,
                    padding: const EdgeInsets.all(14),
                    decoration: BoxDecoration(
                      color: PacerTheme.primaryBlue.withValues(alpha: 0.06),
                      borderRadius: BorderRadius.circular(12),
                      border: Border.all(
                        color: PacerTheme.primaryBlue.withValues(alpha: 0.22),
                      ),
                    ),
                    child: Column(
                      children: [
                        const Icon(
                          Icons.fingerprint,
                          size: 40,
                          color: PacerTheme.primaryBlue,
                        ),
                        const SizedBox(height: 8),
                        Text(
                          appTr('stepUpMethodBiometric'),
                          style: TextStyle(
                            fontSize: 13.5,
                            fontWeight: FontWeight.bold,
                            color: colorScheme.onSurface,
                          ),
                        ),
                        const SizedBox(height: 4),
                        const Text(
                          '调用本机指纹或面容安全模块完成即时人机核验；若当前设备未启用生物识别，将自动回退至 6 位动态口令。',
                          textAlign: TextAlign.center,
                          style: TextStyle(
                            fontSize: 11.5,
                            color: Color(0xFF64748B),
                            height: 1.4,
                          ),
                        ),
                      ],
                    ),
                  ),
                ] else if (_selectedMethod == StepUpAuthMethod.passkey) ...[
                  Container(
                    key: const Key('step_up_passkey_panel'),
                    width: double.infinity,
                    padding: const EdgeInsets.all(14),
                    decoration: BoxDecoration(
                      color: PacerTheme.accentCyan.withValues(alpha: 0.08),
                      borderRadius: BorderRadius.circular(12),
                      border: Border.all(
                        color: PacerTheme.accentCyan.withValues(alpha: 0.26),
                      ),
                    ),
                    child: Column(
                      children: [
                        const Icon(
                          Icons.security_outlined,
                          size: 38,
                          color: PacerTheme.accentCyan,
                        ),
                        const SizedBox(height: 8),
                        Text(
                          appTr('stepUpMethodPasskey'),
                          style: TextStyle(
                            fontSize: 13.5,
                            fontWeight: FontWeight.bold,
                            color: colorScheme.onSurface,
                          ),
                        ),
                        const SizedBox(height: 4),
                        const Text(
                          '向服务端申请一次性挑战随机数并由设备硬件通行密钥完成私钥签名；若设备无可用通行密钥，将自动切换至 6 位动态口令。',
                          textAlign: TextAlign.center,
                          style: TextStyle(
                            fontSize: 11.5,
                            color: Color(0xFF64748B),
                            height: 1.4,
                          ),
                        ),
                      ],
                    ),
                  ),
                ] else ...[
                  if (_status.requiresTotpBinding)
                    Container(
                      width: double.infinity,
                      margin: const EdgeInsets.only(bottom: 12),
                      padding: const EdgeInsets.all(10),
                      decoration: BoxDecoration(
                        color: const Color(0xFFFEF2F2),
                        borderRadius: BorderRadius.circular(10),
                        border: Border.all(color: const Color(0xFFFECACA)),
                      ),
                      child: const Row(
                        crossAxisAlignment: CrossAxisAlignment.start,
                        children: [
                          Icon(
                            Icons.gpp_maybe_outlined,
                            size: 18,
                            color: PacerTheme.riskHigh,
                          ),
                          SizedBox(width: 8),
                          Expanded(
                            child: Text(
                              '当前组织已禁用密码回退核验，且账号尚未绑定 2FA 动态口令验证器。请先完成绑定或使用通行密钥核验。',
                              style: TextStyle(
                                fontSize: 12,
                                color: PacerTheme.riskHigh,
                                height: 1.35,
                              ),
                            ),
                          ),
                        ],
                      ),
                    ),
                  if (_selectedMethod == StepUpAuthMethod.password) ...[
                    Text(
                      '当前登录密码',
                      style: TextStyle(
                        fontSize: 12.5,
                        fontWeight: FontWeight.w600,
                        color: colorScheme.onSurface,
                      ),
                    ),
                    const SizedBox(height: 6),
                    TextField(
                      key: const Key('step_up_password_field'),
                      controller: _passwordController,
                      obscureText: _obscurePassword,
                      enabled: !_submitting,
                      textInputAction: TextInputAction.done,
                      onSubmitted: (_) => _submit(),
                      decoration: InputDecoration(
                        hintText: '输入当前审批账号登录密码',
                        hintStyle: const TextStyle(fontSize: 12.5),
                        prefixIcon: const Icon(Icons.lock_outline, size: 18),
                        suffixIcon: IconButton(
                          icon: Icon(
                            _obscurePassword
                                ? Icons.visibility_off_outlined
                                : Icons.visibility_outlined,
                            size: 18,
                          ),
                          onPressed: () => setState(
                            () => _obscurePassword = !_obscurePassword,
                          ),
                        ),
                      ),
                    ),
                  ] else ...[
                    Text(
                      '6 位动态口令 (TOTP)',
                      style: TextStyle(
                        fontSize: 12.5,
                        fontWeight: FontWeight.w600,
                        color: colorScheme.onSurface,
                      ),
                    ),
                    const SizedBox(height: 6),
                    TextField(
                      key: const Key('step_up_totp_field'),
                      controller: _totpController,
                      enabled: !_submitting,
                      keyboardType: TextInputType.number,
                      maxLength: 8,
                      inputFormatters: [
                        FilteringTextInputFormatter.allow(RegExp(r'[0-9A-Za-z-]')),
                      ],
                      textInputAction: TextInputAction.done,
                      onSubmitted: (_) => _submit(),
                      style: const TextStyle(
                        fontSize: 18,
                        fontWeight: FontWeight.bold,
                        letterSpacing: 4,
                        fontFamily: 'monospace',
                      ),
                      decoration: const InputDecoration(
                        counterText: '',
                        hintText: '000000',
                        hintStyle: TextStyle(
                          fontSize: 16,
                          letterSpacing: 4,
                          color: Color(0xFF94A3B8),
                        ),
                        prefixIcon: Icon(Icons.pin_outlined, size: 18),
                      ),
                    ),
                    const SizedBox(height: 4),
                    const Text(
                      '请打开身份验证器查看当前 6 位动态口令，或输入一次性应急恢复码。',
                      style: TextStyle(fontSize: 11, color: Color(0xFF64748B)),
                    ),
                  ],
                ],
                if (_errorText != null && _errorText!.isNotEmpty) ...[
                  const SizedBox(height: 10),
                  Container(
                    width: double.infinity,
                    padding: const EdgeInsets.symmetric(
                      horizontal: 10,
                      vertical: 8,
                    ),
                    decoration: BoxDecoration(
                      color: const Color(0xFFFEF2F2),
                      borderRadius: BorderRadius.circular(8),
                      border: Border.all(color: const Color(0xFFFECACA)),
                    ),
                    child: Text(
                      _errorText!,
                      style: const TextStyle(
                        fontSize: 12,
                        color: PacerTheme.riskHigh,
                      ),
                    ),
                  ),
                ],
              ],
            ],
          ),
        ),
      ),
      actions: [
        TextButton(
          onPressed: _submitting ? null : () => Navigator.of(context).pop(null),
          child: Text(appTr('cancel')),
        ),
        ElevatedButton.icon(
          key: const Key('step_up_submit_button'),
          onPressed: _canSubmit ? _submit : null,
          icon: _submitting
              ? const SizedBox(
                  width: 16,
                  height: 16,
                  child: CircularProgressIndicator(
                    strokeWidth: 2,
                    color: Colors.white,
                  ),
                )
              : Icon(
                  _selectedMethod == StepUpAuthMethod.biometric
                      ? Icons.fingerprint
                      : (_selectedMethod == StepUpAuthMethod.passkey
                          ? Icons.key_outlined
                          : Icons.check_circle_outline),
                  size: 18,
                ),
          label: Text(_submitButtonLabel),
        ),
      ],
    );
  }
}
