import 'package:flutter/material.dart';
import '../../l10n/app_localizations.dart';
import '../../models/compliance_models.dart';
import '../../models/governance_mobile_models.dart';
import '../../services/offline_push_gateway_service.dart';
import '../../theme/pacer_theme.dart';

/// 移动治理台公共视觉原语
class GovUiHelpers {
  GovUiHelpers._();

  static Widget sectionHeader(
    BuildContext context, {
    required IconData icon,
    required String title,
    required int count,
    required Color color,
  }) {
    final cs = Theme.of(context).colorScheme;
    return Row(
      children: [
        Icon(icon, size: 18, color: color),
        const SizedBox(width: 6),
        Expanded(
          child: Text(
            '$title ($count)',
            style: TextStyle(
              fontSize: 13.5,
              fontWeight: FontWeight.bold,
              color: cs.onSurface,
            ),
          ),
        ),
      ],
    );
  }

  static Widget tagChip(String text, Color color, {bool monospace = false}) {
    return Container(
      padding: const EdgeInsets.symmetric(horizontal: 7, vertical: 2.5),
      decoration: BoxDecoration(
        color: color.withValues(alpha: 0.13),
        borderRadius: BorderRadius.circular(6),
      ),
      child: Text(
        text,
        style: TextStyle(
          fontFamily: monospace ? 'monospace' : null,
          fontSize: 11,
          fontWeight: FontWeight.w600,
          color: color,
        ),
      ),
    );
  }

  static Widget metricPill(
    String label,
    String value,
    Color accent,
    bool isDark,
  ) {
    return Expanded(
      child: Container(
        padding: const EdgeInsets.symmetric(vertical: 8, horizontal: 8),
        decoration: BoxDecoration(
          color: accent.withValues(alpha: isDark ? 0.16 : 0.08),
          borderRadius: BorderRadius.circular(10),
          border: Border.all(color: accent.withValues(alpha: 0.28)),
        ),
        child: Column(
          children: [
            Text(
              value,
              style: TextStyle(
                fontSize: 16,
                fontWeight: FontWeight.bold,
                color: accent,
              ),
            ),
            const SizedBox(height: 2),
            Text(
              label,
              maxLines: 1,
              overflow: TextOverflow.ellipsis,
              style: TextStyle(
                fontSize: 10.5,
                color:
                    isDark ? const Color(0xFFCBD5E1) : const Color(0xFF475569),
              ),
            ),
          ],
        ),
      ),
    );
  }

  static Widget errorBox(
    String message, {
    required VoidCallback onRetry,
    required bool isDark,
  }) {
    return Container(
      padding: const EdgeInsets.all(16),
      decoration: BoxDecoration(
        color: PacerTheme.riskHigh.withValues(alpha: isDark ? 0.18 : 0.08),
        borderRadius: BorderRadius.circular(12),
        border: Border.all(color: PacerTheme.riskHigh.withValues(alpha: 0.35)),
      ),
      child: Column(
        children: [
          Text(
            message,
            style: const TextStyle(fontSize: 13, color: PacerTheme.riskHigh),
          ),
          const SizedBox(height: 10),
          OutlinedButton.icon(
            onPressed: onRetry,
            icon: const Icon(Icons.refresh, size: 16),
            label: Text(appTr('retry')),
          ),
        ],
      ),
    );
  }

  static Widget emptyBox(
    BuildContext context, {
    required IconData icon,
    required String title,
    required String subtitle,
    required Color borderColor,
    required Color subtleText,
  }) {
    return Container(
      padding: const EdgeInsets.symmetric(vertical: 34, horizontal: 16),
      decoration: BoxDecoration(
        color: Theme.of(context).colorScheme.surface,
        borderRadius: BorderRadius.circular(14),
        border: Border.all(color: borderColor),
      ),
      child: Column(
        children: [
          Icon(icon, size: 38, color: subtleText),
          const SizedBox(height: 8),
          Text(
            title,
            style: TextStyle(
              fontSize: 13.5,
              fontWeight: FontWeight.w600,
              color: Theme.of(context).colorScheme.onSurface,
            ),
          ),
          const SizedBox(height: 4),
          Text(
            subtitle,
            textAlign: TextAlign.center,
            style: TextStyle(fontSize: 11.5, color: subtleText),
          ),
        ],
      ),
    );
  }

  static Color approvalStatusColor(String status) {
    switch (status.trim().toUpperCase()) {
      case 'PENDING':
        return PacerTheme.riskMedium;
      case 'APPROVED':
      case 'COMPLETED':
        return PacerTheme.riskLow;
      case 'REJECTED':
      case 'FAILED':
        return PacerTheme.riskHigh;
      default:
        return PacerTheme.accentCyan;
    }
  }
}

/// 临时库表查询权限审批卡
class GovQueryAccessApprovalCard extends StatelessWidget {
  final QueryAccessApprovalItem item;
  final bool busy;
  final VoidCallback onApprove;
  final VoidCallback onReject;

  const GovQueryAccessApprovalCard({
    super.key,
    required this.item,
    required this.busy,
    required this.onApprove,
    required this.onReject,
  });

  @override
  Widget build(BuildContext context) {
    final theme = Theme.of(context);
    final cs = theme.colorScheme;
    final isDark = theme.brightness == Brightness.dark;
    final borderColor =
        isDark ? const Color(0xFF334155) : const Color(0xFFE2E8F0);
    final subtleText =
        isDark ? const Color(0xFF94A3B8) : const Color(0xFF64748B);
    final statusColor = GovUiHelpers.approvalStatusColor(item.status);

    return Card(
      margin: const EdgeInsets.only(bottom: 12),
      elevation: 0,
      shape: RoundedRectangleBorder(
        borderRadius: BorderRadius.circular(14),
        side: BorderSide(
          color: item.isPending
              ? PacerTheme.primaryBlue.withValues(alpha: 0.45)
              : borderColor,
          width: item.isPending ? 1.3 : 1,
        ),
      ),
      child: Padding(
        padding: const EdgeInsets.all(14),
        child: Column(
          crossAxisAlignment: CrossAxisAlignment.start,
          children: [
            Row(
              children: [
                GovUiHelpers.tagChip('#QA-${item.id}', cs.primary, monospace: true),
                const SizedBox(width: 6),
                GovUiHelpers.tagChip(item.statusLabel, statusColor),
                const Spacer(),
                GovUiHelpers.tagChip('限时 ${item.expireHours}h', PacerTheme.accentCyan),
              ],
            ),
            const SizedBox(height: 10),
            Row(
              children: [
                Icon(Icons.dns_outlined, size: 15, color: subtleText),
                const SizedBox(width: 6),
                Expanded(
                  child: Text(
                    '${item.instanceName} / ${item.dbName}',
                    style: TextStyle(
                      fontSize: 13.5,
                      fontWeight: FontWeight.bold,
                      color: cs.onSurface,
                    ),
                    overflow: TextOverflow.ellipsis,
                  ),
                ),
              ],
            ),
            const SizedBox(height: 8),
            Wrap(
              spacing: 6,
              runSpacing: 6,
              children: item.tableNames.isEmpty
                  ? [GovUiHelpers.tagChip('整库 (*)', PacerTheme.riskMedium)]
                  : item.tableNames
                      .map(
                        (t) => GovUiHelpers.tagChip(
                          t == '*' ? '整库 (*)' : t,
                          t == '*'
                              ? PacerTheme.riskMedium
                              : PacerTheme.primaryBlue,
                          monospace: t != '*',
                        ),
                      )
                      .toList(),
            ),
            if (item.reason.trim().isNotEmpty) ...[
              const SizedBox(height: 8),
              Text(
                item.reason,
                style: TextStyle(
                  fontSize: 12.5,
                  color: cs.onSurface.withValues(alpha: 0.85),
                  height: 1.4,
                ),
              ),
            ],
            const SizedBox(height: 8),
            Wrap(
              spacing: 12,
              runSpacing: 4,
              children: [
                Text(
                  '申请人：${item.displayApplicant}',
                  style: TextStyle(fontSize: 11.5, color: subtleText),
                ),
                if (item.createdAt != null)
                  Text(
                    '提交：${formatCompactTimestamp(item.createdAt)}',
                    style: TextStyle(fontSize: 11.5, color: subtleText),
                  ),
              ],
            ),
            if (!item.isPending &&
                (item.approveComment?.isNotEmpty == true ||
                    item.displayApprover.isNotEmpty)) ...[
              const SizedBox(height: 8),
              Container(
                width: double.infinity,
                padding: const EdgeInsets.symmetric(horizontal: 10, vertical: 7),
                decoration: BoxDecoration(
                  color: statusColor.withValues(alpha: isDark ? 0.16 : 0.08),
                  borderRadius: BorderRadius.circular(8),
                ),
                child: Text(
                  '${item.displayApprover.isNotEmpty ? "${item.displayApprover} · " : ""}${item.approveComment ?? item.statusLabel}',
                  style: TextStyle(fontSize: 11.5, color: statusColor),
                ),
              ),
            ],
            if (item.isPending) ...[
              const SizedBox(height: 12),
              Row(
                mainAxisAlignment: MainAxisAlignment.end,
                children: [
                  OutlinedButton.icon(
                    key: Key('gov_qa_reject_${item.id}'),
                    style: OutlinedButton.styleFrom(
                      foregroundColor: PacerTheme.riskHigh,
                      side: const BorderSide(color: PacerTheme.riskHigh),
                      padding: const EdgeInsets.symmetric(horizontal: 12, vertical: 8),
                    ),
                    onPressed: busy ? null : onReject,
                    icon: const Icon(Icons.close, size: 16),
                    label: Text(appTr('reject')),
                  ),
                  const SizedBox(width: 10),
                  ElevatedButton.icon(
                    key: Key('gov_qa_approve_${item.id}'),
                    style: ElevatedButton.styleFrom(
                      backgroundColor: PacerTheme.riskLow,
                      foregroundColor: Colors.white,
                      padding: const EdgeInsets.symmetric(horizontal: 14, vertical: 8),
                    ),
                    onPressed: busy ? null : onApprove,
                    icon: busy
                        ? const SizedBox(
                            width: 14,
                            height: 14,
                            child: CircularProgressIndicator(
                              strokeWidth: 2,
                              color: Colors.white,
                            ),
                          )
                        : const Icon(Icons.check, size: 16),
                    label: Text(appTr('approve')),
                  ),
                ],
              ),
            ],
          ],
        ),
      ),
    );
  }
}

/// 异步数据导出工单审批卡
class GovDataExportApprovalCard extends StatelessWidget {
  final DataExportApprovalItem item;
  final bool busy;
  final VoidCallback onApprove;
  final VoidCallback onReject;

  const GovDataExportApprovalCard({
    super.key,
    required this.item,
    required this.busy,
    required this.onApprove,
    required this.onReject,
  });

  @override
  Widget build(BuildContext context) {
    final theme = Theme.of(context);
    final cs = theme.colorScheme;
    final isDark = theme.brightness == Brightness.dark;
    final borderColor =
        isDark ? const Color(0xFF334155) : const Color(0xFFE2E8F0);
    final subtleText =
        isDark ? const Color(0xFF94A3B8) : const Color(0xFF64748B);
    final statusColor = GovUiHelpers.approvalStatusColor(item.status);
    final codeBg = isDark ? const Color(0xFF0F172A) : const Color(0xFFF8FAFC);

    return Card(
      margin: const EdgeInsets.only(bottom: 12),
      elevation: 0,
      shape: RoundedRectangleBorder(
        borderRadius: BorderRadius.circular(14),
        side: BorderSide(
          color: item.isPending
              ? PacerTheme.riskMedium.withValues(alpha: 0.55)
              : borderColor,
          width: item.isPending ? 1.3 : 1,
        ),
      ),
      child: Padding(
        padding: const EdgeInsets.all(14),
        child: Column(
          crossAxisAlignment: CrossAxisAlignment.start,
          children: [
            Row(
              children: [
                GovUiHelpers.tagChip(
                  '#EXP-${item.id}',
                  PacerTheme.riskMedium,
                  monospace: true,
                ),
                const SizedBox(width: 6),
                GovUiHelpers.tagChip(item.statusLabel, statusColor),
                const Spacer(),
                GovUiHelpers.tagChip(
                  item.isEncryptedArchive ? '加密压缩包' : item.format,
                  item.isEncryptedArchive
                      ? PacerTheme.primaryBlue
                      : PacerTheme.accentCyan,
                ),
                const SizedBox(width: 6),
                Text(
                  '≤ ${item.maxRows} 行',
                  style: TextStyle(
                    fontSize: 11.5,
                    fontWeight: FontWeight.w600,
                    color: subtleText,
                  ),
                ),
              ],
            ),
            const SizedBox(height: 10),
            Row(
              children: [
                Icon(Icons.storage_outlined, size: 15, color: subtleText),
                const SizedBox(width: 6),
                Expanded(
                  child: Text(
                    '${item.instanceName} / ${item.dbName}',
                    style: TextStyle(
                      fontSize: 13.5,
                      fontWeight: FontWeight.bold,
                      color: cs.onSurface,
                    ),
                    overflow: TextOverflow.ellipsis,
                  ),
                ),
              ],
            ),
            if (item.sqlText.trim().isNotEmpty) ...[
              const SizedBox(height: 8),
              Container(
                width: double.infinity,
                padding: const EdgeInsets.all(10),
                decoration: BoxDecoration(
                  color: codeBg,
                  borderRadius: BorderRadius.circular(8),
                  border: Border.all(color: borderColor),
                ),
                child: Text(
                  item.sqlText.trim(),
                  maxLines: 4,
                  overflow: TextOverflow.ellipsis,
                  style: TextStyle(
                    fontFamily: 'monospace',
                    fontSize: 11.5,
                    color: cs.onSurface,
                    height: 1.4,
                  ),
                ),
              ),
            ],
            if (item.reason.trim().isNotEmpty) ...[
              const SizedBox(height: 8),
              Text(
                '导出用途：${item.reason}',
                style: TextStyle(
                  fontSize: 12,
                  color: cs.onSurface.withValues(alpha: 0.85),
                ),
              ),
            ],
            const SizedBox(height: 8),
            Wrap(
              spacing: 12,
              runSpacing: 4,
              children: [
                Text(
                  '申请人：${item.displayApplicant}',
                  style: TextStyle(fontSize: 11.5, color: subtleText),
                ),
                if (item.createdAt != null)
                  Text(
                    '提交：${formatCompactTimestamp(item.createdAt)}',
                    style: TextStyle(fontSize: 11.5, color: subtleText),
                  ),
              ],
            ),
            if (!item.isPending &&
                (item.approveComment?.isNotEmpty == true ||
                    item.displayApprover.isNotEmpty)) ...[
              const SizedBox(height: 8),
              Container(
                width: double.infinity,
                padding: const EdgeInsets.symmetric(horizontal: 10, vertical: 7),
                decoration: BoxDecoration(
                  color: statusColor.withValues(alpha: isDark ? 0.16 : 0.08),
                  borderRadius: BorderRadius.circular(8),
                ),
                child: Text(
                  '${item.displayApprover.isNotEmpty ? "${item.displayApprover} · " : ""}${item.approveComment ?? item.statusLabel}',
                  style: TextStyle(fontSize: 11.5, color: statusColor),
                ),
              ),
            ],
            if (item.isPending) ...[
              const SizedBox(height: 12),
              Row(
                mainAxisAlignment: MainAxisAlignment.end,
                children: [
                  OutlinedButton.icon(
                    key: Key('gov_de_reject_${item.id}'),
                    style: OutlinedButton.styleFrom(
                      foregroundColor: PacerTheme.riskHigh,
                      side: const BorderSide(color: PacerTheme.riskHigh),
                      padding: const EdgeInsets.symmetric(horizontal: 12, vertical: 8),
                    ),
                    onPressed: busy ? null : onReject,
                    icon: const Icon(Icons.close, size: 16),
                    label: Text(appTr('reject')),
                  ),
                  const SizedBox(width: 10),
                  ElevatedButton.icon(
                    key: Key('gov_de_approve_${item.id}'),
                    style: ElevatedButton.styleFrom(
                      backgroundColor: PacerTheme.riskLow,
                      foregroundColor: Colors.white,
                      padding: const EdgeInsets.symmetric(horizontal: 14, vertical: 8),
                    ),
                    onPressed: busy ? null : onApprove,
                    icon: busy
                        ? const SizedBox(
                            width: 14,
                            height: 14,
                            child: CircularProgressIndicator(
                              strokeWidth: 2,
                              color: Colors.white,
                            ),
                          )
                        : const Icon(Icons.check, size: 16),
                    label: Text(appTr('approve')),
                  ),
                ],
              ),
            ],
          ],
        ),
      ),
    );
  }
}

/// 审批/驳回意见输入弹窗
class GovApprovalCommentDialog extends StatefulWidget {
  final String title;
  final String summary;
  final bool approve;
  final String defaultComment;

  const GovApprovalCommentDialog({
    super.key,
    required this.title,
    required this.summary,
    required this.approve,
    required this.defaultComment,
  });

  @override
  State<GovApprovalCommentDialog> createState() =>
      _GovApprovalCommentDialogState();
}

class _GovApprovalCommentDialogState extends State<GovApprovalCommentDialog> {
  late final TextEditingController _ctrl;
  String? _errorMsg;

  @override
  void initState() {
    super.initState();
    _ctrl = TextEditingController(text: widget.defaultComment);
  }

  @override
  void dispose() {
    _ctrl.dispose();
    super.dispose();
  }

  @override
  Widget build(BuildContext context) {
    final cs = Theme.of(context).colorScheme;
    return AlertDialog(
      shape: RoundedRectangleBorder(borderRadius: BorderRadius.circular(16)),
      title: Row(
        children: [
          Icon(
            widget.approve ? Icons.check_circle_outline : Icons.block_outlined,
            color: widget.approve ? PacerTheme.riskLow : PacerTheme.riskHigh,
            size: 20,
          ),
          const SizedBox(width: 8),
          Expanded(
            child: Text(
              widget.title,
              style: const TextStyle(fontSize: 15.5, fontWeight: FontWeight.bold),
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
              Text(
                widget.summary,
                style: TextStyle(
                  fontSize: 12.5,
                  color: cs.onSurface.withValues(alpha: 0.78),
                  height: 1.4,
                ),
              ),
              const SizedBox(height: 12),
              TextField(
                key: const Key('gov_approval_comment_field'),
                controller: _ctrl,
                maxLines: 3,
                decoration: InputDecoration(
                  labelText: widget.approve ? '审批意见（可选）' : '驳回原因（必填）',
                  hintText: widget.approve ? '输入审批备注...' : '请说明驳回原因...',
                  errorText: _errorMsg,
                ),
              ),
            ],
          ),
        ),
      ),
      actions: [
        TextButton(
          onPressed: () => Navigator.of(context).pop(),
          child: Text(appTr('cancel')),
        ),
        ElevatedButton(
          key: const Key('gov_approval_confirm_btn'),
          style: ElevatedButton.styleFrom(
            backgroundColor:
                widget.approve ? PacerTheme.riskLow : PacerTheme.riskHigh,
            foregroundColor: Colors.white,
          ),
          onPressed: () {
            final text = _ctrl.text.trim();
            if (!widget.approve && text.isEmpty) {
              setState(() => _errorMsg = '驳回操作必须填写具体原因');
              return;
            }
            Navigator.of(context).pop(text);
          },
          child: Text(widget.approve ? appTr('approve') : appTr('reject')),
        ),
      ],
    );
  }
}

/// 受控脱敏应急点查结果流卡片展示
class GovLookupResultStreamView extends StatelessWidget {
  final EmergencyLookupResult result;

  const GovLookupResultStreamView({super.key, required this.result});

  @override
  Widget build(BuildContext context) {
    final theme = Theme.of(context);
    final cs = theme.colorScheme;
    final isDark = theme.brightness == Brightness.dark;
    final borderColor =
        isDark ? const Color(0xFF334155) : const Color(0xFFE2E8F0);
    final subtleText =
        isDark ? const Color(0xFF94A3B8) : const Color(0xFF64748B);
    final cols = result.effectiveColumns;

    return Column(
      crossAxisAlignment: CrossAxisAlignment.start,
      children: [
        Container(
          width: double.infinity,
          padding: const EdgeInsets.all(12),
          decoration: BoxDecoration(
            color: cs.surface,
            borderRadius: BorderRadius.circular(12),
            border: Border.all(color: borderColor),
          ),
          child: Column(
            crossAxisAlignment: CrossAxisAlignment.start,
            children: [
              Wrap(
                spacing: 8,
                runSpacing: 6,
                crossAxisAlignment: WrapCrossAlignment.center,
                children: [
                  GovUiHelpers.tagChip(
                    '命中 ${result.rows.length} 行',
                    PacerTheme.primaryBlue,
                  ),
                  GovUiHelpers.tagChip(
                    '${result.durationMs} ms',
                    PacerTheme.accentCyan,
                  ),
                  GovUiHelpers.tagChip(
                    result.routeNode.toUpperCase() == 'SLAVE'
                        ? '只读从库路由'
                        : result.routeNode,
                    PacerTheme.riskLow,
                  ),
                  if (result.maskedColumnCount > 0)
                    GovUiHelpers.tagChip(
                      '${appTr('govMaskedBadge')} ${result.maskedColumnCount} 列',
                      PacerTheme.riskMedium,
                    ),
                ],
              ),
              if (result.maskedColumnCount > 0) ...[
                const SizedBox(height: 8),
                Wrap(
                  spacing: 6,
                  runSpacing: 6,
                  children: result.maskedColumns.entries
                      .map(
                        (e) => Container(
                          padding: const EdgeInsets.symmetric(
                            horizontal: 7,
                            vertical: 3,
                          ),
                          decoration: BoxDecoration(
                            color: PacerTheme.riskMedium
                                .withValues(alpha: isDark ? 0.2 : 0.1),
                            borderRadius: BorderRadius.circular(6),
                            border: Border.all(
                              color: PacerTheme.riskMedium.withValues(alpha: 0.35),
                            ),
                          ),
                          child: Row(
                            mainAxisSize: MainAxisSize.min,
                            children: [
                              const Icon(
                                Icons.verified_user_outlined,
                                size: 12,
                                color: PacerTheme.riskMedium,
                              ),
                              const SizedBox(width: 4),
                              Text(
                                '${e.key} · ${e.value}',
                                style: const TextStyle(
                                  fontSize: 11,
                                  fontWeight: FontWeight.w600,
                                  color: PacerTheme.riskMedium,
                                ),
                              ),
                            ],
                          ),
                        ),
                      )
                      .toList(),
                ),
              ],
            ],
          ),
        ),
        const SizedBox(height: 12),
        if (result.rows.isEmpty)
          GovUiHelpers.emptyBox(
            context,
            icon: Icons.search_off_outlined,
            title: '未查询到匹配记录',
            subtitle: '请确认主键值或索引条件是否正确',
            borderColor: borderColor,
            subtleText: subtleText,
          )
        else
          ...List.generate(result.rows.length, (idx) {
            final row = result.rows[idx];
            return Card(
              key: Key('gov_lookup_row_card_$idx'),
              margin: const EdgeInsets.only(bottom: 10),
              elevation: 0,
              shape: RoundedRectangleBorder(
                borderRadius: BorderRadius.circular(14),
                side: BorderSide(color: borderColor),
              ),
              child: Padding(
                padding: const EdgeInsets.all(14),
                child: Column(
                  crossAxisAlignment: CrossAxisAlignment.start,
                  children: [
                    Row(
                      children: [
                        GovUiHelpers.tagChip(
                          '记录 #${idx + 1}',
                          cs.primary,
                          monospace: true,
                        ),
                        const Spacer(),
                        Text(
                          '${cols.length} 字段',
                          style: TextStyle(fontSize: 11, color: subtleText),
                        ),
                      ],
                    ),
                    const SizedBox(height: 10),
                    ...cols.map((col) {
                      final isMasked = result.isColumnMasked(col);
                      final ruleName = result.maskRuleOf(col);
                      final rawVal = row[col];
                      final displayVal =
                          rawVal == null ? 'NULL' : rawVal.toString();

                      return Container(
                        margin: const EdgeInsets.only(bottom: 6),
                        padding: const EdgeInsets.symmetric(
                          horizontal: 10,
                          vertical: 7,
                        ),
                        decoration: BoxDecoration(
                          color: isMasked
                              ? PacerTheme.riskMedium
                                  .withValues(alpha: isDark ? 0.14 : 0.07)
                              : (isDark
                                  ? const Color(0xFF0F172A)
                                  : const Color(0xFFF8FAFC)),
                          borderRadius: BorderRadius.circular(8),
                          border: Border.all(
                            color: isMasked
                                ? PacerTheme.riskMedium.withValues(alpha: 0.35)
                                : borderColor.withValues(alpha: 0.7),
                          ),
                        ),
                        child: Row(
                          crossAxisAlignment: CrossAxisAlignment.start,
                          children: [
                            Expanded(
                              flex: 4,
                              child: Wrap(
                                spacing: 5,
                                runSpacing: 4,
                                crossAxisAlignment: WrapCrossAlignment.center,
                                children: [
                                  Text(
                                    col,
                                    style: TextStyle(
                                      fontFamily: 'monospace',
                                      fontSize: 11.5,
                                      fontWeight: FontWeight.w600,
                                      color: subtleText,
                                    ),
                                  ),
                                  if (isMasked)
                                    Container(
                                      key: Key('gov_masked_badge_${idx}_$col'),
                                      padding: const EdgeInsets.symmetric(
                                        horizontal: 5,
                                        vertical: 1.5,
                                      ),
                                      decoration: BoxDecoration(
                                        color: PacerTheme.riskMedium
                                            .withValues(alpha: 0.16),
                                        borderRadius: BorderRadius.circular(4),
                                      ),
                                      child: Text(
                                        ruleName != null && ruleName != '动态脱敏'
                                            ? '${appTr('govMaskedBadge')}·$ruleName'
                                            : appTr('govMaskedBadge'),
                                        style: const TextStyle(
                                          fontSize: 9.5,
                                          fontWeight: FontWeight.bold,
                                          color: PacerTheme.riskMedium,
                                        ),
                                      ),
                                    ),
                                ],
                              ),
                            ),
                            const SizedBox(width: 8),
                            Expanded(
                              flex: 5,
                              child: SelectableText(
                                displayVal,
                                textAlign: TextAlign.end,
                                style: TextStyle(
                                  fontFamily: 'monospace',
                                  fontSize: 12,
                                  fontWeight: isMasked
                                      ? FontWeight.w600
                                      : FontWeight.normal,
                                  color: rawVal == null
                                      ? subtleText
                                      : (isMasked
                                          ? PacerTheme.riskMedium
                                          : cs.onSurface),
                                ),
                              ),
                            ),
                          ],
                        ),
                      );
                    }),
                  ],
                ),
              ),
            );
          }),
      ],
    );
  }
}

/// 表结构漂移告警卡片
class GovDriftAlertCard extends StatelessWidget {
  final MobileDriftAlertItem item;
  final void Function(String text, String toast) onCopyText;

  const GovDriftAlertCard({
    super.key,
    required this.item,
    required this.onCopyText,
  });

  @override
  Widget build(BuildContext context) {
    final theme = Theme.of(context);
    final cs = theme.colorScheme;
    final isDark = theme.brightness == Brightness.dark;
    final borderColor =
        isDark ? const Color(0xFF334155) : const Color(0xFFE2E8F0);
    final subtleText =
        isDark ? const Color(0xFF94A3B8) : const Color(0xFF64748B);
    final isUnauthorized = item.isOutOfBandUnauthorized;
    final accent = isUnauthorized
        ? PacerTheme.riskHigh
        : (item.hasDrift ? PacerTheme.accentCyan : PacerTheme.riskLow);
    final codeBg = isDark ? const Color(0xFF0F172A) : const Color(0xFFF8FAFC);

    return Card(
      key: Key('gov_drift_card_${item.id}'),
      margin: const EdgeInsets.only(bottom: 12),
      elevation: 0,
      shape: RoundedRectangleBorder(
        borderRadius: BorderRadius.circular(14),
        side: BorderSide(
          color: isUnauthorized
              ? PacerTheme.riskHigh.withValues(alpha: 0.7)
              : borderColor,
          width: isUnauthorized ? 1.5 : 1,
        ),
      ),
      child: Padding(
        padding: const EdgeInsets.all(14),
        child: Column(
          crossAxisAlignment: CrossAxisAlignment.start,
          children: [
            Wrap(
              spacing: 6,
              runSpacing: 6,
              crossAxisAlignment: WrapCrossAlignment.center,
              children: [
                Container(
                  padding: const EdgeInsets.symmetric(horizontal: 8, vertical: 3),
                  decoration: BoxDecoration(
                    color: accent.withValues(alpha: isDark ? 0.22 : 0.12),
                    borderRadius: BorderRadius.circular(6),
                  ),
                  child: Text(
                    isUnauthorized
                        ? appTr('govOutOfBandBadge')
                        : item.originLabel,
                    style: TextStyle(
                      fontSize: 11,
                      fontWeight: FontWeight.bold,
                      color: accent,
                    ),
                  ),
                ),
                if (isUnauthorized)
                  GovUiHelpers.tagChip(
                    MobileDriftAlertItem.originOutOfBandUnauthorized,
                    PacerTheme.riskHigh,
                    monospace: true,
                  ),
                if (item.matchedTicketNo?.isNotEmpty == true)
                  GovUiHelpers.tagChip(
                    '关联工单 ${item.matchedTicketNo}',
                    PacerTheme.accentCyan,
                    monospace: true,
                  ),
              ],
            ),
            const SizedBox(height: 10),
            Row(
              children: [
                Icon(Icons.dns_outlined, size: 15, color: subtleText),
                const SizedBox(width: 6),
                Expanded(
                  child: Text(
                    '${item.instanceName} / ${item.dbName}',
                    style: TextStyle(
                      fontSize: 13.5,
                      fontWeight: FontWeight.bold,
                      color: cs.onSurface,
                    ),
                    overflow: TextOverflow.ellipsis,
                  ),
                ),
              ],
            ),
            if (item.hasDrift) ...[
              const SizedBox(height: 8),
              Wrap(
                spacing: 8,
                runSpacing: 4,
                children: [
                  GovUiHelpers.tagChip(
                    '缺失表 ${item.addedTables}',
                    PacerTheme.riskMedium,
                  ),
                  GovUiHelpers.tagChip(
                    '未登记新增 ${item.removedTables}',
                    PacerTheme.riskHigh,
                  ),
                  GovUiHelpers.tagChip(
                    '结构变更 ${item.modifiedTables}',
                    PacerTheme.primaryBlue,
                  ),
                ],
              ),
            ],
            if (item.diffSummary.trim().isNotEmpty) ...[
              const SizedBox(height: 8),
              Text(
                item.diffSummary.trim(),
                maxLines: 4,
                overflow: TextOverflow.ellipsis,
                style: TextStyle(
                  fontSize: 12,
                  color: cs.onSurface.withValues(alpha: 0.88),
                  height: 1.4,
                ),
              ),
            ],
            if (item.diffDdl.trim().isNotEmpty) ...[
              const SizedBox(height: 8),
              Container(
                width: double.infinity,
                padding: const EdgeInsets.all(10),
                decoration: BoxDecoration(
                  color: codeBg,
                  borderRadius: BorderRadius.circular(8),
                  border: Border.all(color: borderColor),
                ),
                child: Column(
                  crossAxisAlignment: CrossAxisAlignment.start,
                  children: [
                    Row(
                      children: [
                        Text(
                          '基线修复参考 DDL',
                          style: TextStyle(
                            fontSize: 11,
                            fontWeight: FontWeight.w600,
                            color: subtleText,
                          ),
                        ),
                        const Spacer(),
                        TextButton.icon(
                          style: TextButton.styleFrom(
                            padding: const EdgeInsets.symmetric(horizontal: 6),
                            minimumSize: const Size(0, 26),
                            tapTargetSize: MaterialTapTargetSize.shrinkWrap,
                          ),
                          onPressed: () =>
                              onCopyText(item.diffDdl, '已复制结构修复 DDL'),
                          icon: const Icon(Icons.copy_outlined, size: 13),
                          label:
                              const Text('复制 DDL', style: TextStyle(fontSize: 11)),
                        ),
                      ],
                    ),
                    const SizedBox(height: 4),
                    Text(
                      item.diffDdl.trim(),
                      maxLines: 3,
                      overflow: TextOverflow.ellipsis,
                      style: TextStyle(
                        fontFamily: 'monospace',
                        fontSize: 11.5,
                        color: cs.onSurface,
                      ),
                    ),
                  ],
                ),
              ),
            ],
            const SizedBox(height: 8),
            Row(
              children: [
                if (item.checkedBy.isNotEmpty)
                  Text(
                    '巡检来源：${item.checkedBy}',
                    style: TextStyle(fontSize: 11, color: subtleText),
                  ),
                const Spacer(),
                if (item.checkedAt != null)
                  Text(
                    formatCompactTimestamp(item.checkedAt),
                    style: TextStyle(fontSize: 11, color: subtleText),
                  ),
              ],
            ),
          ],
        ),
      ),
    );
  }
}

/// 纳管实例健康巡检评分卡
class GovInspectionReportCard extends StatelessWidget {
  final MobileInspectionReportItem report;

  const GovInspectionReportCard({super.key, required this.report});

  @override
  Widget build(BuildContext context) {
    final theme = Theme.of(context);
    final cs = theme.colorScheme;
    final isDark = theme.brightness == Brightness.dark;
    final borderColor =
        isDark ? const Color(0xFF334155) : const Color(0xFFE2E8F0);
    final subtleText =
        isDark ? const Color(0xFF94A3B8) : const Color(0xFF64748B);
    final scoreColor = report.isHealthy
        ? PacerTheme.riskLow
        : (report.isWarning ? PacerTheme.riskMedium : PacerTheme.riskHigh);

    return Card(
      key: Key('gov_insp_report_card_${report.reportCode}'),
      margin: const EdgeInsets.only(bottom: 12),
      elevation: 0,
      shape: RoundedRectangleBorder(
        borderRadius: BorderRadius.circular(14),
        side: BorderSide(color: borderColor),
      ),
      child: Padding(
        padding: const EdgeInsets.all(14),
        child: Column(
          crossAxisAlignment: CrossAxisAlignment.start,
          children: [
            Row(
              children: [
                Container(
                  width: 52,
                  height: 52,
                  decoration: BoxDecoration(
                    shape: BoxShape.circle,
                    color: scoreColor.withValues(alpha: isDark ? 0.2 : 0.12),
                    border: Border.all(
                      color: scoreColor.withValues(alpha: 0.6),
                      width: 2,
                    ),
                  ),
                  alignment: Alignment.center,
                  child: Column(
                    mainAxisSize: MainAxisSize.min,
                    children: [
                      Text(
                        '${report.healthScore}',
                        style: TextStyle(
                          fontSize: 17,
                          fontWeight: FontWeight.bold,
                          color: scoreColor,
                          height: 1.0,
                        ),
                      ),
                      Text(
                        report.gradeLabel,
                        style: TextStyle(
                          fontSize: 9.5,
                          fontWeight: FontWeight.w600,
                          color: scoreColor,
                        ),
                      ),
                    ],
                  ),
                ),
                const SizedBox(width: 12),
                Expanded(
                  child: Column(
                    crossAxisAlignment: CrossAxisAlignment.start,
                    children: [
                      Text(
                        report.instanceName,
                        style: TextStyle(
                          fontSize: 14,
                          fontWeight: FontWeight.bold,
                          color: cs.onSurface,
                        ),
                        overflow: TextOverflow.ellipsis,
                      ),
                      const SizedBox(height: 3),
                      Wrap(
                        spacing: 8,
                        runSpacing: 4,
                        children: [
                          Text(
                            report.reportCode,
                            style: TextStyle(
                              fontFamily: 'monospace',
                              fontSize: 11,
                              color: subtleText,
                            ),
                          ),
                          if (report.createdAt != null)
                            Text(
                              formatCompactTimestamp(report.createdAt),
                              style: TextStyle(fontSize: 11, color: subtleText),
                            ),
                        ],
                      ),
                    ],
                  ),
                ),
              ],
            ),
            const SizedBox(height: 10),
            Text(
              report.summaryText,
              style: TextStyle(
                fontSize: 12.5,
                color: cs.onSurface.withValues(alpha: 0.88),
                height: 1.4,
              ),
            ),
            if (report.findings.isNotEmpty) ...[
              const SizedBox(height: 10),
              ...report.findings.take(5).map((f) {
                final fColor = f.isHigh
                    ? PacerTheme.riskHigh
                    : (f.isMedium ? PacerTheme.riskMedium : PacerTheme.riskLow);
                return Padding(
                  padding: const EdgeInsets.only(bottom: 6),
                  child: Row(
                    crossAxisAlignment: CrossAxisAlignment.start,
                    children: [
                      Container(
                        margin: const EdgeInsets.only(top: 2),
                        width: 7,
                        height: 7,
                        decoration: BoxDecoration(
                          shape: BoxShape.circle,
                          color: fColor,
                        ),
                      ),
                      const SizedBox(width: 8),
                      Expanded(
                        child: Text(
                          '${f.title}：${f.detail}',
                          style: TextStyle(
                            fontSize: 12,
                            color: cs.onSurface.withValues(alpha: 0.85),
                          ),
                        ),
                      ),
                    ],
                  ),
                );
              }),
            ],
          ],
        ),
      ),
    );
  }
}

/// 数据库内核参数漂移采集与比对面板
class GovDbParamDriftSection extends StatelessWidget {
  final int? selectedInstanceId;
  final List<DbParamBaselineSnapshotItem> snapshots;
  final DbParamCompareResult? compareResult;
  final bool loading;
  final bool capturing;
  final bool comparing;
  final String? errorMessage;
  final VoidCallback onCapture;
  final VoidCallback onCompare;

  const GovDbParamDriftSection({
    super.key,
    required this.selectedInstanceId,
    required this.snapshots,
    required this.compareResult,
    required this.loading,
    required this.capturing,
    required this.comparing,
    required this.errorMessage,
    required this.onCapture,
    required this.onCompare,
  });

  @override
  Widget build(BuildContext context) {
    final theme = Theme.of(context);
    final cs = theme.colorScheme;
    final isDark = theme.brightness == Brightness.dark;
    final borderColor =
        isDark ? const Color(0xFF334155) : const Color(0xFFE2E8F0);
    final subtleText =
        isDark ? const Color(0xFF94A3B8) : const Color(0xFF64748B);
    final totalViolations = snapshots.fold<int>(
      0,
      (sum, item) => sum + item.violationCount,
    );

    return Column(
      key: const Key('gov_param_drift_section'),
      crossAxisAlignment: CrossAxisAlignment.start,
      children: [
        GovUiHelpers.sectionHeader(
          context,
          icon: Icons.tune_outlined,
          title: appTr('paramDriftSectionTitle'),
          count: snapshots.length,
          color: totalViolations > 0
              ? PacerTheme.riskMedium
              : PacerTheme.primaryBlue,
        ),
        const SizedBox(height: 8),
        Card(
          elevation: 0,
          shape: RoundedRectangleBorder(
            borderRadius: BorderRadius.circular(14),
            side: BorderSide(color: borderColor),
          ),
          child: Padding(
            padding: const EdgeInsets.all(14),
            child: Column(
              crossAxisAlignment: CrossAxisAlignment.start,
              children: [
                Wrap(
                  spacing: 8,
                  runSpacing: 8,
                  children: [
                    ElevatedButton.icon(
                      key: const Key('gov_param_capture_btn'),
                      onPressed: (selectedInstanceId == null || capturing)
                          ? null
                          : onCapture,
                      icon: capturing
                          ? const SizedBox(
                              width: 14,
                              height: 14,
                              child: CircularProgressIndicator(
                                strokeWidth: 2,
                                color: Colors.white,
                              ),
                            )
                          : const Icon(Icons.camera_alt_outlined, size: 16),
                      label: Text(
                        appTr('paramDriftCaptureAction'),
                        style: const TextStyle(fontSize: 12),
                      ),
                    ),
                    OutlinedButton.icon(
                      key: const Key('gov_param_compare_btn'),
                      onPressed: (comparing ||
                              (snapshots.length < 2 &&
                                  selectedInstanceId == null))
                          ? null
                          : onCompare,
                      icon: comparing
                          ? const SizedBox(
                              width: 14,
                              height: 14,
                              child: CircularProgressIndicator(strokeWidth: 2),
                            )
                          : const Icon(Icons.compare_arrows_outlined, size: 16),
                      label: Text(
                        appTr('paramDriftCompareAction'),
                        style: const TextStyle(fontSize: 12),
                      ),
                    ),
                  ],
                ),
                if (errorMessage != null) ...[
                  const SizedBox(height: 8),
                  Text(
                    errorMessage!,
                    style: TextStyle(fontSize: 12, color: subtleText),
                  ),
                ],
                if (loading)
                  const Padding(
                    padding: EdgeInsets.symmetric(vertical: 16),
                    child: Center(
                      child: SizedBox(
                        width: 20,
                        height: 20,
                        child: CircularProgressIndicator(strokeWidth: 2),
                      ),
                    ),
                  )
                else if (snapshots.isEmpty) ...[
                  const SizedBox(height: 10),
                  Text(
                    appTr('paramDriftEmpty'),
                    style: TextStyle(fontSize: 12, color: subtleText),
                  ),
                ] else ...[
                  const SizedBox(height: 10),
                  ...snapshots.take(4).map((snap) {
                    final badgeColor = snap.isCompliant
                        ? PacerTheme.riskLow
                        : (snap.highSeverityViolationCount > 0
                            ? PacerTheme.riskHigh
                            : PacerTheme.riskMedium);
                    return Container(
                      key: Key('gov_param_snapshot_${snap.id}'),
                      width: double.infinity,
                      margin: const EdgeInsets.only(bottom: 8),
                      padding: const EdgeInsets.all(10),
                      decoration: BoxDecoration(
                        color: isDark
                            ? const Color(0xFF0F172A)
                            : const Color(0xFFF8FAFC),
                        borderRadius: BorderRadius.circular(10),
                        border: Border.all(
                          color: snap.highSeverityViolationCount > 0
                              ? PacerTheme.riskHigh.withValues(alpha: 0.45)
                              : borderColor,
                        ),
                      ),
                      child: Column(
                        crossAxisAlignment: CrossAxisAlignment.start,
                        children: [
                          Row(
                            children: [
                              Expanded(
                                child: Text(
                                  snap.snapshotLabel,
                                  style: TextStyle(
                                    fontSize: 13,
                                    fontWeight: FontWeight.bold,
                                    color: cs.onSurface,
                                  ),
                                  overflow: TextOverflow.ellipsis,
                                ),
                              ),
                              const SizedBox(width: 6),
                              GovUiHelpers.tagChip(
                                snap.isCompliant
                                    ? appTr('paramDriftCompliantBadge')
                                    : appTr(
                                        'paramDriftViolationsBadge',
                                        {'count': snap.violationCount},
                                      ),
                                badgeColor,
                              ),
                            ],
                          ),
                          const SizedBox(height: 4),
                          Wrap(
                            spacing: 6,
                            runSpacing: 4,
                            children: [
                              GovUiHelpers.tagChip(
                                snap.dbType,
                                PacerTheme.primaryBlue,
                              ),
                              GovUiHelpers.tagChip(
                                '${snap.variableCount} 项内核参数',
                                subtleText,
                              ),
                              if (snap.createdAt != null)
                                GovUiHelpers.tagChip(
                                  formatCompactTimestamp(snap.createdAt),
                                  subtleText,
                                ),
                            ],
                          ),
                          if (snap.violations.isNotEmpty) ...[
                            const SizedBox(height: 6),
                            ...snap.violations.take(3).map(
                              (v) => Padding(
                                padding: const EdgeInsets.only(top: 3),
                                child: Text(
                                  '• ${v.paramName}: ${v.currentValue} (建议 ${v.recommendedValue})',
                                  style: TextStyle(
                                    fontFamily: 'monospace',
                                    fontSize: 11,
                                    color: v.isHighRisk
                                        ? PacerTheme.riskHigh
                                        : PacerTheme.riskMedium,
                                  ),
                                ),
                              ),
                            ),
                          ],
                        ],
                      ),
                    );
                  }),
                ],
                if (compareResult != null) ...[
                  const SizedBox(height: 10),
                  Container(
                    key: const Key('gov_param_compare_result_card'),
                    width: double.infinity,
                    padding: const EdgeInsets.all(10),
                    decoration: BoxDecoration(
                      color: PacerTheme.primaryBlue
                          .withValues(alpha: isDark ? 0.16 : 0.06),
                      borderRadius: BorderRadius.circular(10),
                      border: Border.all(
                        color: PacerTheme.primaryBlue.withValues(alpha: 0.35),
                      ),
                    ),
                    child: Column(
                      crossAxisAlignment: CrossAxisAlignment.start,
                      children: [
                        Text(
                          '参数漂移比对：${compareResult!.leftLabel} ↔ ${compareResult!.rightLabel}',
                          style: TextStyle(
                            fontSize: 12.5,
                            fontWeight: FontWeight.bold,
                            color: cs.onSurface,
                          ),
                        ),
                        const SizedBox(height: 4),
                        Text(
                          '共检出 ${compareResult!.diffCount} 项参数差异（高危/安全敏感 ${compareResult!.highRiskDiffCount} 项）',
                          style: TextStyle(fontSize: 11.5, color: subtleText),
                        ),
                        ...compareResult!.diffs.take(5).map(
                          (d) => Padding(
                            padding: const EdgeInsets.only(top: 4),
                            child: Text(
                              '${d.paramName}: ${d.leftValue} → ${d.rightValue}',
                              style: TextStyle(
                                fontFamily: 'monospace',
                                fontSize: 11,
                                color: d.isHighRisk
                                    ? PacerTheme.riskHigh
                                    : cs.onSurface,
                              ),
                            ),
                          ),
                        ),
                      ],
                    ),
                  ),
                ],
              ],
            ),
          ),
        ),
      ],
    );
  }
}

/// 锁屏离线推送网关配置卡片
class GovOfflinePushGatewaySection extends StatelessWidget {
  final OfflinePushGatewayService pushService;
  final TextEditingController endpointCtrl;
  final TextEditingController secretCtrl;
  final String selectedChannel;
  final Set<String> selectedEvents;
  final bool registering;
  final bool testing;
  final String? statusMessage;
  final bool statusIsError;
  final ValueChanged<String> onChannelChanged;
  final void Function(String eventType, bool enabled) onToggleEvent;
  final VoidCallback onRegister;
  final VoidCallback onTestWake;

  const GovOfflinePushGatewaySection({
    super.key,
    required this.pushService,
    required this.endpointCtrl,
    required this.secretCtrl,
    required this.selectedChannel,
    required this.selectedEvents,
    required this.registering,
    required this.testing,
    required this.statusMessage,
    required this.statusIsError,
    required this.onChannelChanged,
    required this.onToggleEvent,
    required this.onRegister,
    required this.onTestWake,
  });

  @override
  Widget build(BuildContext context) {
    final theme = Theme.of(context);
    final cs = theme.colorScheme;
    final isDark = theme.brightness == Brightness.dark;
    final borderColor =
        isDark ? const Color(0xFF334155) : const Color(0xFFE2E8F0);
    final subtleText =
        isDark ? const Color(0xFF94A3B8) : const Color(0xFF64748B);

    const eventLabels = <String, String>{
      'ticket.approval': '工单审批提醒',
      'breakglass.activated': '应急破窗激活',
      'cdc.alert': 'CDC 延迟告警',
      'schema.drift': '结构漂移告警',
    };

    return Column(
      key: const Key('gov_offline_push_section'),
      crossAxisAlignment: CrossAxisAlignment.start,
      children: [
        GovUiHelpers.sectionHeader(
          context,
          icon: Icons.notifications_active_outlined,
          title: appTr('offlinePushTitle'),
          count: pushService.subscriptions.length,
          color: PacerTheme.accentCyan,
        ),
        const SizedBox(height: 8),
        Card(
          elevation: 0,
          shape: RoundedRectangleBorder(
            borderRadius: BorderRadius.circular(14),
            side: BorderSide(color: borderColor),
          ),
          child: Padding(
            padding: const EdgeInsets.all(14),
            child: Column(
              crossAxisAlignment: CrossAxisAlignment.start,
              children: [
                Text(
                  appTr('offlinePushSubtitle'),
                  style: TextStyle(fontSize: 12, color: subtleText),
                ),
                const SizedBox(height: 8),
                Wrap(
                  spacing: 6,
                  runSpacing: 6,
                  children: [
                    GovUiHelpers.tagChip(
                      '${appTr('offlinePushDeviceId')}: ${pushService.deviceId.isNotEmpty ? pushService.deviceId : '待初始化'}',
                      PacerTheme.primaryBlue,
                      monospace: true,
                    ),
                    GovUiHelpers.tagChip(pushService.platform, subtleText),
                  ],
                ),
                const SizedBox(height: 10),
                DropdownButtonFormField<String>(
                  key: const Key('gov_push_channel_dropdown'),
                  value: selectedChannel,
                  decoration: InputDecoration(
                    labelText: appTr('offlinePushChannelLabel'),
                    isDense: true,
                  ),
                  items: OfflinePushGatewayService.supportedChannels
                      .map((ch) => DropdownMenuItem<String>(value: ch, child: Text(ch)))
                      .toList(),
                  onChanged: (val) {
                    if (val != null) onChannelChanged(val);
                  },
                ),
                const SizedBox(height: 10),
                TextField(
                  key: const Key('gov_push_endpoint_field'),
                  controller: endpointCtrl,
                  decoration: InputDecoration(
                    labelText: appTr('offlinePushEndpointLabel'),
                    hintText: 'https://push.internal.example/v1/notify',
                    isDense: true,
                  ),
                ),
                const SizedBox(height: 10),
                TextField(
                  key: const Key('gov_push_secret_field'),
                  controller: secretCtrl,
                  obscureText: true,
                  decoration: InputDecoration(
                    labelText: appTr('offlinePushSecretLabel'),
                    isDense: true,
                  ),
                ),
                const SizedBox(height: 10),
                Text(
                  appTr('offlinePushEventsLabel'),
                  style: TextStyle(
                    fontSize: 12,
                    fontWeight: FontWeight.w600,
                    color: cs.onSurface,
                  ),
                ),
                const SizedBox(height: 6),
                Wrap(
                  spacing: 6,
                  runSpacing: 6,
                  children: OfflinePushGatewayService.supportedEventTypes.map((ev) {
                    final selected = selectedEvents.contains(ev);
                    return FilterChip(
                      key: Key('gov_push_event_$ev'),
                      label: Text(
                        eventLabels[ev] ?? ev,
                        style: const TextStyle(fontSize: 11.5),
                      ),
                      visualDensity: VisualDensity.compact,
                      selected: selected,
                      onSelected: (on) => onToggleEvent(ev, on),
                    );
                  }).toList(),
                ),
                const SizedBox(height: 12),
                Wrap(
                  spacing: 8,
                  runSpacing: 8,
                  children: [
                    ElevatedButton.icon(
                      key: const Key('gov_push_register_btn'),
                      onPressed: registering ? null : onRegister,
                      icon: registering
                          ? const SizedBox(
                              width: 14,
                              height: 14,
                              child: CircularProgressIndicator(
                                strokeWidth: 2,
                                color: Colors.white,
                              ),
                            )
                          : const Icon(Icons.save_outlined, size: 16),
                      label: Text(
                        appTr('offlinePushRegisterAction'),
                        style: const TextStyle(fontSize: 12),
                      ),
                    ),
                    OutlinedButton.icon(
                      key: const Key('gov_push_test_btn'),
                      onPressed: testing ? null : onTestWake,
                      icon: testing
                          ? const SizedBox(
                              width: 14,
                              height: 14,
                              child: CircularProgressIndicator(strokeWidth: 2),
                            )
                          : const Icon(Icons.bolt_outlined, size: 16),
                      label: Text(
                        appTr('offlinePushTestAction'),
                        style: const TextStyle(fontSize: 12),
                      ),
                    ),
                  ],
                ),
                if (statusMessage != null) ...[
                  const SizedBox(height: 8),
                  Text(
                    statusMessage!,
                    key: const Key('gov_push_status_text'),
                    style: TextStyle(
                      fontSize: 12,
                      color: statusIsError
                          ? PacerTheme.riskHigh
                          : PacerTheme.riskLow,
                    ),
                  ),
                ],
              ],
            ),
          ),
        ),
      ],
    );
  }
}
