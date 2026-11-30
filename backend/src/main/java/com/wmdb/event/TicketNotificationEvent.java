package com.wmdb.event;

import com.wmdb.model.SqlTicket;
import lombok.Builder;
import lombok.Getter;

/**
 * 工单异步通知事件（在事务提交后由独立有界线程池异步消费，不占用数据库事务与 HTTP 线程）
 */
@Getter
@Builder
public class TicketNotificationEvent {

    public enum EventKind {
        STATUS,
        STAGE,
        URGE
    }

    private final EventKind kind;
    private final SqlTicket ticket;
    private final String status;
    private final String approvedNodeName;
    private final String approverName;
    private final String comment;
    private final String urgerName;
    private final String urgeReason;

    public static TicketNotificationEvent status(SqlTicket ticket, String status) {
        return TicketNotificationEvent.builder()
                .kind(EventKind.STATUS)
                .ticket(ticket)
                .status(status)
                .build();
    }

    public static TicketNotificationEvent stage(SqlTicket ticket, String status, String approvedNodeName, String approverName, String comment) {
        return TicketNotificationEvent.builder()
                .kind(EventKind.STAGE)
                .ticket(ticket)
                .status(status)
                .approvedNodeName(approvedNodeName)
                .approverName(approverName)
                .comment(comment)
                .build();
    }

    public static TicketNotificationEvent urge(SqlTicket ticket, String urgerName, String urgeReason) {
        return TicketNotificationEvent.builder()
                .kind(EventKind.URGE)
                .ticket(ticket)
                .urgerName(urgerName)
                .urgeReason(urgeReason)
                .build();
    }
}
