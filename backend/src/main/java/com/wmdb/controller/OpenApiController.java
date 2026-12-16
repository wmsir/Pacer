package com.wmdb.controller;

import com.wmdb.license.LicenseFeature;
import com.wmdb.license.RequiresFeature;
import com.wmdb.common.Result;
import com.wmdb.model.SqlTicket;
import com.wmdb.security.OpenApiInterceptor;
import com.wmdb.service.TicketService;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.web.bind.annotation.*;

import java.util.Map;

/**
 * OpenAPI 控制器
 * <p>
 * 提供 RESTful API 供企业外部系统（如 DevOps, CI/CD 平台）集成。
 * 严格使用经 OpenApiInterceptor 验签绑定的客户端租户与主体进行鉴权，不盲信外部入参 applicantId。
 * </p>
 */
@RestController
@RequestMapping("/api/v1/openapi")
public class OpenApiController {

    private final TicketService ticketService;

    public OpenApiController(TicketService ticketService) {
        this.ticketService = ticketService;
    }

    /**
     * 获取指定工单的状态
     */
    @com.wmdb.common.annotation.RateLimit(time = 60, count = 100)
    @RequiresFeature(LicenseFeature.OPEN_API)
    @GetMapping("/ticket/{id}/status")
    public Result<Map<String, Object>> getTicketStatus(@PathVariable("id") Long ticketId,
                                                       @RequestParam(value = "applicantId", required = false) String applicantId,
                                                       HttpServletRequest request) {
        String authenticatedPrincipal = (String) request.getAttribute(OpenApiInterceptor.ATTR_PRINCIPAL);
        String authenticatedTenant = (String) request.getAttribute(OpenApiInterceptor.ATTR_TENANT_ID);
        if (authenticatedPrincipal == null || authenticatedPrincipal.trim().isEmpty()) {
            return Result.error("A0220", "OpenAPI client authentication required");
        }

        // 强制使用验签绑定的客户端主体，防止越权伪造 applicantId
        Map<String, Object> detailMap = ticketService.getTicketDetail(ticketId, authenticatedPrincipal);
        if (detailMap == null || detailMap.get("ticket") == null) {
            return Result.error("A0403", "Ticket not found or access denied");
        }

        SqlTicket ticket = (SqlTicket) detailMap.get("ticket");
        if (authenticatedTenant != null && ticket.getTenantId() != null
                && !authenticatedTenant.equals(ticket.getTenantId())) {
            return Result.error("A0403", "Ticket not found or access denied");
        }

        return Result.success(Map.of(
                "ticketId", ticket.getId(),
                "status", ticket.getStatus(),
                "instanceId", ticket.getInstanceId()
        ));
    }
}
