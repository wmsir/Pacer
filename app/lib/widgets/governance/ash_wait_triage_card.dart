import 'package:flutter/material.dart';
import '../../l10n/app_localizations.dart';
import '../../models/governance_mobile_models.dart';
import '../../theme/pacer_theme.dart';

/// ASH 活跃会话等待事件分类堆叠条形图 + 根阻塞源 Step-Up 二次核验强杀研判卡
class AshWaitTriageCard extends StatelessWidget {
  final AshTimelineSnapshot? timeline;
  final bool loading;
  final bool sampling;
  final String? errorMessage;
  final Set<String> killingSessionIds;
  final VoidCallback onRefresh;
  final VoidCallback onCaptureSample;
  final Future<void> Function(AshBlockerSessionItem blocker) onKillBlocker;

  const AshWaitTriageCard({
    super.key,
    required this.timeline,
    this.loading = false,
    this.sampling = false,
    this.errorMessage,
    this.killingSessionIds = const {},
    required this.onRefresh,
    required this.onCaptureSample,
    required this.onKillBlocker,
  });

  static Color categoryColor(String category) {
    switch (category.trim().toUpperCase()) {
      case 'CPU':
        return PacerTheme.primaryBlue;
      case 'IO':
        return PacerTheme.accentCyan;
      case 'LOCK':
        return PacerTheme.riskHigh;
      case 'NETWORK':
        return PacerTheme.riskMedium;
      case 'COMMIT':
        return const Color(0xFF8B5CF6);
      default:
        return const Color(0xFF64748B);
    }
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
    final snap = timeline;
    final totalEvents = snap?.totalWaitEvents ?? 0;

    return Column(
      key: const Key('gov_ash_triage_section'),
      crossAxisAlignment: CrossAxisAlignment.start,
      children: [
        Row(
          children: [
            const Icon(
              Icons.stacked_bar_chart_outlined,
              size: 18,
              color: PacerTheme.riskHigh,
            ),
            const SizedBox(width: 6),
            Expanded(
              child: Text(
                '${appTr('govAshTitle')} ($totalEvents)',
                style: TextStyle(
                  fontSize: 13.5,
                  fontWeight: FontWeight.bold,
                  color: cs.onSurface,
                ),
              ),
            ),
            IconButton(
              key: const Key('gov_ash_refresh_btn'),
              visualDensity: VisualDensity.compact,
              tooltip: appTr('refresh'),
              onPressed: loading ? null : onRefresh,
              icon: const Icon(Icons.refresh, size: 18),
            ),
            FilledButton.tonalIcon(
              key: const Key('gov_ash_sample_btn'),
              style: FilledButton.styleFrom(
                visualDensity: VisualDensity.compact,
                padding:
                    const EdgeInsets.symmetric(horizontal: 10, vertical: 6),
              ),
              onPressed: sampling ? null : onCaptureSample,
              icon: sampling
                  ? const SizedBox(
                      width: 13,
                      height: 13,
                      child: CircularProgressIndicator(strokeWidth: 2),
                    )
                  : const Icon(Icons.bolt_outlined, size: 15),
              label: Text(
                appTr('govAshSampleAction'),
                style: const TextStyle(fontSize: 11.5),
              ),
            ),
          ],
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
            child: loading
                ? const Padding(
                    padding: EdgeInsets.symmetric(vertical: 20),
                    child: Center(
                      child: SizedBox(
                        width: 22,
                        height: 22,
                        child: CircularProgressIndicator(strokeWidth: 2),
                      ),
                    ),
                  )
                : Column(
                    crossAxisAlignment: CrossAxisAlignment.start,
                    children: [
                      if (errorMessage != null && errorMessage!.isNotEmpty) ...[
                        Text(
                          errorMessage!,
                          key: const Key('gov_ash_error_text'),
                          style: const TextStyle(
                            fontSize: 12,
                            color: PacerTheme.riskHigh,
                          ),
                        ),
                        const SizedBox(height: 8),
                      ],
                      if (snap == null || totalEvents <= 0)
                        Padding(
                          padding: const EdgeInsets.symmetric(vertical: 10),
                          child: Text(
                            appTr('govAshEmpty'),
                            style: TextStyle(fontSize: 12, color: subtleText),
                          ),
                        )
                      else ...[
                        // 堆叠等待事件类别分布条（CPU / IO / LOCK / NETWORK / COMMIT）
                        ClipRRect(
                          borderRadius: BorderRadius.circular(8),
                          child: SizedBox(
                            key: const Key('gov_ash_stacked_bar'),
                            height: 16,
                            child: Row(
                              children: [
                                for (final cat in [
                                  ...AshWaitBucket.canonicalCategories,
                                  if (snap.countForCategory('OTHER') > 0)
                                    'OTHER',
                                ])
                                  if (snap.countForCategory(cat) > 0)
                                    Expanded(
                                      flex: snap.countForCategory(cat),
                                      child: Container(
                                        key: Key('gov_ash_segment_$cat'),
                                        color: categoryColor(cat),
                                      ),
                                    ),
                              ],
                            ),
                          ),
                        ),
                        const SizedBox(height: 10),
                        Wrap(
                          spacing: 8,
                          runSpacing: 6,
                          children: AshWaitBucket.canonicalCategories.map((cat) {
                            final cnt = snap.countForCategory(cat);
                            final pct = (snap.shareOfCategory(cat) * 100)
                                .toStringAsFixed(0);
                            final color = categoryColor(cat);
                            return Container(
                              key: Key('gov_ash_legend_$cat'),
                              padding: const EdgeInsets.symmetric(
                                horizontal: 8,
                                vertical: 3,
                              ),
                              decoration: BoxDecoration(
                                color: color.withValues(alpha: isDark ? 0.2 : 0.1),
                                borderRadius: BorderRadius.circular(6),
                                border: Border.all(
                                  color: color.withValues(alpha: 0.35),
                                ),
                              ),
                              child: Row(
                                mainAxisSize: MainAxisSize.min,
                                children: [
                                  Container(
                                    width: 7,
                                    height: 7,
                                    decoration: BoxDecoration(
                                      shape: BoxShape.circle,
                                      color: color,
                                    ),
                                  ),
                                  const SizedBox(width: 5),
                                  Text(
                                    '$cat $cnt ($pct%)',
                                    style: TextStyle(
                                      fontFamily: 'monospace',
                                      fontSize: 11,
                                      fontWeight: FontWeight.w600,
                                      color: color,
                                    ),
                                  ),
                                ],
                              ),
                            );
                          }).toList(),
                        ),
                      ],

                      if (snap != null && snap.topBlockers.isNotEmpty) ...[
                        const SizedBox(height: 14),
                        Text(
                          appTr('govAshTopBlockers'),
                          style: TextStyle(
                            fontSize: 12.5,
                            fontWeight: FontWeight.bold,
                            color: cs.onSurface,
                          ),
                        ),
                        const SizedBox(height: 8),
                        ...snap.topBlockers.map((blocker) {
                          final busy =
                              killingSessionIds.contains(blocker.sessionId);
                          final catColor = categoryColor(blocker.waitCategory);
                          return Padding(
                            padding: const EdgeInsets.only(bottom: 8),
                            child: Material(
                              key: Key('gov_ash_blocker_${blocker.sessionId}'),
                              color: isDark
                                  ? const Color(0xFF0F172A)
                                  : const Color(0xFFF8FAFC),
                              shape: RoundedRectangleBorder(
                                borderRadius: BorderRadius.circular(10),
                                side: BorderSide(
                                  color: PacerTheme.riskHigh
                                      .withValues(alpha: 0.45),
                                ),
                              ),
                              clipBehavior: Clip.antiAlias,
                              child: ListTile(
                                contentPadding: const EdgeInsets.symmetric(
                                  horizontal: 12,
                                  vertical: 4,
                                ),
                                leading: CircleAvatar(
                                  radius: 16,
                                  backgroundColor:
                                      catColor.withValues(alpha: 0.16),
                                  child: Icon(
                                    Icons.lock_person_outlined,
                                    size: 16,
                                    color: catColor,
                                  ),
                                ),
                                title: Row(
                                  children: [
                                    Text(
                                      'SID #${blocker.sessionId}',
                                      style: TextStyle(
                                        fontFamily: 'monospace',
                                        fontSize: 12.5,
                                        fontWeight: FontWeight.bold,
                                        color: cs.onSurface,
                                      ),
                                    ),
                                    const SizedBox(width: 6),
                                    Container(
                                      padding: const EdgeInsets.symmetric(
                                        horizontal: 6,
                                        vertical: 1.5,
                                      ),
                                      decoration: BoxDecoration(
                                        color: PacerTheme.riskHigh
                                            .withValues(alpha: 0.14),
                                        borderRadius: BorderRadius.circular(5),
                                      ),
                                      child: Text(
                                        '阻塞 ${blocker.blockedCount} 会话',
                                        style: const TextStyle(
                                          fontSize: 10.5,
                                          fontWeight: FontWeight.bold,
                                          color: PacerTheme.riskHigh,
                                        ),
                                      ),
                                    ),
                                  ],
                                ),
                                subtitle: Column(
                                  crossAxisAlignment: CrossAxisAlignment.start,
                                  children: [
                                    const SizedBox(height: 3),
                                    Text(
                                      '${blocker.waitCategory} · ${blocker.waitEvent}'
                                      '${blocker.dbName.isNotEmpty ? " · ${blocker.dbName}" : ""}',
                                      style: TextStyle(
                                        fontSize: 11.5,
                                        color: subtleText,
                                      ),
                                    ),
                                    if (blocker.sampleSql.trim().isNotEmpty) ...[
                                      const SizedBox(height: 3),
                                      Text(
                                        blocker.sampleSql.trim(),
                                        maxLines: 2,
                                        overflow: TextOverflow.ellipsis,
                                        style: TextStyle(
                                          fontFamily: 'monospace',
                                          fontSize: 11,
                                          color: cs.onSurface
                                              .withValues(alpha: 0.85),
                                        ),
                                      ),
                                    ],
                                  ],
                                ),
                                trailing: ElevatedButton.icon(
                                  key: Key(
                                    'gov_ash_kill_btn_${blocker.sessionId}',
                                  ),
                                  style: ElevatedButton.styleFrom(
                                    backgroundColor: PacerTheme.riskHigh,
                                    foregroundColor: Colors.white,
                                    visualDensity: VisualDensity.compact,
                                    padding: const EdgeInsets.symmetric(
                                      horizontal: 10,
                                      vertical: 6,
                                    ),
                                  ),
                                  onPressed: busy
                                      ? null
                                      : () => onKillBlocker(blocker),
                                  icon: busy
                                      ? const SizedBox(
                                          width: 12,
                                          height: 12,
                                          child: CircularProgressIndicator(
                                            strokeWidth: 2,
                                            color: Colors.white,
                                          ),
                                        )
                                      : const Icon(
                                          Icons.gpp_maybe_outlined,
                                          size: 14,
                                        ),
                                  label: Text(
                                    appTr('govAshQuickKillAction'),
                                    style: const TextStyle(fontSize: 11),
                                  ),
                                ),
                              ),
                            ),
                          );
                        }),
                      ],
                    ],
                  ),
          ),
        ),
      ],
    );
  }
}
