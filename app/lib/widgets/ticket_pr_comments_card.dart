import 'package:flutter/material.dart';
import 'package:flutter/services.dart';
import '../models/compliance_models.dart';
import '../services/api_service.dart';
import '../theme/pacer_theme.dart';

typedef ReviewCommentsLoader = Future<List<TicketReviewComment>> Function(
  String ticketId,
);
typedef ReviewCommentAdder = Future<TicketReviewComment> Function(
  String ticketId,
  int lineNumber,
  String content,
);
typedef ReviewCommentResolver = Future<TicketReviewComment> Function(
  String ticketId,
  int commentId,
  bool resolved,
);

/// 工单详情内嵌的 PR 风格 SQL 行级评审批注卡片
class TicketPrCommentsCard extends StatefulWidget {
  final String ticketId;
  final String sqlText;
  final bool readOnly;
  final List<TicketReviewComment>? offlineComments;
  final ValueChanged<List<TicketReviewComment>>? onCommentsLoaded;
  final ReviewCommentsLoader? loader;
  final ReviewCommentAdder? adder;
  final ReviewCommentResolver? resolver;

  const TicketPrCommentsCard({
    super.key,
    required this.ticketId,
    required this.sqlText,
    this.readOnly = false,
    this.offlineComments,
    this.onCommentsLoaded,
    this.loader,
    this.adder,
    this.resolver,
  });

  @override
  State<TicketPrCommentsCard> createState() => TicketPrCommentsCardState();
}

class TicketPrCommentsCardState extends State<TicketPrCommentsCard> {
  List<TicketReviewComment> _comments = [];
  bool _loading = true;
  String? _error;
  String _filter = 'ALL'; // ALL | OPEN | RESOLVED
  final Set<int> _resolvingIds = {};

  List<String> get _sqlLines {
    final normalized = widget.sqlText.replaceAll('\r\n', '\n');
    return normalized.split('\n');
  }

  @override
  void initState() {
    super.initState();
    loadComments();
  }

  @override
  void didUpdateWidget(covariant TicketPrCommentsCard oldWidget) {
    super.didUpdateWidget(oldWidget);
    if (oldWidget.ticketId != widget.ticketId ||
        oldWidget.readOnly != widget.readOnly ||
        oldWidget.offlineComments != widget.offlineComments) {
      loadComments();
    }
  }

  Future<void> loadComments() async {
    if (widget.readOnly) {
      setState(() {
        _comments = List<TicketReviewComment>.from(
          widget.offlineComments ?? const [],
        );
        _loading = false;
        _error = null;
      });
      return;
    }
    setState(() {
      _loading = true;
      _error = null;
    });
    try {
      final loader = widget.loader ?? ApiService().fetchTicketReviewComments;
      final list = await loader(widget.ticketId);
      if (!mounted) return;
      setState(() {
        _comments = list;
        _loading = false;
      });
      widget.onCommentsLoaded?.call(list);
    } catch (e) {
      if (!mounted) return;
      if (widget.offlineComments != null && widget.offlineComments!.isNotEmpty) {
        setState(() {
          _comments = List<TicketReviewComment>.from(widget.offlineComments!);
          _loading = false;
          _error = null;
        });
        return;
      }
      setState(() {
        _loading = false;
        _error = '暂未加载到行级批注（$e）';
      });
    }
  }

  /// 允许父组件在点击 SQL 行号时直接唤起“添加行级批注”弹窗
  Future<void> openAddCommentDialog({int? initialLine}) async {
    if (widget.readOnly) return;
    final totalLines = _sqlLines.isEmpty ? 1 : _sqlLines.length;
    final safeInitial =
        (initialLine != null && initialLine >= 1) ? initialLine : 1;
    final created = await showDialog<TicketReviewComment>(
      context: context,
      builder: (_) => _AddPrCommentDialog(
        ticketId: widget.ticketId,
        initialLine: safeInitial,
        totalLines: totalLines,
        snippetLookup: _snippetForLine,
        adder: widget.adder ?? ApiService().addTicketReviewComment,
      ),
    );
    if (!mounted || created == null) return;
    setState(() {
      _comments = [..._comments, created];
    });
    ScaffoldMessenger.of(context).showSnackBar(
      SnackBar(
        content: Text('已添加 ${created.lineBadge} 行级评审批注'),
        backgroundColor: PacerTheme.riskLow,
      ),
    );
  }

  Future<void> _toggleResolve(TicketReviewComment comment) async {
    if (widget.readOnly || _resolvingIds.contains(comment.id)) return;
    setState(() => _resolvingIds.add(comment.id));
    final targetResolved = !comment.isResolved;
    try {
      final resolver =
          widget.resolver ?? ApiService().resolveTicketReviewComment;
      final updated =
          await resolver(widget.ticketId, comment.id, targetResolved);
      if (!mounted) return;
      setState(() {
        _comments = _comments
            .map((item) => item.id == updated.id ? updated : item)
            .toList();
      });
      ScaffoldMessenger.of(context).showSnackBar(
        SnackBar(
          content: Text(
            updated.isResolved
                ? '已将 ${updated.lineBadge} 批注标记为已解决'
                : '已重新打开 ${updated.lineBadge} 批注',
          ),
        ),
      );
    } catch (e) {
      if (!mounted) return;
      ScaffoldMessenger.of(context).showSnackBar(
        SnackBar(
          content: Text('更新批注状态失败：$e'),
          backgroundColor: PacerTheme.riskHigh,
        ),
      );
    } finally {
      if (mounted) {
        setState(() => _resolvingIds.remove(comment.id));
      }
    }
  }

  String? _snippetForLine(int lineNumber) {
    final lines = _sqlLines;
    if (lineNumber < 1 || lineNumber > lines.length) return null;
    final line = lines[lineNumber - 1].trim();
    return line.isEmpty ? null : line;
  }

  @override
  Widget build(BuildContext context) {
    final openCount = _comments.where((c) => !c.isResolved).length;
    final resolvedCount = _comments.where((c) => c.isResolved).length;
    final filtered = _comments.where((c) {
      if (_filter == 'OPEN') return !c.isResolved;
      if (_filter == 'RESOLVED') return c.isResolved;
      return true;
    }).toList()
      ..sort((a, b) {
        if (a.isResolved != b.isResolved) {
          return a.isResolved ? 1 : -1;
        }
        return a.lineNumber.compareTo(b.lineNumber);
      });

    return Container(
      margin: const EdgeInsets.fromLTRB(12, 12, 12, 16),
      padding: const EdgeInsets.all(14),
      decoration: BoxDecoration(
        color: Theme.of(context).colorScheme.surface,
        borderRadius: BorderRadius.circular(14),
        border: Border.all(color: const Color(0xFFE2E8F0)),
      ),
      child: Column(
        crossAxisAlignment: CrossAxisAlignment.start,
        children: [
          Row(
            children: [
              const Icon(
                Icons.rate_review_outlined,
                size: 18,
                color: PacerTheme.primaryBlue,
              ),
              const SizedBox(width: 6),
              const Expanded(
                child: Text(
                  'SQL 行级评审批注',
                  style: TextStyle(
                    fontSize: 14,
                    fontWeight: FontWeight.bold,
                    color: Color(0xFF0F172A),
                  ),
                ),
              ),
              IconButton(
                tooltip: '刷新批注',
                visualDensity: VisualDensity.compact,
                icon: const Icon(Icons.refresh, size: 18),
                onPressed: _loading ? null : loadComments,
              ),
              FilledButton.tonalIcon(
                key: const Key('pr_comment_add_button'),
                style: FilledButton.styleFrom(
                  padding:
                      const EdgeInsets.symmetric(horizontal: 10, vertical: 6),
                  visualDensity: VisualDensity.compact,
                ),
                onPressed: widget.readOnly ? null : () => openAddCommentDialog(),
                icon: const Icon(Icons.add_comment_outlined, size: 15),
                label: Text(
                  widget.readOnly ? '离线只读' : '添加行级批注',
                  style: const TextStyle(fontSize: 12, fontWeight: FontWeight.w600),
                ),
              ),
            ],
          ),
          const SizedBox(height: 8),
          Wrap(
            spacing: 8,
            runSpacing: 6,
            children: [
              _buildFilterChip('全部 (${_comments.length})', 'ALL'),
              _buildFilterChip('待处理 ($openCount)', 'OPEN',
                  accent: PacerTheme.riskMedium),
              _buildFilterChip('已解决 ($resolvedCount)', 'RESOLVED',
                  accent: PacerTheme.riskLow),
            ],
          ),
          const SizedBox(height: 12),
          if (_loading)
            const Padding(
              padding: EdgeInsets.symmetric(vertical: 16),
              child: Center(
                child: SizedBox(
                  width: 22,
                  height: 22,
                  child: CircularProgressIndicator(strokeWidth: 2),
                ),
              ),
            )
          else if (_error != null)
            Container(
              width: double.infinity,
              padding: const EdgeInsets.all(12),
              decoration: BoxDecoration(
                color: const Color(0xFFF8FAFC),
                borderRadius: BorderRadius.circular(10),
                border: Border.all(color: const Color(0xFFE2E8F0)),
              ),
              child: Row(
                children: [
                  const Icon(Icons.cloud_off_outlined,
                      size: 16, color: Color(0xFF64748B)),
                  const SizedBox(width: 8),
                  Expanded(
                    child: Text(
                      _error!,
                      style: const TextStyle(
                          fontSize: 12, color: Color(0xFF64748B)),
                    ),
                  ),
                  TextButton(
                    onPressed: loadComments,
                    child: const Text('重试', style: TextStyle(fontSize: 12)),
                  ),
                ],
              ),
            )
          else if (filtered.isEmpty)
            Container(
              width: double.infinity,
              padding: const EdgeInsets.symmetric(vertical: 18, horizontal: 12),
              decoration: BoxDecoration(
                color: const Color(0xFFF8FAFC),
                borderRadius: BorderRadius.circular(10),
                border: Border.all(color: const Color(0xFFE2E8F0)),
              ),
              child: const Column(
                children: [
                  Icon(Icons.forum_outlined, size: 28, color: Color(0xFF94A3B8)),
                  SizedBox(height: 6),
                  Text(
                    '暂无行级评审批注',
                    style: TextStyle(
                      fontSize: 13,
                      fontWeight: FontWeight.w600,
                      color: Color(0xFF475569),
                    ),
                  ),
                  SizedBox(height: 2),
                  Text(
                    '可点击上方“添加行级批注”或轻点 SQL 行号发起逐行评审',
                    style: TextStyle(fontSize: 11.5, color: Color(0xFF94A3B8)),
                    textAlign: TextAlign.center,
                  ),
                ],
              ),
            )
          else
            ...filtered.map(_buildCommentTile),
        ],
      ),
    );
  }

  Widget _buildFilterChip(String label, String value, {Color? accent}) {
    final selected = _filter == value;
    final color = accent ?? PacerTheme.primaryBlue;
    return InkWell(
      onTap: () => setState(() => _filter = value),
      borderRadius: BorderRadius.circular(12),
      child: Container(
        padding: const EdgeInsets.symmetric(horizontal: 10, vertical: 4),
        decoration: BoxDecoration(
          color: selected
              ? color.withValues(alpha: 0.12)
              : const Color(0xFFF1F5F9),
          borderRadius: BorderRadius.circular(12),
          border: Border.all(
            color: selected ? color : const Color(0xFFE2E8F0),
          ),
        ),
        child: Text(
          label,
          style: TextStyle(
            fontSize: 11.5,
            fontWeight: selected ? FontWeight.bold : FontWeight.w500,
            color: selected ? color : const Color(0xFF475569),
          ),
        ),
      ),
    );
  }

  Widget _buildCommentTile(TicketReviewComment comment) {
    final isBusy = _resolvingIds.contains(comment.id);
    final statusColor =
        comment.isResolved ? PacerTheme.riskLow : PacerTheme.riskMedium;
    final snippet = _snippetForLine(comment.lineNumber);

    return Container(
      margin: const EdgeInsets.only(bottom: 10),
      padding: const EdgeInsets.all(12),
      decoration: BoxDecoration(
        color: comment.isResolved
            ? const Color(0xFFF8FAFC)
            : const Color(0xFFFFFFFF),
        borderRadius: BorderRadius.circular(10),
        border: Border.all(
          color: comment.isResolved
              ? const Color(0xFFE2E8F0)
              : const Color(0xFFBFDBFE),
        ),
      ),
      child: Column(
        crossAxisAlignment: CrossAxisAlignment.start,
        children: [
          Row(
            children: [
              Container(
                padding:
                    const EdgeInsets.symmetric(horizontal: 7, vertical: 2.5),
                decoration: BoxDecoration(
                  color: PacerTheme.primaryBlue.withValues(alpha: 0.12),
                  borderRadius: BorderRadius.circular(6),
                ),
                child: Text(
                  comment.lineBadge,
                  style: const TextStyle(
                    fontFamily: 'monospace',
                    fontSize: 11.5,
                    fontWeight: FontWeight.bold,
                    color: PacerTheme.primaryBlue,
                  ),
                ),
              ),
              const SizedBox(width: 8),
              Expanded(
                child: Text(
                  comment.displayAuthor,
                  style: const TextStyle(
                    fontSize: 12.5,
                    fontWeight: FontWeight.w600,
                    color: Color(0xFF1E293B),
                  ),
                  overflow: TextOverflow.ellipsis,
                ),
              ),
              Container(
                padding:
                    const EdgeInsets.symmetric(horizontal: 7, vertical: 2),
                decoration: BoxDecoration(
                  color: statusColor.withValues(alpha: 0.12),
                  borderRadius: BorderRadius.circular(10),
                ),
                child: Text(
                  comment.statusLabel,
                  style: TextStyle(
                    fontSize: 11,
                    fontWeight: FontWeight.bold,
                    color: statusColor,
                  ),
                ),
              ),
            ],
          ),
          if (snippet != null && snippet.isNotEmpty) ...[
            const SizedBox(height: 6),
            Container(
              width: double.infinity,
              padding: const EdgeInsets.symmetric(horizontal: 8, vertical: 5),
              decoration: BoxDecoration(
                color: const Color(0xFF0F172A),
                borderRadius: BorderRadius.circular(6),
              ),
              child: Text(
                snippet,
                maxLines: 1,
                overflow: TextOverflow.ellipsis,
                style: const TextStyle(
                  fontFamily: 'monospace',
                  fontSize: 11,
                  color: Color(0xFFCBD5E1),
                ),
              ),
            ),
          ],
          const SizedBox(height: 8),
          Text(
            comment.content,
            style: TextStyle(
              fontSize: 13,
              height: 1.4,
              color: comment.isResolved
                  ? const Color(0xFF64748B)
                  : const Color(0xFF0F172A),
              decoration:
                  comment.isResolved ? TextDecoration.lineThrough : null,
            ),
          ),
          const SizedBox(height: 8),
          Row(
            children: [
              Expanded(
                child: Text(
                  comment.isResolved && (comment.resolvedBy?.isNotEmpty ?? false)
                      ? '已由 ${comment.resolvedBy} 标记解决'
                      : (comment.createdAt != null
                          ? formatCompactTimestamp(comment.createdAt)
                          : '评审讨论中'),
                  style:
                      const TextStyle(fontSize: 11, color: Color(0xFF94A3B8)),
                  overflow: TextOverflow.ellipsis,
                ),
              ),
              TextButton.icon(
                key: Key('pr_comment_resolve_${comment.id}'),
                style: TextButton.styleFrom(
                  visualDensity: VisualDensity.compact,
                  padding:
                      const EdgeInsets.symmetric(horizontal: 8, vertical: 4),
                  foregroundColor: comment.isResolved
                      ? PacerTheme.riskMedium
                      : PacerTheme.riskLow,
                ),
                onPressed:
                    (isBusy || widget.readOnly) ? null : () => _toggleResolve(comment),
                icon: isBusy
                    ? const SizedBox(
                        width: 13,
                        height: 13,
                        child: CircularProgressIndicator(strokeWidth: 2),
                      )
                    : Icon(
                        comment.isResolved
                            ? Icons.replay_outlined
                            : Icons.check_circle_outline,
                        size: 15,
                      ),
                label: Text(
                  comment.isResolved ? '重新打开' : '标记已解决',
                  style: const TextStyle(
                      fontSize: 12, fontWeight: FontWeight.w600),
                ),
              ),
            ],
          ),
        ],
      ),
    );
  }
}

class _AddPrCommentDialog extends StatefulWidget {
  final String ticketId;
  final int initialLine;
  final int totalLines;
  final String? Function(int lineNumber) snippetLookup;
  final ReviewCommentAdder adder;

  const _AddPrCommentDialog({
    required this.ticketId,
    required this.initialLine,
    required this.totalLines,
    required this.snippetLookup,
    required this.adder,
  });

  @override
  State<_AddPrCommentDialog> createState() => _AddPrCommentDialogState();
}

class _AddPrCommentDialogState extends State<_AddPrCommentDialog> {
  late final TextEditingController _lineCtrl;
  final TextEditingController _contentCtrl = TextEditingController();
  bool _submitting = false;
  String? _dialogError;

  @override
  void initState() {
    super.initState();
    _lineCtrl = TextEditingController(text: '${widget.initialLine}');
  }

  @override
  void dispose() {
    _lineCtrl.dispose();
    _contentCtrl.dispose();
    super.dispose();
  }

  Future<void> _submit() async {
    final lineNum = int.tryParse(_lineCtrl.text.trim());
    final text = _contentCtrl.text.trim();
    if (lineNum == null || lineNum < 1) {
      setState(() => _dialogError = '请输入有效的正整数行号');
      return;
    }
    if (text.isEmpty) {
      setState(() => _dialogError = '请填写具体的评审意见后再提交');
      return;
    }
    setState(() {
      _submitting = true;
      _dialogError = null;
    });
    try {
      final created = await widget.adder(widget.ticketId, lineNum, text);
      if (!mounted) return;
      Navigator.of(context).pop(created);
    } catch (e) {
      if (!mounted) return;
      setState(() {
        _submitting = false;
        _dialogError = '提交批注失败：$e';
      });
    }
  }

  @override
  Widget build(BuildContext context) {
    final parsedLine = int.tryParse(_lineCtrl.text.trim()) ?? widget.initialLine;
    final snippet = widget.snippetLookup(parsedLine);
    return AlertDialog(
      shape: RoundedRectangleBorder(borderRadius: BorderRadius.circular(16)),
      title: const Row(
        children: [
          Icon(Icons.add_comment_outlined,
              size: 20, color: PacerTheme.primaryBlue),
          SizedBox(width: 8),
          Text(
            '添加行级批注',
            style: TextStyle(fontSize: 16, fontWeight: FontWeight.bold),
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
              TextField(
                key: const Key('pr_comment_line_field'),
                controller: _lineCtrl,
                enabled: !_submitting,
                keyboardType: TextInputType.number,
                inputFormatters: [FilteringTextInputFormatter.digitsOnly],
                onChanged: (_) => setState(() => _dialogError = null),
                decoration: InputDecoration(
                  labelText: '目标 SQL 行号 (1 - ${widget.totalLines})',
                  prefixText: 'L',
                  isDense: true,
                ),
              ),
              if (snippet != null && snippet.isNotEmpty) ...[
                const SizedBox(height: 8),
                Container(
                  width: double.infinity,
                  padding: const EdgeInsets.symmetric(
                    horizontal: 10,
                    vertical: 8,
                  ),
                  decoration: BoxDecoration(
                    color: const Color(0xFF0F172A),
                    borderRadius: BorderRadius.circular(8),
                  ),
                  child: Text(
                    '${formatCommentLineBadge(parsedLine)}  $snippet',
                    maxLines: 2,
                    overflow: TextOverflow.ellipsis,
                    style: const TextStyle(
                      fontFamily: 'monospace',
                      fontSize: 11.5,
                      color: Color(0xFFE2E8F0),
                    ),
                  ),
                ),
              ],
              const SizedBox(height: 12),
              TextField(
                key: const Key('pr_comment_content_field'),
                controller: _contentCtrl,
                enabled: !_submitting,
                maxLines: 4,
                onChanged: (_) {
                  if (_dialogError != null) {
                    setState(() => _dialogError = null);
                  }
                },
                decoration: const InputDecoration(
                  labelText: '评审意见 / 风险批注',
                  hintText: '例如：请确认该字段索引覆盖情况，避免回表扫描过多行',
                  hintStyle: TextStyle(fontSize: 12),
                  alignLabelWithHint: true,
                ),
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
          key: const Key('pr_comment_submit_button'),
          onPressed: _submitting ? null : _submit,
          child: Text(_submitting ? '提交中...' : '提交批注'),
        ),
      ],
    );
  }
}
