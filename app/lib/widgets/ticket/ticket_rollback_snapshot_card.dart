import 'package:flutter/material.dart';
import 'package:flutter/services.dart';
import '../../l10n/app_localizations.dart';
import '../../models/compliance_models.dart';
import '../../models/governance_mobile_models.dart';
import '../../theme/pacer_theme.dart';

/// V18 变更前逆向回滚快照卡片：
/// 展示备份行数、失败熔断保护标记 (failClosedEnforced)、SHA-256 完整性指纹、
/// 逆向回滚 SQL 预览以及一键「生成逆向回滚工单」动作。
class TicketRollbackSnapshotCard extends StatelessWidget {
  final List<TicketRollbackSnapshotItem> snapshots;
  final bool loading;
  final String? errorMessage;
  final Set<int> creatingRestoreIds;
  final bool isOfflineReadOnly;
  final VoidCallback onRefresh;
  final Future<void> Function(TicketRollbackSnapshotItem snapshot)
      onCreateRestoreTicket;

  const TicketRollbackSnapshotCard({
    super.key,
    required this.snapshots,
    this.loading = false,
    this.errorMessage,
    this.creatingRestoreIds = const {},
    this.isOfflineReadOnly = false,
    required this.onRefresh,
    required this.onCreateRestoreTicket,
  });

  void _copyValue(BuildContext context, String value, String label) {
    Clipboard.setData(ClipboardData(text: value));
    ScaffoldMessenger.of(context).showSnackBar(
      SnackBar(content: Text('$label 已复制到剪贴板')),
    );
  }

  @override
  Widget build(BuildContext context) {
    final theme = Theme.of(context);
    final cs = theme.colorScheme;
    final isDark = theme.brightness == Brightness.dark;
    final borderColor =
        isDark ? const Color(0xFF334155) : const Color(0xFFE2E8F0);
    final subtleText =
        isDark ? const Color(0xFF94A3B8) : const Color(0xFF64748B);

    return Card(
      key: const Key('ticket_rollback_snapshot_card'),
      margin: const EdgeInsets.fromLTRB(12, 12, 12, 8),
      elevation: 0,
      color: cs.surface,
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
                const Icon(
                  Icons.history_toggle_off_outlined,
                  size: 18,
                  color: PacerTheme.accentCyan,
                ),
                const SizedBox(width: 6),
                Expanded(
                  child: Text(
                    '${appTr('ticketRollbackSnapshotTitle')} (${snapshots.length})',
                    style: TextStyle(
                      fontSize: 14,
                      fontWeight: FontWeight.bold,
                      color: cs.onSurface,
                    ),
                  ),
                ),
                IconButton(
                  key: const Key('ticket_rollback_snapshot_refresh_btn'),
                  visualDensity: VisualDensity.compact,
                  tooltip: appTr('refresh'),
                  onPressed: (loading || isOfflineReadOnly) ? null : onRefresh,
                  icon: const Icon(Icons.refresh, size: 18),
                ),
              ],
            ),
            const SizedBox(height: 8),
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
            else if (errorMessage != null && errorMessage!.isNotEmpty)
              Padding(
                padding: const EdgeInsets.symmetric(vertical: 6),
                child: Text(
                  errorMessage!,
                  style: const TextStyle(
                    fontSize: 12,
                    color: PacerTheme.riskHigh,
                  ),
                ),
              )
            else if (snapshots.isEmpty)
              Padding(
                padding: const EdgeInsets.symmetric(vertical: 6),
                child: Text(
                  appTr('ticketRollbackSnapshotEmpty'),
                  style: TextStyle(fontSize: 12, color: subtleText),
                ),
              )
            else
              ...snapshots.map(
                (snap) => _buildSnapshotTile(
                  context,
                  snap: snap,
                  isDark: isDark,
                  borderColor: borderColor,
                  subtleText: subtleText,
                ),
              ),
          ],
        ),
      ),
    );
  }

  Widget _buildSnapshotTile(
    BuildContext context, {
    required TicketRollbackSnapshotItem snap,
    required bool isDark,
    required Color borderColor,
    required Color subtleText,
  }) {
    final cs = Theme.of(context).colorScheme;
    final creating = creatingRestoreIds.contains(snap.id);
    final failClosedColor =
        snap.failClosedEnforced ? PacerTheme.riskLow : PacerTheme.riskMedium;
    final previewSql = snap.rollbackSql.trim().isNotEmpty
        ? snap.rollbackSql.trim()
        : '-- 暂无逆向 SQL 预览';

    return Container(
      key: Key('ticket_rollback_snapshot_item_${snap.id}'),
      margin: const EdgeInsets.only(bottom: 10),
      decoration: BoxDecoration(
        color: isDark ? const Color(0xFF0F172A) : const Color(0xFFF8FAFC),
        borderRadius: BorderRadius.circular(12),
        border: Border.all(
          color: snap.failClosedEnforced
              ? PacerTheme.accentCyan.withValues(alpha: 0.45)
              : borderColor,
        ),
      ),
      child: Padding(
        padding: const EdgeInsets.all(12),
        child: Column(
          crossAxisAlignment: CrossAxisAlignment.start,
          children: [
            Material(
              color: Colors.transparent,
              child: ListTile(
                contentPadding: EdgeInsets.zero,
                dense: true,
                leading: CircleAvatar(
                  radius: 16,
                  backgroundColor: failClosedColor.withValues(alpha: 0.14),
                  child: Icon(
                    snap.failClosedEnforced
                        ? Icons.verified_user_outlined
                        : Icons.shield_outlined,
                    size: 16,
                    color: failClosedColor,
                  ),
                ),
                title: Text(
                  '${snap.dbName.isNotEmpty ? snap.dbName : '快照'} #${snap.id}',
                  style: TextStyle(
                    fontSize: 13,
                    fontWeight: FontWeight.bold,
                    color: cs.onSurface,
                  ),
                ),
                subtitle: Text(
                  snap.createdAt != null
                      ? '捕获时间：${formatCompactTimestamp(snap.createdAt)}'
                      : '状态：${snap.status}',
                  style: TextStyle(fontSize: 11, color: subtleText),
                ),
                trailing: Container(
                  key: Key('ticket_rollback_fail_closed_${snap.id}'),
                  padding: const EdgeInsets.symmetric(
                    horizontal: 8,
                    vertical: 3,
                  ),
                  decoration: BoxDecoration(
                    color: failClosedColor.withValues(alpha: isDark ? 0.22 : 0.12),
                    borderRadius: BorderRadius.circular(8),
                    border: Border.all(
                      color: failClosedColor.withValues(alpha: 0.4),
                    ),
                  ),
                  child: Text(
                    snap.failClosedEnforced
                        ? appTr('ticketRollbackFailClosedOn')
                        : appTr('ticketRollbackFailClosedOff'),
                    style: TextStyle(
                      fontSize: 10.5,
                      fontWeight: FontWeight.bold,
                      color: failClosedColor,
                    ),
                  ),
                ),
              ),
            ),
            const SizedBox(height: 6),
            Wrap(
              spacing: 6,
              runSpacing: 6,
              children: [
                _buildBadge(
                  appTr('ticketRollbackBackedUpRows', {'count': snap.backedUpRows}),
                  PacerTheme.primaryBlue,
                  isDark,
                ),
                _buildBadge(
                  appTr('ticketRollbackStatementsCount', {
                    'count': snap.statementCount,
                  }),
                  PacerTheme.accentCyan,
                  isDark,
                ),
                if (snap.hasRestoreTicket)
                  _buildBadge(
                    appTr('ticketRollbackRestoreCreatedBadge', {
                      'id': snap.restoreTicketNo ?? '${snap.restoreTicketId ?? snap.id}',
                    }),
                    PacerTheme.riskLow,
                    isDark,
                    key: Key('ticket_rollback_restored_badge_${snap.id}'),
                  ),
              ],
            ),
            if (snap.snapshotSha256.trim().isNotEmpty) ...[
              const SizedBox(height: 8),
              Material(
                color: Colors.transparent,
                child: InkWell(
                  key: Key('ticket_rollback_copy_sha_${snap.id}'),
                  borderRadius: BorderRadius.circular(8),
                  onTap: () => _copyValue(
                    context,
                    snap.snapshotSha256,
                    'SHA-256 指纹',
                  ),
                  child: Container(
                    width: double.infinity,
                    padding: const EdgeInsets.symmetric(
                      horizontal: 9,
                      vertical: 6,
                    ),
                    decoration: BoxDecoration(
                      color: cs.surface,
                      borderRadius: BorderRadius.circular(8),
                      border: Border.all(color: borderColor),
                    ),
                    child: Row(
                      children: [
                        Icon(
                          Icons.fingerprint,
                          size: 14,
                          color: subtleText,
                        ),
                        const SizedBox(width: 6),
                        Text(
                          '${appTr('ticketRollbackSha256Label')}: ',
                          style: TextStyle(fontSize: 11, color: subtleText),
                        ),
                        Expanded(
                          child: Text(
                            snap.shortSha256,
                            key: Key('ticket_rollback_sha256_${snap.id}'),
                            style: TextStyle(
                              fontFamily: 'monospace',
                              fontSize: 11,
                              fontWeight: FontWeight.w600,
                              color: cs.onSurface,
                            ),
                            overflow: TextOverflow.ellipsis,
                          ),
                        ),
                        const Icon(
                          Icons.copy,
                          size: 13,
                          color: PacerTheme.primaryBlue,
                        ),
                      ],
                    ),
                  ),
                ),
              ),
            ],
            const SizedBox(height: 8),
            Container(
              width: double.infinity,
              padding: const EdgeInsets.all(10),
              decoration: BoxDecoration(
                color: const Color(0xFF0F172A),
                borderRadius: BorderRadius.circular(8),
                border: Border.all(color: const Color(0xFF334155)),
              ),
              child: Column(
                crossAxisAlignment: CrossAxisAlignment.start,
                children: [
                  Row(
                    children: [
                      const Icon(
                        Icons.code,
                        size: 13,
                        color: Color(0xFF38BDF8),
                      ),
                      const SizedBox(width: 5),
                      Expanded(
                        child: Text(
                          appTr('ticketRollbackSqlPreview'),
                          style: const TextStyle(
                            fontSize: 11,
                            fontWeight: FontWeight.bold,
                            color: Color(0xFF94A3B8),
                          ),
                        ),
                      ),
                      Material(
                        color: Colors.transparent,
                        child: InkWell(
                          key: Key('ticket_rollback_copy_sql_${snap.id}'),
                          borderRadius: BorderRadius.circular(4),
                          onTap: () => _copyValue(
                            context,
                            previewSql,
                            '逆向回滚 SQL',
                          ),
                          child: const Padding(
                            padding: EdgeInsets.symmetric(
                              horizontal: 4,
                              vertical: 2,
                            ),
                            child: Row(
                              mainAxisSize: MainAxisSize.min,
                              children: [
                                Icon(
                                  Icons.copy,
                                  size: 12,
                                  color: Color(0xFF38BDF8),
                                ),
                                SizedBox(width: 3),
                                Text(
                                  '复制',
                                  style: TextStyle(
                                    fontSize: 11,
                                    color: Color(0xFF38BDF8),
                                  ),
                                ),
                              ],
                            ),
                          ),
                        ),
                      ),
                    ],
                  ),
                  const SizedBox(height: 6),
                  Text(
                    previewSql,
                    maxLines: 5,
                    overflow: TextOverflow.ellipsis,
                    style: const TextStyle(
                      fontFamily: 'monospace',
                      fontSize: 11.5,
                      color: Color(0xFFE2E8F0),
                      height: 1.4,
                    ),
                  ),
                ],
              ),
            ),
            const SizedBox(height: 10),
            SizedBox(
              width: double.infinity,
              child: ElevatedButton.icon(
                key: Key('ticket_rollback_create_restore_btn_${snap.id}'),
                style: ElevatedButton.styleFrom(
                  backgroundColor: snap.hasRestoreTicket
                      ? PacerTheme.riskLow
                      : PacerTheme.primaryBlue,
                  foregroundColor: Colors.white,
                  visualDensity: VisualDensity.compact,
                ),
                onPressed: (isOfflineReadOnly ||
                        creating ||
                        snap.hasRestoreTicket)
                    ? null
                    : () => onCreateRestoreTicket(snap),
                icon: creating
                    ? const SizedBox(
                        width: 14,
                        height: 14,
                        child: CircularProgressIndicator(
                          strokeWidth: 2,
                          color: Colors.white,
                        ),
                      )
                    : Icon(
                        snap.hasRestoreTicket
                            ? Icons.check_circle_outline
                            : Icons.restore_outlined,
                        size: 16,
                      ),
                label: Text(
                  snap.hasRestoreTicket
                      ? appTr('ticketRollbackRestoreCreatedBadge', {
                          'id': snap.restoreTicketNo ??
                              '${snap.restoreTicketId ?? snap.id}',
                        })
                      : appTr('ticketRollbackCreateRestoreBtn'),
                  style: const TextStyle(
                    fontSize: 12.5,
                    fontWeight: FontWeight.bold,
                  ),
                ),
              ),
            ),
          ],
        ),
      ),
    );
  }

  Widget _buildBadge(
    String text,
    Color color,
    bool isDark, {
    Key? key,
  }) {
    return Container(
      key: key,
      padding: const EdgeInsets.symmetric(horizontal: 7, vertical: 3),
      decoration: BoxDecoration(
        color: color.withValues(alpha: isDark ? 0.2 : 0.12),
        borderRadius: BorderRadius.circular(6),
      ),
      child: Text(
        text,
        style: TextStyle(
          fontSize: 11,
          fontWeight: FontWeight.w600,
          color: color,
        ),
      ),
    );
  }
}
