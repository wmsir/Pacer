import 'package:flutter/material.dart';
import 'package:flutter/services.dart';
import '../services/api_service.dart';
import '../theme/pacer_theme.dart';

typedef StepUpStatusLoader = Future<StepUpStatus> Function();
typedef StepUpVerifier = Future<StepUpVerifyResult> Function(
  String actionCode,
  String targetRef, {
  String? totpCode,
  String? passwordFallback,
});

/// 高危操作二次身份核验 (Step-Up MFA) 弹窗，返回已签发的 X-Pacer-Step-Up 令牌
class StepUpMfaDialog extends StatefulWidget {
  final String actionCode;
  final String targetRef;
  final String? actionTitle;
  final String? hintMessage;
  final StepUpStatusLoader? statusLoader;
  final StepUpVerifier? verifier;

  const StepUpMfaDialog({
    super.key,
    required this.actionCode,
    required this.targetRef,
    this.actionTitle,
    this.hintMessage,
    this.statusLoader,
    this.verifier,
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
  bool _loadingStatus = true;
  bool _submitting = false;
  bool _usePasswordFallback = false;
  bool _obscurePassword = true;
  String? _errorText;

  @override
  void initState() {
    super.initState();
    _loadStatus();
  }

  Future<void> _loadStatus() async {
    setState(() {
      _loadingStatus = true;
      _errorText = null;
    });
    try {
      final loader = widget.statusLoader ?? ApiService().fetchStepUpStatus;
      final status = await loader();
      if (!mounted) return;
      setState(() {
        _status = status;
        _usePasswordFallback =
            !status.userTotpEnabled && status.allowPasswordFallback;
        _loadingStatus = false;
      });
    } catch (_) {
      if (!mounted) return;
      setState(() {
        // 状态拉取失败时默认允许用户选择动态口令或密码回退尝试提交，由服务端最终裁决
        _status = const StepUpStatus(
          stepUpMfaEnabled: true,
          allowPasswordFallback: true,
          userTotpEnabled: true,
        );
        _usePasswordFallback = false;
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

  Future<void> _submit() async {
    final totp = _totpController.text.trim();
    final password = _passwordController.text.trim();

    if (_usePasswordFallback) {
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
        totpCode: _usePasswordFallback ? null : totp,
        passwordFallback: _usePasswordFallback ? password : null,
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
        width: 360,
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
              const SizedBox(height: 14),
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
                        Icon(Icons.gpp_maybe_outlined,
                            size: 18, color: PacerTheme.riskHigh),
                        SizedBox(width: 8),
                        Expanded(
                          child: Text(
                            '当前组织已禁用密码回退核验，且账号尚未绑定 2FA 动态口令验证器。请先在安全设置中完成绑定后再执行高危操作。',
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
                if (!_status.userTotpEnabled && _status.allowPasswordFallback)
                  Padding(
                    padding: const EdgeInsets.only(bottom: 12),
                    child: SegmentedButton<bool>(
                      segments: const [
                        ButtonSegment<bool>(
                          value: true,
                          icon: Icon(Icons.password_outlined, size: 16),
                          label: Text('密码回退核验', style: TextStyle(fontSize: 12)),
                        ),
                        ButtonSegment<bool>(
                          value: false,
                          icon: Icon(Icons.phonelink_lock_outlined, size: 16),
                          label: Text('动态口令', style: TextStyle(fontSize: 12)),
                        ),
                      ],
                      selected: {_usePasswordFallback},
                      onSelectionChanged: _submitting
                          ? null
                          : (selection) {
                              setState(() {
                                _usePasswordFallback = selection.first;
                                _errorText = null;
                              });
                            },
                    ),
                  ),
                if (_usePasswordFallback) ...[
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
                        onPressed: () =>
                            setState(() => _obscurePassword = !_obscurePassword),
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
          child: const Text('取消'),
        ),
        ElevatedButton.icon(
          key: const Key('step_up_submit_button'),
          onPressed: (_loadingStatus || _submitting || _status.requiresTotpBinding)
              ? null
              : _submit,
          icon: _submitting
              ? const SizedBox(
                  width: 16,
                  height: 16,
                  child: CircularProgressIndicator(
                    strokeWidth: 2,
                    color: Colors.white,
                  ),
                )
              : const Icon(Icons.check_circle_outline, size: 18),
          label: Text(_submitting ? '核验中...' : '核验并继续'),
        ),
      ],
    );
  }
}
