import 'package:flutter/material.dart';
import '../../l10n/app_localizations.dart';
import '../../models/governance_mobile_models.dart';
import '../../theme/pacer_theme.dart';

/// 企业变更日历与封网冲突雷达卡片：
/// - 展示即将执行的排期变更任务；
/// - 以红色高亮封网窗口冲突、琥珀色高亮同表并发碰撞；
/// - 推荐低风险错峰安全执行窗口。
class ChangeCalendarConflictCard extends StatelessWidget {
  final ChangeCalendarSummary? calendar;
  final bool loading;
  final String? errorMessage;
  final VoidCallback onRefresh;

  const ChangeCalendarConflictCard({
    super.key,
    required this.calendar,
    this.loading = false,
    this.errorMessage,
    required this.onRefresh,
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
    final cal = calendar;
    final conflictCount = cal?.totalConflicts ?? 0;

    return Column(
      key: const Key('gov_change_calendar_section'),
      crossAxisAlignment: CrossAxisAlignment.start,
      children: [
        Row(
          children: [
            Icon(
              Icons.calendar_month_outlined,
              size: 18,
              color: conflictCount > 0
                  ? PacerTheme.riskHigh
                  : PacerTheme.primaryBlue,
            ),
            const SizedBox(width: 6),
            Expanded(
              child: Text(
                '${appTr('govChangeCalTitle')} (${cal?.totalEvents ?? 0})',
                style: TextStyle(
                  fontSize: 13.5,
                  fontWeight: FontWeight.bold,
                  color: cs.onSurface,
                ),
                overflow: TextOverflow.ellipsis,
              ),
            ),
            if (conflictCount > 0)
              Container(
                key: const Key('gov_change_cal_conflict_count_badge'),
                padding: const EdgeInsets.symmetric(horizontal: 7, vertical: 2),
                decoration: BoxDecoration(
                  color: PacerTheme.riskHigh.withValues(alpha: 0.14),
                  borderRadius: BorderRadius.circular(10),
                ),
                child: Text(
                  '$conflictCount',
                  style: const TextStyle(
                    fontSize: 11,
                    fontWeight: FontWeight.bold,
                    color: PacerTheme.riskHigh,
                  ),
                ),
              ),
            IconButton(
              key: const Key('gov_change_cal_refresh_btn'),
              visualDensity: VisualDensity.compact,
              tooltip: appTr('refresh'),
              onPressed: loading ? null : onRefresh,
              icon: const Icon(Icons.refresh, size: 18),
            ),
          ],
        ),
        const SizedBox(height: 8),
        Card(
          elevation: 0,
          color: cs.surface,
          shape: RoundedRectangleBorder(
            borderRadius: BorderRadius.circular(14),
            side: BorderSide(
              color: conflictCount > 0
                  ? PacerTheme.riskHigh.withValues(alpha: 0.5)
                  : borderColor,
            ),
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
                          style: const TextStyle(
                            fontSize: 12,
                            color: PacerTheme.riskHigh,
                          ),
                        ),
                        const SizedBox(height: 8),
                      ],
                      if (cal == null ||
                          (cal.events.isEmpty &&
                              cal.conflicts.isEmpty &&
                              cal.recommendedSlots.isEmpty))
                        Text(
                          appTr('govChangeCalEmpty'),
                          style: TextStyle(fontSize: 12, color: subtleText),
                        )
                      else ...[
                        Wrap(
                          spacing: 8,
                          runSpacing: 6,
                          children: [
                            _metricChip(
                              '排期变更 ${cal.totalEvents}',
                              PacerTheme.primaryBlue,
                              isDark,
                            ),
                            _metricChip(
                              '${appTr('govChangeCalFreezeBadge')} ${cal.freezeConflictCount}',
                              cal.freezeConflictCount > 0
                                  ? PacerTheme.riskHigh
                                  : PacerTheme.riskLow,
                              isDark,
                            ),
                            _metricChip(
                              '${appTr('govChangeCalTableCollisionBadge')} ${cal.tableCollisionCount}',
                              cal.tableCollisionCount > 0
                                  ? PacerTheme.riskMedium
                                  : PacerTheme.riskLow,
                              isDark,
                            ),
                          ],
                        ),
                        const SizedBox(height: 12),
                        if (cal.conflicts.isEmpty)
                          Container(
                            width: double.infinity,
                            padding: const EdgeInsets.all(10),
                            decoration: BoxDecoration(
                              color: PacerTheme.riskLow
                                  .withValues(alpha: isDark ? 0.16 : 0.08),
                              borderRadius: BorderRadius.circular(10),
                              border: Border.all(
                                color:
                                    PacerTheme.riskLow.withValues(alpha: 0.35),
                              ),
                            ),
                            child: Row(
                              children: [
                                const Icon(
                                  Icons.check_circle_outline,
                                  size: 16,
                                  color: PacerTheme.riskLow,
                                ),
                                const SizedBox(width: 8),
                                Expanded(
                                  child: Text(
                                    appTr('govChangeCalNoConflicts'),
                                    style: const TextStyle(
                                      fontSize: 12,
                                      fontWeight: FontWeight.w600,
                                      color: PacerTheme.riskLow,
                                    ),
                                  ),
                                ),
                              ],
                            ),
                          )
                        else ...[
                          Text(
                            appTr('govChangeCalConflictsTitle'),
                            style: TextStyle(
                              fontSize: 12.5,
                              fontWeight: FontWeight.bold,
                              color: cs.onSurface,
                            ),
                          ),
                          const SizedBox(height: 6),
                          Column(
                            key: const Key('gov_change_cal_conflicts_list'),
                            children: List.generate(
                              cal.conflicts.length,
                              (index) => _buildConflictTile(
                                context,
                                cal.conflicts[index],
                                index,
                                isDark: isDark,
                                subtleText: subtleText,
                              ),
                            ),
                          ),
                        ],
                        if (cal.events.isNotEmpty) ...[
                          const SizedBox(height: 12),
                          Column(
                            key: const Key('gov_change_cal_events_list'),
                            children: cal.events.take(8).map((ev) {
                              final conflictColor = ev.inFreezeWindow
                                  ? PacerTheme.riskHigh
                                  : (ev.hasCollision
                                      ? PacerTheme.riskMedium
                                      : PacerTheme.primaryBlue);
                              return Container(
                                key: Key('gov_change_cal_event_${ev.id}'),
                                margin: const EdgeInsets.only(bottom: 8),
                                decoration: BoxDecoration(
                                  color: isDark
                                      ? const Color(0xFF0F172A)
                                      : const Color(0xFFF8FAFC),
                                  borderRadius: BorderRadius.circular(10),
                                  border: Border.all(
                                    color: ev.hasAnyConflict
                                        ? conflictColor.withValues(alpha: 0.55)
                                        : borderColor,
                                  ),
                                ),
                                child: Material(
                                  color: Colors.transparent,
                                  child: ListTile(
                                    dense: true,
                                    contentPadding: const EdgeInsets.symmetric(
                                      horizontal: 10,
                                      vertical: 2,
                                    ),
                                    leading: CircleAvatar(
                                      radius: 15,
                                      backgroundColor:
                                          conflictColor.withValues(alpha: 0.15),
                                      child: Icon(
                                        ev.inFreezeWindow
                                            ? Icons.ac_unit_outlined
                                            : (ev.hasCollision
                                                ? Icons.warning_amber_rounded
                                                : Icons.event_note_outlined),
                                        size: 16,
                                        color: conflictColor,
                                      ),
                                    ),
                                    title: Text(
                                      ev.refCode.isNotEmpty
                                          ? '${ev.refCode} · ${ev.title}'
                                          : ev.title,
                                      style: TextStyle(
                                        fontSize: 12.5,
                                        fontWeight: FontWeight.bold,
                                        color: cs.onSurface,
                                      ),
                                      overflow: TextOverflow.ellipsis,
                                    ),
                                    subtitle: Column(
                                      crossAxisAlignment:
                                          CrossAxisAlignment.start,
                                      children: [
                                        Text(
                                          '${ev.instanceName}${ev.dbName.isNotEmpty ? '/${ev.dbName}' : ''} · ${ev.windowLabel}',
                                          style: TextStyle(
                                            fontSize: 11,
                                            color: subtleText,
                                          ),
                                          overflow: TextOverflow.ellipsis,
                                        ),
                                        if (ev.tables.isNotEmpty ||
                                            ev.hasAnyConflict)
                                          Padding(
                                            padding:
                                                const EdgeInsets.only(top: 4),
                                            child: Wrap(
                                              spacing: 5,
                                              runSpacing: 4,
                                              children: [
                                                if (ev.inFreezeWindow)
                                                  _metricChip(
                                                    appTr(
                                                      'govChangeCalFreezeBadge',
                                                    ),
                                                    PacerTheme.riskHigh,
                                                    isDark,
                                                  ),
                                                if (ev.hasCollision)
                                                  _metricChip(
                                                    appTr(
                                                      'govChangeCalTableCollisionBadge',
                                                    ),
                                                    PacerTheme.riskMedium,
                                                    isDark,
                                                  ),
                                                ...ev.tables.take(3).map(
                                                      (t) => _metricChip(
                                                        t,
                                                        subtleText,
                                                        isDark,
                                                        monospace: true,
                                                      ),
                                                    ),
                                              ],
                                            ),
                                          ),
                                      ],
                                    ),
                                  ),
                                ),
                              );
                            }).toList(),
                          ),
                        ],
                        if (cal.recommendedSlots.isNotEmpty) ...[
                          const SizedBox(height: 10),
                          Text(
                            appTr('govChangeCalSafeSlotsTitle'),
                            style: TextStyle(
                              fontSize: 12.5,
                              fontWeight: FontWeight.bold,
                              color: cs.onSurface,
                            ),
                          ),
                          const SizedBox(height: 6),
                          Column(
                            key: const Key('gov_change_cal_safe_slots'),
                            children: List.generate(
                              cal.recommendedSlots.length,
                              (i) {
                                final slot = cal.recommendedSlots[i];
                                return Container(
                                  key: Key('gov_change_cal_slot_$i'),
                                  width: double.infinity,
                                  margin: const EdgeInsets.only(bottom: 6),
                                  padding: const EdgeInsets.all(10),
                                  decoration: BoxDecoration(
                                    color: PacerTheme.riskLow.withValues(
                                      alpha: isDark ? 0.14 : 0.07,
                                    ),
                                    borderRadius: BorderRadius.circular(10),
                                    border: Border.all(
                                      color: PacerTheme.riskLow
                                          .withValues(alpha: 0.35),
                                    ),
                                  ),
                                  child: Row(
                                    children: [
                                      const Icon(
                                        Icons.schedule_outlined,
                                        size: 16,
                                        color: PacerTheme.riskLow,
                                      ),
                                      const SizedBox(width: 8),
                                      Expanded(
                                        child: Column(
                                          crossAxisAlignment:
                                              CrossAxisAlignment.start,
                                          children: [
                                            Text(
                                              slot.slotLabel,
                                              style: TextStyle(
                                                fontFamily: 'monospace',
                                                fontSize: 12,
                                                fontWeight: FontWeight.bold,
                                                color: cs.onSurface,
                                              ),
                                            ),
                                            if (slot.reason.isNotEmpty)
                                              Text(
                                                slot.reason,
                                                style: TextStyle(
                                                  fontSize: 11,
                                                  color: subtleText,
                                                ),
                                              ),
                                          ],
                                        ),
                                      ),
                                      _metricChip(
                                        '风险 ${slot.riskScore}',
                                        PacerTheme.riskLow,
                                        isDark,
                                      ),
                                    ],
                                  ),
                                );
                              },
                            ),
                          ),
                        ],
                      ],
                    ],
                  ),
          ),
        ),
      ],
    );
  }

  Widget _buildConflictTile(
    BuildContext context,
    ChangeCalendarConflictItem conflict,
    int index, {
    required bool isDark,
    required Color subtleText,
  }) {
    final cs = Theme.of(context).colorScheme;
    final color =
        conflict.isFreezeConflict ? PacerTheme.riskHigh : PacerTheme.riskMedium;
    final badgeText = conflict.isFreezeConflict
        ? appTr('govChangeCalFreezeBadge')
        : appTr('govChangeCalTableCollisionBadge');

    return Container(
      key: Key('gov_change_cal_conflict_$index'),
      width: double.infinity,
      margin: const EdgeInsets.only(bottom: 8),
      padding: const EdgeInsets.all(10),
      decoration: BoxDecoration(
        color: color.withValues(alpha: isDark ? 0.18 : 0.08),
        borderRadius: BorderRadius.circular(10),
        border: Border.all(color: color.withValues(alpha: 0.45)),
      ),
      child: Column(
        crossAxisAlignment: CrossAxisAlignment.start,
        children: [
          Wrap(
            spacing: 6,
            runSpacing: 4,
            crossAxisAlignment: WrapCrossAlignment.center,
            children: [
              _metricChip(badgeText, color, isDark),
              if (conflict.tableName.isNotEmpty)
                _metricChip(
                  conflict.tableName,
                  cs.onSurface,
                  isDark,
                  monospace: true,
                ),
              if (conflict.windowLabel.isNotEmpty)
                Text(
                  conflict.windowLabel,
                  style: TextStyle(
                    fontFamily: 'monospace',
                    fontSize: 11,
                    color: subtleText,
                  ),
                ),
            ],
          ),
          if (conflict.description.isNotEmpty) ...[
            const SizedBox(height: 5),
            Text(
              conflict.description,
              style: TextStyle(fontSize: 12, color: cs.onSurface, height: 1.35),
            ),
          ],
          if (conflict.involvedRefs.isNotEmpty) ...[
            const SizedBox(height: 4),
            Text(
              '涉及对象: ${conflict.involvedRefs.join(' · ')}',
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
  }

  Widget _metricChip(
    String text,
    Color color,
    bool isDark, {
    bool monospace = false,
  }) {
    return Container(
      padding: const EdgeInsets.symmetric(horizontal: 7, vertical: 2.5),
      decoration: BoxDecoration(
        color: color.withValues(alpha: isDark ? 0.2 : 0.11),
        borderRadius: BorderRadius.circular(6),
      ),
      child: Text(
        text,
        style: TextStyle(
          fontFamily: monospace ? 'monospace' : null,
          fontSize: 10.5,
          fontWeight: FontWeight.w600,
          color: color,
        ),
      ),
    );
  }
}
