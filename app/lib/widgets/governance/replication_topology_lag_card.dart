import 'package:flutter/material.dart';
import '../../l10n/app_localizations.dart';
import '../../models/governance_mobile_models.dart';
import '../../theme/pacer_theme.dart';

/// 主从复制拓扑、复制延迟、GTID/LSN 差距、read_only 漂移告警与主从切换就绪度卡片
class ReplicationTopologyLagCard extends StatelessWidget {
  final ReplicationTopologySummary? topology;
  final bool loading;
  final String? errorMessage;
  final VoidCallback onRefresh;

  const ReplicationTopologyLagCard({
    super.key,
    required this.topology,
    this.loading = false,
    this.errorMessage,
    required this.onRefresh,
  });

  Color _scoreColor(int score, bool hasDrift) {
    if (hasDrift || score < 50) return PacerTheme.riskHigh;
    if (score < 80) return PacerTheme.riskMedium;
    return PacerTheme.riskLow;
  }

  Color _lagColor(double lagSec) {
    if (lagSec >= 30.0) return PacerTheme.riskHigh;
    if (lagSec >= 5.0) return PacerTheme.riskMedium;
    return PacerTheme.riskLow;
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
    final topo = topology;
    final score = topo?.failoverReadinessScore ?? 0;
    final hasDrift = topo?.hasReadOnlyDrift ?? false;
    final scoreColor =
        topo == null ? PacerTheme.primaryBlue : _scoreColor(score, hasDrift);

    return Column(
      key: const Key('gov_repl_topology_section'),
      crossAxisAlignment: CrossAxisAlignment.start,
      children: [
        Row(
          children: [
            Icon(
              Icons.device_hub_outlined,
              size: 18,
              color: hasDrift ? PacerTheme.riskHigh : PacerTheme.accentCyan,
            ),
            const SizedBox(width: 6),
            Expanded(
              child: Text(
                appTr('govReplTopoTitle'),
                style: TextStyle(
                  fontSize: 13.5,
                  fontWeight: FontWeight.bold,
                  color: cs.onSurface,
                ),
                overflow: TextOverflow.ellipsis,
              ),
            ),
            IconButton(
              key: const Key('gov_repl_topo_refresh_btn'),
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
              color: hasDrift
                  ? PacerTheme.riskHigh.withValues(alpha: 0.6)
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
                      if (topo == null || topo.nodes.isEmpty)
                        Text(
                          appTr('govReplTopoEmpty'),
                          style: TextStyle(fontSize: 12, color: subtleText),
                        )
                      else ...[
                        // 1. 切换就绪评分 0..100 + 核心延迟指标
                        Container(
                          key: const Key('gov_repl_readiness_score'),
                          padding: const EdgeInsets.all(12),
                          decoration: BoxDecoration(
                            color: scoreColor.withValues(
                              alpha: isDark ? 0.16 : 0.08,
                            ),
                            borderRadius: BorderRadius.circular(10),
                            border: Border.all(
                              color: scoreColor.withValues(alpha: 0.4),
                            ),
                          ),
                          child: Column(
                            crossAxisAlignment: CrossAxisAlignment.start,
                            children: [
                              Row(
                                children: [
                                  Expanded(
                                    child: Text(
                                      appTr('govReplReadinessScoreLabel'),
                                      style: TextStyle(
                                        fontSize: 12.5,
                                        fontWeight: FontWeight.bold,
                                        color: cs.onSurface,
                                      ),
                                    ),
                                  ),
                                  Text(
                                    '$score / 100',
                                    style: TextStyle(
                                      fontFamily: 'monospace',
                                      fontSize: 16,
                                      fontWeight: FontWeight.bold,
                                      color: scoreColor,
                                    ),
                                  ),
                                ],
                              ),
                              const SizedBox(height: 8),
                              ClipRRect(
                                borderRadius: BorderRadius.circular(6),
                                child: LinearProgressIndicator(
                                  minHeight: 7,
                                  value: (score / 100).clamp(0.0, 1.0),
                                  color: scoreColor,
                                  backgroundColor: borderColor,
                                ),
                              ),
                              const SizedBox(height: 8),
                              Wrap(
                                spacing: 8,
                                runSpacing: 6,
                                children: [
                                  _pill(
                                    '${appTr('govReplMaxLagLabel')}: ${topo.maxLagSec.toStringAsFixed(1)}s (${ReplicationTopologySummary.formatLagBytes(topo.maxLagBytes)})',
                                    _lagColor(topo.maxLagSec),
                                    isDark,
                                    monospace: true,
                                  ),
                                  _pill(
                                    '${appTr('govReplGtidGapLabel')}: ${topo.gtidOrLsnStatus}',
                                    PacerTheme.primaryBlue,
                                    isDark,
                                    monospace: true,
                                  ),
                                ],
                              ),
                            ],
                          ),
                        ),
                        // 2. read_only 漂移高危告警条
                        if (hasDrift) ...[
                          const SizedBox(height: 10),
                          Container(
                            key: const Key('gov_repl_readonly_drift_banner'),
                            width: double.infinity,
                            padding: const EdgeInsets.all(10),
                            decoration: BoxDecoration(
                              color: PacerTheme.riskHigh.withValues(
                                alpha: isDark ? 0.2 : 0.09,
                              ),
                              borderRadius: BorderRadius.circular(10),
                              border: Border.all(
                                color:
                                    PacerTheme.riskHigh.withValues(alpha: 0.5),
                              ),
                            ),
                            child: Column(
                              crossAxisAlignment: CrossAxisAlignment.start,
                              children: [
                                Row(
                                  children: [
                                    const Icon(
                                      Icons.gpp_maybe_outlined,
                                      size: 16,
                                      color: PacerTheme.riskHigh,
                                    ),
                                    const SizedBox(width: 6),
                                    Expanded(
                                      child: Text(
                                        appTr('govReplReadOnlyDriftTitle'),
                                        style: const TextStyle(
                                          fontSize: 12,
                                          fontWeight: FontWeight.bold,
                                          color: PacerTheme.riskHigh,
                                        ),
                                      ),
                                    ),
                                  ],
                                ),
                                ...topo.readOnlyDriftWarnings.map(
                                  (w) => Padding(
                                    padding: const EdgeInsets.only(top: 4),
                                    child: Text(
                                      '• $w',
                                      style: TextStyle(
                                        fontSize: 11.5,
                                        color: cs.onSurface,
                                      ),
                                    ),
                                  ),
                                ),
                              ],
                            ),
                          ),
                        ],
                        const SizedBox(height: 12),
                        // 3. Primary -> Replica 拓扑节点列表
                        ...topo.primaryNodes.map(
                          (node) => _buildNodeTile(
                            context,
                            node,
                            isDark: isDark,
                            borderColor: borderColor,
                            subtleText: subtleText,
                          ),
                        ),
                        if (topo.primaryNodes.isNotEmpty &&
                            topo.replicaNodes.isNotEmpty)
                          Padding(
                            padding: const EdgeInsets.symmetric(vertical: 4),
                            child: Row(
                              mainAxisAlignment: MainAxisAlignment.center,
                              children: [
                                Icon(
                                  Icons.south,
                                  size: 16,
                                  color: subtleText,
                                ),
                                const SizedBox(width: 6),
                                Text(
                                  'Primary → Replica (${topo.replicaNodes.length})',
                                  style: TextStyle(
                                    fontFamily: 'monospace',
                                    fontSize: 11,
                                    fontWeight: FontWeight.w600,
                                    color: subtleText,
                                  ),
                                ),
                              ],
                            ),
                          ),
                        ...topo.replicaNodes.map(
                          (node) => _buildNodeTile(
                            context,
                            node,
                            isDark: isDark,
                            borderColor: borderColor,
                            subtleText: subtleText,
                          ),
                        ),
                        if (topo.summary.trim().isNotEmpty) ...[
                          const SizedBox(height: 6),
                          Text(
                            topo.summary.trim(),
                            style: TextStyle(
                              fontSize: 11.5,
                              color: subtleText,
                              height: 1.35,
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

  Widget _buildNodeTile(
    BuildContext context,
    ReplicationTopologyNode node, {
    required bool isDark,
    required Color borderColor,
    required Color subtleText,
  }) {
    final cs = Theme.of(context).colorScheme;
    final accent = node.isPrimary
        ? PacerTheme.primaryBlue
        : (node.hasEffectiveReadOnlyDrift
            ? PacerTheme.riskHigh
            : _lagColor(node.lagSeconds));

    return Container(
      key: Key('gov_repl_node_${node.instanceId}'),
      margin: const EdgeInsets.only(bottom: 8),
      decoration: BoxDecoration(
        color: isDark ? const Color(0xFF0F172A) : const Color(0xFFF8FAFC),
        borderRadius: BorderRadius.circular(10),
        border: Border.all(
          color: node.hasEffectiveReadOnlyDrift
              ? PacerTheme.riskHigh.withValues(alpha: 0.6)
              : borderColor,
        ),
      ),
      child: Material(
        color: Colors.transparent,
        child: ListTile(
          dense: true,
          contentPadding:
              const EdgeInsets.symmetric(horizontal: 10, vertical: 4),
          leading: CircleAvatar(
            radius: 16,
            backgroundColor: accent.withValues(alpha: 0.14),
            child: Icon(
              node.isPrimary ? Icons.storage_outlined : Icons.dns_outlined,
              size: 16,
              color: accent,
            ),
          ),
          title: Row(
            children: [
              Expanded(
                child: Text(
                  node.instanceName,
                  style: TextStyle(
                    fontSize: 12.5,
                    fontWeight: FontWeight.bold,
                    color: cs.onSurface,
                  ),
                  overflow: TextOverflow.ellipsis,
                ),
              ),
              const SizedBox(width: 6),
              _pill(
                node.isPrimary
                    ? appTr('govReplPrimaryBadge')
                    : appTr('govReplReplicaBadge'),
                accent,
                isDark,
              ),
            ],
          ),
          subtitle: Padding(
            padding: const EdgeInsets.only(top: 4),
            child: Column(
              crossAxisAlignment: CrossAxisAlignment.start,
              children: [
                if (node.host.isNotEmpty)
                  Text(
                    '${node.dbType} · ${node.host}:${node.port}',
                    style: TextStyle(
                      fontFamily: 'monospace',
                      fontSize: 11,
                      color: subtleText,
                    ),
                  ),
                const SizedBox(height: 4),
                Wrap(
                  spacing: 6,
                  runSpacing: 4,
                  children: [
                    if (node.isReplica) ...[
                      _pill(
                        'Lag ${node.lagSeconds.toStringAsFixed(1)}s / ${ReplicationTopologySummary.formatLagBytes(node.lagBytes)}',
                        _lagColor(node.lagSeconds),
                        isDark,
                        monospace: true,
                      ),
                      _pill(
                        node.hasEffectiveReadOnlyDrift
                            ? appTr('govReplReadOnlyDriftBadge')
                            : appTr('govReplReadOnlyOk'),
                        node.hasEffectiveReadOnlyDrift
                            ? PacerTheme.riskHigh
                            : PacerTheme.riskLow,
                        isDark,
                      ),
                    ],
                    if (node.gtidOrLsnGap.isNotEmpty)
                      _pill(
                        'Gap: ${node.gtidOrLsnGap}',
                        PacerTheme.accentCyan,
                        isDark,
                        monospace: true,
                      )
                    else if (node.gtidOrLsnPosition.isNotEmpty)
                      _pill(
                        node.gtidOrLsnPosition,
                        subtleText,
                        isDark,
                        monospace: true,
                      ),
                  ],
                ),
              ],
            ),
          ),
        ),
      ),
    );
  }

  Widget _pill(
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
