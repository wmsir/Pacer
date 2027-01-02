import 'package:flutter/material.dart';
import '../../l10n/app_localizations.dart';
import '../../models/governance_mobile_models.dart';
import '../../theme/pacer_theme.dart';

typedef DataApiQuickQuerier = Future<DataApiDynamicQueryResult> Function({
  required String pathSlug,
  String? scopeToken,
  List<DataApiDynamicFilterRule> filters,
  int limit,
});

/// 置顶已发布数据服务接口核心指标看板 + 一键刷新与动态过滤脱敏速览卡片
class DataApiWatchlistCard extends StatefulWidget {
  final List<PublishedDataApiWatchItem> apis;
  final Set<int> pinnedApiIds;
  final bool loading;
  final String? errorMessage;
  final VoidCallback onRefresh;
  final ValueChanged<int> onTogglePin;
  final DataApiQuickQuerier? onQuickQuery;

  const DataApiWatchlistCard({
    super.key,
    required this.apis,
    this.pinnedApiIds = const {},
    this.loading = false,
    this.errorMessage,
    required this.onRefresh,
    required this.onTogglePin,
    this.onQuickQuery,
  });

  @override
  State<DataApiWatchlistCard> createState() => _DataApiWatchlistCardState();
}

class _DataApiWatchlistCardState extends State<DataApiWatchlistCard> {
  final Set<int> _expandedApiIds = {};
  final Map<int, TextEditingController> _fieldCtrls = {};
  final Map<int, TextEditingController> _valCtrls = {};
  final Map<int, TextEditingController> _tokenCtrls = {};
  final Map<int, String> _selectedOps = {};
  final Set<int> _queryingIds = {};
  final Map<int, DataApiDynamicQueryResult> _results = {};
  final Map<int, String> _queryErrors = {};

  @override
  void dispose() {
    for (final c in _fieldCtrls.values) {
      c.dispose();
    }
    for (final c in _valCtrls.values) {
      c.dispose();
    }
    for (final c in _tokenCtrls.values) {
      c.dispose();
    }
    super.dispose();
  }

  TextEditingController _fieldCtrlFor(PublishedDataApiWatchItem api) {
    return _fieldCtrls.putIfAbsent(
      api.id,
      () => TextEditingController(
        text: api.filterableFields.isNotEmpty ? api.filterableFields.first : '',
      ),
    );
  }

  TextEditingController _valCtrlFor(int id) =>
      _valCtrls.putIfAbsent(id, () => TextEditingController());

  TextEditingController _tokenCtrlFor(int id) =>
      _tokenCtrls.putIfAbsent(id, () => TextEditingController());

  Future<void> _runDynamicPreview(PublishedDataApiWatchItem api) async {
    if (widget.onQuickQuery == null || _queryingIds.contains(api.id)) return;
    final field = _fieldCtrlFor(api).text.trim();
    final rawVal = _valCtrlFor(api.id).text.trim();
    final op = _selectedOps[api.id] ?? 'eq';
    final token = _tokenCtrlFor(api.id).text.trim();

    final filters = <DataApiDynamicFilterRule>[];
    if (field.isNotEmpty && rawVal.isNotEmpty) {
      final dynamic typedVal = num.tryParse(rawVal) ?? rawVal;
      filters.add(
        DataApiDynamicFilterRule(field: field, operator: op, value: typedVal),
      );
    }

    setState(() {
      _queryingIds.add(api.id);
      _queryErrors.remove(api.id);
    });

    try {
      final res = await widget.onQuickQuery!(
        pathSlug: api.pathSlug,
        scopeToken: token.isNotEmpty ? token : null,
        filters: filters,
        limit: 10,
      );
      if (!mounted) return;
      setState(() {
        _results[api.id] = res;
        _queryingIds.remove(api.id);
      });
    } catch (e) {
      if (!mounted) return;
      setState(() {
        _queryErrors[api.id] = '$e';
        _queryingIds.remove(api.id);
      });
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

    final sorted = List<PublishedDataApiWatchItem>.from(widget.apis)
      ..sort((a, b) {
        final aPinned = widget.pinnedApiIds.contains(a.id);
        final bPinned = widget.pinnedApiIds.contains(b.id);
        if (aPinned != bPinned) return aPinned ? -1 : 1;
        return b.callCount.compareTo(a.callCount);
      });

    return Column(
      key: const Key('gov_data_api_watchlist_section'),
      crossAxisAlignment: CrossAxisAlignment.start,
      children: [
        Row(
          children: [
            const Icon(
              Icons.api_outlined,
              size: 18,
              color: PacerTheme.accentCyan,
            ),
            const SizedBox(width: 6),
            Expanded(
              child: Text(
                '${appTr('govDataApiWatchTitle')} (${sorted.length})',
                style: TextStyle(
                  fontSize: 13.5,
                  fontWeight: FontWeight.bold,
                  color: cs.onSurface,
                ),
              ),
            ),
            IconButton(
              key: const Key('gov_data_api_refresh_btn'),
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
        else if (sorted.isEmpty)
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
                    appTr('govDataApiWatchEmpty'),
                    style: TextStyle(fontSize: 12, color: subtleText),
                  ),
                ],
              ),
            ),
          )
        else
          ...sorted.map((api) {
            final isPinned = widget.pinnedApiIds.contains(api.id);
            final expanded = _expandedApiIds.contains(api.id);
            final querying = _queryingIds.contains(api.id);
            final preview = _results[api.id];
            final err = _queryErrors[api.id];

            return Card(
              key: Key('gov_data_api_card_${api.id}'),
              margin: const EdgeInsets.only(bottom: 10),
              elevation: 0,
              shape: RoundedRectangleBorder(
                borderRadius: BorderRadius.circular(14),
                side: BorderSide(
                  color: isPinned
                      ? PacerTheme.accentCyan.withValues(alpha: 0.6)
                      : borderColor,
                  width: isPinned ? 1.3 : 1,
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
                        title: Row(
                          children: [
                            Expanded(
                              child: Text(
                                api.title,
                                style: TextStyle(
                                  fontSize: 13.5,
                                  fontWeight: FontWeight.bold,
                                  color: cs.onSurface,
                                ),
                                overflow: TextOverflow.ellipsis,
                              ),
                            ),
                            if (isPinned)
                              Container(
                                margin: const EdgeInsets.only(left: 6),
                                padding: const EdgeInsets.symmetric(
                                  horizontal: 6,
                                  vertical: 2,
                                ),
                                decoration: BoxDecoration(
                                  color: PacerTheme.accentCyan
                                      .withValues(alpha: isDark ? 0.22 : 0.12),
                                  borderRadius: BorderRadius.circular(5),
                                ),
                                child: Text(
                                  appTr('govDataApiPinnedBadge'),
                                  style: const TextStyle(
                                    fontSize: 10.5,
                                    fontWeight: FontWeight.bold,
                                    color: PacerTheme.accentCyan,
                                  ),
                                ),
                              ),
                          ],
                        ),
                        subtitle: Text(
                          '/${api.pathSlug}'
                          '${api.dbName.isNotEmpty ? " · ${api.dbName}" : ""}',
                          style: TextStyle(
                            fontFamily: 'monospace',
                            fontSize: 11,
                            color: subtleText,
                          ),
                        ),
                        trailing: IconButton(
                          key: Key('gov_data_api_pin_${api.id}'),
                          visualDensity: VisualDensity.compact,
                          icon: Icon(
                            isPinned ? Icons.push_pin : Icons.push_pin_outlined,
                            size: 18,
                            color:
                                isPinned ? PacerTheme.accentCyan : subtleText,
                          ),
                          onPressed: () => widget.onTogglePin(api.id),
                        ),
                      ),
                    ),
                    Wrap(
                      spacing: 8,
                      runSpacing: 6,
                      children: [
                        _metricBadge(
                          '调用 ${api.callCount}',
                          PacerTheme.primaryBlue,
                          isDark,
                        ),
                        _metricBadge(
                          'QPS ≤ ${api.qpsLimit}',
                          PacerTheme.accentCyan,
                          isDark,
                        ),
                        _metricBadge(
                          api.cacheTtlSec > 0
                              ? 'TTL ${api.cacheTtlSec}s'
                              : '实时直查',
                          PacerTheme.riskLow,
                          isDark,
                        ),
                      ],
                    ),
                    if (widget.onQuickQuery != null) ...[
                      const SizedBox(height: 8),
                      Align(
                        alignment: Alignment.centerRight,
                        child: TextButton.icon(
                          key: Key('gov_data_api_quick_view_toggle_${api.id}'),
                          style: TextButton.styleFrom(
                            visualDensity: VisualDensity.compact,
                          ),
                          onPressed: () {
                            setState(() {
                              if (expanded) {
                                _expandedApiIds.remove(api.id);
                              } else {
                                _expandedApiIds.add(api.id);
                              }
                            });
                          },
                          icon: Icon(
                            expanded ? Icons.expand_less : Icons.filter_list,
                            size: 16,
                          ),
                          label: Text(
                            appTr('govDataApiQuickFilter'),
                            style: const TextStyle(fontSize: 12),
                          ),
                        ),
                      ),
                    ],
                    if (expanded) ...[
                      const Divider(height: 14),
                      Row(
                        children: [
                          Expanded(
                            flex: 4,
                            child: TextField(
                              key: Key('gov_data_api_filter_field_${api.id}'),
                              controller: _fieldCtrlFor(api),
                              decoration: const InputDecoration(
                                labelText: '过滤字段',
                                hintText: 'status',
                                isDense: true,
                              ),
                            ),
                          ),
                          const SizedBox(width: 8),
                          Expanded(
                            flex: 3,
                            child: DropdownButtonFormField<String>(
                              key: Key('gov_data_api_filter_op_${api.id}'),
                              value: _selectedOps[api.id] ?? 'eq',
                              decoration: const InputDecoration(
                                labelText: '条件',
                                isDense: true,
                              ),
                              items: DataApiDynamicFilterRule.supportedOperators
                                  .map(
                                    (op) => DropdownMenuItem(
                                      value: op,
                                      child: Text(
                                        op,
                                        style: const TextStyle(
                                          fontFamily: 'monospace',
                                          fontSize: 12,
                                        ),
                                      ),
                                    ),
                                  )
                                  .toList(),
                              onChanged: (v) {
                                if (v != null) {
                                  setState(() => _selectedOps[api.id] = v);
                                }
                              },
                            ),
                          ),
                          const SizedBox(width: 8),
                          Expanded(
                            flex: 4,
                            child: TextField(
                              key: Key('gov_data_api_filter_val_${api.id}'),
                              controller: _valCtrlFor(api.id),
                              decoration: const InputDecoration(
                                labelText: '匹配值',
                                hintText: 'PAID',
                                isDense: true,
                              ),
                            ),
                          ),
                        ],
                      ),
                      const SizedBox(height: 8),
                      Row(
                        children: [
                          Expanded(
                            child: TextField(
                              key: Key('gov_data_api_token_${api.id}'),
                              controller: _tokenCtrlFor(api.id),
                              obscureText: true,
                              decoration: InputDecoration(
                                labelText: api.tokenPrefix.isNotEmpty
                                    ? '访问令牌 (${api.tokenPrefix}...)'
                                    : '访问令牌（选填）',
                                isDense: true,
                              ),
                            ),
                          ),
                          const SizedBox(width: 8),
                          ElevatedButton.icon(
                            key: Key('gov_data_api_query_btn_${api.id}'),
                            style: ElevatedButton.styleFrom(
                              visualDensity: VisualDensity.compact,
                            ),
                            onPressed:
                                querying ? null : () => _runDynamicPreview(api),
                            icon: querying
                                ? const SizedBox(
                                    width: 13,
                                    height: 13,
                                    child: CircularProgressIndicator(
                                      strokeWidth: 2,
                                      color: Colors.white,
                                    ),
                                  )
                                : const Icon(Icons.play_arrow, size: 16),
                            label: Text(
                              appTr('govDataApiRunPreview'),
                              style: const TextStyle(fontSize: 11.5),
                            ),
                          ),
                        ],
                      ),
                      if (err != null) ...[
                        const SizedBox(height: 8),
                        Text(
                          err,
                          style: const TextStyle(
                            fontSize: 11.5,
                            color: PacerTheme.riskHigh,
                          ),
                        ),
                      ],
                      if (preview != null) ...[
                        const SizedBox(height: 10),
                        Wrap(
                          spacing: 6,
                          runSpacing: 4,
                          children: [
                            _metricBadge(
                              '返回 ${preview.rows.length} 行',
                              PacerTheme.primaryBlue,
                              isDark,
                            ),
                            _metricBadge(
                              '${preview.durationMs} ms',
                              PacerTheme.accentCyan,
                              isDark,
                            ),
                            if (preview.cacheHit)
                              _metricBadge('命中缓存', PacerTheme.riskLow, isDark),
                          ],
                        ),
                        const SizedBox(height: 6),
                        ...preview.rows.take(5).map((row) {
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
                            child: Text(
                              row.entries
                                  .map((e) => '${e.key}: ${e.value ?? "NULL"}')
                                  .join('  |  '),
                              style: TextStyle(
                                fontFamily: 'monospace',
                                fontSize: 11,
                                color: cs.onSurface,
                              ),
                            ),
                          );
                        }),
                      ],
                    ],
                  ],
                ),
              ),
            );
          }),
      ],
    );
  }

  Widget _metricBadge(String text, Color color, bool isDark) {
    return Container(
      padding: const EdgeInsets.symmetric(horizontal: 7, vertical: 2.5),
      decoration: BoxDecoration(
        color: color.withValues(alpha: isDark ? 0.18 : 0.1),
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
