import 'package:flutter/services.dart';
import 'api_service.dart';

/// 平台生物识别与通行密钥能力探测结果
class BiometricPasskeyCapabilities {
  final bool biometricsAvailable;
  final bool passkeyAvailable;
  final String biometricType; // fingerprint | face | iris | none
  final String? unavailableReason;

  const BiometricPasskeyCapabilities({
    this.biometricsAvailable = false,
    this.passkeyAvailable = false,
    this.biometricType = 'none',
    this.unavailableReason,
  });

  bool get shouldFallbackToTotp => !biometricsAvailable && !passkeyAvailable;

  factory BiometricPasskeyCapabilities.fromChannelMap(Map<dynamic, dynamic> map) {
    return BiometricPasskeyCapabilities(
      biometricsAvailable: map['biometricsAvailable'] == true ||
          map['available'] == true ||
          map['canCheckBiometrics'] == true,
      passkeyAvailable: map['passkeyAvailable'] == true ||
          map['passkeySupported'] == true,
      biometricType: (map['biometricType'] ?? 'none').toString(),
      unavailableReason: map['reason']?.toString(),
    );
  }
}

/// 生物识别调用结果
class BiometricAuthResult {
  final bool authenticated;
  final bool fallbackToTotp;
  final bool cancelled;
  final String? proofToken;
  final String? stepUpToken;
  final Map<String, dynamic>? passkeyAssertion;
  final String? errorMessage;

  const BiometricAuthResult({
    required this.authenticated,
    this.fallbackToTotp = false,
    this.cancelled = false,
    this.proofToken,
    this.stepUpToken,
    this.passkeyAssertion,
    this.errorMessage,
  });
}

/// 通行密钥断言挑战选项（/api/v1/auth/passkey/assertion/options）
class PasskeyAssertionOptions {
  final String challenge;
  final String rpId;
  final int timeoutMs;
  final String userVerification;
  final String? challengeId;
  final List<String> allowCredentialIds;

  const PasskeyAssertionOptions({
    required this.challenge,
    required this.rpId,
    this.timeoutMs = 60000,
    this.userVerification = 'required',
    this.challengeId,
    this.allowCredentialIds = const [],
  });

  Map<String, dynamic> toChannelArgs() {
    return <String, dynamic>{
      'challenge': challenge,
      'rpId': rpId,
      'timeoutMs': timeoutMs,
      'userVerification': userVerification,
      if (challengeId != null) 'challengeId': challengeId,
      'allowCredentialIds': allowCredentialIds,
    };
  }

  factory PasskeyAssertionOptions.fromJson(Map<String, dynamic> json) {
    final publicKey = json['publicKey'] is Map
        ? Map<String, dynamic>.from(json['publicKey'] as Map)
        : json;
    final rawAllow = publicKey['allowCredentials'] ?? json['allowCredentials'];
    final ids = <String>[];
    if (rawAllow is List) {
      for (final item in rawAllow) {
        if (item is String && item.trim().isNotEmpty) {
          ids.add(item.trim());
        } else if (item is Map && item['id'] != null) {
          final idStr = item['id'].toString().trim();
          if (idStr.isNotEmpty) ids.add(idStr);
        }
      }
    }
    final timeout = publicKey['timeout'] ?? publicKey['timeoutMs'] ?? 60000;
    return PasskeyAssertionOptions(
      challenge: (publicKey['challenge'] ?? json['challenge'] ?? '').toString(),
      rpId: (publicKey['rpId'] ?? json['rpId'] ?? 'localhost').toString(),
      timeoutMs: timeout is int
          ? timeout
          : int.tryParse(timeout.toString()) ?? 60000,
      userVerification:
          (publicKey['userVerification'] ?? 'required').toString(),
      challengeId: (json['challengeId'] ?? json['sessionId'])?.toString(),
      allowCredentialIds: ids,
    );
  }
}

/// 当平台生物识别或通行密钥不可用时抛出的受控异常，引导 UI 平滑回退至 6 位动态口令 (TOTP)
class BiometricFallbackToTotpException implements Exception {
  final String message;
  final bool cancelled;

  const BiometricFallbackToTotpException(
    this.message, {
    this.cancelled = false,
  });

  @override
  String toString() => message;
}

typedef PasskeyOptionsFetcher = Future<Map<String, dynamic>> Function({
  required String actionCode,
  required String targetRef,
});

typedef PasskeyAssertionVerifier = Future<StepUpVerifyResult> Function({
  required String actionCode,
  required String targetRef,
  required Map<String, dynamic> assertion,
});

typedef BiometricStepUpVerifier = Future<StepUpVerifyResult> Function({
  required String actionCode,
  required String targetRef,
  required String biometricProof,
});

/// 移动端生物识别与通行密钥 Step-Up 二次核验服务
/// 通过原生 MethodChannel('cn.fwpt.pacer/biometrics') 调用设备生物识别/通行密钥，
/// 并在设备不支持或未注册凭证时平滑回退至 6 位动态口令 (TOTP)。
class BiometricPasskeyService {
  static const String channelName = 'cn.fwpt.pacer/biometrics';
  static const MethodChannel defaultChannel = MethodChannel(channelName);

  final MethodChannel _channel;
  final PasskeyOptionsFetcher? _optionsFetcher;
  final PasskeyAssertionVerifier? _assertionVerifier;
  final BiometricStepUpVerifier? _biometricVerifier;

  const BiometricPasskeyService({
    MethodChannel channel = defaultChannel,
    PasskeyOptionsFetcher? optionsFetcher,
    PasskeyAssertionVerifier? assertionVerifier,
    BiometricStepUpVerifier? biometricVerifier,
  })  : _channel = channel,
        _optionsFetcher = optionsFetcher,
        _assertionVerifier = assertionVerifier,
        _biometricVerifier = biometricVerifier;

  /// 查询设备生物识别与通行密钥支持情况（遇到 MissingPluginException 自动回退）
  Future<BiometricPasskeyCapabilities> checkCapabilities() async {
    try {
      final raw = await _channel.invokeMethod<dynamic>('checkCapabilities');
      if (raw is Map) {
        return BiometricPasskeyCapabilities.fromChannelMap(raw);
      }
      if (raw is bool) {
        return BiometricPasskeyCapabilities(
          biometricsAvailable: raw,
          passkeyAvailable: false,
          biometricType: raw ? 'fingerprint' : 'none',
        );
      }
      return const BiometricPasskeyCapabilities(
        biometricsAvailable: false,
        passkeyAvailable: false,
        unavailableReason: '当前设备未提供生物识别能力',
      );
    } on MissingPluginException {
      return const BiometricPasskeyCapabilities(
        biometricsAvailable: false,
        passkeyAvailable: false,
        unavailableReason: '当前平台暂未接入原生生物识别通道，请使用动态口令 (TOTP)',
      );
    } on PlatformException catch (e) {
      return BiometricPasskeyCapabilities(
        biometricsAvailable: false,
        passkeyAvailable: false,
        unavailableReason: e.message ?? '生物识别能力探测失败',
      );
    }
  }

  /// 调用原生指纹/面容弹窗完成本地人机核验
  Future<BiometricAuthResult> authenticateBiometric({
    required String reason,
    required String actionCode,
    required String targetRef,
  }) async {
    try {
      final raw = await _channel.invokeMethod<dynamic>(
        'authenticateBiometric',
        <String, dynamic>{
          'reason': reason,
          'actionCode': actionCode,
          'targetRef': targetRef,
        },
      );

      if (raw is bool) {
        return BiometricAuthResult(
          authenticated: raw,
          fallbackToTotp: !raw,
          errorMessage: raw ? null : '生物核验未通过，请切换动态口令 (TOTP)',
        );
      }

      if (raw is Map) {
        final ok = raw['authenticated'] == true || raw['success'] == true;
        final cancelled = raw['cancelled'] == true;
        final fallback = raw['fallbackToTotp'] == true || !ok;
        final assertion = raw['assertion'] is Map
            ? Map<String, dynamic>.from(raw['assertion'] as Map)
            : null;
        return BiometricAuthResult(
          authenticated: ok,
          fallbackToTotp: fallback,
          cancelled: cancelled,
          proofToken: (raw['proofToken'] ?? raw['biometricProof'])?.toString(),
          stepUpToken: raw['stepUpToken']?.toString(),
          passkeyAssertion: assertion,
          errorMessage: raw['message']?.toString(),
        );
      }

      return const BiometricAuthResult(
        authenticated: false,
        fallbackToTotp: true,
        errorMessage: '未收到有效的生物识别回执，已切换至动态口令 (TOTP)',
      );
    } on MissingPluginException {
      return const BiometricAuthResult(
        authenticated: false,
        fallbackToTotp: true,
        errorMessage: '当前设备暂不支持生物识别，已自动回退至 6 位动态口令 (TOTP)',
      );
    } on PlatformException catch (e) {
      final code = e.code.toUpperCase();
      final isCancelled = code == 'CANCELLED' || code == 'USER_CANCEL';
      return BiometricAuthResult(
        authenticated: false,
        fallbackToTotp: !isCancelled,
        cancelled: isCancelled,
        errorMessage: e.message ??
            (isCancelled
                ? '已取消生物核验'
                : '当前设备生物识别不可用，请使用动态口令 (TOTP)'),
      );
    }
  }

  /// 完整执行「指纹 / 面容生物核验 -> 签发 X-Pacer-Step-Up 令牌」流程
  Future<StepUpVerifyResult> performBiometricStepUp({
    required String actionCode,
    required String targetRef,
    String reason = '请通过指纹或面容验证操作人身份以放行高危操作',
  }) async {
    final auth = await authenticateBiometric(
      reason: reason,
      actionCode: actionCode,
      targetRef: targetRef,
    );

    if (!auth.authenticated) {
      throw BiometricFallbackToTotpException(
        auth.errorMessage ?? '生物识别不可用，已回退至动态口令 (TOTP)',
        cancelled: auth.cancelled,
      );
    }

    if (auth.stepUpToken != null && auth.stepUpToken!.trim().isNotEmpty) {
      return StepUpVerifyResult(
        stepUpToken: auth.stepUpToken!.trim(),
        actionCode: actionCode,
        targetRef: targetRef,
        verifyMethod: 'BIOMETRIC',
      );
    }

    if (auth.passkeyAssertion != null) {
      return verifyPasskeyAssertion(
        actionCode: actionCode,
        targetRef: targetRef,
        assertion: auth.passkeyAssertion!,
      );
    }

    final proof = (auth.proofToken != null && auth.proofToken!.trim().isNotEmpty)
        ? auth.proofToken!.trim()
        : 'biometric_verified_${DateTime.now().millisecondsSinceEpoch}';

    final verifier = _biometricVerifier ?? ApiService().verifyStepUpBiometric;
    return verifier(
      actionCode: actionCode,
      targetRef: targetRef,
      biometricProof: proof,
    );
  }

  /// 1) 向服务端请求通行密钥断言挑战选项 (/api/v1/auth/passkey/assertion/options)
  Future<PasskeyAssertionOptions> fetchAssertionOptions({
    required String actionCode,
    required String targetRef,
  }) async {
    final fetcher = _optionsFetcher ?? ApiService().fetchPasskeyAssertionOptions;
    final raw = await fetcher(actionCode: actionCode, targetRef: targetRef);
    final opts = PasskeyAssertionOptions.fromJson(raw);
    if (opts.challenge.trim().isEmpty) {
      throw const ApiException(
        code: 'A0500',
        message: '服务端未返回有效的通行密钥挑战值',
      );
    }
    return opts;
  }

  /// 2) 调用设备原生通行密钥通道对挑战值完成硬件签名断言
  Future<Map<String, dynamic>> requestPlatformPasskeyAssertion(
    PasskeyAssertionOptions options,
  ) async {
    try {
      final raw = await _channel.invokeMethod<dynamic>(
        'getPasskeyAssertion',
        options.toChannelArgs(),
      );
      if (raw is Map && raw.isNotEmpty) {
        final assertion = Map<String, dynamic>.from(raw);
        if (assertion['cancelled'] == true) {
          throw const BiometricFallbackToTotpException(
            '已取消通行密钥核验',
            cancelled: true,
          );
        }
        return assertion;
      }
      throw const BiometricFallbackToTotpException(
        '设备未返回通行密钥断言，已回退至动态口令 (TOTP)',
      );
    } on MissingPluginException {
      throw const BiometricFallbackToTotpException(
        '当前设备暂不支持通行密钥，已自动回退至 6 位动态口令 (TOTP)',
      );
    } on PlatformException catch (e) {
      final isCancelled = e.code.toUpperCase() == 'CANCELLED';
      throw BiometricFallbackToTotpException(
        e.message ?? '通行密钥调用不可用，请切换动态口令 (TOTP)',
        cancelled: isCancelled,
      );
    }
  }

  /// 3) 提交通行密钥断言给服务端验签并签发短期 X-Pacer-Step-Up 令牌 (/api/v1/auth/passkey/assertion/verify)
  Future<StepUpVerifyResult> verifyPasskeyAssertion({
    required String actionCode,
    required String targetRef,
    required Map<String, dynamic> assertion,
  }) async {
    final verifier = _assertionVerifier ?? ApiService().verifyPasskeyAssertion;
    return verifier(
      actionCode: actionCode,
      targetRef: targetRef,
      assertion: assertion,
    );
  }

  /// 完整执行「拉取挑战 -> 原生通道断言签名 -> 服务端验签换取 X-Pacer-Step-Up 令牌」流程
  Future<StepUpVerifyResult> performPasskeyStepUp({
    required String actionCode,
    required String targetRef,
  }) async {
    final options = await fetchAssertionOptions(
      actionCode: actionCode,
      targetRef: targetRef,
    );
    final assertion = await requestPlatformPasskeyAssertion(options);
    return verifyPasskeyAssertion(
      actionCode: actionCode,
      targetRef: targetRef,
      assertion: assertion,
    );
  }
}
