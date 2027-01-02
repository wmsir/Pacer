import 'package:flutter/material.dart';
import '../../l10n/app_localizations.dart';
import '../../models/governance_mobile_models.dart';
import '../../theme/pacer_theme.dart';
import 'compliance_param_push_cards.dart';

/// CDC 流式同步链路延迟告警卡
class GovCdcPipelineCard extends StatelessWidget {
  final MobileCdcPipelineItem pipe;

  const GovCdcPipelineCard({super.key, required this.pipe});

  @override
  Widget build(BuildContext context) {
    final theme = Theme.of(context);
    final cs = theme.colorScheme;
    final isDark = theme.brightness == Brightness.dark;
    final borderColor =
        isDark ? const Color(0xFF334155) : const Color(0xFFE2E8F0);
    final subtleText =
        isDark ? const Color(0xFF94A3B8) : const Color(0xFF64748B);
    final lagColor = pipe.hasAlert
        ? PacerTheme.riskHigh
        : (pipe.isWarningLag ? PacerTheme.riskMedium : PacerTheme.riskLow);

    return Card(
      key: Key('gov_cdc_card_${pipe.id}'),
      margin: const EdgeInsets.only(bottom: 10),
      elevation: 0,
      shape: RoundedRectangleBorder(
        borderRadius: BorderRadius.circular(14),
        side: BorderSide(
          color: pipe.hasAlert
              ? PacerTheme.riskHigh.withValues(alpha: 0.7)
              : borderColor,
          width: pipe.hasAlert ? 1.5 : 1,
        ),
      ),
      child: Padding(
        padding: const EdgeInsets.all(14),
        child: Column(
          crossAxisAlignment: CrossAxisAlignment.start,
          children: [
            Row(
              children: [
                Expanded(
                  child: Text(
                    pipe.pipelineName,
                    style: TextStyle(
                      fontSize: 14,
                      fontWeight: FontWeight.bold,
                      color: cs.onSurface,
                    ),
                    overflow: TextOverflow.ellipsis,
                  ),
                ),
                const SizedBox(width: 8),
                GovUiHelpers.tagChip(pipe.formattedLag, lagColor, monospace: true),
              ],
            ),
            const SizedBox(height: 6),
            Text(
              '${pipe.sourceInstanceName}/${pipe.sourceDbName}  →  ${pipe.targetInstanceName}/${pipe.targetDbName}',
              style: TextStyle(fontSize: 12, color: subtleText),
              overflow: TextOverflow.ellipsis,
            ),
            const SizedBox(height: 8),
            Wrap(
              spacing: 6,
              runSpacing: 6,
              children: [
                GovUiHelpers.tagChip(pipe.statusLabel, lagColor),
                GovUiHelpers.tagChip(
                  '已同步 ${pipe.rowsSynced} 行',
                  PacerTheme.primaryBlue,
                ),
                GovUiHelpers.tagChip(
                  '校验 ${pipe.checksumStatus}',
                  pipe.isChecksumMismatch
                      ? PacerTheme.riskHigh
                      : PacerTheme.accentCyan,
                ),
                if (pipe.checkpointPos.isNotEmpty)
                  GovUiHelpers.tagChip(
                    pipe.checkpointPos,
                    subtleText,
                    monospace: true,
                  ),
              ],
            ),
            if (pipe.lastError != null && pipe.lastError!.trim().isNotEmpty) ...[
              const SizedBox(height: 8),
              Container(
                width: double.infinity,
                padding: const EdgeInsets.all(8),
                decoration: BoxDecoration(
                  color: PacerTheme.riskHigh
                      .withValues(alpha: isDark ? 0.2 : 0.08),
                  borderRadius: BorderRadius.circular(8),
                ),
                child: Text(
                  pipe.lastError!.trim(),
                  style: const TextStyle(
                    fontSize: 11.5,
                    color: PacerTheme.riskHigh,
                  ),
                ),
              ),
            ],
          ],
        ),
      ),
    );
  }
}

/// 运营零 SQL 快捷操作卡片条目
class GovOpsActionCardTile extends StatelessWidget {
  final MobileOpsActionCard card;
  final VoidCallback onRun;

  const GovOpsActionCardTile({
    super.key,
    required this.card,
    required this.onRun,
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
    final kindColor =
        card.isApprovedPatch ? PacerTheme.riskMedium : PacerTheme.accentCyan;

    return Card(
      key: Key('gov_ops_card_${card.id}'),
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
                Expanded(
                  child: Text(
                    card.title,
                    style: TextStyle(
                      fontSize: 14,
                      fontWeight: FontWeight.bold,
                      color: cs.onSurface,
                    ),
                  ),
                ),
                GovUiHelpers.tagChip(card.actionKindLabel, kindColor),
              ],
            ),
            const SizedBox(height: 4),
            Wrap(
              spacing: 6,
              runSpacing: 4,
              children: [
                GovUiHelpers.tagChip(
                  card.cardCode,
                  PacerTheme.primaryBlue,
                  monospace: true,
                ),
                GovUiHelpers.tagChip(card.dbName, subtleText, monospace: true),
                GovUiHelpers.tagChip('${card.formFields.length} 个参数', subtleText),
                GovUiHelpers.tagChip('已执行 ${card.runCount} 次', PacerTheme.riskLow),
              ],
            ),
            if (card.description.trim().isNotEmpty) ...[
              const SizedBox(height: 6),
              Text(
                card.description.trim(),
                style: TextStyle(fontSize: 12, color: subtleText, height: 1.35),
              ),
            ],
            const SizedBox(height: 10),
            Align(
              alignment: Alignment.centerRight,
              child: ElevatedButton.icon(
                key: Key('gov_ops_card_run_${card.id}'),
                style: ElevatedButton.styleFrom(
                  padding:
                      const EdgeInsets.symmetric(horizontal: 14, vertical: 8),
                ),
                onPressed: onRun,
                icon: const Icon(Icons.play_arrow_rounded, size: 17),
                label: Text(
                  appTr('govOpsCardsRun'),
                  style: const TextStyle(fontSize: 12),
                ),
              ),
            ),
          ],
        ),
      ),
    );
  }
}

/// 运营零 SQL 快捷操作卡片执行结果面板
class GovOpsCardResultPanel extends StatelessWidget {
  final String title;
  final OpsActionExecutionResult result;

  const GovOpsCardResultPanel({
    super.key,
    required this.title,
    required this.result,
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

    return Card(
      key: const Key('gov_ops_card_result_panel'),
      elevation: 0,
      shape: RoundedRectangleBorder(
        borderRadius: BorderRadius.circular(14),
        side: BorderSide(color: PacerTheme.riskLow.withValues(alpha: 0.55)),
      ),
      child: Padding(
        padding: const EdgeInsets.all(14),
        child: Column(
          crossAxisAlignment: CrossAxisAlignment.start,
          children: [
            Row(
              children: [
                const Icon(
                  Icons.check_circle_outline,
                  size: 18,
                  color: PacerTheme.riskLow,
                ),
                const SizedBox(width: 6),
                Expanded(
                  child: Text(
                    '执行结果 · $title',
                    style: TextStyle(
                      fontSize: 13.5,
                      fontWeight: FontWeight.bold,
                      color: cs.onSurface,
                    ),
                  ),
                ),
                if (result.durationMs > 0)
                  Text(
                    '${result.durationMs} ms',
                    style: TextStyle(fontSize: 11, color: subtleText),
                  ),
              ],
            ),
            if (result.createdApprovalTicket) ...[
              const SizedBox(height: 8),
              GovUiHelpers.tagChip(
                '审批工单：${result.ticketNo ?? '#${result.ticketId}'}',
                PacerTheme.primaryBlue,
                monospace: true,
              ),
            ],
            if (result.message.isNotEmpty) ...[
              const SizedBox(height: 6),
              Text(
                result.message,
                style: TextStyle(fontSize: 12, color: cs.onSurface),
              ),
            ],
            if (result.rows.isNotEmpty) ...[
              const SizedBox(height: 8),
              ...result.rows.take(5).map((row) {
                return Container(
                  width: double.infinity,
                  margin: const EdgeInsets.only(bottom: 6),
                  padding: const EdgeInsets.all(8),
                  decoration: BoxDecoration(
                    color: isDark
                        ? const Color(0xFF0F172A)
                        : const Color(0xFFF8FAFC),
                    borderRadius: BorderRadius.circular(8),
                    border: Border.all(color: borderColor),
                  ),
                  child: Column(
                    crossAxisAlignment: CrossAxisAlignment.start,
                    children: row.entries
                        .map(
                          (e) => Text(
                            '${e.key}: ${e.value ?? 'NULL'}',
                            style: TextStyle(
                              fontFamily: 'monospace',
                              fontSize: 11.5,
                              color: cs.onSurface,
                            ),
                          ),
                        )
                        .toList(),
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

/// 运营零 SQL 快捷操作卡片参数填写弹窗
class GovOpsActionCardRunDialog extends StatefulWidget {
  final MobileOpsActionCard card;

  const GovOpsActionCardRunDialog({super.key, required this.card});

  @override
  State<GovOpsActionCardRunDialog> createState() =>
      _GovOpsActionCardRunDialogState();
}

class _GovOpsActionCardRunDialogState extends State<GovOpsActionCardRunDialog> {
  final Map<String, TextEditingController> _controllers = {};
  final Map<String, String> _enumValues = {};
  String? _validationError;

  @override
  void initState() {
    super.initState();
    for (final field in widget.card.formFields) {
      if (field.isEnum) {
        _enumValues[field.name] = field.defaultValue.isNotEmpty &&
                field.options.contains(field.defaultValue)
            ? field.defaultValue
            : field.options.first;
      } else {
        _controllers[field.name] =
            TextEditingController(text: field.defaultValue);
      }
    }
  }

  @override
  void dispose() {
    for (final ctrl in _controllers.values) {
      ctrl.dispose();
    }
    super.dispose();
  }

  void _submit() {
    final params = <String, dynamic>{};
    for (final field in widget.card.formFields) {
      if (field.isEnum) {
        params[field.name] = _enumValues[field.name] ?? '';
        continue;
      }
      final raw = (_controllers[field.name]?.text ?? '').trim();
      if (field.required && raw.isEmpty) {
        setState(() => _validationError = '请填写必填参数：${field.label}');
        return;
      }
      if (raw.isNotEmpty && field.isNumber) {
        final numVal = num.tryParse(raw);
        if (numVal == null) {
          setState(() => _validationError = '参数 ${field.label} 必须为有效数字');
          return;
        }
        params[field.name] = numVal;
      } else {
        params[field.name] = raw;
      }
    }
    Navigator.of(context).pop(params);
  }

  @override
  Widget build(BuildContext context) {
    return AlertDialog(
      shape: RoundedRectangleBorder(borderRadius: BorderRadius.circular(16)),
      title: Text(
        widget.card.title,
        style: const TextStyle(fontSize: 15.5, fontWeight: FontWeight.bold),
      ),
      content: SizedBox(
        width: 360,
        child: SingleChildScrollView(
          child: Column(
            mainAxisSize: MainAxisSize.min,
            crossAxisAlignment: CrossAxisAlignment.start,
            children: [
              if (widget.card.description.isNotEmpty) ...[
                Text(
                  widget.card.description,
                  style:
                      const TextStyle(fontSize: 12, color: Color(0xFF64748B)),
                ),
                const SizedBox(height: 12),
              ],
              ...widget.card.formFields.map((field) {
                if (field.isEnum) {
                  return Padding(
                    padding: const EdgeInsets.only(bottom: 10),
                    child: DropdownButtonFormField<String>(
                      key: Key('gov_ops_param_${field.name}'),
                      value: _enumValues[field.name],
                      decoration: InputDecoration(
                        labelText: field.label,
                        isDense: true,
                      ),
                      items: field.options
                          .map(
                            (opt) => DropdownMenuItem(
                              value: opt,
                              child: Text(opt),
                            ),
                          )
                          .toList(),
                      onChanged: (v) {
                        if (v != null) {
                          setState(() => _enumValues[field.name] = v);
                        }
                      },
                    ),
                  );
                }
                return Padding(
                  padding: const EdgeInsets.only(bottom: 10),
                  child: TextField(
                    key: Key('gov_ops_param_${field.name}'),
                    controller: _controllers[field.name],
                    keyboardType: field.isNumber
                        ? TextInputType.number
                        : TextInputType.text,
                    decoration: InputDecoration(
                      labelText:
                          field.required ? '${field.label} *' : field.label,
                      hintText: field.placeholder.isNotEmpty
                          ? field.placeholder
                          : '请输入 ${field.label}',
                      isDense: true,
                    ),
                  ),
                );
              }),
              if (_validationError != null)
                Text(
                  _validationError!,
                  style:
                      const TextStyle(fontSize: 12, color: PacerTheme.riskHigh),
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
          key: const Key('gov_ops_card_confirm_run_btn'),
          onPressed: _submit,
          child: Text(appTr('govOpsCardsRun')),
        ),
      ],
    );
  }
}

/// AI 排障根因摘要展示卡
class GovAiRcaSummaryCard extends StatelessWidget {
  final AiRcaSummary rca;
  final void Function(String text, String toast) onCopyText;

  const GovAiRcaSummaryCard({
    super.key,
    required this.rca,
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
    final sevColor = rca.isHighSeverity
        ? PacerTheme.riskHigh
        : (rca.severity == 'MEDIUM'
            ? PacerTheme.riskMedium
            : PacerTheme.riskLow);
    final codeBg = isDark ? const Color(0xFF0F172A) : const Color(0xFFF8FAFC);

    return Card(
      key: const Key('gov_ai_rca_result_card'),
      elevation: 0,
      shape: RoundedRectangleBorder(
        borderRadius: BorderRadius.circular(14),
        side: BorderSide(color: sevColor.withValues(alpha: 0.55)),
      ),
      child: Padding(
        padding: const EdgeInsets.all(14),
        child: Column(
          crossAxisAlignment: CrossAxisAlignment.start,
          children: [
            Wrap(
              spacing: 6,
              runSpacing: 6,
              children: [
                GovUiHelpers.tagChip('风险等级 ${rca.severity}', sevColor),
                GovUiHelpers.tagChip(
                  '置信度 ${rca.confidence}%',
                  PacerTheme.primaryBlue,
                ),
              ],
            ),
            const SizedBox(height: 8),
            Text(
              rca.summary,
              style: TextStyle(
                fontSize: 13.5,
                fontWeight: FontWeight.bold,
                color: cs.onSurface,
                height: 1.4,
              ),
            ),
            if (rca.rootCauses.isNotEmpty) ...[
              const SizedBox(height: 12),
              Text(
                appTr('govAiRcaRootCauses'),
                style: TextStyle(
                  fontSize: 12.5,
                  fontWeight: FontWeight.bold,
                  color: cs.onSurface,
                ),
              ),
              const SizedBox(height: 6),
              ...rca.rootCauses.map(
                (cause) => Padding(
                  padding: const EdgeInsets.only(bottom: 4),
                  child: Row(
                    crossAxisAlignment: CrossAxisAlignment.start,
                    children: [
                      Icon(Icons.chevron_right, size: 16, color: sevColor),
                      const SizedBox(width: 4),
                      Expanded(
                        child: Text(
                          cause,
                          style: TextStyle(
                            fontSize: 12,
                            color: cs.onSurface.withValues(alpha: 0.9),
                            height: 1.35,
                          ),
                        ),
                      ),
                    ],
                  ),
                ),
              ),
            ],
            if (rca.evidenceChain.isNotEmpty) ...[
              const SizedBox(height: 12),
              Text(
                appTr('govAiRcaEvidence'),
                style: TextStyle(
                  fontSize: 12.5,
                  fontWeight: FontWeight.bold,
                  color: cs.onSurface,
                ),
              ),
              const SizedBox(height: 6),
              ...rca.evidenceChain.map(
                (ev) => Container(
                  width: double.infinity,
                  margin: const EdgeInsets.only(bottom: 6),
                  padding: const EdgeInsets.all(8),
                  decoration: BoxDecoration(
                    color: codeBg,
                    borderRadius: BorderRadius.circular(8),
                    border: Border.all(color: borderColor),
                  ),
                  child: Column(
                    crossAxisAlignment: CrossAxisAlignment.start,
                    children: [
                      Text(
                        ev.tool.isNotEmpty
                            ? '${ev.title} (${ev.tool})'
                            : ev.title,
                        style: TextStyle(
                          fontSize: 11.5,
                          fontWeight: FontWeight.w600,
                          color: cs.onSurface,
                        ),
                      ),
                      if (ev.detail.isNotEmpty) ...[
                        const SizedBox(height: 2),
                        Text(
                          ev.detail,
                          style: TextStyle(fontSize: 11.5, color: subtleText),
                        ),
                      ],
                    ],
                  ),
                ),
              ),
            ],
            if (rca.recommendedIndexes.isNotEmpty) ...[
              const SizedBox(height: 12),
              Text(
                appTr('govAiRcaIndexes'),
                style: TextStyle(
                  fontSize: 12.5,
                  fontWeight: FontWeight.bold,
                  color: cs.onSurface,
                ),
              ),
              const SizedBox(height: 6),
              ...rca.recommendedIndexes.map(
                (idx) => Container(
                  width: double.infinity,
                  margin: const EdgeInsets.only(bottom: 6),
                  padding: const EdgeInsets.all(8),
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
                          Expanded(
                            child: Text(
                              idx.ddl,
                              style: TextStyle(
                                fontFamily: 'monospace',
                                fontSize: 11.5,
                                color: cs.onSurface,
                              ),
                            ),
                          ),
                          IconButton(
                            tooltip: appTr('oncallCopyDdl'),
                            icon: const Icon(Icons.copy_outlined, size: 15),
                            onPressed: () =>
                                onCopyText(idx.ddl, '已复制 AI 推荐索引 DDL'),
                          ),
                        ],
                      ),
                      if (idx.reason.isNotEmpty)
                        Text(
                          idx.reason,
                          style: TextStyle(fontSize: 11, color: subtleText),
                        ),
                    ],
                  ),
                ),
              ),
            ],
            if (rca.rewrittenSql != null && rca.rewrittenSql!.isNotEmpty) ...[
              const SizedBox(height: 10),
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
                          '推荐改写 SQL',
                          style: TextStyle(
                            fontSize: 11.5,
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
                              onCopyText(rca.rewrittenSql!, '已复制改写 SQL'),
                          icon: const Icon(Icons.copy_outlined, size: 13),
                          label:
                              const Text('复制', style: TextStyle(fontSize: 11)),
                        ),
                      ],
                    ),
                    const SizedBox(height: 4),
                    Text(
                      rca.rewrittenSql!,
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
            if (rca.safetyChecks.isNotEmpty) ...[
              const SizedBox(height: 10),
              Text(
                appTr('govAiRcaSafetyChecks'),
                style: TextStyle(
                  fontSize: 12,
                  fontWeight: FontWeight.bold,
                  color: cs.onSurface,
                ),
              ),
              const SizedBox(height: 4),
              Wrap(
                spacing: 6,
                runSpacing: 6,
                children: rca.safetyChecks
                    .map((chk) => GovUiHelpers.tagChip(chk, PacerTheme.riskLow))
                    .toList(),
              ),
            ],
          ],
        ),
      ),
    );
  }
}
