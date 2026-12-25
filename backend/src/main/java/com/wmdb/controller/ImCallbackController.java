package com.wmdb.controller;

import com.wmdb.common.Result;
import com.wmdb.exception.BusinessException;
import com.wmdb.service.ImInteractiveCardService;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import lombok.RequiredArgsConstructor;
import org.springframework.web.bind.annotation.*;

import java.util.Map;

/**
 * 即时通讯互动审批卡片回调控制器（钉钉 / 飞书 / 企业微信）
 * <p>
 * 接口通过 HMAC-SHA256 签名、5 分钟时间窗与一次性 Nonce 防重放完成安全认证；
 * 高危/严重风险工单强制拒绝快捷审批并引导回控制台完成二次 MFA 核验。
 * </p>
 */
@Tag(name = "协同审批卡片回调", description = "接收钉钉、飞书、企业微信互动审批卡片的签名回调请求")
@RestController
@RequestMapping("/api/v1/im")
@RequiredArgsConstructor
public class ImCallbackController {

    private final ImInteractiveCardService imInteractiveCardService;

    @Operation(summary = "接收即时通讯卡片 POST 审批回调")
    @PostMapping("/callback/{provider}")
    public Result<ImInteractiveCardService.ImCallbackResponse> handlePostCallback(
            @PathVariable("provider") String provider,
            @RequestBody(required = false) Map<String, Object> body) {
        if (body == null || body.isEmpty()) {
            throw new BusinessException("A0400", "回调请求体不能为空");
        }
        ImInteractiveCardService.ImCallbackRequest req = extractRequestFromBody(body);
        return Result.success(imInteractiveCardService.handleInteractiveCallback(provider, req));
    }

    @Operation(summary = "接收即时通讯卡片 GET 审批回调（如 ActionCard 按钮直链）")
    @GetMapping("/callback/{provider}")
    public Result<ImInteractiveCardService.ImCallbackResponse> handleGetCallback(
            @PathVariable("provider") String provider,
            @RequestParam("ticketId") Long ticketId,
            @RequestParam("action") String action,
            @RequestParam("timestamp") Long timestamp,
            @RequestParam("nonce") String nonce,
            @RequestParam("signature") String signature,
            @RequestParam(value = "actorId", required = false) String actorId,
            @RequestParam(value = "comment", required = false) String comment) {
        ImInteractiveCardService.ImCallbackRequest req = ImInteractiveCardService.ImCallbackRequest.builder()
                .ticketId(ticketId)
                .action(action)
                .timestamp(timestamp)
                .nonce(nonce)
                .signature(signature)
                .actorId(actorId)
                .comment(comment)
                .build();
        return Result.success(imInteractiveCardService.handleInteractiveCallback(provider, req));
    }

    @SuppressWarnings("unchecked")
    private static ImInteractiveCardService.ImCallbackRequest extractRequestFromBody(Map<String, Object> body) {
        // 兼容飞书卡片 action.value 嵌套结构
        Map<String, Object> source = body;
        Object actionNode = body.get("action");
        if (actionNode instanceof Map<?, ?> actionMap) {
            Object val = actionMap.get("value");
            if (val instanceof Map<?, ?> valueMap) {
                source = (Map<String, Object>) valueMap;
            }
        }

        // 兼容企业微信 EventKey 拼接格式: ACTION:ticketId:timestamp:nonce:signature
        String eventKey = asString(body.get("EventKey"));
        if (eventKey != null && eventKey.contains(":") && source.get("signature") == null) {
            String[] parts = eventKey.split(":", 5);
            if (parts.length == 5) {
                return ImInteractiveCardService.ImCallbackRequest.builder()
                        .action(parts[0])
                        .ticketId(parseLong(parts[1]))
                        .timestamp(parseLong(parts[2]))
                        .nonce(parts[3])
                        .signature(parts[4])
                        .actorId(firstNonBlank(asString(body.get("actorId")), asString(body.get("FromUserName")), asString(body.get("userId"))))
                        .comment(asString(body.get("comment")))
                        .build();
            }
        }

        String actorId = firstNonBlank(
                asString(source.get("actorId")),
                asString(body.get("actorId")),
                asString(body.get("userId")),
                asString(body.get("user_id")),
                asString(body.get("open_id")),
                asString(body.get("FromUserName")),
                extractNestedOperatorId(body)
        );

        return ImInteractiveCardService.ImCallbackRequest.builder()
                .ticketId(parseLong(source.get("ticketId")))
                .action(firstNonBlank(asString(source.get("action")), asString(body.get("actionType"))))
                .timestamp(parseLong(source.get("timestamp")))
                .nonce(asString(source.get("nonce")))
                .signature(asString(source.get("signature")))
                .actorId(actorId)
                .comment(firstNonBlank(asString(source.get("comment")), asString(body.get("comment"))))
                .build();
    }

    private static String extractNestedOperatorId(Map<String, Object> body) {
        Object op = body.get("operator");
        if (op instanceof Map<?, ?> opMap) {
            return firstNonBlank(
                    asString(opMap.get("user_id")),
                    asString(opMap.get("open_id")),
                    asString(opMap.get("union_id"))
            );
        }
        return null;
    }

    private static String asString(Object v) {
        if (v == null || v instanceof Map || v instanceof Iterable) return null;
        String s = String.valueOf(v).trim();
        return s.isEmpty() ? null : s;
    }

    private static Long parseLong(Object v) {
        String s = asString(v);
        if (s == null) return null;
        try {
            return Long.parseLong(s);
        } catch (NumberFormatException e) {
            throw new BusinessException("A0400", "回调数值参数格式无效");
        }
    }

    private static String firstNonBlank(String... values) {
        if (values == null) return null;
        for (String v : values) {
            if (v != null && !v.isBlank()) return v.trim();
        }
        return null;
    }
}
