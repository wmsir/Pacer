package com.wmdb.exception;

import com.wmdb.common.Result;
import lombok.extern.slf4j.Slf4j;
import org.springframework.core.task.TaskRejectedException;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import org.springframework.web.multipart.MaxUploadSizeExceededException;

import java.util.Locale;
import java.util.concurrent.RejectedExecutionException;

/**
 * 全局异常处理类
 * <p>
 * 脱敏所有非业务 RuntimeException 与 SQL/JDBC/JVM 内部异常信息，禁止向客户端泄漏表结构、驱动或堆栈细节。
 * </p>
 */
@Slf4j
@RestControllerAdvice
public class GlobalExceptionHandler {

    @ExceptionHandler({TaskRejectedException.class, RejectedExecutionException.class})
    public ResponseEntity<Result<Void>> handleTaskRejected(Exception e) {
        log.warn("执行线程池队列已满，拒绝新任务: {}", e.getMessage());
        return ResponseEntity.status(HttpStatus.SERVICE_UNAVAILABLE)
                .body(Result.error("B0503", "当前 SQL 变更执行队列繁忙已满，请稍后重试或选择定时维护窗口执行"));
    }

    @ExceptionHandler(MaxUploadSizeExceededException.class)
    public ResponseEntity<Result<Void>> handleMaxUploadSizeExceeded(MaxUploadSizeExceededException e) {
        log.warn("上传文件超过大小限制: {}", e.getMessage());
        return ResponseEntity.status(HttpStatus.PAYLOAD_TOO_LARGE)
                .body(Result.error("A0413", "上传文件超过 64MB 安全大小上限，请检查后重试"));
    }

    @ExceptionHandler(Exception.class)
    public ResponseEntity<Result<Void>> handleException(Exception e) {
        log.error("系统异常: ", e);
        return ResponseEntity.status(HttpStatus.INTERNAL_SERVER_ERROR)
                .body(Result.error("B0500", "系统内部异常，请联系管理员"));
    }

    @ExceptionHandler(BusinessException.class)
    public ResponseEntity<Result<Void>> handleBusinessException(BusinessException e) {
        String code = e.getCode() != null ? e.getCode() : "A0400";
        HttpStatus status = HttpStatus.BAD_REQUEST;
        if ("A0220".equals(code)) {
            status = HttpStatus.UNAUTHORIZED;
        } else if ("A0301".equals(code) || "A0403".equals(code)) {
            status = HttpStatus.FORBIDDEN;
        } else if ("A0404".equals(code)) {
            status = HttpStatus.NOT_FOUND;
        } else if ("A0402".equals(code)) {
            // 当前授权版本未开放该功能或已达配额
            status = HttpStatus.PAYMENT_REQUIRED;
        } else if ("A0429".equals(code)) {
            status = HttpStatus.TOO_MANY_REQUESTS;
        }
        log.warn("业务异常: code={}, message={}", code, e.getMessage());
        return ResponseEntity.status(status)
                .body(Result.error(code, sanitizeClientMessage(e.getMessage(), "请求处理失败")));
    }

    @ExceptionHandler(RuntimeException.class)
    public ResponseEntity<Result<Void>> handleRuntimeException(RuntimeException e) {
        String rawMsg = e.getMessage();
        if ("未登录或登录凭据已过期".equals(rawMsg)) {
            log.warn("认证拒止: {}", rawMsg);
            return ResponseEntity.status(HttpStatus.UNAUTHORIZED)
                    .body(Result.error("A0220", rawMsg));
        }
        if ("账号不存在或密码错误".equals(rawMsg)) {
            log.warn("登录校验失败: {}", rawMsg);
            return ResponseEntity.status(HttpStatus.BAD_REQUEST)
                    .body(Result.error("A0400", rawMsg));
        }
        if (rawMsg != null && rawMsg.contains("操作过于频繁")) {
            log.warn("触发限流: {}", rawMsg);
            return ResponseEntity.status(HttpStatus.TOO_MANY_REQUESTS)
                    .body(Result.error("A0429", "操作过于频繁，请稍后再试！"));
        }
        log.error("运行时异常: ", e);
        return ResponseEntity.status(HttpStatus.BAD_REQUEST)
                .body(Result.error("A0400", "请求处理失败，请检查参数或联系管理员"));
    }

    public static String sanitizeClientMessage(String msg, String fallback) {
        if (msg == null || msg.trim().isEmpty()) {
            return fallback;
        }
        String lower = msg.toLowerCase(Locale.ROOT);
        if (lower.contains("sqlsyntaxerrorexception")
                || lower.contains("sqlexception")
                || lower.contains("jdbc:")
                || lower.contains("com.mysql.")
                || lower.contains("org.springframework.")
                || lower.contains("org.apache.")
                || lower.contains("java.lang.")
                || lower.contains("java.sql.")
                || lower.contains("communications link failure")
                || lower.contains("access denied for user")
                || lower.contains("unknown column")
                || lower.contains("stacktrace")
                || msg.length() > 300) {
            return fallback;
        }
        return msg;
    }
}
