import 'package:flutter/material.dart';
import '../../l10n/app_localizations.dart';
import '../../models/db_instance_model.dart';
import '../../models/governance_mobile_models.dart';
import '../../theme/pacer_theme.dart';
import 'compliance_param_push_cards.dart';

/// 移动治理台通用纳管实例下拉选择器
class GovInstanceDropdownField extends StatelessWidget {
  final Key dropdownKey;
  final List<DbInstance> instances;
  final int? selectedInstanceId;
  final bool loading;
  final Color subtleText;
  final VoidCallback onReload;
  final ValueChanged<int> onSelected;

  const GovInstanceDropdownField({
    super.key,
    required this.dropdownKey,
    required this.instances,
    required this.selectedInstanceId,
    required this.loading,
    required this.subtleText,
    required this.onReload,
    required this.onSelected,
  });

  @override
  Widget build(BuildContext context) {
    if (loading) {
      return const Row(
        children: [
          SizedBox(
            width: 16,
            height: 16,
            child: CircularProgressIndicator(strokeWidth: 2),
          ),
          SizedBox(width: 8),
          Text('正在加载纳管实例列表...', style: TextStyle(fontSize: 12.5)),
        ],
      );
    }
    if (instances.isEmpty) {
      return Row(
        children: [
          Icon(Icons.dns_outlined, size: 18, color: subtleText),
          const SizedBox(width: 8),
          Expanded(
            child: Text(
              '暂无已授权实例，请刷新同步',
              style: TextStyle(fontSize: 12.5, color: subtleText),
            ),
          ),
          TextButton(onPressed: onReload, child: Text(appTr('refresh'))),
        ],
      );
    }
    return DropdownButtonFormField<int>(
      key: dropdownKey,
      value: selectedInstanceId,
      isExpanded: true,
      decoration: InputDecoration(
        labelText: appTr('oncallSelectInstance'),
        prefixIcon: const Icon(Icons.dns_outlined, size: 18),
        isDense: true,
        contentPadding:
            const EdgeInsets.symmetric(horizontal: 12, vertical: 10),
      ),
      items: instances.map((inst) {
        return DropdownMenuItem<int>(
          value: inst.id,
          child: Row(
            children: [
              Container(
                width: 8,
                height: 8,
                decoration: BoxDecoration(
                  shape: BoxShape.circle,
                  color: inst.statusColor,
                ),
              ),
              const SizedBox(width: 8),
              Expanded(
                child: Text(
                  '${inst.instanceName} (${inst.dbType})',
                  overflow: TextOverflow.ellipsis,
                  style: const TextStyle(fontSize: 13),
                ),
              ),
              const SizedBox(width: 6),
              GovUiHelpers.tagChip(
                inst.env,
                inst.env == 'PROD'
                    ? PacerTheme.riskHigh
                    : PacerTheme.accentCyan,
              ),
            ],
          ),
        );
      }).toList(),
      onChanged: (newId) {
        if (newId != null && newId != selectedInstanceId) {
          onSelected(newId);
        }
      },
    );
  }
}

/// Tab 2: 受控脱敏应急点查表单与结果视图
class GovEmergencyLookupTabView extends StatelessWidget {
  final Widget instanceDropdown;
  final bool structuredMode;
  final TextEditingController dbCtrl;
  final TextEditingController tableCtrl;
  final TextEditingController keyColCtrl;
  final TextEditingController keyValCtrl;
  final TextEditingController rawSqlCtrl;
  final List<String> databases;
  final List<String> tables;
  final int lookupLimit;
  final bool executingLookup;
  final String? lookupError;
  final EmergencyLookupResult? lookupResult;
  final String previewStructuredSql;
  final ValueChanged<bool> onModeChanged;
  final ValueChanged<String> onDatabaseSubmitted;
  final ValueChanged<String> onDatabasePicked;
  final ValueChanged<String> onTablePicked;
  final VoidCallback onFieldEdited;
  final ValueChanged<int> onLimitChanged;
  final VoidCallback onExecute;

  const GovEmergencyLookupTabView({
    super.key,
    required this.instanceDropdown,
    required this.structuredMode,
    required this.dbCtrl,
    required this.tableCtrl,
    required this.keyColCtrl,
    required this.keyValCtrl,
    required this.rawSqlCtrl,
    required this.databases,
    required this.tables,
    required this.lookupLimit,
    required this.executingLookup,
    required this.lookupError,
    required this.lookupResult,
    required this.previewStructuredSql,
    required this.onModeChanged,
    required this.onDatabaseSubmitted,
    required this.onDatabasePicked,
    required this.onTablePicked,
    required this.onFieldEdited,
    required this.onLimitChanged,
    required this.onExecute,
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
    final codeBg = isDark ? const Color(0xFF0F172A) : const Color(0xFFF8FAFC);

    return ListView(
      padding: const EdgeInsets.all(16),
      children: [
        Container(
          padding: const EdgeInsets.all(12),
          decoration: BoxDecoration(
            color:
                PacerTheme.primaryBlue.withValues(alpha: isDark ? 0.16 : 0.07),
            borderRadius: BorderRadius.circular(12),
            border: Border.all(
              color: PacerTheme.primaryBlue.withValues(alpha: 0.3),
            ),
          ),
          child: Row(
            crossAxisAlignment: CrossAxisAlignment.start,
            children: [
              const Icon(
                Icons.shield_outlined,
                color: PacerTheme.primaryBlue,
                size: 18,
              ),
              const SizedBox(width: 8),
              Expanded(
                child: Text(
                  '仅允许单条只读 SELECT · 强制 LIMIT ≤ 20 · 全程经服务端动态脱敏、行配额限制与审计留痕',
                  style: TextStyle(
                    fontSize: 12,
                    color: cs.onSurface,
                    height: 1.4,
                  ),
                ),
              ),
            ],
          ),
        ),
        const SizedBox(height: 14),
        instanceDropdown,
        const SizedBox(height: 12),
        Row(
          children: [
            ChoiceChip(
              key: const Key('gov_lookup_mode_structured'),
              label: const Text('主键 / 索引等值点查'),
              selected: structuredMode,
              onSelected: (_) => onModeChanged(true),
            ),
            const SizedBox(width: 8),
            ChoiceChip(
              key: const Key('gov_lookup_mode_sql'),
              label: const Text('受控只读 SQL'),
              selected: !structuredMode,
              onSelected: (_) => onModeChanged(false),
            ),
          ],
        ),
        const SizedBox(height: 12),
        TextField(
          key: const Key('gov_lookup_db_field'),
          controller: dbCtrl,
          decoration: const InputDecoration(
            labelText: '目标数据库名 (dbName)',
            hintText: '如 shop_db',
            prefixIcon: Icon(Icons.dataset_outlined, size: 18),
            isDense: true,
          ),
          onSubmitted: onDatabaseSubmitted,
        ),
        if (databases.isNotEmpty) ...[
          const SizedBox(height: 8),
          SizedBox(
            height: 32,
            child: ListView.separated(
              scrollDirection: Axis.horizontal,
              itemCount: databases.length.clamp(0, 12),
              separatorBuilder: (_, __) => const SizedBox(width: 6),
              itemBuilder: (_, idx) {
                final db = databases[idx];
                return ActionChip(
                  label: Text(db, style: const TextStyle(fontSize: 11.5)),
                  visualDensity: VisualDensity.compact,
                  onPressed: () => onDatabasePicked(db),
                );
              },
            ),
          ),
        ],
        const SizedBox(height: 12),
        if (structuredMode) ...[
          TextField(
            key: const Key('gov_lookup_table_field'),
            controller: tableCtrl,
            onChanged: (_) => onFieldEdited(),
            decoration: const InputDecoration(
              labelText: '数据表名 (table)',
              hintText: '如 orders / user_profile',
              prefixIcon: Icon(Icons.table_chart_outlined, size: 18),
              isDense: true,
            ),
          ),
          if (tables.isNotEmpty) ...[
            const SizedBox(height: 8),
            SizedBox(
              height: 32,
              child: ListView.separated(
                scrollDirection: Axis.horizontal,
                itemCount: tables.length.clamp(0, 12),
                separatorBuilder: (_, __) => const SizedBox(width: 6),
                itemBuilder: (_, idx) {
                  final tbl = tables[idx];
                  return ActionChip(
                    label: Text(tbl, style: const TextStyle(fontSize: 11.5)),
                    visualDensity: VisualDensity.compact,
                    onPressed: () => onTablePicked(tbl),
                  );
                },
              ),
            ),
          ],
          const SizedBox(height: 12),
          Row(
            children: [
              Expanded(
                flex: 4,
                child: TextField(
                  key: const Key('gov_lookup_key_col_field'),
                  controller: keyColCtrl,
                  onChanged: (_) => onFieldEdited(),
                  decoration: const InputDecoration(
                    labelText: '主键 / 索引列',
                    hintText: 'id / order_no',
                    isDense: true,
                  ),
                ),
              ),
              const SizedBox(width: 10),
              Expanded(
                flex: 6,
                child: TextField(
                  key: const Key('gov_lookup_key_val_field'),
                  controller: keyValCtrl,
                  onChanged: (_) => onFieldEdited(),
                  decoration: const InputDecoration(
                    labelText: '等值条件 (=)',
                    hintText: '输入精确主键值或单号',
                    isDense: true,
                  ),
                ),
              ),
            ],
          ),
          const SizedBox(height: 10),
          Container(
            width: double.infinity,
            padding: const EdgeInsets.all(10),
            decoration: BoxDecoration(
              color: codeBg,
              borderRadius: BorderRadius.circular(8),
              border: Border.all(color: borderColor),
            ),
            child: Text(
              previewStructuredSql,
              style: TextStyle(
                fontFamily: 'monospace',
                fontSize: 11.5,
                color: cs.onSurface.withValues(alpha: 0.85),
              ),
            ),
          ),
        ] else ...[
          TextField(
            key: const Key('gov_lookup_sql_field'),
            controller: rawSqlCtrl,
            maxLines: 4,
            style: const TextStyle(fontFamily: 'monospace', fontSize: 12.5),
            decoration: const InputDecoration(
              labelText: '单条只读 SELECT 语句（自动收敛 LIMIT ≤ 20）',
              hintText: 'SELECT id, order_no, mobile FROM orders WHERE id = 1001',
              alignLabelWithHint: true,
            ),
          ),
        ],
        const SizedBox(height: 10),
        Row(
          children: [
            Text('返回行数上限：', style: TextStyle(fontSize: 12, color: subtleText)),
            const SizedBox(width: 8),
            for (final n in const [5, 10, 20]) ...[
              ChoiceChip(
                label: Text('LIMIT $n', style: const TextStyle(fontSize: 11.5)),
                selected: lookupLimit == n,
                visualDensity: VisualDensity.compact,
                onSelected: (_) => onLimitChanged(n),
              ),
              const SizedBox(width: 6),
            ],
          ],
        ),
        const SizedBox(height: 12),
        SizedBox(
          width: double.infinity,
          child: ElevatedButton.icon(
            key: const Key('gov_lookup_execute_btn'),
            onPressed: executingLookup ? null : onExecute,
            icon: executingLookup
                ? const SizedBox(
                    width: 16,
                    height: 16,
                    child: CircularProgressIndicator(
                      strokeWidth: 2,
                      color: Colors.white,
                    ),
                  )
                : const Icon(Icons.search, size: 18),
            label: Text(
              executingLookup ? '正在安全点查与动态脱敏...' : appTr('govLookupExecute'),
            ),
          ),
        ),
        if (lookupError != null) ...[
          const SizedBox(height: 12),
          Container(
            key: const Key('gov_lookup_error_banner'),
            padding: const EdgeInsets.all(12),
            decoration: BoxDecoration(
              color: PacerTheme.riskHigh.withValues(alpha: isDark ? 0.18 : 0.08),
              borderRadius: BorderRadius.circular(10),
              border: Border.all(
                color: PacerTheme.riskHigh.withValues(alpha: 0.4),
              ),
            ),
            child: Row(
              crossAxisAlignment: CrossAxisAlignment.start,
              children: [
                const Icon(
                  Icons.gpp_bad_outlined,
                  color: PacerTheme.riskHigh,
                  size: 18,
                ),
                const SizedBox(width: 8),
                Expanded(
                  child: Text(
                    lookupError!,
                    style: const TextStyle(
                      fontSize: 12.5,
                      color: PacerTheme.riskHigh,
                    ),
                  ),
                ),
              ],
            ),
          ),
        ],
        if (lookupResult != null) ...[
          const SizedBox(height: 16),
          GovLookupResultStreamView(result: lookupResult!),
        ],
      ],
    );
  }
}
