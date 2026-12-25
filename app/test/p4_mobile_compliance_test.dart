import 'package:flutter/material.dart';
import 'package:flutter_test/flutter_test.dart';
import 'package:pacer_app/models/compliance_models.dart';
import 'package:pacer_app/screens/break_glass_screen.dart';
import 'package:pacer_app/widgets/step_up_mfa_dialog.dart';
import 'package:pacer_app/widgets/ticket_pr_comments_card.dart';

void main() {
  group('Step-Up MFA A0428 detection helper', () {
    test('detects A0428 across ApiException, Map, and String errors', () {
      const stepUpErr = ApiException(
        code: 'A0428',
        message: '该高危操作已开启二次身份核验',
        statusCode: 400,
      );
      const lowerStepUpErr = ApiException(
        code: 'a0428',
        message: 'step-up required',
      );
      const forbiddenErr = ApiException(
        code: 'A0403',
        message: '无权限操作',
        statusCode: 403,
      );

      expect(stepUpErr.isStepUpRequired, isTrue);
      expect(StepUpMfaDialog.isStepUpRequiredError(stepUpErr), isTrue);
      expect(StepUpMfaDialog.isStepUpRequiredError(lowerStepUpErr), isTrue);
      expect(
        StepUpMfaDialog.isStepUpRequiredError(
          {'code': 'A0428', 'message': 'need mfa'},
        ),
        isTrue,
      );
      expect(
        StepUpMfaDialog.isStepUpRequiredError(Exception('server returned A0428')),
        isTrue,
      );

      expect(forbiddenErr.isStepUpRequired, isFalse);
      expect(StepUpMfaDialog.isStepUpRequiredError(forbiddenErr), isFalse);
      expect(
        StepUpMfaDialog.isStepUpRequiredError({'code': 'A0400'}),
        isFalse,
      );
      expect(StepUpMfaDialog.isStepUpRequiredError(null), isFalse);
      expect(
        StepUpMfaDialog.isStepUpRequiredError(Exception('network timeout')),
        isFalse,
      );
    });

    test('parses StepUpStatus for TOTP, password fallback, and bind required', () {
      final totpStatus = StepUpStatus.fromJson({
        'stepUpMfaEnabled': true,
        'ttlSeconds': 300,
        'allowPasswordFallback': false,
        'userTotpEnabled': true,
        'recommendedMethod': 'TOTP',
      });
      expect(totpStatus.userTotpEnabled, isTrue);
      expect(totpStatus.requiresTotpBinding, isFalse);
      expect(totpStatus.ttlSeconds, 300);

      final fallbackStatus = StepUpStatus.fromJson({
        'stepUpMfaEnabled': true,
        'stepUpTtlSeconds': 180,
        'allowPasswordFallback': true,
        'totpEnabled': false,
      });
      expect(fallbackStatus.userTotpEnabled, isFalse);
      expect(fallbackStatus.allowPasswordFallback, isTrue);
      expect(fallbackStatus.requiresTotpBinding, isFalse);
      expect(fallbackStatus.recommendedMethod, 'PASSWORD_FALLBACK');
      expect(fallbackStatus.ttlSeconds, 180);

      final bindRequiredStatus = StepUpStatus.fromJson({
        'stepUpMfaEnabled': true,
        'allowPasswordFallback': false,
        'userTotpEnabled': false,
      });
      expect(bindRequiredStatus.requiresTotpBinding, isTrue);
      expect(bindRequiredStatus.recommendedMethod, 'BIND_TOTP_REQUIRED');
    });
  });

  group('Break-Glass status label and overdue formatting', () {
    test('maps lifecycle and post-review status labels accurately', () {
      expect(BreakGlassRecord.statusLabelOf('PENDING_CONFIRM'), '待联合确认');
      expect(BreakGlassRecord.statusLabelOf('ACTIVE'), '豁免生效中');
      expect(BreakGlassRecord.statusLabelOf('EXPIRED'), '已到期');
      expect(BreakGlassRecord.statusLabelOf('REVOKED'), '已吊销');

      expect(
        BreakGlassRecord.postReviewStatusLabelOf('PENDING_REVIEW'),
        '待 24h 补审',
      );
      expect(
        BreakGlassRecord.postReviewStatusLabelOf('PENDING_REVIEW', overdue: true),
        '补审已逾期',
      );
      expect(
        BreakGlassRecord.postReviewStatusLabelOf('OVERDUE'),
        '补审已逾期',
      );
      expect(
        BreakGlassRecord.postReviewStatusLabelOf('COMPLETED'),
        '已完成补审',
      );
    });

    test('formats remaining time, overdue duration, and completed review hints', () {
      final now = DateTime(2026, 12, 25, 12, 0);

      expect(
        BreakGlassRecord.formatOverdueHint(
          now.add(const Duration(hours: 5, minutes: 30)),
          postReviewStatus: 'PENDING_REVIEW',
          now: now,
        ),
        '剩余 5 小时 30 分钟截止',
      );

      expect(
        BreakGlassRecord.formatOverdueHint(
          now.add(const Duration(minutes: 25)),
          postReviewStatus: 'PENDING_REVIEW',
          now: now,
        ),
        '剩余 25 分钟截止',
      );

      expect(
        BreakGlassRecord.formatOverdueHint(
          now.subtract(const Duration(hours: 2, minutes: 15)),
          postReviewStatus: 'PENDING_REVIEW',
          now: now,
        ),
        '已逾期 2 小时 15 分钟',
      );

      expect(
        BreakGlassRecord.formatOverdueHint(
          now.subtract(const Duration(minutes: 40)),
          postReviewStatus: 'OVERDUE',
          now: now,
        ),
        '已逾期 40 分钟',
      );

      expect(
        BreakGlassRecord.formatOverdueHint(
          now.subtract(const Duration(hours: 10)),
          postReviewStatus: 'COMPLETED',
          now: now,
        ),
        '已归档复盘',
      );
    });

    test('computes isOverdue and parses BreakGlassRecord from JSON', () {
      final now = DateTime(2026, 12, 25, 12, 0);
      final duePast = now.subtract(const Duration(hours: 3));
      final record = BreakGlassRecord.fromJson({
        'id': 42,
        'incidentNo': 'INC-2026-088',
        'instanceId': 7,
        'instanceName': 'prod-orders-01',
        'dbName': 'db_orders',
        'reason': '大促故障应急修复锁表索引',
        'applicantUsername': 'dev_zhang',
        'applicantName': '张工',
        'coApproverUsername': 'dba_li',
        'coApproverName': '李工',
        'status': 'ACTIVE',
        'postReviewStatus': 'PENDING_REVIEW',
        'postReviewDueAt': duePast.millisecondsSinceEpoch,
      });

      expect(record.id, 42);
      expect(record.isActive, isTrue);
      expect(record.canConfirm, isFalse);
      expect(record.canSubmitPostReview, isTrue);
      expect(record.isOverdue(now: now), isTrue);
      expect(record.postReviewLabel(now: now), '补审已逾期');
      expect(record.overdueHint(now: now), '已逾期 3 小时');
    });
  });

  group('PR review comment line formatting', () {
    test('formats single line, multi-line range, and clamps invalid line numbers', () {
      expect(formatCommentLineBadge(12), 'L12');
      expect(formatCommentLineBadge(12, endLineNumber: 12), 'L12');
      expect(formatCommentLineBadge(12, endLineNumber: 15), 'L12-L15');
      expect(formatCommentLineBadge(0), 'L1');
      expect(formatCommentLineBadge(-5), 'L1');
    });

    test('parses TicketReviewComment from JSON with line badge and author fallback', () {
      final comment = TicketReviewComment.fromJson({
        'id': 101,
        'ticketId': '8899',
        'lineNumber': 12,
        'endLineNumber': 14,
        'authorUsername': 'dba_chen',
        'authorName': '陈工',
        'content': '请补充复合索引并在 WHERE 中限定主键区间',
        'status': 'OPEN',
      });

      expect(comment.lineBadge, 'L12-L14');
      expect(comment.displayAuthor, '陈工');
      expect(comment.isResolved, isFalse);
      expect(comment.statusLabel, '待处理');

      final resolvedComment = TicketReviewComment.fromJson({
        'id': 102,
        'ticketId': '8899',
        'lineNumber': 7,
        'authorUsername': 'dba_wang',
        'authorName': '',
        'content': '已核对回滚语句',
        'status': 'RESOLVED',
        'resolvedBy': 'dba_wang',
      });

      expect(resolvedComment.lineBadge, 'L7');
      expect(resolvedComment.displayAuthor, 'dba_wang');
      expect(resolvedComment.isResolved, isTrue);
      expect(resolvedComment.statusLabel, '已解决');
    });
  });

  group('Widget integration checks', () {
    testWidgets('StepUpMfaDialog submits TOTP and returns verified token',
        (WidgetTester tester) async {
      String? capturedToken;
      String? sentTotp;

      await tester.pumpWidget(
        MaterialApp(
          home: Builder(
            builder: (context) => Scaffold(
              body: ElevatedButton(
                onPressed: () async {
                  capturedToken = await StepUpMfaDialog.show(
                    context,
                    actionCode: 'DANGEROUS_DDL',
                    targetRef: '9001',
                    statusLoader: () async => const StepUpStatus(
                      stepUpMfaEnabled: true,
                      userTotpEnabled: true,
                      allowPasswordFallback: false,
                    ),
                    verifier: (action, target, {totpCode, passwordFallback}) async {
                      sentTotp = totpCode;
                      return StepUpVerifyResult(
                        stepUpToken: 'stepup_tok_ok_123',
                        actionCode: action,
                        targetRef: target,
                      );
                    },
                  );
                },
                child: const Text('open'),
              ),
            ),
          ),
        ),
      );

      await tester.tap(find.text('open'));
      await tester.pumpAndSettle();

      expect(find.text('高危操作二次身份核验'), findsOneWidget);
      await tester.enterText(find.byKey(const Key('step_up_totp_field')), '654321');
      await tester.tap(find.byKey(const Key('step_up_submit_button')));
      await tester.pumpAndSettle();

      expect(sentTotp, '654321');
      expect(capturedToken, 'stepup_tok_ok_123');
    });

    testWidgets('StepUpMfaDialog supports password fallback when 2FA is not enabled',
        (WidgetTester tester) async {
      String? capturedToken;
      String? sentPassword;

      await tester.pumpWidget(
        MaterialApp(
          home: Builder(
            builder: (context) => Scaffold(
              body: ElevatedButton(
                onPressed: () async {
                  capturedToken = await StepUpMfaDialog.show(
                    context,
                    actionCode: 'DANGEROUS_DDL',
                    targetRef: '9002',
                    statusLoader: () async => const StepUpStatus(
                      stepUpMfaEnabled: true,
                      userTotpEnabled: false,
                      allowPasswordFallback: true,
                    ),
                    verifier: (action, target, {totpCode, passwordFallback}) async {
                      sentPassword = passwordFallback;
                      return StepUpVerifyResult(
                        stepUpToken: 'stepup_pwd_tok_456',
                        actionCode: action,
                        targetRef: target,
                        verifyMethod: 'PASSWORD_FALLBACK',
                      );
                    },
                  );
                },
                child: const Text('open-pwd'),
              ),
            ),
          ),
        ),
      );

      await tester.tap(find.text('open-pwd'));
      await tester.pumpAndSettle();

      await tester.enterText(
          find.byKey(const Key('step_up_password_field')), 'Secret#2026');
      await tester.tap(find.byKey(const Key('step_up_submit_button')));
      await tester.pumpAndSettle();

      expect(sentPassword, 'Secret#2026');
      expect(capturedToken, 'stepup_pwd_tok_456');
    });

    testWidgets('TicketPrCommentsCard displays L12 badge, adds comment, and toggles resolved state',
        (WidgetTester tester) async {
      bool? lastResolvedFlag;
      int? addedLine;
      String? addedContent;

      await tester.pumpWidget(
        MaterialApp(
          home: Scaffold(
            body: SingleChildScrollView(
              child: TicketPrCommentsCard(
                ticketId: '777',
                sqlText: 'SELECT 1;\nUPDATE orders SET status = 1 WHERE id = 9;',
                loader: (_) async => const [
                  TicketReviewComment(
                    id: 1,
                    ticketId: '777',
                    lineNumber: 2,
                    authorUsername: 'dba_lin',
                    authorName: '林工',
                    content: '建议确认索引覆盖',
                    status: 'OPEN',
                  ),
                ],
                adder: (ticketId, lineNumber, content) async {
                  addedLine = lineNumber;
                  addedContent = content;
                  return TicketReviewComment(
                    id: 2,
                    ticketId: ticketId,
                    lineNumber: lineNumber,
                    authorUsername: 'dba_lin',
                    authorName: '林工',
                    content: content,
                    status: 'OPEN',
                  );
                },
                resolver: (ticketId, commentId, resolved) async {
                  lastResolvedFlag = resolved;
                  return TicketReviewComment(
                    id: commentId,
                    ticketId: ticketId,
                    lineNumber: 2,
                    authorUsername: 'dba_lin',
                    authorName: '林工',
                    content: '建议确认索引覆盖',
                    status: resolved ? 'RESOLVED' : 'OPEN',
                    resolvedBy: resolved ? 'dba_lin' : null,
                  );
                },
              ),
            ),
          ),
        ),
      );
      await tester.pumpAndSettle();

      expect(find.text('L2'), findsOneWidget);
      expect(find.text('林工'), findsOneWidget);
      expect(find.text('建议确认索引覆盖'), findsOneWidget);

      await tester.tap(find.byKey(const Key('pr_comment_add_button')));
      await tester.pumpAndSettle();
      await tester.enterText(find.byKey(const Key('pr_comment_line_field')), '12');
      await tester.enterText(
          find.byKey(const Key('pr_comment_content_field')), '补充批量限流说明');
      await tester.tap(find.byKey(const Key('pr_comment_submit_button')));
      await tester.pumpAndSettle();

      expect(addedLine, 12);
      expect(addedContent, '补充批量限流说明');
      expect(find.text('L12'), findsOneWidget);

      await tester.tap(find.byKey(const Key('pr_comment_resolve_1')));
      await tester.pumpAndSettle();

      expect(lastResolvedFlag, isTrue);
      expect(find.text('重新打开'), findsOneWidget);
    });

    testWidgets('BreakGlassScreen supports co-approval confirmation and post-review',
        (WidgetTester tester) async {
      String? confirmedCode;
      String? reviewedRootCause;

      final pendingRecord = BreakGlassRecord(
        id: 11,
        incidentNo: 'INC-2026-991',
        instanceName: 'prod-pay-01',
        dbName: 'db_pay',
        reason: '支付核心表突发锁等待抢修',
        applicantUsername: 'sre_a',
        applicantName: '王工',
        coApproverUsername: 'dba_b',
        coApproverName: '赵工',
        status: 'PENDING_CONFIRM',
        postReviewStatus: 'PENDING_REVIEW',
      );

      final overdueRecord = BreakGlassRecord(
        id: 12,
        incidentNo: 'INC-2026-990',
        instanceName: 'prod-user-01',
        dbName: 'db_user',
        reason: '登录会话紧急清理',
        applicantUsername: 'sre_a',
        applicantName: '王工',
        coApproverUsername: 'dba_b',
        coApproverName: '赵工',
        status: 'ACTIVE',
        postReviewStatus: 'OVERDUE',
        postReviewDueAt: DateTime.now().subtract(const Duration(hours: 2)),
      );

      await tester.pumpWidget(
        MaterialApp(
          home: BreakGlassScreen(
            recordsLoader: () async => [pendingRecord, overdueRecord],
            confirmHandler: (recordId, confirmCode, {totpCode}) async {
              confirmedCode = confirmCode;
              return BreakGlassRecord(
                id: recordId,
                incidentNo: pendingRecord.incidentNo,
                instanceName: pendingRecord.instanceName,
                dbName: pendingRecord.dbName,
                reason: pendingRecord.reason,
                applicantUsername: pendingRecord.applicantUsername,
                applicantName: pendingRecord.applicantName,
                coApproverUsername: pendingRecord.coApproverUsername,
                coApproverName: pendingRecord.coApproverName,
                status: 'ACTIVE',
                postReviewStatus: 'PENDING_REVIEW',
                postReviewDueAt: DateTime.now().add(const Duration(hours: 24)),
              );
            },
            postReviewHandler: (recordId, reviewNotes, rootCause, verifiedOk) async {
              reviewedRootCause = rootCause;
              return BreakGlassRecord(
                id: recordId,
                incidentNo: overdueRecord.incidentNo,
                instanceName: overdueRecord.instanceName,
                dbName: overdueRecord.dbName,
                reason: overdueRecord.reason,
                applicantUsername: overdueRecord.applicantUsername,
                applicantName: overdueRecord.applicantName,
                coApproverUsername: overdueRecord.coApproverUsername,
                coApproverName: overdueRecord.coApproverName,
                status: 'EXPIRED',
                postReviewStatus: 'COMPLETED',
                postReviewBy: 'dba_b',
                rootCause: rootCause,
                postReviewNotes: reviewNotes,
              );
            },
          ),
        ),
      );
      await tester.pumpAndSettle();

      expect(find.text('INC-2026-991'), findsOneWidget);
      expect(find.text('INC-2026-990'), findsOneWidget);

      // 联合确认破窗
      await tester.tap(find.byKey(const Key('bg_confirm_btn_11')));
      await tester.pumpAndSettle();
      await tester.enterText(
          find.byKey(const Key('bg_confirm_code_field')), '882244');
      await tester.tap(find.byKey(const Key('bg_confirm_submit_button')));
      await tester.pumpAndSettle();
      expect(confirmedCode, '882244');

      // 24h 事后复盘补审
      await tester.drag(find.byType(ListView), const Offset(0, -400));
      await tester.pumpAndSettle();
      await tester.ensureVisible(find.byKey(const Key('bg_review_btn_12')));
      await tester.pumpAndSettle();
      await tester.tap(find.byKey(const Key('bg_review_btn_12')));
      await tester.pumpAndSettle();
      await tester.enterText(
        find.byKey(const Key('bg_review_root_cause_field')),
        '会话热点表缺少定期清理任务',
      );
      await tester.enterText(
        find.byKey(const Key('bg_review_notes_field')),
        '核对执行影响行数一致，合规通过',
      );
      await tester.tap(find.byKey(const Key('bg_review_submit_button')));
      await tester.pumpAndSettle();
      expect(reviewedRootCause, '会话热点表缺少定期清理任务');
    });
  });
}
