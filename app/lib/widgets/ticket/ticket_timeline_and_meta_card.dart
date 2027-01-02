import 'package:flutter/material.dart';
import '../../models/ticket_model.dart';
import '../../theme/pacer_theme.dart';

/// 工单详情：元数据摘要、语句执行进度、BPMN 2.0 条件分支流转、AST 风控规则与审批轨迹视图
class TicketTimelineAndMetaCard extends StatelessWidget {
  final SqlTicket ticket;
  final SqlTicketDetail? detail;

  const TicketTimelineAndMetaCard({
    super.key,
    required this.ticket,
    this.detail,
  });

  double _computeProgressRatio(SqlTicket t) {
    switch (t.status) {
      case TicketStatus.executed:
        return 1.0;
      case TicketStatus.running:
        if (t.expectedRows > 0 && t.actualRows > 0) {
          return (t.actualRows / t.expectedRows).clamp(0.15, 0.95);
        }
        return 0.6;
      case TicketStatus.waitingExecution:
        return 0.4;
      case TicketStatus.pending:
        return 0.2;
      case TicketStatus.rejected:
      case TicketStatus.failed:
        return 1.0;
    }
  }

  int _estimateStatementCount() {
    final sql = (detail?.fullSql ?? ticket.sqlPreview).trim();
    if (sql.isEmpty) return 0;
    final parts = sql
        .split(';')
        .map((s) => s.trim())
        .where((s) => s.isNotEmpty && !s.startsWith('--'))
        .toList();
    return parts.isEmpty ? 1 : parts.length;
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

    final effectiveTicket = detail?.ticket ?? ticket;
    final rules = detail?.astRiskRules ?? const <String>[];
    final suggestions = detail?.dbaSuggestions ?? const <String>[];
    final steps = detail?.timeline ?? const <ApprovalStep>[];
    final isHighRisk = effectiveTicket.riskLevel == RiskLevel.high ||
        effectiveTicket.changeType == 'DDL' ||
        effectiveTicket.expectedRows > 1000;

    return ListView(
      key: const Key('ticket_timeline_and_meta_card'),
      padding: const EdgeInsets.all(16),
      children: [
        _buildMetadataAndProgressCard(
          context,
          effectiveTicket,
          isDark: isDark,
          borderColor: borderColor,
          subtleText: subtleText,
        ),
        const SizedBox(height: 14),
        _buildMobileBpmnFlowCard(
          context,
          effectiveTicket,
          isHighRisk: isHighRisk,
          isDark: isDark,
          borderColor: borderColor,
          subtleText: subtleText,
        ),
        const SizedBox(height: 18),
        Text(
          'AST 语义扫描命中规则',
          style: TextStyle(
            fontSize: 14,
            fontWeight: FontWeight.bold,
            color: cs.onSurface,
          ),
        ),
        const SizedBox(height: 8),
        if (rules.isEmpty)
          Text(
            '未命中高危阻断规则，SQL 语法与安全基线检查通过',
            style: TextStyle(fontSize: 12, color: subtleText),
          )
        else
          ...rules.map(
            (rule) => Container(
              margin: const EdgeInsets.only(bottom: 8),
              padding: const EdgeInsets.all(10),
              decoration: BoxDecoration(
                color: PacerTheme.riskHigh.withValues(alpha: isDark ? 0.18 : 0.08),
                borderRadius: BorderRadius.circular(8),
                border: Border.all(
                  color: PacerTheme.riskHigh.withValues(alpha: 0.35),
                ),
              ),
              child: Text(
                rule,
                style: TextStyle(
                  fontSize: 12,
                  color: isDark
                      ? const Color(0xFFFCA5A5)
                      : const Color(0xFF991B1B),
                  height: 1.4,
                ),
              ),
            ),
          ),
        const SizedBox(height: 16),
        Text(
          'Pacer 智能决策建议',
          style: TextStyle(
            fontSize: 14,
            fontWeight: FontWeight.bold,
            color: cs.onSurface,
          ),
        ),
        const SizedBox(height: 8),
        if (suggestions.isEmpty)
          Text(
            '暂无额外决策建议',
            style: TextStyle(fontSize: 12, color: subtleText),
          )
        else
          ...suggestions.map(
            (sug) => Container(
              margin: const EdgeInsets.only(bottom: 8),
              padding: const EdgeInsets.all(10),
              decoration: BoxDecoration(
                color: PacerTheme.riskLow.withValues(alpha: isDark ? 0.18 : 0.08),
                borderRadius: BorderRadius.circular(8),
                border: Border.all(
                  color: PacerTheme.riskLow.withValues(alpha: 0.35),
                ),
              ),
              child: Text(
                sug,
                style: TextStyle(
                  fontSize: 12,
                  color: isDark
                      ? const Color(0xFF86EFAC)
                      : const Color(0xFF166534),
                  height: 1.4,
                ),
              ),
            ),
          ),
        const SizedBox(height: 16),
        Text(
          '工单审批与流转轨迹',
          style: TextStyle(
            fontSize: 14,
            fontWeight: FontWeight.bold,
            color: cs.onSurface,
          ),
        ),
        const SizedBox(height: 12),
        if (steps.isEmpty)
          Text(
            '暂无流转节点记录',
            style: TextStyle(fontSize: 12, color: subtleText),
          )
        else
          ...steps.map(
            (step) => Padding(
              padding: const EdgeInsets.only(bottom: 16),
              child: Row(
                crossAxisAlignment: CrossAxisAlignment.start,
                children: [
                  Column(
                    children: [
                      Container(
                        width: 12,
                        height: 12,
                        decoration: const BoxDecoration(
                          shape: BoxShape.circle,
                          color: PacerTheme.accentCyan,
                        ),
                      ),
                      Container(
                        width: 2,
                        height: 40,
                        color: borderColor,
                      ),
                    ],
                  ),
                  const SizedBox(width: 12),
                  Expanded(
                    child: Column(
                      crossAxisAlignment: CrossAxisAlignment.start,
                      children: [
                        Row(
                          children: [
                            Expanded(
                              child: Text(
                                step.nodeName,
                                style: TextStyle(
                                  fontSize: 13,
                                  fontWeight: FontWeight.bold,
                                  color: cs.onSurface,
                                ),
                                overflow: TextOverflow.ellipsis,
                              ),
                            ),
                            const SizedBox(width: 6),
                            Text(
                              step.time,
                              style: TextStyle(fontSize: 11, color: subtleText),
                            ),
                          ],
                        ),
                        const SizedBox(height: 2),
                        Text(
                          '经办人: ${step.operator} · 状态: ${step.status}',
                          style: TextStyle(fontSize: 12, color: subtleText),
                        ),
                        if (step.comment != null &&
                            step.comment!.trim().isNotEmpty) ...[
                          const SizedBox(height: 4),
                          Text(
                            '意见: ${step.comment}',
                            style: TextStyle(
                              fontSize: 12,
                              color: cs.onSurface.withValues(alpha: 0.85),
                            ),
                          ),
                        ],
                      ],
                    ),
                  ),
                ],
              ),
            ),
          ),
      ],
    );
  }

  Widget _buildMetadataAndProgressCard(
    BuildContext context,
    SqlTicket t, {
    required bool isDark,
    required Color borderColor,
    required Color subtleText,
  }) {
    final cs = Theme.of(context).colorScheme;
    final stmtCount = _estimateStatementCount();
    final progress = _computeProgressRatio(t);
    final dryRunPassed = detail?.dryRunPassed ?? true;
    final dryRunRows = detail?.dryRunAffectedRows ?? t.expectedRows;

    return Card(
      key: const Key('ticket_meta_and_progress_card'),
      elevation: 0,
      margin: EdgeInsets.zero,
      color: cs.surface,
      shape: RoundedRectangleBorder(
        borderRadius: BorderRadius.circular(12),
        side: BorderSide(color: borderColor),
      ),
      child: Padding(
        padding: const EdgeInsets.all(14),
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
                  backgroundColor: t.statusColor.withValues(alpha: 0.14),
                  child: Icon(
                    Icons.assignment_turned_in_outlined,
                    size: 16,
                    color: t.statusColor,
                  ),
                ),
                title: Text(
                  '工单元数据与语句执行进度',
                  style: TextStyle(
                    fontSize: 13.5,
                    fontWeight: FontWeight.bold,
                    color: cs.onSurface,
                  ),
                ),
                subtitle: Text(
                  '${t.ticketNo} · 申请人 ${t.submitter} · ${t.submitTime}',
                  style: TextStyle(fontSize: 11.5, color: subtleText),
                  overflow: TextOverflow.ellipsis,
                ),
                trailing: Container(
                  padding: const EdgeInsets.symmetric(
                    horizontal: 8,
                    vertical: 3,
                  ),
                  decoration: BoxDecoration(
                    color: t.statusColor.withValues(alpha: isDark ? 0.22 : 0.12),
                    borderRadius: BorderRadius.circular(8),
                  ),
                  child: Text(
                    t.statusText,
                    style: TextStyle(
                      fontSize: 11,
                      fontWeight: FontWeight.bold,
                      color: t.statusColor,
                    ),
                  ),
                ),
              ),
            ),
            const SizedBox(height: 8),
            ClipRRect(
              borderRadius: BorderRadius.circular(6),
              child: LinearProgressIndicator(
                minHeight: 6,
                value: progress,
                color: t.statusColor,
                backgroundColor: borderColor,
              ),
            ),
            const SizedBox(height: 10),
            Wrap(
              spacing: 8,
              runSpacing: 6,
              children: [
                _metaPill(
                  '语句数: $stmtCount 条',
                  PacerTheme.primaryBlue,
                  isDark,
                ),
                _metaPill(
                  'Dry-Run: ${dryRunPassed ? '通过' : '拦截'} ($dryRunRows 行)',
                  dryRunPassed ? PacerTheme.riskLow : PacerTheme.riskHigh,
                  isDark,
                ),
                if (t.scheduledTime != null && t.scheduledTime!.isNotEmpty)
                  _metaPill(
                    '计划窗口: ${t.scheduledTime}',
                    const Color(0xFF8B5CF6),
                    isDark,
                  ),
              ],
            ),
          ],
        ),
      ),
    );
  }

  Widget _metaPill(String text, Color color, bool isDark) {
    return Container(
      padding: const EdgeInsets.symmetric(horizontal: 8, vertical: 3),
      decoration: BoxDecoration(
        color: color.withValues(alpha: isDark ? 0.2 : 0.1),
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

  Widget _buildMobileBpmnFlowCard(
    BuildContext context,
    SqlTicket t, {
    required bool isHighRisk,
    required bool isDark,
    required Color borderColor,
    required Color subtleText,
  }) {
    final cs = Theme.of(context).colorScheme;
    final cardBg = cs.surface;
    final inactiveBg =
        isDark ? const Color(0xFF0F172A) : const Color(0xFFF8FAFC);

    return Card(
      elevation: 0,
      margin: EdgeInsets.zero,
      color: cardBg,
      shape: RoundedRectangleBorder(
        borderRadius: BorderRadius.circular(12),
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
                  padding: const EdgeInsets.all(5),
                  decoration: BoxDecoration(
                    color: PacerTheme.primaryBlue
                        .withValues(alpha: isDark ? 0.2 : 0.1),
                    borderRadius: BorderRadius.circular(6),
                  ),
                  child: const Icon(
                    Icons.account_tree_outlined,
                    size: 16,
                    color: PacerTheme.primaryBlue,
                  ),
                ),
                const SizedBox(width: 8),
                Expanded(
                  child: Text(
                    'BPMN 2.0 智能条件分支流转图',
                    style: TextStyle(
                      fontSize: 13.5,
                      fontWeight: FontWeight.bold,
                      color: cs.onSurface,
                    ),
                  ),
                ),
                Container(
                  padding: const EdgeInsets.symmetric(
                    horizontal: 8,
                    vertical: 3,
                  ),
                  decoration: BoxDecoration(
                    color: (isHighRisk
                            ? PacerTheme.riskHigh
                            : PacerTheme.primaryBlue)
                        .withValues(alpha: isDark ? 0.2 : 0.1),
                    borderRadius: BorderRadius.circular(12),
                    border: Border.all(
                      color: (isHighRisk
                              ? PacerTheme.riskHigh
                              : PacerTheme.primaryBlue)
                          .withValues(alpha: 0.45),
                    ),
                  ),
                  child: Text(
                    isHighRisk ? '🔥 命中左分支 (DBA复核)' : '⚡ 命中右分支 (组长初审)',
                    style: TextStyle(
                      fontSize: 10.5,
                      fontWeight: FontWeight.bold,
                      color: isHighRisk
                          ? PacerTheme.riskHigh
                          : PacerTheme.primaryBlue,
                    ),
                  ),
                ),
              ],
            ),
            const SizedBox(height: 8),
            Container(
              width: double.infinity,
              padding: const EdgeInsets.symmetric(horizontal: 10, vertical: 6),
              decoration: BoxDecoration(
                color: PacerTheme.riskMedium
                    .withValues(alpha: isDark ? 0.18 : 0.1),
                borderRadius: BorderRadius.circular(6),
                border: Border.all(
                  color: PacerTheme.riskMedium.withValues(alpha: 0.4),
                ),
              ),
              child: Text(
                '排他网关条件: affectRows > 1000 || hasDdl == true (当前预估 ${t.expectedRows} 行)',
                style: TextStyle(
                  fontSize: 11,
                  fontFamily: 'monospace',
                  color: isDark
                      ? const Color(0xFFFDE68A)
                      : const Color(0xFFB45309),
                ),
              ),
            ),
            const SizedBox(height: 12),
            Row(
              children: [
                _buildStagePill(
                  context,
                  '01 发起',
                  '已提交',
                  const Color(0xFF10B981),
                  true,
                  borderColor,
                  inactiveBg,
                ),
                _buildStageArrow(subtleText),
                _buildStagePill(
                  context,
                  '02 网关',
                  isHighRisk ? 'TRUE' : 'FALSE',
                  const Color(0xFFD97706),
                  true,
                  borderColor,
                  inactiveBg,
                ),
                _buildStageArrow(subtleText),
                Expanded(
                  child: Column(
                    children: [
                      Container(
                        width: double.infinity,
                        padding: const EdgeInsets.symmetric(
                          horizontal: 8,
                          vertical: 6,
                        ),
                        decoration: BoxDecoration(
                          color: isHighRisk
                              ? PacerTheme.riskHigh
                                  .withValues(alpha: isDark ? 0.2 : 0.08)
                              : inactiveBg,
                          borderRadius: BorderRadius.circular(8),
                          border: Border.all(
                            color: isHighRisk
                                ? PacerTheme.riskHigh
                                : borderColor,
                            width: isHighRisk ? 1.5 : 1,
                          ),
                        ),
                        child: Text(
                          '🔥 核心DBA安全复核',
                          textAlign: TextAlign.center,
                          style: TextStyle(
                            fontSize: 10.5,
                            fontWeight: isHighRisk
                                ? FontWeight.bold
                                : FontWeight.normal,
                            color: isHighRisk
                                ? PacerTheme.riskHigh
                                : subtleText,
                          ),
                        ),
                      ),
                      const SizedBox(height: 4),
                      Container(
                        width: double.infinity,
                        padding: const EdgeInsets.symmetric(
                          horizontal: 8,
                          vertical: 6,
                        ),
                        decoration: BoxDecoration(
                          color: !isHighRisk
                              ? PacerTheme.primaryBlue
                                  .withValues(alpha: isDark ? 0.2 : 0.08)
                              : inactiveBg,
                          borderRadius: BorderRadius.circular(8),
                          border: Border.all(
                            color: !isHighRisk
                                ? PacerTheme.primaryBlue
                                : borderColor,
                            width: !isHighRisk ? 1.5 : 1,
                          ),
                        ),
                        child: Text(
                          '⚡ 开发组长初审',
                          textAlign: TextAlign.center,
                          style: TextStyle(
                            fontSize: 10.5,
                            fontWeight: !isHighRisk
                                ? FontWeight.bold
                                : FontWeight.normal,
                            color: !isHighRisk
                                ? PacerTheme.primaryBlue
                                : subtleText,
                          ),
                        ),
                      ),
                    ],
                  ),
                ),
                _buildStageArrow(subtleText),
                _buildStagePill(
                  context,
                  '04 执行',
                  t.status == TicketStatus.executed ? '已完成' : '流式执行',
                  const Color(0xFF059669),
                  t.status == TicketStatus.executed ||
                      t.status == TicketStatus.running,
                  borderColor,
                  inactiveBg,
                ),
              ],
            ),
          ],
        ),
      ),
    );
  }

  Widget _buildStagePill(
    BuildContext context,
    String step,
    String label,
    Color color,
    bool active,
    Color borderColor,
    Color inactiveBg,
  ) {
    final cs = Theme.of(context).colorScheme;
    return Container(
      padding: const EdgeInsets.symmetric(horizontal: 8, vertical: 8),
      decoration: BoxDecoration(
        color: active ? color.withValues(alpha: 0.12) : inactiveBg,
        borderRadius: BorderRadius.circular(8),
        border: Border.all(color: active ? color : borderColor),
      ),
      child: Column(
        children: [
          Text(
            step,
            style: TextStyle(
              fontSize: 9.5,
              fontWeight: FontWeight.bold,
              color: active ? color : const Color(0xFF64748B),
            ),
          ),
          const SizedBox(height: 2),
          Text(
            label,
            style: TextStyle(
              fontSize: 10.5,
              fontWeight: FontWeight.w600,
              color: active ? cs.onSurface : const Color(0xFF94A3B8),
            ),
          ),
        ],
      ),
    );
  }

  Widget _buildStageArrow(Color color) {
    return Padding(
      padding: const EdgeInsets.symmetric(horizontal: 3),
      child: Icon(Icons.arrow_forward, size: 13, color: color),
    );
  }
}
