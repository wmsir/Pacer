package com.wmdb.controller;

import com.wmdb.common.Result;
import com.wmdb.common.annotation.RateLimit;
import com.wmdb.model.SavedQuery;
import com.wmdb.model.SysUser;
import com.wmdb.security.PrivilegeGuard;
import com.wmdb.service.SavedQueryService;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import lombok.Data;
import lombok.RequiredArgsConstructor;
import org.springframework.web.bind.annotation.*;

import java.util.List;
import java.util.Map;

/**
 * 查询台的收藏 SQL 与“我的查询记录”，只操作当前登录用户自己的数据。
 */
@Tag(name = "查询台收藏与记录")
@RestController
@RequestMapping("/api/v1/query")
@RequiredArgsConstructor
public class QueryWorkbenchController {

    private final SavedQueryService savedQueryService;
    private final PrivilegeGuard privilegeGuard;

    @Data
    public static class SavedQueryRequest {
        private String title;
        private String sqlText;
        private Long instanceId;
        private String dbName;
    }

    @Operation(summary = "我的收藏 SQL")
    @GetMapping("/saved")
    public Result<List<SavedQuery>> listSaved(@RequestParam(value = "keyword", required = false) String keyword) {
        SysUser user = privilegeGuard.requireAuthenticatedUser();
        return Result.success(savedQueryService.list(user, keyword));
    }

    @Operation(summary = "收藏一条 SQL")
    @RateLimit(time = 60, count = 60)
    @PostMapping("/saved")
    public Result<SavedQuery> createSaved(@RequestBody SavedQueryRequest req) {
        SysUser user = privilegeGuard.requireAuthenticatedUser();
        return Result.success(savedQueryService.create(user, req.getTitle(), req.getSqlText(), req.getInstanceId(), req.getDbName()));
    }

    @Operation(summary = "修改收藏")
    @RateLimit(time = 60, count = 60)
    @PutMapping("/saved/{id}")
    public Result<SavedQuery> updateSaved(@PathVariable("id") Long id, @RequestBody SavedQueryRequest req) {
        SysUser user = privilegeGuard.requireAuthenticatedUser();
        return Result.success(savedQueryService.update(user, id, req.getTitle(), req.getSqlText(), req.getInstanceId(), req.getDbName()));
    }

    @Operation(summary = "删除收藏")
    @DeleteMapping("/saved/{id}")
    public Result<String> deleteSaved(@PathVariable("id") Long id) {
        SysUser user = privilegeGuard.requireAuthenticatedUser();
        savedQueryService.delete(user, id);
        return Result.success("已删除");
    }

    @Operation(summary = "我的查询记录（服务端审计日志中本人的记录）")
    @GetMapping("/my-history")
    public Result<Map<String, Object>> myHistory(@RequestParam(value = "keyword", required = false) String keyword,
                                                 @RequestParam(value = "page", defaultValue = "1") int page,
                                                 @RequestParam(value = "size", defaultValue = "30") int size) {
        SysUser user = privilegeGuard.requireAuthenticatedUser();
        return Result.success(savedQueryService.myHistory(user, keyword, page, size));
    }
}
