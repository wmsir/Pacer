import 'dart:convert';
import 'dart:math';
import 'dart:typed_data';
import 'package:flutter/foundation.dart';
import 'package:shared_preferences/shared_preferences.dart';
import '../models/compliance_models.dart';
import '../models/governance_mobile_models.dart';
import '../models/ticket_model.dart';
import 'app_lock_gate_service.dart';

/// 离线加密工单列表快照
class OfflineTicketListSnapshot {
  final List<SqlTicket> tickets;
  final DateTime savedAt;
  final DateTime expiresAt;
  final String ownerUsername;

  const OfflineTicketListSnapshot({
    required this.tickets,
    required this.savedAt,
    required this.expiresAt,
    required this.ownerUsername,
  });
}

/// 离线加密工单详情快照（含完整 SQL、行级评审批注、字段级爆炸半径及质量断言）
class OfflineTicketDetailSnapshot {
  final int ticketId;
  final SqlTicketDetail detail;
  final List<TicketReviewComment> comments;
  final ColumnBlastRadiusResult? blastRadius;
  final List<SqlQualityAssertionItem> qualityAssertions;
  final DateTime savedAt;
  final DateTime expiresAt;
  final String ownerUsername;

  const OfflineTicketDetailSnapshot({
    required this.ticketId,
    required this.detail,
    this.comments = const [],
    this.blastRadius,
    this.qualityAssertions = const [],
    required this.savedAt,
    required this.expiresAt,
    required this.ownerUsername,
  });
}

/// 加密离线审批缓存统计信息
class OfflineCacheStats {
  final int entryCount;
  final bool hasTicketList;
  final int detailSnapshotCount;
  final int approxBytes;
  final DateTime? lastSavedAt;

  const OfflineCacheStats({
    this.entryCount = 0,
    this.hasTicketList = false,
    this.detailSnapshotCount = 0,
    this.approxBytes = 0,
    this.lastSavedAt,
  });
}

/// 纯 Dart SHA-256 与 HMAC-SHA256 摘要原语（零外部依赖，兼容全端 32 位位运算）
class PureDartSha256 {
  PureDartSha256._();

  static final Uint32List _initialHash = _computeInitialHash();
  static final Uint32List _roundConstants = _computeRoundConstants();

  static List<int> _firstPrimes(int count) {
    final primes = <int>[];
    var candidate = 2;
    while (primes.length < count) {
      var isPrime = true;
      for (var d = 2; d * d <= candidate; d++) {
        if (candidate % d == 0) {
          isPrime = false;
          break;
        }
      }
      if (isPrime) primes.add(candidate);
      candidate++;
    }
    return primes;
  }

  static int _fractionalWord(double value) {
    final frac = value - value.floorToDouble();
    return (frac * 4294967296.0).floor() & 0xFFFFFFFF;
  }

  static Uint32List _computeInitialHash() {
    final primes = _firstPrimes(8);
    final out = Uint32List(8);
    for (var i = 0; i < 8; i++) {
      out[i] = _fractionalWord(sqrt(primes[i]));
    }
    return out;
  }

  static Uint32List _computeRoundConstants() {
    final primes = _firstPrimes(64);
    final out = Uint32List(64);
    for (var i = 0; i < 64; i++) {
      out[i] = _fractionalWord(pow(primes[i], 1.0 / 3.0).toDouble());
    }
    return out;
  }

  static int _rotr(int x, int n) {
    final v = x & 0xFFFFFFFF;
    return ((v >> n) | ((v << (32 - n)) & 0xFFFFFFFF)) & 0xFFFFFFFF;
  }

  /// 计算标准 SHA-256 32 字节摘要
  static Uint8List digest(List<int> input) {
    final msgLen = input.length;
    final bitLen = msgLen * 8;
    final totalLen = ((msgLen + 9 + 63) ~/ 64) * 64;
    final padded = Uint8List(totalLen);
    for (var i = 0; i < msgLen; i++) {
      padded[i] = input[i] & 0xFF;
    }
    padded[msgLen] = 0x80;

    final highBits = (bitLen ~/ 4294967296) & 0xFFFFFFFF;
    final lowBits = bitLen & 0xFFFFFFFF;
    padded[totalLen - 8] = (highBits >> 24) & 0xFF;
    padded[totalLen - 7] = (highBits >> 16) & 0xFF;
    padded[totalLen - 6] = (highBits >> 8) & 0xFF;
    padded[totalLen - 5] = highBits & 0xFF;
    padded[totalLen - 4] = (lowBits >> 24) & 0xFF;
    padded[totalLen - 3] = (lowBits >> 16) & 0xFF;
    padded[totalLen - 2] = (lowBits >> 8) & 0xFF;
    padded[totalLen - 1] = lowBits & 0xFF;

    var h0 = _initialHash[0];
    var h1 = _initialHash[1];
    var h2 = _initialHash[2];
    var h3 = _initialHash[3];
    var h4 = _initialHash[4];
    var h5 = _initialHash[5];
    var h6 = _initialHash[6];
    var h7 = _initialHash[7];

    final w = Uint32List(64);

    for (var offset = 0; offset < totalLen; offset += 64) {
      for (var i = 0; i < 16; i++) {
        final j = offset + i * 4;
        w[i] = ((padded[j] << 24) |
                (padded[j + 1] << 16) |
                (padded[j + 2] << 8) |
                padded[j + 3]) &
            0xFFFFFFFF;
      }
      for (var i = 16; i < 64; i++) {
        final s0 = _rotr(w[i - 15], 7) ^
            _rotr(w[i - 15], 18) ^
            ((w[i - 15] & 0xFFFFFFFF) >> 3);
        final s1 = _rotr(w[i - 2], 17) ^
            _rotr(w[i - 2], 19) ^
            ((w[i - 2] & 0xFFFFFFFF) >> 10);
        w[i] = (w[i - 16] + s0 + w[i - 7] + s1) & 0xFFFFFFFF;
      }

      var a = h0;
      var b = h1;
      var c = h2;
      var d = h3;
      var e = h4;
      var f = h5;
      var g = h6;
      var h = h7;

      for (var i = 0; i < 64; i++) {
        final s1 = _rotr(e, 6) ^ _rotr(e, 11) ^ _rotr(e, 25);
        final ch = (e & f) ^ ((~e & 0xFFFFFFFF) & g);
        final temp1 = (h + s1 + ch + _roundConstants[i] + w[i]) & 0xFFFFFFFF;
        final s0 = _rotr(a, 2) ^ _rotr(a, 13) ^ _rotr(a, 22);
        final maj = (a & b) ^ (a & c) ^ (b & c);
        final temp2 = (s0 + maj) & 0xFFFFFFFF;

        h = g;
        g = f;
        f = e;
        e = (d + temp1) & 0xFFFFFFFF;
        d = c;
        c = b;
        b = a;
        a = (temp1 + temp2) & 0xFFFFFFFF;
      }

      h0 = (h0 + a) & 0xFFFFFFFF;
      h1 = (h1 + b) & 0xFFFFFFFF;
      h2 = (h2 + c) & 0xFFFFFFFF;
      h3 = (h3 + d) & 0xFFFFFFFF;
      h4 = (h4 + e) & 0xFFFFFFFF;
      h5 = (h5 + f) & 0xFFFFFFFF;
      h6 = (h6 + g) & 0xFFFFFFFF;
      h7 = (h7 + h) & 0xFFFFFFFF;
    }

    final result = Uint8List(32);
    final words = [h0, h1, h2, h3, h4, h5, h6, h7];
    for (var i = 0; i < 8; i++) {
      result[i * 4] = (words[i] >> 24) & 0xFF;
      result[i * 4 + 1] = (words[i] >> 16) & 0xFF;
      result[i * 4 + 2] = (words[i] >> 8) & 0xFF;
      result[i * 4 + 3] = words[i] & 0xFF;
    }
    return result;
  }

  /// 计算标准 HMAC-SHA256 32 字节认证码
  static Uint8List hmac(List<int> key, List<int> message) {
    const blockSize = 64;
    final normalizedKey = Uint8List(blockSize);
    if (key.length > blockSize) {
      final hashed = digest(key);
      normalizedKey.setRange(0, hashed.length, hashed);
    } else {
      for (var i = 0; i < key.length; i++) {
        normalizedKey[i] = key[i] & 0xFF;
      }
    }

    final innerPad = Uint8List(blockSize + message.length);
    final outerPad = Uint8List(blockSize + 32);
    for (var i = 0; i < blockSize; i++) {
      innerPad[i] = normalizedKey[i] ^ 0x36;
      outerPad[i] = normalizedKey[i] ^ 0x5c;
    }
    for (var i = 0; i < message.length; i++) {
      innerPad[blockSize + i] = message[i] & 0xFF;
    }

    final innerHash = digest(innerPad);
    outerPad.setRange(blockSize, blockSize + 32, innerHash);
    return digest(outerPad);
  }

  /// 常量时间字节序列比对，防计时侧信道泄露
  static bool constantTimeEquals(List<int> a, List<int> b) {
    if (a.length != b.length) return false;
    var diff = 0;
    for (var i = 0; i < a.length; i++) {
      diff |= (a[i] ^ b[i]) & 0xFF;
    }
    return diff == 0;
  }

  static String toHex(List<int> bytes) {
    final buf = StringBuffer();
    for (final b in bytes) {
      buf.write((b & 0xFF).toRadixString(16).padLeft(2, '0'));
    }
    return buf.toString();
  }
}

/// 会话级加密只读离线审批缓存服务
///
/// 安全约束：
/// - 全部缓存项使用当前正式会话令牌与每条记录独立随机 Nonce 派生密钥流进行加密，
///   并附加覆盖记录键、过期时间、Nonce 与密文的 HMAC-SHA256 完整性认证标签；
/// - 严禁写入明文 SQL、工单内容或演示沙箱伪造数据；
/// - 任意字节篡改、令牌变更、JWT 过期或主动退出登录均会立即拒绝读取并销毁全部缓存。
class EncryptedOfflineCacheService {
  static const String keyPrefix = 'pacer_enc_cache_v1_';
  static const String ticketListRecordKey = 'ticket_list';
  static const String _detailKeyPrefix = 'ticket_detail_';
  static const Duration defaultTtl = Duration(hours: 24);
  static const int _envelopeVersion = 1;

  static final EncryptedOfflineCacheService _instance =
      EncryptedOfflineCacheService._internal();
  factory EncryptedOfflineCacheService() => _instance;
  EncryptedOfflineCacheService._internal();

  DateTime Function() _clock = DateTime.now;
  final Random _random = Random.secure();

  @visibleForTesting
  void setClockForTest(DateTime Function()? clock) {
    _clock = clock ?? DateTime.now;
  }

  static String storageKeyFor(String recordKey) => '$keyPrefix$recordKey';

  static String detailRecordKey(int ticketId) => '$_detailKeyPrefix$ticketId';

  /// 解析会话令牌中的 JWT 过期时间（若为标准三段式 JWT）
  static DateTime? parseTokenExpiry(String token) {
    final parts = token.trim().split('.');
    if (parts.length != 3) return null;
    try {
      final normalized = base64Url.normalize(parts[1]);
      final decoded = jsonDecode(utf8.decode(base64Url.decode(normalized)));
      if (decoded is Map && decoded['exp'] != null) {
        final expSec = decoded['exp'] is int
            ? decoded['exp'] as int
            : int.tryParse(decoded['exp'].toString());
        if (expSec != null && expSec > 0) {
          return DateTime.fromMillisecondsSinceEpoch(expSec * 1000);
        }
      }
    } catch (_) {
      return null;
    }
    return null;
  }

  /// 判断会话令牌是否已过期
  bool isTokenExpired(String token) {
    final trimmed = token.trim();
    if (trimmed.isEmpty) return true;
    final exp = parseTokenExpiry(trimmed);
    if (exp == null) return false;
    return !_clock().isBefore(exp);
  }

  /// 立即销毁本地全部加密离线审批缓存条目
  Future<int> purgeAll() async {
    try {
      final sp = await SharedPreferences.getInstance();
      final keys =
          sp.getKeys().where((k) => k.startsWith(keyPrefix)).toList();
      for (final key in keys) {
        await sp.remove(key);
      }
      return keys.length;
    } catch (e) {
      debugPrint('清理加密离线缓存失败: $e');
      return 0;
    }
  }

  /// 将 JSON 载荷封装为会话密钥保护的认证密文信封并持久化
  Future<bool> writeEncryptedRecord({
    required String recordKey,
    required String username,
    required String sessionToken,
    required Map<String, dynamic> payload,
    Duration ttl = defaultTtl,
  }) async {
    final cleanUser = username.trim();
    final cleanToken = sessionToken.trim();
    if (cleanUser.isEmpty || cleanToken.isEmpty) {
      return false;
    }
    if (isTokenExpired(cleanToken)) {
      await purgeAll();
      return false;
    }

    final now = _clock();
    DateTime expiresAt = now.add(ttl);
    final jwtExp = parseTokenExpiry(cleanToken);
    if (jwtExp != null && jwtExp.isBefore(expiresAt)) {
      expiresAt = jwtExp;
    }
    if (!now.isBefore(expiresAt)) {
      await purgeAll();
      return false;
    }

    final envelopeJson = sealEnvelope(
      recordKey: recordKey,
      username: cleanUser,
      sessionToken: cleanToken,
      payload: payload,
      savedAt: now,
      expiresAt: expiresAt,
    );

    final sp = await SharedPreferences.getInstance();
    return sp.setString(storageKeyFor(recordKey), envelopeJson);
  }

  /// 读取并校验单条认证密文信封；若令牌失效或记录过期则自动销毁全部缓存
  Future<Map<String, dynamic>?> readEncryptedRecord({
    required String recordKey,
    required String username,
    required String sessionToken,
  }) async {
    final cleanUser = username.trim();
    final cleanToken = sessionToken.trim();
    if (cleanUser.isEmpty || cleanToken.isEmpty) {
      return null;
    }
    if (isTokenExpired(cleanToken)) {
      await purgeAll();
      return null;
    }

    final sp = await SharedPreferences.getInstance();
    final raw = sp.getString(storageKeyFor(recordKey));
    if (raw == null || raw.trim().isEmpty) {
      return null;
    }

    final opened = openEnvelope(
      envelopeJson: raw,
      expectedRecordKey: recordKey,
      username: cleanUser,
      sessionToken: cleanToken,
      now: _clock(),
    );
    if (opened == null) {
      // 校验失败或过期：立即移除异常记录；若因过期触发则全量销毁
      if (_isEnvelopeExpired(raw, _clock())) {
        await purgeAll();
      } else {
        await sp.remove(storageKeyFor(recordKey));
      }
      return null;
    }
    return opened;
  }

  /// 构造单条加密认证信封字符串（纯函数逻辑，便于安全单测验证）
  String sealEnvelope({
    required String recordKey,
    required String username,
    required String sessionToken,
    required Map<String, dynamic> payload,
    required DateTime savedAt,
    required DateTime expiresAt,
    Uint8List? nonceOverride,
  }) {
    final nonce = nonceOverride ?? _generateNonce(16);
    final plaintext = utf8.encode(jsonEncode(payload));
    final masterKey = _deriveMasterKey(username, sessionToken);
    final encKey = _deriveSubKey(masterKey, 'enc:v1:', nonce);
    final macKey = _deriveSubKey(masterKey, 'mac:v1:', nonce);

    final ciphertext = _xorKeystream(encKey, nonce, plaintext);
    final userTag = PureDartSha256.toHex(
      PureDartSha256.digest(utf8.encode('pacer-user:$username')),
    ).substring(0, 16);
    final expMs = expiresAt.millisecondsSinceEpoch;
    final savedMs = savedAt.millisecondsSinceEpoch;

    final mac = _computeEnvelopeMac(
      macKey: macKey,
      version: _envelopeVersion,
      recordKey: recordKey,
      userTag: userTag,
      expiresAtMs: expMs,
      savedAtMs: savedMs,
      nonce: nonce,
      ciphertext: ciphertext,
    );

    return jsonEncode({
      'v': _envelopeVersion,
      'k': recordKey,
      'u': userTag,
      'savedAt': savedMs,
      'exp': expMs,
      'nonce': base64Encode(nonce),
      'ct': base64Encode(ciphertext),
      'mac': base64Encode(mac),
    });
  }

  /// 验证完整性标签、归属用户与有效期后解密信封；任意篡改均返回 null
  Map<String, dynamic>? openEnvelope({
    required String envelopeJson,
    required String expectedRecordKey,
    required String username,
    required String sessionToken,
    DateTime? now,
  }) {
    try {
      final decoded = jsonDecode(envelopeJson);
      if (decoded is! Map<String, dynamic>) return null;
      if (decoded['v'] != _envelopeVersion) return null;
      if (decoded['k']?.toString() != expectedRecordKey) return null;

      final expMs = decoded['exp'] is int ? decoded['exp'] as int : 0;
      final savedMs = decoded['savedAt'] is int ? decoded['savedAt'] as int : 0;
      final refNow = (now ?? _clock()).millisecondsSinceEpoch;
      if (expMs <= 0 || refNow >= expMs) return null;

      final expectedUserTag = PureDartSha256.toHex(
        PureDartSha256.digest(utf8.encode('pacer-user:$username')),
      ).substring(0, 16);
      if (decoded['u']?.toString() != expectedUserTag) return null;

      final nonce = base64Decode(decoded['nonce'].toString());
      final ciphertext = base64Decode(decoded['ct'].toString());
      final mac = base64Decode(decoded['mac'].toString());
      if (nonce.length < 12 || mac.length != 32) return null;

      final masterKey = _deriveMasterKey(username, sessionToken);
      final encKey = _deriveSubKey(masterKey, 'enc:v1:', nonce);
      final macKey = _deriveSubKey(masterKey, 'mac:v1:', nonce);

      final expectedMac = _computeEnvelopeMac(
        macKey: macKey,
        version: _envelopeVersion,
        recordKey: expectedRecordKey,
        userTag: expectedUserTag,
        expiresAtMs: expMs,
        savedAtMs: savedMs,
        nonce: nonce,
        ciphertext: ciphertext,
      );

      if (!PureDartSha256.constantTimeEquals(mac, expectedMac)) {
        return null;
      }

      final plaintext = _xorKeystream(encKey, nonce, ciphertext);
      final payload = jsonDecode(utf8.decode(plaintext));
      if (payload is! Map) return null;
      return {
        '_savedAtMs': savedMs,
        '_expiresAtMs': expMs,
        'payload': Map<String, dynamic>.from(payload),
      };
    } catch (_) {
      return null;
    }
  }

  bool _isEnvelopeExpired(String envelopeJson, DateTime now) {
    try {
      final decoded = jsonDecode(envelopeJson);
      if (decoded is Map && decoded['exp'] is int) {
        return now.millisecondsSinceEpoch >= (decoded['exp'] as int);
      }
    } catch (_) {}
    return false;
  }

  Uint8List _generateNonce(int length) {
    final out = Uint8List(length);
    for (var i = 0; i < length; i++) {
      out[i] = _random.nextInt(256);
    }
    return out;
  }

  Uint8List _deriveMasterKey(String username, String sessionToken) {
    return PureDartSha256.hmac(
      utf8.encode('pacer:offline-approval-cache:v1:master'),
      utf8.encode('$username|$sessionToken'),
    );
  }

  Uint8List _deriveSubKey(Uint8List masterKey, String domain, List<int> nonce) {
    final domainBytes = utf8.encode(domain);
    final data = Uint8List(domainBytes.length + nonce.length);
    data.setRange(0, domainBytes.length, domainBytes);
    data.setRange(domainBytes.length, data.length, nonce);
    return PureDartSha256.hmac(masterKey, data);
  }

  Uint8List _xorKeystream(
    Uint8List encKey,
    List<int> nonce,
    List<int> input,
  ) {
    final out = Uint8List(input.length);
    var offset = 0;
    var counter = 0;
    final blockInput = Uint8List(nonce.length + 4);
    blockInput.setRange(0, nonce.length, nonce);

    while (offset < input.length) {
      blockInput[nonce.length] = (counter >> 24) & 0xFF;
      blockInput[nonce.length + 1] = (counter >> 16) & 0xFF;
      blockInput[nonce.length + 2] = (counter >> 8) & 0xFF;
      blockInput[nonce.length + 3] = counter & 0xFF;

      final ks = PureDartSha256.hmac(encKey, blockInput);
      final chunkLen = min(32, input.length - offset);
      for (var i = 0; i < chunkLen; i++) {
        out[offset + i] = (input[offset + i] ^ ks[i]) & 0xFF;
      }
      offset += chunkLen;
      counter++;
    }
    return out;
  }

  Uint8List _computeEnvelopeMac({
    required Uint8List macKey,
    required int version,
    required String recordKey,
    required String userTag,
    required int expiresAtMs,
    required int savedAtMs,
    required List<int> nonce,
    required List<int> ciphertext,
  }) {
    final header =
        utf8.encode('v$version|$recordKey|$userTag|$savedAtMs|$expiresAtMs|');
    final buf = Uint8List(header.length + nonce.length + ciphertext.length);
    buf.setRange(0, header.length, header);
    buf.setRange(header.length, header.length + nonce.length, nonce);
    buf.setRange(header.length + nonce.length, buf.length, ciphertext);
    return PureDartSha256.hmac(macKey, buf);
  }

  // =========================================================================
  // 业务级快照读写 API：待审批工单列表 & 工单完整详情（含 SQL/批注/爆炸半径/断言）
  // =========================================================================

  /// 缓存已拉取的真实工单列表（仅持久化待审批及近期工单，供断网只读查看）
  Future<bool> saveTicketList({
    required String username,
    required String sessionToken,
    required List<SqlTicket> tickets,
    Duration ttl = defaultTtl,
  }) async {
    return writeEncryptedRecord(
      recordKey: ticketListRecordKey,
      username: username,
      sessionToken: sessionToken,
      ttl: ttl,
      payload: {
        'ownerUsername': username,
        'tickets': tickets.map((t) => t.toJson()).toList(),
      },
    );
  }

  /// 仅校验外层信封归属与有效期元数据（不解密密文），供安全锁门禁锁定状态下探测离线快照是否可用
  Future<DateTime?> probeValidSnapshotSavedAt({
    required String recordKey,
    required String username,
    required String sessionToken,
  }) async {
    final cleanUser = username.trim();
    final cleanToken = sessionToken.trim();
    if (cleanUser.isEmpty || cleanToken.isEmpty) return null;
    if (isTokenExpired(cleanToken)) {
      await purgeAll();
      return null;
    }
    try {
      final sp = await SharedPreferences.getInstance();
      final raw = sp.getString(storageKeyFor(recordKey));
      if (raw == null || raw.trim().isEmpty) return null;
      final decoded = jsonDecode(raw);
      if (decoded is! Map<String, dynamic>) return null;
      if (decoded['v'] != _envelopeVersion) return null;
      if (decoded['k']?.toString() != recordKey) return null;
      final expMs = decoded['exp'] is int ? decoded['exp'] as int : 0;
      final savedMs = decoded['savedAt'] is int ? decoded['savedAt'] as int : 0;
      if (expMs <= 0 || _clock().millisecondsSinceEpoch >= expMs) {
        await purgeAll();
        return null;
      }
      final expectedUserTag = PureDartSha256.toHex(
        PureDartSha256.digest(utf8.encode('pacer-user:$cleanUser')),
      ).substring(0, 16);
      if (decoded['u']?.toString() != expectedUserTag) return null;
      return savedMs > 0
          ? DateTime.fromMillisecondsSinceEpoch(savedMs)
          : _clock();
    } catch (_) {
      return null;
    }
  }

  /// 读取当前登录用户的加密离线工单列表快照（若启用了应用安全锁且当前处于锁定态则拒绝解密）
  Future<OfflineTicketListSnapshot?> loadTicketList({
    required String username,
    required String sessionToken,
  }) async {
    if (AppLockGateService().requiresUnlock) {
      return null;
    }
    final opened = await readEncryptedRecord(
      recordKey: ticketListRecordKey,
      username: username,
      sessionToken: sessionToken,
    );
    if (opened == null) return null;
    try {
      final payload = opened['payload'] as Map<String, dynamic>;
      final rawList = payload['tickets'] is List ? payload['tickets'] as List : const [];
      final tickets = rawList
          .whereType<Map>()
          .map((m) => SqlTicket.fromJson(Map<String, dynamic>.from(m)))
          .toList();
      return OfflineTicketListSnapshot(
        tickets: tickets,
        savedAt: DateTime.fromMillisecondsSinceEpoch(opened['_savedAtMs'] as int),
        expiresAt:
            DateTime.fromMillisecondsSinceEpoch(opened['_expiresAtMs'] as int),
        ownerUsername: (payload['ownerUsername'] ?? username).toString(),
      );
    } catch (_) {
      return null;
    }
  }

  /// 缓存单条工单详情完整只读快照（完整 SQL、PR 行级批注、字段爆炸半径与质量断言）
  Future<bool> saveTicketDetail({
    required String username,
    required String sessionToken,
    required SqlTicketDetail detail,
    List<TicketReviewComment>? comments,
    ColumnBlastRadiusResult? blastRadius,
    List<SqlQualityAssertionItem>? qualityAssertions,
    Duration ttl = defaultTtl,
  }) async {
    // 若未传入部分附属上下文，自动保留已有缓存中的批注/爆炸半径/断言
    final existing = await _loadTicketDetailInternal(
      ticketId: detail.ticket.id,
      username: username,
      sessionToken: sessionToken,
      bypassLockGateForMerge: true,
    );

    final mergedComments = comments ?? existing?.comments ?? const [];
    final mergedBlast = blastRadius ?? existing?.blastRadius;
    final mergedAssertions =
        qualityAssertions ?? existing?.qualityAssertions ?? const [];

    return writeEncryptedRecord(
      recordKey: detailRecordKey(detail.ticket.id),
      username: username,
      sessionToken: sessionToken,
      ttl: ttl,
      payload: {
        'ownerUsername': username,
        'ticketId': detail.ticket.id,
        'detail': detail.toJson(),
        'comments': mergedComments.map((c) => c.toJson()).toList(),
        if (mergedBlast != null) 'blastRadius': mergedBlast.toJson(),
        'qualityAssertions': mergedAssertions.map((a) => a.toJson()).toList(),
      },
    );
  }

  /// 读取单条工单的加密离线只读快照（若启用了应用安全锁且处于锁定态则拒绝解密）
  Future<OfflineTicketDetailSnapshot?> loadTicketDetail({
    required int ticketId,
    required String username,
    required String sessionToken,
  }) {
    return _loadTicketDetailInternal(
      ticketId: ticketId,
      username: username,
      sessionToken: sessionToken,
      bypassLockGateForMerge: false,
    );
  }

  Future<OfflineTicketDetailSnapshot?> _loadTicketDetailInternal({
    required int ticketId,
    required String username,
    required String sessionToken,
    required bool bypassLockGateForMerge,
  }) async {
    if (!bypassLockGateForMerge && AppLockGateService().requiresUnlock) {
      return null;
    }
    final opened = await readEncryptedRecord(
      recordKey: detailRecordKey(ticketId),
      username: username,
      sessionToken: sessionToken,
    );
    if (opened == null) return null;
    try {
      final payload = opened['payload'] as Map<String, dynamic>;
      final detailMap = payload['detail'] is Map
          ? Map<String, dynamic>.from(payload['detail'] as Map)
          : null;
      if (detailMap == null) return null;

      final rawComments =
          payload['comments'] is List ? payload['comments'] as List : const [];
      final comments = rawComments
          .whereType<Map>()
          .map((m) => TicketReviewComment.fromJson(Map<String, dynamic>.from(m)))
          .toList();

      final blastRadius = payload['blastRadius'] is Map
          ? ColumnBlastRadiusResult.fromJson(
              Map<String, dynamic>.from(payload['blastRadius'] as Map),
            )
          : null;

      final rawAssertions = payload['qualityAssertions'] is List
          ? payload['qualityAssertions'] as List
          : const [];
      final assertions = rawAssertions
          .whereType<Map>()
          .map(
            (m) => SqlQualityAssertionItem.fromJson(
              Map<String, dynamic>.from(m),
            ),
          )
          .toList();

      return OfflineTicketDetailSnapshot(
        ticketId: ticketId,
        detail: SqlTicketDetail.fromJson(detailMap),
        comments: comments,
        blastRadius: blastRadius,
        qualityAssertions: assertions,
        savedAt: DateTime.fromMillisecondsSinceEpoch(opened['_savedAtMs'] as int),
        expiresAt:
            DateTime.fromMillisecondsSinceEpoch(opened['_expiresAtMs'] as int),
        ownerUsername: (payload['ownerUsername'] ?? username).toString(),
      );
    } catch (_) {
      return null;
    }
  }

  /// 获取本地加密离线缓存占用统计（供个人中心展示与手动一键销毁）
  Future<OfflineCacheStats> getStats() async {
    try {
      final sp = await SharedPreferences.getInstance();
      final keys =
          sp.getKeys().where((k) => k.startsWith(keyPrefix)).toList();
      var hasList = false;
      var detailCount = 0;
      var bytes = 0;
      int? latestMs;

      for (final key in keys) {
        final val = sp.getString(key) ?? '';
        bytes += utf8.encode(val).length;
        final shortKey = key.substring(keyPrefix.length);
        if (shortKey == ticketListRecordKey) {
          hasList = true;
        } else if (shortKey.startsWith(_detailKeyPrefix)) {
          detailCount++;
        }
        try {
          final parsed = jsonDecode(val);
          if (parsed is Map && parsed['savedAt'] is int) {
            final ms = parsed['savedAt'] as int;
            if (latestMs == null || ms > latestMs) {
              latestMs = ms;
            }
          }
        } catch (_) {}
      }

      return OfflineCacheStats(
        entryCount: keys.length,
        hasTicketList: hasList,
        detailSnapshotCount: detailCount,
        approxBytes: bytes,
        lastSavedAt: latestMs != null
            ? DateTime.fromMillisecondsSinceEpoch(latestMs)
            : null,
      );
    } catch (_) {
      return const OfflineCacheStats();
    }
  }
}
