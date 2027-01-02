import 'package:flutter/foundation.dart' show kDebugMode;
import 'package:flutter/material.dart';
import '../../services/auth_service.dart';
import '../../services/ticket_service.dart';
import '../../theme/pacer_theme.dart';

typedef TicketApproveCommitCallback = Future<void> Function({
  required String executionMode,
  String? scheduledTime,
  required int batchSize,
  required int intervalMs,
  required String comment,
});

/// 生产变更工单驳回弹窗
void showTicketRejectDialog({
  required BuildContext context,
  required int ticketId,
  required VoidCallback onRejectedSuccess,
}) {
  final reasonController = TextEditingController();
  showDialog<void>(
    context: context,
    builder: (ctx) => AlertDialog(
      title: const Text(
        '驳回变更工单',
        style: TextStyle(fontSize: 16, fontWeight: FontWeight.bold),
      ),
      content: Column(
        mainAxisSize: MainAxisSize.min,
        crossAxisAlignment: CrossAxisAlignment.start,
        children: [
          const Text(
            '请填写具体的风控违规原因或修改建议：',
            style: TextStyle(fontSize: 13, color: Color(0xFF64748B)),
          ),
          const SizedBox(height: 10),
          TextField(
            controller: reasonController,
            maxLines: 3,
            decoration: const InputDecoration(
              hintText: '如：未命中复合索引、批量操作缺少限制、请收敛权限等',
              hintStyle: TextStyle(fontSize: 12),
            ),
          ),
        ],
      ),
      actions: [
        TextButton(
          onPressed: () => Navigator.of(ctx).pop(),
          child: const Text('取消'),
        ),
        ElevatedButton(
          style: ElevatedButton.styleFrom(backgroundColor: PacerTheme.riskHigh),
          onPressed: () async {
            final reason = reasonController.text.trim();
            if (reason.isEmpty) {
              ScaffoldMessenger.of(context).showSnackBar(
                const SnackBar(
                  content: Text('请先填写驳回原因后再提交'),
                  backgroundColor: PacerTheme.riskMedium,
                ),
              );
              return;
            }
            Navigator.of(ctx).pop();
            try {
              final success = await TicketService().rejectTicket(
                ticketId: ticketId,
                reason: reason,
              );
              if (!context.mounted) return;
              if (success) {
                ScaffoldMessenger.of(context).showSnackBar(
                  const SnackBar(content: Text('已驳回工单，并触发告警通知申请人')),
                );
                onRejectedSuccess();
              } else {
                ScaffoldMessenger.of(context).showSnackBar(
                  SnackBar(
                    content: Text(
                      TicketService().errorMessage ?? '驳回工单失败，请检查网络连接后重试',
                    ),
                    backgroundColor: PacerTheme.riskHigh,
                  ),
                );
              }
            } catch (e) {
              if (!context.mounted) return;
              ScaffoldMessenger.of(context).showSnackBar(
                SnackBar(
                  content: Text('驳回工单异常：$e'),
                  backgroundColor: PacerTheme.riskHigh,
                ),
              );
            }
          },
          child: const Text('确认驳回'),
        ),
      ],
    ),
  ).whenComplete(() {
    WidgetsBinding.instance.addPostFrameCallback((_) {
      reasonController.dispose();
    });
  });
}

/// 生产变更工单催办确认弹窗
void showTicketUrgeDialog({
  required BuildContext context,
  required int ticketId,
}) {
  showDialog<void>(
    context: context,
    builder: (ctx) => AlertDialog(
      title: const Text(
        '生产工单催办',
        style: TextStyle(fontSize: 16, fontWeight: FontWeight.bold),
      ),
      content: const Text(
        '将向当前审批席、生产 DBA 及架构专家发送多渠道加急短信与通知，确定催办？',
        style: TextStyle(fontSize: 13, color: Color(0xFF475569)),
      ),
      actions: [
        TextButton(
          onPressed: () => Navigator.of(ctx).pop(),
          child: const Text('取消'),
        ),
        ElevatedButton(
          onPressed: () async {
            Navigator.of(ctx).pop();
            try {
              final success = await TicketService().urgeTicket(ticketId);
              if (!context.mounted) return;
              if (success) {
                ScaffoldMessenger.of(context).showSnackBar(
                  const SnackBar(content: Text('催办指令已发出，当前排队优先级已提升')),
                );
              } else {
                ScaffoldMessenger.of(context).showSnackBar(
                  const SnackBar(
                    content: Text('催办指令发送失败，请检查网络连接后重试'),
                    backgroundColor: PacerTheme.riskHigh,
                  ),
                );
              }
            } catch (e) {
              if (!context.mounted) return;
              ScaffoldMessenger.of(context).showSnackBar(
                SnackBar(
                  content: Text('催办请求异常：$e'),
                  backgroundColor: PacerTheme.riskHigh,
                ),
              );
            }
          },
          child: const Text('发送催办'),
        ),
      ],
    ),
  );
}

/// 生产审批与微批步态控速配置底部弹窗
void showTicketApprovalSheet({
  required BuildContext context,
  required TicketApproveCommitCallback onCommit,
}) {
  String executionMode = 'SCHEDULED';
  int batchSize = 1000;
  int intervalMs = 20;
  final commentController =
      TextEditingController(text: '同意执行，已配置 Pacer 微批步态安全控速');
  final credentialController = TextEditingController();
  bool obscureCredential = true;
  final now = DateTime.now();
  DateTime scheduledDate = DateTime(now.year, now.month, now.day, 23, 30);
  if (scheduledDate.isBefore(now)) {
    scheduledDate = scheduledDate.add(const Duration(days: 1));
  }

  String formatDateTime(DateTime dt) {
    return '${dt.year}-${dt.month.toString().padLeft(2, '0')}-${dt.day.toString().padLeft(2, '0')} '
        '${dt.hour.toString().padLeft(2, '0')}:${dt.minute.toString().padLeft(2, '0')}:00';
  }

  showModalBottomSheet<void>(
    context: context,
    isScrollControlled: true,
    backgroundColor: Colors.transparent,
    builder: (ctx) => StatefulBuilder(
      builder: (sheetCtx, setSheetState) {
        final bottomInset = MediaQuery.of(sheetCtx).viewInsets.bottom;
        final maxHeight = MediaQuery.of(sheetCtx).size.height * 0.85;
        final cs = Theme.of(sheetCtx).colorScheme;
        final isDark = Theme.of(sheetCtx).brightness == Brightness.dark;
        final labelColor =
            isDark ? const Color(0xFFCBD5E1) : const Color(0xFF334155);

        return Padding(
          padding: EdgeInsets.only(bottom: bottomInset),
          child: ConstrainedBox(
            constraints: BoxConstraints(maxHeight: maxHeight),
            child: Material(
              color: cs.surface,
              borderRadius:
                  const BorderRadius.vertical(top: Radius.circular(20)),
              child: Padding(
                padding: const EdgeInsets.fromLTRB(20, 16, 20, 20),
                child: Column(
                  mainAxisSize: MainAxisSize.min,
                  crossAxisAlignment: CrossAxisAlignment.start,
                  children: [
                    Center(
                      child: Container(
                        width: 40,
                        height: 4,
                        decoration: BoxDecoration(
                          color: const Color(0xFFCBD5E1),
                          borderRadius: BorderRadius.circular(2),
                        ),
                      ),
                    ),
                    const SizedBox(height: 16),
                    Row(
                      children: [
                        const Icon(
                          Icons.verified,
                          color: PacerTheme.accentCyan,
                          size: 22,
                        ),
                        const SizedBox(width: 8),
                        Expanded(
                          child: Text(
                            'Pacer 生产审批与步态配置',
                            style: TextStyle(
                              fontSize: 17,
                              fontWeight: FontWeight.bold,
                              color: cs.onSurface,
                            ),
                            overflow: TextOverflow.ellipsis,
                          ),
                        ),
                        IconButton(
                          icon: const Icon(Icons.close, size: 20),
                          onPressed: () => Navigator.of(ctx).pop(),
                        ),
                      ],
                    ),
                    const Divider(height: 20),
                    Flexible(
                      child: SingleChildScrollView(
                        child: Column(
                          crossAxisAlignment: CrossAxisAlignment.start,
                          children: [
                            Text(
                              '1. 选择执行模式 (Execution Mode)',
                              style: TextStyle(
                                fontSize: 13,
                                fontWeight: FontWeight.bold,
                                color: labelColor,
                              ),
                            ),
                            const SizedBox(height: 8),
                            Row(
                              children: [
                                _buildModeOption(
                                  sheetCtx,
                                  label: '定时低峰窗口',
                                  icon: Icons.alarm,
                                  selected: executionMode == 'SCHEDULED',
                                  onTap: () => setSheetState(
                                    () => executionMode = 'SCHEDULED',
                                  ),
                                ),
                                const SizedBox(width: 8),
                                _buildModeOption(
                                  sheetCtx,
                                  label: '立即流式执行',
                                  icon: Icons.flash_on,
                                  selected: executionMode == 'IMMEDIATE',
                                  onTap: () => setSheetState(
                                    () => executionMode = 'IMMEDIATE',
                                  ),
                                ),
                                const SizedBox(width: 8),
                                _buildModeOption(
                                  sheetCtx,
                                  label: '线下 DBA 托管',
                                  icon: Icons.shield,
                                  selected: executionMode == 'MANUAL_DBA',
                                  onTap: () => setSheetState(
                                    () => executionMode = 'MANUAL_DBA',
                                  ),
                                ),
                              ],
                            ),
                            if (executionMode == 'SCHEDULED') ...[
                              const SizedBox(height: 14),
                              Container(
                                padding: const EdgeInsets.all(12),
                                decoration: BoxDecoration(
                                  color: const Color(0xFF8B5CF6)
                                      .withValues(alpha: isDark ? 0.16 : 0.08),
                                  borderRadius: BorderRadius.circular(10),
                                  border: Border.all(
                                    color: const Color(0xFF8B5CF6)
                                        .withValues(alpha: 0.35),
                                  ),
                                ),
                                child: Column(
                                  crossAxisAlignment: CrossAxisAlignment.start,
                                  children: [
                                    Row(
                                      children: [
                                        const Icon(
                                          Icons.calendar_month,
                                          color: Color(0xFF8B5CF6),
                                          size: 18,
                                        ),
                                        const SizedBox(width: 8),
                                        Expanded(
                                          child: Text(
                                            '计划执行窗口: ${formatDateTime(scheduledDate)}',
                                            style: const TextStyle(
                                              fontSize: 12.5,
                                              color: Color(0xFF7C3AED),
                                              fontWeight: FontWeight.bold,
                                            ),
                                          ),
                                        ),
                                        TextButton.icon(
                                          style: TextButton.styleFrom(
                                            padding: const EdgeInsets.symmetric(
                                              horizontal: 8,
                                              vertical: 4,
                                            ),
                                            minimumSize: Size.zero,
                                            tapTargetSize: MaterialTapTargetSize
                                                .shrinkWrap,
                                          ),
                                          onPressed: () async {
                                            final pickedDate =
                                                await showDatePicker(
                                              context: sheetCtx,
                                              initialDate: scheduledDate,
                                              firstDate: DateTime.now(),
                                              lastDate: DateTime.now()
                                                  .add(const Duration(days: 30)),
                                            );
                                            if (pickedDate == null ||
                                                !sheetCtx.mounted) {
                                              return;
                                            }
                                            final pickedTime =
                                                await showTimePicker(
                                              context: sheetCtx,
                                              initialTime: TimeOfDay.fromDateTime(
                                                scheduledDate,
                                              ),
                                            );
                                            if (pickedTime == null) return;
                                            setSheetState(() {
                                              scheduledDate = DateTime(
                                                pickedDate.year,
                                                pickedDate.month,
                                                pickedDate.day,
                                                pickedTime.hour,
                                                pickedTime.minute,
                                              );
                                            });
                                          },
                                          icon: const Icon(
                                            Icons.edit_calendar,
                                            size: 15,
                                            color: Color(0xFF7C3AED),
                                          ),
                                          label: const Text(
                                            '自定义时间',
                                            style: TextStyle(
                                              fontSize: 12,
                                              color: Color(0xFF7C3AED),
                                            ),
                                          ),
                                        ),
                                      ],
                                    ),
                                    const SizedBox(height: 8),
                                    Wrap(
                                      spacing: 8,
                                      children: [
                                        ActionChip(
                                          label: const Text(
                                            '🌙 今晚 23:30',
                                            style: TextStyle(fontSize: 11),
                                          ),
                                          visualDensity: VisualDensity.compact,
                                          onPressed: () {
                                            final n = DateTime.now();
                                            setSheetState(() {
                                              scheduledDate = DateTime(
                                                n.year,
                                                n.month,
                                                n.day,
                                                23,
                                                30,
                                              );
                                            });
                                          },
                                        ),
                                        ActionChip(
                                          label: const Text(
                                            '⏰ 次日凌晨 02:00',
                                            style: TextStyle(fontSize: 11),
                                          ),
                                          visualDensity: VisualDensity.compact,
                                          onPressed: () {
                                            final n = DateTime.now()
                                                .add(const Duration(days: 1));
                                            setSheetState(() {
                                              scheduledDate = DateTime(
                                                n.year,
                                                n.month,
                                                n.day,
                                                2,
                                                0,
                                              );
                                            });
                                          },
                                        ),
                                        ActionChip(
                                          label: const Text(
                                            '🌅 次日清晨 05:00',
                                            style: TextStyle(fontSize: 11),
                                          ),
                                          visualDensity: VisualDensity.compact,
                                          onPressed: () {
                                            final n = DateTime.now()
                                                .add(const Duration(days: 1));
                                            setSheetState(() {
                                              scheduledDate = DateTime(
                                                n.year,
                                                n.month,
                                                n.day,
                                                5,
                                                0,
                                              );
                                            });
                                          },
                                        ),
                                      ],
                                    ),
                                  ],
                                ),
                              ),
                            ],
                            const SizedBox(height: 20),
                            Container(
                              padding: const EdgeInsets.all(14),
                              decoration: BoxDecoration(
                                color: PacerTheme.riskLow
                                    .withValues(alpha: isDark ? 0.14 : 0.08),
                                borderRadius: BorderRadius.circular(10),
                                border: Border.all(
                                  color: PacerTheme.riskLow
                                      .withValues(alpha: 0.35),
                                ),
                              ),
                              child: Column(
                                crossAxisAlignment: CrossAxisAlignment.start,
                                children: [
                                  const Row(
                                    children: [
                                      Icon(
                                        Icons.tune,
                                        color: Color(0xFF10B981),
                                        size: 18,
                                      ),
                                      SizedBox(width: 6),
                                      Expanded(
                                        child: Text(
                                          '2. 稳骥 Pacer 微批步态安全控速 (零抖动引擎)',
                                          style: TextStyle(
                                            fontSize: 13,
                                            fontWeight: FontWeight.bold,
                                            color: Color(0xFF10B981),
                                          ),
                                        ),
                                      ),
                                    ],
                                  ),
                                  const SizedBox(height: 12),
                                  Row(
                                    mainAxisAlignment:
                                        MainAxisAlignment.spaceBetween,
                                    children: [
                                      Text(
                                        '单批数据量 (Rows/Batch):',
                                        style: TextStyle(
                                          fontSize: 12,
                                          color: labelColor,
                                        ),
                                      ),
                                      Text(
                                        '$batchSize 行/批',
                                        style: const TextStyle(
                                          fontSize: 13,
                                          fontWeight: FontWeight.bold,
                                          color: PacerTheme.primaryBlue,
                                        ),
                                      ),
                                    ],
                                  ),
                                  Slider(
                                    value: batchSize.toDouble(),
                                    min: 500,
                                    max: 5000,
                                    divisions: 9,
                                    activeColor: const Color(0xFF10B981),
                                    onChanged: (val) => setSheetState(
                                      () => batchSize = val.toInt(),
                                    ),
                                  ),
                                  Row(
                                    mainAxisAlignment:
                                        MainAxisAlignment.spaceBetween,
                                    children: [
                                      Text(
                                        '批次休眠间隔 (Interval):',
                                        style: TextStyle(
                                          fontSize: 12,
                                          color: labelColor,
                                        ),
                                      ),
                                      Text(
                                        '$intervalMs ms',
                                        style: const TextStyle(
                                          fontSize: 13,
                                          fontWeight: FontWeight.bold,
                                          color: PacerTheme.primaryBlue,
                                        ),
                                      ),
                                    ],
                                  ),
                                  Slider(
                                    value: intervalMs.toDouble(),
                                    min: 10,
                                    max: 100,
                                    divisions: 9,
                                    activeColor: const Color(0xFF10B981),
                                    onChanged: (val) => setSheetState(
                                      () => intervalMs = val.toInt(),
                                    ),
                                  ),
                                  const Divider(height: 16),
                                  Text(
                                    '💡 步态推演预估: 吞吐约 ${(batchSize / (intervalMs + 5) * 1000).toInt()} 行/秒，锁持有耗时 < 3ms，主从复制延迟增量 ~0ms。',
                                    style: const TextStyle(
                                      fontSize: 11,
                                      color: Color(0xFF10B981),
                                    ),
                                  ),
                                ],
                              ),
                            ),
                            const SizedBox(height: 20),
                            Text(
                              '3. 审批决策批注',
                              style: TextStyle(
                                fontSize: 13,
                                fontWeight: FontWeight.bold,
                                color: labelColor,
                              ),
                            ),
                            const SizedBox(height: 8),
                            TextField(
                              controller: commentController,
                              maxLines: 2,
                              decoration: const InputDecoration(
                                hintText: '输入审批批注...',
                                hintStyle: TextStyle(fontSize: 12),
                              ),
                            ),
                            const SizedBox(height: 16),
                            Text(
                              kDebugMode
                                  ? '4. 安全密码 / 口令二次核验（调试模式选填）'
                                  : '4. 安全密码 / 口令二次核验（必填）',
                              style: TextStyle(
                                fontSize: 13,
                                fontWeight: FontWeight.bold,
                                color: labelColor,
                              ),
                            ),
                            const SizedBox(height: 8),
                            TextField(
                              controller: credentialController,
                              obscureText: obscureCredential,
                              decoration: InputDecoration(
                                hintText: '请输入当前审批账号密码或访问令牌以确认放行',
                                hintStyle: const TextStyle(fontSize: 12),
                                prefixIcon:
                                    const Icon(Icons.lock_outline, size: 18),
                                suffixIcon: IconButton(
                                  icon: Icon(
                                    obscureCredential
                                        ? Icons.visibility_off
                                        : Icons.visibility,
                                    size: 18,
                                  ),
                                  onPressed: () => setSheetState(
                                    () =>
                                        obscureCredential = !obscureCredential,
                                  ),
                                ),
                              ),
                            ),
                          ],
                        ),
                      ),
                    ),
                    const SizedBox(height: 12),
                    ElevatedButton.icon(
                      onPressed: () async {
                        final commentText = commentController.text.trim();
                        final secret = credentialController.text.trim();
                        if (!kDebugMode && secret.isEmpty) {
                          ScaffoldMessenger.of(context).showSnackBar(
                            const SnackBar(
                              content: Text('请先输入当前账号密码或安全口令完成审批核验'),
                              backgroundColor: PacerTheme.riskMedium,
                            ),
                          );
                          return;
                        }
                        Navigator.of(ctx).pop();

                        final verified = await AuthService()
                            .loginWithBiometrics(passwordOrToken: secret);
                        if (!context.mounted) return;
                        if (!verified) {
                          ScaffoldMessenger.of(context).showSnackBar(
                            SnackBar(
                              content: Text(
                                AuthService().lastError ?? '身份核验未通过，已取消审批操作',
                              ),
                              backgroundColor: PacerTheme.riskHigh,
                            ),
                          );
                          return;
                        }

                        final formattedDate = formatDateTime(scheduledDate);
                        await onCommit(
                          executionMode: executionMode,
                          scheduledTime: executionMode == 'SCHEDULED'
                              ? formattedDate
                              : null,
                          batchSize: batchSize,
                          intervalMs: intervalMs,
                          comment: commentText,
                        );
                      },
                      icon: const Icon(Icons.verified_user_outlined, size: 20),
                      label: const Center(
                        child: Text(
                          '安全核验并批准执行',
                          style: TextStyle(
                            fontSize: 15,
                            fontWeight: FontWeight.bold,
                          ),
                        ),
                      ),
                    ),
                  ],
                ),
              ),
            ),
          ),
        );
      },
    ),
  ).whenComplete(() {
    WidgetsBinding.instance.addPostFrameCallback((_) {
      commentController.dispose();
      credentialController.dispose();
    });
  });
}

Widget _buildModeOption(
  BuildContext context, {
  required String label,
  required IconData icon,
  required bool selected,
  required VoidCallback onTap,
}) {
  final isDark = Theme.of(context).brightness == Brightness.dark;
  return Expanded(
    child: Material(
      color: selected
          ? PacerTheme.primaryBlue.withValues(alpha: isDark ? 0.2 : 0.08)
          : (isDark ? const Color(0xFF0F172A) : const Color(0xFFF8FAFC)),
      borderRadius: BorderRadius.circular(8),
      child: InkWell(
        onTap: onTap,
        borderRadius: BorderRadius.circular(8),
        child: Container(
          padding: const EdgeInsets.symmetric(vertical: 10, horizontal: 6),
          decoration: BoxDecoration(
            borderRadius: BorderRadius.circular(8),
            border: Border.all(
              color: selected
                  ? PacerTheme.primaryBlue
                  : (isDark
                      ? const Color(0xFF334155)
                      : const Color(0xFFE2E8F0)),
              width: selected ? 1.5 : 1,
            ),
          ),
          child: Column(
            children: [
              Icon(
                icon,
                size: 20,
                color: selected
                    ? PacerTheme.primaryBlue
                    : const Color(0xFF64748B),
              ),
              const SizedBox(height: 4),
              Text(
                label,
                textAlign: TextAlign.center,
                style: TextStyle(
                  fontSize: 11,
                  fontWeight: selected ? FontWeight.bold : FontWeight.normal,
                  color: selected
                      ? PacerTheme.primaryBlue
                      : (isDark
                          ? const Color(0xFFCBD5E1)
                          : const Color(0xFF475569)),
                ),
              ),
            ],
          ),
        ),
      ),
    ),
  );
}
