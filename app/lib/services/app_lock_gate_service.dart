import 'dart:convert';
import 'dart:math';
import 'dart:typed_data';
import 'package:flutter/widgets.dart';
import 'package:shared_preferences/shared_preferences.dart';
import 'biometric_passkey_service.dart';
import 'encrypted_offline_cache_service.dart';

/// 平台生物识别解锁钩子抽象：返回 true 表示本地生物特征核验通过
typedef AppLockBiometricHook = Future<bool> Function(String reason);

/// 标准 PBKDF2-HMAC-SHA256 密钥派生实现（RFC 2898 / RFC 6070，零外部依赖）
class PureDartPbkdf2 {
  PureDartPbkdf2._();

  static Uint8List deriveKey({
    required List<int> password,
    required List<int> salt,
    required int iterations,
    int dkLen = 32,
  }) {
    if (iterations <= 0) {
      throw ArgumentError.value(iterations, 'iterations', 'Must be >= 1');
    }
    if (dkLen <= 0 || dkLen > 1024) {
      throw ArgumentError.value(dkLen, 'dkLen', 'Must be in 1..1024');
    }

    const hLen = 32;
    final blockCount = (dkLen + hLen - 1) ~/ hLen;
    final derived = Uint8List(blockCount * hLen);
    final saltWithIndex = Uint8List(salt.length + 4);
    for (var i = 0; i < salt.length; i++) {
      saltWithIndex[i] = salt[i] & 0xFF;
    }

    for (var block = 1; block <= blockCount; block++) {
      saltWithIndex[salt.length] = (block >> 24) & 0xFF;
      saltWithIndex[salt.length + 1] = (block >> 16) & 0xFF;
      saltWithIndex[salt.length + 2] = (block >> 8) & 0xFF;
      saltWithIndex[salt.length + 3] = block & 0xFF;

      var u = PureDartSha256.hmac(password, saltWithIndex);
      final t = Uint8List.fromList(u);

      for (var iter = 1; iter < iterations; iter++) {
        u = PureDartSha256.hmac(password, u);
        for (var j = 0; j < hLen; j++) {
          t[j] = (t[j] ^ u[j]) & 0xFF;
        }
      }

      final destOffset = (block - 1) * hLen;
      derived.setRange(destOffset, destOffset + hLen, t);
    }

    return Uint8List.sublistView(derived, 0, dkLen);
  }

  static String deriveHex({
    required List<int> password,
    required List<int> salt,
    required int iterations,
    int dkLen = 32,
  }) {
    return PureDartSha256.toHex(
      deriveKey(
        password: password,
        salt: salt,
        iterations: iterations,
        dkLen: dkLen,
      ),
    );
  }
}

/// 应用安全锁 PIN / 生物识别核验结果
class AppLockVerifyResult {
  final bool unlocked;
  final bool lockedOut;
  final int failedAttempts;
  final int remainingAttempts;
  final int remainingLockoutSec;
  final String? errorMessage;

  const AppLockVerifyResult({
    required this.unlocked,
    this.lockedOut = false,
    this.failedAttempts = 0,
    this.remainingAttempts = AppLockGateService.maxFailedAttempts,
    this.remainingLockoutSec = 0,
    this.errorMessage,
  });
}

/// 移动端应用安全锁与离线加密缓存门禁服务
///
/// 安全特性：
/// - 6 位数字 PIN 采用随机 16 字节盐与 PBKDF2-HMAC-SHA256 派生校验值，零明文落盘；
/// - 核验全程使用常量时间字节比对（防计时侧信道）；
/// - 连续输错 5 次立即触发冷却锁定窗口（默认 60 秒），锁定期间禁止暴力重试与生物识别绕过；
/// - 支持可配置后台空闲超时自动重锁（autoLockAfterSec，默认 120 秒）；
/// - 与加密离线审批缓存及退出登录联动：锁定时拒绝解密离线工单缓存，退出登录时全量擦除门禁凭据与状态。
class AppLockGateService extends ChangeNotifier {
  static const String storagePrefix = 'pacer_app_lock_v1_';
  static const String _keySalt = '${storagePrefix}salt';
  static const String _keyHash = '${storagePrefix}hash';
  static const String _keyIterations = '${storagePrefix}iter';
  static const String _keyAutoLockSec = '${storagePrefix}auto_lock_sec';
  static const String _keyBiometricEnabled = '${storagePrefix}bio_enabled';
  static const String _keyFailedAttempts = '${storagePrefix}failed_attempts';
  static const String _keyLockoutUntilMs = '${storagePrefix}lockout_until_ms';

  static const int pinDigits = 6;
  static const int defaultPbkdf2Iterations = 10000;
  static const int maxFailedAttempts = 5;
  static const int defaultLockoutCooldownSec = 60;
  static const int defaultAutoLockAfterSec = 120;
  static const int minAutoLockAfterSec = 15;
  static const int maxAutoLockAfterSec = 3600;
  static const List<int> presetAutoLockSeconds = [30, 60, 120, 300];

  static final RegExp _pinRegex = RegExp(r'^\d{6}$');

  static final AppLockGateService _instance = AppLockGateService._internal();
  factory AppLockGateService() => _instance;
  AppLockGateService._internal();

  @visibleForTesting
  factory AppLockGateService.detached({
    DateTime Function()? clock,
    AppLockBiometricHook? biometricHook,
    int lockoutCooldownSec = defaultLockoutCooldownSec,
  }) {
    final svc = AppLockGateService._internal();
    if (clock != null) svc._clock = clock;
    svc._biometricHook = biometricHook;
    svc._lockoutCooldownSec = lockoutCooldownSec;
    return svc;
  }

  DateTime Function() _clock = DateTime.now;
  final Random _random = Random.secure();
  AppLockBiometricHook? _biometricHook;
  int _lockoutCooldownSec = defaultLockoutCooldownSec;

  Uint8List? _pinSaltBytes;
  Uint8List? _pinHashBytes;
  int _iterations = defaultPbkdf2Iterations;
  int _autoLockAfterSec = defaultAutoLockAfterSec;
  bool _biometricUnlockEnabled = false;
  bool _isLocked = false;
  int _failedAttempts = 0;
  DateTime? _lockoutUntil;
  DateTime? _backgroundedAt;
  DateTime? _lastActiveAt;
  bool _initialized = false;

  bool get isInitialized => _initialized;
  bool get isPinEnabled =>
      _pinSaltBytes != null &&
      _pinHashBytes != null &&
      _pinHashBytes!.length == 32;
  int get autoLockAfterSec => _autoLockAfterSec;
  bool get biometricUnlockEnabled => _biometricUnlockEnabled;
  int get iterations => _iterations;

  bool get isLockedOut {
    if (_lockoutUntil == null) return false;
    return _clock().isBefore(_lockoutUntil!);
  }

  int get remainingLockoutSec {
    if (!isLockedOut || _lockoutUntil == null) return 0;
    final diffMs = _lockoutUntil!.difference(_clock()).inMilliseconds;
    return max(1, (diffMs / 1000).ceil());
  }

  int get failedAttempts {
    if (_lockoutUntil != null && !_clock().isBefore(_lockoutUntil!)) {
      return 0;
    }
    return _failedAttempts;
  }

  int get remainingAttempts => max(0, maxFailedAttempts - failedAttempts);

  /// 检查当前是否因后台驻留或空闲超时需要自动锁定
  bool get isIdleTimedOut {
    if (!isPinEnabled) return false;
    final now = _clock();
    if (_backgroundedAt != null &&
        now.difference(_backgroundedAt!).inSeconds >= _autoLockAfterSec) {
      return true;
    }
    if (_lastActiveAt != null &&
        now.difference(_lastActiveAt!).inSeconds >= _autoLockAfterSec) {
      return true;
    }
    return false;
  }

  bool get isLocked => isPinEnabled && (_isLocked || isIdleTimedOut);

  /// 当前访问加密离线缓存或受保护视图前是否必须先完成 PIN / 生物识别解锁
  bool get requiresUnlock => isLocked;

  static bool isValidPinFormat(String pin) => _pinRegex.hasMatch(pin.trim());

  @visibleForTesting
  void setClockForTest(DateTime Function()? clock) {
    _clock = clock ?? DateTime.now;
  }

  void setBiometricHook(AppLockBiometricHook? hook) {
    _biometricHook = hook;
  }

  @visibleForTesting
  void setLockoutCooldownForTest(int seconds) {
    _lockoutCooldownSec = max(1, seconds);
  }

  @visibleForTesting
  void resetForTest() {
    _clock = DateTime.now;
    _biometricHook = null;
    _lockoutCooldownSec = defaultLockoutCooldownSec;
    _pinSaltBytes = null;
    _pinHashBytes = null;
    _iterations = defaultPbkdf2Iterations;
    _autoLockAfterSec = defaultAutoLockAfterSec;
    _biometricUnlockEnabled = false;
    _isLocked = false;
    _failedAttempts = 0;
    _lockoutUntil = null;
    _backgroundedAt = null;
    _lastActiveAt = null;
    _initialized = false;
    notifyListeners();
  }

  /// 从本地安全偏好恢复 PIN 校验元数据（冷启动时若已开启 PIN 则默认进入锁定态）
  Future<void> init() async {
    try {
      final sp = await SharedPreferences.getInstance();
      final saltB64 = sp.getString(_keySalt);
      final hashB64 = sp.getString(_keyHash);
      _iterations = sp.getInt(_keyIterations) ?? defaultPbkdf2Iterations;
      _autoLockAfterSec = (sp.getInt(_keyAutoLockSec) ?? defaultAutoLockAfterSec)
          .clamp(minAutoLockAfterSec, maxAutoLockAfterSec);
      _biometricUnlockEnabled = sp.getBool(_keyBiometricEnabled) ?? false;
      _failedAttempts = sp.getInt(_keyFailedAttempts) ?? 0;
      final lockoutMs = sp.getInt(_keyLockoutUntilMs);
      if (lockoutMs != null && lockoutMs > 0) {
        final until = DateTime.fromMillisecondsSinceEpoch(lockoutMs);
        if (_clock().isBefore(until)) {
          _lockoutUntil = until;
        } else {
          _lockoutUntil = null;
          _failedAttempts = 0;
        }
      }

      if (saltB64 != null &&
          saltB64.isNotEmpty &&
          hashB64 != null &&
          hashB64.isNotEmpty) {
        final decodedSalt = base64Decode(saltB64);
        final decodedHash = base64Decode(hashB64);
        if (decodedSalt.length >= 16 && decodedHash.length == 32) {
          _pinSaltBytes = decodedSalt;
          _pinHashBytes = decodedHash;
          _isLocked = true;
        }
      } else {
        _pinSaltBytes = null;
        _pinHashBytes = null;
        _isLocked = false;
      }
    } catch (_) {
      _pinSaltBytes = null;
      _pinHashBytes = null;
      _isLocked = false;
    } finally {
      _initialized = true;
      notifyListeners();
    }
  }

  /// 设置或重置 6 位数字 PIN（PBKDF2-HMAC-SHA256 派生校验值，绝不存储明文 PIN）
  Future<bool> setupPin(
    String pin, {
    int? autoLockAfterSec,
    bool? biometricUnlockEnabled,
    int iterations = defaultPbkdf2Iterations,
    Uint8List? saltOverride,
  }) async {
    final cleanPin = pin.trim();
    if (!isValidPinFormat(cleanPin) || iterations < 1) {
      return false;
    }

    final salt = saltOverride ?? _generateRandomBytes(16);
    final derived = PureDartPbkdf2.deriveKey(
      password: utf8.encode(cleanPin),
      salt: salt,
      iterations: iterations,
      dkLen: 32,
    );

    _pinSaltBytes = Uint8List.fromList(salt);
    _pinHashBytes = derived;
    _iterations = iterations;
    if (autoLockAfterSec != null) {
      _autoLockAfterSec =
          autoLockAfterSec.clamp(minAutoLockAfterSec, maxAutoLockAfterSec);
    }
    if (biometricUnlockEnabled != null) {
      _biometricUnlockEnabled = biometricUnlockEnabled;
    }
    _failedAttempts = 0;
    _lockoutUntil = null;
    _isLocked = false;
    _backgroundedAt = null;
    _lastActiveAt = _clock();
    _initialized = true;

    try {
      final sp = await SharedPreferences.getInstance();
      await sp.setString(_keySalt, base64Encode(_pinSaltBytes!));
      await sp.setString(_keyHash, base64Encode(_pinHashBytes!));
      await sp.setInt(_keyIterations, _iterations);
      await sp.setInt(_keyAutoLockSec, _autoLockAfterSec);
      await sp.setBool(_keyBiometricEnabled, _biometricUnlockEnabled);
      await sp.remove(_keyFailedAttempts);
      await sp.remove(_keyLockoutUntilMs);
    } catch (_) {}

    notifyListeners();
    return true;
  }

  /// 校验 6 位安全 PIN（常量时间比对；连续 5 次失败进入冷却锁定）
  Future<AppLockVerifyResult> verifyPin(String pin) async {
    if (!isPinEnabled) {
      return const AppLockVerifyResult(unlocked: true);
    }

    final now = _clock();
    if (_lockoutUntil != null) {
      if (now.isBefore(_lockoutUntil!)) {
        _isLocked = true;
        return AppLockVerifyResult(
          unlocked: false,
          lockedOut: true,
          failedAttempts: _failedAttempts,
          remainingAttempts: 0,
          remainingLockoutSec: remainingLockoutSec,
          errorMessage: '连续输错已达上限，请等待 $remainingLockoutSec 秒后再试',
        );
      } else {
        // 冷却期已结束，重置失败计数
        _lockoutUntil = null;
        _failedAttempts = 0;
      }
    }

    final cleanPin = pin.trim();
    var matched = false;
    if (isValidPinFormat(cleanPin)) {
      final candidate = PureDartPbkdf2.deriveKey(
        password: utf8.encode(cleanPin),
        salt: _pinSaltBytes!,
        iterations: _iterations,
        dkLen: 32,
      );
      matched = PureDartSha256.constantTimeEquals(candidate, _pinHashBytes!);
    }

    if (matched) {
      _failedAttempts = 0;
      _lockoutUntil = null;
      _isLocked = false;
      _backgroundedAt = null;
      _lastActiveAt = now;
      await _persistAttemptState();
      notifyListeners();
      return const AppLockVerifyResult(
        unlocked: true,
        failedAttempts: 0,
        remainingAttempts: maxFailedAttempts,
      );
    }

    _failedAttempts += 1;
    _isLocked = true;
    var triggeredLockout = false;
    if (_failedAttempts >= maxFailedAttempts) {
      _lockoutUntil = now.add(Duration(seconds: _lockoutCooldownSec));
      triggeredLockout = true;
    }
    await _persistAttemptState();
    notifyListeners();

    final rem = max(0, maxFailedAttempts - _failedAttempts);
    final lockSec = triggeredLockout ? remainingLockoutSec : 0;
    return AppLockVerifyResult(
      unlocked: false,
      lockedOut: triggeredLockout,
      failedAttempts: _failedAttempts,
      remainingAttempts: rem,
      remainingLockoutSec: lockSec,
      errorMessage: triggeredLockout
          ? '连续输错 $maxFailedAttempts 次，已锁定 $lockSec 秒'
          : '安全 PIN 校验未通过，还可尝试 $rem 次',
    );
  }

  /// 调用平台生物识别钩子完成快捷解锁（处于暴力破解冷却锁定期时禁止绕过）
  Future<AppLockVerifyResult> unlockWithBiometric({
    String reason = '请通过指纹或面容解锁离线审批门禁',
  }) async {
    if (!isPinEnabled) {
      return const AppLockVerifyResult(unlocked: true);
    }
    if (isLockedOut) {
      return AppLockVerifyResult(
        unlocked: false,
        lockedOut: true,
        failedAttempts: _failedAttempts,
        remainingAttempts: 0,
        remainingLockoutSec: remainingLockoutSec,
        errorMessage: '安全锁处于冷却期，请等待 $remainingLockoutSec 秒后输入 PIN 解锁',
      );
    }
    if (!_biometricUnlockEnabled) {
      return AppLockVerifyResult(
        unlocked: false,
        failedAttempts: failedAttempts,
        remainingAttempts: remainingAttempts,
        errorMessage: '未启用生物识别快捷解锁，请输入 6 位安全 PIN',
      );
    }

    bool verified = false;
    try {
      final hook = _biometricHook ?? _defaultPlatformBiometricHook;
      verified = await hook(reason);
    } catch (_) {
      verified = false;
    }

    if (verified) {
      _failedAttempts = 0;
      _lockoutUntil = null;
      _isLocked = false;
      _backgroundedAt = null;
      _lastActiveAt = _clock();
      await _persistAttemptState();
      notifyListeners();
      return const AppLockVerifyResult(
        unlocked: true,
        failedAttempts: 0,
        remainingAttempts: maxFailedAttempts,
      );
    }

    return AppLockVerifyResult(
      unlocked: false,
      failedAttempts: failedAttempts,
      remainingAttempts: remainingAttempts,
      errorMessage: '生物识别核验未通过，请输入 6 位安全 PIN',
    );
  }

  Future<bool> _defaultPlatformBiometricHook(String reason) async {
    final res = await const BiometricPasskeyService().authenticateBiometric(
      reason: reason,
      actionCode: 'APP_LOCK_UNLOCK',
      targetRef: 'offline_approval_cache',
    );
    return res.authenticated;
  }

  /// 立即手动锁定门禁
  void lockNow() {
    if (!isPinEnabled) return;
    _isLocked = true;
    notifyListeners();
  }

  /// 记录用户前台活跃交互时间戳
  void recordUserActivity() {
    if (!isPinEnabled) return;
    if (isIdleTimedOut) {
      _isLocked = true;
      notifyListeners();
      return;
    }
    if (!_isLocked) {
      _lastActiveAt = _clock();
    }
  }

  /// 应用退入后台时记录时间戳
  void recordAppBackgrounded() {
    if (!isPinEnabled) return;
    _backgroundedAt ??= _clock();
  }

  /// 应用回到前台时评估后台空闲时长是否达到 autoLockAfterSec，超时则立即锁定
  bool evaluateResumeIdleLock() {
    if (!isPinEnabled) return false;
    final now = _clock();
    final refTime = _backgroundedAt ?? _lastActiveAt;
    _backgroundedAt = null;
    if (refTime != null &&
        now.difference(refTime).inSeconds >= _autoLockAfterSec) {
      _isLocked = true;
      notifyListeners();
      return true;
    }
    if (!_isLocked) {
      _lastActiveAt = now;
    }
    return _isLocked;
  }

  /// 响应宿主生命周期变化，自动维护后台空闲超时锁定
  void onLifecycleStateChanged(AppLifecycleState state) {
    if (!isPinEnabled) return;
    switch (state) {
      case AppLifecycleState.paused:
      case AppLifecycleState.hidden:
      case AppLifecycleState.detached:
        recordAppBackgrounded();
        break;
      case AppLifecycleState.inactive:
        _backgroundedAt ??= _clock();
        break;
      case AppLifecycleState.resumed:
        evaluateResumeIdleLock();
        break;
    }
  }

  /// 更新后台空闲自动锁定阈值（单位：秒，默认 120s）
  Future<void> setAutoLockAfterSec(int seconds) async {
    _autoLockAfterSec =
        seconds.clamp(minAutoLockAfterSec, maxAutoLockAfterSec);
    try {
      final sp = await SharedPreferences.getInstance();
      await sp.setInt(_keyAutoLockSec, _autoLockAfterSec);
    } catch (_) {}
    notifyListeners();
  }

  /// 更新生物识别快捷解锁开关
  Future<void> setBiometricUnlockEnabled(bool enabled) async {
    _biometricUnlockEnabled = enabled;
    try {
      final sp = await SharedPreferences.getInstance();
      await sp.setBool(_keyBiometricEnabled, enabled);
    } catch (_) {}
    notifyListeners();
  }

  /// 关闭应用安全锁并清除本地 PIN 摘要
  Future<void> disablePin() async {
    await clearOnLogout();
  }

  /// 退出登录或切换账户时彻底清理安全锁凭据、锁定状态与失败计数器
  Future<void> clearOnLogout() async {
    _pinSaltBytes = null;
    _pinHashBytes = null;
    _iterations = defaultPbkdf2Iterations;
    _autoLockAfterSec = defaultAutoLockAfterSec;
    _biometricUnlockEnabled = false;
    _isLocked = false;
    _failedAttempts = 0;
    _lockoutUntil = null;
    _backgroundedAt = null;
    _lastActiveAt = null;
    try {
      final sp = await SharedPreferences.getInstance();
      final keys =
          sp.getKeys().where((k) => k.startsWith(storagePrefix)).toList();
      for (final k in keys) {
        await sp.remove(k);
      }
    } catch (_) {}
    notifyListeners();
  }

  Future<void> _persistAttemptState() async {
    try {
      final sp = await SharedPreferences.getInstance();
      if (_failedAttempts > 0) {
        await sp.setInt(_keyFailedAttempts, _failedAttempts);
      } else {
        await sp.remove(_keyFailedAttempts);
      }
      if (_lockoutUntil != null) {
        await sp.setInt(
          _keyLockoutUntilMs,
          _lockoutUntil!.millisecondsSinceEpoch,
        );
      } else {
        await sp.remove(_keyLockoutUntilMs);
      }
    } catch (_) {}
  }

  Uint8List _generateRandomBytes(int length) {
    final out = Uint8List(length);
    for (var i = 0; i < length; i++) {
      out[i] = _random.nextInt(256);
    }
    return out;
  }
}
