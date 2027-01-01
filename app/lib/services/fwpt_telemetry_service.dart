import 'dart:async';
import 'dart:convert';
import 'dart:math';
import 'package:flutter/foundation.dart' show defaultTargetPlatform, kIsWeb, TargetPlatform;
import 'package:http/http.dart' as http;
import 'package:shared_preferences/shared_preferences.dart';
import '../config/app_config.dart';

/// Unified FWPT platform fleet telemetry reporter for Pacer App.
class FwptTelemetryService {
  static const String _endpoint = 'https://fwpt.cn/api/v1/inquiry/device-ping';
  static const String _deviceIdKey = 'fwpt_device_id';
  static const String _optOutKey = 'fwpt_telemetry_optout';
  static const String _appVersion = '1.0.5';

  /// 匿名使用统计默认关闭，构建时传入 --dart-define=FWPT_TELEMETRY=on 才会上报。
  static const bool enabled =
      String.fromEnvironment('FWPT_TELEMETRY', defaultValue: 'off') == 'on';

  static Timer? _timer;
  static bool _started = false;
  static bool _airGappedRuntime = false;

  static bool get isAirGappedRuntime => _airGappedRuntime;

  static bool get isAirGappedEffective =>
      AppConfig.airGappedMode || _airGappedRuntime;

  static bool get isBlocked =>
      AppConfig.airGappedMode || _airGappedRuntime || !enabled;

  static void setAirGappedRuntime(bool airGapped) {
    _airGappedRuntime = airGapped;
    if (airGapped) {
      stop();
    }
  }

  static void stop() {
    _timer?.cancel();
    _timer = null;
    _started = false;
  }

  static void start() {
    if (isBlocked || _started) return;
    _started = true;
    Future<void>.delayed(const Duration(seconds: 4), () {
      unawaited(ping());
    });
    _timer?.cancel();
    _timer = Timer.periodic(const Duration(minutes: 30), (_) {
      unawaited(ping());
    });
  }

  static String _randomHex32() {
    final rng = Random.secure();
    final sb = StringBuffer();
    for (var i = 0; i < 16; i++) {
      sb.write(rng.nextInt(256).toRadixString(16).padLeft(2, '0'));
    }
    return sb.toString();
  }

  static Future<String> _getOrCreateDeviceId(SharedPreferences prefs) async {
    final existing = prefs.getString(_deviceIdKey) ?? '';
    if (RegExp(r'^[a-zA-Z0-9._:-]{8,64}$').hasMatch(existing)) {
      return existing;
    }
    final fresh = _randomHex32();
    await prefs.setString(_deviceIdKey, fresh);
    return fresh;
  }

  static String _detectOs() {
    if (kIsWeb) return 'web';
    switch (defaultTargetPlatform) {
      case TargetPlatform.android:
        return 'android';
      case TargetPlatform.iOS:
        return 'ios';
      case TargetPlatform.windows:
        return 'windows';
      case TargetPlatform.macOS:
        return 'macos';
      case TargetPlatform.linux:
        return 'linux';
      case TargetPlatform.fuchsia:
        return 'other';
    }
  }

  static String _detectChannel() {
    if (kIsWeb) return 'web';
    switch (defaultTargetPlatform) {
      case TargetPlatform.android:
        return 'android-apk';
      case TargetPlatform.iOS:
        return 'ios';
      case TargetPlatform.windows:
        return 'desktop-windows';
      case TargetPlatform.macOS:
        return 'desktop-macos';
      case TargetPlatform.linux:
        return 'desktop-linux';
      case TargetPlatform.fuchsia:
        return 'mobile';
    }
  }

  static Future<void> ping() async {
    if (isBlocked) return;
    try {
      final prefs = await SharedPreferences.getInstance();
      if (prefs.getBool(_optOutKey) == true) return;
      final deviceId = await _getOrCreateDeviceId(prefs);
      await http
          .post(
            Uri.parse(_endpoint),
            headers: const {'Content-Type': 'application/json'},
            body: jsonEncode(<String, dynamic>{
              'appKey': 'pacer',
              'deviceId': deviceId,
              'appVersion': _appVersion,
              'os': _detectOs(),
              'channel': _detectChannel(),
            }),
          )
          .timeout(const Duration(seconds: 6));
    } catch (_) {
      // Fail-open
    }
  }
}
