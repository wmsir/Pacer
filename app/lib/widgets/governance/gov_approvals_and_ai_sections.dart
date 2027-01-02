import 'package:flutter/material.dart';
import '../../l10n/app_localizations.dart';
import '../../models/governance_mobile_models.dart';
import '../../theme/pacer_theme.dart';
import 'compliance_param_push_cards.dart';
import 'ops_lineage_cards.dart';

/// Tab 1 授权与导出审批汇总与过滤列表区（从 GovernanceGuardScreen 拆分以保持主屏精简）
class GovApprovalsSummaryAndList extends StatelessWidget {
  final List<QueryAccessApprovalItem> queryAccessItems;
  final List<DataExportApprovalItem> dataExportItems;
  final bool loading;
  final String? errorMessage;
  final String filter;
  final Set<String> submittingKeys;
  final VoidCallback onRetry;
  final ValueChanged<String> onFilterChanged;
  final Future<void> Function(QueryAccessApprovalItem item, {required bool approve})
      onQueryAccessAction;
  final Future<void> Function(DataExportApprovalItem item, {required bool approve})
      onDataExportAction;

  const GovApprovalsSummaryAndList({
    super.key,
    required this.queryAccessItems,
    required this.dataExportItems,
    required this.loading,
    required this.errorMessage,
    required this.filter,
    required this.submittingKeys,
    required this.onRetry,
    required this.onFilterChanged,
    required this.onQueryAccessAction,
    required this.onDataExportAction,
  });

  @override
  Widget build(BuildContext context) {
    final isDark = Theme.of(context).brightness == Brightness.dark;
    final borderColor =
        isDark ? const Color(0xFF334155) : const Color(0xFFE2E8F0);
    final subtleText =
        isDark ? const Color(0xFF94A3B8) : const Color(0xFF64748B);

    final pendingQa = queryAccessItems.where((x) => x.isPending).length;
    final pendingDe = dataExportItems.where((x) => x.isPending).length;
    final showQa = filter != 'DATA_EXPORT';
    final showDe = filter != 'QUERY_ACCESS';
    final onlyPending = filter == 'PENDING';

    final visibleQa = showQa
        ? queryAccessItems.where((x) => !onlyPending || x.isPending).toList()
        : const <QueryAccessApprovalItem>[];
    final visibleDe = showDe
        ? dataExportItems.where((x) => !onlyPending || x.isPending).toList()
        : const <DataExportApprovalItem>[];

    return Column(
      crossAxisAlignment: CrossAxisAlignment.start,
      children: [
        Row(
          children: [
            GovUiHelpers.metricPill(
              '待审查询授权',
              '$pendingQa',
              PacerTheme.primaryBlue,
              isDark,
            ),
            const SizedBox(width: 8),
            GovUiHelpers.metricPill(
              '待审数据导出',
              '$pendingDe',
              PacerTheme.riskMedium,
              isDark,
            ),
            const SizedBox(width: 8),
            GovUiHelpers.metricPill(
              '总待办审批',
              '${pendingQa + pendingDe}',
              (pendingQa + pendingDe) > 0
                  ? PacerTheme.riskHigh
                  : PacerTheme.riskLow,
              isDark,
            ),
          ],
        ),
        const SizedBox(height: 12),
        SingleChildScrollView(
          scrollDirection: Axis.horizontal,
          child: Row(
            children: [
              ChoiceChip(
                label: Text('仅待审批 (${pendingQa + pendingDe})'),
                selected: filter == 'PENDING',
                onSelected: (_) => onFilterChanged('PENDING'),
              ),
              const SizedBox(width: 8),
              ChoiceChip(
                label: Text(
                  '全部 (${queryAccessItems.length + dataExportItems.length})',
                ),
                selected: filter == 'ALL',
                onSelected: (_) => onFilterChanged('ALL'),
              ),
              const SizedBox(width: 8),
              ChoiceChip(
                label: Text('查询授权 (${queryAccessItems.length})'),
                selected: filter == 'QUERY_ACCESS',
                onSelected: (_) => onFilterChanged('QUERY_ACCESS'),
              ),
              const SizedBox(width: 8),
              ChoiceChip(
                label: Text('导出工单 (${dataExportItems.length})'),
                selected: filter == 'DATA_EXPORT',
                onSelected: (_) => onFilterChanged('DATA_EXPORT'),
              ),
            ],
          ),
        ),
        const SizedBox(height: 14),
        if (loading)
          const Padding(
            padding: EdgeInsets.symmetric(vertical: 48),
            child: Center(child: CircularProgressIndicator()),
          )
        else if (errorMessage != null)
          GovUiHelpers.errorBox(errorMessage!, onRetry: onRetry, isDark: isDark)
        else if (visibleQa.isEmpty && visibleDe.isEmpty)
          GovUiHelpers.emptyBox(
            context,
            icon: Icons.verified_outlined,
            title: '当前无匹配的查询授权或导出审批单',
            subtitle: '下拉刷新可实时同步最新待审批任务',
            borderColor: borderColor,
            subtleText: subtleText,
          )
        else ...[
          if (visibleQa.isNotEmpty) ...[
            GovUiHelpers.sectionHeader(
              context,
              icon: Icons.vpn_key_outlined,
              title: appTr('govQueryAccessSection'),
              count: visibleQa.length,
              color: PacerTheme.primaryBlue,
            ),
            const SizedBox(height: 8),
            ...visibleQa.map(
              (item) => GovQueryAccessApprovalCard(
                item: item,
                busy: submittingKeys.contains('qa_${item.id}'),
                onApprove: () => onQueryAccessAction(item, approve: true),
                onReject: () => onQueryAccessAction(item, approve: false),
              ),
            ),
            const SizedBox(height: 8),
          ],
          if (visibleDe.isNotEmpty) ...[
            GovUiHelpers.sectionHeader(
              context,
              icon: Icons.file_download_outlined,
              title: appTr('govDataExportSection'),
              count: visibleDe.length,
              color: PacerTheme.riskMedium,
            ),
            const SizedBox(height: 8),
            ...visibleDe.map(
              (item) => GovDataExportApprovalCard(
                item: item,
                busy: submittingKeys.contains('de_${item.id}'),
                onApprove: () => onDataExportAction(item, approve: true),
                onReject: () => onDataExportAction(item, approve: false),
              ),
            ),
          ],
        ],
      ],
    );
  }
}

/// Tab 4 AI 排障根因诊断输入与结果区
class GovAiRcaInputAndResultSection extends StatelessWidget {
  final Widget instanceDropdown;
  final TextEditingController inputController;
  final int? selectedInstanceId;
  final bool running;
  final String? errorMessage;
  final AiRcaSummary? summary;
  final VoidCallback onRun;
  final Future<void> Function(String text, String toast) onCopyText;

  const GovAiRcaInputAndResultSection({
    super.key,
    required this.instanceDropdown,
    required this.inputController,
    required this.selectedInstanceId,
    required this.running,
    required this.errorMessage,
    required this.summary,
    required this.onRun,
    required this.onCopyText,
  });

  @override
  Widget build(BuildContext context) {
    final cs = Theme.of(context).colorScheme;
    final isDark = Theme.of(context).brightness == Brightness.dark;
    final borderColor =
        isDark ? const Color(0xFF334155) : const Color(0xFFE2E8F0);

    return Column(
      crossAxisAlignment: CrossAxisAlignment.start,
      children: [
        GovUiHelpers.sectionHeader(
          context,
          icon: Icons.psychology_alt_outlined,
          title: appTr('govAiRcaSectionTitle'),
          count: summary == null ? 0 : summary!.rootCauses.length,
          color: PacerTheme.primaryBlue,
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
                instanceDropdown,
                const SizedBox(height: 10),
                TextField(
                  key: const Key('gov_ai_rca_input'),
                  controller: inputController,
                  maxLines: 3,
                  style: TextStyle(fontSize: 12.5, color: cs.onSurface),
                  decoration: InputDecoration(
                    labelText: appTr('govAiRcaSectionTitle'),
                    hintText: appTr('govAiRcaInputHint'),
                    hintStyle: const TextStyle(fontSize: 12),
                    border: const OutlineInputBorder(),
                  ),
                ),
                const SizedBox(height: 10),
                SizedBox(
                  width: double.infinity,
                  child: ElevatedButton.icon(
                    key: const Key('gov_ai_rca_run_btn'),
                    onPressed: (selectedInstanceId == null || running)
                        ? null
                        : onRun,
                    icon: running
                        ? const SizedBox(
                            width: 15,
                            height: 15,
                            child: CircularProgressIndicator(
                              strokeWidth: 2,
                              color: Colors.white,
                            ),
                          )
                        : const Icon(Icons.auto_awesome, size: 18),
                    label: Text(
                      running
                          ? '正在采集只读取证链路并生成根因摘要...'
                          : appTr('govAiRcaRun'),
                    ),
                  ),
                ),
                if (errorMessage != null) ...[
                  const SizedBox(height: 10),
                  Text(
                    errorMessage!,
                    style: const TextStyle(
                      fontSize: 12,
                      color: PacerTheme.riskHigh,
                    ),
                  ),
                ],
              ],
            ),
          ),
        ),
        if (summary != null) ...[
          const SizedBox(height: 12),
          GovAiRcaSummaryCard(rca: summary!, onCopyText: onCopyText),
        ],
      ],
    );
  }
}

/// Tab 3 结构漂移与健康巡检列表区块
class GovDriftAndInspectionSection extends StatelessWidget {
  final List<MobileDriftAlertItem> driftRecords;
  final List<MobileInspectionReportItem> inspectionReports;
  final bool loading;
  final String? errorMessage;
  final bool onlyUnauthorizedDrift;
  final VoidCallback onRetry;
  final ValueChanged<bool> onToggleUnauthorized;
  final Future<void> Function(String text, String toast) onCopyText;

  const GovDriftAndInspectionSection({
    super.key,
    required this.driftRecords,
    required this.inspectionReports,
    required this.loading,
    required this.errorMessage,
    required this.onlyUnauthorizedDrift,
    required this.onRetry,
    required this.onToggleUnauthorized,
    required this.onCopyText,
  });

  @override
  Widget build(BuildContext context) {
    final isDark = Theme.of(context).brightness == Brightness.dark;
    final borderColor =
        isDark ? const Color(0xFF334155) : const Color(0xFFE2E8F0);
    final subtleText =
        isDark ? const Color(0xFF94A3B8) : const Color(0xFF64748B);
    final visibleDrifts = onlyUnauthorizedDrift
        ? driftRecords.where((d) => d.isOutOfBandUnauthorized).toList()
        : driftRecords;

    if (loading) {
      return const Padding(
        padding: EdgeInsets.symmetric(vertical: 48),
        child: Center(child: CircularProgressIndicator()),
      );
    }
    if (errorMessage != null) {
      return GovUiHelpers.errorBox(
        errorMessage!,
        onRetry: onRetry,
        isDark: isDark,
      );
    }

    return Column(
      crossAxisAlignment: CrossAxisAlignment.start,
      children: [
        Row(
          children: [
            Expanded(
              child: GovUiHelpers.sectionHeader(
                context,
                icon: Icons.warning_amber_rounded,
                title: appTr('govDriftAlerts'),
                count: visibleDrifts.length,
                color: PacerTheme.riskHigh,
              ),
            ),
            ChoiceChip(
              key: const Key('gov_drift_filter_unauthorized'),
              label: const Text('仅看计划外高危', style: TextStyle(fontSize: 11.5)),
              visualDensity: VisualDensity.compact,
              selected: onlyUnauthorizedDrift,
              onSelected: onToggleUnauthorized,
            ),
          ],
        ),
        const SizedBox(height: 8),
        if (visibleDrifts.isEmpty)
          GovUiHelpers.emptyBox(
            context,
            icon: Icons.verified_user_outlined,
            title: onlyUnauthorizedDrift ? '当前无计划外未授权结构漂移告警' : '暂无结构漂移巡检记录',
            subtitle: '持续监听纳管库表结构基线变化',
            borderColor: borderColor,
            subtleText: subtleText,
          )
        else
          ...visibleDrifts.map(
            (item) => GovDriftAlertCard(item: item, onCopyText: onCopyText),
          ),
        const SizedBox(height: 16),
        GovUiHelpers.sectionHeader(
          context,
          icon: Icons.monitor_heart_outlined,
          title: appTr('govInspectionReports'),
          count: inspectionReports.length,
          color: PacerTheme.primaryBlue,
        ),
        const SizedBox(height: 8),
        if (inspectionReports.isEmpty)
          GovUiHelpers.emptyBox(
            context,
            icon: Icons.assessment_outlined,
            title: '暂无实例健康巡检报告',
            subtitle: '选择上方纳管实例并点击「触发实时巡检」生成健康评分',
            borderColor: borderColor,
            subtleText: subtleText,
          )
        else
          ...inspectionReports.map(
            (report) => GovInspectionReportCard(report: report),
          ),
      ],
    );
  }
}

/// Tab 4 CDC 延迟告警与运营零 SQL 快捷卡片区块
class GovCdcAndOpsCardsSection extends StatelessWidget {
  final List<MobileCdcPipelineItem> cdcPipelines;
  final List<MobileOpsActionCard> opsActionCards;
  final bool loading;
  final String? errorMessage;
  final bool onlyCdcAlerts;
  final OpsActionExecutionResult? lastOpsCardResult;
  final String? lastOpsCardTitle;
  final VoidCallback onRetry;
  final ValueChanged<bool> onToggleCdcAlerts;
  final Future<void> Function(MobileOpsActionCard card) onRunCard;

  const GovCdcAndOpsCardsSection({
    super.key,
    required this.cdcPipelines,
    required this.opsActionCards,
    required this.loading,
    required this.errorMessage,
    required this.onlyCdcAlerts,
    required this.lastOpsCardResult,
    required this.lastOpsCardTitle,
    required this.onRetry,
    required this.onToggleCdcAlerts,
    required this.onRunCard,
  });

  @override
  Widget build(BuildContext context) {
    final isDark = Theme.of(context).brightness == Brightness.dark;
    final borderColor =
        isDark ? const Color(0xFF334155) : const Color(0xFFE2E8F0);
    final subtleText =
        isDark ? const Color(0xFF94A3B8) : const Color(0xFF64748B);
    final alertCount = cdcPipelines.where((p) => p.hasAlert).length;
    final visiblePipelines = onlyCdcAlerts
        ? cdcPipelines.where((p) => p.hasAlert).toList()
        : cdcPipelines;

    return Column(
      crossAxisAlignment: CrossAxisAlignment.start,
      children: [
        Row(
          children: [
            GovUiHelpers.metricPill(
              'CDC 延迟告警',
              '$alertCount',
              alertCount > 0 ? PacerTheme.riskHigh : PacerTheme.riskLow,
              isDark,
            ),
            const SizedBox(width: 8),
            GovUiHelpers.metricPill(
              '同步链路数',
              '${cdcPipelines.length}',
              PacerTheme.primaryBlue,
              isDark,
            ),
            const SizedBox(width: 8),
            GovUiHelpers.metricPill(
              '零 SQL 卡片',
              '${opsActionCards.length}',
              PacerTheme.accentCyan,
              isDark,
            ),
          ],
        ),
        const SizedBox(height: 14),
        if (loading)
          const Padding(
            padding: EdgeInsets.symmetric(vertical: 32),
            child: Center(child: CircularProgressIndicator()),
          )
        else if (errorMessage != null)
          Padding(
            padding: const EdgeInsets.only(bottom: 14),
            child: GovUiHelpers.errorBox(
              errorMessage!,
              onRetry: onRetry,
              isDark: isDark,
            ),
          )
        else ...[
          Row(
            children: [
              Expanded(
                child: GovUiHelpers.sectionHeader(
                  context,
                  icon: Icons.sync_problem_outlined,
                  title: appTr('govCdcSectionTitle'),
                  count: visiblePipelines.length,
                  color: alertCount > 0
                      ? PacerTheme.riskHigh
                      : PacerTheme.primaryBlue,
                ),
              ),
              ChoiceChip(
                key: const Key('gov_cdc_filter_alerts'),
                label: Text(
                  appTr('govCdcOnlyAlerts'),
                  style: const TextStyle(fontSize: 11.5),
                ),
                visualDensity: VisualDensity.compact,
                selected: onlyCdcAlerts,
                onSelected: onToggleCdcAlerts,
              ),
            ],
          ),
          const SizedBox(height: 8),
          if (visiblePipelines.isEmpty)
            GovUiHelpers.emptyBox(
              context,
              icon: Icons.sync_alt_outlined,
              title: appTr('govCdcEmpty'),
              subtitle: '下拉刷新同步实时 CDC 链路位点与延迟指标',
              borderColor: borderColor,
              subtleText: subtleText,
            )
          else
            ...visiblePipelines.map((pipe) => GovCdcPipelineCard(pipe: pipe)),
          const SizedBox(height: 16),
          GovUiHelpers.sectionHeader(
            context,
            icon: Icons.bolt_outlined,
            title: appTr('govOpsCardsSectionTitle'),
            count: opsActionCards.length,
            color: PacerTheme.accentCyan,
          ),
          const SizedBox(height: 8),
          if (opsActionCards.isEmpty)
            GovUiHelpers.emptyBox(
              context,
              icon: Icons.view_carousel_outlined,
              title: appTr('govOpsCardsEmpty'),
              subtitle: '管理员配置参数化运营卡片后，可在此零 SQL 一键填参执行',
              borderColor: borderColor,
              subtleText: subtleText,
            )
          else
            ...opsActionCards.map(
              (card) => GovOpsActionCardTile(
                card: card,
                onRun: () => onRunCard(card),
              ),
            ),
          if (lastOpsCardResult != null) ...[
            const SizedBox(height: 8),
            GovOpsCardResultPanel(
              title: lastOpsCardTitle ?? '快捷卡片结果',
              result: lastOpsCardResult!,
            ),
          ],
          const SizedBox(height: 16),
        ],
      ],
    );
  }
}
