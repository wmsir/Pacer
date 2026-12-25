import 'dart:convert';
import 'package:flutter/foundation.dart';
import 'package:shared_preferences/shared_preferences.dart';
import '../models/user_model.dart';
import 'api_service.dart';

class AuthService extends ChangeNotifier {
  static final AuthService _instance = AuthService._internal();
  factory AuthService() => _instance;
  AuthService._internal();

  UserProfile? _currentUser;
  bool _isLoading = false;
  String? _lastError;

  UserProfile? get currentUser => _currentUser;
  bool get isAuthenticated => _currentUser != null && _currentUser!.token.isNotEmpty;
  bool get isLoading => _isLoading;
  String? get lastError => _lastError;

  static const String _keyUser = 'pacer_user_profile';

  static bool _isForgedLocalToken(String token) {
    return token.isEmpty ||
        token == 'bio_auth_token_2026' ||
        token == 'demo_dba_token_2026' ||
        token.startsWith('qr_token_');
  }

  /// 初始化本地 Session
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
        if (!kDebugMode && (isDemo || _isForgedLocalToken(token))) {
          await sp.remove(_keyUser);
          _currentUser = null;
          ApiService().setAuthToken(null);
        } else if (token.isNotEmpty) {
          _currentUser = UserProfile(
            username: map['username'] ?? '',
            nickname: map['nickname'] ?? '',
            role: map['role'] ?? 'DBA',
            phone: map['phone'] ?? '',
            email: map['email'] ?? '',
            dataScope: map['dataScope'] ?? '全业务集群',
            token: token,
            isDemo: isDemo,
          );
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
        ApiService().setAuthToken(_currentUser!.token);
        ApiService().syncServerPublicConfig();
        _isLoading = false;
        notifyListeners();
        return true;
      }
      _lastError = '账号或密码校验未通过，请重新确认';
    } catch (e) {
      debugPrint('后端登录失败: $e');
      _lastError = '登录校验失败，请检查账号密码或网络连接';
    }

    _isLoading = false;
    notifyListeners();
    return false;
  }

  /// 一键体验生产 DBA 审批角色（仅限调试模式）
  Future<bool> loginAsDbaDemo() async {
    if (!kDebugMode) {
      _lastError = '演示账号仅限本地调试模式使用，请使用正式审批账号登录';
      notifyListeners();
      return false;
    }

    _isLoading = true;
    _lastError = null;
    notifyListeners();

    _currentUser = const UserProfile(
      username: 'dba_expert',
      nickname: '首席生产 DBA (调试体验)',
      role: 'DBA',
      phone: '186****9988',
      email: 'admin@fwpt.cn',
      dataScope: '全域跨云分布式数据库集群',
      token: 'demo_dba_token_2026',
      isDemo: true,
    );

    await _saveUserToLocal();
    ApiService().setAuthToken(_currentUser!.token);
    ApiService().setOfflineMockMode(false);
    _isLoading = false;
    notifyListeners();
    return true;
  }

  /// 发送短信登录验证码
  Future<bool> sendSmsCode(String phone) async {
    final trimmed = phone.trim();
    if (trimmed.isEmpty) {
      _lastError = '请先输入手机号';
      return false;
    }
    _lastError = null;
    try {
      await ApiService().post('/api/v1/auth/sms-code', {
        'phone': trimmed,
      });
      return true;
    } catch (e) {
      debugPrint('发送短信验证码失败: $e');
      _lastError = '验证码发送失败，请确认网络连接或联系管理员检查短信通道';
      return false;
    }
  }

  /// 手机验证码登录
  Future<bool> loginWithSms(String phone, String code) async {
    _isLoading = true;
    _lastError = null;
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
        ApiService().setAuthToken(_currentUser!.token);
        ApiService().syncServerPublicConfig();
        _isLoading = false;
        notifyListeners();
        return true;
      }
      _lastError = '短信验证码错误或已失效';
    } catch (e) {
      debugPrint('手机验证码登录失败: $e');
      _lastError = '短信验证码校验失败，请检查网络连接或验证码';
    }

    _isLoading = false;
    notifyListeners();
    return false;
  }

  Future<void> _saveUserToLocal() async {
    if (_currentUser == null) return;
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
        'isDemo': _currentUser!.isDemo,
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
      if (_currentUser?.username.isNotEmpty == true) {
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
        ApiService().setAuthToken(_currentUser!.token);
        ApiService().syncServerPublicConfig();
        _isLoading = false;
        notifyListeners();
        return true;
      }
      _lastError = '二维码凭证无效或已过期，请刷新桌面端二维码后重试';
    } catch (e) {
      debugPrint('后端扫码确认接口调用异常: $e');
      _lastError = '扫码认证失败：无法连接认证服务或二维码凭证已失效';
    }

    _isLoading = false;
    notifyListeners();
    return false;
  }

  /// 二次身份核验（生产环境强制要求密码或有效访问口令，绝不伪造本地令牌）
  Future<bool> loginWithBiometrics({String? passwordOrToken}) async {
    _isLoading = true;
    _lastError = null;
    notifyListeners();

    try {
      if (_currentUser == null || _currentUser!.token.isEmpty) {
        _lastError = '当前未登录正式账号，请先使用账号密码或扫码完成身份登录';
        return false;
      }

      final secret = passwordOrToken?.trim() ?? '';
      if (!kDebugMode) {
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
      }

      // 调试模式：若输入了口令优先校验，否则仅允许已存在的调试会话通过
      if (secret.isNotEmpty) {
        if (secret == _currentUser!.token || _currentUser!.isDemo) {
          return true;
        }
        final resp = await ApiService().post('/api/v1/auth/login', {
          'username': _currentUser!.username,
          'account': _currentUser!.username,
          'password': secret,
        });
        return resp is Map && resp['token'] != null && resp['token'].toString().isNotEmpty;
      }
      return _currentUser!.isDemo;
    } catch (e) {
      debugPrint('二次身份核验失败: $e');
      _lastError = '身份核验失败，请检查密码是否正确或网络连接状态';
      return false;
    } finally {
      _isLoading = false;
      notifyListeners();
    }
  }

  /// 退出登录
  Future<void> logout() async {
    _currentUser = null;
    ApiService().setAuthToken(null);
    try {
      final sp = await SharedPreferences.getInstance();
      await sp.remove(_keyUser);
    } catch (_) {}
    notifyListeners();
  }
}
