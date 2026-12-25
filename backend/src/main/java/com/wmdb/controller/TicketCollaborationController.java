package com.wmdb.controller;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.wmdb.common.Result;
import com.wmdb.model.SysUser;
import com.wmdb.model.TicketReviewComment;
import com.wmdb.model.TicketSqlRevision;
import com.wmdb.security.PrivilegeGuard;
import com.wmdb.service.TicketCollaborationService;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import lombok.Data;
import lombok.RequiredArgsConstructor;
import org.springframework.web.bind.annotation.*;

import java.util.List;
import java.util.Map;

/**
 * 工单协作评审、SQL 版本 Diff、混写拆分与跨环境一键晋级控制器
 */
@Tag(name = "工单协作评审与链路晋级", description = "支持 PR 风格 SQL 行级批注、版本对比、在线修订、DDL+DML 事务边界拆分及跨环境一键晋级")
@RestController
@RequestMapping("/api/v1/ticket")
@RequiredArgsConstructor
public class TicketCollaborationController {

    private final TicketCollaborationService collaborationService;
    private final PrivilegeGuard privilegeGuard;

    @Operation(summary = "查询工单 SQL 逐行评审批注列表")
    @GetMapping("/{ticketId}/review-comments")
    public Result<List<TicketReviewComment>> listReviewComments(@PathVariable("ticketId") Long ticketId) {
        SysUser user = privilegeGuard.requireAuthenticatedUser();
        return Result.success(collaborationService.listComments(ticketId, user));
    }

    @Operation(summary = "新增 SQL 行级评审批注")
    @PostMapping("/{ticketId}/review-comments")
    public Result<TicketReviewComment> addReviewComment(
            @PathVariable("ticketId") Long ticketId,
            @RequestBody AddCommentRequest request) {
        SysUser user = privilegeGuard.requireAuthenticatedUser();
        TicketReviewComment created = collaborationService.addComment(
                ticketId,
                user,
                request != null ? request.getLineNumber() : null,
                request != null ? request.getEndLineNumber() : null,
                request != null ? request.getRevisionNo() : null,
                request != null ? request.getContent() : null
        );
        return Result.success(created);
    }

    @Operation(summary = "标记或重新打开 SQL 评审批注已解决状态")
    @PostMapping("/{ticketId}/review-comments/{commentId}/resolve")
    public Result<TicketReviewComment> resolveReviewComment(
            @PathVariable("ticketId") Long ticketId,
            @PathVariable("commentId") Long commentId,
            @RequestBody(required = false) ResolveCommentRequest request) {
        SysUser user = privilegeGuard.requireAuthenticatedUser();
        boolean resolved = request == null || request.getResolved() == null || Boolean.TRUE.equals(request.getResolved());
        return Result.success(collaborationService.resolveComment(ticketId, commentId, user, resolved));
    }

    @Operation(summary = "获取工单 SQL 历史版本快照列表")
    @GetMapping("/{ticketId}/revisions")
    public Result<List<TicketSqlRevision>> listRevisions(@PathVariable("ticketId") Long ticketId) {
        SysUser user = privilegeGuard.requireAuthenticatedUser();
        return Result.success(collaborationService.listRevisions(ticketId, user));
    }

    @Operation(summary = "对比工单两个 SQL 版本的逐行差异 (Diff)")
    @GetMapping("/{ticketId}/revisions/diff")
    public Result<TicketCollaborationService.SqlRevisionDiffDTO> diffRevisions(
            @PathVariable("ticketId") Long ticketId,
            @RequestParam(value = "fromRev", required = false) Integer fromRev,
            @RequestParam(value = "toRev", required = false) Integer toRev) {
        SysUser user = privilegeGuard.requireAuthenticatedUser();
        return Result.success(collaborationService.diffRevisions(ticketId, user, fromRev, toRev));
    }

    @Operation(summary = "在线修订工单 SQL 并生成新版本快照")
    @PostMapping("/{ticketId}/resubmit-sql")
    public Result<Map<String, Object>> resubmitSql(
            @PathVariable("ticketId") Long ticketId,
            @RequestBody ResubmitSqlRequest request) {
        SysUser user = privilegeGuard.requireAuthenticatedUser();
        return Result.success(collaborationService.resubmitSql(
                ticketId,
                user,
                request != null ? request.getSqlText() : null,
                request != null ? request.getRollbackSqlText() : null,
                request != null ? request.getSummary() : null
        ));
    }

    @Operation(summary = "跨环境一键晋级（携带已验证 SQL 与回滚方案创建下游环境工单）")
    @PostMapping("/{ticketId}/promote")
    public Result<Map<String, Object>> promoteTicket(
            @PathVariable("ticketId") Long ticketId,
            @RequestBody PromoteTicketRequest request) throws Exception {
        SysUser user = privilegeGuard.requireAuthenticatedUser();
        return Result.success(collaborationService.promoteTicket(
                ticketId,
                user,
                request != null ? request.getTargetInstanceId() : null,
                request != null ? request.getTargetDbName() : null,
                request != null ? request.getReason() : null
        ));
    }

    @Operation(summary = "查询工单关联链路（跨环境晋级与混写拆分链）")
    @GetMapping("/{ticketId}/links")
    public Result<List<Map<String, Object>>> listTicketLinks(@PathVariable("ticketId") Long ticketId) {
        SysUser user = privilegeGuard.requireAuthenticatedUser();
        return Result.success(collaborationService.listLinks(ticketId, user));
    }

    @Operation(summary = "分析 SQL 脚本中是否存在 DDL+DML 事务边界混写风险")
    @PostMapping("/analyze-mixed-script")
    public Result<TicketCollaborationService.MixedScriptAnalysisDTO> analyzeMixedScript(
            @RequestBody AnalyzeMixedScriptRequest request) {
        privilegeGuard.requireAuthenticatedUser();
        String sql = request != null ? request.getSqlText() : "";
        String dbType = request != null ? request.getDbType() : "mysql";
        return Result.success(TicketCollaborationService.analyzeMixedScript(sql, dbType));
    }

    @Operation(summary = "将 DDL+DML 混写脚本一键拆分为有序关联子工单")
    @PostMapping("/split-submit")
    public Result<Map<String, Object>> splitSubmit(@RequestBody SplitSubmitRequest request) throws Exception {
        SysUser user = privilegeGuard.requireAuthenticatedUser();
        return Result.success(collaborationService.submitSplitTickets(
                user,
                request != null ? request.getInstanceId() : null,
                request != null ? request.getDbName() : null,
                request != null ? request.getReason() : null,
                request != null ? request.getSqlText() : null,
                request != null ? request.getRollbackSqlText() : null
        ));
    }

    @Data
    public static class AddCommentRequest {
        private Integer lineNumber;
        private Integer endLineNumber;
        private Integer revisionNo;
        private String content;
    }

    @Data
    public static class ResolveCommentRequest {
        private Boolean resolved;
    }

    @Data
    public static class ResubmitSqlRequest {
        private String sqlText;
        private String rollbackSqlText;
        private String summary;
    }

    @Data
    public static class PromoteTicketRequest {
        private Long targetInstanceId;
        private String targetDbName;
        private String reason;
    }

    @Data
    public static class AnalyzeMixedScriptRequest {
        private String sqlText;
        private String dbType;
    }

    @Data
    @JsonIgnoreProperties(ignoreUnknown = true)
    public static class SplitSubmitRequest {
        private Long instanceId;
        private String dbName;
        private String reason;
        private String sqlText;
        private String rollbackSqlText;
    }
}
