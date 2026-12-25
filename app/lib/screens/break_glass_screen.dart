import 'package:flutter/material.dart';
import 'package:flutter/services.dart';
import '../models/compliance_models.dart';
import '../services/api_service.dart';
import '../theme/pacer_theme.dart';

typedef BreakGlassRecordsLoader = Future<List<BreakGlassRecord>> Function();
typedef BreakGlassConfirmHandler = Future<BreakGlassRecord> Function(
  int recordId,
  String confirmCode, {
  String? totpCode,
});
typedef BreakGlassPostReviewHandler = Future<BreakGlassRecord> Function(
  int recordId,
  String reviewNotes,
  String rootCause,
  bool verifiedOk,
);

/// 双人应急破窗联合确认与 24 小时事后复盘补审工作台
class BreakGlassScreen extends StatefulWidget {
  final BreakGlassRecordsLoader? recordsLoader;
  final BreakGlassConfirmHandler? confirmHandler;
  final BreakGlassPostReviewHandler? postReviewHandler;

  const BreakGlassScreen({
    super.key,
    this.recordsLoader,
    this.confirmHandler,
    this.postReviewHandler,
  });

  @override
  State<BreakGlassScreen> createState() => _BreakGlassScreenState();
}

class _BreakGlassScreenState extends State<BreakGlassScreen> {
  List<BreakGlassRecord> _records = [];
  bool _loading = true;
  String? _error;
  String _selectedFilter = 'ALL'; // ALL | PENDING_CONFIRM | ACTIVE | NEED_REVIEW | COMPLETED

  @override
  void initState() {
    super.initState();
    _loadRecords();
  }

  Future<void> _loadRecords() async {
    setState(() {
      _loading = true;
      _error = null;
    });
    try {
      final loader = widget.recordsLoader ?? ApiService().fetchBreakGlassRecords;
      final list = await loader();
      if (!mounted) return;
      setState(() {
        _records = list;
        _loading = false;
      });
    } catch (e) {
      if (!mounted) return;
      setState(() {
        _loading = false;
        _error = '拉取应急破窗台账失败：$e';
      });
    }
  }

  List<BreakGlassRecord> get _filteredRecords {
    return _records.where((r) {
      switch (_selectedFilter) {
        case 'PENDING_CONFIRM':
          return r.isPendingConfirm;
        case 'ACTIVE':
          return r.isActive;
        case 'NEED_REVIEW':
          return r.canSubmitPostReview;
        case 'COMPLETED':
          return r.isPostReviewCompleted;
        default:
          return true;
      }
    }).toList();
  }

  Future<void> _showConfirmDialog(BreakGlassRecord record) async {
    final updated = await showDialog<BreakGlassRecord>(
      context: context,
      barrierDismissible: false,
      builder: (_) => _BreakGlassConfirmDialog(
        record: record,
        confirmHandler:
            widget.confirmHandler ?? ApiService().confirmBreakGlass,
      ),
    );
    if (!mounted || updated == null) return;
    setState(() {
      _records = _records.map((r) => r.id == updated.id ? updated : r).toList();
    });
    ScaffoldMessenger.of(context).showSnackBar(
      SnackBar(
        content: Text(
          '应急破窗通道已激活（故障单 ${updated.incidentNo}），请于 24 小时内完成事后复盘补审',
        ),
        backgroundColor: PacerTheme.riskLow,
      ),
    );
  }

  Future<void> _showPostReviewDialog(BreakGlassRecord record) async {
    final updated = await showDialog<BreakGlassRecord>(
      context: context,
      barrierDismissible: false,
      builder: (_) => _BreakGlassPostReviewDialog(
        record: record,
        postReviewHandler:
            widget.postReviewHandler ?? ApiService().submitBreakGlassPostReview,
      ),
    );
    if (!mounted || updated == null) return;
    setState(() {
      _records = _records.map((r) => r.id == updated.id ? updated : r).toList();
    });
    ScaffoldMessenger.of(context).showSnackBar(
      SnackBar(
        content: Text(
          '已完成故障单 ${updated.incidentNo} 的事后复盘补审并归档',
        ),
        backgroundColor: PacerTheme.riskLow,
      ),
    );
  }

  Color _statusColor(BreakGlassRecord record) {
    switch (record.status.toUpperCase()) {
      case 'PENDING_CONFIRM':
        return PacerTheme.riskMedium;
      case 'ACTIVE':
        return PacerTheme.riskHigh;
      case 'EXPIRED':
        return const Color(0xFF64748B);
      case 'REVOKED':
        return const Color(0xFF94A3B8);
      default:
        return PacerTheme.primaryBlue;
    }
  }

  @override
  Widget build(BuildContext context) {
    final pendingConfirmCount =
        _records.where((r) => r.isPendingConfirm).length;
    final activeCount = _records.where((r) => r.isActive).length;
    final overdueCount = _records.where((r) => r.isOverdue()).length;
    final needReviewCount =
        _records.where((r) => r.canSubmitPostReview).length;
    final visible = _filteredRecords;

    return Scaffold(
      appBar: AppBar(
        title: const Text('双人应急破窗通道'),
        actions: [
          IconButton(
            tooltip: '刷新破窗台账',
            icon: const Icon(Icons.refresh, size: 20),
            onPressed: _loading ? null : _loadRecords,
          ),
        ],
      ),
      body: RefreshIndicator(
        onRefresh: _loadRecords,
        child: ListView(
          physics: const AlwaysScrollableScrollPhysics(),
          padding: const EdgeInsets.all(16),
          children: [
            // 合规概览面板
            Container(
              padding: const EdgeInsets.all(14),
              decoration: BoxDecoration(
                gradient: const LinearGradient(
                  colors: [Color(0xFF7F1D1D), Color(0xFF1E293B)],
                  begin: Alignment.topLeft,
                  end: Alignment.bottomRight,
                ),
                borderRadius: BorderRadius.circular(14),
              ),
              child: Column(
                crossAxisAlignment: CrossAxisAlignment.start,
                children: [
                  const Row(
                    children: [
                      Icon(Icons.emergency_outlined,
                          color: Color(0xFFFCA5A5), size: 20),
                      SizedBox(width: 8),
                      Expanded(
                        child: Text(
                          '封网应急破窗双人协同与 24h 补审',
                          style: TextStyle(
                            color: Colors.white,
                            fontSize: 14.5,
                            fontWeight: FontWeight.bold,
                          ),
                        ),
                      ),
                    ],
                  ),
                  const SizedBox(height: 6),
                  const Text(
                    '第二复核人核验确认码后方可激活临时豁免窗口；豁免激活后须于 24 小时内由非申请人完成事后复盘补审。',
                    style: TextStyle(
                      color: Color(0xFFE2E8F0),
                      fontSize: 11.5,
                      height: 1.4,
                    ),
                  ),
                  const SizedBox(height: 12),
                  Row(
                    children: [
                      _buildBannerStat('待联合确认', '$pendingConfirmCount',
                          const Color(0xFFFBBF24)),
                      const SizedBox(width: 8),
                      _buildBannerStat(
                          '豁免生效中', '$activeCount', const Color(0xFFF87171)),
                      const SizedBox(width: 8),
                      _buildBannerStat(
                        overdueCount > 0 ? '补审逾期' : '待补审',
                        overdueCount > 0 ? '$overdueCount' : '$needReviewCount',
                        overdueCount > 0
                            ? const Color(0xFFEF4444)
                            : const Color(0xFF38BDF8),
                      ),
                    ],
                  ),
                ],
              ),
            ),
            const SizedBox(height: 14),

            // 筛选栏
            SingleChildScrollView(
              scrollDirection: Axis.horizontal,
              child: Row(
                children: [
                  _buildFilterChip('全部 (${_records.length})', 'ALL'),
                  const SizedBox(width: 8),
                  _buildFilterChip(
                      '待确认 ($pendingConfirmCount)', 'PENDING_CONFIRM'),
                  const SizedBox(width: 8),
                  _buildFilterChip('生效中 ($activeCount)', 'ACTIVE'),
                  const SizedBox(width: 8),
                  _buildFilterChip('待补审/逾期 ($needReviewCount)', 'NEED_REVIEW'),
                  const SizedBox(width: 8),
                  _buildFilterChip(
                    '已归档 (${_records.where((r) => r.isPostReviewCompleted).length})',
                    'COMPLETED',
                  ),
                ],
              ),
            ),
            const SizedBox(height: 14),

            if (_loading)
              const Padding(
                padding: EdgeInsets.symmetric(vertical: 48),
                child: Center(child: CircularProgressIndicator()),
              )
            else if (_error != null)
              Container(
                padding: const EdgeInsets.all(16),
                decoration: BoxDecoration(
                  color: const Color(0xFFFEF2F2),
                  borderRadius: BorderRadius.circular(12),
                  border: Border.all(color: const Color(0xFFFECACA)),
                ),
                child: Column(
                  children: [
                    Text(
                      _error!,
                      style: const TextStyle(
                        fontSize: 13,
                        color: PacerTheme.riskHigh,
                      ),
                    ),
                    const SizedBox(height: 10),
                    OutlinedButton.icon(
                      onPressed: _loadRecords,
                      icon: const Icon(Icons.refresh, size: 16),
                      label: const Text('重新加载'),
                    ),
                  ],
                ),
              )
            else if (visible.isEmpty)
              Container(
                padding:
                    const EdgeInsets.symmetric(vertical: 48, horizontal: 16),
                decoration: BoxDecoration(
                  color: Colors.white,
                  borderRadius: BorderRadius.circular(14),
                  border: Border.all(color: const Color(0xFFE2E8F0)),
                ),
                child: const Column(
                  children: [
                    Icon(Icons.verified_user_outlined,
                        size: 46, color: Color(0xFF94A3B8)),
                    SizedBox(height: 10),
                    Text(
                      '当前无匹配的应急破窗记录',
                      style: TextStyle(
                        fontSize: 14,
                        fontWeight: FontWeight.w600,
                        color: Color(0xFF475569),
                      ),
                    ),
                    SizedBox(height: 4),
                    Text(
                      '下拉刷新同步最新待联合确认及待 24h 补审任务',
                      style: TextStyle(fontSize: 12, color: Color(0xFF94A3B8)),
                    ),
                  ],
                ),
              )
            else
              ...visible.map(_buildRecordCard),
          ],
        ),
      ),
    );
  }

  Widget _buildBannerStat(String label, String value, Color accent) {
    return Expanded(
      child: Container(
        padding: const EdgeInsets.symmetric(vertical: 8, horizontal: 10),
        decoration: BoxDecoration(
          color: Colors.white.withValues(alpha: 0.08),
          borderRadius: BorderRadius.circular(10),
          border: Border.all(color: Colors.white.withValues(alpha: 0.14)),
        ),
        child: Column(
          crossAxisAlignment: CrossAxisAlignment.start,
          children: [
            Text(
              value,
              style: TextStyle(
                fontSize: 18,
                fontWeight: FontWeight.bold,
                color: accent,
              ),
            ),
            const SizedBox(height: 2),
            Text(
              label,
              style: const TextStyle(fontSize: 11, color: Color(0xFFCBD5E1)),
            ),
          ],
        ),
      ),
    );
  }

  Widget _buildFilterChip(String label, String value) {
    final selected = _selectedFilter == value;
    return ChoiceChip(
      label: Text(label, style: const TextStyle(fontSize: 12)),
      selected: selected,
      onSelected: (_) => setState(() => _selectedFilter = value),
    );
  }

  Widget _buildRecordCard(BreakGlassRecord record) {
    final statusColor = _statusColor(record);
    final overdue = record.isOverdue();
    final reviewColor = record.isPostReviewCompleted
        ? PacerTheme.riskLow
        : (overdue ? PacerTheme.riskHigh : PacerTheme.riskMedium);

    return Card(
      margin: const EdgeInsets.only(bottom: 12),
      elevation: 0,
      shape: RoundedRectangleBorder(
        borderRadius: BorderRadius.circular(14),
        side: BorderSide(
          color: overdue
              ? const Color(0xFFFCA5A5)
              : (record.isPendingConfirm
                  ? const Color(0xFFFCD34D)
                  : const Color(0xFFE2E8F0)),
          width: (overdue || record.isPendingConfirm) ? 1.4 : 1,
        ),
      ),
      child: Padding(
        padding: const EdgeInsets.all(14),
        child: Column(
          crossAxisAlignment: CrossAxisAlignment.start,
          children: [
            Row(
              children: [
                Container(
                  padding:
                      const EdgeInsets.symmetric(horizontal: 7, vertical: 2.5),
                  decoration: BoxDecoration(
                    color: const Color(0xFF0F172A).withValues(alpha: 0.07),
                    borderRadius: BorderRadius.circular(6),
                  ),
                  child: Text(
                    record.incidentNo.isNotEmpty
                        ? record.incidentNo
                        : 'BG-#${record.id}',
                    style: const TextStyle(
                      fontFamily: 'monospace',
                      fontSize: 11.5,
                      fontWeight: FontWeight.bold,
                      color: Color(0xFF0F172A),
                    ),
                  ),
                ),
                const SizedBox(width: 8),
                Container(
                  padding:
                      const EdgeInsets.symmetric(horizontal: 8, vertical: 2.5),
                  decoration: BoxDecoration(
                    color: statusColor.withValues(alpha: 0.12),
                    borderRadius: BorderRadius.circular(12),
                  ),
                  child: Text(
                    record.statusLabel,
                    style: TextStyle(
                      fontSize: 11,
                      fontWeight: FontWeight.bold,
                      color: statusColor,
                    ),
                  ),
                ),
                const Spacer(),
                if (!record.isPendingConfirm)
                  Container(
                    padding: const EdgeInsets.symmetric(
                      horizontal: 8,
                      vertical: 2.5,
                    ),
                    decoration: BoxDecoration(
                      color: reviewColor.withValues(alpha: 0.12),
                      borderRadius: BorderRadius.circular(12),
                    ),
                    child: Text(
                      record.postReviewLabel(),
                      style: TextStyle(
                        fontSize: 11,
                        fontWeight: FontWeight.bold,
                        color: reviewColor,
                      ),
                    ),
                  ),
              ],
            ),
            const SizedBox(height: 10),
            Row(
              children: [
                const Icon(Icons.dns_outlined,
                    size: 14, color: Color(0xFF64748B)),
                const SizedBox(width: 6),
                Expanded(
                  child: Text(
                    record.dbName.isNotEmpty
                        ? '${record.instanceName} / ${record.dbName}'
                        : '${record.instanceName}（实例级豁免）',
                    style: const TextStyle(
                      fontSize: 13,
                      fontWeight: FontWeight.bold,
                      color: Color(0xFF0F172A),
                    ),
                    overflow: TextOverflow.ellipsis,
                  ),
                ),
              ],
            ),
            const SizedBox(height: 6),
            Text(
              record.reason,
              style: const TextStyle(
                fontSize: 12.5,
                color: Color(0xFF334155),
                height: 1.4,
              ),
            ),
            const SizedBox(height: 10),
            Wrap(
              spacing: 14,
              runSpacing: 4,
              children: [
                Text(
                  '申请人：${record.displayApplicant}',
                  style:
                      const TextStyle(fontSize: 11.5, color: Color(0xFF64748B)),
                ),
                Text(
                  '第二复核人：${record.displayCoApprover}',
                  style:
                      const TextStyle(fontSize: 11.5, color: Color(0xFF64748B)),
                ),
                if (record.expiresAt != null)
                  Text(
                    '豁免截止：${formatCompactTimestamp(record.expiresAt)}',
                    style: const TextStyle(
                        fontSize: 11.5, color: Color(0xFF64748B)),
                  ),
              ],
            ),

            // 24h 补审倒计时 / 逾期警示条
            if (!record.isPendingConfirm && !record.isPostReviewCompleted) ...[
              const SizedBox(height: 10),
              Container(
                width: double.infinity,
                padding:
                    const EdgeInsets.symmetric(horizontal: 10, vertical: 7),
                decoration: BoxDecoration(
                  color: overdue
                      ? const Color(0xFFFEF2F2)
                      : const Color(0xFFFFFBEB),
                  borderRadius: BorderRadius.circular(8),
                  border: Border.all(
                    color: overdue
                        ? const Color(0xFFFECACA)
                        : const Color(0xFFFDE68A),
                  ),
                ),
                child: Row(
                  children: [
                    Icon(
                      overdue
                          ? Icons.warning_amber_rounded
                          : Icons.schedule_outlined,
                      size: 16,
                      color:
                          overdue ? PacerTheme.riskHigh : PacerTheme.riskMedium,
                    ),
                    const SizedBox(width: 6),
                    Expanded(
                      child: Text(
                        '24h 事后补审：${record.overdueHint()}',
                        style: TextStyle(
                          fontSize: 12,
                          fontWeight: FontWeight.w600,
                          color: overdue
                              ? PacerTheme.riskHigh
                              : const Color(0xFF92400E),
                        ),
                      ),
                    ),
                  ],
                ),
              ),
            ],

            // 已完成复盘的审计摘要
            if (record.isPostReviewCompleted) ...[
              const SizedBox(height: 10),
              Container(
                width: double.infinity,
                padding: const EdgeInsets.all(10),
                decoration: BoxDecoration(
                  color: const Color(0xFFF0FDF4),
                  borderRadius: BorderRadius.circular(8),
                  border: Border.all(color: const Color(0xFFBBF7D0)),
                ),
                child: Column(
                  crossAxisAlignment: CrossAxisAlignment.start,
                  children: [
                    Text(
                      '复盘补审人：${record.postReviewBy ?? "-"}'
                      '${record.postReviewedAt != null ? " · ${formatCompactTimestamp(record.postReviewedAt)}" : ""}',
                      style: const TextStyle(
                        fontSize: 11.5,
                        fontWeight: FontWeight.bold,
                        color: Color(0xFF166534),
                      ),
                    ),
                    if (record.rootCause?.isNotEmpty == true) ...[
                      const SizedBox(height: 4),
                      Text(
                        '根因：${record.rootCause}',
                        style: const TextStyle(
                          fontSize: 11.5,
                          color: Color(0xFF15803D),
                        ),
                      ),
                    ],
                    if (record.postReviewNotes?.isNotEmpty == true) ...[
                      const SizedBox(height: 2),
                      Text(
                        '结论：${record.postReviewNotes}',
                        style: const TextStyle(
                          fontSize: 11.5,
                          color: Color(0xFF166534),
                        ),
                      ),
                    ],
                  ],
                ),
              ),
            ],

            if (record.canConfirm || record.canSubmitPostReview) ...[
              const SizedBox(height: 12),
              Row(
                mainAxisAlignment: MainAxisAlignment.end,
                children: [
                  if (record.canConfirm)
                    ElevatedButton.icon(
                      key: Key('bg_confirm_btn_${record.id}'),
                      style: ElevatedButton.styleFrom(
                        backgroundColor: PacerTheme.riskHigh,
                      ),
                      onPressed: () => _showConfirmDialog(record),
                      icon: const Icon(Icons.verified_outlined, size: 17),
                      label: const Text('联合确认激活'),
                    ),
                  if (record.canSubmitPostReview)
                    ElevatedButton.icon(
                      key: Key('bg_review_btn_${record.id}'),
                      style: ElevatedButton.styleFrom(
                        backgroundColor: overdue
                            ? PacerTheme.riskHigh
                            : PacerTheme.primaryBlue,
                      ),
                      onPressed: () => _showPostReviewDialog(record),
                      icon: const Icon(Icons.fact_check_outlined, size: 17),
                      label: const Text('完成 24h 事后补审'),
                    ),
                ],
              ),
            ],
          ],
        ),
      ),
    );
  }
}

class _BreakGlassConfirmDialog extends StatefulWidget {
  final BreakGlassRecord record;
  final BreakGlassConfirmHandler confirmHandler;

  const _BreakGlassConfirmDialog({
    required this.record,
    required this.confirmHandler,
  });

  @override
  State<_BreakGlassConfirmDialog> createState() =>
      _BreakGlassConfirmDialogState();
}

class _BreakGlassConfirmDialogState extends State<_BreakGlassConfirmDialog> {
  final TextEditingController _codeCtrl = TextEditingController();
  final TextEditingController _totpCtrl = TextEditingController();
  bool _submitting = false;
  String? _dialogError;

  @override
  void dispose() {
    _codeCtrl.dispose();
    _totpCtrl.dispose();
    super.dispose();
  }

  Future<void> _submit() async {
    final code = _codeCtrl.text.trim();
    final totp = _totpCtrl.text.trim();
    if (code.length < 6) {
      setState(() => _dialogError = '请输入完整的 6 位一次性确认码');
      return;
    }
    setState(() {
      _submitting = true;
      _dialogError = null;
    });
    try {
      final updated = await widget.confirmHandler(
        widget.record.id,
        code,
        totpCode: totp.isEmpty ? null : totp,
      );
      if (!mounted) return;
      Navigator.of(context).pop(updated);
    } on ApiException catch (e) {
      if (!mounted) return;
      setState(() {
        _submitting = false;
        _dialogError = e.message;
      });
    } catch (e) {
      if (!mounted) return;
      setState(() {
        _submitting = false;
        _dialogError = '联合确认失败：$e';
      });
    }
  }

  @override
  Widget build(BuildContext context) {
    final record = widget.record;
    return AlertDialog(
      shape: RoundedRectangleBorder(borderRadius: BorderRadius.circular(18)),
      title: const Row(
        children: [
          Icon(Icons.shield_outlined, color: PacerTheme.riskHigh, size: 22),
          SizedBox(width: 8),
          Expanded(
            child: Text(
              '第二复核人联合确认破窗',
              style: TextStyle(fontSize: 16, fontWeight: FontWeight.bold),
            ),
          ),
        ],
      ),
      content: SizedBox(
        width: 360,
        child: SingleChildScrollView(
          child: Column(
            mainAxisSize: MainAxisSize.min,
            crossAxisAlignment: CrossAxisAlignment.start,
            children: [
              Container(
                width: double.infinity,
                padding: const EdgeInsets.all(10),
                decoration: BoxDecoration(
                  color: const Color(0xFFFEF2F2),
                  borderRadius: BorderRadius.circular(10),
                  border: Border.all(color: const Color(0xFFFECACA)),
                ),
                child: Column(
                  crossAxisAlignment: CrossAxisAlignment.start,
                  children: [
                    Text(
                      '故障单：${record.incidentNo}  ·  实例：${record.instanceName}',
                      style: const TextStyle(
                        fontSize: 12.5,
                        fontWeight: FontWeight.bold,
                        color: Color(0xFF991B1B),
                      ),
                    ),
                    const SizedBox(height: 4),
                    Text(
                      '申请人：${record.displayApplicant}  ·  指定复核人：${record.displayCoApprover}',
                      style: const TextStyle(
                        fontSize: 11.5,
                        color: Color(0xFFB91C1C),
                      ),
                    ),
                    const SizedBox(height: 4),
                    Text(
                      '抢修原因：${record.reason}',
                      style: const TextStyle(
                        fontSize: 11.5,
                        color: Color(0xFF7F1D1D),
                      ),
                    ),
                  ],
                ),
              ),
              const SizedBox(height: 14),
              TextField(
                key: const Key('bg_confirm_code_field'),
                controller: _codeCtrl,
                enabled: !_submitting,
                keyboardType: TextInputType.number,
                maxLength: 6,
                inputFormatters: [FilteringTextInputFormatter.digitsOnly],
                style: const TextStyle(
                  fontSize: 18,
                  fontWeight: FontWeight.bold,
                  letterSpacing: 4,
                  fontFamily: 'monospace',
                ),
                decoration: const InputDecoration(
                  counterText: '',
                  labelText: '6 位一次性联合确认码（必填）',
                  hintText: '输入带外接收的 6 位确认码',
                  prefixIcon: Icon(Icons.key_outlined, size: 18),
                ),
              ),
              const SizedBox(height: 12),
              TextField(
                key: const Key('bg_confirm_totp_field'),
                controller: _totpCtrl,
                enabled: !_submitting,
                keyboardType: TextInputType.number,
                maxLength: 8,
                inputFormatters: [
                  FilteringTextInputFormatter.allow(RegExp(r'[0-9A-Za-z-]')),
                ],
                decoration: const InputDecoration(
                  counterText: '',
                  labelText: '2FA 动态口令（若已开启 2FA 请填写）',
                  hintText: '6 位动态验证码（选填）',
                  prefixIcon: Icon(Icons.phonelink_lock_outlined, size: 18),
                ),
              ),
              if (_dialogError != null) ...[
                const SizedBox(height: 10),
                Text(
                  _dialogError!,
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
      actions: [
        TextButton(
          onPressed: _submitting ? null : () => Navigator.of(context).pop(),
          child: const Text('取消'),
        ),
        ElevatedButton(
          key: const Key('bg_confirm_submit_button'),
          style: ElevatedButton.styleFrom(
            backgroundColor: PacerTheme.riskHigh,
          ),
          onPressed: _submitting ? null : _submit,
          child: Text(_submitting ? '激活中...' : '确认并激活破窗'),
        ),
      ],
    );
  }
}

class _BreakGlassPostReviewDialog extends StatefulWidget {
  final BreakGlassRecord record;
  final BreakGlassPostReviewHandler postReviewHandler;

  const _BreakGlassPostReviewDialog({
    required this.record,
    required this.postReviewHandler,
  });

  @override
  State<_BreakGlassPostReviewDialog> createState() =>
      _BreakGlassPostReviewDialogState();
}

class _BreakGlassPostReviewDialogState
    extends State<_BreakGlassPostReviewDialog> {
  final TextEditingController _rootCauseCtrl = TextEditingController();
  final TextEditingController _notesCtrl = TextEditingController();
  bool _verifiedOk = true;
  bool _submitting = false;
  String? _dialogError;

  @override
  void dispose() {
    _rootCauseCtrl.dispose();
    _notesCtrl.dispose();
    super.dispose();
  }

  Future<void> _submit() async {
    final rootCause = _rootCauseCtrl.text.trim();
    final notes = _notesCtrl.text.trim();
    if (rootCause.isEmpty) {
      setState(() => _dialogError = '请填写故障根因与改进措施');
      return;
    }
    if (notes.isEmpty) {
      setState(() => _dialogError = '请填写事后审计复核结论');
      return;
    }
    setState(() {
      _submitting = true;
      _dialogError = null;
    });
    try {
      final updated = await widget.postReviewHandler(
        widget.record.id,
        notes,
        rootCause,
        _verifiedOk,
      );
      if (!mounted) return;
      Navigator.of(context).pop(updated);
    } on ApiException catch (e) {
      if (!mounted) return;
      setState(() {
        _submitting = false;
        _dialogError = e.message;
      });
    } catch (e) {
      if (!mounted) return;
      setState(() {
        _submitting = false;
        _dialogError = '提交事后补审失败：$e';
      });
    }
  }

  @override
  Widget build(BuildContext context) {
    final record = widget.record;
    return AlertDialog(
      shape: RoundedRectangleBorder(borderRadius: BorderRadius.circular(18)),
      title: const Row(
        children: [
          Icon(Icons.fact_check_outlined,
              color: PacerTheme.primaryBlue, size: 22),
          SizedBox(width: 8),
          Expanded(
            child: Text(
              '24 小时强制事后复盘补审',
              style: TextStyle(fontSize: 16, fontWeight: FontWeight.bold),
            ),
          ),
        ],
      ),
      content: SizedBox(
        width: 360,
        child: SingleChildScrollView(
          child: Column(
            mainAxisSize: MainAxisSize.min,
            crossAxisAlignment: CrossAxisAlignment.start,
            children: [
              Container(
                width: double.infinity,
                padding: const EdgeInsets.all(10),
                decoration: BoxDecoration(
                  color: const Color(0xFFEFF6FF),
                  borderRadius: BorderRadius.circular(10),
                  border: Border.all(color: const Color(0xFFBFDBFE)),
                ),
                child: Text(
                  '故障单：${record.incidentNo} · 实例：${record.instanceName}\n'
                  '职责分离要求：须由非申请人（${record.displayApplicant} 以外的授权人员）完成复盘核验。',
                  style: const TextStyle(
                    fontSize: 11.5,
                    color: Color(0xFF1E40AF),
                    height: 1.4,
                  ),
                ),
              ),
              const SizedBox(height: 12),
              TextField(
                key: const Key('bg_review_root_cause_field'),
                controller: _rootCauseCtrl,
                enabled: !_submitting,
                maxLines: 3,
                decoration: const InputDecoration(
                  labelText: '故障根因与后续改进措施（必填）',
                  hintText: '例如：大促活动流量激增导致核心索引热点，后续拆分冷热归档表',
                  hintStyle: TextStyle(fontSize: 12),
                  alignLabelWithHint: true,
                ),
              ),
              const SizedBox(height: 12),
              TextField(
                key: const Key('bg_review_notes_field'),
                controller: _notesCtrl,
                enabled: !_submitting,
                maxLines: 3,
                decoration: const InputDecoration(
                  labelText: '事后审计复核结论（必填）',
                  hintText: '例如：已核对执行流水与影响行数，变更范围与故障单一致，无越权操作',
                  hintStyle: TextStyle(fontSize: 12),
                  alignLabelWithHint: true,
                ),
              ),
              const SizedBox(height: 8),
              SwitchListTile(
                key: const Key('bg_review_verified_switch'),
                contentPadding: EdgeInsets.zero,
                title: Text(
                  _verifiedOk ? '核验结果：变更合规通过' : '核验结果：存在风险待整改',
                  style: TextStyle(
                    fontSize: 13,
                    fontWeight: FontWeight.w600,
                    color: _verifiedOk
                        ? PacerTheme.riskLow
                        : PacerTheme.riskHigh,
                  ),
                ),
                subtitle: const Text(
                  '关闭开关将标记为“存在风险待整改”并同步记入审计台账',
                  style: TextStyle(fontSize: 11),
                ),
                value: _verifiedOk,
                onChanged: _submitting
                    ? null
                    : (val) => setState(() => _verifiedOk = val),
              ),
              if (_dialogError != null) ...[
                const SizedBox(height: 8),
                Text(
                  _dialogError!,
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
      actions: [
        TextButton(
          onPressed: _submitting ? null : () => Navigator.of(context).pop(),
          child: const Text('取消'),
        ),
        ElevatedButton(
          key: const Key('bg_review_submit_button'),
          onPressed: _submitting ? null : _submit,
          child: Text(_submitting ? '提交中...' : '提交复盘补审'),
        ),
      ],
    );
  }
}
