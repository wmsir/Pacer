package com.wmdb.controller;

import com.wmdb.exception.BusinessException;
import com.wmdb.model.SysUser;
import com.wmdb.security.PrivilegeGuard;
import com.wmdb.service.RealtimeEventBus;
import com.wmdb.service.TicketService;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.context.annotation.Lazy;
import org.springframework.http.MediaType;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import java.util.Map;

/**
 * 实时事件推送控制器（用户全局待办/告警流 + 单工单实时执行进度流）
 */
@Tag(name = "实时推送流", description = "提供用户待办提醒、安全告警及工单实时执行日志的实时事件推送流")
@RestController
@RequestMapping("/api/v1/stream")
public class RealtimeSseController {

    private final RealtimeEventBus realtimeEventBus;
    private final PrivilegeGuard privilegeGuard;
    private final TicketService ticketService;

    public RealtimeSseController(RealtimeEventBus realtimeEventBus,
                                 PrivilegeGuard privilegeGuard,
                                 @Lazy TicketService ticketService) {
        this.realtimeEventBus = realtimeEventBus;
        this.privilegeGuard = privilegeGuard;
        this.ticketService = ticketService;
    }

    @Operation(summary = "订阅用户全局实时事件流", description = "推送待办审批更新、安全告警与保活心跳")
    @GetMapping(value = "/events", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    public SseEmitter streamUserEvents(HttpServletResponse response) {
        SysUser user = privilegeGuard.requireAuthenticatedUser();
        applyStreamHeaders(response);
        return realtimeEventBus.subscribeUser(user.getUsername());
    }

    @Operation(summary = "订阅指定工单实时执行流", description = "校验当前登录用户对目标工单的访问权限后，推送逐条语句执行进度与操作动态")
    @GetMapping(value = "/tickets/{ticketId}", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    public SseEmitter streamTicketEvents(@PathVariable("ticketId") Long ticketId, HttpServletResponse response) {
        SysUser user = privilegeGuard.requireAuthenticatedUser();
        Map<String, Object> detail = ticketService.getTicketDetail(ticketId, user.getUsername());
        if (detail == null || detail.get("ticket") == null) {
            throw new BusinessException("A0403", "拒绝访问或工单不存在");
        }
        applyStreamHeaders(response);
        return realtimeEventBus.subscribeTicket(ticketId, user.getUsername());
    }

    private static void applyStreamHeaders(HttpServletResponse response) {
        if (response == null) return;
        response.setHeader("Cache-Control", "no-cache, no-transform");
        response.setHeader("X-Accel-Buffering", "no");
    }
}
