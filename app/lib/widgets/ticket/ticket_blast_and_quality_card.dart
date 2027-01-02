import 'package:flutter/material.dart';
import '../../l10n/app_localizations.dart';
import '../../models/governance_mobile_models.dart';
import '../../theme/pacer_theme.dart';

/// 工单详情：字段级变更爆炸半径 + SQL 业务质量断言核验双联卡片
/// 严格保留既有测试与业务 Key，全部交互控件位于 Material 祖先内且兼容亮/暗双主题。
class TicketBlastAndQualityCard extends StatelessWidget {
  final ColumnBlastRadiusResult? blastRadius;
  final bool loadingBlastRadius;
  final String? blastRadiusError;
  final List<SqlQualityAssertionItem> qualityAssertions;
  final SqlQualitySuiteRunResult? lastSuiteRun;
  final bool loadingQualityAssertions;
  final bool runningQualitySuite;
  final String? qualityAssertionsError;
  final bool isOfflineReadOnly;
  final VoidCallback onRefreshBlastRadius;
  final VoidCallback onRunQualitySuite;

  const TicketBlastAndQualityCard({
    super.key,
    required this.blastRadius,
    this.loadingBlastRadius = false,
    this.blastRadiusError,
    this.qualityAssertions = const [],
    this.lastSuiteRun,
    this.loadingQualityAssertions = false,
    this.runningQualitySuite = false,
    this.qualityAssertionsError,
    this.isOfflineReadOnly = false,
    required this.onRefreshBlastRadius,
    required this.onRunQualitySuite,
  });

  @override
  Widget build(BuildContext context) {
    return Column(
      crossAxisAlignment: CrossAxisAlignment.stretch,
      children: [
        _buildColumnBlastRadiusCard(context),
        _buildSqlQualityAssertionsCard(context),
      ],
    );
  }

  Widget _buildColumnBlastRadiusCard(BuildContext context) {
    final theme = Theme.of(context);
    final cs = theme.colorScheme;
    final isDark = theme.brightness == Brightness.dark;
    final borderColor =
        isDark ? const Color(0xFF334155) : const Color(0xFFE2E8F0);
    final subtleText =
        isDark ? const Color(0xFF94A3B8) : const Color(0xFF64748B);
    final blast = blastRadius;
    final accentColor = blast == null
        ? PacerTheme.primaryBlue
        : (blast.isHighRisk
            ? PacerTheme.riskHigh
            : (blast.isMediumRisk
                ? PacerTheme.riskMedium
                : PacerTheme.riskLow));

    return Card(
      key: const Key('ticket_blast_radius_card'),
      margin: const EdgeInsets.fromLTRB(12, 12, 12, 0),
      elevation: 0,
      color: cs.surface,
      shape: RoundedRectangleBorder(
        borderRadius: BorderRadius.circular(14),
        side: BorderSide(
          color: blast != null && blast.isHighRisk
              ? PacerTheme.riskHigh.withValues(alpha: 0.55)
              : borderColor,
        ),
      ),
      child: Padding(
        padding: const EdgeInsets.all(14),
        child: Column(
          crossAxisAlignment: CrossAxisAlignment.start,
          children: [
            Row(
              children: [
                Icon(Icons.hub_outlined, size: 18, color: accentColor),
                const SizedBox(width: 6),
                Expanded(
                  child: Text(
                    appTr('blastRadiusTitle'),
                    style: TextStyle(
                      fontSize: 14,
                      fontWeight: FontWeight.bold,
                      color: cs.onSurface,
                    ),
                  ),
                ),
                if (blast != null)
                  Container(
                    padding: const EdgeInsets.symmetric(
                      horizontal: 8,
                      vertical: 3,
                    ),
                    decoration: BoxDecoration(
                      color: accentColor.withValues(alpha: 0.14),
                      borderRadius: BorderRadius.circular(10),
                    ),
                    child: Text(
                      blast.riskGradeLabel,
                      style: TextStyle(
                        fontSize: 11,
                        fontWeight: FontWeight.bold,
                        color: accentColor,
                      ),
                    ),
                  ),
                const SizedBox(width: 6),
                TextButton.icon(
                  key: const Key('ticket_blast_radius_refresh_btn'),
                  style: TextButton.styleFrom(
                    visualDensity: VisualDensity.compact,
                    padding:
                        const EdgeInsets.symmetric(horizontal: 8, vertical: 4),
                  ),
                  onPressed: (isOfflineReadOnly || loadingBlastRadius)
                      ? null
                      : onRefreshBlastRadius,
                  icon: loadingBlastRadius
                      ? const SizedBox(
                          width: 12,
                          height: 12,
                          child: CircularProgressIndicator(strokeWidth: 2),
                        )
                      : const Icon(Icons.radar_outlined, size: 15),
                  label: Text(
                    appTr('blastRadiusRunAction'),
                    style: const TextStyle(fontSize: 11.5),
                  ),
                ),
              ],
            ),
            const SizedBox(height: 8),
            if (loadingBlastRadius)
              const Padding(
                padding: EdgeInsets.symmetric(vertical: 12),
                child: Center(
                  child: SizedBox(
                    width: 20,
                    height: 20,
                    child: CircularProgressIndicator(strokeWidth: 2),
                  ),
                ),
              )
            else if (blast != null) ...[
              Text(
                blast.hasImpacts
                    ? appTr(
                        'blastRadiusImpactedCount',
                        {'count': blast.effectiveImpactedCount},
                      )
                    : appTr('blastRadiusNoImpact'),
                style: TextStyle(
                  fontSize: 12.5,
                  fontWeight: FontWeight.w600,
                  color: blast.hasImpacts ? accentColor : PacerTheme.riskLow,
                ),
              ),
              if (blast.summary.isNotEmpty) ...[
                const SizedBox(height: 4),
                Text(
                  blast.summary,
                  style:
                      TextStyle(fontSize: 12, color: subtleText, height: 1.35),
                ),
              ],
              if (blast.droppedColumns.isNotEmpty ||
                  blast.modifiedColumns.isNotEmpty) ...[
                const SizedBox(height: 8),
                Wrap(
                  spacing: 6,
                  runSpacing: 6,
                  children: [
                    ...blast.droppedColumns.map(
                      (col) => _buildMiniChip('DROP $col', PacerTheme.riskHigh),
                    ),
                    ...blast.modifiedColumns.map(
                      (col) =>
                          _buildMiniChip('MODIFY $col', PacerTheme.riskMedium),
                    ),
                  ],
                ),
              ],
              if (blast.impactedObjects.isNotEmpty) ...[
                const SizedBox(height: 10),
                ...blast.impactedObjects.take(6).map((obj) {
                  final objColor = obj.isHighRisk
                      ? PacerTheme.riskHigh
                      : PacerTheme.accentCyan;
                  return Container(
                    width: double.infinity,
                    margin: const EdgeInsets.only(bottom: 6),
                    padding: const EdgeInsets.all(9),
                    decoration: BoxDecoration(
                      color: isDark
                          ? const Color(0xFF0F172A)
                          : const Color(0xFFF8FAFC),
                      borderRadius: BorderRadius.circular(8),
                      border: Border.all(color: borderColor),
                    ),
                    child: Column(
                      crossAxisAlignment: CrossAxisAlignment.start,
                      children: [
                        Wrap(
                          spacing: 6,
                          runSpacing: 4,
                          crossAxisAlignment: WrapCrossAlignment.center,
                          children: [
                            _buildMiniChip(obj.targetTypeLabel, objColor),
                            Text(
                              obj.targetName,
                              style: TextStyle(
                                fontSize: 12.5,
                                fontWeight: FontWeight.bold,
                                color: cs.onSurface,
                              ),
                            ),
                            if (obj.inheritedMaskLevel != null)
                              _buildMiniChip(
                                '脱敏 ${obj.inheritedMaskLevel}',
                                PacerTheme.riskMedium,
                              ),
                          ],
                        ),
                        if (obj.sourceColumn.isNotEmpty ||
                            obj.targetColumn.isNotEmpty) ...[
                          const SizedBox(height: 4),
                          Text(
                            '${obj.sourceTable.isNotEmpty ? '${obj.sourceTable}.' : ''}${obj.sourceColumn} → ${obj.targetColumn}',
                            style: TextStyle(
                              fontFamily: 'monospace',
                              fontSize: 11,
                              color: subtleText,
                            ),
                          ),
                        ],
                      ],
                    ),
                  );
                }),
              ],
            ] else if (blastRadiusError != null)
              Text(
                blastRadiusError!,
                style: TextStyle(fontSize: 12, color: subtleText),
              )
            else
              Text(
                appTr('blastRadiusNoImpact'),
                style: TextStyle(fontSize: 12, color: subtleText),
              ),
          ],
        ),
      ),
    );
  }

  Widget _buildSqlQualityAssertionsCard(BuildContext context) {
    final theme = Theme.of(context);
    final cs = theme.colorScheme;
    final isDark = theme.brightness == Brightness.dark;
    final borderColor =
        isDark ? const Color(0xFF334155) : const Color(0xFFE2E8F0);
    final subtleText =
        isDark ? const Color(0xFF94A3B8) : const Color(0xFF64748B);
    final blockerFailedCount = lastSuiteRun?.blockerFailedCount ??
        qualityAssertions.where((a) => a.isBlockerFailed).length;
    final passedCount = lastSuiteRun?.passedCount ??
        qualityAssertions.where((a) => a.isPassed).length;

    return Card(
      key: const Key('ticket_quality_assertions_card'),
      margin: const EdgeInsets.fromLTRB(12, 12, 12, 0),
      elevation: 0,
      color: cs.surface,
      shape: RoundedRectangleBorder(
        borderRadius: BorderRadius.circular(14),
        side: BorderSide(
          color: blockerFailedCount > 0
              ? PacerTheme.riskHigh.withValues(alpha: 0.6)
              : borderColor,
        ),
      ),
      child: Padding(
        padding: const EdgeInsets.all(14),
        child: Column(
          crossAxisAlignment: CrossAxisAlignment.start,
          children: [
            Row(
              children: [
                Icon(
                  Icons.rule_folder_outlined,
                  size: 18,
                  color: blockerFailedCount > 0
                      ? PacerTheme.riskHigh
                      : PacerTheme.riskLow,
                ),
                const SizedBox(width: 6),
                Expanded(
                  child: Text(
                    appTr('qualityAssertionsTitle'),
                    style: TextStyle(
                      fontSize: 14,
                      fontWeight: FontWeight.bold,
                      color: cs.onSurface,
                    ),
                  ),
                ),
                FilledButton.tonalIcon(
                  key: const Key('ticket_quality_run_suite_btn'),
                  style: FilledButton.styleFrom(
                    visualDensity: VisualDensity.compact,
                    padding:
                        const EdgeInsets.symmetric(horizontal: 10, vertical: 6),
                  ),
                  onPressed: (isOfflineReadOnly || runningQualitySuite)
                      ? null
                      : onRunQualitySuite,
                  icon: runningQualitySuite
                      ? const SizedBox(
                          width: 13,
                          height: 13,
                          child: CircularProgressIndicator(strokeWidth: 2),
                        )
                      : const Icon(Icons.playlist_play_rounded, size: 16),
                  label: Text(
                    appTr('qualityAssertionsRunAction'),
                    style: const TextStyle(fontSize: 11.5),
                  ),
                ),
              ],
            ),
            const SizedBox(height: 8),
            if (qualityAssertions.isNotEmpty)
              Padding(
                padding: const EdgeInsets.only(bottom: 8),
                child: Wrap(
                  spacing: 6,
                  runSpacing: 6,
                  children: [
                    _buildMiniChip(
                      '通过 $passedCount/${qualityAssertions.length}',
                      PacerTheme.riskLow,
                    ),
                    if (blockerFailedCount > 0)
                      _buildMiniChip(
                        '${appTr('qualityAssertionsBlockerBadge')} ($blockerFailedCount)',
                        PacerTheme.riskHigh,
                      ),
                  ],
                ),
              ),
            if (loadingQualityAssertions)
              const Padding(
                padding: EdgeInsets.symmetric(vertical: 12),
                child: Center(
                  child: SizedBox(
                    width: 20,
                    height: 20,
                    child: CircularProgressIndicator(strokeWidth: 2),
                  ),
                ),
              )
            else if (qualityAssertions.isEmpty)
              Text(
                qualityAssertionsError ?? appTr('qualityAssertionsEmpty'),
                style: TextStyle(fontSize: 12, color: subtleText),
              )
            else
              ...qualityAssertions.take(6).map((item) {
                final statusColor = item.isPassed
                    ? PacerTheme.riskLow
                    : (item.isFailed
                        ? PacerTheme.riskHigh
                        : PacerTheme.riskMedium);
                return Container(
                  key: Key('ticket_quality_assertion_${item.id}'),
                  width: double.infinity,
                  margin: const EdgeInsets.only(bottom: 6),
                  padding: const EdgeInsets.all(9),
                  decoration: BoxDecoration(
                    color: isDark
                        ? const Color(0xFF0F172A)
                        : const Color(0xFFF8FAFC),
                    borderRadius: BorderRadius.circular(8),
                    border: Border.all(
                      color: item.isBlockerFailed
                          ? PacerTheme.riskHigh.withValues(alpha: 0.5)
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
                              item.suiteName,
                              style: TextStyle(
                                fontSize: 12.5,
                                fontWeight: FontWeight.bold,
                                color: cs.onSurface,
                              ),
                              overflow: TextOverflow.ellipsis,
                            ),
                          ),
                          const SizedBox(width: 6),
                          _buildMiniChip(item.statusLabel, statusColor),
                        ],
                      ),
                      const SizedBox(height: 4),
                      Wrap(
                        spacing: 6,
                        runSpacing: 4,
                        children: [
                          _buildMiniChip(
                            item.assertionType,
                            PacerTheme.primaryBlue,
                          ),
                          _buildMiniChip(
                            item.severity,
                            item.isBlocker
                                ? PacerTheme.riskHigh
                                : PacerTheme.riskMedium,
                          ),
                          if (item.targetTable.isNotEmpty)
                            _buildMiniChip(item.targetTable, subtleText),
                        ],
                      ),
                      if (item.lastDetail.trim().isNotEmpty) ...[
                        const SizedBox(height: 4),
                        Text(
                          item.lastDetail.trim(),
                          style: TextStyle(fontSize: 11.5, color: subtleText),
                        ),
                      ],
                    ],
                  ),
                );
              }),
          ],
        ),
      ),
    );
  }

  Widget _buildMiniChip(String text, Color color) {
    return Container(
      padding: const EdgeInsets.symmetric(horizontal: 7, vertical: 2.5),
      decoration: BoxDecoration(
        color: color.withValues(alpha: 0.13),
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
