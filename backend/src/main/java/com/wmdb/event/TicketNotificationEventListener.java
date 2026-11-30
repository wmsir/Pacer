package com.wmdb.event;

import com.wmdb.service.NotificationService;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.scheduling.annotation.Async;
import org.springframework.stereotype.Component;
import org.springframework.transaction.event.TransactionPhase;
import org.springframework.transaction.event.TransactionalEventListener;

/**
 * 工单通知事务提交后异步监听器
 * <p>
 * 确保所有外部企微/钉钉/飞书 HTTP 推送均在数据库事务 COMMIT 之后、独立有界线程池中执行，
 * 避免慢外部网络阻塞 HikariCP 数据库连接池与 Tomcat 工作线程。
 * </p>
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class TicketNotificationEventListener {

    private final NotificationService notificationService;

    @Async("notificationExecutor")
    @TransactionalEventListener(phase = TransactionPhase.AFTER_COMMIT, fallbackExecution = true)
    public void onTicketNotification(TicketNotificationEvent event) {
        if (event == null || event.getTicket() == null) {
            return;
        }
        try {
            switch (event.getKind()) {
                case STATUS -> notificationService.sendTicketNotification(event.getTicket(), event.getStatus());
                case STAGE -> notificationService.sendApprovalStageNotification(
                        event.getTicket(),
                        event.getStatus(),
                        event.getApprovedNodeName(),
                        event.getApproverName(),
                        event.getComment());
                case URGE -> notificationService.sendUrgeNotification(
                        event.getTicket(),
                        event.getUrgerName(),
                        event.getUrgeReason());
            }
        } catch (Exception e) {
            log.warn("[AsyncNotification] 工单 #{} 异步通知执行异常: {}", event.getTicket().getId(), e.getMessage());
        }
    }
}
