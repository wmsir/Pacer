import 'dart:async';
import 'package:flutter/material.dart';
import '../../l10n/app_localizations.dart';
import '../../models/governance_mobile_models.dart';
import '../../theme/pacer_theme.dart';

/// JIT 零常设特权临时授权值班控制卡：
/// - 展示待审与生效中的临时特权申请及实时 TTL 倒计时徽标；
/// - 支持一键批准 / 驳回，以及针对生效中授权的一键紧急「立即熔断吊销」；
/// - 内置会话 SQL 执行回放（Transcript）展开查看器，全部控件严格具备 Material 祖先。
class JitEphemeralAccessCard extends StatefulWidget {
  final List<JitEphemeralGrantItem> grants;
  final bool loading;
  final String? errorMessage;
  final Set<String> busyActionKeys;
  final Map<int, List<JitTranscriptEntry>> loadedTranscripts;
  final Set<int> loadingTranscriptIds;
  final VoidCallback onRefresh;
  final Future<void> Function(JitEphemeralGrantItem grant) onApprove;
  final Future<void> Function(JitEphemeralGrantItem grant) onReject;
  final Future<void> Function(JitEphemeralGrantItem grant) onRevokeNow;
  final Future<void> Function(JitEphemeralGrantItem grant) onLoadTranscript;
  final DateTime Function()? clock;
  final bool enableLiveTicker;

  const JitEphemeralAccessCard({
    super.key,
    required this.grants,
    this.loading = false,
    this.errorMessage,
    this.busyActionKeys = const {},
    this.loadedTranscripts = const {},
    this.loadingTranscriptIds = const {},
    required this.onRefresh,
    required this.onApprove,
    required this.onReject,
    required this.onRevokeNow,
    required this.onLoadTranscript,
    this.clock,
    this.enableLiveTicker = true,
  });

  @override
  State<JitEphemeralAccessCard> createState() => _JitEphemeralAccessCardState();
}

class _JitEphemeralAccessCardState extends State<JitEphemeralAccessCard> {
  final Set<int> _expandedTranscriptIds = {};
  Timer? _countdownTimer;

  DateTime _now() => widget.clock?.call() ?? DateTime.now();

  bool _hasActiveCountdown() {
    final now = _now();
    return widget.grants.any(
      (g) =>
          g.isActiveAt(now) &&
          g.expiresAt != null &&
          g.remainingDuration(now) > Duration.zero,
    );
  }

  void _syncTicker() {
    if (!widget.enableLiveTicker || !_hasActiveCountdown()) {
      _countdownTimer?.cancel();
      _countdownTimer = null;
      return;
    }
    _countdownTimer ??= Timer.periodic(const Duration(seconds: 1), (_) {
      if (!mounted) {
        _countdownTimer?.cancel();
        _countdownTimer = null;
        return;
      }
      if (!_hasActiveCountdown()) {
        _countdownTimer?.cancel();
        _countdownTimer = null;
      }
      setState(() {});
    });
  }

  @override
  void initState() {
    super.initState();
    _syncTicker();
  }

  @override
  void didUpdateWidget(covariant JitEphemeralAccessCard oldWidget) {
    super.didUpdateWidget(oldWidget);
    _syncTicker();
  }

  @override
  void dispose() {
    _countdownTimer?.cancel();
    _countdownTimer = null;
    super.dispose();
  }

  Color _statusColor(JitEphemeralGrantItem grant, DateTime now) {
    if (grant.isRevoked || grant.isRejected) return PacerTheme.riskHigh;
    if (grant.isPending) return PacerTheme.riskMedium;
    if (grant.isActiveAt(now)) {
      final rem = grant.remainingDuration(now);
      if (grant.expiresAt != null && rem.inSeconds < 60) {
        return PacerTheme.riskHigh;
      }
      if (grant.expiresAt != null && rem.inMinutes < 5) {
        return PacerTheme.riskMedium;
      }
      return PacerTheme.riskLow;
    }
    return const Color(0xFF64748B);
  }

  Future<void> _toggleTranscript(JitEphemeralGrantItem grant) async {
    final opening = !_expandedTranscriptIds.contains(grant.id);
    setState(() {
      if (opening) {
        _expandedTranscriptIds.add(grant.id);
      } else {
        _expandedTranscriptIds.remove(grant.id);
      }
    });
    if (opening) {
      await widget.onLoadTranscript(grant);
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
    final now = _now();

    final pendingCount = widget.grants.where((g) => g.isPending).length;
    final activeCount = widget.grants.where((g) => g.isActiveAt(now)).length;

    return Column(
      key: const Key('gov_jit_access_section'),
      crossAxisAlignment: CrossAxisAlignment.start,
      children: [
        Row(
          children: [
            const Icon(
              Icons.timer_outlined,
              size: 18,
              color: PacerTheme.accentCyan,
            ),
            const SizedBox(width: 6),
            Expanded(
              child: Text(
                '${appTr('govJitTitle')} ($pendingCount / $activeCount)',
                style: TextStyle(
                  fontSize: 13.5,
                  fontWeight: FontWeight.bold,
                  color: cs.onSurface,
                ),
                overflow: TextOverflow.ellipsis,
              ),
            ),
            IconButton(
              key: const Key('gov_jit_refresh_btn'),
              visualDensity: VisualDensity.compact,
              tooltip: appTr('refresh'),
              onPressed: widget.loading ? null : widget.onRefresh,
              icon: const Icon(Icons.refresh, size: 18),
            ),
          ],
        ),
        const SizedBox(height: 8),
        if (widget.loading)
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
        else if (widget.grants.isEmpty)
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
                  if (widget.errorMessage != null &&
                      widget.errorMessage!.isNotEmpty) ...[
                    Text(
                      widget.errorMessage!,
                      style: const TextStyle(
                        fontSize: 12,
                        color: PacerTheme.riskHigh,
                      ),
                    ),
                    const SizedBox(height: 6),
                  ],
                  Text(
                    appTr('govJitEmpty'),
                    style: TextStyle(fontSize: 12, color: subtleText),
                  ),
                ],
              ),
            ),
          )
        else ...[
          if (widget.errorMessage != null && widget.errorMessage!.isNotEmpty)
            Padding(
              padding: const EdgeInsets.only(bottom: 8),
              child: Text(
                widget.errorMessage!,
                style: const TextStyle(
                  fontSize: 12,
                  color: PacerTheme.riskHigh,
                ),
              ),
            ),
          ...widget.grants.map(
            (grant) => _buildGrantCard(
              context,
              grant: grant,
              now: now,
              isDark: isDark,
              borderColor: borderColor,
              subtleText: subtleText,
            ),
          ),
        ],
      ],
    );
  }

  Widget _buildGrantCard(
    BuildContext context, {
    required JitEphemeralGrantItem grant,
    required DateTime now,
    required bool isDark,
    required Color borderColor,
    required Color subtleText,
  }) {
    final cs = Theme.of(context).colorScheme;
    final active = grant.isActiveAt(now);
    final accent = _statusColor(grant, now);
    final busyAny = widget.busyActionKeys.any(
      (k) => k.startsWith('jit_${grant.id}_'),
    );
    final expanded = _expandedTranscriptIds.contains(grant.id);
    final transcriptEntries =
        widget.loadedTranscripts[grant.id] ?? grant.transcript;
    final loadingTranscript = widget.loadingTranscriptIds.contains(grant.id);

    final ttlText = active && grant.expiresAt != null
        ? appTr('govJitTtlRemaining', {'ttl': grant.formatCountdown(now)})
        : appTr('govJitDurationBadge', {'minutes': grant.durationMinutes});

    return Card(
      key: Key('gov_jit_grant_card_${grant.id}'),
      margin: const EdgeInsets.only(bottom: 10),
      elevation: 0,
      color: cs.surface,
      shape: RoundedRectangleBorder(
        borderRadius: BorderRadius.circular(14),
        side: BorderSide(
          color: active
              ? accent.withValues(alpha: 0.55)
              : borderColor,
        ),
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
                    active
                        ? Icons.bolt_outlined
                        : (grant.isPending
                            ? Icons.hourglass_top_outlined
                            : Icons.block_outlined),
                    size: 17,
                    color: accent,
                  ),
                ),
                title: Text(
                  '${grant.username}${grant.grantCode.isNotEmpty ? ' · ${grant.grantCode}' : ''}',
                  style: TextStyle(
                    fontSize: 13.5,
                    fontWeight: FontWeight.bold,
                    color: cs.onSurface,
                  ),
                  overflow: TextOverflow.ellipsis,
                ),
                subtitle: Text(
                  '${grant.targetDisplay} · ${grant.privilegeScope}'
                  '${grant.tableScope.isNotEmpty ? ' · ${grant.tableScope}' : ''}',
                  style: TextStyle(
                    fontFamily: 'monospace',
                    fontSize: 11,
                    color: subtleText,
                  ),
                  overflow: TextOverflow.ellipsis,
                ),
                trailing: Container(
                  key: Key('gov_jit_ttl_badge_${grant.id}'),
                  padding: const EdgeInsets.symmetric(
                    horizontal: 8,
                    vertical: 3,
                  ),
                  decoration: BoxDecoration(
                    color: accent.withValues(alpha: isDark ? 0.22 : 0.12),
                    borderRadius: BorderRadius.circular(8),
                    border: Border.all(color: accent.withValues(alpha: 0.4)),
                  ),
                  child: Text(
                    ttlText,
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
            if (grant.reason.trim().isNotEmpty) ...[
              const SizedBox(height: 4),
              Text(
                grant.reason.trim(),
                style: TextStyle(fontSize: 12, color: cs.onSurface),
              ),
            ],
            const SizedBox(height: 8),
            Wrap(
              spacing: 6,
              runSpacing: 6,
              children: [
                _buildPill(grant.normalizedStatus, accent, isDark),
                _buildPill(
                  grant.privilegeScope,
                  PacerTheme.primaryBlue,
                  isDark,
                ),
                if (grant.approvedBy != null &&
                    grant.approvedBy!.trim().isNotEmpty)
                  _buildPill(
                    '审批人: ${grant.approvedBy}',
                    subtleText,
                    isDark,
                  ),
                if (grant.revokeReason != null &&
                    grant.revokeReason!.trim().isNotEmpty)
                  _buildPill(
                    '吊销: ${grant.revokeReason}',
                    PacerTheme.riskHigh,
                    isDark,
                  ),
              ],
            ),
            const SizedBox(height: 10),
            Wrap(
              spacing: 8,
              runSpacing: 8,
              children: [
                if (grant.isPending) ...[
                  ElevatedButton.icon(
                    key: Key('gov_jit_approve_${grant.id}'),
                    style: ElevatedButton.styleFrom(
                      backgroundColor: PacerTheme.riskLow,
                      foregroundColor: Colors.white,
                      visualDensity: VisualDensity.compact,
                    ),
                    onPressed: busyAny ? null : () => widget.onApprove(grant),
                    icon: const Icon(Icons.check_circle_outline, size: 15),
                    label: Text(
                      appTr('govJitApproveAction'),
                      style: const TextStyle(fontSize: 11.5),
                    ),
                  ),
                  OutlinedButton.icon(
                    key: Key('gov_jit_reject_${grant.id}'),
                    style: OutlinedButton.styleFrom(
                      foregroundColor: PacerTheme.riskHigh,
                      side: const BorderSide(color: PacerTheme.riskHigh),
                      visualDensity: VisualDensity.compact,
                    ),
                    onPressed: busyAny ? null : () => widget.onReject(grant),
                    icon: const Icon(Icons.cancel_outlined, size: 15),
                    label: Text(
                      appTr('govJitRejectAction'),
                      style: const TextStyle(fontSize: 11.5),
                    ),
                  ),
                ],
                if (active)
                  ElevatedButton.icon(
                    key: Key('gov_jit_revoke_${grant.id}'),
                    style: ElevatedButton.styleFrom(
                      backgroundColor: PacerTheme.riskHigh,
                      foregroundColor: Colors.white,
                      visualDensity: VisualDensity.compact,
                    ),
                    onPressed: busyAny ? null : () => widget.onRevokeNow(grant),
                    icon: const Icon(Icons.flash_off_outlined, size: 15),
                    label: Text(
                      appTr('govJitInstantRevokeAction'),
                      style: const TextStyle(
                        fontSize: 11.5,
                        fontWeight: FontWeight.bold,
                      ),
                    ),
                  ),
                OutlinedButton.icon(
                  key: Key('gov_jit_transcript_btn_${grant.id}'),
                  style: OutlinedButton.styleFrom(
                    visualDensity: VisualDensity.compact,
                  ),
                  onPressed: () => _toggleTranscript(grant),
                  icon: Icon(
                    expanded
                        ? Icons.expand_less
                        : Icons.play_circle_outline,
                    size: 15,
                  ),
                  label: Text(
                    appTr('govJitTranscriptAction'),
                    style: const TextStyle(fontSize: 11.5),
                  ),
                ),
              ],
            ),
            if (expanded) ...[
              const SizedBox(height: 10),
              Container(
                key: Key('gov_jit_transcript_panel_${grant.id}'),
                width: double.infinity,
                padding: const EdgeInsets.all(10),
                decoration: BoxDecoration(
                  color: const Color(0xFF0F172A),
                  borderRadius: BorderRadius.circular(10),
                  border: Border.all(color: const Color(0xFF334155)),
                ),
                child: loadingTranscript
                    ? const Padding(
                        padding: EdgeInsets.symmetric(vertical: 12),
                        child: Center(
                          child: SizedBox(
                            width: 18,
                            height: 18,
                            child: CircularProgressIndicator(
                              strokeWidth: 2,
                              color: Color(0xFF38BDF8),
                            ),
                          ),
                        ),
                      )
                    : transcriptEntries.isEmpty
                        ? Text(
                            appTr('govJitTranscriptEmpty'),
                            style: const TextStyle(
                              fontSize: 11.5,
                              color: Color(0xFF94A3B8),
                            ),
                          )
                        : Column(
                            crossAxisAlignment: CrossAxisAlignment.start,
                            children: transcriptEntries.map((entry) {
                              final entryColor = entry.isFailed
                                  ? PacerTheme.riskHigh
                                  : PacerTheme.riskLow;
                              return Padding(
                                padding: const EdgeInsets.only(bottom: 8),
                                child: Column(
                                  crossAxisAlignment: CrossAxisAlignment.start,
                                  children: [
                                    Row(
                                      children: [
                                        Container(
                                          padding: const EdgeInsets.symmetric(
                                            horizontal: 5,
                                            vertical: 1.5,
                                          ),
                                          decoration: BoxDecoration(
                                            color: entryColor
                                                .withValues(alpha: 0.2),
                                            borderRadius:
                                                BorderRadius.circular(4),
                                          ),
                                          child: Text(
                                            entry.status,
                                            style: TextStyle(
                                              fontFamily: 'monospace',
                                              fontSize: 10,
                                              fontWeight: FontWeight.bold,
                                              color: entryColor,
                                            ),
                                          ),
                                        ),
                                        const SizedBox(width: 6),
                                        Text(
                                          '${entry.durationMs}ms',
                                          style: const TextStyle(
                                            fontFamily: 'monospace',
                                            fontSize: 10.5,
                                            color: Color(0xFF38BDF8),
                                          ),
                                        ),
                                        const Spacer(),
                                        if (entry.executedAt.isNotEmpty)
                                          Text(
                                            entry.executedAt,
                                            style: const TextStyle(
                                              fontFamily: 'monospace',
                                              fontSize: 10,
                                              color: Color(0xFF94A3B8),
                                            ),
                                          ),
                                      ],
                                    ),
                                    const SizedBox(height: 3),
                                    Text(
                                      entry.sql,
                                      style: const TextStyle(
                                        fontFamily: 'monospace',
                                        fontSize: 11.5,
                                        color: Color(0xFFE2E8F0),
                                        height: 1.35,
                                      ),
                                    ),
                                  ],
                                ),
                              );
                            }).toList(),
                          ),
              ),
            ],
          ],
        ),
      ),
    );
  }

  Widget _buildPill(String text, Color color, bool isDark) {
    return Container(
      padding: const EdgeInsets.symmetric(horizontal: 7, vertical: 2.5),
      decoration: BoxDecoration(
        color: color.withValues(alpha: isDark ? 0.2 : 0.11),
        borderRadius: BorderRadius.circular(6),
      ),
      child: Text(
        text,
        style: TextStyle(
          fontSize: 10.5,
          fontWeight: FontWeight.w600,
          color: color,
        ),
      ),
    );
  }
}
