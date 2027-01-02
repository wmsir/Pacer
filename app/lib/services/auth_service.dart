import 'dart:async';
import 'dart:convert';
import 'package:flutter/foundation.dart';
import 'package:shared_preferences/shared_preferences.dart';
import '../models/user_model.dart';
import 'api_service.dart';
import 'app_lock_gate_service.dart';
import 'cluster_service.dart';
import 'encrypted_offline_cache_service.dart';
import 'realtime_sse_service.dart';
import 'ticket_service.dart';

class AuthService extends ChangeNotifier {
  static final AuthService _instance = AuthService._internal();
  factory AuthService() => _instance;
  AuthService._internal();

  UserProfile? _currentUser;
  bool _isLoading = false;
  String? _lastError;

  UserProfile? get currentUser => _currentUser;
  bool get isSandboxSession =>
      ApiService().isSandboxDemoMode && (_currentUser?.isDemo ?? false);
  bool get hasLiveToken =>
      _currentUser != null &&
      !_currentUser!.isDemo &&
      !ApiService().isSandboxDemoMode &&
      _currentUser!.token.isNotEmpty;
  bool get isAuthenticated =>
      hasLiveToken || isSandboxSession;
  bool get isLoading => _isLoading;
  String? get lastError => _lastError;

  @visibleForTesting
  void setCurrentUserForTest(UserProfile? user) {
    _currentUser = user;
    if (user == null || user.isDemo) {
      ApiService().setAuthToken(null);
    } else {
      ApiService().exitSandboxDemoMode();
      ApiService().setAuthToken(user.token);
    }
    notifyListeners();
  }

  static const String _keyUser = 'pacer_user_profile';

  static bool _isForgedLocalToken(String token) {
    return token.isEmpty ||
        token == 'bio_auth_token_2026' ||
        token == 'demo_dba_token_2026' ||
        token == 'sandbox_local_session' ||
        token.startsWith('qr_token_');
  }

  /// 初始化本地正式会话（绝不自动恢复演示沙箱或伪造本地令牌）
  Future<void> initSession() async {
    _isLoading = true;
    _lastError = null;
    notifyListeners();
    try {
      final sp = await SharedPreferences.getInstance();
      final userJson = sp.getString(_keyUser);
      if (userJson != null) {
        final map = jsonDecode(userJson) as Map<String, dynamic>;
        final token = (map['token'] ?? '').toString();
        final isDemo = map['isDemo'] == true;
        final expired = EncryptedOfflineCacheService().isTokenExpired(token);
        if (isDemo || _isForgedLocalToken(token) || expired) {
          await sp.remove(_keyUser);
          await EncryptedOfflineCacheService().purgeAll();
          _currentUser = null;
          ApiService().setAuthToken(null);
          ApiService().exitSandboxDemoMode();
        } else if (token.isNotEmpty) {
          _currentUser = UserProfile(
            username: (map['username'] ?? '').toString(),
            nickname: (map['nickname'] ?? '').toString(),
            role: (map['role'] ?? 'DBA').toString(),
            phone: (map['phone'] ?? '').toString(),
            email: (map['email'] ?? '').toString(),
            dataScope: (map['dataScope'] ?? '全业务集群').toString(),
            token: token,
            isDemo: false,
          );
          ApiService().exitSandboxDemoMode();
          ApiService().setAuthToken(_currentUser!.token);
        }
      }
    } catch (e) {
      debugPrint('加载本地用户状态失败: $e');
    } finally {
      _isLoading = false;
      notifyListeners();
    }
  }

  /// 账号密码登录
  Future<bool> login(String account, String password) async {
    _isLoading = true;
    _lastError = null;
    ApiService().exitSandboxDemoMode();
    notifyListeners();

    try {
      // 优先调用后端接口 (兼容 username 与 account 字段)
      final resp = await ApiService().post('/api/v1/auth/login', {
        'username': account,
        'account': account,
        'password': password,
      });

      if (resp is Map && resp['token'] != null && resp['token'].toString().isNotEmpty) {
        final userObj = resp['user'] is Map ? resp['user'] as Map : resp;
        _currentUser = UserProfile(
          username: account,
          nickname: (userObj['realName'] ?? userObj['nickname'] ?? '生产 DBA 首席专家').toString(),
          role: (userObj['role'] ?? 'DBA').toString(),
          phone: (userObj['phone'] ?? '').toString(),
          email: (userObj['email'] ?? 'admin@fwpt.cn').toString(),
          dataScope: '生产核心集群 (TiDB/MySQL/DM8/OceanBase)',
          token: resp['token'].toString(),
          isDemo: false,
        );
        await _saveUserToLocal();
        ApiService().exitSandboxDemoMode();
        ApiService().setAuthToken(_currentUser!.token);
        TicketService().clear();
        ClusterService().clear();
        ApiService().syncServerPublicConfig();
        _isLoading = false;
        notifyListeners();
        return true;
      }
      _lastError = '账号或密码校验未通过，请重新确认';
    } on ApiException catch (e) {
      debugPrint('后端登录失败: $e');
      _lastError = e.message;
    } catch (e) {
      debugPrint('后端登录失败: $e');
      _lastError = '登录校验失败：$e';
    }

    _isLoading = false;
    notifyListeners();
    return false;
  }

  /// 显式进入本地演示沙箱（仅限登录页显式触发，离线隔离模式下禁用，绝不持久化到生产会话）
  Future<bool> enterSandboxDemoMode({bool? airGappedOverride}) async {
    _isLoading = true;
    _lastError = null;
    notifyListeners();

    final entered = ApiService().enterSandboxDemoMode(
      airGappedOverride: airGappedOverride,
    );
    if (!entered) {
      _lastError = '离线隔离模式已禁用本地演示沙箱，请使用正式账号登录';
      _isLoading = false;
      notifyListeners();
      return false;
    }

    RealtimeSseService().disconnect();
    unawaited(EncryptedOfflineCacheService().purgeAll());
    ApiService().setAuthToken(null);
    TicketService().clear();
    ClusterService().clear();

    _currentUser = const UserProfile(
      username: 'sandbox_demo',
      nickname: '本地演示沙箱体验员',
      role: 'DBA',
      phone: '',
      email: 'sandbox@local',
      dataScope: '本地演示沙箱（非生产真实数据）',
      token: '',
      isDemo: true,
    );

    _isLoading = false;
    notifyListeners();
    return true;
  }

  /// 退出本地演示沙箱并返回未登录状态
  Future<void> exitSandboxDemoMode() async {
    ApiService().exitSandboxDemoMode();
    if (_currentUser?.isDemo == true) {
      _currentUser = null;
    }
    TicketService().clear();
    ClusterService().clear();
    unawaited(EncryptedOfflineCacheService().purgeAll());
    unawaited(AppLockGateService().clearOnLogout());
    RealtimeSseService().disconnect();
    notifyListeners();
  }

  /// 发送短信登录验证码
  Future<bool> sendSmsCode(String phone) async {
    final trimmed = phone.trim();
    if (trimmed.isEmpty) {
      _lastError = '请先输入手机号';
      return false;
    }
    _lastError = null;
    ApiService().exitSandboxDemoMode();
    try {
      await ApiService().post('/api/v1/auth/sms-code', {
        'phone': trimmed,
      });
      return true;
    } on ApiException catch (e) {
      _lastError = e.message;
      return false;
    } catch (e) {
      debugPrint('发送短信验证码失败: $e');
      _lastError = '验证码发送失败：$e';
      return false;
    }
  }

  /// 手机验证码登录
  Future<bool> loginWithSms(String phone, String code) async {
    _isLoading = true;
    _lastError = null;
    ApiService().exitSandboxDemoMode();
    notifyListeners();

    try {
      final resp = await ApiService().post('/api/v1/auth/sms-login', {
        'phone': phone,
        'code': code,
      });

      if (resp is Map && resp['token'] != null && resp['token'].toString().isNotEmpty) {
        _currentUser = UserProfile(
          username: phone,
          nickname: (resp['nickname'] ?? '技术架构师').toString(),
          role: (resp['role'] ?? 'TECH_LEADER').toString(),
          phone: phone,
          email: (resp['email'] ?? 'admin@fwpt.cn').toString(),
          dataScope: '分库分表与业务库组',
          token: resp['token'].toString(),
          isDemo: false,
        );
        await _saveUserToLocal();
        ApiService().exitSandboxDemoMode();
        ApiService().setAuthToken(_currentUser!.token);
        TicketService().clear();
        ClusterService().clear();
        ApiService().syncServerPublicConfig();
        _isLoading = false;
        notifyListeners();
        return true;
      }
      _lastError = '短信验证码错误或已失效';
    } on ApiException catch (e) {
      _lastError = e.message;
    } catch (e) {
      debugPrint('手机验证码登录失败: $e');
      _lastError = '短信验证码校验失败：$e';
    }

    _isLoading = false;
    notifyListeners();
    return false;
  }

  Future<void> _saveUserToLocal() async {
    if (_currentUser == null || _currentUser!.isDemo) return;
    try {
      final sp = await SharedPreferences.getInstance();
      final map = {
        'username': _currentUser!.username,
        'nickname': _currentUser!.nickname,
        'role': _currentUser!.role,
        'phone': _currentUser!.phone,
        'email': _currentUser!.email,
        'dataScope': _currentUser!.dataScope,
        'token': _currentUser!.token,
        'isDemo': false,
      };
      await sp.setString(_keyUser, jsonEncode(map));
    } catch (e) {
      debugPrint('缓存用户会话失败: $e');
    }
  }

  /// 扫码登录：严格校验后端签发凭证，失败时默认拒绝（Fail-Closed）
  Future<bool> loginWithQrCode(String qrData) async {
    _isLoading = true;
    _lastError = null;
    ApiService().exitSandboxDemoMode();
    notifyListeners();

    String qrKey = qrData.trim();
    if (qrKey.contains('state=')) {
      final uri = Uri.tryParse(qrKey);
      qrKey = uri?.queryParameters['state'] ?? qrKey.split('state=').last.split('&').first;
    } else if (qrKey.contains('qrKey=')) {
      final uri = Uri.tryParse(qrKey);
      qrKey = uri?.queryParameters['qrKey'] ?? qrKey.split('qrKey=').last.split('&').first;
    }

    if (qrKey.isEmpty) {
      _lastError = '二维码内容无效，请重新扫描控制台二维码';
      _isLoading = false;
      notifyListeners();
      return false;
    }

    try {
      final payload = <String, dynamic>{'qrKey': qrKey};
      if (_currentUser?.username.isNotEmpty == true && !_currentUser!.isDemo) {
        payload['account'] = _currentUser!.username;
      }
      final resp = await ApiService().post('/api/v1/auth/qr/mock-scan', payload);

      if (resp is Map && resp['token'] != null && resp['token'].toString().isNotEmpty) {
        final userData = resp['user'] is Map ? Map<String, dynamic>.from(resp['user'] as Map) : null;
        _currentUser = UserProfile(
          username: (userData?['username'] ?? _currentUser?.username ?? '').toString(),
          nickname: (userData?['displayName'] ?? userData?['realName'] ?? '生产审批专员').toString(),
          role: (userData?['role'] ?? 'DBA').toString(),
          phone: (userData?['phone'] ?? '').toString(),
          email: (userData?['email'] ?? 'admin@fwpt.cn').toString(),
          dataScope: (userData?['resourceGroup'] ?? '生产核心集群审批权限').toString(),
          token: resp['token'].toString(),
          isDemo: false,
        );
        await _saveUserToLocal();
        ApiService().exitSandboxDemoMode();
        ApiService().setAuthToken(_currentUser!.token);
        TicketService().clear();
        ClusterService().clear();
        ApiService().syncServerPublicConfig();
        _isLoading = false;
        notifyListeners();
        return true;
      }
      _lastError = '二维码凭证无效或已过期，请刷新桌面端二维码后重试';
    } on ApiException catch (e) {
      _lastError = e.message;
    } catch (e) {
      debugPrint('后端扫码确认接口调用异常: $e');
      _lastError = '扫码认证失败：$e';
    }

    _isLoading = false;
    notifyListeners();
    return false;
  }

  /// 二次身份核验（正式环境强制校验真实凭证，沙箱模式允许本地演练）
  Future<bool> loginWithBiometrics({String? passwordOrToken}) async {
    _isLoading = true;
    _lastError = null;
    notifyListeners();

    try {
      if (isSandboxSession) {
        return true;
      }
      if (_currentUser == null || _currentUser!.token.isEmpty) {
        _lastError = '当前未登录正式账号，请先使用账号密码或扫码完成身份登录';
        return false;
      }

      final secret = passwordOrToken?.trim() ?? '';
      if (_currentUser!.isDemo || _isForgedLocalToken(_currentUser!.token)) {
        _lastError = '当前会话无效，请重新使用账号密码登录';
        return false;
      }
      if (secret.isEmpty) {
        _lastError = '请输入当前账号密码或安全口令完成审批核验';
        return false;
      }
      if (secret == _currentUser!.token) {
        return true;
      }
      final resp = await ApiService().post('/api/v1/auth/login', {
        'username': _currentUser!.username,
        'account': _currentUser!.username,
        'password': secret,
      });
      if (resp is Map && resp['token'] != null && resp['token'].toString().isNotEmpty) {
        _currentUser = UserProfile(
          username: _currentUser!.username,
          nickname: _currentUser!.nickname,
          role: _currentUser!.role,
          phone: _currentUser!.phone,
          email: _currentUser!.email,
          dataScope: _currentUser!.dataScope,
          token: resp['token'].toString(),
          isDemo: false,
        );
        await _saveUserToLocal();
        ApiService().setAuthToken(_currentUser!.token);
        return true;
      }
      _lastError = '安全密码或口令核验未通过，请重新输入';
      return false;
    } on ApiException catch (e) {
      _lastError = e.message;
      return false;
    } catch (e) {
      debugPrint('二次身份核验失败: $e');
      _lastError = '身份核验失败：$e';
      return false;
    } finally {
      _isLoading = false;
      notifyListeners();
    }
  }

  /// 退出登录（同步清理生产令牌、沙箱模式、应用安全锁状态、实时 SSE 流、内存缓存及全部加密离线审批快照）
  Future<void> logout() async {
    _currentUser = null;
    await EncryptedOfflineCacheService().purgeAll();
    await AppLockGateService().clearOnLogout();
    ApiService().setAuthToken(null);
    ApiService().exitSandboxDemoMode();
    RealtimeSseService().disconnect();
    TicketService().clear();
    ClusterService().clear();
    try {
      final sp = await SharedPreferences.getInstance();
      await sp.remove(_keyUser);
    } catch (_) {}
    notifyListeners();
  }
}
