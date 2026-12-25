package com.wmdb.controller;

import com.wmdb.common.Result;
import com.wmdb.exception.BusinessException;
import com.wmdb.model.SysUser;
import com.wmdb.security.BlindWatermarkCodec;
import com.wmdb.security.PrivilegeGuard;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.web.bind.annotation.*;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * 盲水印泄密溯源解析控制器（P2）
 */
@Tag(name = "盲水印溯源", description = "解析疑似外泄数据片段中的不可见零宽字符盲水印以定位责任人与导出源")
@Slf4j
@RestController
@RequestMapping("/api/v1/compliance/watermark")
@RequiredArgsConstructor
public class WatermarkTraceController {

    private final PrivilegeGuard privilegeGuard;

    @Operation(summary = "解析疑似泄露文本中的不可见盲水印")
    @PostMapping("/decode")
    public Result<Map<String, Object>> decode(@RequestBody Map<String, Object> body) {
        SysUser operator = privilegeGuard.requireAnyRole(
                "ADMIN", "SUPER_ADMIN", "AUDITOR", "AUDIT_ADMIN", "SEC_ADMIN");

        if (body == null || body.get("text") == null) {
            throw new BusinessException("A0400", "请粘贴待溯源检测的文本或导出片段");
        }
        String text = String.valueOf(body.get("text"));
        if (text.length() > 2_000_000) {
            throw new BusinessException("A0400", "单次待检测文本长度不能超过 2,000,000 字符");
        }

        List<BlindWatermarkCodec.WatermarkPayload> all = BlindWatermarkCodec.decodeAll(text);
        Optional<BlindWatermarkCodec.WatermarkPayload> first = all.isEmpty()
                ? Optional.empty()
                : Optional.of(all.get(0));

        log.info("[WatermarkTrace] 审计员 [{}] 执行盲水印溯源检测: found={}, matchCount={}",
                operator.getUsername(), first.isPresent(), all.size());

        Map<String, Object> resp = new LinkedHashMap<>();
        resp.put("found", first.isPresent());
        resp.put("payload", first.orElse(null));
        resp.put("matchCount", all.size());
        resp.put("payloads", all);
        return Result.success(resp);
    }
}
