import 'package:flutter/material.dart';
import '../../l10n/app_localizations.dart';
import '../../models/governance_mobile_models.dart';
import '../../theme/pacer_theme.dart';

/// 逻辑分片组健康态势总览与多分片灰度金丝雀波次应急暂停 / 恢复 / 中止控制卡
class ShardWaveControlCard extends StatelessWidget {
  final List<LogicalShardGroupItem> shardGroups;
  final bool loading;
  final String? errorMessage;
  final Set<String> controllingKeys;
  final VoidCallback onRefresh;
  final Future<void> Function(LogicalShardGroupItem group, String action)
      onControlWave;

  const ShardWaveControlCard({
    super.key,
    required this.shardGroups,
    this.loading = false,
    this.errorMessage,
    this.controllingKeys = const {},
    required this.onRefresh,
    required this.onControlWave,
  });

  Color _statusAccent(String status) {
    switch (status.trim().toUpperCase()) {
      case 'PAUSED':
        return PacerTheme.riskMedium;
      case 'ABORTED':
      case 'HALTED':
      case 'FAILED':
        return PacerTheme.riskHigh;
      case 'RUNNING':
      case 'CANARY':
      case 'GRAY':
      case 'RESUMED':
        return PacerTheme.accentCyan;
      case 'COMPLETED':
      case 'SUCCEEDED':
        return PacerTheme.riskLow;
      default:
        return PacerTheme.primaryBlue;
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

    return Column(
      key: const Key('gov_shard_wave_section'),
      crossAxisAlignment: CrossAxisAlignment.start,
      children: [
        Row(
          children: [
            const Icon(
              Icons.account_tree_outlined,
              size: 18,
              color: PacerTheme.primaryBlue,
            ),
            const SizedBox(width: 6),
            Expanded(
              child: Text(
                '${appTr('govShardWaveTitle')} (${shardGroups.length})',
                style: TextStyle(
                  fontSize: 13.5,
                  fontWeight: FontWeight.bold,
                  color: cs.onSurface,
                ),
              ),
            ),
            IconButton(
              key: const Key('gov_shard_refresh_btn'),
              visualDensity: VisualDensity.compact,
              tooltip: appTr('refresh'),
              onPressed: loading ? null : onRefresh,
              icon: const Icon(Icons.refresh, size: 18),
            ),
          ],
        ),
        const SizedBox(height: 8),
        if (loading)
          Card(
            elevation: 0,
            shape: RoundedRectangleBorder(
              borderRadius: BorderRadius.circular(14),
              side: BorderSide(color: borderColor),
            ),
            child: const Padding(
              padding: EdgeInsets.symmetric(vertical: 22),
              child: Center(
                child: SizedBox(
                  width: 22,
                  height: 22,
                  child: CircularProgressIndicator(strokeWidth: 2),
                ),
              ),
            ),
          )
        else if (shardGroups.isEmpty)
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
                  if (errorMessage != null && errorMessage!.isNotEmpty) ...[
                    Text(
                      errorMessage!,
                      style: const TextStyle(
                        fontSize: 12,
                        color: PacerTheme.riskHigh,
                      ),
                    ),
                    const SizedBox(height: 6),
                  ],
                  Text(
                    appTr('govShardWaveEmpty'),
                    style: TextStyle(fontSize: 12, color: subtleText),
                  ),
                ],
              ),
            ),
          )
        else ...[
          if (errorMessage != null && errorMessage!.isNotEmpty)
            Padding(
              padding: const EdgeInsets.only(bottom: 8),
              child: Text(
                errorMessage!,
                style: const TextStyle(
                  fontSize: 12,
                  color: PacerTheme.riskHigh,
                ),
              ),
            ),
          ...shardGroups.map((group) {
            final status = group.effectiveWaveStatus;
            final accent = _statusAccent(status);
            final wave = group.rolloutWave;
            final busyAny = controllingKeys.any(
              (k) => k.startsWith('${group.id}_'),
            );

            return Card(
              key: Key('gov_shard_group_card_${group.id}'),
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
                    Material(
                      color: Colors.transparent,
                      child: ListTile(
                        contentPadding: EdgeInsets.zero,
                        dense: true,
                        leading: CircleAvatar(
                          radius: 17,
                          backgroundColor: accent.withValues(alpha: 0.14),
                          child: Icon(
                            Icons.hub_outlined,
                            size: 17,
                            color: accent,
                          ),
                        ),
                        title: Text(
                          group.title,
                          style: TextStyle(
                            fontSize: 13.5,
                            fontWeight: FontWeight.bold,
                            color: cs.onSurface,
                          ),
                          overflow: TextOverflow.ellipsis,
                        ),
                        subtitle: Text(
                          '${group.groupCode} · ${group.routingStrategy}'
                          '${group.logicalTablePattern.isNotEmpty ? " · ${group.logicalTablePattern}" : ""}',
                          style: TextStyle(
                            fontFamily: 'monospace',
                            fontSize: 11,
                            color: subtleText,
                          ),
                          overflow: TextOverflow.ellipsis,
                        ),
                        trailing: Container(
                          key: Key('gov_shard_status_badge_${group.id}'),
                          padding: const EdgeInsets.symmetric(
                            horizontal: 8,
                            vertical: 3,
                          ),
                          decoration: BoxDecoration(
                            color: accent.withValues(alpha: isDark ? 0.2 : 0.12),
                            borderRadius: BorderRadius.circular(6),
                          ),
                          child: Text(
                            status,
                            style: TextStyle(
                              fontFamily: 'monospace',
                              fontSize: 11,
                              fontWeight: FontWeight.bold,
                              color: accent,
                            ),
                          ),
                        ),
                      ),
                    ),
                    const SizedBox(height: 6),
                    Wrap(
                      spacing: 8,
                      runSpacing: 6,
                      children: [
                        _buildPill(
                          appTr('govShardHealthyCount', {
                            'healthy': group.healthyShardCount,
                            'total': group.shardCount,
                          }),
                          group.isAllShardsHealthy
                              ? PacerTheme.riskLow
                              : PacerTheme.riskMedium,
                          isDark,
                        ),
                        if (group.shardKeyColumn.isNotEmpty)
                          _buildPill(
                            '分片键: ${group.shardKeyColumn}',
                            PacerTheme.primaryBlue,
                            isDark,
                            monospace: true,
                          ),
                        if (wave != null)
                          _buildPill(
                            '${wave.currentStage} (${wave.completedShards}/${wave.totalShards > 0 ? wave.totalShards : group.shardCount})',
                            accent,
                            isDark,
                            monospace: true,
                          ),
                      ],
                    ),
                    if (wave != null &&
                        (wave.totalShards > 0 || group.shardCount > 0)) ...[
                      const SizedBox(height: 10),
                      ClipRRect(
                        borderRadius: BorderRadius.circular(6),
                        child: LinearProgressIndicator(
                          minHeight: 6,
                          value: wave.progressRatio,
                          color: accent,
                          backgroundColor: borderColor,
                        ),
                      ),
                      if (wave.message.trim().isNotEmpty) ...[
                        const SizedBox(height: 5),
                        Text(
                          wave.message.trim(),
                          style: TextStyle(fontSize: 11.5, color: subtleText),
                        ),
                      ],
                    ],
                    const SizedBox(height: 12),
                    Wrap(
                      spacing: 8,
                      runSpacing: 8,
                      children: [
                        OutlinedButton.icon(
                          key: Key('gov_shard_pause_${group.id}'),
                          style: OutlinedButton.styleFrom(
                            foregroundColor: PacerTheme.riskMedium,
                            side: const BorderSide(color: PacerTheme.riskMedium),
                            visualDensity: VisualDensity.compact,
                          ),
                          onPressed: busyAny
                              ? null
                              : () => onControlWave(group, 'PAUSE'),
                          icon: const Icon(
                            Icons.pause_circle_outline,
                            size: 15,
                          ),
                          label: Text(
                            appTr('govShardPauseAction'),
                            style: const TextStyle(fontSize: 11.5),
                          ),
                        ),
                        OutlinedButton.icon(
                          key: Key('gov_shard_resume_${group.id}'),
                          style: OutlinedButton.styleFrom(
                            foregroundColor: PacerTheme.riskLow,
                            side: const BorderSide(color: PacerTheme.riskLow),
                            visualDensity: VisualDensity.compact,
                          ),
                          onPressed: busyAny
                              ? null
                              : () => onControlWave(group, 'RESUME'),
                          icon: const Icon(
                            Icons.play_circle_outline,
                            size: 15,
                          ),
                          label: Text(
                            appTr('govShardResumeAction'),
                            style: const TextStyle(fontSize: 11.5),
                          ),
                        ),
                        ElevatedButton.icon(
                          key: Key('gov_shard_abort_${group.id}'),
                          style: ElevatedButton.styleFrom(
                            backgroundColor: PacerTheme.riskHigh,
                            foregroundColor: Colors.white,
                            visualDensity: VisualDensity.compact,
                          ),
                          onPressed: busyAny
                              ? null
                              : () => onControlWave(group, 'ABORT'),
                          icon: const Icon(Icons.stop_circle_outlined, size: 15),
                          label: Text(
                            appTr('govShardAbortAction'),
                            style: const TextStyle(fontSize: 11.5),
                          ),
                        ),
                      ],
                    ),
                  ],
                ),
              ),
            );
          }),
        ],
      ],
    );
  }

  Widget _buildPill(
    String label,
    Color color,
    bool isDark, {
    bool monospace = false,
  }) {
    return Container(
      padding: const EdgeInsets.symmetric(horizontal: 7, vertical: 3),
      decoration: BoxDecoration(
        color: color.withValues(alpha: isDark ? 0.18 : 0.1),
        borderRadius: BorderRadius.circular(6),
      ),
      child: Text(
        label,
        style: TextStyle(
          fontFamily: monospace ? 'monospace' : null,
          fontSize: 11,
          fontWeight: FontWeight.w600,
          color: color,
        ),
      ),
    );
  }
}
