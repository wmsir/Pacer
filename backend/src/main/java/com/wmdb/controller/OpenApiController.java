package com.wmdb.controller;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.wmdb.common.Result;
import com.wmdb.common.annotation.RateLimit;
import com.wmdb.license.LicenseFeature;
import com.wmdb.license.RequiresFeature;
import com.wmdb.model.DbInstance;
import com.wmdb.model.PageResultDTO;
import com.wmdb.model.SqlTicket;
import com.wmdb.model.SqlTicketDetail;
import com.wmdb.model.SysUser;
import com.wmdb.security.OpenApiInterceptor;
import com.wmdb.service.DbInstanceService;
import com.wmdb.service.TicketService;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.web.bind.annotation.*;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * OpenAPI 控制器（企业版）
 * <p>
 * 供 CI/CD、DevOps 平台等外部系统集成：查询可用实例、提交 SQL 工单、查询工单列表与详情。
 * 所有接口都以 OpenApiInterceptor 验签后绑定的客户端主体身份执行，与该用户在页面上的权限完全一致：
 * 只能看到自己有权限的实例和工单，提交的工单照常走审批流，接口本身不能审批或执行。
 * 详见 docs/OPENAPI.md。
 * </p>
 */
@RestController
@RequestMapping("/api/v1/openapi")
public class OpenApiController {

    static final int MAX_SQL_LENGTH = 1_000_000;
    private static final Set<String> ALLOWED_TYPES = Set.of("SQL_AUDIT", "DML_CHANGE", "DDL_CHANGE");

    private final TicketService ticketService;
    private final DbInstanceService dbInstanceService;
    private final ObjectMapper objectMapper;

    public OpenApiController(TicketService ticketService, DbInstanceService dbInstanceService, ObjectMapper objectMapper) {
        this.ticketService = ticketService;
        this.dbInstanceService = dbInstanceService;
        this.objectMapper = objectMapper;
    }

    /**
     * 当前客户端身份可用的实例（不含任何连接信息与凭据）
     */
    @RateLimit(time = 60, count = 60)
    @RequiresFeature(LicenseFeature.OPEN_API)
    @GetMapping("/instances")
    public Result<List<Map<String, Object>>> listInstances(HttpServletRequest request) {
        SysUser user = resolveUser(request);
        if (user == null) {
            return unboundPrincipal();
        }
        List<Map<String, Object>> out = new ArrayList<>();
        for (DbInstance inst : dbInstanceService.listInstancesForUser(user)) {
            if (inst.getStatus() != null && !"APPROVED".equalsIgnoreCase(inst.getStatus())) {
                continue;
            }
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("instanceId", inst.getId());
            m.put("name", inst.getName());
            m.put("dbType", inst.getDbType());
            m.put("env", inst.getEnv());
            m.put("defaultDb", inst.getDatabaseName());
            out.add(m);
        }
        return Result.success(out);
    }

    /**
     * 提交 SQL 工单。请求体为 JSON，且必须带 X-Content-SHA256 并纳入签名。
     * <pre>
     * {"instanceId":1,"dbName":"app","sqlText":"ALTER TABLE ...","reason":"发布 v2.3",
     *  "rollbackSqlText":"...","type":"DDL_CHANGE"}
     * </pre>
     */
    @RateLimit(time = 60, count = 30)
    @RequiresFeature(LicenseFeature.OPEN_API)
    @PostMapping("/tickets")
    public Result<Map<String, Object>> submitTicket(@RequestBody(required = false) byte[] body,
                                                    HttpServletRequest request) throws Exception {
        String signedHash = (String) request.getAttribute(OpenApiInterceptor.ATTR_BODY_SHA256);
        if (signedHash == null) {
            return Result.error("A0220", "提交工单必须带 X-Content-SHA256 请求头并纳入签名");
        }
        byte[] raw = body != null ? body : new byte[0];
        String actualHash = OpenApiInterceptor.sha256Hex(raw);
        if (!MessageDigest.isEqual(actualHash.getBytes(StandardCharsets.UTF_8), signedHash.getBytes(StandardCharsets.UTF_8))) {
            return Result.error("A0220", "请求体与 X-Content-SHA256 不一致");
        }

        SysUser user = resolveUser(request);
        if (user == null) {
            return unboundPrincipal();
        }

        JsonNode json;
        try {
            json = objectMapper.readTree(raw);
        } catch (Exception e) {
            return Result.error("A0400", "请求体不是合法的 JSON");
        }
        if (json == null || !json.isObject()) {
            return Result.error("A0400", "请求体必须是 JSON 对象");
        }
        JsonNode idNode = json.get("instanceId");
        if (idNode == null || !idNode.canConvertToLong()) {
            return Result.error("A0400", "instanceId 必填");
        }
        String dbName = text(json, "dbName");
        String sqlText = text(json, "sqlText");
        String reason = text(json, "reason");
        String rollbackSql = text(json, "rollbackSqlText");
        String type = text(json, "type");
        if (dbName == null || dbName.isBlank()) {
            return Result.error("A0400", "dbName 必填");
        }
        if (sqlText == null || sqlText.isBlank()) {
            return Result.error("A0400", "sqlText 必填");
        }
        if (sqlText.length() > MAX_SQL_LENGTH || (rollbackSql != null && rollbackSql.length() > MAX_SQL_LENGTH)) {
            return Result.error("A0400", "SQL 过长，请拆分后提交");
        }
        if (reason == null || reason.isBlank()) {
            reason = "通过开放接口提交（" + request.getAttribute(OpenApiInterceptor.ATTR_CLIENT_KEY) + "）";
        }
        String effectiveType = type == null || type.isBlank() ? "SQL_AUDIT" : type.trim().toUpperCase(Locale.ROOT);
        if (!ALLOWED_TYPES.contains(effectiveType)) {
            return Result.error("A0400", "type 只能是 SQL_AUDIT、DML_CHANGE 或 DDL_CHANGE");
        }

        SqlTicket ticket = ticketService.submitTicket(principalOf(request), idNode.asLong(), dbName, effectiveType, reason,
                sqlText, null, null, rollbackSql, null);
        return Result.success(ticketSummary(ticket));
    }

    /**
     * 当前客户端身份能看到的工单（与页面上的数据权限一致），按 id 倒序分页
     */
    @RateLimit(time = 60, count = 60)
    @RequiresFeature(LicenseFeature.OPEN_API)
    @GetMapping("/tickets")
    public Result<Map<String, Object>> listTickets(@RequestParam(value = "page", defaultValue = "1") int page,
                                                   @RequestParam(value = "size", defaultValue = "20") int size,
                                                   @RequestParam(value = "status", required = false) String status,
                                                   @RequestParam(value = "instanceId", required = false) Long instanceId,
                                                   HttpServletRequest request) {
        SysUser user = resolveUser(request);
        if (user == null) {
            return unboundPrincipal();
        }
        PageResultDTO<SqlTicket> res = ticketService.pageUserTickets(principalOf(request), page, Math.min(size, 100),
                status, null, instanceId, null, null);
        List<Map<String, Object>> records = new ArrayList<>();
        if (res != null && res.getRecords() != null) {
            for (SqlTicket t : res.getRecords()) {
                records.add(ticketSummary(t));
            }
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("records", records);
        out.put("total", res != null ? res.getTotal() : 0);
        out.put("page", res != null ? res.getCurrent() : page);
        out.put("size", res != null ? res.getSize() : size);
        return Result.success(out);
    }

    /**
     * 工单详情：状态、SQL 与执行后自动生成的回滚脚本（如有）
     */
    @RateLimit(time = 60, count = 100)
    @RequiresFeature(LicenseFeature.OPEN_API)
    @GetMapping("/tickets/{id}")
    public Result<Map<String, Object>> getTicket(@PathVariable("id") Long ticketId, HttpServletRequest request) {
        String principal = principalOf(request);
        if (principal == null) {
            return Result.error("A0220", "OpenAPI client authentication required");
        }
        Map<String, Object> detailMap = ticketService.getTicketDetail(ticketId, principal);
        SqlTicket ticket = detailMap != null ? (SqlTicket) detailMap.get("ticket") : null;
        if (ticket == null || !sameTenant(request, ticket)) {
            return Result.error("A0403", "Ticket not found or access denied");
        }
        Map<String, Object> out = ticketSummary(ticket);
        Object detailObj = detailMap.get("detail");
        if (detailObj instanceof SqlTicketDetail detail) {
            out.put("sqlText", detail.getSqlText());
            out.put("rollbackSqlText", detail.getRollbackSqlText());
            out.put("autoRollbackSql", detail.getAutoRollbackSql());
        }
        return Result.success(out);
    }

    /**
     * 获取指定工单的状态（保留旧路径，兼容已接入的调用方）
     */
    @RateLimit(time = 60, count = 100)
    @RequiresFeature(LicenseFeature.OPEN_API)
    @GetMapping("/ticket/{id}/status")
    public Result<Map<String, Object>> getTicketStatus(@PathVariable("id") Long ticketId,
                                                       @RequestParam(value = "applicantId", required = false) String applicantId,
                                                       HttpServletRequest request) {
        String authenticatedPrincipal = principalOf(request);
        if (authenticatedPrincipal == null) {
            return Result.error("A0220", "OpenAPI client authentication required");
        }

        // 强制使用验签绑定的客户端主体，防止越权伪造 applicantId
        Map<String, Object> detailMap = ticketService.getTicketDetail(ticketId, authenticatedPrincipal);
        if (detailMap == null || detailMap.get("ticket") == null) {
            return Result.error("A0403", "Ticket not found or access denied");
        }

        SqlTicket ticket = (SqlTicket) detailMap.get("ticket");
        if (!sameTenant(request, ticket)) {
            return Result.error("A0403", "Ticket not found or access denied");
        }

        return Result.success(Map.of(
                "ticketId", ticket.getId(),
                "status", ticket.getStatus(),
                "instanceId", ticket.getInstanceId()
        ));
    }

    private static String principalOf(HttpServletRequest request) {
        Object p = request.getAttribute(OpenApiInterceptor.ATTR_PRINCIPAL);
        return p == null || p.toString().trim().isEmpty() ? null : p.toString().trim();
    }

    /**
     * 开放接口必须绑定到平台上真实存在的用户，才能按该用户的权限校验实例与工单可见性。
     */
    private SysUser resolveUser(HttpServletRequest request) {
        String principal = principalOf(request);
        return principal == null ? null : ticketService.getSysUserByPrincipal(principal);
    }

    private static <T> Result<T> unboundPrincipal() {
        return Result.error("A0403", "该 AccessKey 未绑定平台用户，请在 wmdb.openapi.clients.<AK>.principal 配置一个已存在的用户名");
    }

    private static boolean sameTenant(HttpServletRequest request, SqlTicket ticket) {
        Object tenant = request.getAttribute(OpenApiInterceptor.ATTR_TENANT_ID);
        return tenant == null || ticket.getTenantId() == null || tenant.toString().equals(ticket.getTenantId());
    }

    private static Map<String, Object> ticketSummary(SqlTicket t) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("ticketId", t.getId());
        m.put("status", t.getStatus());
        m.put("type", t.getType());
        m.put("riskLevel", t.getRiskLevel());
        m.put("instanceId", t.getInstanceId());
        m.put("dbName", t.getDbName());
        m.put("reason", t.getReason());
        m.put("applicantName", t.getApplicantName());
        m.put("createTime", t.getCreateTime());
        return m;
    }

    private static String text(JsonNode json, String field) {
        JsonNode n = json.get(field);
        return n == null || n.isNull() ? null : n.asText();
    }
}
