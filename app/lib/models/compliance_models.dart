// 企业级合规与协同评审数据模型（PR 行级批注、高危二次身份核验、双人应急破窗）

DateTime? parseFlexibleDateTime(dynamic raw) {
  if (raw == null) return null;
  if (raw is DateTime) return raw;
  if (raw is int) {
    // 兼容毫秒与秒时间戳
    final ms = raw > 100000000000 ? raw : raw * 1000;
    return DateTime.fromMillisecondsSinceEpoch(ms);
  }
  final text = raw.toString().trim();
  if (text.isEmpty) return null;
  final asInt = int.tryParse(text);
  if (asInt != null) {
    final ms = asInt > 100000000000 ? asInt : asInt * 1000;
    return DateTime.fromMillisecondsSinceEpoch(ms);
  }
  final normalized = text.contains(' ') && !text.contains('T')
      ? text.replaceFirst(' ', 'T')
      : text;
  return DateTime.tryParse(normalized);
}

String formatCompactTimestamp(dynamic raw) {
  final dt = parseFlexibleDateTime(raw);
  if (dt == null) {
    final s = raw?.toString().trim() ?? '';
    return s;
  }
  final local = dt.toLocal();
  final y = local.year.toString().padLeft(4, '0');
  final mo = local.month.toString().padLeft(2, '0');
  final d = local.day.toString().padLeft(2, '0');
  final h = local.hour.toString().padLeft(2, '0');
  final mi = local.minute.toString().padLeft(2, '0');
  return '$y-$mo-$d $h:$mi';
}

/// 格式化 SQL 行号徽章（例如 `L12` 或 `L12-L15`）
String formatCommentLineBadge(int lineNumber, {int? endLineNumber}) {
  final safeStart = lineNumber < 1 ? 1 : lineNumber;
  if (endLineNumber != null && endLineNumber > safeStart) {
    return 'L$safeStart-L$endLineNumber';
  }
  return 'L$safeStart';
}

/// 判断异常或响应载荷是否属于 A0428 高危二次身份核验拦截
bool isStepUpMfaRequiredError(Object? error) {
  if (error == null) return false;
  if (error is Map) {
    final code = error['code']?.toString().trim().toUpperCase() ?? '';
    return code == 'A0428';
  }
  final raw = error.toString().toUpperCase();
  return raw.contains('A0428');
}

/// 统一结构化接口业务异常
class ApiException implements Exception {
  final String code;
  final String message;
  final int? statusCode;

  const ApiException({
    required this.code,
    required this.message,
    this.statusCode,
  });

  bool get isStepUpRequired => code.trim().toUpperCase() == 'A0428';

  static bool isStepUpMfaError(Object? error) {
    if (error is ApiException) {
      return error.isStepUpRequired;
    }
    return isStepUpMfaRequiredError(error);
  }

  @override
  String toString() {
    if (message.isNotEmpty) {
      return '[$code] $message';
    }
    return '[$code] 请求处理失败';
  }
}

/// PR 风格 SQL 行级评审批注
class TicketReviewComment {
  final int id;
  final String ticketId;
  final int? revisionNo;
  final int lineNumber;
  final int? endLineNumber;
  final String authorUsername;
  final String authorName;
  final String content;
  final String status; // OPEN | RESOLVED
  final String? resolvedBy;
  final DateTime? resolvedAt;
  final DateTime? createdAt;
  final DateTime? updatedAt;

  const TicketReviewComment({
    required this.id,
    required this.ticketId,
    this.revisionNo,
    required this.lineNumber,
    this.endLineNumber,
    required this.authorUsername,
    required this.authorName,
    required this.content,
    this.status = 'OPEN',
    this.resolvedBy,
    this.resolvedAt,
    this.createdAt,
    this.updatedAt,
  });

  bool get isResolved => status.trim().toUpperCase() == 'RESOLVED';

  String get displayAuthor {
    if (authorName.trim().isNotEmpty) return authorName.trim();
    if (authorUsername.trim().isNotEmpty) return authorUsername.trim();
    return '评审员';
  }

  String get lineBadge => formatCommentLineBadge(
        lineNumber,
        endLineNumber: endLineNumber,
      );

  String get statusLabel => isResolved ? '已解决' : '待处理';

  factory TicketReviewComment.fromJson(Map<String, dynamic> json) {
    return TicketReviewComment(
      id: json['id'] is int
          ? json['id'] as int
          : int.tryParse(json['id']?.toString() ?? '0') ?? 0,
      ticketId: (json['ticketId'] ?? '').toString(),
      revisionNo: json['revisionNo'] is int
          ? json['revisionNo'] as int
          : int.tryParse(json['revisionNo']?.toString() ?? ''),
      lineNumber: json['lineNumber'] is int
          ? json['lineNumber'] as int
          : int.tryParse(json['lineNumber']?.toString() ?? '1') ?? 1,
      endLineNumber: json['endLineNumber'] is int
          ? json['endLineNumber'] as int
          : int.tryParse(json['endLineNumber']?.toString() ?? ''),
      authorUsername: (json['authorUsername'] ?? '').toString(),
      authorName: (json['authorName'] ?? '').toString(),
      content: (json['content'] ?? '').toString(),
      status: (json['status'] ?? 'OPEN').toString().toUpperCase(),
      resolvedBy: json['resolvedBy']?.toString(),
      resolvedAt: parseFlexibleDateTime(json['resolvedAt']),
      createdAt: parseFlexibleDateTime(json['createdAt']),
      updatedAt: parseFlexibleDateTime(json['updatedAt']),
    );
  }

  Map<String, dynamic> toJson() {
    return {
      'id': id,
      'ticketId': ticketId,
      if (revisionNo != null) 'revisionNo': revisionNo,
      'lineNumber': lineNumber,
      if (endLineNumber != null) 'endLineNumber': endLineNumber,
      'authorUsername': authorUsername,
      'authorName': authorName,
      'content': content,
      'status': status,
      if (resolvedBy != null) 'resolvedBy': resolvedBy,
      if (resolvedAt != null) 'resolvedAt': resolvedAt!.toIso8601String(),
      if (createdAt != null) 'createdAt': createdAt!.toIso8601String(),
      if (updatedAt != null) 'updatedAt': updatedAt!.toIso8601String(),
    };
  }
}

/// 当前用户的二次身份核验策略状态
class StepUpStatus {
  final bool stepUpMfaEnabled;
  final int ttlSeconds;
  final bool allowPasswordFallback;
  final bool userTotpEnabled;
  final String recommendedMethod; // TOTP | PASSWORD_FALLBACK | BIND_TOTP_REQUIRED
  final String headerName;
  final Map<String, bool> actions;

  const StepUpStatus({
    this.stepUpMfaEnabled = true,
    this.ttlSeconds = 300,
    this.allowPasswordFallback = true,
    this.userTotpEnabled = false,
    this.recommendedMethod = 'TOTP',
    this.headerName = 'X-Pacer-Step-Up',
    this.actions = const {},
  });

  bool get requiresTotpBinding => !userTotpEnabled && !allowPasswordFallback;

  factory StepUpStatus.fromJson(Map<String, dynamic> json) {
    final rawActions = json['actions'];
    final parsedActions = <String, bool>{};
    if (rawActions is Map) {
      rawActions.forEach((k, v) {
        parsedActions[k.toString()] = v == true;
      });
    }
    final userTotp = json['userTotpEnabled'] == true || json['totpEnabled'] == true;
    final allowPwd = json['allowPasswordFallback'] == true;
    final fallbackMethod = userTotp
        ? 'TOTP'
        : (allowPwd ? 'PASSWORD_FALLBACK' : 'BIND_TOTP_REQUIRED');

    return StepUpStatus(
      stepUpMfaEnabled: json['stepUpMfaEnabled'] != false,
      ttlSeconds: json['ttlSeconds'] is int
          ? json['ttlSeconds'] as int
          : (json['stepUpTtlSeconds'] is int
              ? json['stepUpTtlSeconds'] as int
              : int.tryParse((json['ttlSeconds'] ?? json['stepUpTtlSeconds'] ?? '300').toString()) ?? 300),
      allowPasswordFallback: allowPwd,
      userTotpEnabled: userTotp,
      recommendedMethod: (json['recommendedMethod'] ?? fallbackMethod).toString(),
      headerName: (json['headerName'] ?? 'X-Pacer-Step-Up').toString(),
      actions: parsedActions,
    );
  }
}

/// Step-Up MFA 校验签发结果
class StepUpVerifyResult {
  final String stepUpToken;
  final String? expiresAt;
  final int ttlSeconds;
  final String actionCode;
  final String? targetRef;
  final String verifyMethod;

  const StepUpVerifyResult({
    required this.stepUpToken,
    this.expiresAt,
    this.ttlSeconds = 300,
    required this.actionCode,
    this.targetRef,
    this.verifyMethod = 'TOTP',
  });

  factory StepUpVerifyResult.fromJson(Map<String, dynamic> json) {
    return StepUpVerifyResult(
      stepUpToken: (json['stepUpToken'] ?? json['token'] ?? '').toString(),
      expiresAt: json['expiresAt']?.toString(),
      ttlSeconds: json['ttlSeconds'] is int
          ? json['ttlSeconds'] as int
          : int.tryParse(json['ttlSeconds']?.toString() ?? '300') ?? 300,
      actionCode: (json['actionCode'] ?? '').toString(),
      targetRef: json['targetRef']?.toString(),
      verifyMethod: (json['verifyMethod'] ?? 'TOTP').toString(),
    );
  }
}

/// 双人应急破窗台账记录
class BreakGlassRecord {
  final int id;
  final String incidentNo;
  final int? instanceId;
  final String instanceName;
  final String dbName;
  final String reason;
  final String applicantUsername;
  final String applicantName;
  final String coApproverUsername;
  final String coApproverName;
  final String status; // PENDING_CONFIRM | ACTIVE | EXPIRED | REVOKED
  final DateTime? grantedAt;
  final DateTime? expiresAt;
  final DateTime? postReviewDueAt;
  final String postReviewStatus; // PENDING_REVIEW | COMPLETED | OVERDUE
  final String? postReviewBy;
  final String? postReviewNotes;
  final String? rootCause;
  final DateTime? postReviewedAt;
  final DateTime? createdAt;

  const BreakGlassRecord({
    required this.id,
    required this.incidentNo,
    this.instanceId,
    required this.instanceName,
    this.dbName = '',
    required this.reason,
    required this.applicantUsername,
    required this.applicantName,
    required this.coApproverUsername,
    required this.coApproverName,
    required this.status,
    this.grantedAt,
    this.expiresAt,
    this.postReviewDueAt,
    this.postReviewStatus = 'PENDING_REVIEW',
    this.postReviewBy,
    this.postReviewNotes,
    this.rootCause,
    this.postReviewedAt,
    this.createdAt,
  });

  bool get isPendingConfirm => status.trim().toUpperCase() == 'PENDING_CONFIRM';
  bool get isActive => status.trim().toUpperCase() == 'ACTIVE';
  bool get isExpired => status.trim().toUpperCase() == 'EXPIRED';
  bool get isRevoked => status.trim().toUpperCase() == 'REVOKED';
  bool get isPostReviewCompleted => postReviewStatus.trim().toUpperCase() == 'COMPLETED';

  bool get canConfirm => isPendingConfirm;
  bool get canSubmitPostReview => !isPendingConfirm && !isPostReviewCompleted;

  bool isOverdue({DateTime? now}) {
    if (isPostReviewCompleted || isPendingConfirm) return false;
    if (postReviewStatus.trim().toUpperCase() == 'OVERDUE') return true;
    if (postReviewDueAt == null) return false;
    final ref = now ?? DateTime.now();
    return postReviewDueAt!.isBefore(ref);
  }

  String get displayApplicant =>
      applicantName.trim().isNotEmpty ? applicantName.trim() : applicantUsername;

  String get displayCoApprover =>
      coApproverName.trim().isNotEmpty ? coApproverName.trim() : coApproverUsername;

  String get statusLabel => statusLabelOf(status);

  String postReviewLabel({DateTime? now}) =>
      postReviewStatusLabelOf(postReviewStatus, overdue: isOverdue(now: now));

  String overdueHint({DateTime? now}) => formatOverdueHint(
        postReviewDueAt,
        postReviewStatus: postReviewStatus,
        now: now,
      );

  static String statusLabelOf(String status) {
    switch (status.trim().toUpperCase()) {
      case 'PENDING_CONFIRM':
        return '待联合确认';
      case 'ACTIVE':
        return '豁免生效中';
      case 'EXPIRED':
        return '已到期';
      case 'REVOKED':
        return '已吊销';
      default:
        return status.isEmpty ? '未知状态' : status;
    }
  }

  static String postReviewStatusLabelOf(
    String postReviewStatus, {
    bool overdue = false,
  }) {
    final norm = postReviewStatus.trim().toUpperCase();
    if (norm == 'COMPLETED') return '已完成补审';
    if (norm == 'OVERDUE' || overdue) return '补审已逾期';
    if (norm == 'PENDING_REVIEW') return '待 24h 补审';
    return postReviewStatus.isEmpty ? '待 24h 补审' : postReviewStatus;
  }

  static String formatOverdueHint(
    DateTime? dueAt, {
    String postReviewStatus = 'PENDING_REVIEW',
    DateTime? now,
  }) {
    final norm = postReviewStatus.trim().toUpperCase();
    if (norm == 'COMPLETED') {
      return '已归档复盘';
    }
    if (dueAt == null) {
      return norm == 'OVERDUE' ? '事后补审已逾期，请立即补审' : '待 24 小时内完成事后补审';
    }
    final ref = now ?? DateTime.now();
    final diff = dueAt.difference(ref);
    if (diff.isNegative || norm == 'OVERDUE') {
      final overdueMinutes = diff.isNegative ? diff.inMinutes.abs() : 0;
      if (overdueMinutes >= 60) {
        final hours = overdueMinutes ~/ 60;
        final mins = overdueMinutes % 60;
        return mins > 0 ? '已逾期 $hours 小时 $mins 分钟' : '已逾期 $hours 小时';
      }
      if (overdueMinutes > 0) {
        return '已逾期 $overdueMinutes 分钟';
      }
      return '事后补审已逾期，请立即补审';
    }
    final remainMinutes = diff.inMinutes;
    if (remainMinutes >= 60) {
      final hours = remainMinutes ~/ 60;
      final mins = remainMinutes % 60;
      return mins > 0 ? '剩余 $hours 小时 $mins 分钟截止' : '剩余 $hours 小时截止';
    }
    final safeMins = remainMinutes < 1 ? 1 : remainMinutes;
    return '剩余 $safeMins 分钟截止';
  }

  factory BreakGlassRecord.fromJson(Map<String, dynamic> json) {
    return BreakGlassRecord(
      id: json['id'] is int
          ? json['id'] as int
          : int.tryParse(json['id']?.toString() ?? '0') ?? 0,
      incidentNo: (json['incidentNo'] ?? '').toString(),
      instanceId: json['instanceId'] is int
          ? json['instanceId'] as int
          : int.tryParse(json['instanceId']?.toString() ?? ''),
      instanceName: (json['instanceName'] ??
              (json['instanceId'] != null ? '实例 #${json['instanceId']}' : '未知实例'))
          .toString(),
      dbName: (json['dbName'] ?? '').toString(),
      reason: (json['reason'] ?? '').toString(),
      applicantUsername: (json['applicantUsername'] ?? '').toString(),
      applicantName: (json['applicantName'] ?? '').toString(),
      coApproverUsername: (json['coApproverUsername'] ?? '').toString(),
      coApproverName: (json['coApproverName'] ?? '').toString(),
      status: (json['status'] ?? 'PENDING_CONFIRM').toString().toUpperCase(),
      grantedAt: parseFlexibleDateTime(json['grantedAt']),
      expiresAt: parseFlexibleDateTime(json['expiresAt']),
      postReviewDueAt: parseFlexibleDateTime(json['postReviewDueAt']),
      postReviewStatus:
          (json['postReviewStatus'] ?? 'PENDING_REVIEW').toString().toUpperCase(),
      postReviewBy: json['postReviewBy']?.toString(),
      postReviewNotes: json['postReviewNotes']?.toString(),
      rootCause: json['rootCause']?.toString(),
      postReviewedAt: parseFlexibleDateTime(json['postReviewedAt']),
      createdAt: parseFlexibleDateTime(json['createdAt']),
    );
  }
}
