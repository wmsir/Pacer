package com.wmdb.service;

import com.alibaba.druid.DbType;
import com.alibaba.druid.sql.SQLUtils;
import com.alibaba.druid.sql.ast.SQLStatement;
import com.alibaba.druid.sql.ast.statement.SQLDDLStatement;
import com.alibaba.druid.sql.ast.statement.SQLDeleteStatement;
import com.alibaba.druid.sql.ast.statement.SQLInsertStatement;
import com.alibaba.druid.sql.ast.statement.SQLMergeStatement;
import com.alibaba.druid.sql.ast.statement.SQLReplaceStatement;
import com.alibaba.druid.sql.ast.statement.SQLTruncateStatement;
import com.alibaba.druid.sql.ast.statement.SQLUpdateStatement;
import com.baomidou.mybatisplus.core.conditions.query.QueryWrapper;
import com.wmdb.config.TenantContextHolder;
import com.wmdb.exception.BusinessException;
import com.wmdb.mapper.DbInstanceMapper;
import com.wmdb.mapper.SqlTicketDetailMapper;
import com.wmdb.mapper.SqlTicketMapper;
import com.wmdb.mapper.TicketChainLinkMapper;
import com.wmdb.mapper.TicketReviewCommentMapper;
import com.wmdb.mapper.TicketSqlRevisionMapper;
import com.wmdb.model.DbInstance;
import com.wmdb.model.SqlTicket;
import com.wmdb.model.SqlTicketDetail;
import com.wmdb.model.SysUser;
import com.wmdb.model.TicketChainLink;
import com.wmdb.model.TicketReviewComment;
import com.wmdb.model.TicketSqlRevision;
import com.wmdb.security.JdbcUrlSecurityValidator;
import com.wmdb.utils.SqlSplitUtils;
import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.annotation.Lazy;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.*;

/**
 * 工单协作评审、SQL 版本快照与逐行 Diff、DDL+DML 事务边界拆分及跨环境一键晋级服务
 */
@Slf4j
@Service
public class TicketCollaborationService {

    private static final int MAX_COMMENT_LENGTH = 4000;
    private static final int MAX_LCS_CELLS = 2_000_000;
    private static final Set<String> PROMOTABLE_STATUSES = Set.of("EXECUTED", "APPROVED");
    private static final Set<String> INLINE_REVISABLE_STATUSES = Set.of("AUDITING", "PENDING_APPROVAL");
    private static final Set<String> RESUBMITTABLE_STATUSES = Set.of("REJECTED", "TERMINATED", "FAILED");

    private final TicketReviewCommentMapper reviewCommentMapper;
    private final TicketSqlRevisionMapper sqlRevisionMapper;
    private final TicketChainLinkMapper chainLinkMapper;
    private final SqlTicketMapper sqlTicketMapper;
    private final SqlTicketDetailMapper sqlTicketDetailMapper;
    private final DbInstanceMapper dbInstanceMapper;
    private final DbInstanceService dbInstanceService;
    private final UserDisplayNameService userDisplayNameService;
    private final TicketService ticketService;

    @Autowired(required = false)
    private SqlAuditRuleEngine sqlAuditRuleEngine;

    @Autowired(required = false)
    private RealtimeEventBus realtimeEventBus;

    public TicketCollaborationService(TicketReviewCommentMapper reviewCommentMapper,
                                      TicketSqlRevisionMapper sqlRevisionMapper,
                                      TicketChainLinkMapper chainLinkMapper,
                                      SqlTicketMapper sqlTicketMapper,
                                      SqlTicketDetailMapper sqlTicketDetailMapper,
                                      DbInstanceMapper dbInstanceMapper,
                                      DbInstanceService dbInstanceService,
                                      UserDisplayNameService userDisplayNameService,
                                      @Lazy TicketService ticketService) {
        this.reviewCommentMapper = reviewCommentMapper;
        this.sqlRevisionMapper = sqlRevisionMapper;
        this.chainLinkMapper = chainLinkMapper;
        this.sqlTicketMapper = sqlTicketMapper;
        this.sqlTicketDetailMapper = sqlTicketDetailMapper;
        this.dbInstanceMapper = dbInstanceMapper;
        this.dbInstanceService = dbInstanceService;
        this.userDisplayNameService = userDisplayNameService;
        this.ticketService = ticketService;
    }

    // =========================================================================
    // 1. PR 风格 SQL 逐行评审批注
    // =========================================================================

    public List<TicketReviewComment> listComments(Long ticketId) {
        if (ticketId == null) {
            return Collections.emptyList();
        }
        List<TicketReviewComment> list = reviewCommentMapper.selectList(
                new QueryWrapper<TicketReviewComment>()
                        .eq("ticket_id", ticketId)
                        .orderByAsc("revision_no", "line_number", "id"));
        return list != null ? list : Collections.emptyList();
    }

    public List<TicketReviewComment> listComments(Long ticketId, SysUser user) {
        requireTicketReadable(ticketId, user);
        return listComments(ticketId);
    }

    @Transactional(rollbackFor = Exception.class)
    public TicketReviewComment addComment(Long ticketId, SysUser user, Integer lineNumber,
                                          Integer endLineNumber, Integer revisionNo, String content) {
        if (user == null) {
            throw new BusinessException("A0220", "未登录或登录凭据已过期");
        }
        requireTicketReadable(ticketId, user);

        if (content == null || content.trim().isEmpty()) {
            throw new BusinessException("A0400", "评审批注内容不能为空");
        }
        String safeContent = content.trim();
        if (safeContent.length() > MAX_COMMENT_LENGTH) {
            throw new BusinessException("A0400", "单条评审批注内容不能超过 " + MAX_COMMENT_LENGTH + " 个字符");
        }

        int startLine = (lineNumber != null && lineNumber > 0) ? lineNumber : 1;
        Integer endLine = (endLineNumber != null && endLineNumber >= startLine) ? endLineNumber : startLine;
        int resolvedRev = (revisionNo != null && revisionNo > 0) ? revisionNo : resolveLatestRevisionNo(ticketId);

        String authorName = resolveUserDisplayName(user);
        Date now = new Date();
        TicketReviewComment comment = TicketReviewComment.builder()
                .tenantId(currentTenant())
                .ticketId(ticketId)
                .revisionNo(resolvedRev)
                .lineNumber(startLine)
                .endLineNumber(endLine)
                .authorUsername(user.getUsername())
                .authorName(authorName)
                .content(safeContent)
                .status("OPEN")
                .createdAt(now)
                .updatedAt(now)
                .build();
        reviewCommentMapper.insert(comment);

        String lineDesc = Objects.equals(startLine, endLine) ? ("第 " + startLine + " 行") : ("第 " + startLine + "-" + endLine + " 行");
        String logMsg = "在 v" + resolvedRev + " " + lineDesc + " 添加评审批注：" + previewText(safeContent, 120);
        appendTicketLogSafe(ticketId, user.getUsername(), authorName, "REVIEW_COMMENT", "SQL 协同评审", logMsg);
        emitTicketLogEvent(ticketId, "REVIEW_COMMENT", authorName, logMsg);
        return comment;
    }

    @Transactional(rollbackFor = Exception.class)
    public TicketReviewComment resolveComment(Long ticketId, Long commentId, SysUser user, boolean resolved) {
        if (user == null) {
            throw new BusinessException("A0220", "未登录或登录凭据已过期");
        }
        requireTicketReadable(ticketId, user);
        if (commentId == null) {
            throw new BusinessException("A0400", "评审批注 ID 不能为空");
        }
        TicketReviewComment existing = reviewCommentMapper.selectById(commentId);
        if (existing == null || !Objects.equals(existing.getTicketId(), ticketId)) {
            throw new BusinessException("A0404", "指定的评审批注不存在");
        }

        Date now = new Date();
        existing.setStatus(resolved ? "RESOLVED" : "OPEN");
        existing.setResolvedBy(resolved ? user.getUsername() : null);
        existing.setResolvedAt(resolved ? now : null);
        existing.setUpdatedAt(now);
        reviewCommentMapper.updateById(existing);

        String authorName = resolveUserDisplayName(user);
        String msg = (resolved ? "已将第 " : "已重新打开第 ") + existing.getLineNumber() + " 行评审批注";
        emitTicketLogEvent(ticketId, resolved ? "COMMENT_RESOLVED" : "COMMENT_REOPENED", authorName, msg);
        return existing;
    }

    // =========================================================================
    // 2. SQL 版本快照、LCS 逐行 Diff 与修订重提
    // =========================================================================

    @Transactional(rollbackFor = Exception.class)
    public TicketSqlRevision recordRevision(Long ticketId, String sqlText, String rollbackSqlText,
                                            String summary, String authorUsername, String authorName) {
        if (ticketId == null) {
            throw new BusinessException("A0400", "工单 ID 不能为空");
        }
        String normalizedSql = sqlText != null ? sqlText : "";
        int nextRev = resolveLatestRevisionNoInternal(ticketId) + 1;
        String sha256 = sha256Hex(normalizedSql);

        TicketSqlRevision rev = TicketSqlRevision.builder()
                .tenantId(currentTenant())
                .ticketId(ticketId)
                .revisionNo(nextRev)
                .sqlText(normalizedSql)
                .rollbackSqlText(rollbackSqlText)
                .sqlSha256(sha256)
                .summary(summary != null && !summary.isBlank()
                        ? truncate(summary.trim(), 500)
                        : (nextRev == 1 ? "工单初始提交版本" : "修订版本 v" + nextRev))
                .authorUsername(authorUsername != null && !authorUsername.isBlank() ? authorUsername.trim() : "system")
                .authorName(authorName != null && !authorName.isBlank() ? authorName.trim() : authorUsername)
                .createdAt(new Date())
                .build();
        sqlRevisionMapper.insert(rev);
        return rev;
    }

    public List<TicketSqlRevision> listRevisions(Long ticketId) {
        if (ticketId == null) {
            return Collections.emptyList();
        }
        List<TicketSqlRevision> list = sqlRevisionMapper.selectList(
                new QueryWrapper<TicketSqlRevision>()
                        .eq("ticket_id", ticketId)
                        .orderByAsc("revision_no", "id"));
        if (list != null && !list.isEmpty()) {
            return list;
        }
        // 兼容历史工单：尚未落库 revision 时，从工单当前 SQL 明细动态合成只读 v1 快照
        SqlTicketDetail detail = sqlTicketDetailMapper != null
                ? sqlTicketDetailMapper.selectOne(new QueryWrapper<SqlTicketDetail>().eq("ticket_id", ticketId).last("LIMIT 1"))
                : null;
        if (detail == null || detail.getSqlText() == null) {
            return Collections.emptyList();
        }
        SqlTicket ticket = sqlTicketMapper != null ? sqlTicketMapper.selectById(ticketId) : null;
        TicketSqlRevision synthetic = TicketSqlRevision.builder()
                .id(0L)
                .tenantId(currentTenant())
                .ticketId(ticketId)
                .revisionNo(1)
                .sqlText(detail.getSqlText())
                .rollbackSqlText(detail.getRollbackSqlText())
                .sqlSha256(sha256Hex(detail.getSqlText()))
                .summary("初始提交版本")
                .authorUsername(ticket != null ? ticket.getApplicantIdCard() : "unknown")
                .authorName(ticket != null ? ticket.getApplicantName() : "申请人")
                .createdAt(new Date())
                .build();
        return List.of(synthetic);
    }

    public List<TicketSqlRevision> listRevisions(Long ticketId, SysUser user) {
        requireTicketReadable(ticketId, user);
        return listRevisions(ticketId);
    }

    public SqlRevisionDiffDTO diffRevisions(Long ticketId, Integer fromRev, Integer toRev) {
        List<TicketSqlRevision> revisions = listRevisions(ticketId);
        if (revisions.isEmpty()) {
            return SqlRevisionDiffDTO.builder()
                    .fromRevision(fromRev != null ? fromRev : 0)
                    .toRevision(toRev != null ? toRev : 0)
                    .lines(Collections.emptyList())
                    .addedCount(0)
                    .removedCount(0)
                    .unchangedCount(0)
                    .build();
        }
        Map<Integer, TicketSqlRevision> byRev = new LinkedHashMap<>();
        int maxRev = 1;
        for (TicketSqlRevision r : revisions) {
            int rn = r.getRevisionNo() != null ? r.getRevisionNo() : 1;
            byRev.put(rn, r);
            if (rn > maxRev) maxRev = rn;
        }

        int resolvedTo = (toRev != null && toRev > 0) ? toRev : maxRev;
        int resolvedFrom = (fromRev != null && fromRev >= 0) ? fromRev : (resolvedTo > 1 ? resolvedTo - 1 : 1);

        TicketSqlRevision targetRev = byRev.get(resolvedTo);
        if (targetRev == null) {
            throw new BusinessException("A0404", "目标 SQL 版本 v" + resolvedTo + " 不存在");
        }
        String oldSql;
        if (resolvedFrom == 0) {
            oldSql = "";
        } else {
            TicketSqlRevision baseRev = byRev.get(resolvedFrom);
            if (baseRev == null) {
                throw new BusinessException("A0404", "基线 SQL 版本 v" + resolvedFrom + " 不存在");
            }
            oldSql = baseRev.getSqlText() != null ? baseRev.getSqlText() : "";
        }
        String newSql = targetRev.getSqlText() != null ? targetRev.getSqlText() : "";

        SqlRevisionDiffDTO diff = computeLineDiff(oldSql, newSql);
        diff.setFromRevision(resolvedFrom);
        diff.setToRevision(resolvedTo);
        return diff;
    }

    public SqlRevisionDiffDTO diffRevisions(Long ticketId, SysUser user, Integer fromRev, Integer toRev) {
        requireTicketReadable(ticketId, user);
        return diffRevisions(ticketId, fromRev, toRev);
    }

    /**
     * 纯函数逐行 LCS Diff 算法（零外部依赖，支持大脚本安全降级防 OOM）
     */
    public static SqlRevisionDiffDTO computeLineDiff(String oldSql, String newSql) {
        List<String> oldLines = splitLines(oldSql);
        List<String> newLines = splitLines(newSql);

        int oldSize = oldLines.size();
        int newSize = newLines.size();

        int prefix = 0;
        while (prefix < oldSize && prefix < newSize && oldLines.get(prefix).equals(newLines.get(prefix))) {
            prefix++;
        }

        int suffix = 0;
        while (suffix < (oldSize - prefix) && suffix < (newSize - prefix)
                && oldLines.get(oldSize - 1 - suffix).equals(newLines.get(newSize - 1 - suffix))) {
            suffix++;
        }

        List<DiffLine> result = new ArrayList<>(Math.max(oldSize, newSize) + 16);
        int added = 0;
        int removed = 0;
        int unchanged = 0;

        // 1. 公共前缀
        for (int i = 0; i < prefix; i++) {
            result.add(new DiffLine("CONTEXT", i + 1, i + 1, oldLines.get(i)));
            unchanged++;
        }

        // 2. 中间差异区间
        List<String> midOld = oldLines.subList(prefix, oldSize - suffix);
        List<String> midNew = newLines.subList(prefix, newSize - suffix);
        int m = midOld.size();
        int n = midNew.size();

        if (m == 0) {
            for (int j = 0; j < n; j++) {
                result.add(new DiffLine("ADDED", null, prefix + j + 1, midNew.get(j)));
                added++;
            }
        } else if (n == 0) {
            for (int i = 0; i < m; i++) {
                result.add(new DiffLine("REMOVED", prefix + i + 1, null, midOld.get(i)));
                removed++;
            }
        } else if ((long) m * (long) n <= MAX_LCS_CELLS) {
            int[][] dp = new int[m + 1][n + 1];
            for (int i = m - 1; i >= 0; i--) {
                String oi = midOld.get(i);
                for (int j = n - 1; j >= 0; j--) {
                    if (oi.equals(midNew.get(j))) {
                        dp[i][j] = dp[i + 1][j + 1] + 1;
                    } else {
                        dp[i][j] = Math.max(dp[i + 1][j], dp[i][j + 1]);
                    }
                }
            }
            int i = 0;
            int j = 0;
            while (i < m && j < n) {
                if (midOld.get(i).equals(midNew.get(j))) {
                    result.add(new DiffLine("CONTEXT", prefix + i + 1, prefix + j + 1, midOld.get(i)));
                    unchanged++;
                    i++;
                    j++;
                } else if (dp[i + 1][j] >= dp[i][j + 1]) {
                    result.add(new DiffLine("REMOVED", prefix + i + 1, null, midOld.get(i)));
                    removed++;
                    i++;
                } else {
                    result.add(new DiffLine("ADDED", null, prefix + j + 1, midNew.get(j)));
                    added++;
                    j++;
                }
            }
            while (i < m) {
                result.add(new DiffLine("REMOVED", prefix + i + 1, null, midOld.get(i)));
                removed++;
                i++;
            }
            while (j < n) {
                result.add(new DiffLine("ADDED", null, prefix + j + 1, midNew.get(j)));
                added++;
                j++;
            }
        } else {
            // 超大脚本安全降级，避免 DP 矩阵内存膨胀
            for (int i = 0; i < m; i++) {
                result.add(new DiffLine("REMOVED", prefix + i + 1, null, midOld.get(i)));
                removed++;
            }
            for (int j = 0; j < n; j++) {
                result.add(new DiffLine("ADDED", null, prefix + j + 1, midNew.get(j)));
                added++;
            }
        }

        // 3. 公共后缀
        int oldSuffixStart = oldSize - suffix;
        int newSuffixStart = newSize - suffix;
        for (int k = 0; k < suffix; k++) {
            result.add(new DiffLine("CONTEXT", oldSuffixStart + k + 1, newSuffixStart + k + 1, oldLines.get(oldSuffixStart + k)));
            unchanged++;
        }

        return SqlRevisionDiffDTO.builder()
                .lines(result)
                .addedCount(added)
                .removedCount(removed)
                .unchangedCount(unchanged)
                .build();
    }

    /**
     * 在评审意见基础上在线修订 SQL 并生成新版本快照（支持审批中修订与驳回后重提）
     */
    @Transactional(rollbackFor = Exception.class)
    public Map<String, Object> resubmitSql(Long ticketId, SysUser user, String sqlText,
                                           String rollbackSqlText, String summary) {
        if (user == null) {
            throw new BusinessException("A0220", "未登录或登录凭据已过期");
        }
        if (sqlText == null || sqlText.trim().isEmpty()) {
            throw new BusinessException("A0400", "修订后的 SQL 脚本不能为空");
        }
        SqlTicket ticket = sqlTicketMapper.selectById(ticketId);
        if (ticket == null) {
            throw new BusinessException("A0404", "工单不存在: #" + ticketId);
        }
        requireCanReviseTicket(ticket, user);

        String status = ticket.getStatus() != null ? ticket.getStatus().trim().toUpperCase(Locale.ROOT) : "";
        if (!INLINE_REVISABLE_STATUSES.contains(status) && !RESUBMITTABLE_STATUSES.contains(status)) {
            throw new BusinessException("A0400", "当前工单状态【" + status + "】不支持修订 SQL，仅待审批或已驳回/失败/终止状态允许修订");
        }

        SqlTicketDetail detail = sqlTicketDetailMapper.selectOne(
                new QueryWrapper<SqlTicketDetail>().eq("ticket_id", ticketId).last("LIMIT 1"));
        String previousSql = (detail != null && detail.getSqlText() != null) ? detail.getSqlText() : "";
        String previousRollback = (detail != null) ? detail.getRollbackSqlText() : null;

        // 若此前尚未持久化过版本快照，先归档 v1 基线，保障 Diff 有据可查
        if (resolveLatestRevisionNoInternal(ticketId) == 0 && !previousSql.isEmpty()) {
            recordRevision(ticketId, previousSql, previousRollback, "修订前初始版本",
                    ticket.getApplicantIdCard(), ticket.getApplicantName());
        }

        String authorName = resolveUserDisplayName(user);
        String effectiveRollback = rollbackSqlText != null ? rollbackSqlText : previousRollback;
        String effectiveSummary = (summary != null && !summary.isBlank()) ? summary.trim() : "根据评审意见修订 SQL";

        SqlTicket updatedTicket;
        if (RESUBMITTABLE_STATUSES.contains(status)) {
            updatedTicket = ticketService.resubmitTicket(
                    ticketId, user.getUsername(), sqlText, effectiveRollback, null, null, null);
        } else {
            DbInstance instance = ticket.getInstanceId() != null ? dbInstanceMapper.selectById(ticket.getInstanceId()) : null;
            if (sqlAuditRuleEngine != null && instance != null) {
                SqlAuditRuleEngine.AuditReport report = sqlAuditRuleEngine.evaluate(sqlText, instance.getDbType(), instance.getEnv());
                if (report != null && !report.isPassed()) {
                    throw new BusinessException("A0400", SqlAuditRuleEngine.formatBlockingMessage(report));
                }
            }
            if (detail != null) {
                detail.setSqlText(sqlText);
                detail.setAttachmentOssKey(null);
                if (rollbackSqlText != null) {
                    detail.setRollbackSqlText(rollbackSqlText);
                    if (!rollbackSqlText.isBlank()) {
                        detail.setRollbackOssKey(null);
                    }
                }
                sqlTicketDetailMapper.updateById(detail);
            }
            updatedTicket = ticket;
        }

        TicketSqlRevision newRevision = recordRevision(
                ticketId, sqlText, effectiveRollback, effectiveSummary, user.getUsername(), authorName);
        SqlRevisionDiffDTO diff = computeLineDiff(previousSql, sqlText);
        diff.setFromRevision(Math.max(1, newRevision.getRevisionNo() - 1));
        diff.setToRevision(newRevision.getRevisionNo());

        String logComment = String.format("提交 SQL 修订版本 v%d（+%d / -%d 行）：%s",
                newRevision.getRevisionNo(), diff.getAddedCount(), diff.getRemovedCount(), effectiveSummary);
        appendTicketLogSafe(ticketId, user.getUsername(), authorName, "RESUBMIT_SQL", "SQL 版本修订", logComment);
        emitTicketLogEvent(ticketId, "RESUBMIT_SQL", authorName, logComment);
        if (realtimeEventBus != null) {
            realtimeEventBus.publishPendingApprovalsChanged(null);
        }

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("ticket", updatedTicket);
        out.put("revision", newRevision);
        out.put("diff", diff);
        return out;
    }

    // =========================================================================
    // 3. DDL + DML 混写事务边界识别与一键拆分有序子工单
    // =========================================================================

    /**
     * 纯函数分析 SQL 脚本中是否存在 DDL 隐式提交与 DML 事务混写风险，并拆分为有序分段
     */
    public static MixedScriptAnalysisDTO analyzeMixedScript(String sqlText, String dbType) {
        if (sqlText == null || sqlText.trim().isEmpty()) {
            return MixedScriptAnalysisDTO.builder()
                    .hasDdl(false)
                    .hasDml(false)
                    .mixed(false)
                    .totalStatements(0)
                    .warningMessage(null)
                    .segments(Collections.emptyList())
                    .build();
        }

        String safeDbType = (dbType != null && !dbType.isBlank()) ? dbType.trim() : "mysql";
        DbType druidType = SqlQueryService.resolveDruidDbType(safeDbType);
        List<ClassifiedStatement> classified = parseAndClassifyStatements(sqlText, safeDbType, druidType);

        boolean hasDdl = false;
        boolean hasDml = false;
        for (ClassifiedStatement st : classified) {
            if ("DDL".equals(st.category)) hasDdl = true;
            else if ("DML".equals(st.category)) hasDml = true;
        }
        boolean mixed = hasDdl && hasDml;

        List<ScriptSegment> segments = new ArrayList<>();
        ScriptSegment current = null;
        for (ClassifiedStatement st : classified) {
            if (current == null || !current.getCategory().equals(st.category)) {
                int order = segments.size() + 1;
                current = ScriptSegment.builder()
                        .seqOrder(order)
                        .category(st.category)
                        .ticketType(resolveTicketTypeForCategory(st.category))
                        .statements(new ArrayList<>())
                        .build();
                segments.add(current);
            }
            current.getStatements().add(st.rawSql);
        }

        for (ScriptSegment seg : segments) {
            seg.setStatementCount(seg.getStatements().size());
            StringBuilder joined = new StringBuilder();
            for (String s : seg.getStatements()) {
                String trimmed = s.trim();
                if (trimmed.isEmpty()) continue;
                if (joined.length() > 0) joined.append("\n");
                joined.append(trimmed);
                if (!trimmed.endsWith(";")) {
                    joined.append(";");
                }
            }
            seg.setSqlText(joined.toString());
            String catLabel = "DDL".equals(seg.getCategory()) ? "DDL 结构变更"
                    : ("DML".equals(seg.getCategory()) ? "DML 数据变更" : "其他语句");
            seg.setSummary("子单 " + seg.getSeqOrder() + " · " + catLabel + "（" + seg.getStatementCount() + " 条语句）");
        }

        String warning = mixed
                ? "检测到脚本同时混写 DDL 结构变更与 DML 数据变更。数据库执行 DDL 时会触发隐式提交，可能导致前序 DML 事务无法原子回滚；建议一键拆分为 "
                + segments.size() + " 个按序关联执行的子工单。"
                : null;

        return MixedScriptAnalysisDTO.builder()
                .hasDdl(hasDdl)
                .hasDml(hasDml)
                .mixed(mixed)
                .totalStatements(classified.size())
                .warningMessage(warning)
                .segments(segments)
                .build();
    }

    /**
     * 将混写脚本按事务边界拆分为多个有序关联子工单，并写入 ticket_chain_link（SPLIT_CHAIN）
     */
    @Transactional(rollbackFor = Exception.class)
    public Map<String, Object> submitSplitTickets(SysUser user, Long instanceId, String dbName,
                                                  String reason, String sqlText, String rollbackSqlText) throws Exception {
        if (user == null) {
            throw new BusinessException("A0220", "未登录或登录凭据已过期");
        }
        if (sqlText == null || sqlText.trim().isEmpty()) {
            throw new BusinessException("A0400", "待拆分的 SQL 脚本不能为空");
        }
        DbInstance instance = dbInstanceService.requireInstanceAccess(instanceId, user);
        String safeDbName = JdbcUrlSecurityValidator.validateDbName(dbName);
        MixedScriptAnalysisDTO analysis = analyzeMixedScript(sqlText, instance.getDbType());
        if (analysis.getSegments() == null || analysis.getSegments().isEmpty()) {
            throw new BusinessException("A0400", "未识别到可执行的有效 SQL 语句");
        }

        String baseReason = (reason != null && !reason.isBlank()) ? reason.trim() : "混写脚本按事务边界拆分变更";
        String authorName = resolveUserDisplayName(user);
        List<SqlTicket> createdTickets = new ArrayList<>();
        List<TicketChainLink> createdLinks = new ArrayList<>();
        Date now = new Date();
        int totalSegs = analysis.getSegments().size();

        SqlTicket rootTicket = null;
        for (ScriptSegment seg : analysis.getSegments()) {
            String segReason = String.format("[拆分链 %d/%d · %s] %s",
                    seg.getSeqOrder(), totalSegs, seg.getCategory(), baseReason);
            // 回滚 SQL 仅附加给 DML 段或首段，避免 DDL 段触发不必要的 DML 回滚格式冲突
            String segRollback = ("DML".equals(seg.getCategory()) || totalSegs == 1) ? rollbackSqlText : null;
            SqlTicket child = ticketService.submitTicket(
                    user.getUsername(),
                    instanceId,
                    safeDbName,
                    seg.getTicketType(),
                    segReason,
                    seg.getSqlText(),
                    null,
                    null,
                    segRollback,
                    null
            );
            recordRevision(child.getId(), seg.getSqlText(), segRollback, seg.getSummary(), user.getUsername(), authorName);
            createdTickets.add(child);

            if (rootTicket == null) {
                rootTicket = child;
            } else {
                TicketChainLink link = TicketChainLink.builder()
                        .tenantId(currentTenant())
                        .parentTicketId(rootTicket.getId())
                        .childTicketId(child.getId())
                        .linkType("SPLIT_CHAIN")
                        .seqOrder(seg.getSeqOrder())
                        .sourceEnv(instance.getEnv())
                        .targetEnv(instance.getEnv())
                        .createdBy(user.getUsername())
                        .createdAt(now)
                        .build();
                chainLinkMapper.insert(link);
                createdLinks.add(link);
            }
        }

        if (realtimeEventBus != null) {
            realtimeEventBus.publishPendingApprovalsChanged(null);
        }

        Map<String, Object> result = new LinkedHashMap<>();
        result.put("analysis", analysis);
        result.put("tickets", createdTickets);
        result.put("links", createdLinks);
        result.put("rootTicketId", rootTicket != null ? String.valueOf(rootTicket.getId()) : null);
        return result;
    }

    // =========================================================================
    // 4. 跨环境一键晋级（DEV/TEST/UAT -> 预发/生产）与关联链路查询
    // =========================================================================

    @Transactional(rollbackFor = Exception.class)
    public Map<String, Object> promoteTicket(Long sourceTicketId, SysUser user,
                                             Long targetInstanceId, String targetDbName, String reason) throws Exception {
        if (user == null) {
            throw new BusinessException("A0220", "未登录或登录凭据已过期");
        }
        requireTicketReadable(sourceTicketId, user);

        SqlTicket sourceTicket = sqlTicketMapper.selectById(sourceTicketId);
        if (sourceTicket == null) {
            throw new BusinessException("A0404", "源工单不存在: #" + sourceTicketId);
        }
        String srcStatus = sourceTicket.getStatus() != null ? sourceTicket.getStatus().trim().toUpperCase(Locale.ROOT) : "";
        if (!PROMOTABLE_STATUSES.contains(srcStatus)) {
            throw new BusinessException("A0400", "仅已审批通过 (APPROVED) 或已执行成功 (EXECUTED) 的工单支持一键晋级至下游环境，当前状态：" + srcStatus);
        }

        SqlTicketDetail sourceDetail = sqlTicketDetailMapper.selectOne(
                new QueryWrapper<SqlTicketDetail>().eq("ticket_id", sourceTicketId).last("LIMIT 1"));
        String verifiedSql = sourceDetail != null ? sourceDetail.getSqlText() : null;
        String rollbackSql = sourceDetail != null ? sourceDetail.getRollbackSqlText() : null;
        if (verifiedSql == null || verifiedSql.trim().isEmpty()) {
            List<TicketSqlRevision> revs = listRevisions(sourceTicketId);
            if (!revs.isEmpty()) {
                TicketSqlRevision latest = revs.get(revs.size() - 1);
                verifiedSql = latest.getSqlText();
                if (rollbackSql == null || rollbackSql.isBlank()) {
                    rollbackSql = latest.getRollbackSqlText();
                }
            }
        }
        if (verifiedSql == null || verifiedSql.trim().isEmpty()) {
            throw new BusinessException("A0400", "源工单缺少可晋级的 SQL 脚本内容");
        }

        DbInstance sourceInstance = sourceTicket.getInstanceId() != null
                ? dbInstanceMapper.selectById(sourceTicket.getInstanceId()) : null;
        DbInstance targetInstance = dbInstanceService.requireInstanceAccess(targetInstanceId, user);

        String resolvedTargetDb = (targetDbName != null && !targetDbName.trim().isEmpty())
                ? JdbcUrlSecurityValidator.validateDbName(targetDbName)
                : (sourceTicket.getDbName() != null ? sourceTicket.getDbName().trim() : "");

        String sourceDb = sourceTicket.getDbName() != null ? sourceTicket.getDbName().trim() : "";
        if (Objects.equals(sourceTicket.getInstanceId(), targetInstanceId) && sourceDb.equalsIgnoreCase(resolvedTargetDb)) {
            throw new BusinessException("A0400", "目标实例与目标数据库和源工单完全一致，请选择下游环境实例进行晋级");
        }

        String sourceEnv = (sourceInstance != null && sourceInstance.getEnv() != null) ? sourceInstance.getEnv().trim().toUpperCase(Locale.ROOT) : "UNKNOWN";
        String targetEnv = (targetInstance.getEnv() != null) ? targetInstance.getEnv().trim().toUpperCase(Locale.ROOT) : "UNKNOWN";
        String extraReason = (reason != null && !reason.trim().isEmpty())
                ? reason.trim()
                : (sourceTicket.getReason() != null ? sourceTicket.getReason() : "跨环境验证通过后晋级发布");
        String promoteReason = String.format("[跨环境晋级自 #%d (%s → %s)] %s", sourceTicketId, sourceEnv, targetEnv, extraReason);

        SqlTicket promoted = ticketService.submitTicket(
                user.getUsername(),
                targetInstanceId,
                resolvedTargetDb,
                sourceTicket.getType() != null ? sourceTicket.getType() : "SQL_AUDIT",
                promoteReason,
                verifiedSql,
                null,
                sourceDetail != null ? sourceDetail.getAffectRowsEstimate() : null,
                rollbackSql,
                null
        );

        String authorName = resolveUserDisplayName(user);
        recordRevision(promoted.getId(), verifiedSql, rollbackSql,
                "跨环境一键晋级自工单 #" + sourceTicketId + " (" + sourceEnv + " -> " + targetEnv + ")",
                user.getUsername(), authorName);

        TicketChainLink link = TicketChainLink.builder()
                .tenantId(currentTenant())
                .parentTicketId(sourceTicketId)
                .childTicketId(promoted.getId())
                .linkType("PROMOTE")
                .seqOrder(1)
                .sourceEnv(sourceEnv)
                .targetEnv(targetEnv)
                .createdBy(user.getUsername())
                .createdAt(new Date())
                .build();
        chainLinkMapper.insert(link);

        appendTicketLogSafe(sourceTicketId, user.getUsername(), authorName, "PROMOTE_OUT", "跨环境晋级",
                "已将已验证 SQL 晋级至【" + targetInstance.getName() + " (" + targetEnv + ")】，生成下游工单 #" + promoted.getId());
        appendTicketLogSafe(promoted.getId(), user.getUsername(), authorName, "PROMOTE_IN", "跨环境晋级",
                "继承自上游工单 #" + sourceTicketId + " (" + sourceEnv + ") 的已验证 SQL 与回滚方案");

        if (realtimeEventBus != null) {
            realtimeEventBus.publishPendingApprovalsChanged(null);
        }

        Map<String, Object> result = new LinkedHashMap<>();
        result.put("ticket", promoted);
        result.put("newTicketId", String.valueOf(promoted.getId()));
        result.put("link", link);
        result.put("sourceTicketId", String.valueOf(sourceTicketId));
        result.put("sourceEnv", sourceEnv);
        result.put("targetEnv", targetEnv);
        return result;
    }

    public List<Map<String, Object>> listLinks(Long ticketId, SysUser user) {
        requireTicketReadable(ticketId, user);
        return listLinks(ticketId);
    }

    public List<Map<String, Object>> listLinks(Long ticketId) {
        if (ticketId == null) {
            return Collections.emptyList();
        }
        List<TicketChainLink> direct = chainLinkMapper.selectList(
                new QueryWrapper<TicketChainLink>()
                        .and(w -> w.eq("parent_ticket_id", ticketId).or().eq("child_ticket_id", ticketId))
                        .orderByAsc("seq_order", "id"));
        if (direct == null || direct.isEmpty()) {
            return Collections.emptyList();
        }

        // 若处于 SPLIT_CHAIN 中，一并拉取同根节点的兄弟拆分链接，便于任意子单查看完整执行顺序
        Map<Long, TicketChainLink> unique = new LinkedHashMap<>();
        Set<Long> splitRoots = new LinkedHashSet<>();
        for (TicketChainLink l : direct) {
            unique.put(l.getId(), l);
            if ("SPLIT_CHAIN".equalsIgnoreCase(l.getLinkType()) && l.getParentTicketId() != null) {
                splitRoots.add(l.getParentTicketId());
            }
        }
        if (!splitRoots.isEmpty()) {
            List<TicketChainLink> siblings = chainLinkMapper.selectList(
                    new QueryWrapper<TicketChainLink>()
                            .eq("link_type", "SPLIT_CHAIN")
                            .in("parent_ticket_id", splitRoots)
                            .orderByAsc("seq_order", "id"));
            if (siblings != null) {
                for (TicketChainLink s : siblings) {
                    unique.putIfAbsent(s.getId(), s);
                }
            }
        }

        Set<Long> relatedIds = new LinkedHashSet<>();
        for (TicketChainLink l : unique.values()) {
            if (l.getParentTicketId() != null) relatedIds.add(l.getParentTicketId());
            if (l.getChildTicketId() != null) relatedIds.add(l.getChildTicketId());
        }
        Map<Long, SqlTicket> ticketMap = new HashMap<>();
        if (!relatedIds.isEmpty() && sqlTicketMapper != null) {
            List<SqlTicket> tickets = sqlTicketMapper.selectBatchIds(relatedIds);
            if (tickets != null) {
                for (SqlTicket t : tickets) {
                    if (t != null && t.getId() != null) ticketMap.put(t.getId(), t);
                }
            }
        }

        List<Map<String, Object>> out = new ArrayList<>();
        for (TicketChainLink l : unique.values()) {
            SqlTicket parent = ticketMap.get(l.getParentTicketId());
            SqlTicket child = ticketMap.get(l.getChildTicketId());
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("id", l.getId());
            item.put("parentTicketId", String.valueOf(l.getParentTicketId()));
            item.put("childTicketId", String.valueOf(l.getChildTicketId()));
            item.put("linkType", l.getLinkType());
            item.put("seqOrder", l.getSeqOrder());
            item.put("sourceEnv", l.getSourceEnv());
            item.put("targetEnv", l.getTargetEnv());
            item.put("createdBy", l.getCreatedBy());
            item.put("createdAt", l.getCreatedAt());
            item.put("parentStatus", parent != null ? parent.getStatus() : null);
            item.put("parentDbName", parent != null ? parent.getDbName() : null);
            item.put("childStatus", child != null ? child.getStatus() : null);
            item.put("childDbName", child != null ? child.getDbName() : null);
            item.put("childReason", child != null ? child.getReason() : null);
            out.add(item);
        }
        return out;
    }

    // =========================================================================
    // 内部辅助方法
    // =========================================================================

    private static List<ClassifiedStatement> parseAndClassifyStatements(String sqlText, String dbType, DbType druidType) {
        List<String> rawParts = SqlSplitUtils.split(sqlText, dbType);
        List<ClassifiedStatement> result = new ArrayList<>();
        for (String raw : rawParts) {
            if (raw == null) continue;
            String stripped = SqlSplitUtils.stripComments(raw, dbType).trim();
            if (stripped.isEmpty()) continue;

            String category = null;
            try {
                List<SQLStatement> parsed = SQLUtils.parseStatements(raw, druidType);
                if (parsed != null && parsed.size() == 1) {
                    category = classifyAstStatement(parsed.get(0), stripped);
                } else if (parsed != null && parsed.size() > 1) {
                    for (SQLStatement st : parsed) {
                        String subSql = SQLUtils.toSQLString(st, druidType).trim();
                        result.add(new ClassifiedStatement(classifyAstStatement(st, subSql), subSql));
                    }
                    continue;
                }
            } catch (Exception ignored) {
                // 回退至词法关键字分类，兼容国产方言或扩展 DDL 语法
            }
            if (category == null) {
                category = classifyByLeadingKeyword(stripped);
            }
            result.add(new ClassifiedStatement(category, raw.trim()));
        }
        return result;
    }

    private static String classifyAstStatement(SQLStatement stmt, String strippedSql) {
        if (stmt instanceof SQLDDLStatement || stmt instanceof SQLTruncateStatement) {
            return "DDL";
        }
        if (stmt instanceof SQLInsertStatement
                || stmt instanceof SQLUpdateStatement
                || stmt instanceof SQLDeleteStatement
                || stmt instanceof SQLReplaceStatement
                || stmt instanceof SQLMergeStatement) {
            return "DML";
        }
        return classifyByLeadingKeyword(strippedSql);
    }

    private static String classifyByLeadingKeyword(String strippedSql) {
        if (strippedSql == null || strippedSql.isBlank()) {
            return "OTHER";
        }
        String upper = strippedSql.trim().toUpperCase(Locale.ROOT);
        if (upper.startsWith("CREATE ") || upper.startsWith("CREATE\t") || upper.startsWith("CREATE\n")
                || upper.startsWith("ALTER ") || upper.startsWith("ALTER\t") || upper.startsWith("ALTER\n")
                || upper.startsWith("DROP ") || upper.startsWith("DROP\t") || upper.startsWith("DROP\n")
                || upper.startsWith("TRUNCATE ") || upper.startsWith("TRUNCATE\t")
                || upper.startsWith("RENAME ") || upper.startsWith("COMMENT ON ")) {
            return "DDL";
        }
        if (upper.startsWith("INSERT ") || upper.startsWith("INSERT\t") || upper.startsWith("INSERT\n")
                || upper.startsWith("UPDATE ") || upper.startsWith("UPDATE\t") || upper.startsWith("UPDATE\n")
                || upper.startsWith("DELETE ") || upper.startsWith("DELETE\t") || upper.startsWith("DELETE\n")
                || upper.startsWith("REPLACE ") || upper.startsWith("MERGE ")) {
            return "DML";
        }
        return "OTHER";
    }

    private static String resolveTicketTypeForCategory(String category) {
        if ("DDL".equals(category)) return "DDL_CHANGE";
        if ("DML".equals(category)) return "DML_CHANGE";
        return "SQL_AUDIT";
    }

    private void requireTicketReadable(Long ticketId, SysUser user) {
        if (ticketId == null) {
            throw new BusinessException("A0400", "工单 ID 不能为空");
        }
        if (user == null) {
            throw new BusinessException("A0220", "未登录或登录凭据已过期");
        }
        if (ticketService != null) {
            Map<String, Object> detail = ticketService.getTicketDetail(ticketId, user.getUsername());
            if (detail == null || detail.get("ticket") == null) {
                throw new BusinessException("A0403", "拒绝访问或工单不存在");
            }
        }
    }

    private void requireCanReviseTicket(SqlTicket ticket, SysUser user) {
        if (isSameApplicant(ticket, user)) {
            return;
        }
        List<String> roles = userDisplayNameService != null
                ? userDisplayNameService.parseRoles(user.getRole())
                : Collections.emptyList();
        boolean isAdminOrDba = roles.stream().anyMatch(r ->
                "ADMIN".equalsIgnoreCase(r) || "SUPER_ADMIN".equalsIgnoreCase(r) || "DBA".equalsIgnoreCase(r));
        if (isAdminOrDba) {
            if (ticket.getInstanceId() != null && dbInstanceMapper != null && dbInstanceService != null) {
                DbInstance inst = dbInstanceMapper.selectById(ticket.getInstanceId());
                if (inst != null && !dbInstanceService.canUserAccessInstance(inst, user)) {
                    throw new BusinessException("A0301", "权限不足：您无权修订所属资源组外的工单 SQL");
                }
            }
            return;
        }
        throw new BusinessException("A0301", "权限不足：仅工单申请人或授权管理员/DBA 可修订工单 SQL");
    }

    private static boolean isSameApplicant(SqlTicket ticket, SysUser user) {
        if (ticket == null || user == null || ticket.getApplicantIdCard() == null) return false;
        String app = ticket.getApplicantIdCard().trim();
        if (app.isEmpty()) return false;
        if (user.getUsername() != null && app.equalsIgnoreCase(user.getUsername().trim())) return true;
        return user.getIdCard() != null && !"0".equals(user.getIdCard().trim())
                && app.equalsIgnoreCase(user.getIdCard().trim());
    }

    private int resolveLatestRevisionNo(Long ticketId) {
        int latest = resolveLatestRevisionNoInternal(ticketId);
        return latest > 0 ? latest : 1;
    }

    private int resolveLatestRevisionNoInternal(Long ticketId) {
        if (sqlRevisionMapper == null || ticketId == null) return 0;
        TicketSqlRevision latest = sqlRevisionMapper.selectOne(
                new QueryWrapper<TicketSqlRevision>()
                        .eq("ticket_id", ticketId)
                        .orderByDesc("revision_no")
                        .last("LIMIT 1"));
        return (latest != null && latest.getRevisionNo() != null) ? latest.getRevisionNo() : 0;
    }

    private String resolveUserDisplayName(SysUser user) {
        if (user == null) return "";
        if (userDisplayNameService != null) {
            try {
                String dn = userDisplayNameService.getDisplayName(user);
                if (dn != null && !dn.isBlank()) return dn;
            } catch (Exception ignored) {
            }
        }
        return (user.getRealName() != null && !user.getRealName().isBlank()) ? user.getRealName().trim() : user.getUsername();
    }

    private void appendTicketLogSafe(Long ticketId, String username, String operatorName,
                                     String opType, String nodeName, String comment) {
        if (ticketService == null) return;
        try {
            ticketService.appendLog(ticketId, username, operatorName, opType, nodeName, comment);
        } catch (Exception e) {
            log.debug("写入协作操作日志失败: {}", e.getMessage());
        }
    }

    private void emitTicketLogEvent(Long ticketId, String opType, String operatorName, String comment) {
        if (realtimeEventBus == null) return;
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("ticketId", String.valueOf(ticketId));
        payload.put("operationType", opType);
        payload.put("operatorName", operatorName);
        payload.put("comment", comment);
        realtimeEventBus.publishTicketLog(ticketId, payload);
    }

    private static List<String> splitLines(String text) {
        if (text == null || text.isEmpty()) {
            return Collections.emptyList();
        }
        String normalized = text.replace("\r\n", "\n").replace("\r", "\n");
        return Arrays.asList(normalized.split("\n", -1));
    }

    private static String sha256Hex(String text) {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            byte[] digest = md.digest((text != null ? text : "").getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(digest);
        } catch (Exception e) {
            throw new IllegalStateException("SHA-256 摘要计算失败", e);
        }
    }

    private static String previewText(String s, int maxLen) {
        if (s == null) return "";
        String cleaned = s.replaceAll("\\s+", " ").trim();
        return cleaned.length() <= maxLen ? cleaned : cleaned.substring(0, maxLen) + "...";
    }

    private static String truncate(String s, int maxLen) {
        if (s == null) return null;
        return s.length() <= maxLen ? s : s.substring(0, maxLen);
    }

    private static String currentTenant() {
        String tid = TenantContextHolder.getTenantId();
        return (tid != null && !tid.isBlank()) ? tid.trim() : "1";
    }

    private record ClassifiedStatement(String category, String rawSql) {
    }

    @Data
    @Builder
    @NoArgsConstructor
    @AllArgsConstructor
    public static class DiffLine {
        /** CONTEXT | ADDED | REMOVED */
        private String type;
        private Integer oldLineNo;
        private Integer newLineNo;
        private String text;
    }

    @Data
    @Builder
    @NoArgsConstructor
    @AllArgsConstructor
    public static class SqlRevisionDiffDTO {
        private Integer fromRevision;
        private Integer toRevision;
        private List<DiffLine> lines;
        private int addedCount;
        private int removedCount;
        private int unchangedCount;
    }

    @Data
    @Builder
    @NoArgsConstructor
    @AllArgsConstructor
    public static class ScriptSegment {
        private int seqOrder;
        /** DDL | DML | OTHER */
        private String category;
        /** DDL_CHANGE | DML_CHANGE | SQL_AUDIT */
        private String ticketType;
        private int statementCount;
        private List<String> statements;
        private String sqlText;
        private String summary;
    }

    @Data
    @Builder
    @NoArgsConstructor
    @AllArgsConstructor
    public static class MixedScriptAnalysisDTO {
        private boolean hasDdl;
        private boolean hasDml;
        private boolean mixed;
        private int totalStatements;
        private String warningMessage;
        private List<ScriptSegment> segments;
    }
}
